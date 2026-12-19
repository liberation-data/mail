// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { passKeys } from './mailHtml'
import { allThreads } from './store'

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
