const {test} = require('node:test');
const assert = require('node:assert/strict');
const {readFileSync} = require('node:fs');
const {join} = require('node:path');
const {runInNewContext} = require('node:vm');

const script = readFileSync(join(__dirname, '../../main/resources/static/js/frontend-brief.js'), 'utf8');

function fixture(defaults, treatment, fetch) {
    function field() {
        return {value: '', disabled: true, focus() {}, addEventListener(name, fn) { this[name] = fn; }};
    }
    const target = field(), preview = field(), copy = field(), save = field(), status = field();
    const intent = field(), framework = field(), notice = field();
    const suggest = fetch && {...field(), dataset: {url: '/prism/suggestions', version: '2', csrf: 'token'}};
    const controls = {target, preview, copy, save, status, intent, framework, suggest, 'suggestion-status': notice};
    const proposals = [0, 1].map(() => ({
        hidden: true, span: field(), button: field(), querySelector(selector) { return this[selector]; }
    }));
    const changes = [field(), field()];
    const variants = [defaults, treatment].map((values, i) => ({
        dataset: {variant: i === 0 ? 'A' : 'B'},
        querySelector(selector) {
            if (selector === 'code') return {textContent: JSON.stringify(values)};
            if (selector === '.prism-brief-proposal') return proposals[i];
            if (selector === 'textarea') return changes[i];
        }
    }));
    const featureKey = defaults ? 'checkout.summary' : undefined;
    const panel = {
        ...field(),
        dataset: {experiment: 'summary-test', feature: featureKey, goal: 'purchase', description: 'private draft', defaults: JSON.stringify(defaults)},
        querySelector(selector) { return controls[selector.slice('#brief-'.length)]; },
        querySelectorAll() { return variants; }
    };
    const document = {getElementById(id) {
        if (id === 'frontend-brief') return panel;
        if (id === 'httpEvaluation' && featureKey) return {
            textContent: JSON.stringify({featureKey, defaults, userId: 'user-123', apiKey: 'secret'})
        };
    }};
    runInNewContext(script, {document, location: {hash: '#frontend-brief'}, navigator: {}, URLSearchParams, fetch});
    target.value = ' 주문 요약 ';
    target.input?.();
    return {...controls, changes, proposals, notice, update: () => panel.input?.(),
        spec: () => JSON.parse(preview.value.split('```json\n')[1].split('\n```')[0])};
}

test('the brief preserves typed UI values and excludes unrelated request and experiment fields', () => {
    const defaults = {layout: 'standard', count: 0, highlight: false};
    const treatment = {layout: 'compact', count: 1, highlight: true};
    const f = fixture(defaults, treatment);
    f.update();
    assert.equal(f.copy.disabled, false);
    assert.deepEqual(f.spec(), {
        screen: '주문 요약', experimentKey: 'summary-test', goalEvent: 'purchase',
        featureKey: 'checkout.summary', defaults,
        variants: [{name: 'A', values: defaults}, {name: 'B', values: treatment}]
    });
    assert.doesNotMatch(f.preview.value, /user-123|secret|private draft/);
    f.target.value = '  ';
    f.update();
    assert.equal(f.preview.value, '');
    assert.ok(f.save.disabled && f.copy.disabled);
});

test('without a feature key every variant needs a display instruction', () => {
    const f = fixture();
    f.changes[0].value = '기존 화면';
    f.update();
    assert.ok(f.copy.disabled && f.save.disabled);
    f.changes[1].value = '총액 먼저 표시';
    f.update();
    assert.deepEqual(f.spec().variants, [{name: 'A', display: '기존 화면'}, {name: 'B', display: '총액 먼저 표시'}]);
    assert.equal(f.spec().featureKey, undefined);
    f.changes[0].value = ' ';
    f.update();
    assert.equal(f.preview.value, '');
    assert.ok(f.copy.disabled && f.save.disabled);
});

