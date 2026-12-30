import http from 'k6/http';
import exec from 'k6/execution';
import { sleep, fail } from 'k6';
import { Trend } from 'k6/metrics';

const cfg = JSON.parse(open('./workload.json'));
const tenants = __ENV.VC_TENANTS.split(',');
const start = Number(__ENV.VC_START);
const base = 'http://app:8080';
const data = new Trend('vc4_data_ms', true);
const scenarios = {};
const slots = {};
let offset = 0;
for (let cycle = 0; cycle < cfg.trainingCycles + cfg.measuredCycles; cycle++) {
    for (const segment of cfg.segments) {
        tenants.forEach((tenant, index) => {
            const name = 't' + index + '_c' + cycle + '_' + segment.name;
            slots[name] = {index, offset, interval: 60 / segment.perMinute};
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
    if (Date.now() >= start) fail('Missed UTC start');
    sleep((start - Date.now()) / 1000);
    return tokens;
}

export default function (tokens) {
    const slot = slots[exec.scenario.name];
    const second = slot.offset + exec.scenario.iterationInTest * slot.interval;
    const headers = {Authorization: 'Bearer ' + tokens[slot.index]};
    if (__ENV.VC_MODE === 'cache-disabled') {
        headers['X-Ops-Key'] = __ENV.VC_OPS;
        headers['X-Benchmark-Cache'] = 'bypass';
    }
    const started = Date.now();
    const response = http.get(base + '/api/data?endpoint=/api/data', {
        headers, timeout: cfg.timeoutSeconds + 's', tags: {name: 'data'},
    });
    const valid = response.body === 'origin-data-for-' + tenants[slot.index] + '/api/data';
    data.add(response.timings.duration, {
        tenantIndex: String(slot.index), slot: String(second), started: String(started),
        ended: String(Date.now()), code: String(response.status), valid: String(valid),
    });
    if (response.status === 200 && !valid) exec.test.abort('Data identity mismatch');
}
