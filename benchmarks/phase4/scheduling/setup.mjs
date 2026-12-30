// Python supplies synthetic responses on stdin. No sockets, files of tokens or real credentials.
import vm from 'node:vm';
import fs from 'node:fs';
import assert from 'node:assert/strict';

const {tenants, responses, dev, profile} = JSON.parse(fs.readFileSync(0, 'utf8'));
const source = fs.readFileSync(new URL('../workload.js', import.meta.url), 'utf8');
const epoch = 1767268800000;
const fail = message => { throw new Error(message); };
class Metric { add() {} }

for (const mode of ['success', 'retry', 'reject']) {
    let now = epoch - 60000;
    let calls = 0;
    const http = {post(url, body, options) {
        const i = mode === 'success' ? calls : Math.max(0, calls - 2);
        const tenant = tenants[mode === 'reject' ? 0 : i];
        assert.equal(url, 'http://app:8080/api/dev/token?tenantId=' + tenant);
        assert.equal(body, null);
        assert.ok(options.headers['X-Dev-Secret'] === dev);
        assert.equal(options.tags.name, 'token');
        calls++;
        if (mode === 'reject' || (mode === 'retry' && calls === 1)) return {status: 200, body: 'two.parts'};
        if (mode === 'retry' && calls === 2) return {status: 503, body: responses[0].body};
        return responses[i];
    }};
    const mocks = {
        'k6': {fail, sleep: s => { now += s * 1000; }},
        'k6/metrics': {Trend: Metric, Counter: Metric},
        'k6/http': {default: http},
        'k6/execution': {default: {}},
    };
    const context = vm.createContext({
        __ENV: {VC_START: String(epoch), VC_TENANTS: tenants.join(','), VC_DEV: dev},
        Date: {now: () => now}, open: () => JSON.stringify(profile),
    });
    const module = new vm.SourceTextModule(source, {context});
    await module.link(name => new vm.SyntheticModule(Object.keys(mocks[name]), function () {
        for (const [key, value] of Object.entries(mocks[name])) this.setExport(key, value);
    }, {context}));
    await module.evaluate();
    assert.equal(Object.keys(module.namespace.options.scenarios).length, 18);
    if (mode === 'reject') {
        assert.throws(() => module.namespace.setup(), /Token setup failed/);
        assert.equal(calls, 30);
    } else {
        const actual = module.namespace.setup();
        assert.equal(actual.length, 3);
        assert.ok(responses.every((r, i) => r.body === actual[i]));
        assert.equal(calls, mode === 'success' ? 3 : 5);
        assert.equal(now, epoch);
    }
}
