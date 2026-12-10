// Opt-in DOM regressions: requires Playwright and a local Chromium installation.
const {test, before, after} = require('node:test');
const assert = require('node:assert/strict');
const {chromium} = require('playwright');
const path = require('node:path');

let browser;
before(async () => {
    browser = await chromium.launch({executablePath: process.env.PRISM_TEST_CHROMIUM_PATH || '/usr/bin/chromium', args: ['--no-sandbox']});
});
after(async () => { await browser?.close(); });

async function fixture(tree, check) {
    const page = await browser.newPage();
    page.setDefaultTimeout(8000);
    try {
        await page.setContent(`
            <form id="experimentForm">
                <details open>
                    <summary>타기팅 규칙</summary>
                    <div id="targetingRulesContainer"><div class="rule-item"><div><input name="targetingRules[].expression"></div></div></div>
                    <section id="targetingPreview" hidden>
                        <textarea id="targetingSample">{}</textarea><button type="button" id="previewTargeting">preview</button>
                        <p id="targetingPreviewResult"></p>
                    </section>
                </details>
                <button type="submit">저장</button>
                <script data-targeting-attributes-url="/attributes" data-targeting-preview-url="/preview"></script>
            </form>`);
        const expression = 'prism:v1:' + JSON.stringify(tree);
        await page.locator('input[name*=".expression"]').fill(expression);
        await page.evaluate(() => { window.fetch = async () => ({ok: true, json: async () => []}); });
        await page.addScriptTag({path: path.resolve(__dirname, '../../main/resources/static/js/targeting-editor.js')});
        const saved = async () => {
            await page.evaluate(() => document.getElementById('experimentForm').dispatchEvent(new Event('submit', {bubbles: true, cancelable: true})));
            const raw = await page.locator('input[name*=".expression"]').inputValue();
            return JSON.parse(raw.slice('prism:v1:'.length));
        };
        await check(page, saved);
    } finally { await page.close(); }
}

for (const [name, value] of [['LF', 'first\nsecond'], ['CRLF', 'first\r\nsecond'], ['CR', 'first\rsecond']]) {
    test(`saving an untouched ${name} string preserves the original value`, async () => {
        const tree = {attribute: 'message', op: 'eq', value};
        await fixture(tree, async (_page, saved) => assert.deepEqual(await saved(), tree));
    });
}

test('changing another condition preserves an untouched CRLF string', async () => {
    const tree = {all: [{attribute: 'message', op: 'eq', value: 'first\r\nsecond'}, {attribute: 'age', op: 'gte', value: 20}]};
    await fixture(tree, async (page, saved) => {
        await page.getByRole('textbox', {name: '조건 값', exact: true}).nth(1).fill('21');
        assert.deepEqual(await saved(), {all: [tree.all[0], {...tree.all[1], value: 21}]});
    });
});

test('an edited string supports line breaks and survives advanced and visual editing', async () => {
    await fixture({attribute: 'message', op: 'eq', value: 'old'}, async (page, saved) => {
        await page.getByRole('textbox', {name: '조건 값', exact: true}).fill('new\nvalue');
        assert.equal((await saved()).value, 'new\nvalue');
        await page.getByRole('button', {name: '고급 입력', exact: true}).click();
        await page.getByRole('button', {name: '조건 편집', exact: true}).click();
        assert.equal((await saved()).value, 'new\nvalue');
    });
});

test('line breaks in attribute names retain the complete advanced expression', async () => {
    const tree = {attribute: 'profile\nname', op: 'eq', value: 'KR'};
    await fixture(tree, async (page, saved) => {
        assert.equal(await page.locator('input[name*=".expression"]').isVisible(), true);
        assert.deepEqual(await saved(), tree);
    });
});

test('removing the last rule hides the preview and adding a rule restores it', async () => {
    await fixture({attribute: 'country', op: 'eq', value: 'KR'}, async page => {
        const preview = page.locator('#targetingPreview');
        assert.equal(await preview.isVisible(), true);
        await page.locator('.rule-item').evaluate(row => row.remove());
        await preview.waitFor({state: 'hidden'});
        await page.locator('#targetingRulesContainer').evaluate(container => {
            const row = document.createElement('div');
            row.className = 'rule-item';
            row.innerHTML = '<div><input name="targetingRules[].expression"></div>';
            container.append(row);
        });
        await preview.waitFor({state: 'visible'});
    });
});

