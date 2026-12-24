/*
 * Where the reader is in a long message, kept as its text is laid out again: at another text size or zoom, in a wider or
 * narrower window, or as a picture above comes (#525). The browser keeps the place in a page by itself, but it doesn't
 * see into a frame, and a message's HTML is in one: as the frame grew, the words being read moved down out of view.
 *
 * So each pane remembers the words at the top of what is seen once it has come to rest, and puts them back there when a
 * frame in it has another height ([keepPlace]). A pane at its very top stays there, and one being scrolled is left alone.
 */

/** How long after the last scroll a pane counts as at rest. */
export const REST_MS = 100

/**
 * How long a new size or width may take to be laid out: scrolling in that time is the browser's, keeping its own place
 * around the frames, unless the person does something that scrolls.
 */
export const LAYOUT_MS = 300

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
  private laying: ReturnType<typeof setTimeout> | undefined
  /** Where [restore] left it: a scroll event there isn't the person's. */
  private put: number | null = null

  constructor(private readonly pane: HTMLElement) {
    pane.addEventListener('scroll', this.scrolled, { passive: true })
    heedGestures(pane, () => pane)
    this.look()
  }

  private readonly scrolled = () => {
    if (this.laying !== undefined || this.put === this.pane.scrollTop) return
    this.put = null
    clearTimeout(this.moving)
    this.moving = setTimeout(this.look, REST_MS)
  }

  /** Remembers the words at the edge now. */
  private readonly look = () => {
    clearTimeout(this.moving)
    this.moving = undefined
    this.mark = this.pane.scrollTop > 0 ? markIn(this.pane) : null
  }

  /** The text is about to be laid out again. Where the person has only just scrolled to counts too. */
  settle(): void {
    if (this.moving !== undefined) this.look()
    clearTimeout(this.laying)
    this.laying = setTimeout(this.laidOut, LAYOUT_MS)
  }

  /** The person is scrolling, though the pane may not have moved yet: from here on it is theirs. */
  gesture(): void {
    clearTimeout(this.laying)
    this.put = null
    this.laidOut()
  }

  private readonly laidOut = () => {
    this.laying = undefined
    // Not where it was left: scrolled meanwhile, or nothing in a frame changed and the browser kept the place.
    this.scrolled()
  }

  restore(): void {
    if (!this.mark || this.moving !== undefined) return
    const top = topOf(this.mark)
    if (top === null) return
    const by = top - edgeOf(this.pane) - this.mark.below
    if (Math.abs(by) >= 1) this.pane.scrollTop += by
    this.put = this.pane.scrollTop
  }
}

/** Where what is read begins: under the reader's toolbar, which stays at the pane's top over the messages. */
function edgeOf(pane: HTMLElement): number {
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

function topOf({ frame, at }: Mark): number | null {
  const node = at instanceof Element || 'tagName' in at ? (at as Element) : at.startContainer
  if (!frame.isConnected || node.ownerDocument !== frame.contentDocument || !node.isConnected) return null
  const top = topIn(at)
  return top === null || frame.offsetHeight === 0 ? null : frame.getBoundingClientRect().top + top
}

const places = new WeakMap<HTMLElement, Place>()

const MODIFIERS = new Set(['Control', 'Meta', 'Shift', 'Alt', 'AltGraph'])
/** Those that scroll with Ctrl or Command too (Ctrl+Home); others are shortcuts then, as Ctrl+= for larger text. */
const SCROLL_KEYS = new Set(['ArrowUp', 'ArrowDown', 'PageUp', 'PageDown', 'Home', 'End', ' '])

/**
 * What scrolls [paneOf], done in [target]: the pane, or a frame's page, which keeps its events to itself. The pane as it
 * is then: a page is here before its frame is tall enough for the pane to scroll. The wheel with Ctrl is a zoom.
 * Any key alone counts: more of them scroll than the arrows (Tab, to a link far below), and one that doesn't costs little.
 */
export function heedGestures(target: EventTarget, paneOf: () => HTMLElement | null): void {
  const heed = (e: Event) => {
    const { ctrlKey, metaKey, key } = e as KeyboardEvent
    if (e.type === 'wheel' && ctrlKey) return
    if (e.type === 'keydown' && (MODIFIERS.has(key) || ((ctrlKey || metaKey) && !SCROLL_KEYS.has(key)))) return
    const pane = paneOf()
    if (pane) places.get(pane)?.gesture()
  }
  for (const type of ['wheel', 'touchmove', 'pointerdown', 'keydown']) target.addEventListener(type, heed, { passive: true, capture: true })
}

function placeIn(pane: HTMLElement): Place {
  let place = places.get(pane)
  if (!place) places.set(pane, (place = new Place(pane)))
  return place
}

/** The text of a frame in [pane] is about to be laid out again. */
export const settlePlace = (pane: HTMLElement | null): void => {
  if (pane) placeIn(pane).settle()
}

/** A frame in [pane] has another height: what was at the pane's edge is put back there. */
export const keepPlace = (pane: HTMLElement | null): void => {
  if (pane) placeIn(pane).restore()
}
