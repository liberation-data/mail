import { useLayoutEffect, useState } from 'react'
import type { RefObject } from 'react'
import type { ListRow } from './rows'

/*
 * Messages slide in and out of the list (issue #162). Where a row leaves, those below slide up over its place as it
 * fades; one that comes in slides out from behind the row above it (or the list's edge) and pushes the rest down.
 *
 * The list is drawn as it now is at once, and the motion is only paint over it (FLIP): the rows on screen are measured
 * before and after, and those that moved start, by a transform, where they were. So nothing waits for it: the keys, the
 * selection and clicks go by the final list, and a change during a slide starts from where the rows are seen then.
 *
 * Nothing slides for another list (a mailbox, an account, a search, Unread Only), for rows still loading (`still`), an
 * older page joining the end, more than MOST rows at once, mail that comes above what is being read further down, a
 * window out of sight, or under reduced motion.
 */

/** More rows than this coming and going at once (a sync catching up) is a new list, not a movement to follow. */
export const MOST = 10
const SLIDE_MS = 240
/** How far into the slide a row that left has faded: 120 ms. It stays in the page to the end, as taking it out part-way is a layout. */
const FADED = 0.5

/** What a list showed and shows: which list (selection.ts, `listKey`), its rows, the one selected, and if rows are on their way. */
export interface Showing {
  readonly name: string
  readonly rows: readonly ListRow[]
  readonly shown: string | null
  readonly still: boolean
}

/** Which rows left and came, by key. A row that moved past others (a new message in its conversation) did both. */
export interface Changes {
  readonly left: ReadonlySet<string>
  readonly came: ReadonlySet<string>
  /** Rows still there under a new key (another thread joined the conversation): the new key to the old. */
  readonly renamed: ReadonlyMap<string, string>
}

const threadsOf = (r: ListRow) => r.thread.members ?? [r.thread.id]
/** The section a row is in, by its key (rows.ts): the same conversation in the other section is another row. */
const sectionOf = (r: ListRow) => r.key.slice(0, r.key.length - r.thread.id.length)

/**
 * How [before] became [after], or null when nothing should slide: the same rows, or a change too large to follow. Rows
 * added below the last are an older page, so they count as neither, unless they were here before ([gone]: Undo).
 */
export function rowChanges(before: readonly ListRow[], after: readonly ListRow[], gone: ReadonlySet<string> = new Set()): Changes | null {
  let start = 0
  while (start < before.length && start < after.length && before[start]!.key === after[start]!.key) start++
  let b = before.length
  let a = after.length
  while (b > start && a > start && before[b - 1]!.key === after[a - 1]!.key) {
    b--
    a--
  }
  const old = before.slice(start, b)
  const atEnd = b === before.length
  const now = after.slice(start, a)
  const oldKeys = new Set(old.map(r => r.key))
  const nowKeys = new Set(now.map(r => r.key))

  const renamed = new Map<string, string>()
  const lost = old.filter(r => !nowKeys.has(r.key))
  if (lost.length > MOST) return null
  for (const r of now) {
    if (!lost.length || oldKeys.has(r.key)) continue
    const was = lost.findIndex(o => sectionOf(o) === sectionOf(r) && threadsOf(o).some(id => threadsOf(r).includes(id)))
    if (was >= 0) renamed.set(r.key, lost.splice(was, 1)[0]!.key)
  }
  const left = new Set(lost.map(r => r.key))
  const names = now.map(r => renamed.get(r.key) ?? r.key)
  let end = now.length
  if (atEnd) while (end > 0 && !oldKeys.has(names[end - 1]!) && !gone.has(names[end - 1]!)) end--
  const came = new Set(now.slice(0, end).filter((_, i) => !oldKeys.has(names[i]!)).map(r => r.key))
  if (left.size + came.size > MOST) return null

  // Of the rows in both, those out of order: the one that jumps furthest is the one that moved.
  const was = old.map(r => r.key).filter(k => !left.has(k))
  const is = now.filter((_, i) => oldKeys.has(names[i]!))
  const moved = new Set<string>()
  for (let i = 0, j = 0; i < was.length && j < is.length; ) {
    const from = was[i]!
    const to = renamed.get(is[j]!.key) ?? is[j]!.key
    if (moved.has(from)) i++
    else if (moved.has(to)) j++
    else if (from === to) {
      i++
      j++
    } else {
      const down = is.findIndex((r, k) => k > j && (renamed.get(r.key) ?? r.key) === from) - j
      moved.add(was.indexOf(to, i) - i >= down ? to : from)
      if (moved.size > MOST) return null
    }
  }
  for (const r of is) {
    const key = renamed.get(r.key) ?? r.key
    if (!moved.has(key)) continue
    left.add(key)
    came.add(r.key)
  }
  if (!left.size && !came.size) return null
  // None of the rows before is left to move: another list in all but name.
  if (left.size === before.length) return null
  return { left, came, renamed }
}

