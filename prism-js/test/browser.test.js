import { test, before, after } from 'node:test'
import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { chromium } from 'playwright-core'
import { build } from 'esbuild'

let browser, bundle
before(async () => {
  const executablePath = process.env.CHROME_BIN || ['/usr/bin/google-chrome', '/usr/bin/chromium'].find(existsSync)
  browser = await chromium.launch({ executablePath })
  const { outputFiles } = await build({
    bundle: true, write: false, platform: 'browser',
    stdin: { resolveDir: process.cwd(), contents: `
      import { observePrism } from '@silbaram/prism/browser'
      window.watch = (overrides = {}) => observePrism({
        view: {viewId: 'opaque', routes: ['/home', '/items/:id', '/cart']},
        element: document.querySelector('button'), endpoint: '/collect', ...overrides
      })
      window.results = []
      window.originalPush = history.pushState
      window.tracker = watch({onResult: (...args) => results.push(args)})
    ` }
  })
  bundle = outputFiles[0].text
  assert.doesNotMatch(bundle, /X-Prism-Api-Key|\/v1\/|node:crypto|configVersion|exposureEventId/)
})
after(() => browser?.close())

async function fixture(t, respond = () => 'ACCEPTED') {
  const page = await browser.newPage()
  page.setDefaultTimeout(5000)
  const errors = [], calls = []
  page.on('pageerror', error => errors.push(error.message))
  t.after(async () => { await page.close(); assert.deepEqual(errors, []) })
  await page.route('https://shop.test/**', async route => {
    const req = route.request()
    if (req.method() === 'GET') return route.fulfill({ contentType: 'text/html',
      body: '<div style="height:200vh"></div><button>checkout</button>' })
    const body = req.postDataJSON()
    calls.push(body)
    assert.equal(req.url(), 'https://shop.test/collect')
    assert.equal(req.headers().referer, undefined)
    const status = respond(body, calls.length)
    if (status === 'OFFLINE') return route.abort()
    await route.fulfill({ json: { status } })
  })
  await page.goto('https://shop.test/home?email=private#secret')
  await page.addScriptTag({ content: bundle })
  const settle = () => page.evaluate(() => new Promise(resolve =>
    requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(() => resolve())))))
  const wait = n => page.waitForFunction(n => results.length === n, n)
  return { page, calls, settle, wait }
}

test('consent and actual visibility gate exposure, SPA navigation sends only allowed templates', async t => {
  const { page, calls, settle, wait } = await fixture(t)
  await page.evaluate(() => document.querySelector('button').scrollIntoView())
  await settle()
  assert.equal(calls.length, 0)
  assert.equal(await page.evaluate(() => history.pushState === originalPush), true)
  await page.evaluate(() => {
    scrollTo(0, 0)
    tracker.setConsent(true)
    tracker.setConsent(true)
  })
  await settle()
  assert.equal(calls.length, 0)
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { configurable: true, value: true })
    document.dispatchEvent(new Event('visibilitychange'))
    document.querySelector('button').scrollIntoView()
  })
  await settle()
  assert.equal(calls.length, 0)
  await page.evaluate(() => {
    delete document.hidden
    document.dispatchEvent(new Event('visibilitychange'))
  })
  await wait(2)
  await page.evaluate(() => {
    history.replaceState({}, '', '/home?token=secret')
    history.pushState({}, '', '/items/123?key=secret')
    history.replaceState({}, '', '/items/123#token')
    history.pushState({}, '', '/items/456')
    history.pushState({}, '', '/private/address')
    history.pushState({}, '', '/cart')
  })
  await wait(5)
  await page.evaluate(() => history.go(-2))
  await wait(6)
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { configurable: true, value: true })
    document.dispatchEvent(new Event('visibilitychange'))
    history.pushState({}, '', '/cart')
    history.pushState({}, '', '/home')
  })
  await settle()
  assert.equal(calls.length, 6)
  await page.evaluate(() => {
    delete document.hidden
    document.dispatchEvent(new Event('visibilitychange'))
    document.dispatchEvent(new Event('visibilitychange'))
    tracker.setConsent(true)
  })
  await wait(7)
  assert.deepEqual(calls.map(it => it.type === 'exposure' ? it.type : it.path),
    ['exposure', '/home', '/items/:id', '/items/:id', '/cart', '/items/:id', '/home'])
  assert.doesNotMatch(JSON.stringify(calls), /secret|private|email|token|items\/\d/)
  const pages = calls.slice(1)
  assert.ok(pages.every(it => it.entryPath === '/home' && it.sessionId === pages[0].sessionId))
  assert.equal(new Set(pages.map(it => it.eventId)).size, pages.length)
  assert.ok(pages.every((it, i) => it.timestamp > calls[i].timestamp))
  await page.evaluate(() => {
    tracker.setConsent(false)
    history.pushState({}, '', '/cart')
  })
  await settle()
  assert.equal(calls.length, 7)
  assert.equal(await page.evaluate(() => history.pushState === originalPush), true)
  await page.evaluate(() => tracker.setConsent(true))
  await wait(9)
  assert.equal(calls.at(-1).entryPath, '/cart')
  assert.notEqual(calls.at(-1).sessionId, pages[0].sessionId)
  await page.evaluate(() => {
    tracker.stop()
    tracker.setConsent(true)
    history.pushState({}, '', '/home')
  })
  await settle()
  assert.equal(calls.length, 9)
})

