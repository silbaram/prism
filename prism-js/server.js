import { browserView } from './browser-view.js'
import { randomUUID } from 'node:crypto'

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/
const identityId = /^(anon|member):[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/
const eventStatuses = new Set(['ACCEPTED', 'QUEUED', 'DUPLICATE', 'REJECTED', 'RETRY'])

function validSettings(values) {
  if (!values || typeof values !== 'object' || Array.isArray(values)) return false
  const entries = Object.entries(values)
  return entries.length >= 1 && entries.length <= 20 && entries.every(([key, value]) =>
    /^[A-Za-z][A-Za-z0-9_]{0,39}$/.test(key) && (
      typeof value === 'boolean' || (typeof value === 'string' && value.length <= 500) ||
      (Number.isInteger(value) && value >= -2147483648 && value <= 2147483647)
    ))
}

function validEvaluation(data, userId, defaults) {
  if (!validSettings(data?.values) || Object.keys(data.values).length !== Object.keys(defaults).length ||
      !Object.keys(defaults).every(k => Object.hasOwn(data.values, k) && typeof defaults[k] === typeof data.values[k])) {
    return false
  }
  const { source, reason, decision } = data
  if (source === 'LIVE' || source === 'DEFAULT') {
    return decision === null && ['NO_ACTIVE_EXPERIMENT', 'NOT_ELIGIBLE', 'SETTINGS_MISMATCH'].includes(reason)
  }
  return source === 'EXPERIMENT' && reason === 'ASSIGNED' && decision?.userId === userId &&
    [decision.experimentKey, decision.variant].every(v => typeof v === 'string' && v.trim() && v.length <= 255) &&
    typeof decision.configVersion === 'string' && /^[a-f0-9]{64}$/.test(decision.configVersion) &&
    typeof decision.exposureEventId === 'string' && uuid.test(decision.exposureEventId)
}

// Build once at occurrence time. Store this JSON with the order before the first delivery attempt.
export function exposure(decision, timestamp = new Date().toISOString()) {
  return decision ? { decision: { ...decision }, timestamp } : null
}

export function conversion(decision, { eventName, eventId = randomUUID(), timestamp = new Date().toISOString(), revenue }) {
  if (!decision) return null
  if (!eventName?.trim() || eventName.length > 255 || typeof eventId !== 'string' || !uuid.test(eventId) ||
      eventId === decision.exposureEventId) {
    throw new TypeError('Invalid conversion name or event ID')
  }
  const event = { decision: { ...decision }, timestamp, eventId, eventName }
  if (revenue !== undefined) {
    const { amountMinor, currency, purchaseEventId, itemCount } = revenue
    if (!Number.isSafeInteger(amountMinor) || amountMinor < 1 || amountMinor > 999_999_999_999_999 ||
        typeof currency !== 'string' || !/^[A-Z]{3}$/.test(currency) ||
        (itemCount !== undefined && (!Number.isInteger(itemCount) || itemCount < 1 ||
          itemCount > 2147483647 || purchaseEventId !== undefined)) ||
        (purchaseEventId !== undefined && (typeof purchaseEventId !== 'string' || !uuid.test(purchaseEventId) ||
          purchaseEventId === eventId || purchaseEventId === decision.exposureEventId))) {
      throw new TypeError('Invalid revenue or purchase event ID')
    }
    event.revenue = { amountMinor, currency }
    if (itemCount !== undefined) event.revenue.itemCount = itemCount
    if (purchaseEventId !== undefined) event.revenue.purchaseEventId = purchaseEventId
  }
  return event
}

// Mint once per guest on the application server. Rotate when the session changes account.
export function newAnonymousId() {
  return 'anon:' + randomUUID()
}

export function createPrism({ baseUrl, apiKey, timeoutMs = 1000 }) {
  const base = new URL(baseUrl)
  if (!['http:', 'https:'].includes(base.protocol) || base.username || base.password || base.search || base.hash ||
      !apiKey?.trim() || !Number.isInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > 2147483647) {
    throw new TypeError('Invalid Prism server configuration')
  }
  const prefix = base.href.replace(/\/+$/, '') + '/v1/'

  async function post(path, payload) {
    const body = JSON.stringify(payload)
    try {
      const response = await fetch(prefix + path, {
        method: 'POST', cache: 'no-store', redirect: 'error', signal: AbortSignal.timeout(timeoutMs),
        headers: { 'Content-Type': 'application/json', 'X-Prism-Api-Key': apiKey }, body
      })
      if (response.status !== 200) {
        await response.body?.cancel()
        return { status: response.status }
      }
      const text = await response.text()
      try {
        return { status: 200, data: JSON.parse(text) }
      } catch {
        return { status: 200 }
      }
    } catch {
      return { status: null }
    }
  }

  function receipt(eventId, status, data) {
    if (data?.eventId === eventId && eventStatuses.has(data.status)) return data
    const rejected = status >= 400 && status < 500 && ![408, 429].includes(status)
    return { eventId, status: rejected ? 'REJECTED' : 'RETRY', httpStatus: status }
  }

  async function send(event) {
    if (event === null) return { status: 'SKIPPED', eventId: null }
    const isConversion = Object.hasOwn(event, 'eventName')
    const eventId = isConversion ? event.eventId : event.decision.exposureEventId
    const { status, data } = await post(isConversion ? 'features/conversions' : 'features/exposures', event)
    return receipt(eventId, status, data)
  }

  return {
    async resolveIdentity(input) {
      const { accountId, anonymousId } = input
      if (typeof accountId !== 'string' || !/^[A-Za-z0-9_-]{1,128}$/.test(accountId) ||
          Object.keys(input).some(key => key !== 'accountId' && key !== 'anonymousId') ||
          (anonymousId !== undefined && (typeof anonymousId !== 'string' ||
            !anonymousId.startsWith('anon:') || !identityId.test(anonymousId)))) {
        throw new TypeError('Invalid Prism account or guest ID')
      }
      const { status, data } = await post('identities/resolve', { accountId, anonymousId })
      if (status === 409) return { status: 'CONFLICT' }
      if (typeof data?.userId !== 'string' || !identityId.test(data.userId) ||
          (anonymousId !== undefined && data.userId !== anonymousId)) {
        return { status: 'UNAVAILABLE', httpStatus: status }
      }
      return { status: 'RESOLVED', userId: data.userId }
    },

    async evaluate({ userId, featureKey, defaults, attributes }) {
      if (!userId?.trim() || userId.length > 255 || typeof featureKey !== 'string' || featureKey.length > 100 ||
          !/^[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*$/.test(featureKey) || !validSettings(defaults)) {
        throw new TypeError('Invalid Prism user, feature key or defaults')
      }
      const fallback = { ...defaults }
      const { status, data } = await post('features/evaluate', { userId, featureKey, defaults: fallback, attributes })
      if (!validEvaluation(data, userId, fallback)) {
        return { values: fallback, source: 'DEFAULT', decision: null,
          reason: status === 200 ? 'INVALID_RESPONSE' : 'UNAVAILABLE', httpStatus: status }
      }
      return { values: data.source === 'DEFAULT' ? fallback : data.values,
        decision: data.decision, source: data.source, reason: data.reason }
    },

    send,
    browserView(decision, options) {
      return browserView(decision, options, send, async event => {
        const { status, data } = await post('events', { events: [event] })
        return receipt(event.eventId, status, data?.results?.[0]).status
      })
    }
  }
}
