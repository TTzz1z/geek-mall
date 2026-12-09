const REQUIRED_MS = 1_000

/** Report once after an uninterrupted interval of visible, intersecting content. */
export function observeRenderedExposure(element: HTMLElement, report: () => Promise<void>) {
  if (typeof IntersectionObserver === 'undefined') return () => {}

  let ratio = 0
  let started: number | undefined
  let frame = 0
  let stopped = false

  function locallyVisible() {
    if (document.visibilityState !== 'visible' || !element.isConnected) return false
    if (element.checkVisibility) return element.checkVisibility({ opacityProperty: true, visibilityProperty: true })
    if (!element.getClientRects().length) return false
    for (let node: HTMLElement | null = element; node; node = node.parentElement) {
      const style = getComputedStyle(node)
      if (style.visibility !== 'visible' || Number(style.opacity) === 0) return false
    }
    return true
  }

  function tick(now: number) {
    if (stopped) return
    for (const entry of observer.takeRecords()) updateRatio(entry)
    if (ratio < 0.5 || !locallyVisible()) {
      started = undefined
    } else {
      started ??= now
      if (now - started >= REQUIRED_MS) {
        stop()
        void report().catch(() => { /* attribution is optional */ })
        return
      }
    }
    frame = requestAnimationFrame(tick)
  }

  function updateRatio(entry: IntersectionObserverEntry) {
    ratio = entry.isIntersecting && entry.boundingClientRect.width > 0 && entry.boundingClientRect.height > 0
      ? entry.intersectionRatio : 0
    if (ratio < 0.5) started = undefined
  }

  const observer = new IntersectionObserver(entries => {
    for (const entry of entries) updateRatio(entry)
  }, { threshold: [0, 0.5] })

  function reset() {
    started = undefined
  }

  function stop() {
    stopped = true
    cancelAnimationFrame(frame)
    observer.disconnect()
    document.removeEventListener('visibilitychange', reset)
  }

  document.addEventListener('visibilitychange', reset)
  observer.observe(element)
  frame = requestAnimationFrame(tick)
  return stop
}
