// Run after :prism-admin:bootJar. All requests, including ECharts, are served from local fixtures.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {readFileSync} = require('node:fs');
const path = require('node:path');
const {chromium} = require('playwright');

const resources = path.resolve(__dirname, '../../main/resources');
const jar = path.resolve(__dirname, '../../../build/libs/prism-admin.jar');

function bundle() {
    return execFileSync('python3', ['-c', [
        'import io,sys,zipfile',
        'app=zipfile.ZipFile(sys.argv[1])',
        'lib=next(p for p in app.namelist() if p.startswith("BOOT-INF/lib/echarts-") and p.endswith(".jar"))',
        'z=zipfile.ZipFile(io.BytesIO(app.read(lib)))',
        'sys.stdout.buffer.write(z.read(next(p for p in z.namelist() if p.endswith("/dist/echarts.min.js"))))'
    ].join('\n'), jar], {maxBuffer: 8 * 1024 * 1024});
}

test('daily fitting, manual zoom, end labels and the daily table stay in sync', async t => {
    const browser = await chromium.launch({executablePath: process.env.PRISM_TEST_CHROMIUM_PATH || '/usr/bin/chromium'});
    t.after(() => browser.close());
    const page = await browser.newPage({viewport: {width: 390, height: 850}});
    page.setDefaultTimeout(6000);
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    const template = readFileSync(path.join(resources, 'templates/experiment/conversion-charts.html'), 'utf8');
    const fragment = template.slice(template.indexOf('<div'), template.indexOf('<script'));
    const body = `<section>${fragment.replace(/th:data-url="[^"]+"/, 'data-url="/trends"')
        .replace(/th:data-library="[^"]+"/, 'data-library="/echarts.js"')}</div>
        <table>
        <tr data-exposed="20" data-converted="2" data-rate="10" data-control="false"><th>A</th></tr>
        <tr data-exposed="20" data-converted="0" data-rate="0" data-control="true"><th>B</th></tr>
        </table></section><script type="module" src="/conversion-charts.mjs"></script>`;
    const series = ['A', 'B'].map((variant, index) => ({variant, points: Array.from({length: 20}, (_, i) => ({
        day: '2026-02-' + String(i + 1).padStart(2, '0'), exposed: 1, cohortConverted: !index && i < 2 ? 1 : 0,
        cumulativeExposed: i + 1, cumulativeConverted: index ? 0 : Math.min(i + 1, 2)
    }))}));
    const library = bundle();
    let queries = 0;
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.pathname === '/') return route.fulfill({body, contentType: 'text/html; charset=utf-8'});
        if (url.pathname === '/trends') {
            queries++;
            return route.fulfill({json: series});
        }
        if (url.pathname === '/echarts.js') return route.fulfill({body: library, contentType: 'application/javascript'});
        if (!['/conversion-series.mjs', '/conversion-charts.mjs'].includes(url.pathname)) return route.abort();
        return route.fulfill({path: path.join(resources, 'static/js', url.pathname), contentType: 'application/javascript'});
    });
    await page.goto('http://prism.test/');
    const impact = page.locator('.prism-impact');
    await impact.waitFor();
    assert.match(await impact.innerText(), /대조군 B/);
    assert.match(await impact.innerText(), /\+10\.00%p/);
    assert.match(await impact.innerText(), /상대 증감률.*—/s);
    await page.locator('[data-view=daily]').click();
    await page.locator('[data-days="90"]').click();
    const plot = page.locator('.prism-chart-plot');
    const bounds = () => plot.evaluate(el => {
        const {startValue, endValue} = echarts.getInstanceByDom(el).getOption().dataZoom[0];
        return [startValue, endValue];
    });
    assert.deepEqual(await bounds(), [70, 89]);
    await page.locator('summary').click();
    await page.waitForFunction(() => document.querySelectorAll('#conversion-charts tbody tr').length === 180);
    const table = await page.locator('#conversion-charts tbody').elementHandle();
    await page.locator('.prism-chart-legend button').first().click();
    assert.ok(await table.evaluate(el => el.isConnected));
    await plot.evaluate(el => echarts.getInstanceByDom(el).dispatchAction({type: 'dataZoom', startValue: 72, endValue: 80}));
    await page.locator('[data-view=cumulative]').click();
    assert.deepEqual(await bounds(), [72, 80]);
    assert.match(await page.locator('.prism-visible-period').innerText(), /2026\.02\.11/);
    assert.match(await plot.textContent(), /11명/);
    await page.locator('select').selectOption('cumulativeConverted');
    assert.match(await plot.textContent(), /0명/);
    await page.locator('[data-view=daily]').click();
    assert.deepEqual(await bounds(), [72, 80]);
    assert.equal(queries, 1);
    assert.deepEqual(errors, []);
});

