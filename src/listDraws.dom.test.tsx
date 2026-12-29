// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import type { ComponentProps } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { setDownloadChoice } from './attachments'
import { addPeople, THREADS } from './data'
import type { Attachment, Message, Thread } from './data'
import { MessageList } from './list'
import type { ListProps } from './list'
import { allThreads, mergeThreads, replaceThreads, setUnread } from './store'
import type * as Swipe from './swipe'
import { setPictureLookups } from './ui'

/*
 * Issue #166: a row is drawn when something it shows changed, and only then. The count keeps a long list as quick as a
 * short one; the rest is each thing a row shows, changed, so that none is kept from before.
 */

/** Every row's SwipeRow, as it is drawn: one for each time a row is. */
const drawn: ComponentProps<typeof Swipe.SwipeRow>[] = []
vi.mock('./swipe', async original => {
  const swipe = await original<typeof Swipe>()
  return {
    ...swipe,
    SwipeRow: (props: ComponentProps<typeof Swipe.SwipeRow>) => {
      drawn.push(props)
      return <swipe.SwipeRow {...props} />
    },
  }
})

const message = (id: string, more: Partial<Message> = {}): Message => ({ id: `${id}:1`, from: 'tess', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: `About ${id}.`, ...more })
const thread = (id: string, more: Partial<Thread> = {}, said: Partial<Message> = {}): Thread => ({
  id, subject: `Subject ${id}`, mailbox: 'inbox', unread: false, flagged: false, messages: [message(id, said)], ...more,
})
/** [n] conversations, newest first: t0, t1… */
const many = (n: number, more: (i: number) => Partial<Thread> = () => ({})) =>
  Array.from({ length: n }, (_, i) => thread(`t${i}`, more(i), { at: new Date(Date.UTC(2026, 11, 14) - i * 60_000).toISOString() }))
const option = (id: string) => document.getElementById(`row-${id}`)!
const selected = () => document.querySelector('[role=option][aria-selected=true]')?.id

afterEach(() => {
  cleanup()
  vi.unstubAllEnvs()
})

