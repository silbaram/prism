import { observeVisible } from './visibility.js'

const activeViews = new Set()
const subscribers = new Set()
const success = new Set(['ACCEPTED', 'DUPLICATE', 'QUEUED'])

// A server-side revocation (including in another tab) cancels the rest of this journey.
function terminal(type, status) {
  return status === 'REJECTED' || (type === 'exposure' && status === 'RETRY')
}
let restoreHistory

// Install one wrapper per document, even if several experiments run at once.
function subscribe(notify) {
  if (!subscribers.size) {
    const changed = () => subscribers.forEach(callback => callback())
    const restore = ['pushState', 'replaceState'].map(name => {
      const original = history[name]
      function wrapped(...args) {
        const result = original.apply(this, args)
        changed()
        return result
      }
      history[name] = wrapped
      return () => { if (history[name] === wrapped) history[name] = original }
    })
    window.addEventListener('popstate', changed)
    document.addEventListener('visibilitychange', changed)
    restoreHistory = () => {
      for (const undo of restore) undo()
      window.removeEventListener('popstate', changed)
      document.removeEventListener('visibilitychange', changed)
    }
  }
  subscribers.add(notify)
  return () => {
    subscribers.delete(notify)
    if (!subscribers.size) restoreHistory()
  }
}

// Decode each segment once. An escaped slash must never create another segment.
function routeParts(path) {
  try {
    return path.split('/').map(decodeURIComponent)
  } catch {
    return null
  }
}

function matchRoute(templates, pathname) {
  const parts = routeParts(pathname)
  if (!parts) return
  return templates.find(({ segments }) => segments && segments.length === parts.length &&
    segments.every((part, i) => part === null ? parts[i].length > 0 : part === parts[i]))?.path
}

async function post(endpoint, body, signal) {
  const controller = new AbortController()
  const cancel = () => controller.abort()
  signal.addEventListener('abort', cancel)
  const timeout = setTimeout(cancel, 5000)
  try {
    const response = await fetch(endpoint, {
      method: 'POST', mode: 'same-origin', credentials: 'same-origin', redirect: 'error',
      referrerPolicy: 'no-referrer', cache: 'no-store', keepalive: true,
      headers: { 'Content-Type': 'application/json' }, body, signal: controller.signal
    })
    if (response.ok) {
      const { status } = await response.json()
      if (success.has(status) || status === 'REJECTED') return status
    } else if (response.status < 500 && ![408, 429].includes(response.status)) return 'REJECTED'
    return 'RETRY'
  } catch {
    return 'RETRY'
  } finally {
    clearTimeout(timeout)
    signal.removeEventListener('abort', cancel)
  }
}

// One bounded FIFO per consent grant. Never send a page before its exposure is acknowledged.
function delivery(endpoint, onResult) {
  const queue = []
  const controller = new AbortController()
  let timer
  function report(type, status) {
    try { onResult?.(type, status) } catch { /* Analytics callbacks must not break navigation. */ }
  }
  async function drain(attempt = 0) {
    const { body, type } = queue[0]
    const status = await post(endpoint, body, controller.signal)
    if (controller.signal.aborted) return
    if (status === 'RETRY' && attempt < 2) {
      timer = setTimeout(() => drain(attempt + 1), 300 * 2 ** attempt)
      return
    }
    queue.shift()
    if (terminal(type, status)) stop()
    if (queue.length) void drain()
    report(type, status)
  }
  function stop() {
    clearTimeout(timer)
    controller.abort()
    queue.length = 0
  }
  return {
    send(event) {
      if (controller.signal.aborted) return
      if (queue.length >= 64) return report(event.type, 'DROPPED')
      queue.push({ type: event.type, body: JSON.stringify(event) })
      if (queue.length === 1) void drain()
    },
    stop
  }
}

function start({ element, viewId, templates, endpoint, onResult }) {
  let unsubscribe
  const sender = delivery(endpoint, (type, status) => {
    if (terminal(type, status)) {
      unsubscribe?.()
      unsubscribe = undefined
    }
    onResult?.(type, status)
  })
  const cancel = observeVisible(element, () => {
    let previous, entryPath, sessionId, lastTime = Date.now()
    sender.send({ type: 'exposure', viewId, timestamp: new Date(lastTime).toISOString() })
    function page() {
      if (document.hidden || previous === location.pathname) return
      previous = location.pathname
      const path = matchRoute(templates, previous)
      if (!path) return
      const now = Date.now()
      if (!sessionId || now - lastTime >= 30 * 60 * 1000) {
        sessionId = crypto.randomUUID()
        entryPath = path
      }
      // Preserve the ordering of two synchronous navigations even on millisecond clocks.
      lastTime = Math.max(now, lastTime + 1)
      sender.send({ type: 'page_view', viewId, eventId: crypto.randomUUID(), sessionId,
        path, entryPath, timestamp: new Date(lastTime).toISOString() })
    }
    if (templates.length) {
      unsubscribe = subscribe(page)
      page()
    }
  })
  return () => {
    cancel()
    unsubscribe?.()
    sender.stop()
  }
}

export function observePrism({ view, element, endpoint, consent = false, onResult }) {
  let cleanup, stopped = false
  const url = new URL(endpoint, location.href)
  if (url.origin !== location.origin || !['http:', 'https:'].includes(url.protocol) ||
      url.username || url.password || url.hash || !endpoint) throw new TypeError('Use a same-origin collection endpoint')
  const templates = (view?.routes ?? []).map(path => {
    const raw = path.split('/')
    // Only a literal leading colon declares a placeholder. Send the original allowlisted template.
    const segments = routeParts(path)?.map((part, i) => raw[i].startsWith(':') ? null : part)
    return { path, segments }
  })
  const viewId = view?.viewId
  function setConsent(granted) {
    if (stopped || !viewId) return
    if (granted !== true) {
      if (cleanup) {
        cleanup()
        cleanup = undefined
        activeViews.delete(viewId)
      }
      return
    }
    if (cleanup || activeViews.has(viewId) || !element || !globalThis.crypto?.randomUUID ||
        typeof IntersectionObserver === 'undefined') return
    cleanup = start({ element, viewId, templates, endpoint: url.href, onResult })
    activeViews.add(viewId)
  }
  setConsent(consent)
  return {
    setConsent,
    stop() {
      setConsent(false)
      stopped = true
    }
  }
}
