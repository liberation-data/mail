import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Loading, useContextMenu } from '@liberation-data/desk/react'
import type { MenuItem } from '@liberation-data/desk/react'
import type { KeyboardEvent, ReactNode } from 'react'
import { person } from './data'
import type { Attachment, Thread } from './data'
import { Picture } from './art'
import { Icon } from './icons'
import { latest } from './store'
import { SwipeRow } from './swipe'
import type { RowAction } from './swipe'
import { Avatar, snippet, When } from './ui'
import { pictureUrl, useDownloadChoice } from './attachments'
import { listRows, rowStep, shownRow, TOP_ROW } from './rows'
import type { ListRow } from './rows'

/*
 * The message list. Rows swipe as Apple Mail's do, in two steps: a short swipe opens a button, and a swipe
 * past about 60% of the row commits. How fast the swipe was never decides: a flick that stops short only opens the
 * button. Toward the left is Trash, toward the right is Flag. A trackpad's two-finger sideways scroll swipes,
 * and so do touch and pen; a mouse drag does not, so selecting text and dragging still work.
 */


/** How long a list's first page may take before it says it is loading: a quicker answer never flashes a spinner. */
export const LOADING_AFTER_MS = 1000

/**
 * What an empty list shows: while its first page is on its way ([loaded] false), that mail is loading, never [empty]'s
 * words, which would say there is no mail (HIG §7, issue #37). Searching shows [empty] at once: its wait is the search's.
 */
export function listEmpty({ loaded, failed = false, searching, place, empty }: { loaded: boolean; failed?: boolean; searching: boolean; place: string; empty: ReactNode }): ReactNode {
  if (loaded || searching) return empty
  // The service answered its first page with an error: said where the list would be, and asked again shortly.
  return failed ? <p role="status">{place} couldn’t be loaded. Mail will try again shortly.</p> : <ListLoading place={place} />
}

/**
 * A place's count beside its name: only once its own first page has come (none while it failed). Before then the rows
 * are only those other places' pages brought (Flagged's, Media's), and any count of them would be wrong (issue #37).
 */
export const listCount = (loaded: boolean, count: ReactNode): ReactNode => (loaded ? <span className="list-count">{count}</span> : null)

/**
 * A list's first page on its way: nothing for the first [after] ms (blank, not "empty"), then Desk's Loading, which
 * says what is taking the time once the wait passes a few seconds.
 */
export function ListLoading({ place, after = LOADING_AFTER_MS }: { place: string; after?: number }) {
  const [shown, setShown] = useState(after <= 0)
  useEffect(() => {
    if (after <= 0) return
    const timer = setTimeout(() => setShown(true), after)
    return () => clearTimeout(timer)
  }, [after])
  return (
    // Busy only while blank: once shown, Loading's own status speaks, and a busy ancestor would hold it back.
    <div className="list-loading" aria-busy={shown ? undefined : true}>
      {shown && (
        <Loading
          label={`Loading ${place}`}
          size="regular"
          slowAfterMs={2000}
          slow="Mail is still reading the mail on this computer. A large mailbox takes longer just after Mail opens."
        />
      )}
    </div>
  )
}

