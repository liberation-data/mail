// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { keepPlace, LAYOUT_MS, REST_MS, settlePlace } from './readingPlace'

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
  /** Which line is at the pane's edge, and how far below it. */
  const top = () => [pane.scrollTop / line, 0].map(Math.floor)[0]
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
    Object.defineProperty(frame, 'offsetHeight', { get: () => lines.length * line })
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
    scroll(50 * 20)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(50 * 20)
    rest()
    line = 50
    keepPlace(pane)
    expect(top()).toBe(40)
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

  it('at the very top stays the top', () => {
    settlePlace(pane)
    line = 25
    keepPlace(pane)
    expect(pane.scrollTop).toBe(0)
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
