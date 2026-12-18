/*
 * The selection rules (selection.ts) driven as the window drives them, over sequences of events, against the invariant
 * of issue #36: Mail never selects (and so never reads) a conversation the person didn't choose, except the first row
 * of a place they opened, once, and the row below after their own removal in this list. A search picks nothing by
 * itself; a click always selects.
 *
 * `Sim` mirrors mailWindow.tsx: its event handlers (goTo → `opening`, a click → `anchorOn`, Trash → `anchorLeaving`)
 * and, after each, its effects until they settle (the list-change effect letting go of `next`, then `settled`). The
 * oracle beside it tracks only what the person did, never the anchor.
 */
import { describe, expect, it } from 'vitest'
import type { Anchor } from './selection'
import { anchorLeaving, anchorOn, listKey, opening, placeId, rowsPending, selectedIn, settled, unchosen } from './selection'

type Base = 'inbox' | 'trash'

class Sim {
  // Mail: ids starting 'ada' are Ada's; an account's Inbox is every account's, filtered.
  mail: Record<Base, string[]> = { inbox: ['a1', 'ada1', 'a2'], trash: ['t1', 't2'] }
  unread = new Set(['a1', 'ada1', 't1'])
  /** Places whose first page is still to come: their mail, held back until it comes. */
  loading = new Map<Base, string[]>()
  view: Base = 'inbox'
  account: string | null = null
  unreadOnly = false
  query = ''
  anchor: Anchor
  lastTrashed: { id: string; at: number } | null = null
  // The oracle.
  /** What the person chose, or slid to after their own removal. */
  legit = new Set<string>()
  /** A list the person opened and no row of it picked yet. */
  opened: string | null
  selected: string | null = null
  private changes: string

  constructor(loading: Base[] = []) {
    for (const b of loading) {
      this.loading.set(b, this.mail[b])
      this.mail[b] = []
    }
    this.anchor = opening(unchosen, this.list())
    this.opened = this.list()
    this.changes = this.changeKey()
    this.render()
  }

  list = () => listKey(placeId(this.view, this.account), this.query, 'all', this.unreadOnly)
  ids(): string[] {
    if (this.query) return [...this.mail.inbox, ...this.mail.trash].filter(id => id.includes(this.query))
    const rows = this.mail[this.view].filter(id => this.account === null || id.startsWith('ada'))
    return this.unreadOnly ? rows.filter(id => this.unread.has(id)) : rows
  }
  pending = () =>
    rowsPending({ loaded: !this.loading.has(this.view), rows: this.ids().length, total: this.ids().length, searching: Boolean(this.query), unreadOnly: this.unreadOnly })
  private changeKey = () => `${this.unreadOnly}|${this.view}|${this.account}`

  /** A render and its effects, until nothing changes, checking the invariant at each render. */
  render() {
    for (let i = 0; i < 10; i++) {
      const ids = this.ids()
      const list = this.list()
      this.selected = selectedIn(ids, this.anchor, list, this.pending())
      this.check(ids, list)
      let a = this.anchor
      const key = this.changeKey()
      if (key !== this.changes) {
        this.changes = key
        if (a.next) a = { ...a, next: null }
      }
      a = settled(ids, a, list, this.pending())
      if (a === this.anchor) return
      this.anchor = a
    }
    throw new Error('selection never settles')
  }

  private check(ids: string[], list: string) {
    if (this.opened !== null && this.opened !== list) this.opened = null
    if (this.opened === list && !this.pending() && ids.length === 0) this.opened = null
    const s = this.selected
    // An opening is used once, by the first render its rows are here: its first row then or never.
    const opening = this.opened === list && ids.length > 0 && !this.pending()
    if (opening) this.opened = null
    if (s === null || this.legit.has(s)) return
    if (opening && s === ids[0]) {
      this.legit = new Set([s])
      return
    }
    throw new Error(`selected ${s}, not chosen (list ${list}, rows ${ids.join(',')}, chosen ${[...this.legit].join(',')})`)
  }

