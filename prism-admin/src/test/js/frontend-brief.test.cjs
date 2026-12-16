const {test, before} = require('node:test');
const assert = require('node:assert/strict');

let setupBrief;
before(async () => {
    ({setupBrief} = await import('../../main/resources/static/js/frontend-brief.mjs'));
});

function storage() {
    const entries = new Map();
    return {
        getItem: key => entries.get(key), setItem: (key, value) => entries.set(key, value),
        removeItem: key => entries.delete(key), entries
    };
}

function fixture(defaults, treatment, fetch, options = {}) {
    function field() {
        return {
            value: '', textContent: '', hidden: false, disabled: false,
            append(child) { (this.children ??= []).push(child); }, replaceChildren() { this.children = []; },
            dataset: {}, focus() { this.focused = true; }, scrollIntoView() {},
            addEventListener(name, fn) { this[name] = fn; },
            setAttribute(name, value) { this[name] = value; }
        };
    }
    function area() {
        return {...field(), hidden: true, span: field(), button: field(), querySelector(selector) { return this[selector]; }};
    }
    const controls = {};
    for (const id of ['target','framework','intent','preview','copy','save','status','next','progress','meter','fields',
        'conflict','original','warning','comparison','recover','recovery-status','reload','contents','import','draft-status',
        'clear','screen','suggestion-status','quality','quality-count','findings','ack-label','ack']) controls[id] = field();
    controls.copy.disabled = controls.save.disabled = controls.conflict.hidden = true;
    if (fetch) controls.suggest = {...field(), dataset: {url: '/prism/suggestions'}};
    if (options.review) {
        for (const id of ['review','request','status','count','findings','data','payload','hint']) controls['ai-' + id] = field();
        controls['ai-request'].dataset.url = '/prism/brief-review';
    }
    const proposals = [area(), area()], histories = [area(), area()], reviews = [area(), area()];
    const changes = [field(), field()];
    const variants = [defaults, treatment].map((values, i) => {
        const children = {
            code: {textContent: JSON.stringify(values)}, textarea: changes[i],
            '.prism-brief-proposal': fetch ? proposals[i] : null, '.prism-brief-state': field(),
            '.prism-brief-review': reviews[i], '.prism-brief-history': histories[i]
        };
        return {dataset: {variant: i === 0 ? 'A' : (options.second || 'B')}, querySelector: name => children[name]};
    });
    const panel = {
        dataset: {
            experiment: 'summary-test', feature: defaults ? 'checkout.summary' : undefined, goal: 'purchase',
            description: 'private draft', defaults: JSON.stringify(defaults), version: '2', csrf: 'token',
            versionUrl: '/prism/brief-version', owner: 'manager', stage: 'test', ...options.data
        },
        querySelector: selector => controls[selector.slice('#brief-'.length)],
        querySelectorAll: () => variants
    };
    const copied = [];
    const browser = {
        document: {createElement: field, getElementById() {}},
        fetch, sessionStorage: options.storage || storage(), confirm: () => true,
        navigator: {clipboard: {writeText: async text => copied.push(text)}},
        location: {hash: '#frontend-brief', pathname: options.path || '/experiments/1/integration'},
        addEventListener(name, fn) { this[name] = fn; }, removeEventListener(name) { delete this[name]; }
    };
    setupBrief(panel, browser);
    if (!options.restore) {
        controls.target.value = ' 주문 요약 ';
        controls.target.input?.();
    }
    return {...controls, changes, proposals, histories, reviews, browser, copied, notice: controls['suggestion-status'],
        update() {
            for (const field of [controls.target, controls.intent, controls.framework, ...changes]) field.input?.();
        },
        spec: () => JSON.parse(controls.preview.value.split('```json\n')[1].split('\n```')[0])};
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
    f.intent.value = '가입 절차 단축';
    f.intent.input();
    assert.ok(f.proposals[0].hidden);
    assert.ok(f.copy.disabled && f.save.disabled);
    assert.equal(f.preview.value, '');
    assert.equal(f.changes[1].value, '크게 표시');
    f.reviews[1].button.click();
    assert.equal(f.spec().variants[1].display, '크게 표시');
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

test('unavailable or partial suggestions leave manual export usable', async () => {
    for (const response of [{ok: false}, {ok: true, json: async () => ['partial']}]) {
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

test('review and undo survive reload without persisting credentials, settings or unused suggestions', async () => {
    const store = storage();
    const fetch = async () => ({ok: true, json: async () => ['미사용 제안', '총액만 표시']});
    const f = fixture({size: 0}, {size: 1}, fetch, {storage: store});
    f.changes[1].value = '직접 작성';
    f.changes[1].input();
    await f.suggest.click();
    assert.equal(f.proposals[1].button.textContent, '기존 문구 교체');
    f.proposals[1].button.click();
    f.target.value = '회원 가입';
    f.target.input();
    const saved = [...store.entries.values()][0];
    assert.doesNotMatch(saved, /미사용 제안|private draft|token|size|user-123|secret/);
    const resumed = fixture({size: 0}, {size: 1}, null, {storage: store, restore: true});
    assert.ok(resumed.copy.disabled && resumed.save.disabled);
    assert.equal(resumed.reviews[1].hidden, false);
    assert.equal(resumed.histories[1].span.textContent, '직접 작성');
    resumed.histories[1].button.click();
    assert.equal(resumed.spec().variants[1].display, '직접 작성');
    resumed.clear.click();
    assert.equal(store.entries.size, 0);
    assert.ok(resumed.copy.disabled);
});

test('changing context invalidates AI suggestions in history and caps undo at five replacements', async () => {
    let sequence = 0;
    const f = fixture({size: 0}, {size: 1}, async () => ({ok: true, json: async () => ['A', 'B' + ++sequence]}));
    for (let i = 0; i < 6; i++) {
        await f.suggest.click();
        f.proposals[1].button.click();
    }
    f.target.value = '다른 화면';
    f.target.input();
    f.reviews[1].button.click();
    for (let i = 5; i > 0; i--) {
        f.histories[1].button.click();
        assert.equal(f.changes[1].value, 'B' + i);
        assert.ok(f.copy.disabled && !f.reviews[1].hidden);
    }
    assert.ok(f.histories[1].hidden);
});

test('stale drafts are isolated by manager, environment and path and imported only by exact name', () => {
    const store = storage();
    const f = fixture(null, null, null, {storage: store});
    f.changes[0].value = '기존 화면';
    f.changes[1].value = 'B 전용';
    f.update();
    const reopen = options => fixture(null, null, null, {storage: store, restore: true, ...options});
    for (const other of [{data: {owner: 'other'}}, {data: {stage: 'production'}}, {path: '/experiments/2/integration'}]) {
        assert.equal(reopen(other).target.value, '');
    }
    const g = reopen({second: 'C', data: {version: '3', goal: 'paid'}});
    assert.ok(!g.conflict.hidden && g.copy.disabled && g.save.disabled);
    assert.match(g.comparison.textContent, /purchase.*A, B\n?.*\n.*paid.*A, C/);
    assert.equal(g.target.value, '');
    g.import.click();
    assert.equal(g.target.value, f.target.value);
    assert.equal(g.changes[0].value, '기존 화면');
    assert.equal(g.changes[1].value, '');
    assert.ok(g.copy.disabled);
    g.next.onclick();
    assert.ok(g.changes[0].focused);
    g.reviews[0].button.click();
    assert.match(g.progress.textContent, /1\/2/);
    g.next.onclick();
    assert.ok(g.changes[1].focused);
    g.changes[1].value = '새 화면';
    g.changes[1].input();
    assert.equal(g.spec().goalEvent, 'paid');
    assert.doesNotMatch(g.preview.value, /B 전용/);
});

test('blocked storage warns before leaving and malformed drafts cannot enter the prompt', () => {
    const deny = () => { throw new Error('storage disabled'); };
    const f = fixture({size: 0}, {size: 1}, null, {storage: {getItem: deny, setItem: deny}});
    assert.match(f['draft-status'].textContent, /임시 저장을 사용할 수 없습니다/);
    assert.ok(f.browser.beforeunload);
    assert.equal(f.copy.disabled, false);
    for (const raw of ['not-json', '{}', '{"items":[null]}']) {
        const recovered = fixture(null, null, null, {storage: {getItem: () => raw}, restore: true});
        assert.equal(recovered.target.value, '');
        assert.equal(recovered.preview.value, '');
        assert.ok(recovered.copy.disabled);
        assert.equal(recovered.clear.disabled, false);
    }
});

test('retry failures keep unused suggestions until the context changes', async () => {
    const responses = [
        {ok: true, json: async () => ['기존', '이전 제안']}, {ok: false, status: 503},
        {ok: true, json: async () => ['불완전']}, {ok: true, json: async () => ['기존', '새 제안']}
    ];
    const f = fixture({size: 0}, {size: 1}, async () => responses.shift());
    await f.suggest.click();
    f.proposals[0].button.click();
    for (let i = 0; i < 2; i++) {
        const pending = f.suggest.click();
        assert.equal(f.proposals[1].hidden, false);
        await pending;
        assert.ok(f.proposals[0].hidden);
        assert.equal(f.proposals[1].span.textContent, '이전 제안');
        assert.match(f.notice.textContent, /유지/);
    }
    await f.suggest.click();
    assert.equal(f.proposals[1].span.textContent, '새 제안');
    assert.equal(f.changes[0].value, '기존');
});

test('a conflict on any action blocks the stale page even after later edits', async () => {
    for (const action of ['copy', 'save', 'suggest']) {
        let resolve;
        const f = fixture({size: 0}, {size: 1}, () => new Promise(done => { resolve = done; }));
        const pending = f[action].click();
        f.target.value = '다른 화면';
        f.target.input();
        resolve({status: 409});
        await pending;
        f.intent.input();
        assert.ok(!f.conflict.hidden && f.copy.disabled && f.save.disabled && f.suggest.disabled);
        assert.equal(f.preview.value, '');
        assert.equal(f.copied.length, 0);
        await f.recover.click();
        assert.match(f.copied[0], /다른 화면/);
        assert.doesNotMatch(f.copied[0], /구현과 검증|purchase/);
    }
});

test('both export actions check only the revision and fail closed on unexpected responses', async () => {
    const calls = [];
    const f = fixture({size: 0}, {size: 1}, async (url, request) => {
        calls.push({url, request});
        return {ok: true, status: calls.length === 3 ? 204 : 200};
    });
    await f.copy.click();
    await f.save.click();
    assert.equal(f.copied.length, 0);
    assert.match(f.status.textContent, /확인하지 못했습니다/);
    await f.copy.click();
    assert.deepEqual(f.copied, [f.preview.value]);
    assert.equal(calls.length, 3);
    for (const {url, request} of calls) {
        assert.equal(url, '/prism/brief-version');
        assert.equal(request.headers['X-CSRF-TOKEN'], 'token');
        assert.deepEqual(Object.fromEntries(request.body), {editVersion: '2'});
    }
});

test('export cannot use an earlier check when the user edits while waiting', async () => {
    let resolve;
    const f = fixture({size: 0}, {size: 1}, () => new Promise(done => { resolve = done; }));
    const pending = f.copy.click();
    assert.ok(f.copy.disabled && f.save.disabled);
    f.changes[1].value = '새 문구';
    f.changes[1].input();
    resolve({status: 204});
    await pending;
    assert.equal(f.copied.length, 0);
    assert.ok(!f.copy.disabled && !f.save.disabled);
});

test('network errors allow retry and a denied clipboard reveals and selects the verified preview', async () => {
    let offline = true;
    const f = fixture({size: 0}, {size: 1}, async () => {
        if (offline) throw new Error('network unavailable');
        return {status: 204};
    });
    f.browser.navigator.clipboard = undefined;
    f.preview.closest = () => f.contents;
    f.preview.select = () => { f.preview.selected = true; };
    await f.copy.click();
    assert.ok(!f.preview.selected && !f.copy.disabled && !f.save.disabled);
    assert.match(f.status.textContent, /다시 시도/);
    offline = false;
    await f.copy.click();
    assert.ok(f.contents.open && f.preview.focused && f.preview.selected);
    assert.match(f.status.textContent, /길게/);
});

test('an identical feature configuration with different instructions requires explicit review on every edit', () => {
    const store = storage();
    const a = {layout: 'standard', highlight: false, count: 0};
    const b = {count: 0, layout: 'standard', highlight: false};
    const f = fixture(a, b, null, {storage: store});
    assert.equal(f.copy.disabled, false);
    assert.match(f.findings.children[0].children[0].textContent, /같은 설정값/);
    f.changes[0].value = '상세 정보 펼치기';
    f.changes[1].value = '상세 정보 접기';
    f.update();
    assert.ok(f.save.disabled && f.copy.disabled && !f.preview.value);
    assert.equal(f['ack-label'].hidden, false);
    assert.match(f.next.textContent, /충돌/);
    f.next.onclick();
    assert.ok(f.ack.focused);
    f.ack.checked = true;
    f.ack.change();
    assert.ok(!f.copy.disabled && !f.save.disabled);
    assert.equal(f.spec().variants[1].display, '상세 정보 접기');
    const resumed = fixture(a, b, null, {storage: store, restore: true});
    assert.ok(resumed.copy.disabled);
    f.changes[0].value = '설명 변경';
    f.changes[0].input();
    assert.ok(f.copy.disabled && !f.ack.checked);
    f.changes[1].value = '설명 변경';
    f.changes[1].input();
    assert.ok(f['ack-label'].hidden && !f.save.disabled);
});

test('vague descriptions and deliberate A/A tests show actionable warnings without blocking export or calling AI', () => {
    let calls = 0;
    const f = fixture(null, null, () => { calls++; });
    f.target.value = '화면';
    f.changes[0].value = '적당히 예쁘게';
    f.changes[1].value = '적당히 예쁘게';
    f.update();
    assert.ok(!f.copy.disabled && !f.save.disabled);
    assert.match(f.next.textContent, /검토 권장/);
    f.next.onclick();
    const messages = f.findings.children.map(item => item.children[0]);
    assert.ok(messages[0].focused);
    assert.ok(messages.some(button => button.textContent.includes('화면 설명이 같습니다')));
    messages.find(button => button.textContent.startsWith('B ·')).click();
    assert.ok(f.changes[1].focused);
    assert.equal(calls, 0);
});

test('the comparison includes typed values, weights and current instructions from any selected pair', async () => {
    const {compareVariants, matchingSettings} = await import('../../main/resources/static/js/frontend-brief-review.mjs');
    const experiment = {
        featureKey: 'flag', defaults: {visible: true, n: 1, title: ''},
        variants: [
            {values: {visible: true, n: 1, title: ''}},
            {values: {n: 0, title: 'false', visible: false}},
            {values: {title: '', n: 1, visible: true}}
        ]
    };
    const items = [{text: ''}, {text: '짧게'}, {text: '상세히'}];
    assert.deepEqual(matchingSettings(experiment), [[0, 2]]);
    const compare = (a, b) => compareVariants(experiment, items, [0, 50, 50], a, b);
    assert.deepEqual(compare(2, 1).filter(row => row.changed).map(row => row.b), ['false', '0', '"false"', '짧게']);
    assert.deepEqual(compare(2, 0).filter(row => row.changed).map(row => row.label), ['트래픽 비중', '화면 설명']);
    const codeBased = compareVariants({variants: [{}, {}]}, items, [50, 50], 0, 1);
    assert.deepEqual(codeBased.filter(row => row.changed).map(row => row.label), ['화면 설명']);
});

const feedback = {category: 'CLARITY', field: '2', reason: '초기 상태가 모호합니다.', suggestion: '처음에는 접어 두세요.'};

test('review previews the numbered provider data and only an explicit request sends the current text', async () => {
    const calls = [];
    const f = fixture({size: 0}, {size: 1}, async (url, request) => {
        calls.push({url, request});
        return {ok: true, json: async () => [feedback, {...feedback, category: 'ALIGNMENT', field: 'intent'}]};
    }, {review: true, second: 'Treatment'});
    f.intent.value = ' 요약 강조 ';
    f.framework.value = 'React';
    f.changes[1].value = '  크기, 색 변경 ';
    f.update();
    f['ai-data'].open = true;
    f['ai-data'].toggle();
    assert.deepEqual(JSON.parse(f['ai-payload'].textContent), {
        screen: '주문 요약', intent: '요약 강조',
        variants: {1: {display: '', values: {size: 0}}, 2: {display: '크기, 색 변경', values: {size: 1}}}
    });
    assert.equal(calls.length, 0);
    const before = f.preview.value;
    await f['ai-request'].click();
    assert.equal(calls.length, 1);
    const {url, request} = calls[0];
    assert.equal(url, '/prism/brief-review');
    assert.equal(request.headers['X-CSRF-TOKEN'], 'token');
    assert.deepEqual(Object.fromEntries(request.body), {
        screen: '주문 요약', editVersion: '2', intent: '요약 강조', displays: '["","크기, 색 변경"]'
    });
    const [first, second] = f['ai-findings'].children;
    assert.match(first.children[0].textContent, /Treatment/);
    assert.equal(first.children[1].textContent, feedback.reason);
    first.children.at(-1).click();
    second.children.at(-1).click();
    assert.ok(f.changes[1].focused && f.intent.focused);
    assert.equal(f.preview.value, before);
    assert.doesNotMatch([...f.browser.sessionStorage.entries.values()].join(''), /초기 상태|처음에는/);
    f.changes[1].value = '새 문구';
    f.changes[1].input();
    assert.equal(f['ai-findings'].children.length, 0);
    assert.match(f['ai-payload'].textContent, /새 문구/);
    assert.equal(calls.length, 1);
});

test('review needs some content, keeps a valid result on failed retries and never bypasses local checks', async () => {
    let response = {ok: true, json: async () => [feedback]};
    const f = fixture(null, null, async () => response, {review: true});
    assert.ok(f['ai-request'].disabled);
    f.changes[1].value = '초안';
    f.changes[1].input();
    assert.equal(f['ai-request'].disabled, false);
    await f['ai-request'].click();
    for (response of [{ok: false, status: 503}, {ok: true, json: async () => [feedback, {...feedback, field: '99'}]}]) {
        await f['ai-request'].click();
        assert.match(f['ai-status'].textContent, /이전 검토/);
        assert.equal(f['ai-findings'].children.length, 1);
    }
    response = {ok: true, json: async () => []};
    await f['ai-request'].click();
    assert.equal(f['ai-findings'].children.length, 0);
    assert.match(f['ai-count'].textContent, /0건/);
    assert.ok(f.copy.disabled && f.save.disabled);
    f.changes[0].value = '기존 유지';
    f.changes[0].input();
    response = {ok: false, status: 503};
    await f['ai-request'].click();
    assert.ok(!f.copy.disabled && !f.save.disabled);
});

test('review prevents duplicate requests and discards late feedback even after undoing an edit', async () => {
    const requests = [];
    const f = fixture({size: 0}, {size: 1}, () => new Promise(done => requests.push(done)), {review: true});
    const pending = f['ai-request'].click();
    await f['ai-request'].click();
    assert.equal(requests.length, 1);
    assert.ok(f['ai-request'].disabled && !f.copy.disabled);
    f.changes[1].value = '다른 화면';
    f.changes[1].input();
    f.changes[1].value = '';
    f.changes[1].input();
    requests[0]({ok: true, json: async () => [feedback]});
    await pending;
    assert.equal(f['ai-findings'].children.length, 0);
    assert.equal(f['ai-request'].disabled, false);
    const conflict = f['ai-request'].click();
    f.intent.value = '다른 의도';
    f.intent.input();
    requests[1]({ok: false, status: 409});
    await conflict;
    assert.ok(f['ai-review'].hidden && f['ai-request'].disabled && f.copy.disabled && f.save.disabled);
    assert.equal(f.conflict.hidden, false);
});

test('local framework and confirmation changes keep paid feedback for the same provider inputs', async () => {
    let reviews = 0;
    const f = fixture({size: 0}, {size: 1}, async url => {
        if (url === '/prism/suggestions') return {ok: true, json: async () => ['기존', '한 줄로 표시']};
        reviews++;
        return {ok: true, json: async () => [feedback]};
    }, {review: true});
    await f.suggest.click();
    f.proposals[1].button.click();
    f.intent.value = '내용 강조';
    f.intent.input();
    assert.ok(!f.reviews[1].hidden && f.copy.disabled);
    await f['ai-request'].click();
    f.framework.value = 'Vue';
    f.framework.input();
    assert.equal(f['ai-findings'].children.length, 1);
    f.reviews[1].button.click();
    assert.equal(f['ai-findings'].children.length, 1);
    assert.equal(f.copy.disabled, false);
    f.histories[1].button.click();
    assert.equal(f['ai-findings'].children.length, 0);
    assert.equal(reviews, 1);
});

test('initial comparison prefers another participating variant and still allows a zero-weight alternative', async () => {
    const {setupComparison} = await import('../../main/resources/static/js/frontend-brief-review.mjs');
    const controls = {};
    for (const name of ['base', 'against', 'only-diff', 'diff-count', 'base-name', 'against-name', 'no-diff', 'diff']) {
        controls[name] = {addEventListener(type, fn) { this[type] = fn; }};
    }
    const variants = ['Off', 'Control', 'Treatment'].map(name => ({name}));
    const create = () => ({dataset: {}, append() {}});
    controls.diff.ownerDocument = {createDocumentFragment: create, createElement: create};
    controls.diff.replaceChildren = () => {};
    controls.against.options = variants.map((_, i) => ({value: String(i)}));
    controls.base.value = '1';
    const setup = weights => setupComparison(id => controls[id], {variants}, weights,
        () => ({items: variants.map(() => ({text: ''}))}));
    setup(['0', '50', '50']);
    assert.equal(controls['against-name'].textContent, 'Treatment');
    assert.equal(controls.against.options[0].disabled, false);
    controls.base.value = '2';
    controls.base.change();
    assert.equal(controls['against-name'].textContent, 'Control');
    setup(['0', '0', '100']);
    assert.equal(controls['against-name'].textContent, 'Off');
});
