'use client'

import { useEffect, useRef, useState } from 'react'

function visible(element) {
  if (element.checkVisibility) {
    return element.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true, contentVisibilityAuto: true })
  }
  if (getComputedStyle(element).visibility !== 'visible') return false
  for (let node = element; node; node = node.parentElement) {
    if (getComputedStyle(node).opacity === '0') return false
  }
  return true
}

// Only an opaque application view ID belongs here. The decision stays with the server-side order.
export function usePrismExposure(viewId, onVisible) {
  const [element, setElement] = useState(null)
  const reported = useRef(null)
  const notify = useRef(onVisible)
  useEffect(() => { notify.current = onVisible }, [onVisible])

  useEffect(() => {
    if (!element || !viewId || reported.current === viewId || typeof IntersectionObserver === 'undefined') return
    let observer, retry
    function observe() {
      clearTimeout(retry)
      observer?.disconnect()
      observer = null
      if (document.hidden || reported.current === viewId) return
      observer = new IntersectionObserver((entries, current) => {
        const entry = entries[entries.length - 1]
        if (observer !== current) return
        clearTimeout(retry)
        if (document.hidden || !element.isConnected || !entry.isIntersecting ||
            !entry.intersectionRect.width || !entry.intersectionRect.height) return
        // CSS visibility can change without an intersection change. Recheck only while in the viewport.
        if (!visible(element)) {
          retry = setTimeout(observe, 250)
          return
        }
        reported.current = viewId
        stop()
        notify.current(viewId)
      }, { threshold: [0, Number.EPSILON] })
      observer.observe(element)
    }
    function stop() {
      clearTimeout(retry)
      document.removeEventListener('visibilitychange', observe)
      observer?.disconnect()
      observer = null
    }
    document.addEventListener('visibilitychange', observe)
    observe()
    return stop
  }, [element, viewId])

  return setElement
}
