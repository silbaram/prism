import { createHash, randomUUID } from 'node:crypto'

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/
const accepted = new Set(['ACCEPTED', 'DUPLICATE', 'QUEUED'])
const fields = new Set(['viewId', 'type', 'timestamp'])
const pageFields = new Set([...fields, 'sessionId', 'eventId', 'path', 'entryPath'])

// Scope untrusted page IDs to this decision. They must never reserve a purchase or exposure ID.
function scopedId(exposureId, kind, id) {
  const hex = createHash('sha256').update([exposureId, kind, id].join(':')).digest('hex')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20, 32)].join('-')
}

function validTime(value) {
  if (typeof value !== 'string' || value.length !== 24) return false
  const time = Date.parse(value)
  return Math.abs(Date.now() - time) <= 300000 && new Date(time).toISOString() === value
}

function validRoute(path) {
  return typeof path === 'string' && path.length <= 512 && path.startsWith('/') &&
    !path.includes('//') && !/[?#\\\s\p{Cc}]/u.test(path)
}

// Keep this handle on the application server, bound to one authenticated view.
// Only config may be serialized to the page. Consent is checked by the caller on every request.
export function browserView(decision, { routes }, sendExposure, sendPage) {
  if (!decision) return null
  if (!Array.isArray(routes) || !routes.every(validRoute)) throw new TypeError('Invalid route templates')
  const allowed = new Set(routes)
  const viewId = randomUUID()
  const { userId, experimentKey, variant, configVersion, exposureEventId } = decision
  let shown, sending, confirmed = false

  async function collect(signal, consent) {
    if (consent !== true || signal?.viewId !== viewId || !validTime(signal.timestamp)) return 'REJECTED'
    if (signal.type === 'exposure') {
      if (Object.keys(signal).some(key => !fields.has(key))) return 'REJECTED'
      if (confirmed) return 'DUPLICATE'
      shown ??= { decision: { userId, experimentKey, variant, configVersion, exposureEventId }, timestamp: signal.timestamp }
      // Concurrent tabs and retries must use the same first observation and timestamp.
      sending ??= sendExposure(shown).then(result => {
        confirmed = accepted.has(result.status)
        return result.status
      }).finally(() => { sending = undefined })
      return sending
    }
    if (signal.type !== 'page_view' || Object.keys(signal).some(key => !pageFields.has(key)) ||
        !allowed.has(signal.path) || !allowed.has(signal.entryPath) ||
        typeof signal.eventId !== 'string' || !uuid.test(signal.eventId) ||
        typeof signal.sessionId !== 'string' || !uuid.test(signal.sessionId)) return 'REJECTED'
    if (!confirmed) return 'RETRY'
    if (signal.timestamp < shown.timestamp) return 'REJECTED'
    return sendPage({
      type: 'page_view', userId, experimentKey, variant, configVersion, exposureEventId,
      eventId: scopedId(exposureEventId, 'event', signal.eventId), timestamp: signal.timestamp,
      pageView: { sessionId: scopedId(exposureEventId, 'session', signal.sessionId),
        path: signal.path, entryPath: signal.entryPath }
    })
  }
  return { config: { viewId, routes: [...allowed] }, collect }
}
