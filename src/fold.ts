import { useCallback, useLayoutEffect, useRef, useState } from 'react'
import { THEME_CHANGE } from '@liberation-data/desk'

/*
 * A row that gives up its room in steps (#440): what it drops is decided by what is drawn, not by a width guessed for a
 * font, since the font is whatever the machine has. Desk's title bar folds the same way (useTitleFold, not exported).
 */

const px = (value: string) => parseFloat(value) || 0

/** The edges, padding and gaps of a flex box along its row: what it takes besides its items. */
function around(box: Element, items: number): number {
  const style = getComputedStyle(box)
  const edges = px(style.paddingLeft) + px(style.paddingRight) + px(style.borderLeftWidth) + px(style.borderRightWidth)
  return edges + px(style.columnGap) * Math.max(0, items - 1)
}

/**
 * How wide a box of a row (a button, its icon and words, each in a box of its own) is with nothing in it cut: its words
 * as long as they are (a word cut with an ellipsis says its whole width in scrollWidth), its icons (drawn, which mail.css
 * never squeezes), gaps and edges, and no narrower than its least.
 */
function natural(box: Element): number {
  const items = box instanceof SVGElement ? [] : [...box.children].filter(item => item.getClientRects().length > 0)
  const own = items.length === 0
    ? Math.max(box.getBoundingClientRect().width, box.scrollWidth)
    : items.reduce((sum, item) => sum + natural(item), 0) + around(box, items.length)
  return Math.max(own, px(getComputedStyle(box).minWidth))
}

/**
 * How far a flex row lacks room: what its children take with nothing cut, with the gaps between them and its padding,
 * past its own width. Read from what each needs, not from what overflows: a row squeezes its children (and their icons)
 * before anything runs past its end, and a word that runs out of a centred button runs out of both sides.
 */
export function lacking(row: HTMLElement): number {
  const children = [...row.children].filter(child => child.getClientRects().length > 0)
  return children.reduce((sum, child) => sum + natural(child), 0) + around(row, children.length) - row.getBoundingClientRect().width
}

/**
 * How many of a row's `steps` are folded. One more folds while the row lacks room, and the last unfolds once the row is
 * as wide as it needed before that fold: measured, so nothing flickers at the edge, nothing is cut that a step could
 * spare, and nothing stays folded in a row with room for it. Both happen before the browser paints, as the page draws
 * and as a new text size or look is put on it, or, when the row is resized, by the next frame. A new font, text size,
 * look or padding (what the row's width is measured with), or a button come or gone (Invite, with a calendar account),
 * needs a new measure, so each starts it again from nothing folded.
 */
export function useFold(steps: number): [folded: number, row: (element: HTMLElement | null) => void] {
  // The row, as a callback ref: one that mounts later, or anew (a sidebar shown again), is watched from then.
  const [element, setElement] = useState<HTMLElement | null>(null)
  const [folded, setFolded] = useState(0)
  // needed[n]: how wide the row had to be with n steps folded, measured when the next one folded.
  const needed = useRef<number[]>([])
  const at = useRef('')
  const shown = Math.min(folded, steps)

  const check = useCallback(() => {
    if (!element) return
    const style = getComputedStyle(element)
    const key = [steps, element.children.length, style.fontFamily, style.fontSize, style.paddingLeft, style.paddingRight, document.documentElement.dataset.look].join('\n')
    if (at.current !== key) {
      at.current = key
      needed.current = []
      if (folded > 0) return setFolded(0)
    }
    const width = element.getBoundingClientRect().width
    if (shown > 0 && width >= (needed.current[shown - 1] ?? Infinity)) return setFolded(shown - 1)
    if (shown < steps) {
      const lack = lacking(element)
      // Any fraction: a word short of a pixel's width still shows an ellipsis.
      if (lack > 0) {
        needed.current[shown] = width + lack
        setFolded(shown + 1)
      }
    }
  }, [element, folded, shown, steps])

  const latest = useRef(check)
  latest.current = check

  // A resize is checked at the next frame, not in the observer's report, which a change to the row would trouble. A
  // font that arrives late changes what the words need with the row no wider, so it measures again from nothing. A new
  // text size or look is checked as Desk says so, before the frame that draws it: a frame later, that frame showed the
  // words at the new size in the old fold's room, cut (#709).
  useLayoutEffect(() => {
    if (!element || typeof ResizeObserver === 'undefined') return
    let frame = 0
    const later = () => {
      cancelAnimationFrame(frame)
      frame = requestAnimationFrame(() => latest.current())
    }
    const now = () => {
      cancelAnimationFrame(frame)
      latest.current()
    }
    const fonts = () => {
      at.current = ''
      later()
    }
    const observer = new ResizeObserver(later)
    observer.observe(element)
    document.addEventListener(THEME_CHANGE, now)
    document.fonts?.addEventListener?.('loadingdone', fonts)
    return () => {
      observer.disconnect()
      document.removeEventListener(THEME_CHANGE, now)
      document.fonts?.removeEventListener?.('loadingdone', fonts)
      cancelAnimationFrame(frame)
    }
  }, [element])

  // After every render, so the steps it folds or unfolds are measured before they are painted.
  useLayoutEffect(() => {
    if (typeof ResizeObserver !== 'undefined') check()
  })

  return [shown, setElement]
}
