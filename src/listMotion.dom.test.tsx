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
    on('clientHeight', function () { return this.className === 'list' ? VIEW : ROW })
    on('offsetHeight', () => ROW)
    on('offsetTop', function () { return place(this) })
    Object.defineProperty(HTMLElement.prototype, 'scrollTop', { configurable: true, get() { return this.className === 'list' ? scroll : 0 }, set(v: number) { scroll = v } })
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      const top = this.className === 'list' ? 0 : place(this) - scroll + (going(this)?.from ?? 0) * at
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
    const all = many(2000)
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

  it('a click whose row slid from under the pointer chooses the row pressed', () => {
    onSelect.mockClear()
    show(some('a', 'b', 'c'))
    const press = (id: string) => fireEvent.pointerDown(document.querySelector(`#row-${id} .row-subject`)!, { clientX: 50, clientY: 150 })
    press('b')
    fireEvent.click(list(), { clientX: 50, clientY: 150 })
    expect(onSelect.mock.calls).toEqual([['b', 'b']])
    // A press carried to another row is no click, nor is one on the space below the rows.
    press('b')
    fireEvent.click(list(), { clientX: 50, clientY: 260 })
    fireEvent.pointerDown(list(), { clientX: 50, clientY: 500 })
    fireEvent.click(list(), { clientX: 50, clientY: 500 })
    expect(onSelect).toHaveBeenCalledTimes(1)
  })
})
