import { act, fireEvent, render } from '@testing-library/react'
import { useState } from 'react'
import { vi } from 'vitest'
import { SwipeRow } from './swipe'

/*
 * For tests only: a list of real SwipeRows, and wheel events played over it with their times, as a page gets them
 * (swipeGlide.dom.test.tsx plays modelled devices; swipeReplay.dom.test.tsx plays swipes recorded on a real one).
 * The test fakes timers, rows' size and matchMedia (see either).
 */

export interface Wheel {
  readonly t: number
  readonly dx: number
  readonly dy?: number
  /** WheelEvent.deltaMode: 0 px (the default), 1 lines, 2 pages. */
  readonly mode?: number
  /** The row, by where it is in the list (0 the first), the pointer is over; the first if not given. */
  readonly pos?: number
}

export const WIDTH = 364
export interface Ran {
  /** What was done, in order: "Trash a", and when (ms, to the frame). */
  readonly done: string[]
  readonly when: number[]
  /** For each row, the furthest it was drawn from rest, px. */
  readonly moved: Record<string, number>
  /** The scrolls (events more down than across) a row took from the list. */
  readonly scrollsTaken: number
}

export function List({ ids, done, back, stays }: { ids: readonly string[]; done: string[]; back?: (id: string) => boolean; stays?: boolean }) {
  const [rows, setRows] = useState(ids)
  return (
    <div>
      {rows.map(id => (
        <div key={id} data-id={id}>
          <SwipeRow
            leading={{ label: 'Flag', icon: null, tone: 'flag', removes: false, run: () => done.push(`Flag ${id}`) }}
            trailing={{
              label: 'Trash',
              icon: null,
              tone: 'bad',
              removes: true,
              run: () => {
                done.push(`Trash ${id}`)
                // A Trash that fails: the row stays.
                if (stays) return
                setRows(r => r.filter(x => x !== id))
                // Put back at once, as a new row with the same key (a sync that still has it).
                if (back?.(id)) setTimeout(() => setRows(r => [id, ...r]), 30)
              },
            }}
          >
            {id}
          </SwipeRow>
        </div>
      ))}
    </div>
  )
}

/** Each play starts far on from the last one's end: the swipe's gesture is the page's, kept from one to the next. */
let epoch = 0
/** A time far on from any play's so far, for a test that sends its own wheel events: the base to add theirs to. */
export const freshTime = () => (epoch += 100_000)
export const rowEl = (id: string) => document.querySelector<HTMLElement>(`[data-id="${id}"] .swipe`)
export const shownX = (el: HTMLElement) => Number(/translateX\((.*)px\)/.exec(el.querySelector<HTMLElement>('.swipe-content')!.style.transform)?.[1] ?? 0)

/** A mouse's press on a row's open button (Trash or Flag, whichever shows), at `t`: the row by where it is, as a Wheel's. */
export interface Press {
  readonly t: number
  readonly pos?: number
}

/** Presses the open button of the row at `pos`, as a mouse does (down, up, then the click), if one shows. */
export function pressButton(pos = 0) {
  const button = document.querySelectorAll<HTMLElement>('.swipe')[pos]?.querySelector<HTMLElement>('.swipe-button')
  if (!button) return false
  act(() => {
    fireEvent.pointerDown(button, { pointerType: 'mouse', button: 0 })
    fireEvent.pointerUp(button, { pointerType: 'mouse', button: 0 })
    fireEvent.click(button, { detail: 1 })
  })
  return true
}

/**
 * Plays the events over the list of rows a, b, c..., the pointer over the first row (or the event's `pos`); `on`
 * sends an event to a row by its id instead. `presses`: the open buttons pressed, and when. `moved` counts from
 * `from` (ms) on.
 */
