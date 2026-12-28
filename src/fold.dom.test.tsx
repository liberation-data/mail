// @vitest-environment happy-dom
import { act, cleanup, render } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { THEME_CHANGE } from '@liberation-data/desk'
import { lacking, useFold } from './fold'

/*
 * New message's row folds as it is drawn (#440), not at a width guessed for a font. happy-dom lays nothing out, so the
 * row's width and what its words need are given here: `needs[n]` is what the words take with n steps folded. New
 * message's row has three states (#464), so two steps: icons and words, words alone, icons alone.
 */

let width = 0
let needs: number[] = []
let observed: (() => void)[] = []
let measured = 0

function Row({ steps }: { readonly steps: number }) {
  const [folded, row] = useFold(steps)
  return (
    <div ref={row} data-folded={folded}>
      <span />
    </div>
  )
}

function mount(steps: number) {
  const { container } = render(<Row steps={steps} />)
  const row = container.firstElementChild as HTMLElement
  const words = row.firstElementChild as HTMLElement
  row.getBoundingClientRect = () => ({ width }) as DOMRect
  words.getBoundingClientRect = () => ({ width: Math.min(width, needs[folded()]!) }) as DOMRect
  Object.defineProperty(words, 'clientWidth', { get: () => Math.min(width, needs[folded()]!) })
  Object.defineProperty(words, 'scrollWidth', { get: () => (measured++, needs[folded()]!) })
  const folded = () => Number(row.dataset.folded)
  return { row, folded }
}

/** The sidebar dragged to `to`: the observer's report, checked at the next frame. */
const resize = (to: number) => act(() => ((width = to), observed.forEach(report => report())))

describe('a row that folds as it is drawn', () => {
  beforeEach(() => {
    measured = 0
    observed = []
    vi.stubGlobal('ResizeObserver', class {
      readonly report: () => void
      constructor(report: () => void) {
        this.report = report
        observed.push(report)
      }
      observe() {}
      disconnect() {
        observed = observed.filter(r => r !== this.report)
      }
    })
    vi.stubGlobal('requestAnimationFrame', (run: FrameRequestCallback) => (run(0), 1))
    vi.stubGlobal('cancelAnimationFrame', () => {})
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
  })

  it('folds nothing where every word fits, and a step where they don’t', () => {
    width = 300
    needs = [200, 150, 100]
    const { folded } = mount(2)
    resize(300)
    expect(folded()).toBe(0)
    resize(180)
    expect(folded()).toBe(1)
  })

  it('unfolds only once the row is as wide as it needed, so it doesn’t flicker at the edge', () => {
    width = 300
    needs = [200, 150, 100]
    const { folded } = mount(2)
    resize(199)
    expect(folded()).toBe(1)
    resize(199.5)
    expect(folded()).toBe(1)
    resize(200)
    expect(folded()).toBe(0)
  })

  it('folds as many steps as it must in one resize, and measures a bounded number of times', () => {
    width = 300
    needs = [200, 150, 100]
    const { folded } = mount(2)
    resize(300)
    measured = 0
    resize(120)
    expect(folded()).toBe(2)
    // One measure for each step folded, none more: no loop.
    expect(measured).toBeLessThanOrEqual(4)
    resize(130)
    expect(folded()).toBe(2)
    resize(160)
    expect(folded()).toBe(1)
    // Both steps back in one resize too.
    resize(120)
    resize(300)
    expect(folded()).toBe(0)
  })

  it('goes through its three states in order as the row narrows, and back in order as it widens (#464)', () => {
    width = 300
    // Icons and words, words alone, icons alone: as New message's row needs them at the default 210px sidebar.
    needs = [214, 187, 60]
    const { folded } = mount(2)
    const seen: number[] = []
    for (const to of [300, 220, 194, 186, 120, 186, 187, 213, 214, 300]) {
      resize(to)
      seen.push(folded())
    }
    expect(seen).toEqual([0, 0, 1, 2, 2, 2, 1, 1, 0, 0])
  })

  it('stops at its last step, though the words are still cut', () => {
    width = 300
    needs = [200, 150, 100]
    const { folded } = mount(2)
    resize(60)
    expect(folded()).toBe(2)
    resize(50)
    expect(folded()).toBe(2)
  })

  it('folds for a fraction of a pixel, which still cuts a word', () => {
    width = 300
    needs = [200.5, 150, 100]
    const { folded } = mount(2)
    resize(200)
    expect(folded()).toBe(1)
    resize(201)
    expect(folded()).toBe(0)
  })

  it('measures again from nothing folded for a new text size or look', () => {
    width = 300
    needs = [200, 150, 100]
    const { row, folded } = mount(2)
    resize(180)
    expect(folded()).toBe(1)
    // Smaller text: the words fit at 180 now, though the last measure said they needed 200.
    needs = [170, 130, 90]
    act(() => void (row.style.fontSize = '12px'))
    resize(180)
    expect(folded()).toBe(0)
    needs = [190, 130, 90]
    act(() => {
      document.documentElement.dataset.look = 'gnome'
      document.dispatchEvent(new Event(THEME_CHANGE))
    })
    expect(folded()).toBe(1)
    delete document.documentElement.dataset.look
  })

  it('folds for a new text size as Desk says so, not a frame later, which drew the words cut (#709)', () => {
    const waiting = new Map<number, FrameRequestCallback>()
    vi.stubGlobal('requestAnimationFrame', (run: FrameRequestCallback) => (waiting.set(waiting.size + 1, run), waiting.size))
    vi.stubGlobal('cancelAnimationFrame', (id: number) => void waiting.delete(id))
    width = 180
    needs = [150, 120, 90]
    const { row, folded } = mount(2)
    expect(folded()).toBe(0)
    // Larger text: the words need more than the row has, and no frame comes before the check.
    needs = [200, 190, 100]
    act(() => {
      row.style.fontSize = '17.5px'
      document.dispatchEvent(new Event(THEME_CHANGE))
    })
    expect(folded()).toBe(2)
    expect(waiting.size).toBe(0)
  })

  it('measures again from nothing folded when a button comes or goes (Invite, with a calendar account)', () => {
    function Pair({ pair }: { readonly pair: boolean }) {
      const [folded, row] = useFold(2)
      return (
        <div ref={row} data-folded={folded}>
          <span />
          {pair && <span />}
        </div>
      )
    }
    width = 180
    needs = [150, 100, 60]
    const { container, rerender } = render(<Pair pair />)
    const row = container.firstElementChild as HTMLElement
    const folded = () => Number(row.dataset.folded)
    const [words, invite] = [...row.children] as HTMLElement[]
    row.getBoundingClientRect = () => ({ width }) as DOMRect
    Object.defineProperty(words, 'scrollWidth', { get: () => needs[folded()]! })
    invite!.getBoundingClientRect = () => ({ width: 50 }) as DOMRect
    resize(180)
    expect(folded()).toBe(1)
    // Invite gone: New message's 150 fits in 180, though the pair needed 200.
    act(() => void rerender(<Pair pair={false} />))
    expect(folded()).toBe(0)
  })

  it('drops a check still waiting for its frame when the row goes', () => {
    const waiting = new Map<number, FrameRequestCallback>()
    vi.stubGlobal('requestAnimationFrame', (run: FrameRequestCallback) => (waiting.set(waiting.size + 1, run), waiting.size))
    vi.stubGlobal('cancelAnimationFrame', (id: number) => void waiting.delete(id))
    width = 300
    needs = [200, 150, 100]
    mount(2)
    act(() => observed.forEach(report => report()))
    expect(waiting.size).toBe(1)
    cleanup()
    expect(waiting.size).toBe(0)
    expect(observed).toEqual([])
  })

  it('folds nothing where nothing is laid out (no ResizeObserver)', () => {
    vi.stubGlobal('ResizeObserver', undefined)
    width = 100
    needs = [200, 150, 100]
    const { folded } = mount(2)
    expect(folded()).toBe(0)
  })
})

