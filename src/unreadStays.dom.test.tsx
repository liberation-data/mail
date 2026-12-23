// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { THREADS } from './data'
import type { Thread } from './data'
import { outbox } from './outbox'
import { mergeThreads, replaceThreads, setUnread } from './store'

/*
 * Issue #466: what is read in an unread list stays in it, drawn as read, until the list is left; moved elsewhere, it goes at once.
 */

const thread = (id: string, minute: number, more: Partial<Thread> = {}): Thread => ({
  id, subject: `Subject ${id}`, mailbox: 'inbox', unread: true, flagged: false, ...more,
  messages: [{ id: `${id}:1`, from: 'tess', to: ['me'], at: `2026-12-14T02:${String(minute).padStart(2, '0')}:00.000Z`, body: `About ${id}.` }],
})
const option = (id: string) => document.getElementById(`row-${id}`)!
/** The rows in order, each that is unread with a dot after it. */
const rows = () => screen.getAllByRole('option').map(o => `${(o as HTMLElement).dataset.thread}${'unread' in (o as HTMLElement).dataset ? '•' : ''}`).join(' ')
const count = () => document.querySelector('.list-count')?.textContent
const mailbox = (name: RegExp) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name }))
const show = (which: 'All' | 'Unread') => fireEvent.click(screen.getByRole('radio', { name: which }))
const key = (init: KeyboardEventInit) => fireEvent.keyDown(document.activeElement ?? document.body, { ctrlKey: true, ...init })
const type = (words: string) => fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: words } })

describe('an unread list', () => {
  const open = (...threads: readonly Thread[]) => {
    replaceThreads(threads)
    render(<App />)
    act(() => desk.focus('mail'))
  }
  // Mail opens on the newest, and reads it: that one is read already.
  const newest = thread('z', 59, { unread: false })
  const four = () => open(newest, thread('a', 40), thread('b', 30), thread('c', 20), thread('d', 10, { unread: false }))
  afterEach(() => {
    cleanup()
    replaceThreads(THREADS)
  })

  it('keeps each message read in it, in its place and drawn as read; the count is what is left to read', () => {
    four()
    show('Unread')
    expect([rows(), count()]).toEqual(['a• b• c•', '3'])
    fireEvent.click(option('a'))
    fireEvent.click(option('b'))
    expect([rows(), count()]).toEqual(['a b c•', '1'])
    // Read otherwise: from the row's menu, or on another device.
    act(() => void setUnread(['c'], false))
    expect([rows(), count()]).toEqual(['a b c', '0'])
    // Marked unread again, only its dot is back.
    act(() => void setUnread(['a'], true))
    expect([rows(), count()]).toEqual(['a• b c', '1'])
  })

  it('lets go of them once it is left: for All, another mailbox', () => {
    four()
    show('Unread')
    fireEvent.click(option('a'))
    show('All')
    expect(rows()).toBe('z a b• c• d')
    show('Unread')
    expect(rows()).toBe('b• c•')
    fireEvent.click(option('b'))
    mailbox(/^Sent/)
    mailbox(/^Inbox/)
    expect(rows()).toBe('c•')
  })

  it('lets go of them for the Outbox too, a place of its own in the sidebar', () => {
    act(() => outbox.add({ message: { to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', sendId: 'id-0000000000000466' }, route: 'new', toShown: 'Tess Calder' }))
    try {
      four()
      show('Unread')
      fireEvent.click(option('a'))
      mailbox(/^Outbox/)
      mailbox(/^Inbox/)
      expect(rows()).toBe('b• c•')
    } finally {
      act(() => void outbox.takeBack('id-0000000000000466'))
    }
  })

  it('keeps a conversation read in it though another thread joining gives its row a new id', () => {
    const one = thread('a', 40, { conversation: 'a' })
    open(newest, one, thread('b', 30))
    show('Unread')
    fireEvent.click(option('a'))
    fireEvent.click(option('b'))
    expect(rows()).toBe('a b')
    act(() => mergeThreads([{ ...one, unread: false, conversation: 'k' }, thread('k', 35, { unread: false, conversation: 'k' })]))
    expect(rows()).toBe('k b')
    expect(screen.getAllByRole('option', { selected: true }).map(o => o.dataset.thread)).toEqual(['b'])
  })

  it('takes new unread mail as it comes, and not what was read when it opened', () => {
    four()
    show('Unread')
    fireEvent.click(option('b'))
    act(() => mergeThreads([thread('e', 50), thread('f', 5, { unread: false })]))
    expect(rows()).toBe('e• a• b c•')
  })

  it('one moved leaves at once, read or not; Undo brings it back where it was', () => {
    four()
    show('Unread')
    fireEvent.click(option('a'))
    fireEvent.click(option('b'))
    act(() => screen.getByRole('listbox').focus())
    key({ key: 'Backspace', code: 'Backspace' })
    expect(rows()).not.toMatch(/b/)
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(rows()).toMatch(/^a b c/)
  })

  it('so too Quiet’s', () => {
    open(thread('y', 30, { quiet: 'newsletter', unread: false }), thread('n', 20, { quiet: 'newsletter' }), thread('o', 10, { quiet: 'notification' }))
    mailbox(/^Quiet/)
    show('Unread')
    fireEvent.click(option('n'))
    fireEvent.click(option('o'))
    expect(rows()).toBe('n o')
  })

  it('and a search for unread mail, until its words change; the unread list behind it keeps its own', () => {
    four()
    show('Unread')
    fireEvent.click(option('a'))
    type('unread from tess')
    expect(rows()).toBe('b• c•')
    fireEvent.click(option('b'))
    fireEvent.click(option('c'))
    expect(rows()).toBe('b c')
    type('')
    expect(rows()).toBe('a b c')
    type('unread from tess')
    expect(screen.queryAllByRole('option')).toHaveLength(0)
  })
})