interface Place {
  readonly el: HTMLElement
  /** From the top of the list's box, as seen: part-way through a slide too. */
  readonly top: number
  readonly height: number
}

interface Before {
  /** Null: the same rows, part-way through a slide when the selection moved. */
  readonly changes: Changes | null
  readonly places: ReadonlyMap<string, Place>
  readonly scroll: number
}

const reduced = () => matchMedia('(prefers-reduced-motion: reduce)').matches
/**
 * The class of the list's layer for the rows that left, its last child (list.tsx). It is laid out by itself (mail.css), so
 * that one put there, and taken out again as it has faded, doesn't lay out every row of the list each time.
 */
export const LEAVING = 'list-leaving'
const rowId = (key: string) => `row-${key}`

/**
 * What moves: the rows, and a search's two headings, in order down the list. By the list's own children, as a selector
 * would look through every row's insides (4 ms of a list of 2,000). The layer of those that left (`fade`) is not one.
 */
function itemsIn(list: HTMLElement): HTMLElement[] {
  const all = ([...list.children] as HTMLElement[]).filter(el => el.className !== LEAVING)
  return all[0]?.className === 'list-section' ? all.flatMap(section => [...section.children] as HTMLElement[]) : all
}

/** Those of [items] laid out in sight, or within half a screen of it, found without measuring the rest. */
function near(list: HTMLElement, items: readonly HTMLElement[]): HTMLElement[] {
  const margin = list.clientHeight / 2
  const top = list.scrollTop - margin
  const bottom = list.scrollTop + list.clientHeight + margin
  let low = 0
  let high = items.length
  while (low < high) {
    const mid = (low + high) >> 1
    const el = items[mid]!
    if (el.offsetTop + el.offsetHeight <= top) low = mid + 1
    else high = mid
  }
  let end = low
  while (end < items.length && items[end]!.offsetTop < bottom) end++
  return items.slice(low, end)
}

function measure(list: HTMLElement, items: Iterable<HTMLElement>): Map<string, Place> {
  const edge = list.getBoundingClientRect().top
  return new Map([...items].map(el => {
    const r = el.getBoundingClientRect()
    return [el.id, { el, top: r.top - edge, height: r.height }]
  }))
}

/** One list's motion: `look` as it is about to be drawn anew, `rest` and then `play` once it has been. */
export class ListMotion {
  private last: Showing | null = null
  private before: Before | null = null
  private cut = false
  private readonly sliding = new Map<HTMLElement, Animation>()
  private readonly leaving = new Set<HTMLElement>()
  /** The rows that left this list while it was shown: one back at its end is Undo's, not an older page's. */
  private readonly gone = new Set<string>()

  /** Where the rows are, before `now` is drawn. Changes nothing, so drawing twice or not at all is harmless. */
  look(list: HTMLElement | null, now: Showing) {
    const last = this.last
    this.before = null
    this.cut = false
    if (!list || !last) return
    if (now.name !== last.name) {
      // The list gone to notes where these rows are (list.tsx, `behind`): as they are at rest.
      this.stop()
      return
    }
    const same = now.rows.length === last.rows.length && now.rows.every((r, i) => r.key === last.rows[i]!.key)
    if (same && (now.shown === last.shown || !this.sliding.size)) return
    const changes = same ? null : rowChanges(last.rows, now.rows, this.gone)
    if ((!same && !changes) || now.still || last.still || !list.clientHeight || document.hidden || reduced()) {
      this.cut = true
      return
    }
    this.before = { changes, places: measure(list, near(list, itemsIn(list))), scroll: list.scrollTop }
  }

  /** Drawn: every row to its own place, before anything scrolls to one of them. */
  rest() {
    if (this.cut) this.stop()
    else if (this.before) this.settle()
    // At the end of the list, a row gone scrolls it back, and a picture of one gone before would jump with it.
    if (this.before?.changes && this.before.scroll > 0) this.clear()
  }

