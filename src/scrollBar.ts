/*
 * How much room a scroll bar takes from a list beside it (#710). A Mac's, and GNOME's with overlay scrolling (Mail's
 * default on Linux, overlay-scrollbars.cjs), are drawn over the content and take none; Windows' and GNOME's with overlay
 * scrolling turned off always show and take their own. Desk keeps a scrolling list's words `--desk-scroll-room` from
 * its edge on every platform (HIG §2), so under a bar that takes room a narrow sidebar has that much less for them.
 */

/**
 * The width, in px, of the scroll bar of a box with [className] (its own scroll-bar styles count), as drawn here: 0
 * where bars take no room. Measured once in a box out of sight; 0 with no page.
 */
export function scrollBarWidth(className = ''): number {
  if (typeof document === 'undefined' || !document.body) return 0
  const box = document.createElement('div')
  box.className = className
  box.setAttribute('aria-hidden', 'true')
  box.style.cssText = 'position:absolute;inset-block-start:-1000px;inline-size:100px;block-size:100px;overflow:scroll;visibility:hidden;border:0'
  document.body.append(box)
  const width = box.offsetWidth - box.clientWidth
  box.remove()
  return Math.max(0, width)
}
