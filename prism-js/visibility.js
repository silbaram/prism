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

export function observeVisible(element, notify) {
  if (typeof IntersectionObserver === 'undefined') return () => {}
  let observer, retry, stopped = false
  function observe() {
    clearTimeout(retry)
    observer?.disconnect()
    observer = null
    if (document.hidden || stopped) return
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
      stop()
      notify()
    }, { threshold: [0, Number.EPSILON] })
    observer.observe(element)
  }
  function stop() {
    stopped = true
    clearTimeout(retry)
    document.removeEventListener('visibilitychange', observe)
    observer?.disconnect()
    observer = null
  }
  document.addEventListener('visibilitychange', observe)
  observe()
  return stop
}
