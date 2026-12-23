// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { THREADS } from './data'
import type { Message, Thread } from './data'
import { allThreads, mergeThreads, replaceThreads } from './store'
import { MODELS } from './ui'
import { QuietBar } from './reader'

/*
 * Issue #427: Quiet's Move to Inbox is at the top of the reader, beside why the conversation is there, not on every row
 * of the list; the row's menu and Message › Move to Inbox (Ctrl+Shift+J) still have it, and Undo brings it back.
 */

const message = (id: string): Message => ({ id: `${id}:1`, from: 'tess', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: `About ${id}.` })
const thread = (id: string, more: Partial<Thread> = {}): Thread => ({ id, subject: `Subject ${id}`, mailbox: 'inbox', unread: false, flagged: false, messages: [message(id)], ...more })
const option = (id: string) => document.getElementById(`row-${id}`)!
const mailbox = (name: RegExp) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name }))
const bar = () => screen.queryByRole('group', { name: 'Quiet' })
const quietOf = (id: string) => allThreads().find(t => t.id === id)!.quiet
const key = (init: KeyboardEventInit) => fireEvent.keyDown(document.activeElement ?? document.body, { ctrlKey: true, ...init })
const undo = () => key({ key: 'z', code: 'KeyZ' })

describe('the reader’s Quiet bar', () => {
  const open = (threads: readonly Thread[]) => {
    replaceThreads(threads)
    render(<App />)
    act(() => desk.focus('mail'))
  }
  afterEach(() => {
    cleanup()
    replaceThreads(THREADS)
  })

  it('says why, for each kind: the made-up mailbox’s model sorts it (real mail says Gmail, which files it)', () => {
    open([thread('n', { quiet: 'newsletter' }), thread('a', { quiet: 'notification' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('n'))
    expect(bar()!.textContent).toContain(`In Quiet: ${MODELS.quiet}, on this computer, takes this for a newsletter.`)
    fireEvent.click(option('a'))
    expect(bar()!.textContent).toContain(`In Quiet: ${MODELS.quiet}, on this computer, takes this for a notification.`)
    // Above the subject, at the top of the reader.
    const head = screen.getByRole('heading', { level: 1, name: 'Subject a' })
    expect(bar()!.compareDocumentPosition(head) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  })

  it('is not shown for mail in the Inbox, nor for a Quiet conversation’s copy in the Trash', () => {
    open([thread('i'), thread('x', { mailbox: 'trash', quiet: 'newsletter' })])
    fireEvent.click(option('i'))
    expect(screen.getByRole('heading', { level: 1, name: 'Subject i' })).toBeTruthy()
    expect(bar()).toBeNull()
    mailbox(/^Trash/)
    fireEvent.click(option('x'))
    expect(screen.getByRole('heading', { level: 1, name: 'Subject x' })).toBeTruthy()
    expect(bar()).toBeNull()
  })

  it('Move to Inbox moves it, and the bar goes with it; Undo brings both back', () => {
    open([thread('i'), thread('q', { quiet: 'newsletter' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('q'))
    fireEvent.click(within(bar()!).getByRole('button', { name: 'Move to Inbox' }))
    expect(quietOf('q')).toBeUndefined()
    expect(bar()).toBeNull()
    expect(document.getElementById('row-q')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(quietOf('q')).toBe('newsletter')
    fireEvent.click(option('q'))
    expect(bar()).not.toBeNull()
  })

  it('pressed, the focus goes to the list, as after Archive: not lost, nor left on a button that would move the next one', () => {
    open([thread('q', { quiet: 'newsletter' }), thread('r', { quiet: 'notification' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('q'))
    const button = within(bar()!).getByRole('button', { name: 'Move to Inbox' })
    act(() => button.focus())
    fireEvent.click(button)
    expect(quietOf('q')).toBeUndefined()
    expect(document.activeElement).toBe(screen.getByRole('listbox'))
    // The one below is chosen next, as after Archive.
    expect(option('r').getAttribute('aria-selected')).toBe('true')
  })

  it('with no list beside it, the button still moves the conversation', () => {
    let moved = 0
    render(<QuietBar quiet="newsletter" onInbox={() => moved++} />)
    fireEvent.click(screen.getByRole('button', { name: 'Move to Inbox' }))
    expect(moved).toBe(1)
  })

  it('found by a search, it says so too, and goes once moved, the conversation still shown', () => {
    open([thread('q', { quiet: 'notification', subject: 'Garden party' })])
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'garden' } })
    fireEvent.click(option('q'))
    fireEvent.click(within(bar()!).getByRole('button', { name: 'Move to Inbox' }))
    expect(quietOf('q')).toBeUndefined()
    expect(screen.getByRole('heading', { level: 1, name: 'Garden party' })).toBeTruthy()
    expect(bar()).toBeNull()
  })

  it('Ctrl+Shift+J is Move to Inbox, from Quiet and from the Trash, and Undo takes it back', () => {
    open([thread('q', { quiet: 'newsletter' }), thread('r', { quiet: 'notification' }), thread('x', { mailbox: 'trash' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('q'))
    act(() => screen.getByRole('listbox').focus())
    key({ key: 'J', code: 'KeyJ', shiftKey: true })
    expect(quietOf('q')).toBeUndefined()
    expect(quietOf('r')).toBe('notification')
    undo()
    expect(quietOf('q')).toBe('newsletter')
    mailbox(/^Trash/)
    fireEvent.click(option('x'))
    act(() => screen.getByRole('listbox').focus())
    key({ key: 'J', code: 'KeyJ', shiftKey: true })
    expect(allThreads().find(t => t.id === 'x')!.mailbox).toBe('inbox')
  })

  it('Ctrl+Shift+J in the search field still moves the conversation selected, as Archive’s key does there', () => {
    open([thread('q', { quiet: 'newsletter' }), thread('r', { quiet: 'notification' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('q'))
    act(() => screen.getByLabelText<HTMLInputElement>('Search mail').focus())
    for (const repeat of [false, true]) key({ key: 'J', code: 'KeyJ', shiftKey: true, repeat })
    expect(['q', 'r'].map(quietOf)).toEqual([undefined, 'notification'])
  })

  it('Ctrl+Shift+J does nothing with nothing selected, as Archive’s key', () => {
    open([thread('q', { quiet: 'newsletter', unread: false })])
    mailbox(/^Quiet/)
    fireEvent.click(screen.getByRole('radio', { name: 'Unread' }))
    expect(screen.queryByRole('option', { selected: true })).toBeNull()
    key({ key: 'J', code: 'KeyJ', shiftKey: true })
    expect(quietOf('q')).toBe('newsletter')
  })

  it('Ctrl+Shift+J held moves one conversation, not the next ones too (#88)', () => {
    open([thread('q', { quiet: 'newsletter' }), thread('r', { quiet: 'notification' }), thread('s', { quiet: 'notification' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('q'))
    act(() => screen.getByRole('listbox').focus())
    for (const repeat of [false, true, true]) key({ key: 'J', code: 'KeyJ', shiftKey: true, repeat })
    expect(['q', 'r', 's'].map(quietOf)).toEqual([undefined, 'notification', 'notification'])
  })

  it('Ctrl+Shift+J does nothing in the Inbox', () => {
    open([thread('i'), thread('q', { quiet: 'newsletter' })])
    fireEvent.click(option('i'))
    act(() => screen.getByRole('listbox').focus())
    key({ key: 'J', code: 'KeyJ', shiftKey: true })
    expect(allThreads().map(t => [t.id, t.mailbox, t.quiet])).toEqual([['i', 'inbox', undefined], ['q', 'inbox', 'newsletter']])
    expect(screen.queryByRole('button', { name: 'Undo' })).toBeNull()
  })

  it('goes when the conversation leaves Quiet from another device', () => {
    open([thread('q', { quiet: 'newsletter' }), thread('r', { quiet: 'notification' })])
    mailbox(/^Quiet/)
    fireEvent.click(option('q'))
    expect(bar()).not.toBeNull()
    act(() => mergeThreads([{ ...allThreads().find(t => t.id === 'q')!, quiet: undefined }]))
    expect(bar()).toBeNull()
  })

  it('the row’s menu names the key', () => {
    open([thread('q', { quiet: 'newsletter' })])
    mailbox(/^Quiet/)
    fireEvent.contextMenu(option('q'))
    expect(screen.getByRole('menuitem', { name: /^Move to Inbox/ }).textContent).toMatch(/Move to Inbox.*J$/)
  })
})
