// Run the public example against a disposable local API and inspect the screen at exposure time.
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { createServer } from 'node:http'
import { fileURLToPath } from 'node:url'
import { chromium } from 'playwright-core'

const changes = {
  heading: '주문 & "배송지" 확인', button: '주문 확인', description: '배송지 확인 후 주문해 주세요.',
  layout: 'compact', tone: 'teal', size: 'large', showBanner: false
}
let overrides = changes
const events = []
const api = createServer(async (req, res) => {
  let json = ''
  for await (const chunk of req) json += chunk
  const body = JSON.parse(json)
  events.push({ path: req.url, body })
  if (req.url.endsWith('/evaluate')) {
    res.end(JSON.stringify({ source: 'EXPERIMENT', reason: 'ASSIGNED', values: { ...body.defaults, ...overrides },
      decision: { userId: body.userId, experimentKey: 'visual-test', variant: 'B', configVersion: 'a'.repeat(64),
        exposureEventId: 'ef30585b-4151-4924-9136-40d02409ef86' } }))
  } else {
    res.end(JSON.stringify({ status: 'ACCEPTED', eventId: body.eventId || body.decision.exposureEventId }))
  }
})
const browser = await chromium.launch({ executablePath: process.env.CHROME_BIN || '/usr/bin/chromium' })
api.listen(0, '127.0.0.1')
await once(api, 'listening')
async function openExample() {
  const example = spawn(process.execPath, [fileURLToPath(new URL('../../example/server.js', import.meta.url)), '--visual'],
    { env: { ...process.env, PRISM_API_URL: 'http://127.0.0.1:' + api.address().port, PRISM_CLIENT_API_KEY: 'local-test-key' },
      stdio: ['ignore', 'pipe', 'inherit'] })
  try {
    const [output] = await once(example.stdout, 'data', { signal: AbortSignal.timeout(10000) })
    const page = await browser.newPage({ viewport: { width: 390, height: 820 } })
    page.setDefaultTimeout(6000)
    const observed = []
    await page.route('**/shown', async route => {
      observed.push(await page.locator('h1').textContent())
      await route.continue()
    })
    await page.goto(output.toString().trim())
    return { page, observed, example }
  } catch (error) {
    example.kill()
    throw error
  }
}

async function checkAssigned({ page, observed }) {
  await page.getByText('노출 · ACCEPTED').waitFor()
  assert.deepEqual(observed, [changes.heading])
  assert.equal(await page.locator('aside').count(), 0)
  assert.equal(await page.locator('details').getAttribute('open'), null)
  assert.equal(await page.locator('main').getAttribute('data-tone'), changes.tone)
  assert.equal(await page.locator('main').getAttribute('data-size'), changes.size)
  assert.ok(!(await page.content()).includes('local-test-key'))
  await page.getByRole('button', { name: 'USD 32.50 · ' + changes.button }).click()
  await page.getByText('구매 · ACCEPTED').waitFor()
  assert.deepEqual(events.map(event => event.path), ['/v1/features/evaluate', '/v1/features/exposures', '/v1/features/conversions'])
  assert.equal(events[0].body.featureKey, 'checkout.visual')
  assert.deepEqual(events[1].body.decision, events[2].body.decision)
  assert.deepEqual(events[2].body.revenue, { currency: 'USD', amountMinor: 3250 })
}

async function checkFallback({ page }) {
  await page.getByText('실험 배정 없이 표시 중').waitFor()
  assert.equal(await page.locator('h1').textContent(), events[0].body.defaults.heading)
  assert.equal(await page.locator('main').getAttribute('data-tone'), 'indigo')
  await page.getByRole('button', { name: 'USD 32.50 · 모의 결제' }).click()
  await page.getByText('구매 · SKIPPED').waitFor()
  assert.deepEqual(events.map(event => event.path), ['/v1/features/evaluate'])
}

try {
  for (const values of [changes, { ...changes, tone: 'unknown' }, { ...changes, heading: '<b>invalid</b>' }]) {
    overrides = values
    events.length = 0
    const checkout = await openExample()
    try {
      if (values === changes) await checkAssigned(checkout)
      else await checkFallback(checkout)
    } finally {
      checkout.example.kill()
      await checkout.page.close()
    }
  }
  console.log('Visual checkout passed for assignment, purchase and untracked fallback.')
} finally {
  api.close()
  await browser.close()
}
