// Opt-in browser regression against a disposable Prism Admin instance.
const {test, before, after} = require('node:test');
const assert = require('node:assert/strict');
const {randomUUID} = require('node:crypto');
const {chromium} = require('playwright');

const base = process.env.PRISM_TEST_ADMIN_BASE_URL?.replace(/\/+$/, '');
const options = {skip: base ? false : 'Set PRISM_TEST_ADMIN_BASE_URL to a disposable Prism Admin instance'};
let browser;

before(async () => {
    if (!base) return;
    assert.ok(process.env.PRISM_TEST_ADMIN_USERNAME && process.env.PRISM_TEST_ADMIN_PASSWORD,
        'Set the test Admin credentials in PRISM_TEST_ADMIN_USERNAME and PRISM_TEST_ADMIN_PASSWORD');
    browser = await chromium.launch({
        executablePath: process.env.PRISM_TEST_CHROMIUM_PATH || '/usr/bin/chromium',
        args: ['--no-sandbox']
    });
});
after(async () => { await browser?.close(); });

async function open(page, url) {
    const response = await page.goto(url, {waitUntil: 'domcontentloaded'});
    assert.equal(response.status(), 200, url);
}

function csrf(page) {
    return page.locator('input[name="_csrf"]').first().getAttribute('value');
}

async function respondToSubmit(page, url, button) {
    const [response] = await Promise.all([
        page.waitForResponse(r => r.url() === url && r.request().method() === 'POST'),
        page.getByRole('button', {name: button, exact: true}).click()
    ]);
    return response.status();
}

async function withDraft(t, run) {
    const page = await browser.newPage();
    t.after(() => page.close());
    // These checks exercise the local form and server, independent of the stylesheet CDN.
    await page.route('https://cdn.jsdelivr.net/**', route => route.abort());
    await open(page, base + '/login');
    const login = await page.request.post(base + '/login', {maxRedirects: 0, form: {
        username: process.env.PRISM_TEST_ADMIN_USERNAME,
        password: process.env.PRISM_TEST_ADMIN_PASSWORD,
        _csrf: await csrf(page)
    }});
    assert.equal(login.status(), 302);
    assert.ok(!login.headers().location.includes('error'));

    await open(page, base + '/admin/experiments/new');
    const key = 'qa-browser-' + randomUUID();
    const create = await page.request.post(base + '/admin/experiments', {maxRedirects: 0, form: {
        key, goalEventName: 'purchase', status: 'DRAFT',
        'variants[0].name': 'A', 'variants[0].weight': '50',
        'variants[1].name': 'B', 'variants[1].weight': '50',
        _csrf: await csrf(page)
    }});
    assert.equal(create.status(), 302);
    await open(page, base + '/admin/experiments?keyword=' + encodeURIComponent(key));
    const draft = page.locator('tr').filter({has: page.getByText(key, {exact: true})});
    const detail = new URL(await draft.getByRole('link', {name: '상세/통계'}).getAttribute('href'), base).href;
    const deleteUrl = new URL(await draft.locator('form').getAttribute('action'), base).href;

    try {
        await open(page, detail);
        const qaUrl = new URL(await page.getByRole('link', {name: 'QA 배정', exact: true}).getAttribute('href'), detail).href;
        await run(page, qaUrl);
    } finally {
        await open(page, detail);
        const removed = await page.request.post(deleteUrl, {maxRedirects: 0, form: {_csrf: await csrf(page)}});
        assert.equal(removed.status(), 302, 'temporary QA draft cleanup');
    }
}

async function editUrl(page, qaUrl) {
    return new URL(await page.getByRole('link', {name: '수정', exact: true}).getAttribute('href'), qaUrl).href;
}

function tomorrow() {
    return new Date(Date.now() + 24 * 60 * 60 * 1000).toISOString().slice(0, 16);
}