  // Events, as the window's handlers do them.
  open(view: Base, account: string | null = null) {
    this.query = ''
    this.view = view
    this.account = account
    const list = this.list()
    this.anchor = opening(this.anchor, list)
    if (!this.unreadOnly && list !== this.opened) this.opened = list
    this.render()
  }
  /** A person's page or a notification shows a conversation here (SHOW_THREAD): in its own place, all accounts', not filtered. */
  show(id: string) {
    const base = (['inbox', 'trash'] as const).find(b => this.mail[b].includes(id))
    if (!base) return
    this.query = ''
    this.view = base
    this.account = null
    this.unreadOnly = false
    this.anchor = anchorOn(id, listKey(base, '', 'all', false))
    this.legit = new Set([id])
    this.render()
    expect(this.selected).toBe(id)
  }
  click(at: number) {
    const id = this.ids()[at]
    if (!id) return
    this.anchor = anchorOn(id, this.list())
    this.legit = new Set([id])
    this.render()
    expect(this.selected).toBe(id)
  }
  /** ↓ from the search field: the first result when none is chosen. */
  down() {
    if (this.query && !this.selected && this.ids()[0]) this.click(0)
  }
  toggleUnread() {
    this.unreadOnly = !this.unreadOnly
    this.render()
  }
  type(words: string) {
    this.query = words
    this.render()
  }
  escape() {
    this.query = ''
    this.render()
  }
  signOut() {
    this.account = null
    this.render()
  }
  arrive(id: string, base: Base = 'inbox') {
    this.mail[base] = [id, ...this.mail[base]]
    this.unread.add(id)
    this.render()
  }
  firstPage(base: Base) {
    const page = this.loading.get(base)
    if (!page) return
    this.loading.delete(base)
    this.mail[base] = [...this.mail[base].filter(id => !page.includes(id)), ...page]
    this.render()
  }
  /** Another place's first page (Flagged, Media) answers first, holding one of this place's conversations. */
  otherPage(id: string, base: Base = 'inbox') {
    this.mail[base] = [...this.mail[base], id]
    this.render()
  }
  /** Archived on another device: gone from every list. */
  syncRemove(id: string | null) {
    if (!id) return
    for (const b of ['inbox', 'trash'] as const) this.mail[b] = this.mail[b].filter(x => x !== id)
    this.render()
  }
  readElsewhere(id: string | null) {
    if (!id) return
    this.unread.delete(id)
    this.render()
  }
  trash() {
    const s = this.selected
    if (!s || !this.mail.inbox.includes(s)) return
    const ids = this.ids()
    this.anchor = anchorLeaving(ids, this.anchor, this.list())
    const at = ids.indexOf(s)
    for (const n of [ids[at + 1] ?? ids[at - 1]]) if (n) this.legit.add(n)
    this.lastTrashed = { id: s, at: this.mail.inbox.indexOf(s) }
    this.mail.inbox = this.mail.inbox.filter(x => x !== s)
    this.mail.trash = [s, ...this.mail.trash]
    this.render()
  }
  undo() {
    const t = this.lastTrashed
    if (!t || !this.mail.trash.includes(t.id)) return
    this.lastTrashed = null
    this.mail.trash = this.mail.trash.filter(x => x !== t.id)
    this.mail.inbox.splice(t.at, 0, t.id)
    this.render()
  }
}

type Step = (s: Sim) => void
let fresh = 0
const events: Record<string, Step> = {
  'open Inbox': s => s.open('inbox'),
  'open Trash': s => s.open('trash'),
  "open Ada's Inbox": s => s.open('inbox', 'ada'),
  'click 2nd row': s => s.click(1),
  'show t2 from a notification': s => s.show('t2'),
  'toggle Unread Only': s => s.toggleUnread(),
  'type a search': s => s.type('a'),
  'type more': s => s.type('a1'),
  '↓ from search': s => s.down(),
  Escape: s => s.escape(),
  'Ada signs out': s => s.signOut(),
  'mail arrives in Inbox': s => s.arrive(`n${fresh++}`),
  "Ada's mail arrives": s => s.arrive(`adan${fresh++}`),
  'mail arrives in Trash': s => s.arrive(`tn${fresh++}`, 'trash'),
  'Trash first page': s => s.firstPage('trash'),
  'chosen archived elsewhere': s => s.syncRemove(s.selected),
  'chosen read elsewhere': s => s.readElsewhere(s.selected),
  Trash: s => s.trash(),
  Undo: s => s.undo(),
}
const names = Object.keys(events)

