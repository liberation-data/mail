// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { THREADS } from './data'
import type { Thread } from './data'
import { MessageList } from './list'
import type { ListProps } from './list'
import { MOST, rowChanges } from './listMotion'
import { listRows, TOP_ROW } from './rows'

/* Issue #162: what slides as messages leave and come, what doesn't, and that nothing waits for it. */

const thread = (id: string, more: Partial<Thread> = {}): Thread => ({ ...THREADS[0]!, id, conversation: undefined, members: undefined, ...more })
const some = (...ids: string[]) => ids.map(id => thread(id))
const many = (n: number, from = 0) => Array.from({ length: n }, (_, i) => thread(`t${from + i}`))

describe('which rows left and came', () => {
  const changes = (before: readonly Thread[], after: readonly Thread[], gone: string[] = []) => {
    const c = rowChanges(listRows(before), listRows(after), new Set(gone))
    return c && { left: [...c.left], came: [...c.came] }
  }

  it('one gone, several gone, one new at the top, one back', () => {
    expect(changes(some('a', 'b', 'c'), some('a', 'c'))).toEqual({ left: ['b'], came: [] })
    expect(changes(some('a', 'b', 'c', 'd'), some('a', 'd'))).toEqual({ left: ['b', 'c'], came: [] })
    expect(changes(some('a', 'b'), some('n', 'a', 'b'))).toEqual({ left: [], came: ['n'] })
    expect(changes(some('a', 'c'), some('a', 'b', 'c'))).toEqual({ left: [], came: ['b'] })
  })

  it('a conversation a message moves to the top leaves its place and comes in there', () => {
    expect(changes(some('a', 'b', 'c', 'd'), some('c', 'a', 'b', 'd'))).toEqual({ left: ['c'], came: ['c'] })
    expect(changes(some('a', 'b'), some('b', 'a'))).toEqual({ left: ['b'], came: ['b'] })
    // And back down, the one that jumps is still the one that moves.
    expect(changes(some('c', 'a', 'b', 'd'), some('a', 'b', 'c', 'd'))).toEqual({ left: ['c'], came: ['c'] })
  })

  it('a row under a new id, as another thread joins its conversation, is the same row', () => {
    const c = rowChanges(listRows(some('a', 'b', 'c')), listRows([thread('a'), thread('conv', { members: ['b', 'b2'] })]))!
    expect([...c.left]).toEqual(['c'])
    expect([...c.came]).toEqual([])
    expect([...c.renamed]).toEqual([['conv', 'b']])
  })

  it('in a search, the Top hit and the result are rows of their own', () => {
    const [a, b, c] = some('a', 'b', 'c') as [Thread, Thread, Thread]
    const out = rowChanges(listRows([a, b, c], [b, a]), listRows([a, c], [a]))!
    expect([...out.left]).toEqual([TOP_ROW + 'b', 'b'])
  })

  it('an older page at the end is no movement; one back there by Undo is', () => {
    expect(changes(some('a', 'b'), some('a', 'b', 'c', 'd'))).toBeNull()
    expect(changes(many(5), many(120))).toBeNull()
    expect(changes(some('a', 'b'), some('a', 'b', 'c'), ['c'])).toEqual({ left: [], came: ['c'] })
    expect(changes(some('a', 'b', 'c'), some('a', 'c', 'd', 'e'))).toEqual({ left: ['b'], came: [] })
  })

  it(`more than ${MOST} at once, or every row another, is none`, () => {
    expect(changes(many(30), [...many(MOST, 100), ...many(30)])?.came).toHaveLength(MOST)
    expect(changes(many(30), [...many(MOST + 1, 100), ...many(30)])).toBeNull()
    expect(changes(many(30), many(30 - MOST - 1, MOST + 1))).toBeNull()
    expect(changes(some('a', 'b'), some('c', 'd'))).toBeNull()
    expect(changes(many(30), many(30).reverse())).toBeNull()
    expect(changes(some('a'), some('a'))).toBeNull()
  })
})

/*
 * The list itself, over a made-up layout: rows ROW high, one under the other (a search's headings too), in a box VIEW high. A slide is the
 * `from` of an element's animation; `at` is how far along it is seen (1: at its start, 0: done).
 */
