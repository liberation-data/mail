// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { drafts } from './drafts'
import { passKeys } from './mailHtml'
import { outbox } from './outbox'
import { allThreads } from './store'
import { Commands, CONVERSATION_COMMANDS } from './ui'

/* Search over the list, and New message at the top of the sidebar (#64), in the app's own window. */

const mailbox = (name: RegExp) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name }))
const composing = () => desk.getState().stack.filter(id => id.startsWith('compose'))
/** A key press where the keyboard is; false when the app took it. */
const key = (init: KeyboardEventInit) => fireEvent.keyDown(document.activeElement ?? document.body, { ctrlKey: true, ...init })
const search = () => screen.getByLabelText<HTMLInputElement>('Search mail')

describe('the Mail window', () => {
  beforeEach(async () => {
    render(<App />)
    act(() => desk.focus('mail'))
    await waitFor(() => expect(search()).toBeTruthy())
  })
  afterEach(() => {
    act(() => {
      for (const id of composing()) desk.close(id)
    })
    cleanup()
  })

  it('New message is above the mailboxes, the one such button, in every place', () => {
    const there = () => {
      const button = screen.getByRole('button', { name: 'New message' })
      const places = screen.getByRole('navigation', { name: 'Mailboxes' })
      expect(button.closest('.mail-side')).toBe(places.closest('.mail-side'))
      expect(button.compareDocumentPosition(places) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
      return button
    }
    there()
    for (const place of [/^Drafts/, /^Trash/, /^Media/]) {
      mailbox(place)
      there()
    }
    mailbox(/^Inbox/)
    fireEvent.change(search(), { target: { value: 'saturday' } })
    fireEvent.click(there())
    expect(composing()).toHaveLength(1)
  })

  it('Ctrl+F goes to the search field and selects what is in it, as Ctrl+Alt+F does', () => {
    fireEvent.change(search(), { target: { value: 'saturday' } })
    for (const more of [{}, { altKey: true }]) {
      act(() => search().blur())
      search().setSelectionRange(0, 0)
      expect(key({ key: 'f', code: 'KeyF', ...more })).toBe(false)
      expect(document.activeElement).toBe(search())
      expect([search().selectionStart, search().selectionEnd]).toEqual([0, 8])
    }
  })

  it('in Media, Ctrl+F goes to Media’s own search', () => {
    mailbox(/^Media/)
    key({ key: 'f', code: 'KeyF' })
    expect(document.activeElement).toBe(screen.getByLabelText('Search Media'))
  })

  it('in a search field, Ctrl+A and Ctrl+Backspace are the field’s: the message selected stays', () => {
    const rows = () => screen.getAllByRole('option').length
    fireEvent.click(screen.getAllByRole('option')[0]!)
    const before = rows()
    act(() => search().focus())
    expect(key({ key: 'a', code: 'KeyA' })).toBe(true)
    expect(key({ key: 'Backspace', code: 'Backspace' })).toBe(true)
    expect(rows()).toBe(before)
  })

  it('off a Mac, Ctrl+Shift+A archives; Ctrl+A in the list leaves the conversation alone (#85)', () => {
    const rows = () => screen.getAllByRole('option').length
    fireEvent.click(screen.getAllByRole('option')[0]!)
    const before = rows()
    key({ key: 'a', code: 'KeyA' })
    expect(rows()).toBe(before)
    key({ key: 'A', code: 'KeyA', shiftKey: true })
    expect(rows()).toBe(before - 1)
  })

  describe('a key held (#88)', () => {
    const rows = () => screen.getAllByRole('option').length
    const hold = (init: KeyboardEventInit) => [false, true, true].map(repeat => key({ ...init, repeat }))
    const undo = (repeat = false) => key({ key: 'z', code: 'KeyZ', repeat })
    /** The first conversation chosen, and the list with the keyboard; answers how many rows it has. */
    const chosen = () => {
      fireEvent.click(screen.getAllByRole('option')[0]!)
      act(() => screen.getByRole('listbox').focus())
      return rows()
    }
    const ARCHIVE = { key: 'A', code: 'KeyA', shiftKey: true }

    it.each([
      ['Archive', ARCHIVE],
      ['Move to Trash', { key: 'Backspace', code: 'Backspace' }],
      ['Delete in the list', { key: 'Delete', code: 'Delete', ctrlKey: false }],
      ['Backspace in the list', { key: 'Backspace', code: 'Backspace', ctrlKey: false }],
      ['Shift+Delete in the list', { key: 'Delete', code: 'Delete', ctrlKey: false, shiftKey: true }],
    ])('%s files one conversation for each press', (_, init) => {
      const before = chosen()
      expect(hold(init)).toEqual([false, false, false])
      expect(rows()).toBe(before - 1)
      hold(init)
      expect(rows()).toBe(before - 2)
      undo()
      undo()
      expect(rows()).toBe(before)
    })

    it.each([
      ['Flag', { key: 'L', code: 'KeyL', shiftKey: true }, () => allThreads().filter(t => t.flagged).length],
      ['Mark as read or unread', { key: 'M', code: 'KeyM', shiftKey: true }, () => allThreads().filter(t => t.unread).length],
    ] as const)('%s changes once: it doesn’t go back and forth', (_, init, count) => {
      chosen()
      const before = count()
      key(init)
      expect(Math.abs(count() - before)).toBe(1)
      key({ ...init, repeat: true })
      expect(Math.abs(count() - before)).toBe(1)
      undo()
      expect(count()).toBe(before)
    })

    it('Undo held takes back one step after another', () => {
      const before = chosen()
      key(ARCHIVE)
      key(ARCHIVE)
      expect(rows()).toBe(before - 2)
      undo()
      undo(true)
      expect(rows()).toBe(before)
    })

    it('in a text field, Ctrl+Backspace and Backspace held stay the field’s; Archive held still acts once', () => {
      const before = chosen()
      act(() => search().focus())
      expect(hold({ key: 'Backspace', code: 'Backspace' })).toEqual([true, true, true])
      expect(hold({ key: 'Backspace', code: 'Backspace', ctrlKey: false })).toEqual([true, true, true])
      expect(rows()).toBe(before)
      hold(ARCHIVE)
      expect(rows()).toBe(before - 1)
      act(() => search().blur())
      undo()
    })

    it('held in a message’s page, Archive acts once', () => {
      const before = chosen()
      const page = document.createElement('div')
      passKeys(page as unknown as Document, screen.getByRole('listbox'))
      for (const repeat of [false, true, true]) act(() => void page.dispatchEvent(new KeyboardEvent('keydown', { ...ARCHIVE, ctrlKey: true, bubbles: true, cancelable: true, repeat })))
      expect(rows()).toBe(before - 1)
      undo()
    })
  })

  describe('in Drafts and the Outbox, the Message menu and its keys act on what has the keyboard (#96)', () => {
    const TRASH = { key: 'Backspace', code: 'Backspace' }
    const places = () => allThreads().map(t => [t.id, t.mailbox, t.flagged, t.unread])
    const written = () => screen.queryAllByRole('button', { name: 'Open draft' })
    const selected = () => screen.queryByRole('option', { selected: true })?.id
    /**
     * The Message menu's items that can be chosen, opened by the pointer, which leaves the keyboard where it is. New
     * invitation (#238) acts on nothing selected, so is always there: left out.
     */
    const offered = () => {
      const title = screen.getByRole('menuitem', { name: 'Message' })
      fireEvent.click(title)
      const items = within(screen.getByRole('menu')).getAllByRole('menuitem').filter(i => i.getAttribute('aria-disabled') !== 'true').map(i => i.textContent)
      expect(items[0]).toBe('New invitation')
      const on = items.slice(1)
      fireEvent.click(title)
      return on
    }
    const keep = (id: string, subject: string) =>
      drafts.change(id, () => ({ id, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: '', cc: '', bcc: '', subject, html: '<p>Words</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 }))

    beforeEach(async () => {
      keep('a-0000000000000001', 'One')
      keep('b-0000000000000001', 'Two')
      await act(() => drafts.flushAll())
      fireEvent.click(screen.getAllByRole('option')[0]!)
      mailbox(/^Drafts/)
    })
    afterEach(() => act(() => drafts.items.forEach(d => void drafts.remove(d.id))))

    it('on a draft written here, only Move to Trash can act, and deletes it as its button does, with Undo', async () => {
      // The conversation selected below it, which they acted on.
      const below = selected()
      expect(below).toBeTruthy()
      const before = places()
      act(() => written()[0]!.focus())
      expect(offered()).toEqual([expect.stringMatching(/^Move to Trash/)])
      for (const init of [
        { key: 'A', code: 'KeyA', shiftKey: true },
        { key: 'L', code: 'KeyL', shiftKey: true },
        { key: 'M', code: 'KeyM', shiftKey: true },
        { key: 'R', code: 'KeyR', shiftKey: true },
        { key: 'F', code: 'KeyF', shiftKey: true },
        { key: 'ArrowDown', code: 'ArrowDown', altKey: true },
      ]) key(init)
      expect(places()).toEqual(before)
      expect(composing()).toEqual([])
      expect(selected()).toBe(below)
      expect(written()).toHaveLength(2)

      // Held, it deletes one.
      key(TRASH)
      key({ ...TRASH, repeat: true })
      expect(written()).toHaveLength(1)
      expect(places()).toEqual(before)
      await waitFor(() => expect(document.activeElement).toBe(written()[0]))
      expect(screen.getByText('Draft deleted.')).toBeTruthy()
      fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
      expect(written()).toHaveLength(2)
    })

    it('Ctrl+Z takes back what was done last: the draft deleted, then the conversation archived before it (#114)', async () => {
      const inbox = () => allThreads().filter(t => t.mailbox === 'inbox').length
      mailbox(/^Inbox/)
      const before = inbox()
      fireEvent.click(screen.getAllByRole('option')[0]!)
      key({ key: 'A', code: 'KeyA', shiftKey: true })
      expect(inbox()).toBe(before - 1)
      mailbox(/^Drafts/)
      act(() => written()[0]!.focus())
      key({ key: 'Backspace', code: 'Backspace' })
      expect(written()).toHaveLength(1)
      const undoButton = screen.getAllByRole('button', { name: 'Undo' }).at(-1)!
      key({ key: 'z', code: 'KeyZ' })
      expect(written()).toHaveLength(2)
      expect(inbox()).toBe(before - 1)
      // Its toast goes with it, and a press that was on its way does nothing more.
      expect(screen.queryByText('Draft deleted.')).toBeNull()
      fireEvent.click(undoButton)
      expect(inbox()).toBe(before - 1)
      key({ key: 'z', code: 'KeyZ' })
      expect(inbox()).toBe(before)
      expect(written()).toHaveLength(2)
    })

    it('Ctrl+Z takes the toast of what it takes back with it, whose Undo would take back the step before (#131)', () => {
      const inbox = () => allThreads().filter(t => t.mailbox === 'inbox').length
      mailbox(/^Inbox/)
      const before = inbox()
      for (const _ of [1, 2]) {
        fireEvent.click(screen.getAllByRole('option')[0]!)
        key({ key: 'A', code: 'KeyA', shiftKey: true })
      }
      expect(inbox()).toBe(before - 2)
      expect(screen.getByText('Archived')).toBeTruthy()
      key({ key: 'z', code: 'KeyZ' })
      expect(inbox()).toBe(before - 1)
      expect(screen.queryByText('Archived')).toBeNull()
      key({ key: 'z', code: 'KeyZ' })
      expect(inbox()).toBe(before)
    })

    it('its toast’s Undo takes it back, not what was archived before, and it is then no longer a step for Ctrl+Z', () => {
      const inbox = () => allThreads().filter(t => t.mailbox === 'inbox').length
      mailbox(/^Inbox/)
      const before = inbox()
      fireEvent.click(screen.getAllByRole('option')[0]!)
      key({ key: 'A', code: 'KeyA', shiftKey: true })
      expect(screen.getByText('Archived')).toBeTruthy()
      mailbox(/^Drafts/)
      act(() => written()[0]!.focus())
      key(TRASH)
      // The one Undo offered is the last step's: Archived's would take back the draft instead.
      expect(screen.queryByText('Archived')).toBeNull()
      fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
      expect(written()).toHaveLength(2)
      expect(inbox()).toBe(before - 1)
      key({ key: 'z', code: 'KeyZ' })
      expect(inbox()).toBe(before)
    })

    it('several deleted in a row come back one for each Ctrl+Z, the last first, with Drafts not on screen too', () => {
      const ids = () => drafts.items.map(d => d.id).toSorted()
      const both = ids()
      const last = written()[1]!.closest<HTMLElement>('.draft-row')!.dataset.draft
      act(() => written()[0]!.focus())
      key(TRASH)
      key(TRASH)
      expect(ids()).toEqual([])
      mailbox(/^Inbox/)
      key({ key: 'z', code: 'KeyZ' })
      expect(ids()).toEqual([last])
      key({ key: 'z', code: 'KeyZ' })
      expect(ids()).toEqual(both)
    })

    it('Compose’s Discard is a step too, named in the Edit menu', async () => {
      fireEvent.click(written()[0]!)
      fireEvent.click(await waitFor(() => screen.getByRole('button', { name: 'Discard' })))
      expect(composing()).toEqual([])
      expect(drafts.items).toHaveLength(1)
      fireEvent.click(screen.getByRole('menuitem', { name: 'Edit' }))
      fireEvent.click(screen.getByRole('menuitem', { name: /^Undo Discard draft/ }))
      expect(written()).toHaveLength(2)
    })

    it('pressed again before anything else runs, it deletes the next draft, not the conversation below', () => {
      const before = places()
      act(() => written()[0]!.focus())
      key(TRASH)
      key(TRASH)
      expect(written()).toEqual([])
      expect(places()).toEqual(before)
      expect(document.activeElement).toBe(screen.getByRole('listbox'))
    })

    it('after its right-click menu is closed, or a click beside its words, the keyboard is on that draft', async () => {
      const before = places()
      const [, second] = screen.getAllByRole('listitem').filter(li => li.matches('.draft-row'))
      fireEvent.contextMenu(second!)
      const menu = screen.getByRole('menu', { name: 'Draft' })
      await act(async () => void fireEvent.keyDown(menu, { key: 'Escape' }))
      expect(screen.queryByRole('menu')).toBeNull()
      expect(document.activeElement).toBe(written()[1])
      act(() => screen.getByRole('listbox').focus())
      act(() => second!.focus())
      expect(document.activeElement).toBe(written()[1])
      key(TRASH)
      expect(written()).toHaveLength(1)
      expect(places()).toEqual(before)
    })

    it('never scrolls the drafts as it passes the keyboard on: a scroll shuts the right-click menu, and moves another draft under the pointer', () => {
      const asked: unknown[] = []
      for (const open of written()) {
        const focus = open.focus.bind(open)
        open.focus = options => {
          asked.push(options)
          focus(options)
        }
      }
      fireEvent.contextMenu(written()[0]!)
      fireEvent.click(screen.getByRole('menuitem', { name: 'Delete draft' }))
      expect(written()).toHaveLength(1)
      expect(document.activeElement).toBe(written()[0])
      // As the menu opens, as it gives the keyboard back, and on to the next draft.
      expect(asked).toEqual([{ preventScroll: true }, { preventScroll: true }, { preventScroll: true }])
    })

    it('every command is one a draft answers for the conversation, or one that is the same wherever the keyboard is', () => {
      const anywhere = [Commands.compose, Commands.newInvitation, Commands.attachFiles, Commands.bccField, Commands.send, Commands.getMail, Commands.unreadOnly, Commands.findInMail, Commands.undo, Commands.showMedia, Commands.newSmartMailbox, Commands.editSmartMailbox, Commands.moveSmartMailboxUp, Commands.moveSmartMailboxDown, Commands.deleteSmartMailbox]
      expect([...CONVERSATION_COMMANDS, Commands.trash, ...anywhere].toSorted()).toEqual(Object.values(Commands).toSorted())
    })

    it('with the keyboard in the list below, they act on the conversation selected there', () => {
      act(() => screen.getByRole('listbox').focus())
      const at = selected()!.replace(/^row-/, '')
      expect(offered()).toEqual(expect.arrayContaining([expect.stringMatching(/^Move to Trash/), expect.stringMatching(/^Reply/)]))
      key(TRASH)
      expect(allThreads().find(t => t.id === at)!.mailbox).toBe('trash')
      expect(written()).toHaveLength(2)
      key({ key: 'z', code: 'KeyZ' })
    })

    it('with nothing selected, and in the Outbox, none can act: not on the conversation chosen in the mailbox before', () => {
      const before = places()
      const none = () => {
        expect(selected()).toBeUndefined()
        expect(offered()).toEqual([])
        key(TRASH)
        key({ key: 'A', code: 'KeyA', shiftKey: true })
        expect(places()).toEqual(before)
      }
      // Unread picks nothing, and no draft in the made-up mail is unread.
      fireEvent.click(screen.getByRole('radio', { name: 'Unread' }))
      none()
      fireEvent.click(screen.getByRole('radio', { name: 'All' }))
      mailbox(/^Inbox/)
      fireEvent.click(screen.getAllByRole('option')[0]!)
      act(() => outbox.add({ message: { to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', sendId: 'id-0000000000000001' }, route: 'new', toShown: 'Tess Calder' }))
      mailbox(/^Outbox/)
      none()
      act(() => void outbox.takeBack('id-0000000000000001'))
    })
  })

  it('after a click in an HTML message, whose frame has the keyboard, Mail’s keys still work; Ctrl+A is the page’s', () => {
    // Apart from the app's own document, as a frame's page is: its keys reach the app only when passed on.
    const page = document.createElement('div')
    passKeys(page as unknown as Document, screen.getByRole('listbox'))
    const before = screen.getAllByRole('option').length
    fireEvent.click(screen.getAllByRole('option')[0]!)
    const press = (init: KeyboardEventInit) => {
      const e = new KeyboardEvent('keydown', { ctrlKey: true, bubbles: true, cancelable: true, ...init })
      act(() => void page.dispatchEvent(e))
      return !e.defaultPrevented
    }
    expect(press({ key: 'f', code: 'KeyF' })).toBe(false)
    expect(document.activeElement).toBe(search())
    expect(press({ key: 'a', code: 'KeyA' })).toBe(true)
    expect(press({ key: 'c', code: 'KeyC' })).toBe(true)
    expect(screen.getAllByRole('option')).toHaveLength(before)
  })

  it('while writing in Compose, Ctrl+F is left alone: the keyboard and the words stay', async () => {
    fireEvent.click(screen.getByRole('button', { name: 'New message' }))
    const subject = await waitFor(() => screen.getByLabelText<HTMLInputElement>('Subject'))
    act(() => subject.focus())
    fireEvent.change(subject, { target: { value: 'Saturday' } })
    expect(key({ key: 'f', code: 'KeyF' })).toBe(true)
    expect(document.activeElement).toBe(subject)
    expect(subject.value).toBe('Saturday')
    expect(search().value).toBe('')
  })

  it('the Edit menu shows Find’s one key', () => {
    fireEvent.click(screen.getByRole('menuitem', { name: 'Edit' }))
    expect(screen.getByRole('menuitem', { name: /^Find in mail/ }).textContent).toBe('Find in mail…Ctrl+F')
  })

  it('the results say that all mail was searched, and how many were found', () => {
    fireEvent.change(search(), { target: { value: 'saturday' } })
    expect(screen.getByRole('heading', { name: /^All mail\s*\d+ found$/ })).toBeTruthy()
  })
})
