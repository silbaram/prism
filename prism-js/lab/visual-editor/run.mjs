// Repository-only experiment. No Prism credentials, service, or real checkout traffic.
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { existsSync } from 'node:fs'
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { build } from 'esbuild'
import { chromium } from 'playwright-core'
import { original, suggestion, target } from './heading.js'

const dir = fileURLToPath(new URL('.', import.meta.url))
const output = new URL('../../../build/visual-editor/', import.meta.url)
const file = name => new URL(name, output)
const read = name => readFile(new URL(name, import.meta.url), 'utf8')
await mkdir(output, { recursive: true })

async function bundle(options) {
  const result = await build({ absWorkingDir: dir, bundle: true, write: false, platform: 'browser',
    jsx: 'automatic', minify: true, charset: 'utf8', ...options })
  return result.outputFiles[0].text
}

// Generate a single offline page. Only the bundled application script is authorized.
const app = await bundle({ entryPoints: ['preview.js'] })
assert.doesNotMatch(app, /<\/script|X-Prism-Api-Key/i)
const template = await read('preview.html')
const digest = text => createHash('sha256').update(text).digest('base64')
const html = template.replace('__STYLE__', digest(template.match(/<style>(.*?)<\/style>/s)[1]))
  .replace('__HASH__', digest(app))
  .replace('__APP__', () => app)
await writeFile(file('preview.html'), html)
console.log('Local demo:', fileURLToPath(file('preview.html')))

// Compare the unchanged checkout with a one-time React binding in memory only.
const checkout = await read('../../example/checkout.jsx')
const literal = '<h1>' + original + '</h1>'
assert.equal(checkout.split(literal).length, 2, 'Checkout changed. Recheck the lab target.')
const bind = source => source.replace(literal, '<h1>{root.dataset.heading}</h1>')
const drift = checkout.replace(literal, '<div>' + literal + '</div>')
const variants = {}
const sources = { late: checkout, drift, bound: bind(checkout), boundDrift: bind(drift) }
for (const [name, contents] of Object.entries(sources)) {
  variants[name] = await bundle({ stdin: { contents, resolveDir: dir, loader: 'jsx' } })
}
variants.early = variants.late
const patch = await bundle({ stdin: { resolveDir: dir, contents:
  "import { previewHeading } from './heading.js'; window.previewHeading = previewHeading" } })
const executablePath = process.env.CHROME_BIN || ['/usr/bin/chromium', '/usr/bin/google-chrome'].find(existsSync)
const browser = await chromium.launch({ executablePath })
const errors = []
const widths = [390, 1280]
const delay = 150
const results = []
async function pageAt(width) {
  const page = await browser.newPage({ viewport: { width, height: 860 } })
  page.setDefaultTimeout(5000)
  page.on('pageerror', error => errors.push(error.message))
  page.on('console', message => { if (message.type() === 'error') errors.push(message.text()) })
  return page
}

async function checkDemo(width) {
  const page = await pageAt(width)
  const url = 'https://preview.test/'
  await page.route('**/*', route => {
    if (route.request().url() === url) return route.fulfill({ contentType: 'text/html', body: html })
    errors.push(route.request().url())
    return route.abort()
  })
  await page.goto(url)
  await page.waitForFunction(text => document.querySelector('main h1')?.textContent === text, suggestion)
  await page.screenshot({ path: fileURLToPath(file('preview-' + width + '.png')), fullPage: true })
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
  assert.ok(await page.locator('main button').isDisabled())
  await page.locator('#undo').click()
  assert.equal(await page.locator(target).textContent(), original)
  await page.locator(target).click()
  assert.ok(await page.locator('#copy').evaluate(el => el === document.activeElement))
  await page.locator('#copy').fill('주문 내용을 확인해 주세요')
  await page.locator('[type=submit]').click()
  assert.equal(await page.locator(target).textContent(), '주문 내용을 확인해 주세요')
  await page.close()
}