function run(sequence: string[], loading: Base[] = []): Sim {
  const s = new Sim(loading)
  for (const name of sequence) {
    try {
      events[name]!(s)
    } catch (e) {
      throw new Error(`${sequence.join(' → ')}: at "${name}": ${(e as Error).message}`)
    }
  }
  return s
}

describe('the selection over sequences of events (issue #36)', () => {
  it.each([
    // The cases earlier passes found, and the ones the rules exist for.
    [['mail arrives in Inbox', 'mail arrives in Inbox'], 'a1'],
    [['chosen archived elsewhere', 'mail arrives in Inbox'], null],
    [['chosen archived elsewhere', 'type a search', 'Escape'], null],
    [['chosen archived elsewhere', 'type a search', 'Escape', 'mail arrives in Inbox'], null],
    [['chosen archived elsewhere', 'open Trash', 'open Inbox'], 'ada1'],
    [['open Trash', 'Trash first page'], 't1'],
    [['open Trash', 'mail arrives in Trash'], null],
    [['open Trash', 'mail arrives in Trash', 'Trash first page'], 'tn'],
    [['open Trash', 'type a search', 'Trash first page', 'Escape'], null],
    [['toggle Unread Only', 'chosen read elsewhere', 'toggle Unread Only'], 'a1'],
    [['click 2nd row', 'chosen archived elsewhere', 'toggle Unread Only', 'toggle Unread Only'], null],
    [['toggle Unread Only', 'open Trash', 'toggle Unread Only'], null],
    [['toggle Unread Only', 'chosen read elsewhere', 'chosen read elsewhere', 'mail arrives in Inbox'], null],
    [["open Ada's Inbox", 'chosen archived elsewhere', 'Ada signs out'], null],
    [['type a search', '↓ from search'], 'a1'],
    [['type a search', 'type more', 'mail arrives in Inbox'], 'a1'],
    [['click 2nd row', 'Trash'], 'a2'],
    [['click 2nd row', 'Trash', 'Undo'], 'ada1'],
    [['open Trash', 'Trash first page', 'chosen archived elsewhere', 'mail arrives in Trash'], null],
  ] as [string[], string | null][])('%j selects %s', (sequence, expected) => {
    const s = run(sequence, ['trash'])
    if (expected === 'n' || expected === 'tn') expect(s.selected?.startsWith(expected)).toBe(true)
    else expect(s.selected).toBe(expected)
  })

  it('rows another place’s first page brings before this list’s own page are not its first row (issue #37)', () => {
    const s = new Sim(['inbox'])
    // Flagged's page answers first, and holds an older Inbox conversation.
    s.otherPage('a2')
    expect(s.selected).toBeNull()
    s.firstPage('inbox')
    expect(s.selected).toBe('a1')
  })

  it('the window starting with its first page still to come picks its first row once it comes, then keeps it', () => {
    const s = new Sim(['inbox'])
    expect(s.selected).toBeNull()
    s.firstPage('inbox')
    expect(s.selected).toBe('a1')
    s.arrive('n')
    expect(s.selected).toBe('a1')
  })

  // Every sequence of up to four events, from the window starting with Trash's first page still to come: about
  // 137,000 sequences, each checked after every render.
  it('never selects a conversation the person did not choose, in any sequence of four events', () => {
    let count = 0
    const walk = (prefix: string[]) => {
      if (prefix.length) {
        fresh = 0
        run(prefix, ['trash'])
        count++
      }
      if (prefix.length < 4) for (const n of names) walk([...prefix, n])
    }
    walk([])
    expect(count).toBeGreaterThan(100_000)
  })
})