describe('the list draws', () => {
  /** The rows drawn, by key: each asks for its actions as it is. */
  const actions = vi.fn((t: Thread, _row: string) => ({
    leading: { label: t.flagged ? 'Unflag' : 'Flag', icon: null, tone: 'flag' as const, removes: false, run: () => {} },
    trailing: { label: t.mailbox === 'trash' ? 'Inbox' : 'Trash', icon: null, tone: 'bad' as const, removes: true, run: () => {} },
  }))
  const rowsDrawn = () => actions.mock.calls.splice(0).map(([, row]) => row)
  /** Handlers are other functions at each draw, as a window's are. */
  const list = (threads: readonly Thread[], more: Partial<ListProps> = {}) => (
    <MessageList threads={threads} selected={null} onSelect={() => {}} actions={actions} label="Inbox" onDelete={() => {}} onOpen={() => {}} empty={null} {...more} />
  )
  beforeEach(() => void rowsDrawn())

  it('one deleted, none of the others; one new, or changed, that one; nothing changed, none', () => {
    const all = many(50)
    const { rerender } = render(list(all))
    expect(rowsDrawn()).toHaveLength(50)
    rerender(list(all.filter(t => t.id !== 't7')))
    expect(rowsDrawn()).toEqual([])
    expect(option('t7')).toBeNull()
    rerender(list([thread('new'), ...all]))
    expect(rowsDrawn()).toEqual(['new', 't7'])
    rerender(list(all.map(t => (t.id === 't3' ? { ...t, flagged: true } : t))))
    expect(rowsDrawn()).toEqual(['t3'])
    expect(option('t3').querySelector('.flag-mark')).toBeTruthy()
  })

  it('↓ draws two: the row left and the row come to', () => {
    const all = many(50)
    const { rerender } = render(list(all, { selected: 't4' }))
    rowsDrawn()
    rerender(list(all, { selected: 't5' }))
    expect(rowsDrawn()).toEqual(['t4', 't5'])
    expect(selected()).toBe('row-t5')
  })

  it('a message anew, with all a row shows of it: read, flagged, moved, its subject, sender, words and files', () => {
    const t = thread('a', { unread: true })
    const { rerender } = render(list([t, thread('b')]))
    const shows = (next: Partial<Thread>, said: Partial<Message> = {}) => {
      rowsDrawn()
      rerender(list([{ ...t, ...next, messages: [{ ...t.messages[0]!, ...said }] }, thread('b')]))
      expect(rowsDrawn()).toContain('a')
      return option('a')
    }
    expect(option('a').dataset.unread).toBe('true')
    expect(shows({ unread: false }).dataset.unread).toBeUndefined()
    expect(shows({ flagged: true }).querySelector('.flag-mark')).toBeTruthy()
    shows({ mailbox: 'trash' })
    expect(drawn.filter(p => p.trailing.label === 'Inbox')).not.toHaveLength(0)
    expect(shows({ subject: 'Another' }).textContent).toContain('Another')
    expect(shows({}, { fromName: 'Tess (Harbourside)' }).textContent).toContain('Tess (Harbourside)')
    expect(shows({}, { body: 'New words.' }).textContent).toContain('New words.')
    expect(shows({}, { attachments: [{ id: 'f', name: 'plan.pdf', kind: 'pdf', size: '1 KB', tags: [] }] }).querySelector('.row-when svg')).toBeTruthy()
  })

  it('what is done on a row not drawn since is the window’s as it is now', () => {
    const all = many(3)
    const before = { onSelect: vi.fn(), onOpen: vi.fn() }
    const now = { onSelect: vi.fn(), onOpen: vi.fn() }
    const { rerender } = render(list(all, before))
    rowsDrawn()
    rerender(list(all, now))
    expect(rowsDrawn()).toEqual([])
    fireEvent.click(option('t1'))
    fireEvent.doubleClick(option('t1'))
    expect(now.onSelect).toHaveBeenCalledWith('t1', 't1')
    expect(now.onOpen).toHaveBeenCalledWith(all[1])
    expect(before.onSelect).not.toHaveBeenCalled()
    expect(before.onOpen).not.toHaveBeenCalled()
  })

  it('other actions, as they would be from another place: every row', () => {
    const { rerender } = render(list(many(3)))
    const others = vi.fn(actions.getMockImplementation()!)
    rerender(list(many(3), { actions: others }))
    expect(others).toHaveBeenCalledTimes(3)
  })

  it('a sender the service names differently: their rows; named as before, or someone else: none', () => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    const ada = { id: 'ada@example.org', name: 'ada@example.org', email: 'ada@example.org', hue: 5 }
    addPeople([ada])
    render(list([thread('a', {}, { from: ada.id }), thread('sent', { mailbox: 'sent' }, { from: 'me', to: [ada.id] }), thread('b', {}, { from: 'sam@example.org' })]))
    rowsDrawn()
    act(() => addPeople([{ ...ada }, { id: 'kim@example.org', name: 'Kim', email: 'kim@example.org', hue: 9 }]))
    expect(rowsDrawn()).toEqual([])
    act(() => addPeople([{ ...ada, name: 'Ada Lindqvist' }]))
    expect(rowsDrawn()).toEqual(['a', 'sent'])
    expect(option('a').querySelector('.row-from')!.textContent).toBe('Ada Lindqvist')
    expect(option('a').querySelector('.avatar [data-letters="2"]')!.textContent).toBe('AL')
    expect(option('sent').querySelector('.row-from')!.textContent).toBe('To Ada Lindqvist')
  })

  it('in Sent, the picture of who it went to, from their own newest message in it; theirs on their page too (#34)', async () => {
    const sent = thread('sent', { mailbox: 'sent', messages: [message('a', { from: 'bank', picture: '/api/pictures/x' }), message('b', { from: 'me', to: ['bank'], at: '2026-12-14T03:00:00.000Z' })] })
    const alone = thread('alone', { mailbox: 'sent' }, { from: 'me', to: ['bank'] })
    const { rerender } = render(list([sent, alone]))
    expect(option('sent').querySelector('.avatar img')?.getAttribute('src')).toBe('/api/pictures/x')
    expect(option('alone').querySelector('.avatar img')).toBeNull()
    // Another in the conversation that only claims to be from there: the row is drawn again, without it.
    rerender(list([{ ...sent, messages: [sent.messages[0]!, message('c', { from: 'bank', at: '2026-12-14T02:30:00.000Z' }), sent.messages[1]!] }, alone]))
    expect(option('sent').querySelector('.avatar img')).toBeNull()
    cleanup()

    replaceThreads([sent])
    try {
      render(<App />)
      act(() => void desk.open('person', { route: 'bank' }))
      await waitFor(() => expect(document.querySelector('.person-head .avatar img')?.getAttribute('src')).toBe('/api/pictures/x'))
      // A newer one that only claims to be from there takes it away, though it is in the Trash, which the page doesn't list.
      act(() => replaceThreads([sent, thread('claimed', { mailbox: 'trash' }, { from: 'bank', at: '2026-12-14T04:00:00.000Z' })]))
      expect(document.querySelector('.person-head .avatar')).not.toBeNull()
      expect(document.querySelector('.person-head .avatar img')).toBeNull()
    } finally {
      act(() => desk.close('person'))
      replaceThreads(THREADS)
    }
  })

  it('settings: Look up sender pictures and Download attachments, at once', () => {
    const photo: Attachment = { id: 'p', name: 'beach.jpg', kind: 'photo', size: '2 MB', url: '/api/attachments/p/content', local: false, tags: [] }
    render(list([thread('a', {}, { picture: '/api/pictures/x', attachments: [photo] })], { extra: t => t.messages.flatMap(m => m.attachments ?? []) }))
    try {
      expect(option('a').querySelector('.avatar img')).toBeTruthy()
      expect(option('a').querySelector('.row-files .photo-coming')).toBeTruthy()
      act(() => setPictureLookups(false))
      expect(option('a').querySelector('.avatar img')).toBeNull()
      act(() => setDownloadChoice('opened'))
      expect(option('a').querySelector('.row-files .photo-coming')).toBeNull()
      expect(option('a').querySelector('.row-files')!.textContent).toBe('beach.jpg')
    } finally {
      act(() => {
        setPictureLookups(true)
        setDownloadChoice('recent')
      })
    }
  })

  it('a picture that can’t be had shows as its name (#658)', () => {
    vi.stubGlobal('IntersectionObserver', undefined)
    try {
      const photo: Attachment = { id: 'gone', name: 'beach.jpg', kind: 'photo', size: '2 MB', url: '/api/attachments/gone/content', local: false, tags: [] }
      render(list([thread('a', {}, { attachments: [photo] })], { extra: t => t.messages.flatMap(m => m.attachments ?? []) }))
      const files = option('a').querySelector('.row-files')!
      expect(files.querySelector('[role=img]')!.getAttribute('aria-label')).toBe('beach.jpg, loading')
      fireEvent.error(files.querySelector('img')!)
      expect(files.querySelector('.row-file')!.textContent).toBe('beach.jpg')
      expect(files.querySelector('img')).toBeNull()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('files, a badge and a passage are drawn again as they change, and not for being made anew', () => {
    const Words = ({ text }: { text: string }) => <i>{text}</i>
    const file: Attachment = { id: 'f', name: 'plan.pdf', kind: 'pdf', size: '1 KB', tags: [] }
    const all = many(4)
    const search = (text: string, files = [file]) => list(all, { extra: () => [...files], badge: () => <Words text="Newsletter" />, detail: t => <Words text={t.id === 't2' ? text : 'same'} /> })
    const { rerender } = render(search('one'))
    rowsDrawn()
    rerender(search('one'))
    expect(rowsDrawn()).toEqual([])
    rerender(search('two'))
    expect(rowsDrawn()).toEqual(['t2'])
    expect(option('t2').textContent).toContain('two')
    rerender(search('two', [{ ...file, name: 'plan 2.pdf' }]))
    expect(rowsDrawn()).toHaveLength(4)
    expect(option('t0').textContent).toContain('plan 2.pdf')
  })
})

describe('the Mail window draws', () => {
  const listbox = () => screen.getByRole('listbox')
  const search = (value: string) => fireEvent.change(screen.getByLabelText('Search mail'), { target: { value } })
  /** How many rows [change] draws, whatever else of the window it does. */
  const draws = (change: () => void) => {
    drawn.length = 0
    act(change)
    return drawn.length
  }
  const open = (threads: readonly Thread[]) => {
    replaceThreads(threads)
    render(<App />)
    act(() => desk.focus('mail'))
  }
  afterEach(() => {
    cleanup()
    replaceThreads(THREADS)
  })

  it('Delete, ↓, and new mail: only the rows selected and come, in a list where some rows are conversations', () => {
    // Every fifth is a thread of one of two conversations: rows joined from threads, which anew would be drawn anew.
    open(many(60, i => (i % 5 === 4 ? { conversation: `c${i % 2}` } : {})))
    fireEvent.click(option('t1'))
    const rows = screen.getAllByRole('option').length
    expect(draws(() => void fireEvent.keyDown(listbox(), { key: 'ArrowDown' }))).toBe(2)
    expect(selected()).toBe('row-t2')
    expect(draws(() => void fireEvent.keyDown(listbox(), { key: 'Delete' }))).toBe(1)
    expect(screen.getAllByRole('option')).toHaveLength(rows - 1)
    expect(selected()).toBe('row-t3')
    expect(draws(() => mergeThreads([thread('new', { unread: true })]))).toBe(1)
    expect(draws(() => void setUnread(['t20'], true))).toBe(1)
    expect(option('t20').dataset.unread).toBe('true')
  })

  it('in a search too: the passages of the others stay as they are, and other words mark other ones', () => {
    open(many(30).map(t => ({ ...t, messages: [message(t.id, { at: t.messages[0]!.at, body: 'The garden party is on Saturday, after the market closes.' })] })))
    search('garden')
    fireEvent.keyDown(screen.getByLabelText('Search mail'), { key: 'ArrowDown' })
    const marked = () => [...option('t9').querySelectorAll('mark')].map(m => m.textContent)
    expect(marked()).toEqual(['garden'])
    // The next one, selected.
    expect(draws(() => void fireEvent.keyDown(listbox(), { key: 'Delete' }))).toBe(1)
    search('market')
    expect(marked()).toEqual(['market'])
  })

  it('a swipe’s action, on a row not drawn since, goes by the selection as it is now', () => {
    open(many(10))
    const { trailing } = drawn.slice(-10)[5]!
    fireEvent.click(option('t5'))
    act(() => trailing.run())
    expect(allThreads().find(t => t.id === 't5')!.mailbox).toBe('trash')
    expect(selected()).toBe('row-t6')
  })

  it('moved to Trash, a row’s swipe there is back to the Inbox; in Quiet, the reader’s Move to Inbox', () => {
    open([...many(3), thread('q', { quiet: 'newsletter' })])
    fireEvent.click(option('t0'))
    fireEvent.keyDown(listbox(), { key: 'Delete' })
    const place = (name: RegExp) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name }))
    drawn.length = 0
    place(/^Trash/)
    expect(drawn.at(-1)!.trailing.label).toBe('Inbox')
    act(() => drawn.at(-1)!.trailing.run())
    expect(allThreads().find(t => t.id === 't0')!.mailbox).toBe('inbox')
    place(/^Quiet/)
    fireEvent.click(option('q'))
    fireEvent.click(within(screen.getByRole('group', { name: 'Quiet' })).getByRole('button', { name: 'Move to Inbox' }))
    expect(allThreads().find(t => t.id === 'q')!.quiet).toBeUndefined()
  })

  it('in Quiet, the reason is a line of its own, not in the subject’s that a long one clips (#339), with no button on it (#427); the row’s menu has Move to Inbox', () => {
    const long = 'A subject far too long for any list to show whole: it runs on and on past the row’s end and out of sight'
    open([thread('q', { quiet: 'notification', subject: long }), thread('r', { quiet: 'newsletter' })])
    fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name: /^Quiet/ }))
    const subject = option('q').querySelector('.row-subject')!
    expect(subject.textContent).toBe(long)
    const reason = option('q').querySelector('.reason')!
    expect(reason.textContent).toBe('Notification')
    // The way out is in the reader and the menus, not on the row, where choosing one could press it by accident.
    expect(within(option('q')).queryByRole('button')).toBeNull()
    // Under the subject, before the snippet: in the same place on every row.
    expect(subject.nextElementSibling).toBe(reason)
    expect(reason.nextElementSibling!.classList.contains('row-snippet')).toBe(true)
    fireEvent.contextMenu(option('r'))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Move to Inbox/ }))
    expect(allThreads().find(t => t.id === 'r')!.quiet).toBeUndefined()
    expect(allThreads().find(t => t.id === 'q')!.quiet).toBe('notification')
  })

  it('outside Quiet, no reason line; the menu’s Move to Inbox is for Quiet mail, in a search too, and in Trash is only the move back (#339)', () => {
    const inboxItems = () => screen.queryAllByRole('menuitem', { name: /^Move to Inbox/ })
    open([thread('i'), thread('q', { quiet: 'newsletter' }, { body: 'The garden party is on Saturday.' }), thread('x', { mailbox: 'trash' })])
    expect(option('i').querySelector('.reason')).toBeNull()
    fireEvent.contextMenu(option('i'))
    expect(inboxItems()).toHaveLength(0)
    fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
    // A search finds Quiet mail: no reason line (the passage is in the snippet's place), but the way out is in its menu.
    search('garden')
    expect(option('q').querySelector('.reason')).toBeNull()
    fireEvent.contextMenu(option('q'))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Move to Inbox/ }))
    expect(allThreads().find(t => t.id === 'q')!.quiet).toBeUndefined()
    search('')
    fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name: /^Trash/ }))
    fireEvent.contextMenu(option('x'))
    expect(inboxItems()).toHaveLength(1)
    fireEvent.click(inboxItems()[0]!)
    expect(allThreads().find(t => t.id === 'x')!.mailbox).toBe('inbox')
  })
})