test('untrusted text stays inside the Markdown JSON block and round-trips literally', () => {
    const raw = '</textarea><script>bad()</script>\n```\n# heading';
    const f = fixture({label: '기존'}, {label: raw});
    f.changes[1].value = raw;
    f.update();
    assert.equal(f.preview.value.match(/```/g).length, 2);
    assert.doesNotMatch(f.preview.value, /<script>/);
    assert.deepEqual(f.spec().variants[1], {name: 'B', values: {label: raw}, display: raw});
});

test('incomplete or incompatible settings cannot be exported', () => {
    for (const invalid of [null, {}, {other: 1}, {count: '1'}, {count: {value: 1}}, {count: 1, extra: 2}]) {
        const f = fixture({count: 0}, invalid);
        f.update();
        assert.match(f.status.textContent, /설정/);
        assert.equal(f.preview.value, '');
        assert.ok(f.copy.disabled && f.save.disabled);
    }
});

test('framework and intent refine the local prompt without triggering an API call', () => {
    let calls = 0;
    const f = fixture({size: 0}, {size: 1}, () => { calls++; });
    f.intent.value = '한 줄 요약';
    f.framework.value = 'Next.js';
    f.update();
    assert.match(f.preview.value, /hydration/);
    assert.equal(f.spec().framework, 'Next.js');
    assert.equal(f.spec().intent, '한 줄 요약');
    f.framework.value = 'React';
    f.update();
    assert.match(f.preview.value, /StrictMode/);
    assert.doesNotMatch(f.preview.value, /hydration/);
    assert.equal(calls, 0);
});

test('suggestions require a click and manual acceptance for each row', async () => {
    const calls = [];
    const f = fixture({size: 0}, {size: 1}, async (url, request) => {
        calls.push({url, request});
        return {ok: true, json: async () => ['그대로 유지', '크게 표시']};
    });
    f.intent.value = '크기 변경';
    f.changes[0].value = '작성 중인 내용';
    f.update();
    const before = f.preview.value;
    await f.suggest.click();
    assert.equal(calls.length, 1);
    const {url, request} = calls[0];
    assert.equal(url, '/prism/suggestions');
    assert.equal(request.headers['X-CSRF-TOKEN'], 'token');
    assert.deepEqual(Object.fromEntries(request.body), {screen: '주문 요약', editVersion: '2', intent: '크기 변경'});
    assert.equal(f.preview.value, before);
    assert.equal(f.proposals[1].hidden, false);
    f.proposals[1].button.click();
    assert.equal(f.spec().variants[1].display, '크게 표시');
    assert.equal(f.spec().variants[0].display, '작성 중인 내용');
    f.intent.input();
    assert.ok(f.proposals[0].hidden);
});

test('a late suggestion is discarded after a target change even if the user returns to the original value', async () => {
    let resolve;
    const f = fixture(null, null, () => new Promise(done => { resolve = done; }));
    assert.ok(f.suggest.disabled);
    f.intent.value = '버튼 강조';
    f.intent.input();
    const request = f.suggest.click();
    assert.ok(f.suggest.disabled);
    f.target.value = '다른 화면';
    f.target.input();
    f.target.value = '주문 요약';
    f.target.input();
    resolve({ok: true, json: async () => ['기존', '제안']});
    await request;
    assert.ok(f.proposals.every(area => area.hidden));
    assert.equal(f.suggest.disabled, false);
    assert.equal(f.notice.textContent, '');
});

test('unavailable, stale or partial suggestions leave manual export usable', async () => {
    for (const response of [{ok: false}, {status: 409}, {ok: true, json: async () => ['partial']}]) {
        const f = fixture({size: 0}, {size: 1}, async () => response);
        f.update();
        const before = f.preview.value;
        await f.suggest.click();
        assert.ok(f.notice.textContent);
        assert.ok(f.proposals.every(area => area.hidden));
        assert.equal(f.preview.value, before);
        assert.equal(f.copy.disabled, false);
    }
});