const ROW = 100
const VIEW = 600
let scroll = 0
let reduce = false
let hidden = false
let at = 1
interface Slide { el: HTMLElement; from: number; done: boolean; finish: () => void }
let slides: Slide[] = []
const list = () => document.querySelector<HTMLElement>('.list')!
const options = () => [...document.querySelectorAll<HTMLElement>('[role=option]')]
const place = (el: Element) => [...document.querySelectorAll('[role=option], .list-section-heading')].indexOf(el) * ROW
const going = (el: Element) => slides.find(s => s.el === el && !s.done)
/** The rows sliding now, by id, and from how far. */
const sliding = () => Object.fromEntries(slides.filter(s => !s.done && !s.el.inert).map(s => [s.el.dataset.thread ?? s.el.id, s.from]))
const leaving = () => [...document.querySelectorAll<HTMLElement>('[data-moving=out]')]

describe('the list', () => {
  beforeEach(() => {
    scroll = 0
    reduce = hidden = false
    at = 1
    slides = []
    const on = (name: string, get: (this: HTMLElement) => number) =>
      Object.defineProperty(HTMLElement.prototype, name, { configurable: true, get })
    on('clientHeight', function () { return this.classList.contains('list') ? VIEW : ROW })
    on('offsetHeight', () => ROW)
    on('offsetTop', function () { return place(this) })
    Object.defineProperty(HTMLElement.prototype, 'scrollTop', { configurable: true, get() { return this.classList.contains('list') ? scroll : 0 }, set(v: number) { scroll = v } })
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      const top = this.classList.contains('list') ? 0 : place(this) - scroll + (going(this)?.from ?? 0) * at
      return { top, bottom: top + ROW, height: ROW, width: 380, left: 0, right: 380, x: 0, y: top, toJSON: () => ({}) }
    })
    HTMLElement.prototype.scrollIntoView = () => {}
    HTMLElement.prototype.animate = function (this: HTMLElement, frames: Keyframe[]) {
      const s: Slide & { onfinish?: () => void; cancel: () => void } = {
        el: this,
        from: Number(/translateY\((.*)px\)/.exec(String(frames[0]!.transform))?.[1] ?? 0),
        done: false,
        finish() { s.done = true; s.onfinish?.() },
        cancel() { s.done = true },
      }
      slides.push(s)
      return s as unknown as Animation
    } as never
    vi.stubGlobal('matchMedia', () => ({ matches: reduce, addEventListener() {}, removeEventListener() {} }))
    vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
  })
  afterEach(() => {
    cleanup()
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
    for (const name of ['clientHeight', 'offsetHeight', 'offsetTop', 'scrollTop', 'animate', 'scrollIntoView']) delete (HTMLElement.prototype as never as Record<string, unknown>)[name]
  })

  const onSelect = vi.fn()
  const props = (threads: readonly Thread[], more: Partial<ListProps> = {}): ListProps => ({
    threads,
    selected: null,
    onSelect,
    actions: () => ({ leading: { label: 'Flag', run: () => {} }, trailing: { label: 'Trash', run: () => {} } }) as never,
    empty: <p>Empty.</p>,
    label: 'Inbox',
    onDelete: () => {},
    ...more,
  })
  const show = (threads: readonly Thread[], more: Partial<ListProps> = {}) => {
    const r = render(<MessageList {...props(threads, more)} />)
    return (next: readonly Thread[], now: Partial<ListProps> = more) => act(() => r.rerender(<MessageList {...props(next, now)} />))
  }

  it('a row deleted: those below slide up from where they were, over it; those above stay', () => {
    const change = show(some('a', 'b', 'c', 'd'))
    expect(slides).toEqual([])
    change(some('a', 'c', 'd'))
    expect(sliding()).toEqual({ c: ROW, d: ROW })
    // Gone to everyone but the eye, and then from the page.
    const [was] = leaving()
    expect(was!.style.top).toBe(`${ROW}px`)
    expect(was!.inert).toBe(true)
    expect(was!.getAttribute('aria-hidden')).toBe('true')
    expect(['id', 'role', 'aria-selected', 'data-thread'].filter(n => was!.hasAttribute(n))).toEqual([])
    expect(options()).toHaveLength(3)
    act(() => slides.forEach(s => s.finish()))
    expect(leaving()).toEqual([])
    expect(document.querySelector('[data-moving]')).toBeNull()
  })

  it('several at once move as one', () => {
    show(some('a', 'b', 'c', 'd', 'e'))(some('a', 'e'))
    expect(sliding()).toEqual({ e: 3 * ROW })
    expect(leaving()).toHaveLength(3)
  })

  it('Undo: the row slides back in and pushes the rest down, at the end of the list too', () => {
    const change = show(some('a', 'b', 'c'))
    change(some('a', 'c'))
    slides.forEach(s => s.finish())
    change(some('a', 'b', 'c'))
    expect(sliding()).toEqual({ b: -ROW, c: -ROW })
    slides.forEach(s => s.finish())
    change(some('a', 'b'))
    slides.forEach(s => s.finish())
    change(some('a', 'b', 'c'))
    expect(sliding()).toEqual({ c: -ROW })
  })

  it('new mail at the top pushes every row down, two as one', () => {
    show(some('a', 'b'))(some('m', 'n', 'a', 'b'))
    expect(sliding()).toEqual({ m: -2 * ROW, n: -2 * ROW, a: -2 * ROW, b: -2 * ROW })
  })

  it('a conversation with a new message comes in at the top, and the rows it passed make room', () => {
    show(some('a', 'b', 'c', 'd'))(some('c', 'a', 'b', 'd'))
    expect(sliding()).toEqual({ c: -ROW, a: -ROW, b: -ROW })
    expect(leaving().map(e => e.style.top)).toEqual([`${2 * ROW}px`])
  })

  it('a search’s headings move with their rows', () => {
    const [a, b, c] = some('a', 'b', 'c') as [Thread, Thread, Thread]
    show([a, b, c], { top: [a, b] })([b, c], { top: [b] })
    expect(sliding()).toMatchObject({ 'list-section-all': ROW, c: 2 * ROW })
    expect(leaving().map(e => e.parentElement!.className)).toEqual(['list-leaving', 'list-leaving'])
  })

  it('scrolled down: mail above what is read moves nothing; a delete in sight still closes its gap', () => {
    scroll = 5 * ROW
    const change = show(many(30))
    change([thread('n'), ...many(30)])
    expect(slides).toEqual([])
    change([thread('n'), ...many(30).filter(t => t.id !== 't6')])
    expect(sliding()).toMatchObject({ t7: ROW, t8: ROW })
    expect(sliding()).not.toHaveProperty('t5')
  })

  it('only rows near the screen are measured and moved, however long the list', () => {
    const all = many(500)
    const change = show(all)
    const measured = vi.mocked(HTMLElement.prototype.getBoundingClientRect)
    measured.mockClear()
    change(all.slice(1))
    expect(measured.mock.calls.length).toBeLessThan(40)
    expect(Object.keys(sliding()).length).toBeLessThan(15)
  })

  describe('rapid deletes', () => {
    it('each starts from where the rows are seen then, with the list right at once', () => {
      let left = many(20)
      const change = show(left)
      at = 0.5
      for (let i = 0; i < 10; i++) {
        left = left.slice(1)
        change(left, { selected: left[0]!.id })
        expect(options().map(o => o.dataset.thread)).toEqual(left.map(t => t.id))
        expect(list().querySelector('[aria-selected=true]')?.id).toBe(`row-${left[0]!.id}`)
      }
      // Half of each movement done before the next: never more than two rows behind, and one slide a row.
      expect(sliding()['t10']).toBeCloseTo(2 * ROW, -1)
      const now = slides.filter(s => !s.done && !s.el.inert).map(s => s.el)
      expect(new Set(now).size).toBe(now.length)
    })

    it('the selection moving on part-way: the slide goes on from there, and the list scrolls by rows at rest', () => {
      const change = show(some('a', 'b', 'c', 'd'), { selected: 'a' })
      change(some('b', 'c', 'd'), { selected: 'b' })
      at = 0.5
      const seen: number[] = []
      HTMLElement.prototype.scrollIntoView = function (this: HTMLElement) { seen.push(this.getBoundingClientRect().top) }
      change(some('b', 'c', 'd'), { selected: 'c' })
      expect(seen).toEqual([ROW])
      expect(sliding()).toEqual({ b: ROW / 2, c: ROW / 2, d: ROW / 2 })
    })
  })

  describe('nothing slides', () => {
    const none = (why: string, go: () => void) => it(why, () => {
      go()
      expect(slides).toEqual([])
      expect(leaving()).toEqual([])
    })
    none('as the list is first drawn', () => void show(many(5)))
    none('in another mailbox, search or filter', () => show(many(5), { name: 'inbox' })(many(4), { name: 'inbox unread' }))
    none('as an older page comes in', () => show(many(5))(many(15)))
    none('in a large change', () => show(many(40))([...many(20, 100), ...many(40)]))
    none('when nothing but the selection or a row’s own words changed', () => show(many(5), { selected: 't1' })(many(5).map(t => ({ ...t, unread: !t.unread })), { selected: 't2' }))
    none('while rows are on their way, nor as the last of them come', () => {
      const change = show(many(5), { still: true })
      change([thread('n'), ...many(5)], { still: true })
      change([thread('m'), thread('n'), ...many(5)], { still: false })
    })
    none('in a window out of sight', () => {
      hidden = true
      show(many(5))(many(4, 1))
    })
    none('under reduced motion', () => {
      reduce = true
      show(many(5))(many(4, 1))
    })
  })

  it('leaving for another mailbox part-way ends it at once', () => {
    const change = show(many(5), { name: 'inbox' })
    change(many(4, 1), { name: 'inbox' })
    expect(Object.keys(sliding())).toHaveLength(4)
    change(many(4, 1), { name: 'sent' })
    expect(sliding()).toEqual({})
    expect(leaving()).toEqual([])
    expect(document.querySelector('[data-moving]')).toBeNull()
  })

  it('the last row back part-way, while the picture of it is leaving: that stays a picture, and goes', () => {
    const change = show(some('a', 'b'))
    change(some('a'))
    change(some('a', 'b'))
    expect(leaving()).toHaveLength(1)
    expect(sliding()).toEqual({ b: -ROW })
    change(some('a'))
    // Beside the list's own row there is only the layer the pictures are in, so none holds a place open.
    expect([...list().children].map(e => e.id || e.className)).toEqual(['row-a', 'list-leaving'])
    expect(leaving().every(e => e.parentElement!.className === 'list-leaving')).toBe(true)
    act(() => slides.forEach(s => s.finish()))
    expect(leaving()).toEqual([])
  })

  it('scrolled to the end: the picture of one deleted just before goes as the next is, as the list scrolls back', () => {
    const left = many(30)
    scroll = 25 * ROW
    const change = show(left)
    change(left.slice(0, 29))
    expect(leaving()).toHaveLength(1)
    change(left.slice(0, 28))
    // Its own only: the one before it would jump down as the shorter list scrolls back.
    expect(leaving().map(e => e.style.top)).toEqual([`${28 * ROW}px`])
  })

  it('an animation that can’t be made leaves the list at rest, not the window gone', () => {
    const change = show(some('a', 'b', 'c'))
    HTMLElement.prototype.animate = () => { throw new TypeError('easing') }
    change(some('a', 'c'))
    change(some('n', 'a', 'c'))
    expect(options().map(o => o.dataset.thread)).toEqual(['n', 'a', 'c'])
    expect(document.querySelector('[data-moving]')).toBeNull()
  })

  it('a tap acts on the row pressed, not the one that slid under the finger', () => {
    // A tap's click goes to what is there as the finger lifts.
    onSelect.mockClear()
    const moved = vi.fn()
    show(some('a', 'b', 'c'), { badge: t => <button onClick={() => moved(t.id)}>Move to Inbox</button> })
    const text = (id: string) => document.querySelector(`#row-${id} .row-snippet`)!
    const button = (id: string) => document.querySelector(`#row-${id} button`)!
    const tap = (down: Element, up: Element) => {
      fireEvent.pointerDown(down, { clientX: 50, clientY: 150, pointerType: 'touch' })
      fireEvent.click(up, { clientX: 50, clientY: 156, detail: 1 })
    }
    tap(text('b'), text('c'))
    tap(text('b'), button('c'))
    expect(onSelect.mock.calls).toEqual([['b', 'b'], ['b', 'b']])
    tap(button('b'), button('c'))
    expect(moved).not.toHaveBeenCalled()
    tap(button('b'), button('b'))
    expect(moved.mock.calls).toEqual([['b']])
  })

  it('a row swiped to Trash that stays in the list is a row again, for another swipe, and only for a new one', async () => {
    const run = vi.fn()
    show(some('a', 'b'), { actions: () => ({ leading: { label: 'Flag', run() {} }, trailing: { label: 'Trash', removes: true, run } }) as never })
    const swipe = () => document.querySelector<HTMLElement>('#row-b .swipe')!
    swipe().setPointerCapture = () => {}
    const full = async () => {
      fireEvent.pointerDown(swipe(), { pointerType: 'touch', pointerId: 1, clientX: 370, clientY: 150 })
      for (const x of [300, 200, 100, -400]) fireEvent.pointerMove(swipe(), { pointerType: 'touch', pointerId: 1, clientX: x, clientY: 150 })
      fireEvent.pointerUp(swipe(), { pointerType: 'touch', pointerId: 1, clientX: -400, clientY: 150 })
      await act(() => new Promise(r => setTimeout(r, 1000)))
    }
    for (const times of [1, 2]) {
      await full()
      expect(run).toHaveBeenCalledTimes(times)
      expect(swipe().dataset.phase).toBe('rest')
      expect(swipe().querySelector('.swipe-actions')).toBeNull()
      expect(swipe().querySelector<HTMLElement>('.swipe-content')!.style.transform).toBe('')
    }
    // A trackpad's swipe, 16 ms a step: fingers from rest, then the glide, slowing, through a stall of 600 ms (#220).
    let t = performance.now()
    const steps = async (dxs: readonly number[], gaps: readonly number[] = []) => {
      dxs.forEach((dx, i) => {
        const ev = new WheelEvent('wheel', { deltaX: dx, deltaY: 0, bubbles: true, cancelable: true })
        Object.defineProperty(ev, 'timeStamp', { value: (t += gaps[i] ?? 16) })
        swipe().dispatchEvent(ev)
      })
      await act(() => new Promise(r => setTimeout(r, 400)))
    }
    const swipeFrom = [4, 10, 18, 26, 34, ...Array<number>(25).fill(39)]
    await steps([...swipeFrom, 36, 33, 30])
    expect(run).toHaveBeenCalledTimes(3)
    // What is left of it doesn't take the row away again, however it pauses...
    await steps([28, 26, 600, 12, 11, 10, 9, 8], [16, 16, 600])
    expect(run).toHaveBeenCalledTimes(3)
    // ...but a new swipe does.
    await steps(swipeFrom, [200])
    expect(run).toHaveBeenCalledTimes(4)
  })

  it('a right press opens the menu of the row pressed, where the menu waits for the release (Windows)', () => {
    const menu = vi.fn((_: Thread, row: string) => [{ id: row, label: row, run: () => {} }] as never)
    show(some('a', 'b', 'c'), { menu })
    fireEvent.pointerDown(document.querySelector('#row-b .row-subject')!, { clientX: 50, clientY: 150, button: 2 })
    fireEvent.contextMenu(document.querySelector('#row-c .row-subject')!, { clientX: 50, clientY: 150 })
    expect(menu.mock.calls.map(c => c[1])).toEqual(['b'])
  })

  it('a press that ended in no click has no part in what a key does later', () => {
    // Let go outside the list, or a touch that became a scroll.
    onSelect.mockClear()
    const moved = vi.fn()
    const menu = vi.fn((_: Thread, row: string) => [{ id: row, label: row, run: () => {} }] as never)
    show(some('a', 'b', 'c'), { menu, badge: t => <button onClick={e => { e.stopPropagation(); moved(t.id) }}>Move to Inbox</button> })
    const press = () => fireEvent.pointerDown(document.querySelector('#row-b .row-subject')!, { clientX: 50, clientY: 150 })
    const button = document.querySelector('#row-c button')!
    // Return or Space on a button, or a screen reader's press: a click of no presses (detail 0).
    press()
    fireEvent.click(button, { clientX: 50, clientY: 150, detail: 0 })
    expect(moved.mock.calls).toEqual([['c']])
    expect(onSelect).not.toHaveBeenCalled()
    // The menu key, or Shift+F10.
    for (const key of [{ key: 'ContextMenu' }, { key: 'F10', shiftKey: true }]) {
      press()
      fireEvent.keyDown(button, key)
      menu.mockClear()
      fireEvent.contextMenu(button, { clientX: 50, clientY: 150 })
      expect(menu.mock.calls.map(c => c[1])).toEqual(['c'])
    }
  })

  it('a double click whose second press lands on a row that slid in opens neither', () => {
    const onOpen = vi.fn()
    show(some('a', 'b', 'c'), { onOpen })
    const at = (id: string) => document.querySelector(`#row-${id} .row-subject`)!
    const twice = (one: string, two: string) => {
      fireEvent.pointerDown(at(one))
      fireEvent.pointerDown(at(two))
      fireEvent.doubleClick(at(two))
    }
    twice('b', 'c')
    expect(onOpen).not.toHaveBeenCalled()
    twice('c', 'c')
    expect(onOpen.mock.calls.map(c => c[0].id)).toEqual(['c'])
  })

  it('a click whose row slid from under the pointer chooses the row pressed', () => {
    onSelect.mockClear()
    show(some('a', 'b', 'c'))
    const press = (id: string) => fireEvent.pointerDown(document.querySelector(`#row-${id} .row-subject`)!, { clientX: 50, clientY: 150 })
    press('b')
    fireEvent.click(list(), { clientX: 50, clientY: 150, detail: 1 })
    expect(onSelect.mock.calls).toEqual([['b', 'b']])
    // A press carried to another row is no click, nor is one on the space below the rows.
    press('b')
    fireEvent.click(list(), { clientX: 50, clientY: 260, detail: 1 })
    fireEvent.pointerDown(list(), { clientX: 50, clientY: 500 })
    fireEvent.click(list(), { clientX: 50, clientY: 500, detail: 1 })
    expect(onSelect).toHaveBeenCalledTimes(1)
  })
})