async function measure(width, mode) {
  const page = await pageAt(width)
  const calls = []
  await page.route('**/*', route => {
    const req = route.request()
    const { origin, pathname } = new URL(req.url())
    if (origin === 'https://checkout.test') {
      if (pathname === '/') return route.fulfill({ contentType: 'text/html', body:
        '<!doctype html><meta charset="utf-8"><div id="root" data-track="true" data-layout="standard" data-heading="' +
        suggestion + '"></div><script src="/patch.js"></script><script src="/checkout.js"></script>' })
      if (pathname === '/patch.js' || pathname === '/checkout.js') return route.fulfill({
        contentType: 'text/javascript', body: pathname === '/patch.js' ? patch : variants[mode] })
      if (req.method() === 'POST' && ['/shown', '/purchase'].includes(pathname)) {
        calls.push(pathname)
        return route.fulfill({ body: pathname === '/shown' ? 'shown' : 'purchased' })
      }
    }
    errors.push(req.url())
    return route.abort()
  })
  await page.addInitScript(({ mode, delay, suggestion }) => {
    // Observe the rendered text independently of the stricter editor selector.
    const title = () => document.querySelector('#root main h1')
    const trace = window.trace = { frames: [] }
    const send = window.fetch
    window.fetch = (url, ...options) => {
      if (url === 'shown') trace.shown = title()?.textContent
      return send(url, ...options)
    }
    const observer = new MutationObserver(() => {
      if (!title()) return
      observer.disconnect()
      const start = performance.now()
      function apply() {
        window.restore = window.previewHeading({ heading: suggestion })
        trace.applied = Boolean(window.restore)
        trace.elapsed = performance.now() - start
      }
      if (mode === 'late') setTimeout(apply, delay)
      if (mode === 'early' || mode === 'drift') apply()
      function sample() {
        const text = title()?.textContent
        trace.frames.push(text)
        if (text !== suggestion && trace.applied !== false) requestAnimationFrame(sample)
      }
      requestAnimationFrame(sample)
    })
    observer.observe(document, { childList: true, subtree: true })
  }, { mode, delay, suggestion })
  await page.goto('https://checkout.test/')
  const expected = mode === 'drift' ? original : suggestion
  await page.waitForFunction(text => window.trace.frames.at(-1) === text, expected)
  await page.locator('main button').click()
  await page.waitForFunction(() => document.querySelector('output').textContent === 'purchased')
  assert.deepEqual(calls, ['/shown', '/purchase'])
  assert.equal(await page.locator('main h1').textContent(), expected)
  const trace = await page.evaluate(() => window.trace)
  assert.ok([original, suggestion].includes(trace.shown))
  if (mode === 'bound' || mode === 'boundDrift') {
    assert.equal(trace.shown, suggestion)
    assert.deepEqual(trace.frames, [suggestion])
  } else if (mode === 'drift') {
    assert.equal(trace.applied, false)
    assert.equal(trace.shown, original)
  } else {
    assert.equal(trace.applied, true)
    assert.equal(await page.evaluate(() => window.restore()), true)
    assert.equal(await page.locator(target).textContent(), original)
  }
  results.push({ width, mode, originalFrames: mode === 'drift' ? null : trace.frames.filter(text => text === original).length,
    exposedOriginal: trace.shown === original, patchMs: trace.applied ? Math.round(trace.elapsed) : null })
  await page.close()
}

async function checkSafety() {
  const page = await pageAt(390)
  await page.setContent('<div id="root"><main><h1>주문 요약</h1><button>USD 32.50</button></main></div>')
  await page.addScriptTag({ content: patch })
  const checks = await page.evaluate(({ target, suggestion }) => {
    const main = document.querySelector('main')
    const title = document.querySelector(target)
    const apply = window.previewHeading
    const run = () => apply({ heading: suggestion })
    const before = main.outerHTML
    const rejected = [
      { heading: '<img src=x onerror="window.ran=true">' },
      { heading: suggestion, selector: 'button' },
      { heading: suggestion, style: 'display:none' },
      { heading: suggestion, script: 'window.ran=true' },
      { heading: 'x'.repeat(33) }, { heading: '  ' }, { heading: 1 }
    ].every(input => apply(input) === null) && !window.ran && before === main.outerHTML
    const clone = title.cloneNode(true)
    main.prepend(clone)
    const duplicate = run() === null
    clone.remove()
    const wrapper = document.createElement('div')
    main.prepend(wrapper)
    wrapper.append(title)
    const moved = run() === null
    wrapper.replaceWith(title)
    const restore = run()
    const rollback = restore() && !restore() && main.outerHTML === before
    const stale = run()
    title.textContent = '매진된 상품입니다'
    const changed = !stale() && run() === null && title.textContent === '매진된 상품입니다'
    title.replaceWith(clone)
    const detached = run()
    clone.replaceWith(title)
    const remount = !detached() && title.textContent === '매진된 상품입니다'
    return { rejected, duplicate, moved, rollback, changed, remount }
  }, { target, suggestion })
  assert.ok(Object.values(checks).every(Boolean), JSON.stringify(checks))
  await page.close()
  return checks
}

try {
  const checks = await checkSafety()
  for (const width of widths) {
    await checkDemo(width)
    for (let n = 0; n < 5; n++) {
      for (const mode of ['late', 'early', 'drift', 'bound', 'boundDrift']) await measure(width, mode)
    }
  }
  assert.deepEqual(errors, [])
  const report = { browser: browser.version(), delay, checks, results }
  await writeFile(file('results.json'), JSON.stringify(report, null, 2) + '\n')
  console.table(results)
  console.log(checks)
} finally {
  await browser.close()
}
