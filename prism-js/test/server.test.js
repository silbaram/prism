import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { once } from 'node:events'
import { createPrism, exposure, conversion } from '@silbaram/prism'

const input = { userId: 'customer', featureKey: 'checkout.summary', defaults: { layout: 'standard' },
  attributes: { plan: 'paid' } }
const decision = { userId: input.userId, experimentKey: 'checkout-v1', variant: 'B',
  configVersion: 'a'.repeat(64), exposureEventId: 'ef30585b-4151-4924-9136-40d02409ef86' }
const assigned = { decision, values: { layout: 'compact' }, source: 'EXPERIMENT', reason: 'ASSIGNED' }

function mock(t, respond) {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    calls.push({ url, ...options, body: JSON.parse(options.body) })
    return Response.json(respond(calls.at(-1)))
  })
  return { client: createPrism({ baseUrl: 'https://prism.test/base/', apiKey: 'secret' }), calls }
}

test('evaluation never records an impression and retries preserve original payloads and IDs', async t => {
  const { client, calls } = mock(t, ({ url, body }) => {
    if (url.endsWith('evaluate')) return assigned
    return { eventId: body.eventId ?? body.decision.exposureEventId, status: 'ACCEPTED' }
  })
  const view = await client.evaluate(input)
  assert.deepEqual(view, assigned)
  assert.equal(calls.length, 1)
  assert.deepEqual(calls[0].body, input)
  const shown = exposure(view.decision)
  const paid = conversion(view.decision, { eventName: 'purchase', revenue: { currency: 'USD', amountMinor: 1234 } })
  assert.notEqual(paid.eventId, shown.decision.exposureEventId)
  for (const event of [shown, paid]) {
    assert.equal((await client.send(event)).status, 'ACCEPTED')
    await client.send(JSON.parse(JSON.stringify(event)))
    assert.deepEqual(calls.at(-1).body, calls.at(-2).body)
    assert.deepEqual(calls.at(-1).body.decision, decision)
  }
  assert.deepEqual(calls.map(c => c.url), ['evaluate', 'exposures', 'exposures', 'conversions', 'conversions']
    .map(name => 'https://prism.test/base/v1/features/' + name))
  assert.ok(calls.every(c => c.headers['X-Prism-Api-Key'] === 'secret' && c.redirect === 'error'))
  assert.deepEqual(calls.at(-1).body.revenue, paid.revenue)
  const refund = conversion(paid.decision, { eventName: paid.eventName,
    revenue: { currency: 'USD', amountMinor: 42, purchaseEventId: paid.eventId } })
  await client.send(refund)
  assert.equal(calls.at(-1).body.eventName, 'purchase')
  assert.equal(calls.at(-1).body.revenue.purchaseEventId, paid.eventId)
})

test('default, live and invalid responses never produce exposure or purchase calls', async t => {
  const results = [
    { ...assigned, source: 'LIVE', reason: 'NO_ACTIVE_EXPERIMENT', decision: null },
    { ...assigned, source: 'DEFAULT', reason: 'NOT_ELIGIBLE', decision: null, values: input.defaults },
    { ...assigned, values: { layout: 3 } },
    { ...assigned, values: { layout: 'same', unexpected: true } },
    { ...assigned, decision: { ...decision, userId: 'someone-else' } },
    { ...assigned, decision: { ...decision, configVersion: 'bad' } },
    { ...assigned, decision: { ...decision, exposureEventId: decision.exposureEventId.toUpperCase() } },
    { ...assigned, decision: null }, null
  ]
  const { client, calls } = mock(t, () => results.shift())
  for (const reason of ['NO_ACTIVE_EXPERIMENT', 'NOT_ELIGIBLE', ...Array(7).fill('INVALID_RESPONSE')]) {
    const view = await client.evaluate(input)
    assert.equal(view.reason, reason)
    assert.equal(view.values.layout, view.source === 'LIVE' ? 'compact' : 'standard')
    assert.equal(view.decision, null)
    assert.equal((await client.send(exposure(view.decision))).status, 'SKIPPED')
    assert.equal((await client.send(conversion(view.decision, { eventName: 'buy' }))).status, 'SKIPPED')
  }
  assert.equal(calls.length, 9)
})

test('evaluation fallback and retry payloads keep the values supplied at creation', async t => {
  const { client, calls } = mock(t, () => null)
  const defaults = { layout: 'standard' }
  const pending = client.evaluate({ ...input, defaults })
  defaults.layout = 'changed'
  assert.deepEqual((await pending).values, calls[0].body.defaults)

  const original = { ...decision }
  const shown = exposure(original)
  const paid = conversion(original, { eventName: 'purchase' })
  original.variant = 'A'
  assert.deepEqual(shown.decision, decision)
  assert.deepEqual(paid.decision, decision)
})

test('preserves ingest status and never acknowledges a different event', async t => {
  let response
  const { client } = mock(t, () => response)
  const event = exposure(decision)
  for (const status of ['QUEUED', 'RETRY', 'ACCEPTED', 'DUPLICATE', 'REJECTED', 'unknown']) {
    response = { eventId: decision.exposureEventId, status }
    assert.equal((await client.send(event)).status, status === 'unknown' ? 'RETRY' : status)
  }
  response = { eventId: 'another', status: 'ACCEPTED' }
  assert.equal((await client.send(event)).status, 'RETRY')
})

test('timeout, redirects and HTTP failures use defaults without forwarding credentials or losing retries', async t => {
  let status = 0
  let redirects = 0
  const server = createServer((req, res) => {
    if (req.url === '/redirect') redirects++
    if (status) res.writeHead(status, { Location: '/redirect' }).end()
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  t.after(() => { server.close(); server.closeAllConnections() })
  const baseUrl = 'http://127.0.0.1:' + server.address().port
  for (status of [0, 307, 401, 429, 503]) {
    const client = createPrism({ baseUrl, apiKey: 'private', timeoutMs: status ? 1000 : 50 })
    const view = await client.evaluate(input)
    assert.deepEqual(view.values, input.defaults)
    assert.equal(view.reason, 'UNAVAILABLE')
    assert.equal(view.decision, null)
    assert.equal((await client.send(exposure(decision))).status, status === 401 ? 'REJECTED' : 'RETRY')
  }
  assert.equal(redirects, 0)
})

test('conversion and refund IDs must be distinct canonical UUIDs and money uses positive minor units', () => {
  const eventId = 'cb346d05-8314-46ac-87cd-0c23bd259be1'
  const revenue = { amountMinor: 1234, currency: 'USD' }
  const make = options => conversion(decision, { eventName: 'purchase', eventId, ...options })
  for (const id of [eventId.toUpperCase(), decision.exposureEventId]) {
    assert.throws(() => make({ eventId: id }), TypeError)
  }
  for (const purchaseEventId of [eventId, decision.exposureEventId, 'invalid', null]) {
    assert.throws(() => make({ revenue: { ...revenue, purchaseEventId } }), TypeError)
  }
  for (const amountMinor of [0, -1, 1.23, Infinity, 1e15]) {
    assert.throws(() => make({ revenue: { ...revenue, amountMinor } }), TypeError)
  }
  assert.throws(() => make({ revenue: { ...revenue, currency: 'usd' } }), TypeError)
  assert.deepEqual(make({ revenue }).revenue, revenue)
})

test('rejects invalid inputs before sending them', async t => {
  const { client, calls } = mock(t, () => null)
  for (const defaults of [{}, { fee: 2.5 }, { bad: [] }, { count: 2147483648 }]) {
    await assert.rejects(client.evaluate({ ...input, defaults }), TypeError)
  }
  assert.equal(calls.length, 0)
})
