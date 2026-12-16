// A single, disposable order on loopback. A real service loads the order from the authenticated session.
import { createServer } from 'node:http'
import { randomUUID } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { build } from 'esbuild'
import { createPrism, exposure, conversion } from '@silbaram/prism'

const prism = createPrism({ baseUrl: process.env.PRISM_API_URL, apiKey: process.env.PRISM_CLIENT_API_KEY, timeoutMs: 3000 })
const order = await prism.evaluate({
  userId: randomUUID(), featureKey: 'checkout.summary', defaults: { layout: 'standard' }
})
const { layout } = order.values
if (!['standard', 'compact', 'wide'].includes(layout)) throw new Error('Unknown checkout layout')
const path = '/' + randomUUID() + '/'
const { outputFiles } = await build({
  entryPoints: [fileURLToPath(new URL('./checkout.jsx', import.meta.url))],
  bundle: true, write: false, jsx: 'automatic', platform: 'browser'
})
const page = `<!doctype html><html lang="ko"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Prism · React 주문 예제</title>
<style>
body{margin:0;background:#f3f5fb;color:#1d243b;font:16px/1.55 system-ui}
main{max-width:390px;margin:10vh auto;background:white;border-radius:18px;padding:26px;
box-shadow:0 14px 50px #25367112}main.wide{max-width:560px}
header{font-weight:700;color:#5744ce}code{float:right;background:#f1efff;padding:2px 8px;border-radius:8px}
h1{font-size:25px;margin-bottom:0}p,output{font-size:14px;color:#525b73}
details{border-block:1px solid #e4e5ee;margin:22px 0;padding:16px 0}
summary{cursor:pointer;font-weight:650}strong{float:right}button{font:inherit;font-weight:650;
color:white;background:#5744ce;border:0;border-radius:10px;cursor:pointer;width:100%;padding:12px}
button:disabled{opacity:.6}output{display:block;text-align:center;margin-top:12px}
</style>
<div id="root" data-layout="${layout}" data-track="${Boolean(order.decision)}"></div>
<script src="app.js"></script></html>`

let shown, paid, exposureAccepted = false
const server = createServer(async (req, res) => {
  function reply(status, text, type = 'text/plain') {
    res.writeHead(status, { 'Content-Type': type + '; charset=utf-8', 'Cache-Control': 'no-store',
      'Referrer-Policy': 'no-referrer', 'X-Content-Type-Options': 'nosniff' })
    res.end(text)
  }
  if (req.method === 'GET' && req.url === path) return reply(200, page, 'text/html')
  if (req.method === 'GET' && req.url === path + 'app.js') return reply(200, outputFiles[0].contents, 'text/javascript')
  if (req.method !== 'POST' || req.headers.origin !== origin) return reply(403, 'Forbidden')
  const purchase = req.url === path + 'purchase'
  if (!purchase && req.url !== path + 'shown') return reply(404, 'Not found')
  if (purchase && order.decision && !exposureAccepted) return reply(409, '먼저 주문 화면을 표시하세요.')
  // Preserve the entire original payload across retries and page reloads. Never accept a decision from the browser.
  if (purchase) {
    paid ??= conversion(order.decision, { eventName: 'purchase', revenue: { currency: 'USD', amountMinor: 3250 } })
  } else {
    shown ??= exposure(order.decision)
  }
  const result = await prism.send(purchase ? paid : shown)
  const ok = ['ACCEPTED', 'QUEUED', 'DUPLICATE', 'SKIPPED'].includes(result.status)
  if (!purchase && ok) exposureAccepted = true
  reply(ok ? 200 : 502, (purchase ? '구매' : '노출') + ' · ' + result.status)
})
server.listen(0, '127.0.0.1')
await new Promise(resolve => server.once('listening', resolve))
const origin = 'http://127.0.0.1:' + server.address().port
console.log(origin + path)