/** `actions` gives each row its swipes; `onDelete` is Backspace/Delete on the selected row. */
export interface ListProps {
  readonly threads: readonly Thread[]
  readonly selected: string | null
  /** Which row shows `selected` when two do (a Top hit and its result): see `shownRow`. */
  readonly selectedRow?: string | null
  /** A conversation chosen, and the row it was chosen in. */
  readonly onSelect: (id: string, row: string) => void
  /** A search's Top hits, shown above `threads` under headings of their own; `threads` still holds them. */
  readonly top?: readonly Thread[]
  readonly actions: (t: Thread, row: string) => { leading: RowAction; trailing: RowAction }
  /** Pictures or files to show under a row, as search results do. */
  readonly extra?: (t: Thread) => readonly Attachment[] | undefined
  readonly badge?: (t: Thread, row: string) => ReactNode
  /** In place of the snippet: a search result's matching passage. */
  readonly detail?: (t: Thread) => ReactNode
  readonly empty: ReactNode
  readonly label: string
  /** Which list this is (selection.ts, `listKey`), as two mailboxes or searches can have one label. */
  readonly name?: string
  readonly onDelete: () => void
  /** Scrolled near the end: real mail loads its next page. */
  readonly onEndReached?: () => void
  /**
   * A row's right-click menu (or the selected row's, from the Menu key or Shift+F10). It acts on that row without
   * opening it, so Mark as unread isn't undone by the row being shown.
   */
  readonly menu?: (t: Thread, row: string) => readonly MenuItem[]
  /**
   * What stays in view as rows come in, until the person scrolls or presses a key here: the selected row, the one Mail
   * opened on, or the top, in a search no row was chosen in yet. Until then its being scrolled to asks for no page: the
   * row may be far below the first one.
   */
  readonly hold?: 'row' | 'top' | undefined
}

