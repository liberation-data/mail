import { parsedIn } from './mailHtml'
import { holdPlace } from './readingPlace'

/*
 * The words a sentence of a summary rests on, shown where the message has them (#736): found in the message as drawn,
 * marked, and brought to the top of the reader. Its HTML is in a frame of its own, which runs nothing: the words are
 * marked from here with a highlight (CSS Custom Highlight API), which changes nothing in the page.
 */

/** The name of the highlight, styled for a message's own page in mailHtml.ts and for plain text in mail.css. */
export const CITED = 'mail-cited'

/** Letters, digits and marks, in lower case: what words are compared by. The service finds them much the same way (Citations.kt). */
const KEPT = /[\p{L}\p{Nd}\p{Mn}\p{Mc}\p{Cs}]/u
/** Scripts written with no spaces have no edges to words (from Thai's letters on). */
const joined = (a: string | undefined, b: string | undefined) => Boolean(a && b && KEPT.test(a) && KEPT.test(b) && a < '\u0E00' && b < '\u0E00')

interface Folded {
  readonly text: string
  readonly at: readonly { readonly node: Text; readonly i: number }[]
}

function fold(nodes: readonly Text[]): Folded {
  let text = ''
  const at: { node: Text; i: number }[] = []
  for (const node of nodes) {
    const s = node.data
    for (let i = 0; i < s.length; i++) {
      const c = s[i]!
      if (!KEPT.test(c)) continue
      // One for one: "İ" in lower case is two.
      text += c.toLowerCase()[0]!
      at.push({ node, i })
    }
  }
  return { text, at }
}

const foldWords = (s: string) => [...s.split('')].filter(c => KEPT.test(c)).map(c => c.toLowerCase()[0]!).join('')

const QUOTED = 'blockquote, .gmail_quote'
/** Fewer letters than this say nothing of where they are. */
const LEAST = 3
/** Of a part of the words, where the whole isn't there as one. */
const LEAST_PART = 12
/** The number of an item of a list written in plain text ("2. ", "2) "): the page draws a list there (plainText.ts), whose numbers aren't text of its own. */
const NUMBERED = /(?<!\S)\d{1,9}[.)](?!\S)/g

/**
 * Where [words] are in [root], as drawn: spaces and marks aside, as a page has its own between its parts. Not in a quote
 * of an earlier message where they are elsewhere too, as the summary goes by what each message says itself. Where they
 * aren't there as one (an address in between, that the page has under a link), the longest line of them that is.
 */
export function wordsIn(root: Element, words: string, drawn: (r: Range) => boolean = isDrawn): Range | null {
  const d = root.ownerDocument
  const nodes: Text[] = []
  const walk = d.createTreeWalker(root, NodeFilter.SHOW_TEXT)
  for (let n = walk.nextNode(); n; n = walk.nextNode()) if (!n.parentElement?.closest('style, script, title')) nodes.push(n as Text)
  const page = fold(nodes)
  const find = (part: string, least: number): Range | null => {
    const w = foldWords(part)
    if (w.length < least) return null
    let quoted: Range | null = null
    for (let i = page.text.indexOf(w); i >= 0; i = page.text.indexOf(w, i + 1)) {
      const from = page.at[i]!
      const to = page.at[i + w.length - 1]!
      if (joined(from.node.data[from.i - 1], from.node.data[from.i]) || joined(to.node.data[to.i], to.node.data[to.i + 1])) continue
      const range = d.createRange()
      range.setStart(from.node, from.i)
      range.setEnd(to.node, to.i + 1)
      if (!drawn(range)) continue
      if (!from.node.parentElement?.closest(QUOTED)) return range
      quoted ??= range
    }
    return quoted
  }
  const parts = words.split(/\n+|\S*:\/\/\S*/).sort((a, b) => b.length - a.length)
  return find(words, LEAST) ?? find(words.replace(NUMBERED, ' '), LEAST) ?? parts.reduce<Range | null>((found, p) => found ?? find(p, LEAST_PART), null)
}

/** Not in what a newsletter hides, as the line it has a list show: some of it has a size all the same. */
function isDrawn(r: Range): boolean {
  if (![...r.getClientRects()].some(b => b.width > 1 && b.height > 1)) return false
  return r.startContainer.parentElement?.checkVisibility?.({ opacityProperty: true, visibilityProperty: true }) !== false
}

type Marks = { readonly CSS?: { readonly highlights?: Map<string, unknown> }; readonly Highlight?: new (r: Range) => unknown }

/** Marks [range] in its page, alone. Gives what takes the mark away. */
function mark(range: Range): () => void {
  // The page's own: a highlight of this window's draws nothing in a frame.
  const w = range.startContainer.ownerDocument?.defaultView as unknown as Marks | null
  if (!w?.CSS?.highlights || !w.Highlight) return () => {}
  const highlights = w.CSS.highlights
  const of = new w.Highlight(range)
  highlights.set(CITED, of)
  return () => void (highlights.get(CITED) === of && highlights.delete(CITED))
}

/** How long a message may take to come and be drawn before it is shown as it is (ms). */
export const COMING_MS = 8000
/** Clear of the edge the words are put under. */
const ROOM = 48

/**
 * Shows [words] in [item], a message being opened in the reader: waits for its text and its page, marks the words and
 * scrolls [pane] to them, under [edge]. [done] hears whether they were found; without them the message is shown from its
 * start. Another page in its place (Load images) has them marked too, where the reader is. Gives what stops it, and takes
 * the mark away.
 */
export function showWords(item: HTMLElement, words: string, reader: { readonly pane: () => HTMLElement | null; readonly edge: (pane: HTMLElement) => number }, done: (found: boolean) => void): () => void {
  let unmark = () => {}
  let id = 0
  let shown = false
  let until = performance.now() + COMING_MS
  /** Where they were last looked for: a long page is read once, not at each frame. */
  let root: Element | null = null
  let range: Range | null = null
  let drawnIn: HTMLIFrameElement | null = null
  const frameIn = () => item.querySelector<HTMLIFrameElement>('iframe.mail-html')
  const scrollTo = (top: number) => {
    const pane = reader.pane()
    if (!pane) return
    pane.scrollTop += top - reader.edge(pane)
    holdPlace(pane)
  }
  const look = () => {
    const late = performance.now() > until
    const frame = frameIn()
    const now = frame ? (parsedIn(frame)?.body ?? null) : item.querySelector('.message-text:not([aria-busy])')
    if (now !== root) {
      root = now
      range = root && wordsIn(root, words)
    }
    const box = range?.getBoundingClientRect()
    // The frame grows to its page a moment after it is parsed: until then the pane may be too short to scroll there.
    if (!late && (!root || (frame && box && box.bottom > frame.clientHeight))) {
      id = requestAnimationFrame(look)
      return
    }
    if (range) unmark = mark(range)
    if (!shown) {
      scrollTo(range && box ? (frame?.getBoundingClientRect().top ?? 0) + box.top - ROOM : item.getBoundingClientRect().top)
      done(Boolean(range))
    }
    shown = true
    pages.disconnect()
    pages.observe(item, { childList: true, subtree: true })
    drawnIn = frame
  }
  const pages = new MutationObserver(() => {
    if (frameIn() === drawnIn) return
    pages.disconnect()
    unmark()
    until = performance.now() + COMING_MS
    look()
  })
  look()
  return () => {
    cancelAnimationFrame(id)
    pages.disconnect()
    unmark()
  }
}
