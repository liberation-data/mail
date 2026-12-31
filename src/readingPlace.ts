/*
 * Where the reader is in a long message, kept as its text is laid out again: at another text size or zoom, in a wider or
 * narrower window, or as a picture above comes (#525). The browser keeps the place in a page by itself, but it doesn't
 * see into a frame, and a message's HTML is in one: as the frame grew, the words being read moved down out of view.
 *
 * So each pane remembers the words at the top of what is seen once it has come to rest, and puts them back there when
 * something in it has another height ([keepPlace]). The browser's own keeping is off while they are held, so another
 * scroll is the person's doing, and is left alone. As the person scrolls, at the very top, or where no frame is, the
 * browser keeps the place.
 */

/** How long after the last scroll a pane counts as at rest. */
export const REST_MS = 100

/** How far down from the pane's edge words are looked for, and how far apart: past a gap between paragraphs, or a picture. */
const LOOK = 160
const STEP = 8

interface Mark {
  readonly frame: HTMLIFrameElement
  /** The first character at the edge; where a frame has no words there, the element that is. */
  readonly at: Range | Element
  /** How far below the edge it was ([edgeOf]). */
  readonly below: number
}

class Place {
  private mark: Mark | null = null
  private moving: ReturnType<typeof setTimeout> | undefined
  /** Where [restore] left it: a scroll event there isn't the person's. */
  private put: number | null = null
  /** The pane's whole height when last looked at. */
  private tall = 0
  /** Told as anything in the pane has another height, before that is drawn: what isn't in a frame, too, as the browser would be. */
  private readonly sizes = new ResizeObserver(() => this.restore())

  constructor(private readonly pane: HTMLElement) {
    pane.addEventListener('scroll', this.scrolled, { passive: true })
    heedGestures(pane, () => pane)
    // Something new in it, as a bar above the message.
    new MutationObserver(this.watch).observe(pane, { childList: true })
    this.look()
  }

  private readonly scrolled = () => {
    const { scrollTop, scrollHeight, clientHeight } = this.pane
    if (this.put === scrollTop) return
    // Shorter now, and at its end: the browser had to move it, before [sizes] is told.
    const cut = scrollHeight < this.tall && scrollTop >= scrollHeight - clientHeight - 1
    if (cut && this.mark && this.moving === undefined) this.restore()
    else this.moved()
  }

  /** The person is scrolling, though the pane may not have moved yet: moved now, it would end somewhere else. */
  readonly moved = () => {
    this.put = null
    this.pane.style.overflowAnchor = ''
    clearTimeout(this.moving)
    this.moving = setTimeout(this.look, REST_MS)
  }

  /** Remembers the words at the edge now. */
  readonly look = () => {
    clearTimeout(this.moving)
    this.moving = undefined
    this.mark = this.pane.scrollTop > 0 ? markIn(this.pane) : null
    // By the browser too, its scrolling couldn't be told from the person's.
    this.pane.style.overflowAnchor = this.mark ? 'none' : ''
    // The last of the person's scrolling may be told of only after this.
    this.put = this.pane.scrollTop
    this.tall = this.pane.scrollHeight
    this.watch()
  }

  private readonly watch = () => {
    this.sizes.disconnect()
    if (this.mark) for (const e of this.pane.children) this.sizes.observe(e)
  }

  /** The text is about to be laid out again: where the person has only just scrolled to counts too. */
  settle(): void {
    if (this.moving !== undefined) this.look()
  }

  restore(): void {
    if (!this.mark || this.moving !== undefined) return
    if (isGone(this.mark)) return this.look()
    const top = topOf(this.mark)
    if (top === null) return
    const by = top - edgeOf(this.pane) - this.mark.below
    if (Math.abs(by) >= 1) this.pane.scrollTop += by
    this.put = this.pane.scrollTop
    this.tall = this.pane.scrollHeight
  }
}

/** Where what is read begins: under the reader's toolbar, which stays at the pane's top over the messages. */
export function edgeOf(pane: HTMLElement): number {
  const top = pane.getBoundingClientRect().top
  return Math.max(top, pane.querySelector('.reader-tools')?.getBoundingClientRect().bottom ?? top)
}

