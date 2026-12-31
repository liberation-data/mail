// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { CITED, COMING_MS, showWords, wordsIn } from './citedWords'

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

  it('stopped, it shows nothing', () => {
    const it = item('<div class="message-text" aria-busy="true"></div>')
    const done = vi.fn()
    showWords(it, 'on Friday', reader, done)()
    it.innerHTML = '<div class="message-text">Come on Friday.</div>'
    step()
    expect(done).not.toHaveBeenCalled()
  })
})