/** A box drawn `width` wide (`full` with nothing cut), with these styles; display:none is not drawn. */
function box(style: string, width: number, full = width, ...children: Element[]): HTMLElement {
  const element = document.createElement('span')
  element.setAttribute('style', style)
  element.append(...children)
  element.getBoundingClientRect = () => ({ width }) as DOMRect
  element.getClientRects = () => (style.includes('display: none') ? [] : [{ width }]) as unknown as DOMRectList
  Object.defineProperty(element, 'scrollWidth', { get: () => full })
  return element
}

describe('what a row lacks', () => {
  afterEach(() => document.body.replaceChildren())

  it('is what its buttons need with nothing cut or squeezed, past its width', () => {
    const edges = 'padding: 0 12px; border: 1px solid; column-gap: 8px'
    // New message: its words cut to 70 of their 87; Invite: its words spill from a centred button, which says nothing.
    const message = box(edges, 110, 110, box('', 15), box('', 70, 87))
    const invite = box(`${edges}; min-width: 28px`, 60, 60, box('', 15), box('', 34))
    const row = box('padding: 0 8px; column-gap: 4px', 186, 186, message, invite)
    document.body.append(row)
    const need = 8 + (26 + 15 + 8 + 87) + 4 + (26 + 15 + 8 + 34) + 8
    expect(lacking(row)).toBeCloseTo(need - 186)
  })

  it('leaves out what isn’t drawn, and takes a box’s least width', () => {
    const square = box('padding: 0; border: 1px solid; min-width: 28px', 28, 28, box('', 15), box('display: none', 0, 34))
    const row = box('', 100, 100, box('', 60), square)
    document.body.append(row)
    expect(lacking(row)).toBeCloseTo(60 + 28 - 100)
  })
})
