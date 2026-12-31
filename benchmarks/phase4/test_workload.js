// Run the unmodified k6 module offline. Only the host APIs are simulated.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const vm = require('node:vm');
const fs = require('node:fs');
const path = require('node:path');

const read = name => fs.readFileSync(path.join(__dirname, name), 'utf8');
const source = read('workload.js');
const epoch = 1767268800000;
const tenants = ['a', 'b', 'c'];

async function generator(configure = () => {}) {
    const cfg = JSON.parse(read('workload.json'));
    const env = {VC_TENANTS: tenants.join(','), VC_START: String(epoch), VC_MODE: 'cache-disabled'};
    configure(cfg, env);
    const state = {now: epoch, gets: [], samples: [], suppressed: [], sleeps: []};
    const abort = message => { throw new Error(message); };
    const scenario = {};
    class Metric {
        constructor(name) { this.name = name; }
        add(value, tags) {
            const records = this.name === 'vc4_data_ms' ? state.samples : state.suppressed;
            records.push({scenario: scenario.name, value, ...tags});
        }
    }
    const mocks = {
        'k6/execution': {default: {scenario, test: {abort}}},
        'k6/metrics': {Trend: Metric, Counter: Metric},
        'k6': {fail: abort, sleep(seconds) {
            const ms = Math.round(seconds * 1000);
            state.sleeps.push(ms);
            assert.ok(state.sleeps.length <= 8, 'unbounded wait');
            state.now += state.wake ? state.wake(ms) : ms;
        }},
        'k6/http': {default: {get(url, options) {
            const tenant = options.headers.Authorization.slice(7);
            state.gets.push({tenant, started: state.now});
            state.now += 13;
            const body = 'origin-data-for-' + (state.respondAs || tenant) + '/api/data';
            return {body, status: 200, timings: {duration: 13}};
        }}},
    };
    const context = vm.createContext({__ENV: env, Date: {now: () => state.now}, open: () => JSON.stringify(cfg)});
    const module = new vm.SourceTextModule(source, {context});
    await module.link(name => {
        const exports = mocks[name];
        return new vm.SyntheticModule(Object.keys(exports), function () {
            for (const [key, value] of Object.entries(exports)) this.setExport(key, value);
        }, {context});
    });
    await module.evaluate();
    state.options = module.namespace.options;
    state.run = (name, iteration, now) => {
        Object.assign(scenario, {name, iterationInTest: iteration});
        state.now = now;
        module.namespace.default(tenants);
    };
    return state;
}

// Tenant indices with an endpoint dispatch per cycle, in quietA/burst/quietB order.
const pilot = [
    ['12', '012', '2'], ['12', '02', '01'], ['0', '02', '12'],
    ['2', '02', '012'], ['2', '012', '012'],
];

for (const endpoints of [45, 30]) {
    test('exact schedule with ' + endpoints + ' endpoint invocations', async () => {
        const g = await generator();
        assert.equal(Object.keys(g.options.scenarios).length, 45);
        assert.ok(g.options.systemTags.includes('scenario'));
        const seen = new Set();
        for (let c = 0; c < 5; c++) {
            for (let t = 0; t < 3; t++) {
                for (const [s, segment] of ['quietA', 'burst', 'quietB'].entries()) {
                    const name = 't' + t + '_c' + c + '_' + segment;
                    const offset = 300 * c + [0, 120, 240][s];
                    const count = [12, 120, 6][s];
                    const step = [10, 1, 10][s];
                    assert.deepEqual({...g.options.scenarios[name]}, {
                        executor: 'constant-arrival-rate', rate: 60 / step, timeUnit: '1m',
                        startTime: offset + 's', duration: count * step + 's',
                        preAllocatedVUs: 6, maxVUs: 6, gracefulStop: '10s',
                    });
                    for (let i = 0; i < count; i++) {
                        const slot = offset + i * step;
                        const target = epoch + slot * 1000;
                        g.run(name, i, target);
                        seen.add(t + ':' + slot);
                        assert.equal(g.gets.length, seen.size);
                        assert.equal(g.samples.length, seen.size);
                        assert.deepEqual(g.gets.at(-1), {tenant: tenants[t], started: target});
                        assert.deepEqual(g.samples.at(-1), {
                            scenario: name, tenantIndex: String(t), iteration: String(i), slot: String(slot),
                            started: String(target), ended: String(target + 13), code: '200', valid: 'true', value: 13,
                        });
                    }
                    if (endpoints === 45 || pilot[c][s].includes(String(t))) {
                        const slot = offset + count * step;
                        g.run(name, count, epoch + slot * 1000 - 120);
                        assert.equal(g.gets.length, seen.size);
                        assert.equal(g.samples.length, seen.size);
                        assert.deepEqual(g.suppressed.at(-1), {
                            scenario: name, tenantIndex: String(t), iteration: String(count),
                            slot: String(slot), value: 1, reason: 'endpoint',
                        });
                    }
                }
            }
        }
        assert.equal(seen.size, 2070);
        assert.equal(g.suppressed.length, endpoints);
        assert.equal(g.sleeps.length, 0);
    });
}