export function MessageList({ threads, selected, selectedRow = null, onSelect, top = [], actions, extra, badge, detail, empty, label, name = label, onDelete, onEndReached, menu, hold }: ListProps) {
  const list = useRef<HTMLDivElement>(null)
  const download = useDownloadChoice()
  // One menu for the list: for the row right-clicked, else the selected one.
  const menuFor = useRef<string | null>(null)
  const context = useContextMenu({
    label: 'Message actions',
    disabled: !menu,
    items: () => {
      const key = menuFor.current ?? shown
      const t = rows.find(r => r.key === key)?.thread
      return t && key && menu ? menu(t, key) : []
    },
  })

  const rows = listRows(threads, top)
  const shown = shownRow(rows, selected, selectedRow)

  // Keep the chosen row in view as the arrow keys move; the row Mail opened on, as rows come in too (`hold`), and after
  // it for as long as the person goes by arrow keys: they go on from the chosen row, so it must not be pushed out of sight.
  const moved = useRef<'scroll' | 'arrow' | null>(null)
  const held = () => hold && !moved.current
  const toChosen = () => list.current?.querySelector('[aria-selected="true"]')?.scrollIntoView({ block: 'nearest' })
  const options = () => [...(list.current?.querySelectorAll('[role="option"]') ?? [])]
  const above = (row: Element) => row.getBoundingClientRect().top - list.current!.getBoundingClientRect().top
  // The list as last drawn, and, while searching, the mailbox the search began in: leaving it shows that as it was, by
  // its first row in sight (`at`), as a place in pixels is another row once rows not yet drawn have their real heights.
  const drawn = useRef({ name, shown: null as string | null })
  const behind = useRef<(typeof drawn.current & { moved: typeof moved.current; at: { id: string; above: number } | null; inSight: boolean }) | null>(null)
  if (hold === 'top' && name !== drawn.current.name && !behind.current) {
    // Read here, as its rows are gone once this is drawn.
    const seen = options().filter(r => above(r) + r.clientHeight > 0 && above(r) < list.current!.clientHeight)
    const first = seen[0]
    behind.current = { ...drawn.current, moved: moved.current, at: first ? { id: first.id, above: above(first) } : null, inSight: seen.some(r => r.getAttribute('aria-selected') === 'true') }
  }
  useLayoutEffect(() => {
    const last = drawn.current
    drawn.current = { name, shown }
    let chosen = shown !== last.shown
    if (name !== last.name) {
      // Another list (a search, another mailbox) is one they have not moved in yet.
      moved.current = null
      if (hold !== 'top') {
        const back = name === behind.current?.name ? behind.current : null
        behind.current = null
        moved.current = back?.moved ?? null
        const at = back?.at
        const row = at && options().find(r => r.id === at.id)
        if (row) {
          // Scrolled to, so it is drawn first: set by its place alone, rows above it drawn after push it along.
          row.scrollIntoView({ block: 'start' })
          list.current!.scrollTop -= at.above
          // In sight before, it is still, though mail the search found came in above it.
          chosen = shown !== back.shown || back.inSight
        }
        // It may be below pages not here yet: kept in view as they come in above it, as after an arrow key.
        if (back && chosen) moved.current = 'arrow'
      }
    }
    if (chosen && !(hold === 'top' && held())) toChosen()
  }, [name, shown])
  useLayoutEffect(() => {
    // The browser keeps the place scrolled to in the mailbox, far down, though a search was empty in between.
    if (hold === 'top' && held()) list.current?.scrollTo({ top: 0 })
    else if (held() || moved.current === 'arrow') toChosen()
  }, [threads])
  // Pages held back (`hold`) and not asked for since, though the row was clicked or another chosen.
  const owed = useRef(false)
  useEffect(() => {
    if (hold === 'row') owed.current = true
  }, [hold, name])
  const nearEnd = (el: HTMLElement) => {
    if (onEndReached && el.scrollTop + el.clientHeight > el.scrollHeight - Math.max(800, el.clientHeight * 3)) onEndReached()
  }
  /** The person moves in the list: a row held at its very end can't be scrolled past, so more is asked for here. */
  const move = (el: HTMLElement, by: 'scroll' | 'arrow') => {
    if (hold || owed.current || moved.current) moved.current = by
    // A search asks for no pages: what the mailbox behind it is owed stays so.
    if (!owed.current || !onEndReached) return
    owed.current = false
    // The browser keeps the row it was scrolled to in place as rows come in above it: a scroll, however small, makes that
    // the first row in sight, so the next page comes in below what is being read.
    if (by === 'scroll') el.scrollTop -= 1
    nearEnd(el)
  }

  if (!threads.length) return <div className="list-empty">{empty}</div>

  const onKeyDown = (e: KeyboardEvent) => {
    const by = e.key === 'ArrowDown' ? 1 : e.key === 'ArrowUp' ? -1 : e.key === 'Home' ? 'start' : e.key === 'End' ? 'end' : null
    if (by !== null) {
      e.preventDefault()
      const next = rowStep(rows, shown, by)
      if (next) onSelect(next.thread.id, next.key)
    } else if ((e.key === 'Backspace' || e.key === 'Delete') && selected) {
      e.preventDefault()
      onDelete()
    }
  }

  return (
    <div
      ref={list}
      className="list"
      role="listbox"
      aria-label={label}
      tabIndex={0}
      aria-activedescendant={shown ? `row-${shown}` : undefined}
      onKeyDown={e => {
        // Not a key that moves nothing (Ctrl, for Ctrl+R): rows coming in would push the chosen one out of sight.
        if (/^(Arrow(Up|Down)|Home|End)$/.test(e.key)) move(e.currentTarget, 'arrow')
        else if (/^(Page(Up|Down)| )$/.test(e.key)) move(e.currentTarget, 'scroll')
        if (e.key === 'ContextMenu' || (e.shiftKey && e.key === 'F10')) menuFor.current = null
        context.target.onKeyDown(e)
        if (!e.defaultPrevented) onKeyDown(e)
      }}
      onContextMenu={e => {
        menuFor.current = (e.target as HTMLElement).closest<HTMLElement>('[role=option]')?.id.replace(/^row-/, '') ?? null
        if (menuFor.current) context.target.onContextMenu(e)
      }}
      onPointerDown={e => {
        // The scroll bar, or a row: nothing more is asked for yet, as rows coming in would move what is being pressed.
        if (hold || owed.current || moved.current) moved.current = 'scroll'
        context.target.onPointerDown(e)
      }}
      // A finger the browser takes to scroll with: at the list's very end that scrolls nothing. A sideways one is the row's.
      onPointerCancel={e => move(e.currentTarget, 'scroll')}
      // Sideways swipes a row (swipe.tsx), which rows coming in would move from under the fingers.
      onWheel={e => {
        if (!e.defaultPrevented && Math.abs(e.deltaY) > Math.abs(e.deltaX)) move(e.currentTarget, 'scroll')
      }}
      data-desk-context-menu
      // The next page is asked for three screens ahead, so a fling runs on into it rather than into the end.
      onScroll={e => {
        if (held() || !onEndReached) return
        owed.current = false
        nearEnd(e.currentTarget)
      }}
    >
      {top.length ? (
        <>
          <Section id="list-section-top" title="Top hits">{rows.filter(r => r.key.startsWith(TOP_ROW)).map(row)}</Section>
          <Section id="list-section-all" title="All results">{rows.filter(r => !r.key.startsWith(TOP_ROW)).map(row)}</Section>
        </>
      ) : (
        rows.map(row)
      )}
      {context.menu}
    </div>
  )

  function row({ key, thread: t }: ListRow) {
    const last = t.messages.at(-1)!
    // The other side of the conversation: a thread I answered last is still theirs.
    const senders = [...new Set(t.messages.map(m => m.from))].filter(id => id !== 'me')
    if (!senders.length) senders.push(last.to[0]!)
    const outgoing = t.mailbox === 'sent' || t.mailbox === 'drafts'
    // The name the sender's latest message gives, which can differ by message on one address (GitHub's).
    const senderLatest = [...t.messages].reverse().find(m => m.from === senders.at(-1))
    const senderName = senderLatest?.fromName
    const fromName = outgoing ? `To ${person(last.to[0]!).name}` : senderName ?? person(senders.at(-1)!).name
    const files = t.messages.flatMap(m => m.attachments ?? [])
    const pictures = extra?.(t)
    const a = actions(t, key)
    return (
      <div key={key} id={`row-${key}`} data-thread={t.id} role="option" aria-selected={key === shown} className="row" data-unread={t.unread || undefined} onClick={() => onSelect(t.id, key)}>
        <SwipeRow leading={a.leading} trailing={a.trailing}>
          <div className="row-inner">
            <div className="row-gutter">
              {t.unread && <span className="dot" title="Unread" />}
              {t.flagged && <span className="flag-mark" title="Flagged"><Icon name="flag" size={12} /></span>}
            </div>
            <Avatar id={outgoing ? last.to[0]! : senders.at(-1)!} size={34} {...(!outgoing && senderName ? { name: senderName } : {})} picture={outgoing ? undefined : senderLatest?.picture} />
            <div className="row-text">
              <div className="row-top">
                <span className="row-from">
                  {fromName}
                  {t.messages.length > 1 && <span className="row-count">{t.messages.length}</span>}
                </span>
                <span className="row-when">
                  {files.length > 0 && <Icon name="paperclip" size={12} />}
                  <When iso={latest(t)} />
                </span>
              </div>
              <div className="row-subject">
                {t.subject}
                {badge?.(t, key)}
              </div>
              {detail?.(t) ?? <div className="row-snippet">{t.mailbox === 'drafts' ? <em>Draft: </em> : null}{snippet(last)}</div>}
              {pictures && pictures.length > 0 && (
                <div className="row-files">
                  {pictures.map(f =>
                    f.scene ? (
                      <Picture key={f.id} scene={f.scene} className="row-thumb" label={f.caption} />
                    ) : pictureUrl(f, download) ? (
                      <img key={f.id} src={pictureUrl(f, download)!} className={`row-thumb photo${f.kind === 'pdf' ? ' page' : ''}`} alt={f.name} loading="lazy" decoding="async" />
                    ) : (
                      <span key={f.id} className="row-file"><Icon name="doc" size={12} />{f.name}</span>
                    ),
                  )}
                </div>
              )}
            </div>
          </div>
        </SwipeRow>
      </div>
    )
  }
}

/**
 * A titled group of the list's rows, a search's Top hits or its results: its heading in the style of a Desk sidebar's
 * sections (HIG: uppercase for short labels only, small and muted), so it reads as a label of the rows, not a row.
 */
function Section({ id, title, children }: { id: string; title: string; children: ReactNode }) {
  return (
    <div role="group" aria-labelledby={id} className="list-section">
      <div id={id} className="desk-sidebar-heading list-section-heading">
        {title}
      </div>
      {children}
    </div>
  )
}
