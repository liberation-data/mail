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
import { Avatar, snippet, when } from './ui'
import { pictureUrl, useDownloadChoice } from './attachments'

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

/**
 * A row of the list: a conversation, in its section. A search's Top hits are rows of their own (keys starting
 * [TOP_ROW]) though the same conversations are in the results below them too, as in Apple Mail: one conversation can
 * be two rows, and only the one chosen is shown selected.
 */
export interface ListRow {
  readonly key: string
  readonly thread: Thread
}

/** The start of a Top hit's row key; a result's key is its conversation's id. */
export const TOP_ROW = 'top:'

/** The list's rows in order: the Top hits, then every conversation. */
export const listRows = (threads: readonly Thread[], top: readonly Thread[] = []): ListRow[] => [
  ...top.map(thread => ({ key: TOP_ROW + thread.id, thread })),
  ...threads.map(thread => ({ key: thread.id, thread })),
]

/**
 * Which row shows the selected conversation: the row last chosen (`chosen`) while it holds it; else its row in the
 * section `chosen` was in (a Top hit stays in Top hits, a result in the results, as the conversation below one taken
 * out is selected); else its first row. Null when nothing is selected or no row holds it.
 */
export function shownRow(rows: readonly ListRow[], selected: string | null, chosen: string | null = null): string | null {
  if (!selected) return null
  const holding = rows.filter(r => r.thread.id === selected)
  const inSection = chosen === null ? undefined : holding.find(r => r.key.startsWith(TOP_ROW) === chosen.startsWith(TOP_ROW))
  return (holding.find(r => r.key === chosen) ?? inSection ?? holding[0])?.key ?? null
}

/**
 * The row `by` rows from `from` (a row key), kept within the list; from none, the first row. `'start'` and `'end'`
 * are Home and End.
 */
export function rowStep(rows: readonly ListRow[], from: string | null, by: number | 'start' | 'end'): ListRow | undefined {
  if (by === 'start') return rows[0]
  if (by === 'end') return rows.at(-1)
  const i = rows.findIndex(r => r.key === from)
  return rows[Math.max(0, Math.min(rows.length - 1, i + by))]
}

/**
 * The conversations in the order the one below a row taken out is chosen from: for a row in Top hits, the rows as
 * shown (Top hits, then the rest, each conversation once); for a result, `listed`, the results. By the row's own key,
 * not the selected row's: a conversation in both sections can be swiped in either, selected or not.
 */
export const orderFrom = (rows: readonly ListRow[], listed: readonly Thread[], row: string | null): string[] =>
  row?.startsWith(TOP_ROW) ? [...new Set(rows.map(r => r.thread.id))] : listed.map(t => t.id)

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
  readonly onDelete: () => void
  /** Scrolled near the end: real mail loads its next page. */
  readonly onEndReached?: () => void
  /**
   * A row's right-click menu (or the selected row's, from the Menu key or Shift+F10). It acts on that row without
   * opening it, so Mark as unread isn't undone by the row being shown.
   */
  readonly menu?: (t: Thread, row: string) => readonly MenuItem[]
}

export function MessageList({ threads, selected, selectedRow = null, onSelect, top = [], actions, extra, badge, detail, empty, label, onDelete, onEndReached, menu }: ListProps) {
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

  // Keep the chosen row in view as the arrow keys move.
  useLayoutEffect(() => {
    list.current?.querySelector('[aria-selected="true"]')?.scrollIntoView({ block: 'nearest' })
  }, [shown])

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
        if (e.key === 'ContextMenu' || (e.shiftKey && e.key === 'F10')) menuFor.current = null
        context.target.onKeyDown(e)
        if (!e.defaultPrevented) onKeyDown(e)
      }}
      onContextMenu={e => {
        menuFor.current = (e.target as HTMLElement).closest<HTMLElement>('[role=option]')?.id.replace(/^row-/, '') ?? null
        if (menuFor.current) context.target.onContextMenu(e)
      }}
      onPointerDown={context.target.onPointerDown}
      data-desk-context-menu
      // The next page is asked for three screens ahead, so a fling runs on into it rather than into the end.
      onScroll={e => {
        const el = e.currentTarget
        if (onEndReached && el.scrollTop + el.clientHeight > el.scrollHeight - Math.max(800, el.clientHeight * 3)) onEndReached()
      }}
    >
      {top.length ? (
        <>
          <Section id="list-section-top" title="Top hits">{rows.filter(r => r.key.startsWith(TOP_ROW)).map(row)}</Section>
          <Section id="list-section-all" title="Messages">{rows.filter(r => !r.key.startsWith(TOP_ROW)).map(row)}</Section>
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
                  {when(latest(t))}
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
