// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { THREADS } from './data'
import type { Message, Thread } from './data'
import { replaceThreads, threadById } from './store'

/*
 * Move to Inbox (#803): Message › Move to Inbox and a row's right-click menu offer it wherever the service can put the
 * conversation in the Inbox: from Quiet, the Archive and the Trash (Gmail adds INBOX; IMAP and Microsoft move it to
 * the Inbox folder). Not from Sent or Drafts, which IMAP and Microsoft leave where they are, nor from the Inbox itself.
 * Archive and Move to Trash go by the same rule (#806): offered where they can take any of a row's threads, moving those.
 */

const message = (id: string): Message => ({ id: `${id}:1`, from: 'tess', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: `About the ${id} picnic.` })
const thread = (id: string, more: Partial<Thread> = {}): Thread => ({
  id, subject: `Subject ${id}`, mailbox: 'inbox', unread: false, flagged: false, messages: [message(id)], ...more,
})
const MAIL = [
  thread('inbox'),
  thread('quiet', { quiet: 'newsletter' }),
  thread('archive', { mailbox: 'archive' }),
  thread('trash', { mailbox: 'trash' }),
  thread('sent', { mailbox: 'sent' }),
  thread('drafts', { mailbox: 'drafts' }),
  // As Gmail sends an archived (or trashed) Promotions conversation: in its category still.
  thread('archivedQuiet', { mailbox: 'archive', quiet: 'newsletter' }),
  thread('trashedQuiet', { mailbox: 'trash', quiet: 'newsletter' }),
  // One conversation in two places, as Flagged shows it: an archived thread in its Gmail category, newest, and a sent one.
  thread('mixArchived', { mailbox: 'archive', quiet: 'newsletter', flagged: true, conversation: 'mix', messages: [{ ...message('mixArchived'), at: '2026-12-15T02:00:00.000Z' }] }),
  thread('mixSent', { mailbox: 'sent', flagged: true, conversation: 'mix' }),
  // The same, but with the sent thread newest, as on IMAP a reply sent last is: the row is in Sent, an older thread archived.
  thread('lateArchived', { mailbox: 'archive', flagged: true, conversation: 'late' }),
  thread('lateSent', { mailbox: 'sent', flagged: true, conversation: 'late', messages: [{ ...message('lateSent'), at: '2026-12-16T02:00:00.000Z' }] }),
  // In three places, its newest archived.
  thread('partInbox', { flagged: true, conversation: 'part' }),
  thread('partSent', { mailbox: 'sent', flagged: true, conversation: 'part' }),
  thread('partArchived', { mailbox: 'archive', flagged: true, conversation: 'part', messages: [{ ...message('partArchived'), at: '2026-12-17T02:00:00.000Z' }] }),
]
const PLACES: Record<string, RegExp> = { archivedQuiet: /^Archive/, trashedQuiet: /^Trash/, inbox: /^Inbox/, quiet: /^Quiet/, archive: /^Archive/, trash: /^Trash/, sent: /^Sent/, drafts: /^Drafts/ }

const mailbox = (name: RegExp) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name }))
const option = (id: string) => document.getElementById(`row-${id}`)!
/** Message › Move to Inbox, opened by the pointer: whether it can be chosen. */
const menuBarItem = () => {
  const title = screen.getByRole('menuitem', { name: 'Message' })
  fireEvent.click(title)
  const item = within(screen.getByRole('menu')).getByRole('menuitem', { name: /^Move to Inbox/ })
  return { enabled: item.getAttribute('aria-disabled') !== 'true', choose: () => fireEvent.click(item), close: () => fireEvent.click(title) }
}
/** The row's right-click menu's Move to Inbox items. */
const rowItems = (id: string) => {
  fireEvent.contextMenu(option(id))
  return screen.queryAllByRole('menuitem', { name: /^Move to Inbox/ })
}
const closeMenu = () => fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
const inInbox = (id: string) => {
  const t = threadById(id)!
  return t.mailbox === 'inbox' && !t.quiet
}