function markIn(pane: HTMLElement): Mark | null {
  const edge = edgeOf(pane)
  for (const frame of pane.querySelectorAll<HTMLIFrameElement>('iframe.mail-html')) {
    const box = frame.getBoundingClientRect()
    if (box.top > edge || box.bottom <= edge) continue
    const d = frame.contentDocument
    if (!d) return null
    let element: Element | null = null
    for (let y = edge - box.top; y < Math.min(edge - box.top + LOOK, box.height); y += STEP) {
      for (const x of [box.width / 4, box.width / 2, 24]) {
        const at = wordsAt(d, x, y)
        // The nearest words, though they may be a little to the side: not those of the line cut by the edge, half gone.
        const top = at && topIn(at)
        if (at && top !== null && top >= edge - box.top - 1) return { frame, at, below: box.top + top - edge }
      }
      element ??= d.elementFromPoint(box.width / 2, y)
    }
    if (!element || element === d.body || element === d.documentElement) return null
    return { frame, at: element, below: box.top + element.getBoundingClientRect().top - edge }
  }
  return null
}

function wordsAt(d: Document, x: number, y: number): Range | null {
  const at = d.caretRangeFromPoint?.(x, y)
  const text = at?.startContainer
  if (!at || text?.nodeType !== Node.TEXT_NODE || !text.nodeValue?.trim()) return null
  const from = Math.min(at.startOffset, text.nodeValue.length - 1)
  at.setStart(text, from)
  at.setEnd(text, from + 1)
  return at
}

/** Its top in its frame; null when it isn't drawn. */
function topIn(at: Range | Element): number | null {
  const box = at.getBoundingClientRect()
  return box.height > 0 ? box.top : null
}

/** Its message was folded or closed, or its frame has another page. */
function isGone({ frame, at }: Mark): boolean {
  const node = at instanceof Element || 'tagName' in at ? (at as Element) : at.startContainer
  return !frame.isConnected || node.ownerDocument !== frame.contentDocument || !node.isConnected
}

/** Its top in the window; null when it isn't drawn just now. */
function topOf({ frame, at }: Mark): number | null {
  const top = topIn(at)
  return top === null || frame.offsetHeight === 0 ? null : frame.getBoundingClientRect().top + top
}

const places = new WeakMap<HTMLElement, Place>()

const MODIFIERS = new Set(['Control', 'Meta', 'Shift', 'Alt', 'AltGraph'])
/** Those that scroll with Ctrl or Command too (Ctrl+Home); others are shortcuts then, as Ctrl+= for larger text. */
const SCROLL_KEYS = new Set(['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' '])

/**
 * What may scroll [paneOf], done in [target]: the pane, or a frame's page, which keeps its events to itself. The pane as
 * it is then: a page is here before its frame is tall enough for the pane to scroll. Heard before the first scroll, which
 * says the same a moment later: a picture coming between the two would make Home stop short. The wheel with Ctrl is a
 * zoom. Any key alone counts: more of them scroll than the arrows (Tab, to a link far below).
 */
export function heedGestures(target: EventTarget, paneOf: () => HTMLElement | null): void {
  const heed = (e: Event) => {
    const { ctrlKey, metaKey, key } = e as KeyboardEvent
    if (e.type === 'wheel' && ctrlKey) return
    if (e.type === 'keydown' && (MODIFIERS.has(key) || ((ctrlKey || metaKey) && !SCROLL_KEYS.has(key)))) return
    const pane = paneOf()
    if (pane) places.get(pane)?.moved()
  }
  for (const type of ['wheel', 'touchmove', 'pointerdown', 'keydown']) target.addEventListener(type, heed, { passive: true, capture: true })
}

function placeIn(pane: HTMLElement): Place {
  let place = places.get(pane)
  if (!place) places.set(pane, (place = new Place(pane)))
  return place
}

/** The text of a frame in [pane] is about to be laid out again, in another size or width. */
export const settlePlace = (pane: HTMLElement | null): void => {
  if (pane) placeIn(pane).settle()
}

/** [pane] was scrolled for the person, to words they asked for: those are kept now, or a frame just grown would put back the ones before. */
export const holdPlace = (pane: HTMLElement): void => places.get(pane)?.look()

/** A frame in [pane] has another height: what was at the pane's edge is put back there. */
export const keepPlace = (pane: HTMLElement | null): void => {
  if (pane) placeIn(pane).restore()
}
