// One disposable loopback session. Production applications must use their own session and consent store.
import { createServer } from 'node:http'
import { randomUUID } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { createPrism } from '@silbaram/prism'

const prism = createPrism({ baseUrl: process.env.PRISM_API_URL, apiKey: process.env.PRISM_CLIENT_API_KEY, timeoutMs: 3000 })
const userId = randomUUID()
const session = 'prism_demo=' + randomUUID()
const start = '/' + randomUUID()
const routes = ['/checkout', '/payment', '/complete']
const html = await readFile(new URL('./browser.html', import.meta.url))
const assets = new Map(await Promise.all(['browser.js', 'visibility.js'].map(async name =>
  ['/' + name, await readFile(new URL('../' + name, import.meta.url))])))
let consent = false
let view, layout
const server = createServer(async (req, res) => {
  res.setHeader('Cache-Control', 'no-store')
  res.setHeader('Referrer-Policy', 'no-referrer')
  res.setHeader('X-Content-Type-Options', 'nosniff')
  function reply(status, json) {
    res.writeHead(status, { 'Content-Type': 'application/json' })
    res.end(JSON.stringify(json))
  }
  if (req.method === 'GET' && req.url === start) {
    res.writeHead(302, { Location: routes[0], 'Set-Cookie': session + '; HttpOnly; SameSite=Strict; Path=/' })
    return res.end()
  }
  if (!req.headers.cookie?.split('; ').includes(session)) return reply(403)
  if (req.method === 'GET') {
    const asset = assets.get(req.url)
    if (!asset && !routes.includes(req.url)) return reply(404)
    res.writeHead(200, { 'Content-Type': asset ? 'text/javascript' : 'text/html; charset=utf-8' })
    return res.end(asset ?? html)
  }
  if (req.method !== 'POST' || req.headers.origin !== origin ||
      req.headers['content-type'] !== 'application/json') return reply(403)
  try {
    let body = ''
    for await (const chunk of req.setEncoding('utf8')) {
      body += chunk
      if (body.length > 4096) return reply(413)
    }
    const input = JSON.parse(body)
    if (req.url === '/consent') {
      consent = input.enabled === true
      if (!consent) {
        view = undefined
        return reply(200, { view: null })
      }
      if (!view) {
        const evaluation = await prism.evaluate({ userId, featureKey: 'checkout.summary', defaults: { layout: 'standard' } })
        if (!consent) return reply(403)
        view ??= prism.browserView(evaluation.decision, { routes })
        layout = evaluation.values.layout
      }
      return reply(200, { view: view?.config ?? null, layout })
    }
    if (req.url !== '/collect') return reply(404)
    if (!consent || !view) return reply(403)
    reply(200, { status: await view.collect(input, consent) })
  } catch {
    reply(400)
  }
})
server.listen(0, '127.0.0.1')
await new Promise(resolve => server.once('listening', resolve))
const origin = 'http://127.0.0.1:' + server.address().port
console.log(origin + start)
