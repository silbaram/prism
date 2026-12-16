import { test } from 'node:test'
import assert from 'node:assert/strict'
import { existsSync } from 'node:fs'
import { build } from 'esbuild'
import { chromium } from 'playwright-core'

test('StrictMode reports once per visible view, never for a hidden tab, disabled view or offscreen element', async t => {
  const executablePath = process.env.CHROME_BIN ||
    ['/usr/bin/google-chrome', '/usr/bin/chromium'].find(existsSync)
  const browser = await chromium.launch({ executablePath })
  t.after(() => browser.close())
  const page = await browser.newPage()
  page.setDefaultTimeout(5000)
  const errors = []
  page.on('pageerror', error => errors.push(error.message))
  const { outputFiles } = await build({
    bundle: true, platform: 'browser', write: false, jsx: 'automatic',
    stdin: { resolveDir: process.cwd(), loader: 'jsx', contents: `
      import { StrictMode } from 'react'
      import { createRoot } from 'react-dom/client'
      import { usePrismExposure } from '@silbaram/prism/react'
      window.reports = []
      function Screen({id, revision}) {
        const ref = usePrismExposure(id, key => window.reports.push([key,revision]))
        return <div ref={ref} id="target">{revision}</div>
      }
      const root = createRoot(document.getElementById('root'))
      window.render = (id, revision) => root.render(
        <StrictMode><Screen id={id} revision={revision} /></StrictMode>
      )
      window.render('one', 1)
    ` }
  })
  await page.setContent('<div style="height:200vh"></div><div id="root"></div>')
  await page.addScriptTag({ content: outputFiles[0].text })
  await page.waitForSelector('#target')
  const settle = () => page.evaluate(() => new Promise(resolve =>
    requestAnimationFrame(() => requestAnimationFrame(() => requestAnimationFrame(() => resolve())))))
  const reports = () => page.evaluate(() => window.reports)
  await settle()
  assert.deepEqual(await reports(), [])
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { configurable: true, value: true })
    document.dispatchEvent(new Event('visibilitychange'))
    window.render('one', 2)
    document.getElementById('target').scrollIntoView()
  })
  await settle()
  assert.deepEqual(await reports(), [])
  await page.evaluate(() => {
    delete document.hidden
    document.dispatchEvent(new Event('visibilitychange'))
  })
  await page.waitForFunction(() => window.reports.length === 1)
  await page.evaluate(() => window.render('one', 3))
  await settle()
  await page.evaluate(() => window.render('two', 4))
  await page.waitForFunction(() => window.reports.length === 2)
  await page.evaluate(() => window.render(null, 5))
  await settle()
  assert.deepEqual(await reports(), [['one', 2], ['two', 4]])
  // Geometry does not change when a parent fades in or removes visibility:hidden.
  for (const property of ['opacity', 'visibility']) {
    const before = (await reports()).length
    await page.evaluate(property => {
      document.getElementById('root').style[property] = property === 'opacity' ? '0' : 'hidden'
      window.render(property, 6)
    }, property)
    await page.waitForFunction(() => document.getElementById('target').textContent === '6')
    await settle()
    assert.equal((await reports()).length, before, property)
    await page.evaluate(property => document.getElementById('root').style.removeProperty(property), property)
    await page.waitForFunction(n => window.reports.length === n + 1, before)
    assert.deepEqual((await reports()).at(-1), [property, 6])
  }
  assert.deepEqual(errors, [])
})

test('browser bundle cannot import the server entry point', async () => {
  await assert.rejects(build({ bundle: true, platform: 'browser', write: false, logLevel: 'silent',
    stdin: { resolveDir: process.cwd(), contents: "import { createPrism } from '@silbaram/prism'; createPrism({})" }
  }), /Could not resolve/)
})