test('preview skips empty form rows and displays the original rule number', async () => {
    const tree = {attribute: 'country', op: 'eq', value: 'KR'};
    await fixture(tree, async page => {
        await page.evaluate(() => {
            const empty = document.createElement('div');
            empty.className = 'rule-item';
            empty.innerHTML = '<div><input name="targetingRules[].expression"></div>';
            empty.querySelector('input').value = ' \u001c\u00a0';
            document.getElementById('targetingRulesContainer').prepend(empty);
            window.fetch = async (_url, request) => {
                window.previewExpressions = JSON.parse(request.body).expressions;
                return {ok: true, json: async () => ({matched: true, rules: window.previewExpressions.map(() => true)})};
            };
        });
        const preview = page.locator('#previewTargeting');
        const result = page.locator('#targetingPreviewResult');
        await preview.click();
        assert.deepEqual(await page.evaluate(() => window.previewExpressions), ['prism:v1:' + JSON.stringify(tree)]);
        assert.equal(await result.innerText(), '타기팅 일치 · 규칙 2: 일치');
        await page.locator('.rule-item').last().evaluate(row => row.remove());
        await preview.click();
        assert.deepEqual(await page.evaluate(() => window.previewExpressions), []);
        assert.equal(await result.innerText(), '타기팅 규칙 없음');
    });
});

test('save opens a collapsed rule and focuses each invalid field in order', async () => {
    const tree = {all: [{attribute: 'country', op: 'eq', value: 'KR'}, {attribute: 'age', op: 'gte', value: 20}]};
    await fixture(tree, async (page, saved) => {
        const attr = page.getByRole('combobox', {name: '속성 이름'}).first();
        const value = page.getByRole('textbox', {name: '조건 값'}).nth(1);
        await attr.fill('');
        await value.fill('bad number');
        await page.locator('summary').click();
        await page.getByRole('button', {name: '저장'}).click();
        assert.equal(await attr.evaluate(el => el === document.activeElement), true);
        assert.equal(await page.getByRole('status').innerText(), '속성 이름을 확인하세요.');
        await attr.fill('country');
        await page.getByRole('button', {name: '저장'}).click();
        assert.equal(await value.evaluate(el => el === document.activeElement), true);
        assert.equal(await value.getAttribute('aria-invalid'), 'true');
        await value.fill('1e-1025');
        await page.getByRole('button', {name: '저장'}).click();
        assert.equal(await value.evaluate(el => el === document.activeElement), true);
        assert.match(await page.getByRole('status').innerText(), /숫자/);
        await value.fill('21');
        assert.deepEqual(await saved(), {all: [tree.all[0], {...tree.all[1], value: 21}]});
        assert.equal(await value.getAttribute('aria-invalid'), null);
    });
});

test('edits clear the preview and supersede outstanding success and failure responses', async () => {
    await fixture({all: [{attribute: 'country', op: 'eq', value: 'KR'}]}, async page => {
        await page.evaluate(() => {
            window.fetch = () => new Promise((resolve, reject) => {
                window.finishPreview = () => resolve({ok: true, json: async () => ({matched: true, rules: [true]})});
                window.failPreview = () => reject(new Error('late failure'));
            });
        });
        const preview = page.locator('#previewTargeting');
        const result = page.locator('#targetingPreviewResult');
        const checkMatch = async () => {
            await preview.click();
            await page.evaluate(() => window.finishPreview());
            assert.match(await result.innerText(), /타기팅 일치/);
        };
        await checkMatch();
        await page.locator('#targetingSample').fill('{"country":"JP"}');
        assert.equal(await result.innerText(), '');

        await preview.click();
        await page.getByRole('textbox', {name: '조건 값'}).fill('JP');
        await page.evaluate(() => window.finishPreview());
        assert.equal(await result.innerText(), '');

        await preview.click();
        await page.getByRole('button', {name: '+ 하위 조건'}).click();
        await page.evaluate(() => window.failPreview());
        assert.equal(await result.innerText(), '');

        await page.getByRole('button', {name: '고급 입력'}).click();
        await checkMatch();
        await page.locator('input[name*=".expression"]').fill("country == 'KR'");
        assert.equal(await result.innerText(), '');
    });
});
