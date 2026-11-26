/** Bridge the native top rail and Element Plus's table viewport, without resetting scroll position. */
export function connectTableScroll(viewport, rail, updateSize) {
  const measure = () => {
    updateSize({
      width: viewport.clientWidth,
      contentWidth: viewport.scrollWidth,
      visible: viewport.scrollWidth > viewport.clientWidth + 1,
    })
    rail.scrollLeft = viewport.scrollLeft
  }
  const fromTable = () => {
    if (rail.scrollLeft !== viewport.scrollLeft) rail.scrollLeft = viewport.scrollLeft
  }
  const fromRail = () => {
    if (viewport.scrollLeft !== rail.scrollLeft) viewport.scrollLeft = rail.scrollLeft
  }
  viewport.addEventListener('scroll', fromTable, { passive: true })
  rail.addEventListener('scroll', fromRail, { passive: true })
  measure()
  return {
    measure,
    disconnect() {
      viewport.removeEventListener('scroll', fromTable)
      rail.removeEventListener('scroll', fromRail)
    },
  }
}