export function play(events: readonly Wheel[], { ids = ['a', 'b', 'c', 'd'], on, back, stays, from = 0, presses = [] }: { ids?: string[]; on?: (e: Wheel) => string | undefined; back?: (id: string) => boolean; stays?: boolean; from?: number; presses?: readonly Press[] } = {}): Ran {
  const done: string[] = []
  const base = freshTime()
  render(<List ids={ids} done={done} back={back} stays={stays} />)
  const moved: Record<string, number> = Object.fromEntries(ids.map(id => [id, 0]))
  let scrollsTaken = 0
  let now = 0
  const when: number[] = []
  const look = () => {
    while (when.length < done.length) when.push(now)
    if (now < from) return
    for (const id of ids) {
      const el = rowEl(id)
      if (el) moved[id] = Math.max(moved[id]!, Math.abs(shownX(el)))
    }
  }
  const until = (t: number) => {
    while (now < t) {
      const by = Math.min(8, t - now)
      act(() => vi.advanceTimersByTime(by))
      now += by
      look()
    }
  }
  const pending = [...presses].sort((a, b) => a.t - b.t)
  const pressUntil = (t: number) => {
    while (pending.length && pending[0]!.t <= t) {
      const p = pending.shift()!
      until(p.t)
      pressButton(p.pos)
      look()
    }
  }
  for (const e of events) {
    pressUntil(e.t)
    until(e.t)
    const id = on?.(e)
    const target = id ? rowEl(id) : document.querySelectorAll<HTMLElement>('.swipe')[e.pos ?? 0]
    if (!target) continue
    const ev = new WheelEvent('wheel', { deltaX: e.dx, deltaY: e.dy ?? 0, deltaMode: e.mode ?? 0, bubbles: true, cancelable: true })
    Object.defineProperty(ev, 'timeStamp', { value: base + e.t })
    act(() => void target.dispatchEvent(ev))
    if (ev.defaultPrevented && Math.abs(e.dy ?? 0) > Math.abs(e.dx)) scrollsTaken++
    look()
  }
  pressUntil(Infinity)
  until(now + 1500)
  // A recording can run far longer than one epoch (capture 53, 50 minutes): the next play starts after this one's end,
  // or its steps came before the gesture's last one and all read as the same gesture.
  epoch = Math.max(epoch, base + now)
  return { done, when, moved, scrollsTaken }
}

export { type SwipeRecord, swipeRecords } from './swipeStrokes'
import type { SwipeRecord } from './swipeStrokes'
import { swipeRecords } from './swipeStrokes'

/**
 * The wheel events of a swipe log, with their times from the first, each to the row where the real one was in the
 * list: the pointer stays where it was as rows leave and slide up under it, as in the app.
 */
export function recordedWheel(records: readonly SwipeRecord[]): Wheel[] {
  const wheel = records.filter(r => r.k === 'wheel')
  const t0 = wheel[0]?.t ?? 0
  return wheel.map(r => ({ t: r.t - t0, dx: r.dx as number, dy: r.dy as number, mode: r.mode as number, pos: (r.pos as number | null) ?? 0 }))
}

/**
 * Plays a recorded swipe log through real SwipeRows, the rows as wide as the recorded ones: the rows are a, b, c...
 * as they were in the list, so a capture from the app becomes a test, as `expect(replay(log).done).toEqual(['Trash a'])`.
 * `recorded`: what the app did then, in the same terms (its commits, by where the row was when the swipe began).
 */
export function replay(text: string, options: Omit<Parameters<typeof play>[1] & object, 'ids'> = {}): Ran & { readonly recorded: string[] } {
  const records = swipeRecords(text)
  const events = recordedWheel(records)
  // The buttons pressed: a press that committed (not by the wheel), or one that did nothing.
  const t0 = records.find(r => r.k === 'wheel')?.t ?? 0
  const presses = records.filter(r => (r.k === 'commit' && r.byWheel === false) || r.k === 'press').map(r => ({ t: r.t - t0, pos: posOf(records, r) }))
  const commits = records.filter(r => r.k === 'commit' && r.ignored !== true)
  const rows = Math.max(0, ...events.map(e => e.pos ?? 0)) + commits.length + 3
  const ids = Array.from({ length: rows }, (_, i) => (i < 26 ? String.fromCharCode(97 + i) : `r${i}`))
  const width = (records.find(r => r.k === 'wheel' && typeof r.w === 'number')?.w as number | undefined) ?? WIDTH
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(() => ({ top: 0, bottom: 80, height: 80, width, left: 0, right: width, x: 0, y: 0, toJSON: () => ({}) }))
  // What the app did: each row recorded is named for where it was in the list when first seen, with the rows it had
  // sent away by then gone.
  const left = [...ids]
  const named = new Map<number, string>()
  const recorded: string[] = []
  for (const r of records) {
    if (r.k === 'wheel' && r.row !== null && !named.has(r.row)) named.set(r.row, left[(r.pos as number | null) ?? 0] ?? '?')
    if (r.k !== 'commit' || r.ignored === true) continue
    const id = named.get(r.row ?? -1) ?? '?'
    recorded.push(`${r.action === 'removes' ? 'Trash' : 'Flag'} ${id}`)
    if (r.action === 'removes' && left.includes(id)) left.splice(left.indexOf(id), 1)
  }
  return { ...play(events, { presses, ...options, ids }), recorded }
}

/** Where a record's row was in the list at its last wheel step before it. */
const posOf = (records: readonly SwipeRecord[], r: SwipeRecord) => {
  const before = records.slice(0, records.indexOf(r)).filter(w => w.k === 'wheel' && w.row === r.row)
  return (before.at(-1)?.pos as number | null | undefined) ?? 0
}