test('QA user ID retains leading LF, CRLF and CR across creation and editing', options, async t => {
    await withDraft(t, async (page, qaUrl) => {
        const userId = '\nqa\r\nmember\rend';
        await open(page, qaUrl);
        await page.locator('#qa-user-id').fill(userId);
        await page.locator('#qa-variant').selectOption('A');
        await page.locator('#qa-expiry').fill(tomorrow());
        assert.equal(await respondToSubmit(page, qaUrl, '등록'), 400);
        await page.getByRole('alert').filter({hasText: 'JSON 문자열 형식으로 입력하세요'}).waitFor();

        await page.locator('#qa-user-id-format').selectOption('JSON');
        await page.locator('#qa-user-id').fill(JSON.stringify(userId));
        assert.equal(await respondToSubmit(page, qaUrl, '등록'), 302);
        await open(page, qaUrl);
        const edit = await editUrl(page, qaUrl);
        await open(page, edit);
        assert.equal(await page.locator('#qa-user-id-format').inputValue(), 'JSON');
        assert.equal(JSON.parse(await page.locator('#qa-user-id').inputValue()), userId);
        await page.locator('#qa-variant').selectOption('B');
        assert.equal(await respondToSubmit(page, edit.replace(/\/edit$/, ''), '수정 저장'), 302);

        await open(page, edit);
        assert.equal(JSON.parse(await page.locator('#qa-user-id').inputValue()), userId);
        assert.equal(await page.locator('#qa-variant').inputValue(), 'B');
    });
});

test('a millisecond QA expiry can be changed to a whole second in Chromium', options, async t => {
    await withDraft(t, async (page, qaUrl) => {
        const minute = tomorrow();
        await open(page, qaUrl);
        const seeded = await page.request.post(qaUrl, {maxRedirects: 0, form: {
            userId: 'qa-millisecond-expiry', variant: 'A', expiresAt: minute + ':03.123', _csrf: await csrf(page)
        }});
        assert.equal(seeded.status(), 302);
        await open(page, qaUrl);
        const edit = await editUrl(page, qaUrl);
        await open(page, edit);
        const expiry = page.locator('#qa-expiry');
        assert.equal(await expiry.inputValue(), minute + ':03.123');
        await expiry.fill(minute);
        assert.equal(await expiry.evaluate(input => input.validity.stepMismatch), false);
        assert.equal(await respondToSubmit(page, edit.replace(/\/edit$/, ''), '수정 저장'), 302);

        await open(page, edit);
        assert.equal(await expiry.inputValue(), minute);
    });
});

test('QA assignments keep labels and actions on narrow screens', options, async t => {
    await withDraft(t, async (page, qaUrl) => {
        await open(page, qaUrl);
        const userId = 'qa-' + 'long-id-'.repeat(23);
        const created = await page.request.post(qaUrl, {maxRedirects: 0, form: {
            userId, variant: 'A', expiresAt: tomorrow(), _csrf: await csrf(page)
        }});
        assert.equal(created.status(), 302);
        await open(page, qaUrl);
        const table = page.locator('main table');
        for (const width of [1440, 768, 390]) {
            await page.setViewportSize({width, height: 850});
            const layout = await table.evaluate(el => ({
                fits: el.parentElement.scrollWidth <= el.parentElement.clientWidth &&
                    document.documentElement.scrollWidth <= window.innerWidth,
                labels: Array.from(el.tBodies[0].rows[0].cells, cell => getComputedStyle(cell, '::before').content),
                columns: Array.from(el.tHead.rows[0].cells, cell => cell.textContent.trim())
            }));
            assert.ok(layout.fits, 'overflow at ' + width);
            if (width === 390) {
                layout.columns.forEach((column, i) => assert.ok(layout.labels[i].includes(column), column));
                await table.getByRole('link', {name: '수정'}).click();
                assert.equal(await page.locator('#qa-user-id').inputValue(), userId);
            }
        }
    });
});
