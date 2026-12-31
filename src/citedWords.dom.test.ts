// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { CITED, COMING_MS, showWords, wordsIn } from './citedWords'
import { PlainBody } from './plainView'

/* Where the words a summary's sentence rests on are in a message (#736). What is drawn where is the browser's: stood in for here. */

const page = (html: string) => {
  document.body.innerHTML = html
  return document.body
}
const found = (html: string, words: string, drawn = () => true) => wordsIn(page(html), words, drawn)?.toString() ?? null

afterEach(() => {
  document.body.innerHTML = ''
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('the words a sentence rests on', () => {
  it('are found whatever the spaces, marks and case, and over the parts of a page', () => {
    expect(found('<p>The hut is\n  booked – “for three”.</p>', 'hut is booked: For Three')).toBe('hut is\n  booked – “for three')
    expect(found('<p>Hello <b>To</b>m,</p><p>See you.</p>', 'Hello Tom,\n\nSee you.')).toBe('Hello Tom,See you')
    expect(found('<p>ポスターは田中さんに頼むつもりです。</p>', '田中さんに頼む')).toBe('田中さんに頼む')
  })

  it('aren’t found inside a word, in a style, or where there are none', () => {
    expect(found('<p>unpaid</p>', 'paid')).toBeNull()
    expect(found('<p>unpaid, then paid</p>', 'paid')).toBe('paid')
    expect(found('<style>.paid {}</style><p>Hello</p>', 'paid')).toBeNull()
    expect(found('<p>Hello</p>', '…')).toBeNull()
  })

  it('are the message’s own rather than those it quotes', () => {
    const root = page('<blockquote><p>Come on Friday</p></blockquote><p>Come on Friday</p>')
    expect(wordsIn(root, 'come on friday', () => true)!.startContainer.parentElement!.closest('blockquote')).toBeNull()
    expect(found('<blockquote>Come on Friday</blockquote>', 'come on friday')).toBe('Come on Friday')
  })

  it('are none that a page hides', () => {
    let n = 0
    expect(found('<div>Come on Friday</div><p>Come on Friday</p>', 'come on friday', () => ++n > 1)).toBe('Come on Friday')
    expect(n).toBe(2)
    expect(found('<p>Come on Friday</p>', 'come on friday', () => false)).toBeNull()
  })

  it('are none that has a size but isn’t seen', () => {
    vi.spyOn(Range.prototype, 'getClientRects').mockReturnValue([new DOMRect(0, 0, 50, 20)] as unknown as DOMRectList)
    const root = page('<div class="pre">Come on Friday</div><p>Come on Friday</p>')
    for (const e of root.children) Object.assign(e, { checkVisibility: () => e.className !== 'pre' })
    expect(wordsIn(root, 'come on friday')!.startContainer.parentElement!.tagName).toBe('P')
  })

  it('are found in a list written in plain text, whose numbers the page draws by itself', () => {
    const list = renderToStaticMarkup(createElement(PlainBody, { text: 'To do:\n1. Bring the keys\n2. Pay Ada' }))
    expect(list).toContain('<ol')
    expect(found(list, '2. Pay Ada')).toBe('Pay Ada')
    expect(found(list, '1. Bring the keys 2. Pay Ada')).toBe('Bring the keysPay Ada')
    // A number the page has as text is one of the words.
    expect(found('<p>Pay on 2. May</p><p>Pay on 3. May</p>', 'on 3. May')).toBe('on 3. May')
  })

  it('are the longest of their lines where the page doesn’t have them as one', () => {
    expect(found('<p>Pay it <a href="https://x.example">here</a> by Friday at noon.</p>', 'Pay it https://x.example/pay by Friday at noon')).toBe('by Friday at noon')
    expect(found('<p>Pay it here.</p>', 'Pay it https://x.example/pay by Friday at noon')).toBeNull()
  })
})

describe('showing them', () => {
  const highlights = new Map<string, unknown>()
  let frames: (() => void)[]
  const step = () => frames.splice(0).forEach(f => f())
  const pane = () => document.querySelector<HTMLElement>('.pane')
  const reader = { pane, edge: () => 100 }

  beforeEach(() => {
    highlights.clear()
    frames = []
    vi.stubGlobal('CSS', { highlights })
    vi.stubGlobal('Highlight', class { constructor(readonly range: Range) {} })
    vi.stubGlobal('requestAnimationFrame', (f: () => void) => frames.push(f))
    vi.stubGlobal('cancelAnimationFrame', () => (frames = []))
    vi.spyOn(Range.prototype, 'getClientRects').mockReturnValue([new DOMRect(0, 0, 50, 20)] as unknown as DOMRectList)
    vi.spyOn(Range.prototype, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 700, 50, 20))
  })
  const item = (inner: string) => {
    page(`<div class="pane"><div class="item">${inner}</div></div>`)
    return document.querySelector<HTMLElement>('.item')!
  }

  it('waits for the message’s text, marks them, and puts them under the toolbar with room above', () => {
    const it = item('<div class="message-text" aria-busy="true">The…</div>')
    const done = vi.fn()
    const stop = showWords(it, 'on Friday', reader, done)
    step()
    expect(done).not.toHaveBeenCalled()
    it.innerHTML = '<div class="message-text">Come on Friday.</div>'
    step()
    expect(done).toHaveBeenCalledWith(true)
    expect(String((highlights.get(CITED) as { range: Range }).range)).toBe('on Friday')
    expect(pane()!.scrollTop).toBe(700 - 48 - 100)
    stop()
    expect(highlights.size).toBe(0)
  })

  it('leaves another’s mark as it goes', () => {
    const one = showWords(item('<div class="message-text">Come on Friday.</div>'), 'Friday', reader, () => {})
    highlights.set(CITED, 'another')
    one()
    expect(highlights.get(CITED)).toBe('another')
  })

  it('shows the message from its start where they aren’t in it, or it doesn’t come', () => {
    const done = vi.fn()
    showWords(item('<div class="message-text">Hello.</div>'), 'on Friday', reader, done)
    expect(done).toHaveBeenLastCalledWith(false)
    showWords(item('<div class="message-text" aria-busy="true"></div>'), 'on Friday', reader, done)
    const now = performance.now()
    vi.spyOn(performance, 'now').mockReturnValue(now + COMING_MS + 100)
    step()
    expect(done).toHaveBeenCalledTimes(2)
    expect(highlights.size).toBe(0)
  })

  /** A message's page in a frame, [tall] px of it drawn; not parsed yet without [html]. */
  const drawFrame = (item: HTMLElement, html: string | null, tall = 1000) => {
    const frame = document.createElement('iframe')
    frame.className = 'mail-html'
    const d = document.implementation.createHTMLDocument()
    d.body.innerHTML = html ?? ''
    Object.defineProperty(d, 'URL', { value: html === null ? 'about:blank' : 'about:srcdoc' })
    Object.defineProperty(d, 'readyState', { value: 'complete' })
    Object.defineProperty(d, 'defaultView', { value: window })
    Object.defineProperty(frame, 'contentDocument', { get: () => d })
    let height = tall
    Object.defineProperty(frame, 'clientHeight', { get: () => height })
    item.replaceChildren(frame)
    return { grow: (to: number) => (height = to), page: d }
  }
  const markedIn = () => (highlights.get(CITED) as { range: Range } | undefined)?.range.startContainer.ownerDocument

  it('waits for a frame to grow to its page, reading the page once', () => {
    const it = item('')
    const frame = drawFrame(it, '<p>Come on Friday.</p>', 80)
    const read = vi.spyOn(frame.page, 'createTreeWalker')
    const done = vi.fn()
    showWords(it, 'on Friday', reader, done)
    step()
    step()
    expect(done).not.toHaveBeenCalled()
    frame.grow(1000)
    step()
    expect(done).toHaveBeenCalledWith(true)
    expect(read).toHaveBeenCalledTimes(1)
  })

  it('gives up on a frame that is never parsed', () => {
    const it = item('')
    drawFrame(it, null)
    const done = vi.fn()
    showWords(it, 'on Friday', reader, done)
    step()
    expect(done).not.toHaveBeenCalled()
    vi.spyOn(performance, 'now').mockReturnValue(performance.now() + COMING_MS + 100)
    step()
    expect(done).toHaveBeenCalledWith(false)
    expect(frames).toHaveLength(0)
  })

  it('marks them in the page that takes its place too, as with Load images, and leaves the reader where they are', async () => {
    const it = item('')
    drawFrame(it, '<p>Come on Friday.</p>')
    const done = vi.fn()
    const stop = showWords(it, 'on Friday', reader, done)
    pane()!.scrollTop = 5
    const next = drawFrame(it, '<p>Come on Friday.</p><img>')
    await vi.waitFor(() => expect(markedIn()).toBe(next.page))
    expect(pane()!.scrollTop).toBe(5)
    expect(done).toHaveBeenCalledTimes(1)
    stop()
    expect(highlights.size).toBe(0)
  })

  it('stopped, it shows nothing', () => {
    const it = item('<div class="message-text" aria-busy="true"></div>')
    const done = vi.fn()
    showWords(it, 'on Friday', reader, done)()
    it.innerHTML = '<div class="message-text">Come on Friday.</div>'
    step()
    expect(done).not.toHaveBeenCalled()
  })
})