test('bad identities abort before HTTP and overruns beyond endpoint are diagnosed', async () => {
    const g = await generator();
    for (const name of ['unknown', 'constructor', 't3_c0_burst'])
        assert.throws(() => g.run(name, 0, epoch), /Invalid scenario/);
    for (const i of [-1, 1.5, NaN, '0', undefined])
        assert.throws(() => g.run('t0_c0_quietA', i, epoch), /Invalid scenario/);
    assert.throws(() => g.run('t0_c0_quietA', 13, epoch), /beyond endpoint/);
    assert.equal(g.suppressed[0].reason, 'unexpected');
    assert.equal(g.gets.length + g.samples.length, 0);
});

test('wrong tenant response records failure and aborts', async () => {
    const g = await generator();
    g.respondAs = 'b';
    assert.throws(() => g.run('t0_c0_quietA', 0, epoch), /identity mismatch/);
    assert.equal(g.samples[0].valid, 'false');
});

test('invalid configuration fails at initialization', async () => {
    for (const change of [
        c => c.segments[0].seconds = 119, c => c.segments[0].perMinute = 0,
        c => c.segments[0].perMinute = 8, c => c.segments[0].name = 'burst',
        c => c.vus = 0, c => c.measuredCycles = -1, c => c.maxSkewMs = 0,
        c => c.schema = 0, c => c.maxSkewMs = 1001,
        (c, e) => e.VC_TENANTS = 'a,a,c', (c, e) => e.VC_START = String(epoch + 1),
    ]) await assert.rejects(generator(change), /Invalid|Duplicate/);
});

for (const [name, i, slot, skew] of [
    ['t0_c0_quietA', 0, 0, -7], ['t2_c2_quietA', 0, 600, -55],
    ['t1_c3_burst', 0, 1020, -120], ['t1_c4_quietB', 5, 1490, 0],
    ['t0_c0_burst', 2, 122, 17],
]) {
    test('UTC slot ' + slot + ' with signed skew ' + skew, async () => {
        const g = await generator();
        const target = epoch + slot * 1000;
        g.run(name, i, target + skew);
        const actual = target + Math.max(0, skew);
        assert.equal(g.gets[0].started, actual);
        assert.equal(+g.samples[0].started, actual);
        assert.equal(+g.samples[0].ended, actual + 13);
        assert.deepEqual(g.sleeps, skew < 0 ? [-skew] : []);
    });
}

test('early wakeups recheck the target', async () => {
    const g = await generator();
    g.wake = ms => Math.min(ms, 3);
    g.run('t0_c0_quietA', 0, epoch - 7);
    assert.deepEqual(g.sleeps, [7, 4, 1]);
    assert.equal(g.gets[0].started, epoch);
});

for (const [label, skew, advance, error] of [
    ['excessively early', -1001, 0, /wait limit/], ['late', 1001, 0, /start skew/],
    ['rollback', -7, -500, /rollback/], ['stalled', -7, 0, /wait limit/],
    ['sleep budget', -600, 1, /wait limit/], ['forward jump', -7, 2000, /start skew/],
]) {
    test('bounded abort on ' + label, async () => {
        const g = await generator();
        g.wake = () => advance;
        assert.throws(() => g.run('t0_c0_quietA', 0, epoch + skew), error);
        assert.ok(g.sleeps.reduce((a, b) => a + b, 0) <= 1000);
        assert.equal(g.gets.length + g.samples.length, 0);
    });
}
