// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { showWords } from './citedWords'
import { edgeOf, heedGestures, keepPlace, REST_MS, settlePlace } from './readingPlace'

/*
 * The words at the top of the reader kept there as a message's frame is laid out again (#525). happy-dom lays nothing
 * out, so the geometry is made up: a pane 600 px high at y 100, a frame at the top of it holding a line of 20 px to each
 * [line] px, and the browser's caretRangeFromPoint as it would answer.
 */

const EDGE = 100

describe('the place in a long message', () => {
  let pane: HTMLElement
  let frame: HTMLIFrameElement
  let line: number
  let lines: Text[]
  const box = (top: number, height: number) => ({ top, height, bottom: top + height, left: 0, right: 800, width: 800, x: 0, y: top, toJSON: () => null }) as DOMRect
  const scroll = (to: number) => {
    pane.scrollTop = to
    pane.dispatchEvent(new Event('scroll'))
  }
  /** Tells of another height, as the browser does of those observed. */
  let resized: () => void
  let observed: Element[]
  const rest = () => vi.advanceTimersByTime(REST_MS)

  beforeEach(() => {
    vi.useFakeTimers()
    observed = []
    vi.stubGlobal('ResizeObserver', class {
      constructor(told: () => void) { resized = told }
      observe(e: Element) { observed.push(e) }
      disconnect() { observed = [] }
    })
    line = 20
    document.body.innerHTML = '<div class="reader"><iframe class="mail-html"></iframe></div>'
    pane = document.querySelector('.reader')!
    frame = document.querySelector('iframe')!
    const d = document.implementation.createHTMLDocument()
    for (let i = 0; i < 200; i++) d.body.append(Object.assign(d.createElement('p'), { textContent: `line ${i}` }))
    lines = [...d.querySelectorAll('p')].map(p => p.firstChild as Text)
    Object.defineProperty(frame, 'contentDocument', { value: d })
    Object.defineProperty(frame, 'offsetHeight', { configurable: true, get: () => lines.length * line })
    pane.getBoundingClientRect = () => box(EDGE, 600)
    frame.getBoundingClientRect = () => box(EDGE - pane.scrollTop, lines.length * line)
    d.elementFromPoint = () => d.body
    d.caretRangeFromPoint = (_x, y) => {
      const text = lines[Math.floor(y / line)]
      if (!text) return null
      const at = d.createRange()
      at.setStart(text, 0)
      at.getBoundingClientRect = () => box(lines.indexOf(text) * line, 16)
      return at
    }
    keepPlace(pane)
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.unstubAllGlobals()
  })

  it('is kept as the text grows, and as it goes back', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 25)
    settlePlace(pane)
    line = 20
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 20)
  })

  it('is at the words a summary’s sentence led to at once, not where it was before (#736)', () => {
    scroll(40 * 20)
    rest()
    const d = frame.contentDocument!
    Object.defineProperty(d, 'URL', { value: 'about:srcdoc' })
    Object.defineProperty(d, 'readyState', { value: 'complete' })
    Object.defineProperty(frame, 'clientHeight', { value: lines.length * line })
    vi.spyOn(Range.prototype, 'getClientRects').mockReturnValue([box(0, 16)] as unknown as DOMRectList)
    vi.spyOn(Range.prototype, 'getBoundingClientRect').mockImplementation(function (this: Range) {
      return box(lines.indexOf(this.startContainer as Text) * line, 16)
    })
    const done = vi.fn()
    const stop = showWords(pane, 'line 80', { pane: () => pane, edge: edgeOf }, done)
    expect(done).toHaveBeenCalledWith(true)
    const there = pane.scrollTop
    expect(there).toBe(80 * 20 - 48)
    // The frame it is in grew in the same moment: told of before the scroll is.
    resized()
    expect(pane.scrollTop).toBe(there)
    stop()
    vi.restoreAllMocks()
  })

  it('is kept here alone, not by the browser too, while it is in a message’s frame', () => {
    expect(pane.style.overflowAnchor).toBe('')
    expect(observed).toEqual([])
    scroll(40 * 20)
    rest()
    expect(pane.style.overflowAnchor).toBe('none')
    // Whatever in the pane has another height.
    expect(observed).toEqual([...pane.children])
    line = 25
    resized()
    expect(pane.scrollTop).toBe(40 * 25)
    // Its own scroll is told of later, and is no one's: the words remembered are the same ones.
    pane.dispatchEvent(new Event('scroll'))
    line = 30
    resized()
    expect(pane.scrollTop).toBe(40 * 30)
    scroll(0)
    rest()
    expect(pane.style.overflowAnchor).toBe('')
    expect(observed).toEqual([])
  })

  it('is kept by the browser while the person scrolls', () => {
    scroll(40 * 20)
    rest()
    scroll(41 * 20)
    expect(pane.style.overflowAnchor).toBe('')
    rest()
    expect(pane.style.overflowAnchor).toBe('none')
    pane.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
    expect(pane.style.overflowAnchor).toBe('')
  })

  it('is no other for a last scroll told of late, once the text is about to change', () => {
    scroll(40 * 20)
    rest()
    scroll(60 * 20)
    settlePlace(pane)
    pane.dispatchEvent(new Event('scroll'))
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(60 * 25)
  })

  it('is put back when the pane is too short for it for a moment, as what is above it folds', () => {
    let tall = 4000
    let above = 1000
    Object.defineProperty(pane, 'scrollHeight', { get: () => tall })
    Object.defineProperty(pane, 'clientHeight', { get: () => 600 })
    frame.getBoundingClientRect = () => box(EDGE + above - pane.scrollTop, lines.length * line)
    scroll(1000 + 100 * 20)
    rest()
    tall = 3000
    above = 0
    // The browser's, to the new end; [sizes] is told after.
    scroll(2400)
    expect(pane.scrollTop).toBe(100 * 20)
    resized()
    expect(pane.scrollTop).toBe(100 * 20)
    // To the end, no shorter than it was: the person's.
    scroll(2400)
    resized()
    expect(pane.scrollTop).toBe(2400)
  })

  it('is watched for in what comes into the pane later', async () => {
    scroll(40 * 20)
    rest()
    pane.prepend(document.createElement('p'))
    await vi.advanceTimersByTimeAsync(1)
    expect(observed).toEqual([...pane.children])
    expect(observed).toHaveLength(2)
  })

  it('is the browser’s to keep once its message is folded', () => {
    scroll(40 * 20)
    rest()
    frame.remove()
    resized()
    expect(pane.style.overflowAnchor).toBe('')
    expect(pane.scrollTop).toBe(40 * 20)
  })

  it('is where the person had only just scrolled to', () => {
    scroll(40 * 20)
    rest()
    scroll(90 * 20)
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(90 * 25)
  })

  it('is the person’s to change: a pane being scrolled is left alone, and then has its new place', () => {
    scroll(40 * 20)
    rest()
    scroll(55 * 20)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(55 * 20)
    rest()
    // Line 44 is there now.
    line = 50
    keepPlace(pane)
    expect(pane.scrollTop).toBe(44 * 50)
    scroll(10 * 50)
    rest()
    line = 20
    keepPlace(pane)
    expect(pane.scrollTop).toBe(10 * 20)
  })

  it('scrolled as the text is laid out: it is the person’s, however often frames change', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    for (const to of [1200, 1400, 1600]) {
      scroll(to)
      line += 1
      keepPlace(pane)
      resized()
      expect(pane.scrollTop).toBe(to)
    }
    // Back to just where it was put before: the person's too.
    scroll(1000)
    line += 1
    keepPlace(pane)
    expect(pane.scrollTop).toBe(1000)
  })

  it.each([
    ['the wheel', () => pane, new Event('wheel')],
    ['the wheel with Command', () => pane, Object.assign(new Event('wheel'), { metaKey: true })],
    ['the wheel over a message', () => frame.contentDocument!, new Event('wheel')],
    ['a finger', () => frame.contentDocument!, new Event('touchmove')],
    ['its scroll bar', () => pane, new Event('pointerdown')],
    ['a key', () => pane, new KeyboardEvent('keydown', { key: 'PageDown' })],
    ['Tab, to a link', () => frame.contentDocument!, new KeyboardEvent('keydown', { key: 'Tab' })],
    ['a key with Ctrl', () => pane, new KeyboardEvent('keydown', { key: 'Home', ctrlKey: true })],
    ['a key with Command', () => pane, new KeyboardEvent('keydown', { key: 'ArrowUp', metaKey: true })],
  ])('is the person’s from %s on, though the pane has yet to move', (_, target, event) => {
    heedGestures(frame.contentDocument!, () => pane)
    scroll(40 * 20)
    rest()
    target().dispatchEvent(event)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 20)
  })

  it('a zoom, a shortcut or a key held for one is no scrolling', () => {
    scroll(40 * 20)
    rest()
    for (const e of [
      Object.assign(new Event('wheel'), { ctrlKey: true }), new KeyboardEvent('keydown', { key: '=', ctrlKey: true }), new KeyboardEvent('keydown', { key: '-', metaKey: true }),
      new KeyboardEvent('keydown', { key: 'Control', ctrlKey: true }), new KeyboardEvent('keydown', { key: 'Shift' }),
    ]) pane.dispatchEvent(e)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 25)
  })

  it('is of what can be seen, under the reader’s toolbar', () => {
    const tools = Object.assign(document.createElement('div'), { className: 'reader-tools' })
    tools.getBoundingClientRect = () => box(EDGE, 45)
    pane.prepend(tools)
    scroll(40 * 20)
    rest()
    // Line 42 is cut by the toolbar, 43 the first to be read, 15 px under it: 60 px from the pane's top.
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(43 * 25 - 60)
  })

  it('at the very top stays the top', () => {
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(0)
    // Also having been elsewhere.
    scroll(40 * 25)
    rest()
    scroll(0)
    rest()
    line = 20
    keepPlace(pane)
    expect(pane.scrollTop).toBe(0)
  })

  it('in a message hidden meanwhile is left', () => {
    scroll(40 * 20)
    rest()
    Object.defineProperty(frame, 'offsetHeight', { value: 0 })
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 20)
  })

  it('in a message no longer shown is forgotten', () => {
    scroll(40 * 20)
    rest()
    frame.remove()
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 20)
  })
})