describe('Move to Inbox, by mailbox (#803)', () => {
  beforeEach(async () => {
    replaceThreads(MAIL)
    render(<App />)
    act(() => desk.focus('mail'))
    await waitFor(() => expect(screen.getByLabelText('Search mail')).toBeTruthy())
  })
  afterEach(() => {
    cleanup()
    replaceThreads(THREADS)
  })

  for (const id of ['quiet', 'archive', 'trash', 'archivedQuiet', 'trashedQuiet']) {
    it(`in ${id}, Message › Move to Inbox can be chosen and puts it in the Inbox`, () => {
      mailbox(PLACES[id]!)
      fireEvent.click(option(id))
      const item = menuBarItem()
      expect(item.enabled).toBe(true)
      item.choose()
      expect(inInbox(id)).toBe(true)
    })

    it(`in ${id}, the row’s menu has one Move to Inbox, which puts it in the Inbox`, () => {
      mailbox(PLACES[id]!)
      const items = rowItems(id)
      expect(items).toHaveLength(1)
      fireEvent.click(items[0]!)
      expect(inInbox(id)).toBe(true)
    })
  }

  for (const id of ['inbox', 'sent', 'drafts']) {
    it(`in ${id}, where the service would leave it, Message › Move to Inbox is disabled and the row’s menu has none`, () => {
      mailbox(PLACES[id]!)
      fireEvent.click(option(id))
      const item = menuBarItem()
      expect(item.enabled).toBe(false)
      item.close()
      expect(rowItems(id)).toHaveLength(0)
      closeMenu()
    })
  }

  it('in a search over all mail, as in a smart mailbox, an archived one offers Move to Inbox and an Inbox one none', () => {
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'picnic' } })
    expect(rowItems('inbox')).toHaveLength(0)
    closeMenu()
    fireEvent.click(option('archive'))
    expect(menuBarItem().enabled).toBe(true)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    const items = rowItems('archive')
    expect(items).toHaveLength(1)
    fireEvent.click(items[0]!)
    expect(inInbox('archive')).toBe(true)
  })

  it('Ctrl+Shift+J moves an archived one, in its Gmail category too, to the Inbox', () => {
    mailbox(/^Archive/)
    fireEvent.click(option('archivedQuiet'))
    act(() => screen.getByRole('listbox').focus())
    fireEvent.keyDown(document.activeElement!, { ctrlKey: true, shiftKey: true, key: 'J', code: 'KeyJ' })
    expect(inInbox('archivedQuiet')).toBe(true)
  })

  it('Undo takes an archived one back to the Archive', () => {
    mailbox(/^Archive/)
    fireEvent.click(rowItems('archive')[0]!)
    expect(inInbox('archive')).toBe(true)
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(threadById('archive')!.mailbox).toBe('archive')
  })

  it('a row of threads in several places moves only those that can come back in, and Undo puts back only those', async () => {
    mailbox(/^Flagged/)
    const items = rowItems('mix')
    expect(items).toHaveLength(1)
    fireEvent.click(items[0]!)
    expect(inInbox('mixArchived')).toBe(true)
    expect(threadById('mixSent')!.mailbox).toBe('sent')
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(threadById('mixArchived')).toMatchObject({ mailbox: 'archive', quiet: 'newsletter' })
    expect(threadById('mixSent')!.mailbox).toBe('sent')
  })

  it('Archive takes only what is in the Inbox, Quiet or the Trash, and isn’t offered for a sent one or a draft (#806)', () => {
    mailbox(/^Sent/)
    fireEvent.contextMenu(option('sent'))
    expect(screen.queryByRole('menuitem', { name: /^Archive/ })).toBeNull()
    expect(screen.getAllByRole('menuitem', { name: /^Move to Trash/ })).toHaveLength(1)
    closeMenu()
    fireEvent.click(option('sent'))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    expect(within(screen.getByRole('menu')).getByRole('menuitem', { name: /^Archive/ }).getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    mailbox(/^Flagged/)
    // Its newest thread is archived, another is in the Inbox.
    fireEvent.contextMenu(option('part'))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Archive/ }))
    expect([threadById('partInbox')!.mailbox, threadById('partSent')!.mailbox, threadById('partArchived')!.mailbox]).toEqual(['archive', 'sent', 'archive'])
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(threadById('partInbox')!.mailbox).toBe('inbox')
  })

  it('Move to Trash takes the whole row, its sent mail too, and Undo puts each back where it was (#806)', () => {
    mailbox(/^Flagged/)
    const ids = ['partInbox', 'partSent', 'partArchived']
    fireEvent.contextMenu(option('part'))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Move to Trash/ }))
    expect(ids.map(id => threadById(id)!.mailbox)).toEqual(['trash', 'trash', 'trash'])
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(ids.map(id => threadById(id)!.mailbox)).toEqual(['inbox', 'sent', 'archive'])
  })

  it('Archive isn’t offered for a draft, and its key does nothing there; Move to Trash is (#806)', () => {
    mailbox(/^Drafts/)
    fireEvent.contextMenu(option('drafts'))
    expect(screen.queryByRole('menuitem', { name: /^Archive/ })).toBeNull()
    expect(screen.getAllByRole('menuitem', { name: /^Move to Trash/ })).toHaveLength(1)
    closeMenu()
    fireEvent.click(option('drafts'))
    act(() => screen.getByRole('listbox').focus())
    fireEvent.keyDown(document.activeElement!, { ctrlKey: true, shiftKey: true, key: 'A', code: 'KeyA' })
    expect(threadById('drafts')!.mailbox).toBe('drafts')
    expect(screen.queryByRole('button', { name: 'Undo' })).toBeNull()
  })

  it('Archive’s key moves only what it can of the row chosen, which stays chosen where the list still has it (#806)', () => {
    mailbox(/^Flagged/)
    fireEvent.click(option('part'))
    act(() => screen.getByRole('listbox').focus())
    const archive = () => fireEvent.keyDown(document.activeElement!, { ctrlKey: true, shiftKey: true, key: 'A', code: 'KeyA' })
    archive()
    const places = () => ['partInbox', 'partSent', 'partArchived'].map(id => threadById(id)!.mailbox)
    expect(places()).toEqual(['archive', 'sent', 'archive'])
    expect(option('part').getAttribute('aria-selected')).toBe('true')
    // Nothing left that it can take: pressed again it is no step, so Undo is still of the first.
    archive()
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    expect(places()).toEqual(['inbox', 'sent', 'archive'])
  })

  it('Delete in the list takes the whole row, and does nothing in the Trash (#806)', () => {
    mailbox(/^Trash/)
    fireEvent.click(option('trash'))
    act(() => screen.getByRole('listbox').focus())
    fireEvent.keyDown(document.activeElement!, { key: 'Delete', code: 'Delete' })
    expect(screen.queryByRole('button', { name: 'Undo' })).toBeNull()
    mailbox(/^Flagged/)
    fireEvent.click(option('part'))
    act(() => screen.getByRole('listbox').focus())
    fireEvent.keyDown(document.activeElement!, { key: 'Delete', code: 'Delete' })
    expect(['partInbox', 'partSent', 'partArchived'].map(id => threadById(id)!.mailbox)).toEqual(['trash', 'trash', 'trash'])
  })

  it('in the Trash, a row’s menu has Archive and Move to Inbox, and no Move to Trash', () => {
    mailbox(/^Trash/)
    fireEvent.contextMenu(option('trash'))
    expect(screen.getAllByRole('menuitem').map(e => e.textContent)).toEqual(expect.arrayContaining([expect.stringMatching(/^Archive/), expect.stringMatching(/^Move to Inbox/)]))
    expect(screen.queryByRole('menuitem', { name: /^Move to Trash/ })).toBeNull()
  })

  it('a row whose newest thread is a sent one still offers Move to Inbox for the archived rest, and moves only that', () => {
    mailbox(/^Flagged/)
    fireEvent.click(option('late'))
    expect(menuBarItem().enabled).toBe(true)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    const items = rowItems('late')
    expect(items).toHaveLength(1)
    fireEvent.click(items[0]!)
    expect(inInbox('lateArchived')).toBe(true)
    expect(threadById('lateSent')!.mailbox).toBe('sent')
  })
})
