// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { heedGestures, keepPlace, LAYOUT_MS, REST_MS, settlePlace } from './readingPlace'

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
  const rest = () => vi.advanceTimersByTime(REST_MS)

  beforeEach(() => {
    vi.useFakeTimers()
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
  afterEach(() => vi.useRealTimers())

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

  it('is kept through the browser’s own scrolling around the frames meanwhile', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    scroll(40 * 20 + 8)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 25)
    // Its own scroll is told of later, and is no one's: the words remembered are the same ones.
    pane.dispatchEvent(new Event('scroll'))
    vi.advanceTimersByTime(LAYOUT_MS + REST_MS)
    line = 30
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 30)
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

  it('scrolled while the text was laid out, and nothing in the frame changed: the new place counts', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    scroll(60 * 20)
    vi.advanceTimersByTime(LAYOUT_MS + REST_MS)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(60 * 25)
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
  ])('scrolled with %s as the text is laid out: it is the person’s, however often frames change', (_, target, event) => {
    heedGestures(frame.contentDocument!, () => pane)
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    target().dispatchEvent(event)
    for (const to of [1200, 1400, 1600]) {
      scroll(to)
      line += 1
      keepPlace(pane)
      expect(pane.scrollTop).toBe(to)
    }
  })

  it('is the person’s from the key on, though the pane has yet to move', () => {
    scroll(40 * 20)
    rest()
    line = 25
    keepPlace(pane)
    pane.dispatchEvent(new KeyboardEvent('keydown', { key: 'Home' }))
    line = 26
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 25)
  })

  it('is kept as pictures come one soon after another, each scroll told of between them', () => {
    scroll(40 * 20)
    rest()
    for (line of [25, 26, 27]) {
      keepPlace(pane)
      expect(pane.scrollTop).toBe(40 * line)
      pane.dispatchEvent(new Event('scroll'))
    }
    // Away, and back to just there: the person's, both times.
    scroll(1200)
    scroll(40 * 27)
    line = 30
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 27)
  })

  it('is kept while one new size follows another', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    vi.advanceTimersByTime(LAYOUT_MS - 50)
    settlePlace(pane)
    vi.advanceTimersByTime(100)
    scroll(40 * 20 + 8)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 25)
  })

  it('is kept in a new size though the one before was scrolled in', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    vi.advanceTimersByTime(LAYOUT_MS - 50)
    pane.dispatchEvent(new Event('pointerdown'))
    settlePlace(pane)
    vi.advanceTimersByTime(100)
    scroll(40 * 20 + 8)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(40 * 25)
  })

  it('scrolled some other way a while after a new size: the person’s, though frames went on changing', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    vi.advanceTimersByTime(LAYOUT_MS - 100)
    line = 25
    keepPlace(pane)
    vi.advanceTimersByTime(150)
    scroll(1200)
    line = 26
    keepPlace(pane)
    expect(pane.scrollTop).toBe(1200)
  })

  it('moved with no gesture as the text was laid out, then clicked: where it is now counts', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    scroll(60 * 20)
    pane.dispatchEvent(new Event('pointerdown'))
    rest()
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(60 * 25)
  })

  it('a zoom, or a key held for one, is no scrolling', () => {
    scroll(40 * 20)
    rest()
    settlePlace(pane)
    for (const e of [new KeyboardEvent('keydown', { key: '=', ctrlKey: true }), Object.assign(new Event('wheel'), { ctrlKey: true }), new KeyboardEvent('keydown', { key: '-', metaKey: true }), new KeyboardEvent('keydown', { key: 'Control', ctrlKey: true }), new KeyboardEvent('keydown', { key: 'Meta', metaKey: true })]) pane.dispatchEvent(e)
    scroll(40 * 20 + 8)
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
