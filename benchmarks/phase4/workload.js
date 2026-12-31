import http from 'k6/http';
import exec from 'k6/execution';
import { sleep, fail } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const cfg = JSON.parse(open('./workload.json'));
const tenants = __ENV.VC_TENANTS.split(',');
const start = Number(__ENV.VC_START);
const base = 'http://app:8080';
const data = new Trend('vc4_data_ms', true);
const suppressed = new Counter('vc4_suppressed');
const scenarios = {};
const slots = Object.create(null);
const positive = n => Number.isSafeInteger(n) && n > 0;
if (cfg.schema !== 1 || !positive(start) || start % 60000 || tenants.length !== cfg.tenants ||
    new Set(tenants).size !== tenants.length || tenants.some(t => !t.trim()) ||
    ![cfg.trainingCycles, cfg.measuredCycles, cfg.vus, cfg.maxSkewMs,
        cfg.timeoutSeconds, cfg.drainSeconds].every(positive) ||
    cfg.maxSkewMs > 1000 || !Array.isArray(cfg.segments) || !cfg.segments.length) {
    throw new Error('Invalid workload configuration');
}
let offset = 0;
for (let cycle = 0; cycle < cfg.trainingCycles + cfg.measuredCycles; cycle++) {
    for (const segment of cfg.segments) {
        const planned = segment.seconds * segment.perMinute / 60;
        if (typeof segment.name !== 'string' || !/^[A-Za-z][A-Za-z0-9]*$/.test(segment.name) ||
            !positive(segment.seconds) || !positive(segment.perMinute) || 60 % segment.perMinute ||
            !positive(planned) || !positive(start + (offset + segment.seconds) * 1000)) {
            throw new Error('Invalid workload segment');
        }
        tenants.forEach((tenant, index) => {
            const name = 't' + index + '_c' + cycle + '_' + segment.name;
            if (slots[name]) throw new Error('Duplicate scenario');
            slots[name] = {index, offset, interval: 60 / segment.perMinute, planned};
            scenarios[name] = {
                executor: 'constant-arrival-rate', rate: segment.perMinute, timeUnit: '1m',
                startTime: offset + 's', duration: segment.seconds + 's',
                preAllocatedVUs: cfg.vus, maxVUs: cfg.vus, gracefulStop: cfg.drainSeconds + 's',
            };
        });
        offset += segment.seconds;
    }
}
export const options = {
    scenarios, setupTimeout: '180s', maxRedirects: 0,
    systemTags: ['status', 'method', 'scenario', 'name', 'error_code'],
};

export function setup() {
    const tokens = tenants.map((tenant) => {
        for (let i = 0; i < 30 && Date.now() < start - 3000; i++) {
            const result = http.post(base + '/api/dev/token?tenantId=' + tenant, null, {
                headers: {'X-Dev-Secret': __ENV.VC_DEV}, timeout: '2s', tags: {name: 'token'},
            });
            if (result.status === 200 && result.body.split('.').length === 3) return result.body;
            sleep(1);
        }
        fail('Token setup failed');
    });
    const remaining = start - Date.now();
    if (remaining <= 0 || remaining > 180000) fail('Invalid UTC setup window');
    sleep(remaining / 1000);
    return tokens;
}

// Bound both the number of early wakeups and total requested sleep per arrival.
function awaitTarget(target) {
    let now = Date.now();
    let budget = cfg.maxSkewMs;
    for (let waits = 0; now < target; waits++) {
        const remaining = target - now;
        if (waits >= 8 || remaining > budget) return exec.test.abort('UTC wait limit');
        budget -= remaining;
        sleep(remaining / 1000);
        const next = Date.now();
        if (next < now) return exec.test.abort('UTC clock rollback');
        now = next;
    }
    return now;
}

export default function (tokens) {
    const name = exec.scenario.name;
    const slot = slots[name];
    const iteration = exec.scenario.iterationInTest;
    if (typeof name !== 'string' || !slot || !Number.isSafeInteger(iteration) || iteration < 0) {
        return exec.test.abort('Invalid scenario or iteration');
    }
    const second = slot.offset + iteration * slot.interval;
    const identity = {tenantIndex: String(slot.index), iteration: String(iteration), slot: String(second)};
    if (iteration >= slot.planned) {
        const endpoint = iteration === slot.planned;
        suppressed.add(1, {...identity, reason: endpoint ? 'endpoint' : 'unexpected'});
        if (!endpoint) return exec.test.abort('Unexpected iteration beyond endpoint');
        return;
    }
    const headers = {Authorization: 'Bearer ' + tokens[slot.index]};
    if (__ENV.VC_MODE === 'cache-disabled') {
        headers['X-Ops-Key'] = __ENV.VC_OPS;
        headers['X-Benchmark-Cache'] = 'bypass';
    }
    const target = start + second * 1000;
    const started = awaitTarget(target);
    if (!Number.isSafeInteger(started) || started < target || started - target > cfg.maxSkewMs) {
        return exec.test.abort('UTC start skew');
    }
    const response = http.get(base + '/api/data?endpoint=/api/data', {
        headers, timeout: cfg.timeoutSeconds + 's', tags: {name: 'data'},
    });
    const ended = Date.now();
    const valid = response.body === 'origin-data-for-' + tenants[slot.index] + '/api/data';
    data.add(response.timings.duration, {
        ...identity, started: String(started), ended: String(ended),
        code: String(response.status), valid: String(valid),
    });
    if (response.status === 200 && !valid) exec.test.abort('Data identity mismatch');
}