test('Unicode routes preserve the original entry template and never expose decoded IDs', async t => {
  const { page, calls, wait } = await fixture(t)
  await page.evaluate(() => {
    history.replaceState({}, '', '/상품/고객123?token=secret')
    window.tracker = watch({
      view: { viewId: 'korean', routes: ['/상품/:id', '/%EA%B2%B0%EC%A0%9C', '/cart', '/orders/private'] },
      consent: true, onResult: (...args) => results.push(args)
    })
    document.querySelector('button').scrollIntoView()
  })
  await wait(2)
  await page.evaluate(() => {
    history.pushState({}, '', '/orders%2Fprivate')
    history.pushState({}, '', '/상품/%E0%A4%A')
    history.pushState({}, '', '/결제')
    history.pushState({}, '', '/cart')
  })
  await wait(4)
  const pages = calls.slice(1)
  assert.deepEqual(pages.map(event => event.path), ['/상품/:id', '/%EA%B2%B0%EC%A0%9C', '/cart'])
  assert.ok(pages.every(event => event.entryPath === '/상품/:id'))
  assert.doesNotMatch(JSON.stringify(calls), /고객|secret|private|%EA%B3%A0/)
})

test('retry keeps exposure ahead of pages and preserves original event identifiers and times', async t => {
  const { page, calls, wait } = await fixture(t, (_, n) => ['OFFLINE', 'DUPLICATE', 'RETRY', 'QUEUED'][n - 1])
  await page.evaluate(() => {
    document.querySelector('button').scrollIntoView()
    tracker.setConsent(true)
    window.other = watch({ consent: true })
  })
  await wait(2)
  assert.deepEqual(calls.map(it => it.type), ['exposure', 'exposure', 'page_view', 'page_view'])
  assert.deepEqual(calls[0], calls[1])
  assert.deepEqual(calls[2], calls[3])
  assert.deepEqual(await page.evaluate(() => results), [['exposure', 'DUPLICATE'], ['page_view', 'QUEUED']])
})

test('withdrawal cancels pending delivery and cross-origin collection is forbidden', async t => {
  const { page, calls } = await fixture(t, () => 'RETRY')
  await assert.rejects(page.evaluate(() => watch({ endpoint: '//elsewhere.test/events' })), /same-origin/)
  const response = page.waitForResponse('https://shop.test/collect')
  await page.evaluate(() => {
    document.querySelector('button').scrollIntoView()
    tracker.setConsent(true)
  })
  await response
  await page.evaluate(() => tracker.setConsent(false))
  await page.waitForTimeout(500)
  assert.equal(calls.length, 1)
})

test('a denied exposure cannot send its queued or subsequent pages', async t => {
  const { page, calls, wait, settle } = await fixture(t, () => 'REJECTED')
  await page.evaluate(() => {
    document.querySelector('button').scrollIntoView()
    tracker.setConsent(true)
  })
  await wait(1)
  await page.evaluate(() => history.pushState({}, '', '/cart'))
  await settle()
  assert.deepEqual(calls.map(it => it.type), ['exposure'])
  assert.equal(await page.evaluate(() => history.pushState === originalPush), true)
})

test('new sessions after inactivity reset entry path, multiple views share and release navigation listeners', async t => {
  const { page, calls, settle, wait } = await fixture(t)
  await page.evaluate(() => {
    document.querySelector('button').scrollIntoView()
    tracker.setConsent(true)
    window.second = watch({ consent: true, view: { viewId: 'second', routes: ['/home', '/cart'] },
      onResult: (...args) => results.push(args) })
  })
  await wait(4)
  await page.evaluate(() => {
    const now = Date.now()
    Date.now = () => now + 31 * 60 * 1000
    history.pushState({}, '', '/cart')
  })
  await wait(6)
  for (const viewId of ['opaque', 'second']) {
    const pages = calls.filter(it => it.viewId === viewId && it.type === 'page_view')
    assert.deepEqual(pages.map(it => it.entryPath), ['/home', '/cart'])
    assert.notEqual(pages[0].sessionId, pages[1].sessionId)
  }
  await page.evaluate(() => {
    tracker.stop()
    history.replaceState({}, '', '/home')
  })
  await wait(7)
  await settle()
  assert.equal(calls.at(-1).viewId, 'second')
  assert.equal(calls.length, 7)
  await page.evaluate(() => second.stop())
  assert.equal(await page.evaluate(() => history.pushState === originalPush), true)
})

test('retry exhaustion stops an unconfirmed journey after three identical attempts', async t => {
  const { page, calls, wait } = await fixture(t, () => 'RETRY')
  await page.evaluate(() => {
    document.querySelector('button').scrollIntoView()
    tracker.setConsent(true)
  })
  await wait(1)
  assert.deepEqual(calls, Array(3).fill(calls[0]))
  assert.deepEqual(await page.evaluate(() => results), [['exposure', 'RETRY']])
  assert.equal(await page.evaluate(() => history.pushState === originalPush), true)
})

test('the server can revoke a running journey and discard navigation already queued', async t => {
  const { page, calls, wait, settle } = await fixture(t, (_, n) => n === 3 ? 'REJECTED' : 'ACCEPTED')
  await page.evaluate(() => {
    document.querySelector('button').scrollIntoView()
    tracker.setConsent(true)
  })
  await wait(2)
  await page.evaluate(() => {
    history.pushState({}, '', '/cart')
    history.pushState({}, '', '/items/456')
  })
  await wait(3)
  await page.evaluate(() => history.pushState({}, '', '/home'))
  await settle()
  assert.deepEqual(calls.map(it => it.path), [undefined, '/home', '/cart'])
  assert.equal(await page.evaluate(() => history.pushState === originalPush), true)
})
