'use client'

import { useEffect, useRef, useState } from 'react'
import { observeVisible } from './visibility.js'

// Only an opaque application view ID belongs here. The decision stays with the server-side order.
export function usePrismExposure(viewId, onVisible) {
  const [element, setElement] = useState(null)
  const reported = useRef(null)
  const notify = useRef(onVisible)
  useEffect(() => { notify.current = onVisible }, [onVisible])

  useEffect(() => {
    if (!element || !viewId || reported.current === viewId) return
    return observeVisible(element, () => {
      reported.current = viewId
      notify.current(viewId)
    })
  }, [element, viewId])

  return setElement
}
