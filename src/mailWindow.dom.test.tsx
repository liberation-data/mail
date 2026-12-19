// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { passKeys } from './mailHtml'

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