test('funnel denominator changes rates and gaps but preserves the original drop-off cohort', async t => {
    const browser = await chromium.launch({executablePath: process.env.PRISM_TEST_CHROMIUM_PATH || '/usr/bin/chromium'});
    t.after(() => browser.close());
    const page = await browser.newPage();
    page.setDefaultTimeout(6000);
    const template = readFileSync(path.join(resources, 'templates/experiment/funnel.html'), 'utf8');
    const start = template.lastIndexOf('<section', template.indexOf('id="funnel-comparison"'));
    const panel = template.slice(start, template.indexOf('</section>', start) + '</section>'.length);
    function group(name, users) {
        const stages = users.map((n, i) => `<tr data-users="${n}"
            ${users[0] ? `data-first="${n / users[0] * 100}"` : ''}
            ${users[i - 1] ? `data-previous="${n / users[i - 1] * 100}"` : ''}>
            <td data-step-name>Step ${i + 1}</td>
            <td><a data-reached href="/reached/${name}/${i + 1}"></a></td>
            <td><a data-missing href="/missing/${name}/${i + 2}"></a></td>
        </tr>`).join('');
        return `<section data-funnel-group data-control="${name === 'B'}"><h3>${name}</h3><table>${stages}</table></section>`;
    }
    const body = panel + group('A', [100, 40, 20]) + group('B', [100, 80, 30]) + group('C', [0, 0, 0]) +
        '<script type="module" src="/funnel-comparison.mjs"></script>';
    await page.route('**/*', route => {
        const url = new URL(route.request().url());
        if (url.pathname === '/') return route.fulfill({body, contentType: 'text/html; charset=utf-8'});
        if (!['/conversion-series.mjs', '/funnel-comparison.mjs'].includes(url.pathname)) return route.abort();
        return route.fulfill({path: path.join(resources, 'static/js', url.pathname), contentType: 'application/javascript'});
    });
    await page.goto('http://prism.test/');
    const rows = page.locator('.prism-funnel-steps > div:last-child .prism-funnel-row');
    const a = rows.first();
    assert.equal(await a.locator('.prism-funnel-rate').textContent(), '20.00%');
    assert.equal(await a.locator('.prism-gap').textContent(), '−10.00%p');
    const drop = await a.locator('.prism-lost').elementHandle();
    await page.locator('[data-base=previous]').click();
    assert.equal(await a.locator('.prism-funnel-rate').textContent(), '50.00%');
    assert.equal(await rows.nth(1).locator('.prism-funnel-rate').textContent(), '37.50%');
    assert.equal(await a.locator('.prism-gap').textContent(), '+12.50%p');
    assert.equal(await rows.last().locator('.prism-funnel-rate').textContent(), '—');
    assert.equal(await rows.last().locator('.prism-lost').getAttribute('href'), null);
    assert.ok(await drop.evaluate(a => a.isConnected && a.pathname === '/missing/A/3'));
    assert.equal(await drop.textContent(), '이탈 20명 · 50.00%');
});
