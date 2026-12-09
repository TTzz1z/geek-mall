/**
 * Scroll a focused input into view on H5/mobile without throwing in non-DOM runtimes (mini-program / jsdom).
 */
export function scrollFocusedIntoView(eventOrTarget?: unknown): void {
  try {
    const evt = eventOrTarget as { target?: unknown; currentTarget?: unknown } | undefined
    const el = (evt?.currentTarget || evt?.target || eventOrTarget) as {
      scrollIntoView?: (opts?: ScrollIntoViewOptions) => void
    } | undefined
    if (el && typeof el.scrollIntoView === 'function') {
      el.scrollIntoView({ block: 'center', behavior: 'smooth' })
      return
    }
    if (typeof uni !== 'undefined' && typeof uni.pageScrollTo === 'function') {
      const top = (eventOrTarget as { detail?: { height?: number } } | undefined)?.detail?.height
      if (typeof top === 'number' && top > 0) {
        uni.pageScrollTo({ scrollTop: top, duration: 180 })
      }
    }
  } catch {
    /* ignore non-DOM / test runtime differences */
  }
}