  /** Drawn and scrolled: the rows that moved slide from where they were seen. */
  play(list: HTMLElement | null, now: Showing) {
    const { before, last } = this
    this.before = null
    this.last = now
    if (last?.name !== now.name) this.gone.clear()
    else if (before?.changes) for (const key of before.changes.left) this.gone.add(key)
    if (!list || !before) return
    const { changes, places } = before
    const came = new Set([...(changes?.came ?? [])].map(rowId))
    if (changes && this.above(last!, now, before, list.clientHeight)) return this.stop()

    const items = itemsIn(list)
    // A row just made has only a stand-in's height until it is drawn (mail.css, content-visibility): these, their own.
    const arriving = [...came].flatMap(id => list.querySelector<HTMLElement>(`#${CSS.escape(id)}`) ?? [])
    for (const el of arriving) el.dataset.moving = 'in'
    const shownNow = new Set(near(list, items))
    for (const p of places.values()) if (p.el.isConnected) shownNow.add(p.el)
    const after = [...measure(list, shownNow).values()].sort((a, b) => a.top - b.top)
    const scrolled = changes ? 0 : list.scrollTop - before.scroll
    const height = list.clientHeight

    const from = after.map(({ el, top }): number | undefined => {
      if (came.has(el.id)) return undefined
      const key = el.id.startsWith('row-') ? changes?.renamed.get(el.id.slice(4)) : undefined
      const was = places.get(key ? rowId(key) : el.id)
      return was && was.top - top - scrolled
    })
    // One not measured before (it comes into sight by this) moves with its neighbour; one that came, with the row it pushes.
    let above: number | undefined
    after.forEach(({ el }, i) => {
      if (!came.has(el.id)) above = from[i] ??= above
    })
    for (let i = from.length - 1; i >= 0; i--) {
      if (from[i] !== undefined) continue
      let first = i
      while (first > 0 && came.has(after[first - 1]!.el.id)) first--
      from[i] = i + 1 < from.length ? from[i + 1] : after[first]!.top - after[i]!.top - after[i]!.height
    }

    const easing = getComputedStyle(list).getPropertyValue('--desk-ease').trim() || 'ease-out'
    const at = list.scrollTop
    // Measured: from here only written.
    if (changes) for (const key of changes.left) this.fade(list, places.get(rowId(key)), at)
    after.forEach(({ el }, i) => {
      const by = Math.max(-height, Math.min(height, from[i] ?? 0))
      if (Math.abs(by) < 0.5) return void delete el.dataset.moving
      const slide = el.animate([{ transform: `translateY(${by}px)` }, { transform: 'none' }], { duration: SLIDE_MS, easing })
      this.sliding.set(el, slide)
      slide.onfinish = () => {
        this.sliding.delete(el)
        delete el.dataset.moving
      }
    })
    for (const el of arriving) if (!this.sliding.has(el)) delete el.dataset.moving
  }

  /** Ends every motion, the rows in their places. */
  stop() {
    this.settle()
    this.clear()
  }

  private clear() {
    for (const el of this.leaving) el.remove()
    this.leaving.clear()
  }

  private settle() {
    for (const [el, slide] of this.sliding) {
      slide.cancel()
      delete el.dataset.moving
    }
    this.sliding.clear()
  }

  /**
   * Whether, scrolled down, rows came or left above the first one in sight: the browser keeps what is read where it is
   * (scroll anchoring), which comes after this measures.
   */
  private above(last: Showing, now: Showing, { changes, places, scroll }: Before, height: number): boolean {
    if (scroll <= 0 || !changes) return false
    const inSight = (r: ListRow) => {
      const p = places.get(rowId(r.key))
      return p !== undefined && p.top + p.height > 0 && p.top < height
    }
    const first = last.rows.findIndex(inSight)
    if (last.rows.slice(0, Math.max(0, first)).some(r => changes.left.has(r.key))) return true
    const reading = last.rows.find(r => inSight(r) && !changes.left.has(r.key))?.key
    const at = now.rows.findIndex(r => (changes.renamed.get(r.key) ?? r.key) === reading && !changes.came.has(r.key))
    return now.rows.slice(0, Math.max(0, at)).some(r => changes.came.has(r.key))
  }

  /** A row that left, where it was seen, under those that slide over it: a picture only, to no key, click or screen reader. */
  private fade(list: HTMLElement, place: Place | undefined, scroll: number) {
    if (!place) return
    // React has let go of it; one that moved is still the list's, so a copy.
    const el = place.el.isConnected ? (place.el.cloneNode(true) as HTMLElement) : place.el
    for (const name of ['id', 'role', 'aria-selected', 'data-thread']) el.removeAttribute(name)
    el.setAttribute('aria-hidden', 'true')
    el.inert = true
    el.dataset.moving = 'out'
    el.style.top = `${place.top + scroll}px`
    list.querySelector(`:scope > .${LEAVING}`)?.append(el)
    this.leaving.add(el)
    el.animate([{ opacity: 1 }, { opacity: 0, offset: FADED }, { opacity: 0 }], { duration: SLIDE_MS, fill: 'forwards' }).onfinish = () => {
      el.remove()
      this.leaving.delete(el)
    }
  }
}

/**
 * The list's motion, called before the list's own layout effects, so they scroll by rows at rest. Returns `play`, for a
 * layout effect after them.
 */
export function useListMotion(list: RefObject<HTMLElement | null>, now: Showing): () => void {
  const [motion] = useState(() => new ListMotion())
  motion.look(list.current, now)
  useLayoutEffect(() => motion.rest())
  useLayoutEffect(() => () => motion.stop(), [motion])
  return () => {
    try {
      motion.play(list.current, now)
    } catch (e) {
      // Only paint: an error here would take the whole window down with it.
      console.warn('The list couldn’t slide.', e)
      motion.stop()
      for (const el of list.current?.children ?? []) delete (el as HTMLElement).dataset.moving
    }
  }
}
