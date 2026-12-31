import { isValidElement, memo, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { matchesShortcut, parseShortcut } from '@liberation-data/desk'
import { Loading, useContextMenu, usePull } from '@liberation-data/desk/react'
import type { MenuItem, Pull } from '@liberation-data/desk/react'
import type { KeyboardEvent, ReactNode } from 'react'
import { calledIn } from './data'
import type { Attachment, Thread } from './data'
import { Drawn } from './drawn'
import { Picture } from './art'
import { Icon } from './icons'
import { latest, picturesOf } from './store'
import { SwipeRow } from './swipe'
import type { RowAction } from './swipe'
import { archiveKey, Avatar, snippet, TO_INBOX_KEY, useLatest, usePerson, When } from './ui'
import { pictureUrl, useDownloadChoice } from './attachments'
import { isMadeNow, TilePicture } from './tilePictures'
import { listRows, rowStep, shownRow } from './rows'
import { LEAVING, useListMotion } from './listMotion'

/*
 * The message list. Rows swipe as Apple Mail's do, in two steps: a short swipe opens a button, and a swipe
 * past about 60% of the row commits. How fast the swipe was never decides: a flick that stops short only opens the
 * button. Toward the left is Trash, toward the right is Flag. A trackpad's two-finger sideways scroll swipes,
 * and so do touch and pen; a mouse drag does not, so selecting text and dragging still work.
 *
 * A row is drawn again only when something it shows changed (issue #166), so a change to one takes as long in a list of
 * thousands as in a short one. `MessageRow` says what a row reads, and how a change to each reaches it.
 */


/** How long a list's first page may take before it says it is loading: a quicker answer never flashes a spinner. */
export const LOADING_AFTER_MS = 1000

/**
 * What an empty list shows: while its first page is on its way ([loaded] false), that mail is loading, never [empty]'s
 * words, which would say there is no mail (HIG §7, issue #37). In a search it is [empty] at once: its wait is SearchWait.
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

/** A list's first page on its way. */
export function ListLoading({ place, after = LOADING_AFTER_MS }: { place: string; after?: number }) {
  return <Waiting label={`Loading ${place}`} slow="Mail is still reading the mail on this computer. A large mailbox takes longer just after Mail opens." after={after} />
}

/** How long a search may take before it says it is searching: the moment after typing stops, and the answer most take. */
export const SEARCHING_AFTER_MS = 500

/** A search with nothing found yet, the service still to answer: never "Nothing matches" (issue #135). */
export function SearchWait({ after = SEARCHING_AFTER_MS }: { after?: number }) {
  return <Waiting label="Searching all mail" slow="Mail is looking through all the mail on this computer. A large mailbox takes longer." after={after} />
}

/**
 * Rows on their way: nothing for the first [after] ms (blank, not "empty"), then Desk's Loading, which says what is
 * taking the time ([slow]) once the wait passes a few seconds.
 */
function Waiting({ label, slow, after }: { label: string; slow: string; after: number }) {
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
          label={label}
          size="regular"
          slowAfterMs={2000}
          slow={slow}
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
  /**
   * By a row's thread alone: given another function, every row is drawn again. So the same one from draw to draw, what it
   * does being the window's as it is then (ui.tsx, `useLatest`).
   */
  readonly actions: (t: Thread, row: string) => { leading: RowAction; trailing: RowAction }
  /*
   * `extra`, `badge` and `detail` are asked for every row each time the list is drawn, so they only look things up. What
   * they give is compared by `same`: an element of a component, with plain props, draws its row again only as those change.
   */
  /** Pictures or files to show under a row, as search results do. */
  readonly extra?: (t: Thread) => readonly Attachment[] | undefined
  /**
   * A line of its own under the subject, as Quiet's reason: never in the subject's line, where a long
   * subject would clip it out of sight (#339).
   */
  readonly badge?: (t: Thread, row: string) => ReactNode
  /** In place of the snippet: a search result's matching passage. */
  readonly detail?: (t: Thread) => ReactNode
  readonly empty: ReactNode
  readonly label: string
  /** Which list this is (selection.ts, `listKey`), as two mailboxes or searches can have one label. */
  readonly name?: string
  /** A search no row was chosen in yet: it starts at its top, though the message selected is further down it. */
  readonly atTop?: boolean
  /** The rows between the list's pages and the selected one are on their way: in sight, it stays so as they come in. */
  readonly reaching?: boolean
  /** Rows are on their way (a first page, a search's results): as they come, nothing slides (listMotion.ts). */
  readonly still?: boolean
  readonly onDelete: () => void
  /** A row double-clicked, or Return on the selected one. */
  readonly onOpen?: (t: Thread) => void
  /** Pulled down past its top, on a trackpad or a touch screen: checks for new mail (getMail.ts). */
  readonly pull?: Pull | undefined
  /** Scrolled near the end: real mail loads its next page. */
  readonly onEndReached?: () => void
  /**
   * A row's right-click menu (or the selected row's, from the Menu key or Shift+F10). It acts on that row without
   * opening it, so Mark as unread isn't undone by the row being shown.
   */
  readonly menu?: (t: Thread, row: string) => readonly MenuItem[]
}

export function MessageList({ threads, selected, selectedRow = null, onSelect, top = NO_THREADS, actions, extra, badge, detail, empty, label, name = label, atTop = false, reaching = false, still = false, onDelete, onOpen, onEndReached, menu, pull }: ListProps) {
  const list = useRef<HTMLDivElement>(null)
  const pulled = usePull(list, pull)
  // One menu for the list: for the row right-clicked, else the selected one.
  const menuFor = useRef<string | null>(null)
  // As it opened with them: its row may leave the list, or another be selected, while it is open.
  const menuShows = useRef<readonly MenuItem[]>([])
  const menuItems = () => {
    const key = menuFor.current ?? shown
    const t = rows.find(r => r.key === key)?.thread
    return (menuShows.current = t && key && menu ? menu(t, key) : [])
  }
  const context = useContextMenu({ label: 'Message actions', disabled: !menu, items: menuItems })

  const rows = useMemo(() => listRows(threads, top), [threads, top])
  const shown = shownRow(rows, selected, selectedRow)
  const play = useListMotion(list, { name, rows, shown, still: still || reaching })

  // The list as last drawn, and, while searching, the mailbox the search began in, with its rows in sight: leaving the
  // search shows it as it was, by those, as a place in pixels is another row once rows not yet drawn have their heights.
  const drawn = useRef({ name, shown: null as string | null })
  const behind = useRef<(typeof drawn.current & { inSight: { id: string; above: number }[] }) | null>(null)
  const options = () => [...(list.current?.querySelectorAll('[role="option"]') ?? [])]
  if (atTop && name !== drawn.current.name && !behind.current) {
    // Read here, as they are gone once this is drawn.
    const top = list.current?.getBoundingClientRect().top ?? 0
    const at = options().map(r => ({ id: r.id, above: r.getBoundingClientRect().top - top, high: r.clientHeight }))
    behind.current = { ...drawn.current, inSight: at.filter(r => r.above + r.high > 0 && r.above < list.current!.clientHeight) }
  }
  // Read here too, before the rows above it are drawn; scrolled away from meanwhile, the list is left where it is.
  const reached = useRef(false)
  const box = reached.current ? list.current?.getBoundingClientRect() : undefined
  const chosen = box && list.current!.querySelector('[aria-selected="true"]')?.getBoundingClientRect()
  const keep = Boolean(box && chosen && chosen.bottom > box.top && chosen.top < box.bottom)
  useLayoutEffect(() => {
    reached.current = reaching
    if (keep) list.current?.querySelector('[aria-selected="true"]')?.scrollIntoView({ block: 'nearest' })
  })
  // Keep the chosen row in view as the arrow keys move, and bring it there as Mail opens on it.
  useLayoutEffect(() => {
    const last = drawn.current
    drawn.current = { name, shown }
    if (atTop) {
      if (name !== last.name) list.current?.scrollTo({ top: 0 })
      return
    }
    const was = behind.current?.name === name ? behind.current : null
    if (name !== last.name) behind.current = null
    const rows = was ? options() : []
    const at = was?.inSight.find(r => rows.some(o => o.id === r.id))
    if (at) {
      // Scrolled to, so it is drawn first: set by its place alone, rows above it drawn after push it along.
      rows.find(o => o.id === at.id)!.scrollIntoView({ block: 'start' })
      list.current!.scrollTop -= at.above
    }
    // Back from a search, one in sight before is still, though mail the search found came in above it.
    if (shown !== (was ?? last).shown || (was && (!at || was.inSight.some(r => r.id === `row-${shown}`)))) {
      list.current?.querySelector('[aria-selected="true"]')?.scrollIntoView({ block: 'nearest' })
    }
  }, [name, shown])
  // After all that scrolls the list.
  useLayoutEffect(play)

  // The row pressed, for a press and release that a slide put on two rows (below), and the last two, for a double click.
  const pressed = useRef<{ row: string; button: boolean; touch: boolean; x: number; y: number } | null>(null)
  const presses = useRef<readonly (string | null)[]>([])
  const rowAt = (target: EventTarget) => (target as HTMLElement).closest<HTMLElement>('[role=option]')?.id.replace(/^row-/, '') ?? null
  /** The row a press was on, if it is let go where it began: a finger is less still than a mouse. */
  const heldOn = (e: { clientX: number; clientY: number }) => {
    const p = pressed.current
    return p && Math.hypot(e.clientX - p.x, e.clientY - p.y) <= (p.touch ? 16 : 4) ? p.row : null
  }

  const now = useLatest({ onSelect, onOpen })
  const handlers = useMemo<RowHandlers>(() => ({
    onSelect: (id, row) => now.current.onSelect(id, row),
    onOpen: (t, row) => (presses.current[0] ?? row) === row && now.current.onOpen?.(t),
  }), [now])

  // Kept between draws that change no row, as most of a window's are: a long list's rows aren't gone through for them.
  const drawnRows = useMemo(
    () => rows.map(({ key, thread }) => (
      <Drawn key={key} of={[thread, name]} failed="Mail can’t show this message." instead={words => <RowNotDrawn row={key} thread={thread} chosen={key === shown} handlers={handlers} words={words} />}>
        <MessageRow row={key} thread={thread} chosen={key === shown} actions={actions} handlers={handlers} files={extra?.(thread)} badge={badge?.(thread, key)} detail={detail?.(thread)} />
      </Drawn>
    )),
    // `name`: a row that failed in one list (a search's passage) is tried afresh in the next.
    [rows, name, shown, actions, handlers, extra, badge, detail],
  )

  // Keyed: as the list's own element, it would have its old scroll position again once there are rows.
  if (!threads.length) return <div key="empty" className="list-empty">{empty}</div>

  const onKeyDown = (e: KeyboardEvent) => {
    const by = e.key === 'ArrowDown' ? 1 : e.key === 'ArrowUp' ? -1 : e.key === 'Home' ? 'start' : e.key === 'End' ? 'end' : null
    if (by !== null) {
      e.preventDefault()
      const next = rowStep(rows, shown, by)
      if (next) onSelect(next.thread.id, next.key)
    } else if ((e.key === 'Backspace' || e.key === 'Delete') && selected) {
      e.preventDefault()
      onDelete()
    } else if (e.key === 'Enter' && e.target === e.currentTarget && !e.repeat && !e.ctrlKey && !e.metaKey && !e.altKey && !e.shiftKey) {
      // Not a button's in a row, nor the menu's, whose Return is their own.
      const t = rows.find(r => r.key === shown)?.thread
      if (t) onOpen?.(t)
    }
  }

  return (
    <>
      {pulled}
      <div
        ref={list}
        // Desk's accent fill for the white words on the focused selection and a swipe's neutral button (mail.css).
        className="list desk-accent-filled"
        role="listbox"
        aria-label={label}
        tabIndex={0}
        aria-activedescendant={shown ? `row-${shown}` : undefined}
        onKeyDown={e => {
          if (e.key === 'ContextMenu' || (e.shiftKey && e.key === 'F10')) menuFor.current = pressed.current = null
          // A key the open menu shows acts on the menu's row: left to the list or the window, it would act on the selected one.
          if (!e.defaultPrevented && !e.currentTarget.contains(e.target as Node)) {
            const is = (shortcut: string) => matchesShortcut(e.nativeEvent, parseShortcut(shortcut))
            const item = menuShows.current.find(i => i.type === 'action' && i.shortcut && is(i.shortcut))
            if (item?.type === 'action') {
              e.preventDefault()
              return item.onSelect()
            }
            // Its row is archived, in Trash or in the Inbox already, so the menu has no such item: nor may the window move the selected one.
            if (is(archiveKey()) || is('mod+backspace') || is(TO_INBOX_KEY)) e.preventDefault()
          }
          context.target.onKeyDown(e)
          // Nor does a key the menu doesn't show, Ctrl+Delete say, file the selected one from there.
          if (!e.defaultPrevented && e.currentTarget.contains(e.target as Node)) onKeyDown(e)
        }}
        onContextMenu={e => {
          // On Windows it comes as the button is let go: for the row pressed, whichever has slid there since.
          const on = rowAt(e.target)
          menuFor.current = on && (heldOn(e) ?? on)
          if (on) pressed.current = null
          if (menuFor.current) context.target.onContextMenu(e)
        }}
        onPointerDown={e => {
          const row = rowAt(e.target)
          pressed.current = row ? { row, button: Boolean((e.target as HTMLElement).closest('button')), touch: e.pointerType === 'touch', x: e.clientX, y: e.clientY } : null
          presses.current = [presses.current.at(-1) ?? null, row]
          context.target.onPointerDown(e)
        }}
        // One click on the row pressed, though it slid from under a still pointer before the release (HIG §9, Pointer): the
        // browser then gives a mouse's click to what holds both rows, and a finger's tap to the row there now, which must
        // not have it. A key's click, or assistive technology's (detail 0), is of no press: one let go elsewhere before it, or
        // a touch that became a scroll, has no part in it.
        onClickCapture={e => {
          const p = pressed.current
          const held = heldOn(e)
          pressed.current = null
          const on = rowAt(e.target)
          if (!p || !e.detail || on === p.row) return
          if (on) e.stopPropagation()
          const r = p.button ? undefined : rows.find(r => r.key === held)
          if (r) onSelect(r.thread.id, r.key)
        }}
        data-desk-context-menu
        // The next page is asked for three screens ahead, so a fling runs on into it rather than into the end.
        onScroll={e => {
          const el = e.currentTarget
          if (onEndReached && el.scrollTop + el.clientHeight > el.scrollHeight - Math.max(800, el.clientHeight * 3)) onEndReached()
        }}
      >
        {top.length ? (
          <>
            <Section id="list-section-top" title="Top hits">{drawnRows.slice(0, top.length)}</Section>
            <Section id="list-section-all" title="All results">{drawnRows.slice(top.length)}</Section>
          </>
        ) : (
          drawnRows
        )}
        <div className={LEAVING} aria-hidden="true" />
        {context.menu}
      </div>
    </>
  )
}

const NO_THREADS: readonly Thread[] = []

/** What a click and a double click on a row do: the same functions for as long as the list is there. */
interface RowHandlers {
  readonly onSelect: (id: string, row: string) => void
  readonly onOpen: (t: Thread, row: string) => void
}

interface MessageRowProps {
  /** The row's key (rows.ts). */
  readonly row: string
  readonly thread: Thread
  readonly chosen: boolean
  readonly actions: ListProps['actions']
  readonly handlers: RowHandlers
  readonly files: readonly Attachment[] | undefined
  readonly badge: ReactNode
  readonly detail: ReactNode
}

/** Whether a row given [b] shows what it did given [a]: the same thing; the same files; or a component with the same props. */
function same(a: unknown, b: unknown): boolean {
  if (Object.is(a, b)) return true
  if (Array.isArray(a) && Array.isArray(b)) return a.length === b.length && a.every((x, i) => Object.is(x, b[i]))
  return isValidElement(a) && isValidElement(b) && a.type === b.type && a.key === b.key && sameProps(a.props as object, b.props as object, Object.is)
}
const sameProps = <T extends object>(a: T, b: T, by: (x: unknown, y: unknown) => boolean = same): boolean => {
  const keys = Object.keys(b) as (keyof T)[]
  return keys.length === Object.keys(a).length && keys.every(k => k in a && by(a[k], b[k]))
}

/**
 * One row. It is drawn again when its props change, and by itself for what it reads beside them, each of which must
 * therefore tell it: the sender's name (`usePerson`), and, in the components it draws, the day (`When`), Look up sender
 * pictures (`Avatar`) and Download attachments (`RowFiles`). A thread never changes in place: the store makes a new one.
 * Anything more a row comes to read from outside its props needs a hook of its own here, or it will show what was.
 */
const MessageRow = memo(function MessageRow({ row, thread: t, chosen, actions, handlers, files, badge, detail }: MessageRowProps) {
  const last = t.messages.at(-1)!
  // The other side of the conversation: a thread I answered last is still theirs.
  const senders = [...new Set(t.messages.map(m => m.from))].filter(id => id !== 'me')
  if (!senders.length) senders.push(last.to[0]!)
  const outgoing = t.mailbox === 'sent' || t.mailbox === 'drafts'
  // The name the sender's latest message gives, which can differ by message on one address (GitHub's).
  const senderLatest = [...t.messages].reverse().find(m => m.from === senders.at(-1))
  const senderName = senderLatest?.fromName
  const shown = usePerson(outgoing ? last.to[0]! : senders.at(-1)!)
  // A draft made elsewhere to no one yet says so, as one written here does, not that it is to oneself.
  const to = last.toNobody && outgoing ? 'undisclosed recipients' : (calledIn(last, last.to[0]!) ?? shown.name)
  const fromName = last.written?.to === '' && !last.written.cc ? 'No recipients' : outgoing ? `To ${to}` : senderName ?? (senderLatest ? shown.name : to)
  const a = actions(t, row)
  return (
    <div id={`row-${row}`} data-thread={t.id} role="option" aria-selected={chosen} className="row" data-unread={t.unread || undefined} onClick={() => handlers.onSelect(t.id, row)} onDoubleClick={e => !(e.target as HTMLElement).closest('button') && handlers.onOpen(t, row)}>
      <SwipeRow leading={a.leading} trailing={a.trailing}>
        <div className="row-inner">
          <div className="row-gutter">
            {t.unread && <span className="dot" title="Unread" />}
            {t.flagged && <span className="flag-mark" title="Flagged"><Icon name="flag" size={12} /></span>}
          </div>
          <Avatar id={outgoing ? last.to[0]! : senders.at(-1)!} size={34} {...(!outgoing && senderName ? { name: senderName } : {})} {...(outgoing ? picturesOf([t], last.to[0]!) : { picture: senderLatest?.picture, photo: senderLatest?.photo })} />
          <div className="row-text">
            <div className="row-top">
              <span className="row-from">
                {fromName}
                {t.messages.length > 1 && <span className="row-count">{t.messages.length}</span>}
              </span>
              <span className="row-when">
                {t.messages.some(m => m.attachments?.length) && <Icon name="paperclip" size={12} />}
                <When iso={latest(t)} />
              </span>
            </div>
            <div className="row-subject">{t.subject}</div>
            {badge}
            {detail ?? <div className="row-snippet">{t.mailbox === 'drafts' ? <em>Draft: </em> : null}{snippet(last)}</div>}
            {files && files.length > 0 && <RowFiles files={files} />}
          </div>
        </div>
      </SwipeRow>
    </div>
  )
}, (a, b) => sameProps(a, b))

/** In place of a row that couldn't be drawn (#582): chosen, opened and deleted as any other. */
const RowNotDrawn = ({ row, thread: t, chosen, handlers, words }: Pick<MessageRowProps, 'row' | 'thread' | 'chosen' | 'handlers'> & { readonly words: string }) => (
  <div id={`row-${row}`} data-thread={t.id} role="option" aria-selected={chosen} className="row" onClick={() => handlers.onSelect(t.id, row)} onDoubleClick={() => handlers.onOpen(t, row)}>
    {/* As a row at rest is, so the selection's colours reach it. */}
    <div className="swipe-content">
      <div className="row-inner">
        <div className="row-gutter" />
        <div className="row-text">
          <div className="row-snippet">{words}</div>
        </div>
      </div>
    </div>
  </div>
)

/** A row's picture of a file: its thumbnail, or one made as the row comes into view; its name, where there is none to be had. */
function RowPicture({ file: f, src }: { file: Attachment; src: string }) {
  const [missing, setMissing] = useState<string | null>(null)
  if (missing === src) return <RowFile file={f} />
  if (isMadeNow(src)) return <TilePicture key={src} src={src} className="row-thumb" alt={f.name} onError={() => setMissing(src)} />
  return <img src={src} className={`row-thumb photo${f.kind === 'pdf' ? ' page' : ''}`} alt={f.name} loading="lazy" decoding="async" />
}

const RowFile = ({ file: f }: { file: Attachment }) => <span className="row-file"><Icon name="doc" size={12} />{f.name}</span>

function RowFiles({ files }: { files: readonly Attachment[] }) {
  const download = useDownloadChoice()
  return (
    <div className="row-files">
      {files.map(f =>
        f.scene ? (
          <Picture key={f.id} scene={f.scene} className="row-thumb" label={f.caption} />
        ) : pictureUrl(f, download) ? (
          <RowPicture key={f.id} file={f} src={pictureUrl(f, download)!} />
        ) : (
          <RowFile key={f.id} file={f} />
        ),
      )}
    </div>
  )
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
