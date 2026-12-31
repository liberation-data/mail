// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { knownPeople, setOwnAddresses, THREADS } from './data'
import type { Thread } from './data'
import { setSavedPeople } from './savedPeople'
import type { ThreadJson } from './source'
import { allThreads, mergeThreads, replaceThreads, threadById } from './store'
import { reachesNothingBehind } from './sheetTesting'

/* Smart mailboxes (#7): searches kept as mailboxes, in the app's own window. */

/** A PopUpButton's open list, wherever it is drawn: not the mail's. */
const listed = () => document.querySelector<HTMLElement>('.desk-popup-list')
const list = () => within(listed()!)
const key = (init: KeyboardEventInit) => fireEvent.keyDown(document.activeElement!, { ctrlKey: true, ...init })
const places = () => screen.getByRole('navigation', { name: 'Mailboxes' })
const place = (name: RegExp) => within(places()).getByRole('button', { name })
const section = () => places().querySelector('[data-section="searches"]')
const named = () => [...(section()?.querySelectorAll('.desk-sidebar-label') ?? [])].map(x => x.textContent)
const field = (name: string) => screen.getByLabelText<HTMLInputElement>(name)
const type = (name: string, value: string) => fireEvent.change(field(name), { target: { value } })
const press = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }))
const titles = () => screen.queryAllByRole('heading', { level: 2 }).map(h => h.textContent)
const menu = (of: RegExp, item: string) => {
  fireEvent.contextMenu(place(of))
  fireEvent.click(screen.getByRole('menuitem', { name: item }))
}
/** Saves the search [words] as a smart mailbox called [name]. */
const keep = async (words: string, name: string) => {
  type('Search mail', words)
  fireEvent.click(await screen.findByRole('button', { name: 'Save as smart mailbox…' }))
  await waitFor(() => expect(field('Search').value).toBe(words))
  type('Name', name)
  press('Save')
  await waitFor(() => expect(named()).toContain(name))
}

describe('smart mailboxes, in the made-up mail', () => {
  beforeEach(async () => {
    render(<App />)
    act(() => desk.focus('mail'))
    await waitFor(() => expect(field('Search mail')).toBeTruthy())
  })
  afterEach(async () => {
    for (const item of [...(section()?.querySelectorAll<HTMLElement>('[data-item]') ?? [])]) {
      fireEvent.contextMenu(item)
      fireEvent.click(screen.getByRole('menuitem', { name: 'Delete' }))
      await waitFor(() => expect(item.isConnected).toBe(false))
    }
    cleanup()
  })

  it('a search saved opens as a mailbox: named, the search field empty, newest first, its unread counted', async () => {
    expect(section()).toBeNull()
    type('Search mail', 'has photos')
    const found = screen.getAllByRole('option').length
    press('Save as smart mailbox…')
    // Named after its words until it is given a name.
    await waitFor(() => expect(field('Name').value).toBe('Has photos'))
    press('Save')
    await waitFor(() => expect(named()).toEqual(['Has photos']))
    expect(place(/^Has photos/).getAttribute('aria-current')).toBe('page')
    expect(field('Search mail').value).toBe('')
    // The button it came from went with the search: the keyboard is on the mailbox made.
    await waitFor(() => expect(document.activeElement).toBe(place(/^Has photos/)))
    expect(titles().some(t => t?.startsWith('Has photos'))).toBe(true)
    expect(screen.queryByText('Top hits')).toBeNull()
    expect(screen.getAllByRole('option').length).toBe(found)
    // Typing searches all mail, and clearing it comes back.
    type('Search mail', 'saturday')
    expect(titles().some(t => t?.startsWith('All mail'))).toBe(true)
    type('Search mail', '')
    expect(titles().some(t => t?.startsWith('Has photos'))).toBe(true)
    fireEvent.click(place(/^Inbox/))
    expect(titles().some(t => t?.startsWith('Inbox'))).toBe(true)
  })

  it('without words or a name nothing is kept, and it says why', async () => {
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^New smart mailbox/ }))
    await waitFor(() => expect(field('Search').value).toBe(''))
    press('Save')
    expect(screen.getByText('Say what belongs in it, as you would in search.')).toBeTruthy()
    expect(screen.getByText('Give it a name.')).toBeTruthy()
    expect(document.activeElement).toBe(field('Search'))
    type('Search', 'unread from tess')
    expect(field('Name').value).toBe('Unread from tess')
    press('Cancel')
    await waitFor(() => expect(section()).toBeNull())
  })

  it('is renamed, moved, deleted, and put back where it was', async () => {
    await keep('has photos', 'Photos')
    await keep('flagged', 'To do')
    await keep('unread', 'New')
    expect(named()).toEqual(['Photos', 'To do', 'New'])
    menu(/^New\b(?! message)/, 'Move up')
    await waitFor(() => expect(named()).toEqual(['Photos', 'New', 'To do']))
    menu(/^Photos/, 'Edit…')
    await waitFor(() => expect(field('Name').value).toBe('Photos'))
    type('Name', 'Pictures')
    press('Save')
    await waitFor(() => expect(named()).toEqual(['Pictures', 'New', 'To do']))
    fireEvent.click(place(/^Pictures/))
    menu(/^Pictures/, 'Delete')
    await waitFor(() => expect(named()).toEqual(['New', 'To do']))
    expect(place(/^Inbox/).getAttribute('aria-current')).toBe('page')
    press('Undo')
    await waitFor(() => expect(named()).toEqual(['Pictures', 'New', 'To do']))
  })

  it('from the keyboard: its menu opens at it and gives the focus back, and one deleted passes it on', async () => {
    await keep('has photos', 'Photos')
    await keep('flagged', 'To do')
    const item = place(/^To do/)
    item.getBoundingClientRect = () => new DOMRect(20, 300, 150, 28)
    item.focus()
    fireEvent.keyDown(item, { key: 'F10', shiftKey: true })
    expect(screen.getByRole('menu', { name: 'Smart mailbox actions' }).style.top).toBe('324px')
    // At the end of the list: shown, and off.
    expect(screen.getByRole('menuitem', { name: 'Move down' }).getAttribute('aria-disabled')).toBe('true')
    fireEvent.keyDown(screen.getByRole('menu', { name: 'Smart mailbox actions' }), { key: 'Escape' })
    expect(document.activeElement).toBe(item)
    // Edited from it, the sheet starts in its first field and gives the focus back.
    menu(/^To do/, 'Edit…')
    await waitFor(() => expect(document.activeElement).toBe(field('Search')))
    press('Cancel')
    await waitFor(() => expect(document.activeElement).toBe(item))
    menu(/^Photos/, 'Delete')
    expect(document.activeElement).toBe(item)
    menu(/^To do/, 'Delete')
    expect(document.activeElement).toBe(place(/^Inbox/))
    await waitFor(() => expect(section()).toBeNull())
  })

  it('while one is made or edited, the menu bar’s are off, so what is typed isn’t kept as another', async () => {
    await keep('has photos', 'Photos')
    menu(/^Photos/, 'Edit…')
    await waitFor(() => expect(field('Name').value).toBe('Photos'))
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    for (const name of ['New smart mailbox…', 'Edit smart mailbox…', 'Delete smart mailbox']) expect(screen.getByRole('menuitem', { name }).getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    press('Cancel')
  })

  it('in its sheet, Ctrl+A and Ctrl+Backspace are the field’s: the message selected stays', async () => {
    await keep('has photos', 'Photos')
    fireEvent.click(screen.getAllByRole('option')[0]!)
    const before = screen.getAllByRole('option').length
    menu(/^Photos/, 'Edit…')
    await waitFor(() => expect(field('Name').value).toBe('Photos'))
    for (const name of ['Search', 'Name']) {
      field(name).focus()
      for (const key of ['a', 'Backspace']) expect(fireEvent.keyDown(field(name), { key, ctrlKey: true })).toBe(true)
    }
    // Nor on its buttons, where it is no field's key.
    const behind = () => [allThreads().map(t => [t.id, t.mailbox, t.flagged, t.unread, t.quiet]), desk.getState().stack]
    await reachesNothingBehind(screen.getByRole('dialog'), behind)
    // Nor in a list or in who it is from, both drawn outside the sheet.
    const was = JSON.stringify(behind())
    const flagAndTrash = () => { for (const init of [{ key: 'l', shiftKey: true }, { key: 'Backspace' }]) key(init) }
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: /^Add to what it finds/ }))
    expect(document.activeElement).toBe(listed())
    flagAndTrash()
    fireEvent.click(list().getByRole('option', { name: 'From someone…' }))
    const from = await screen.findByRole('combobox', { name: 'From' })
    await waitFor(() => expect(document.activeElement).toBe(from))
    flagAndTrash()
    fireEvent.keyDown(from, { key: 'Escape' })
    expect(JSON.stringify(behind())).toBe(was)
    expect(screen.getAllByRole('option')).toHaveLength(before)
    press('Cancel')
  })

  it('leaves the Trash out unless asked for, and says so when it is in', async () => {
    const all = () => screen.getAllByRole('option').length
    await keep('has photos', 'Photos')
    const without = all()
    const binned = screen.getAllByRole('option')[0]!.getAttribute('data-thread')
    fireEvent.click(screen.getAllByRole('option')[0]!)
    act(() => void screen.getByRole('listbox').focus())
    key({ key: 'Backspace' })
    await waitFor(() => expect(all()).toBe(without - 1))
    menu(/^Photos/, 'Edit…')
    const box = await waitFor(() => screen.getByRole<HTMLInputElement>('checkbox', { name: 'Include messages from Trash' }))
    expect(box.checked).toBe(false)
    fireEvent.click(box)
    await waitFor(() => expect(screen.getByText(`${without} conversations`)).toBeTruthy())
    press('Save')
    await waitFor(() => expect(all()).toBe(without))
    expect(document.querySelector(`[data-thread="${binned}"]`)).toBeTruthy()
    expect(screen.getByText('Including Trash')).toBeTruthy()
    press('Undo')
  })

  describe('its rule, a part at a time (#766)', () => {
    const openRule = async (words: string) => {
      type('Search mail', words)
      fireEvent.click(await screen.findByRole('button', { name: 'Save as smart mailbox…' }))
      await waitFor(() => expect(field('Search').value).toBe(words))
    }
    // The sheet's, not those of the search behind it. Its lists are drawn in the page, over the sheet (#774).
    const rule = () => within(screen.getByRole('dialog', { name: 'New smart mailbox' })).getByRole('group', { name: 'What it finds' })
    const part = (name: string | RegExp) => within(rule()).getByRole('button', { name })
    const choose = (button: string | RegExp, option: string) => {
      fireEvent.click(part(button))
      fireEvent.click(list().getByRole('option', { name: option }))
    }
    const options = () => list().getAllByRole('option').map(o => o.textContent?.replace('✓', ''))
    const from = async (typed: string) => {
      const input = await screen.findByRole('combobox', { name: 'From' })
      fireEvent.change(input, { target: { value: typed } })
      return input
    }
    afterEach(() => press('Cancel'))

    it('taken away, changed and added, each in the words, with the name following and the keyboard kept', async () => {
      await openRule('unread photos from tess this week')
      fireEvent.click(part('Remove Unread'))
      expect(field('Search').value).toBe('photos from tess this week')
      expect(field('Name').value).toBe('Photos from tess this week')
      await waitFor(() => expect(document.activeElement).toBe(part('Remove Last 7 days')))
      choose('Date Last 7 days', 'This year')
      expect(field('Search').value).toBe('photos from tess this year')
      expect(document.activeElement).toBe(part('Date This year'))
      choose('Kind of file Has photos', 'Has PDFs')
      expect(field('Search').value).toBe('PDFs from tess this year')
      choose(/^Add to what it finds/, 'Flagged')
      expect(field('Search').value).toBe('flagged PDFs from tess this year')
      expect(within(rule()).getByText('Flagged')).toBeTruthy()
      choose('Date This year', 'October')
      expect(field('Search').value).toBe('flagged PDFs from tess in October')
      expect(screen.getByText('From: Tess Calder, Has PDFs, Flagged, October')).toBeTruthy()
      // The last ×: the keyboard goes to the one before it.
      fireEvent.click(part('Remove October'))
      await waitFor(() => expect(document.activeElement).toBe(part('Remove Flagged')))
    })

    it('what is already so, chosen again, leaves the words as they were typed', async () => {
      await openRule('pictures from last year')
      choose('Kind of file Has photos', 'Has photos')
      choose('Date Last year', 'Last year')
      expect(field('Search').value).toBe('pictures from last year')
    })

    it('who it is already from, chosen again, closes the list and leaves the words as they were typed', async () => {
      await openRule('photos from ada pictures')
      fireEvent.click(part('Remove Has photos'))
      expect(screen.getByRole('alert')).toBeTruthy()
      fireEvent.click(part(/^From: Ada/))
      fireEvent.keyDown(await from('ada'), { key: 'Enter' })
      await waitFor(() => expect(screen.queryByRole('combobox', { name: 'From' })).toBeNull())
      expect(screen.queryByRole('alert')).toBeNull()
      fireEvent.click(part(/^From: Ada/))
      await from('ada')
      fireEvent.click(await screen.findByRole('option', { name: /^Ada Lindqvist/ }))
      await waitFor(() => expect(screen.queryByRole('combobox', { name: 'From' })).toBeNull())
      expect(field('Search').value).toBe('photos from ada pictures')
    })

    it('someone else with the same first name is not who it is from already: said there, and nothing changes', async () => {
      await openRule('photos from ada')
      fireEvent.click(part(/^From: Ada/))
      const input = await from('ada berg')
      fireEvent.keyDown(input, { key: 'Enter' })
      expect(await screen.findByText(/Not someone in your mail/)).toBeTruthy()
      expect(field('Search').value).toBe('photos from ada')
      fireEvent.keyDown(input, { key: 'Escape' })
      if (input.isConnected) fireEvent.keyDown(input, { key: 'Escape' })
    })

    it('with nothing left to add, a part changed keeps the keyboard on it', async () => {
      await openRule('unread flagged photos from tess this week')
      choose('Date Last 7 days', 'This year')
      expect(field('Search').value).toBe('unread flagged photos from tess this year')
      expect(document.activeElement).toBe(part('Date This year'))
    })

    it('Add offers only what isn’t there yet, and a date not in the list is kept in it', async () => {
      await openRule('flagged photos since june')
      fireEvent.click(part(/^Add to what it finds/))
      expect(options()).toEqual(['From someone…', 'Unread'])
      fireEvent.click(part(/^Add to what it finds/))
      fireEvent.click(part('Date Since June'))
      expect(options()[0]).toBe('Since June')
    })

    it('the last one taken away leaves Add, with the keyboard on it', async () => {
      await openRule('photos')
      fireEvent.click(part('Remove Has photos'))
      expect(field('Search').value).toBe('')
      await waitFor(() => expect(document.activeElement).toBe(part(/^Add to what it finds/)))
    })

    it('who it is from, by a name typed; one nobody has is said there, and changes nothing', async () => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      const input = await from('zebediah')
      fireEvent.keyDown(input, { key: 'Enter' })
      expect(await screen.findByText(/Not someone in your mail/)).toBeTruthy()
      expect(field('Search').value).toBe('photos')
      // Not an address a search reads: the words can't say it.
      fireEvent.keyDown(await from('root@localhost'), { key: 'Enter' })
      expect(await screen.findByText(/Couldn’t change this one/)).toBeTruthy()
      fireEvent.keyDown(await from('tess'), { key: 'Enter' })
      await waitFor(() => expect(field('Search').value).toBe('photos from tess'))
      expect(part(/^From: Tess Calder/)).toBeTruthy()
    })

    it('who it is from, by one suggested: their name, which finds them alone', async () => {
      await openRule('photos from tess')
      fireEvent.click(part(/^From: Tess/))
      await from('ada')
      fireEvent.click(await screen.findByRole('option', { name: /^Ada Lindqvist/ }))
      await waitFor(() => expect(field('Search').value).toBe('photos from Ada Lindqvist'))
    })

    it.each(['<ada@example.org>', 'Ada Lindqvist <ada@example.org>', 'mailto:ada@example.org', '“ada@example.org”', '«ada@example.org»', 'mailto:ada@example.org?subject=Hi', 'mailto:ada%40example.org', '\u200bada@example.org\u200f'])('who it is from, by an address pasted as another app copies it: %s', async pasted => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      const input = await from(pasted)
      fireEvent.keyDown(input, { key: 'Enter' })
      await waitFor(() => expect(field('Search').value).toBe('photos from:ada@example.org'))
    })

    it.each(['ada@example.org;', 'ada@example.org, ', 'mailto:ada@example.org;'])('who it is from, by an address pasted with the separator of its list: %s', async pasted => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      // Pasted: a typed separator never reaches the field.
      fireEvent.paste(await from(''), { clipboardData: { getData: () => pasted } })
      await waitFor(() => expect(field('Search').value).toBe('photos from:ada@example.org'))
    })

    it.each(['ada@example.org>', 'ada@example.org:', '\u2066ada@example.org\u2069', 'ad\u200ba@example.org', 'mailto:ada@example.org%0D%0Abcc:eve@example.net'])('what is nearly an address is refused, not searched for as one: %s', async typed => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      fireEvent.keyDown(await from(typed), { key: 'Enter' })
      expect(await screen.findByText(/Couldn’t change this one/)).toBeTruthy()
      expect(field('Search').value).toBe('photos')
    })

    it('one suggested whose address isn’t a valid one: their name says it', async () => {
      const ada = knownPeople().find(p => p.name === 'Ada Lindqvist')!
      const { email } = ada
      Object.assign(ada, { email: 'ada@localhost' })
      try {
        await openRule('photos')
        choose(/^Add to what it finds/, 'From someone…')
        await from('ada')
        fireEvent.click(await screen.findByRole('option', { name: /^Ada Lindqvist/ }))
        await waitFor(() => expect(field('Search').value).toBe('photos from Ada Lindqvist'))
      } finally {
        Object.assign(ada, { email })
      }
    })

    it('two people pasted are refused: it is from one', async () => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      fireEvent.paste(await from(''), { clipboardData: { getData: () => 'Ada <ada@example.org>, Bo <bo@example.net>' } })
      expect(await screen.findByText(/Couldn’t change this one/)).toBeTruthy()
      expect(field('Search').value).toBe('photos')
    })

    it('one the words can’t say is refused in place, until they are edited', async () => {
      await openRule('photos from tess pictures')
      const remove = part('Remove Has photos')
      remove.focus()
      fireEvent.click(remove)
      expect(screen.getByRole('alert').textContent).toBe('Couldn’t change this one. Edit the words above.')
      expect(field('Search').value).toBe('photos from tess pictures')
      expect(document.activeElement).toBe(remove)
      type('Search', 'photos from tess')
      expect(screen.queryByRole('alert')).toBeNull()
      // Said once: not again on typing the same words.
      type('Search', 'photos from tess pictures')
      expect(screen.queryByRole('alert')).toBeNull()
    })

    it('no more is added than the words may have letters', async () => {
      await openRule('photos')
      const words = 'word '.repeat(100).slice(0, field('Search').maxLength)
      type('Search', words)
      choose(/^Add to what it finds/, 'Unread')
      expect(screen.getByRole('alert').textContent).toMatch(/^Couldn’t change this one/)
      expect(field('Search').value).toBe(words)
    })

    it('Escape closes a list, then who it is from, each leaving the sheet and the keyboard where it was; Return doesn’t save', async () => {
      await openRule('photos')
      const add = part(/^Add to what it finds/)
      fireEvent.click(add)
      fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
      expect(listed()).toBeNull()
      expect(field('Search').value).toBe('photos')
      expect(document.activeElement).toBe(add)
      choose(/^Add to what it finds/, 'From someone…')
      const input = await screen.findByRole('combobox', { name: 'From' })
      await waitFor(() => expect(document.activeElement).toBe(input))
      fireEvent.keyDown(input, { key: 'Enter' })
      expect(within(rule()).getByText('From: …')).toBeTruthy()
      fireEvent.keyDown(input, { key: 'Escape' })
      expect(within(rule()).queryByText('From: …')).toBeNull()
      expect(field('Search').value).toBe('photos')
      await waitFor(() => expect(document.activeElement).toBe(part(/^Add to what it finds/)))
      choose(/^Add to what it finds/, 'From someone…')
      await screen.findByRole('combobox', { name: 'From' })
      fireEvent.pointerDown(field('Name'))
      expect(within(rule()).queryByText('From: …')).toBeNull()
    })

    it('the last there is to add takes Add away, with the keyboard on its own ×', async () => {
      await openRule('unread photos from tess this week')
      choose(/^Add to what it finds/, 'Flagged')
      expect(within(rule()).queryByRole('button', { name: /^Add to what it finds/ })).toBeNull()
      await waitFor(() => expect(document.activeElement).toBe(part('Remove Flagged')))
      fireEvent.click(part('Remove From: Tess Calder'))
      choose(/^Add to what it finds/, 'From someone…')
      fireEvent.keyDown(await from('tess'), { key: 'Enter' })
      await waitFor(() => expect(document.activeElement).toBe(part('Remove From: Tess Calder')))
    })

    it('one of two with the same name is said by their address, and your own address is you', async () => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      await from('harbour bank')
      fireEvent.click((await screen.findAllByRole('option', { name: /^Harbour Bank/ }))[0]!)
      await waitFor(() => expect(field('Search').value).toMatch(/^photos from:\S+@harbourbank\S*\.example$/))
      setOwnAddresses(['alex.work@example.com'])
      try {
        fireEvent.click(part(/^From: /))
        fireEvent.keyDown(await from('alex.work@example.com'), { key: 'Enter' })
        await waitFor(() => expect(field('Search').value).toBe('photos from:alex.work@example.com'))
      } finally {
        setOwnAddresses([])
      }
    })

    it('someone in the address books, all their addresses; chosen as the books come, where they were typed before', async () => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      fireEvent.keyDown(await from('mum'), { key: 'Enter' })
      expect(await screen.findByText(/Not someone in your mail/)).toBeTruthy()
      try {
        act(() => setSavedPeople([{ name: 'Mum', also: ['Anna Berg'], addresses: ['anna@example.org', 'lena.vos@example.net'] }]))
        await waitFor(() => expect(field('Search').value).toBe('photos from mum'))
        expect(part(/^From: Mum/)).toBeTruthy()
      } finally {
        act(() => setSavedPeople([]))
      }
    })

    it('one suggested who has other addresses in the address books: their name, for all of them', async () => {
      const ada = knownPeople().find(p => p.name === 'Ada Lindqvist')!.email.toLowerCase()
      try {
        act(() => setSavedPeople([{ name: 'Ada Lindqvist', also: [], addresses: [ada, 'ada@home.example'] }]))
        await openRule('photos')
        choose(/^Add to what it finds/, 'From someone…')
        await from('ada')
        fireEvent.click(await screen.findByRole('option', { name: /^Ada Lindqvist/ }))
        await waitFor(() => expect(field('Search').value).toBe('photos from Ada Lindqvist'))
      } finally {
        act(() => setSavedPeople([]))
      }
    })

    it('someone else being typed as the address books come: the one refused before isn’t chosen', async () => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      fireEvent.keyDown(await from('mum'), { key: 'Enter' })
      expect(await screen.findByText(/Not someone in your mail/)).toBeTruthy()
      const input = await from('ad')
      try {
        act(() => setSavedPeople([{ name: 'Mum', also: [], addresses: ['anna@example.org'] }]))
        expect(field('Search').value).toBe('photos')
        expect(input.isConnected).toBe(true)
        fireEvent.keyDown(input, { key: 'Escape' })
        if (input.isConnected) fireEvent.keyDown(input, { key: 'Escape' })
      } finally {
        act(() => setSavedPeople([]))
      }
    })

    it('its own button pressed closes who it is from, choosing no one half typed', async () => {
      await openRule('photos')
      choose(/^Add to what it finds/, 'From someone…')
      const input = await from('tess')
      await waitFor(() => expect(document.activeElement).toBe(input))
      const button = part(/^From: …/)
      // As a browser does: the press moves the focus unless it is stopped, and the field looks a moment later whether it was left.
      if (fireEvent.mouseDown(button)) act(() => button.focus())
      await act(() => new Promise(done => setTimeout(done, 10)))
      fireEvent.click(button)
      expect(screen.queryByRole('combobox', { name: 'From' })).toBeNull()
      expect(field('Search').value).toBe('photos')
    })
  })

  describe('a search’s own parts (#766)', () => {
    const rule = () => screen.getByRole('group', { name: 'What it finds' })
    const part = (name: string | RegExp) => within(rule()).getByRole('button', { name })
    afterEach(() => type('Search mail', ''))

    it('change the search as they are taken away, changed and added; the last gone, the keyboard is in the search', async () => {
      type('Search mail', 'photos from tess')
      const found = screen.getAllByRole('option').length
      fireEvent.click(part('Remove From: Tess Calder'))
      expect(field('Search mail').value).toBe('photos')
      await waitFor(() => expect(screen.getAllByRole('option').length).toBeGreaterThan(found))
      fireEvent.click(part(/^Add to what it finds/))
      fireEvent.click(list().getByRole('option', { name: 'Unread' }))
      expect(field('Search mail').value).toBe('unread photos')
      fireEvent.click(part('Remove Has photos'))
      fireEvent.click(screen.getByRole('radio', { name: 'Messages' }))
      fireEvent.click(part('Remove Unread'))
      expect(field('Search mail').value).toBe('')
      expect(document.activeElement).toBe(field('Search mail'))
      expect(screen.queryByRole('group', { name: 'What it finds' })).toBeNull()
      // The next search starts on All.
      type('Search mail', 'photos')
      expect(screen.getByRole('radio', { name: 'All', checked: true })).toBeTruthy()
    })

    it('Escape in a list, or in who it is from, closes that and leaves the search', async () => {
      type('Search mail', 'photos from tess')
      const kind = part('Kind of file Has photos')
      fireEvent.click(kind)
      fireEvent.keyDown(listed()!, { key: 'Escape' })
      expect(listed()).toBeNull()
      expect(document.activeElement).toBe(kind)
      fireEvent.click(part(/^From: Tess/))
      fireEvent.keyDown(await screen.findByRole('combobox', { name: 'From' }), { key: 'Escape' })
      await waitFor(() => expect(screen.queryByRole('combobox', { name: 'From' })).toBeNull())
      expect(field('Search mail').value).toBe('photos from tess')
      // Once more, on a chip with nothing open: the search is left, and the chip gone, the keyboard is in the search.
      const again = part('Kind of file Has photos')
      act(() => again.focus())
      fireEvent.keyDown(again, { key: 'Escape' })
      expect(field('Search mail').value).toBe('')
      expect(document.activeElement).toBe(field('Search mail'))
    })

    it('keep the message chosen where it is still found, and the kind chosen above', () => {
      type('Search mail', 'photos from tess')
      fireEvent.click(screen.getByRole('radio', { name: 'Messages' }))
      const row = screen.getAllByRole('option')[0]!
      const id = row.getAttribute('data-thread')
      fireEvent.click(row)
      fireEvent.click(part('Remove Has photos'))
      expect(field('Search mail').value).toBe('from tess')
      expect(screen.getAllByRole('option', { selected: true }).map(r => r.getAttribute('data-thread'))).toEqual([id])
      expect(screen.getByRole('radio', { name: 'Messages', checked: true })).toBeTruthy()
    })

    it('have the photo of the one person it is from, and none for anyone else', () => {
      type('Search mail', 'from lena')
      expect(part(/^From: Lena/).querySelector('img')).toBeTruthy()
      type('Search mail', 'from tess')
      expect(part(/^From: Tess/).querySelector('.avatar')).toBeNull()
    })

    it('in who it is from, Ctrl+Backspace deletes a word there, not the message chosen, and Ctrl+F still goes to the search', async () => {
      type('Search mail', 'photos from tess')
      const row = screen.getAllByRole('option')[0]!
      const id = row.getAttribute('data-thread')!
      fireEvent.click(row)
      fireEvent.click(part(/^From: Tess/))
      const input = await screen.findByRole('combobox', { name: 'From' })
      act(() => input.focus())
      const was = threadById(id)?.mailbox
      key({ key: 'Backspace' })
      expect(threadById(id)?.mailbox).toBe(was)
      key({ key: 'f' })
      expect(document.activeElement).toBe(field('Search mail'))
    })

    it('change who Show mail from this sender put there', async () => {
      type('Search mail', 'from:tess@harbourside.example')
      fireEvent.click(part(/^From: tess@/))
      const input = await screen.findByRole('combobox', { name: 'From' })
      fireEvent.change(input, { target: { value: 'marco' } })
      fireEvent.keyDown(input, { key: 'Enter' })
      await waitFor(() => expect(field('Search mail').value).toBe('from marco'))
      await waitFor(() => expect(screen.queryByRole('combobox', { name: 'From' })).toBeNull())
    })
  })

  it('the File menu edits, moves and deletes the one open, and is off with none', async () => {
    const file = (name: string) => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
      return screen.getByRole('menuitem', { name })
    }
    expect(file('Delete smart mailbox').getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    await keep('has photos', 'Photos')
    await keep('flagged', 'To do')
    fireEvent.click(file('Move smart mailbox up'))
    await waitFor(() => expect(named()).toEqual(['To do', 'Photos']))
    fireEvent.click(file('Move smart mailbox down'))
    await waitFor(() => expect(named()).toEqual(['Photos', 'To do']))
    fireEvent.click(file('Edit smart mailbox…'))
    await waitFor(() => expect(field('Name').value).toBe('To do'))
    press('Cancel')
    fireEvent.click(file('Delete smart mailbox'))
    await waitFor(() => expect(named()).toEqual(['Photos']))
  })
})

describe('a smart mailbox open, and what is behind it', () => {
  const made = (id: string, minute: number, more: Partial<Thread> = {}): Thread => ({
    id, subject: `Receipt ${id}`, mailbox: 'inbox', unread: true, flagged: false,
    messages: [{ id: `${id}:1`, from: 'tess', to: ['me'], at: `2026-12-14T02:${String(minute).padStart(2, '0')}:00.000Z`, body: `A receipt, ${id}.` }],
    ...more,
  })
  const rows = () => screen.queryAllByRole('option').map(o => (o as HTMLElement).dataset.thread)
  const selected = () => screen.queryAllByRole('option', { selected: true }).map(o => (o as HTMLElement).dataset.thread)
  const choose = (id: string) => fireEvent.click(document.getElementById(`row-${id}`)!)
  const show = (which: 'All' | 'Unread') => fireEvent.click(screen.getByRole('radio', { name: which }))
  beforeEach(async () => {
    // Between two that match, one of the Inbox that doesn't.
    replaceThreads([made('z', 59, { unread: false }), made('a', 40), made('n', 35, { subject: 'Lunch', messages: [{ ...made('n', 35).messages[0]!, body: 'At noon?' }] }), made('b', 30), made('c', 20, { mailbox: 'archive' })])
    render(<App />)
    act(() => desk.focus('mail'))
    await keep('receipt', 'Receipts')
  })
  afterEach(async () => {
    if (section()) menu(/^Receipts/, 'Delete')
    await waitFor(() => expect(section()).toBeNull())
    cleanup()
    replaceThreads(THREADS)
  })

  it('is kept while the page lasts, though the window closes', async () => {
    cleanup()
    render(<App />)
    act(() => desk.focus('mail'))
    await act(() => new Promise(r => setTimeout(r, 0)))
    expect(named()).toEqual(['Receipts'])
  })

  it('is left for the place of a message asked for on a person’s page', () => {
    expect(titles().some(t => t?.startsWith('Receipts'))).toBe(true)
    act(() => void desk.open('person', { route: 'tess' }))
    fireEvent.click(screen.getByRole('button', { name: /^Lunch/ }))
    expect(titles().some(t => t?.startsWith('Inbox'))).toBe(true)
    expect(selected()).toEqual(['n'])
  })

  it('a search typed over it and left: what was deleted in the search gives way to the one below it here', () => {
    choose('b')
    type('Search mail', 'from tess')
    expect(selected()).toEqual(['b'])
    act(() => screen.getByRole('listbox').focus())
    fireEvent.keyDown(screen.getByRole('listbox'), { key: 'Backspace' })
    expect(rows()).toEqual(['z', 'a', 'n', 'c'])
    type('Search mail', '')
    expect(rows()).toEqual(['z', 'a', 'c'])
    expect(selected()).toEqual(['c'])
  })

  it('with the Trash too, what is deleted, there or in a search typed over it, stays and stays chosen; Move to Inbox brings it back', async () => {
    menu(/^Receipts/, 'Edit…')
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Include messages from Trash' }))
    press('Save')
    await waitFor(() => expect(screen.getByText('Including Trash')).toBeTruthy())
    // What it finds is the same words: only the Trash was changed.
    await waitFor(() => expect(screen.queryByLabelText('Name')).toBeNull())
    const del = () => {
      act(() => screen.getByRole('listbox').focus())
      fireEvent.keyDown(screen.getByRole('listbox'), { key: 'Backspace' })
    }
    const all = ['z', 'a', 'b', 'c']
    choose('a')
    del()
    expect(threadById('a')?.mailbox).toBe('trash')
    expect(rows()).toEqual(all)
    expect(selected()).toEqual(['a'])
    choose('b')
    type('Search mail', 'from tess')
    // A search typed never shows the Trash.
    expect(rows()).toEqual(['z', 'n', 'b', 'c'])
    del()
    expect(rows()).toEqual(['z', 'n', 'c'])
    type('Search mail', '')
    expect(rows()).toEqual(all)
    expect(selected()).toEqual(['b'])
    fireEvent.contextMenu(document.getElementById('row-a')!)
    expect(screen.queryByRole('menuitem', { name: /^Move to Trash/ })).toBeNull()
    fireEvent.click(screen.getByRole('menuitem', { name: /^Move to Inbox/ }))
    expect(threadById('a')?.mailbox).toBe('inbox')
    expect(rows()).toEqual(all)
  })

  it('Unread keeps what is read there through a search typed over it, and lets go of it once left', () => {
    show('Unread')
    expect(rows()).toEqual(['a', 'b', 'c'])
    choose('a')
    choose('b')
    type('Search mail', 'lunch')
    type('Search mail', '')
    expect(rows()).toEqual(['a', 'b', 'c'])
    fireEvent.click(place(/^Inbox/))
    expect(rows()).toEqual(['n'])
    choose('n')
    fireEvent.click(place(/^Receipts/))
    expect(rows()).toEqual(['c'])
    // So too the Inbox's own: what was read there went as it was left.
    fireEvent.click(place(/^Inbox/))
    expect(rows()).toEqual([])
  })

  it('Unread counts above the list what is left to read, as any mailbox does', () => {
    const count = () => screen.getByRole('heading', { level: 2, name: /^Receipts/ }).querySelector('.list-count')?.textContent
    expect(count()).toBe('4')
    show('Unread')
    choose('a')
    expect(rows()).toEqual(['a', 'b', 'c'])
    expect(count()).toBe('2')
  })

  it('opened over Media, its rows show no files, as over any other place', () => {
    act(() => mergeThreads([made('p', 50, { messages: [{ ...made('p', 50).messages[0]!, attachments: [{ id: 'p:f', name: 'receipt.pdf', kind: 'pdf', size: '1 KB', tags: [] }] }] })]))
    fireEvent.click(place(/^Media/))
    fireEvent.click(place(/^Receipts/))
    expect(rows()).toContain('p')
    expect(document.querySelector('.row-files')).toBeNull()
  })

  it('new mail that matches comes in above what is chosen, which stays', () => {
    choose('a')
    act(() => mergeThreads([made('y', 58)]))
    expect(rows()).toEqual(['z', 'y', 'a', 'b', 'c'])
    expect(selected()).toEqual(['a'])
  })
})

const ADA = 'ada@example.org'
const thread = (n: number, unread = false): ThreadJson => {
  const from = { email: `shop${n}@example.com`, name: `Shop ${n}` }
  const id = `gmail:${ADA}:t:${n}`
  const at = new Date(Date.UTC(2026, 11, 19, 8) - n * 60_000).toISOString()
  return {
    id, subject: `Receipt ${n}`, mailbox: 'archive', quiet: null, unread, flagged: false, hasAttachments: false, messageCount: 1, account: ADA, conversation: id,
    latest: { id: `${id}:m`, from, to: [{ email: ADA, name: null }], at, snippet: 'A receipt' },
    messages: [{ id: `${id}:m`, from, to: [{ email: ADA, name: null }], cc: [], at, snippet: 'A receipt', subject: `Receipt ${n}`, hasAttachments: false }],
  } as ThreadJson
}

describe('smart mailboxes, with the service', () => {
  let kept = { rev: 0, mailboxes: [] as { id: string; name: string; words: string; trash?: boolean }[] }
  let found: ThreadJson[] = []
  let asked: string[] = []
  let events: Record<string, (e: { data: string }) => void> = {}
  let refuse = false
  /** Answers in place of those below, where it gives one. */
  let answer: (method: string, url: string) => Response | Promise<Response> | undefined = () => undefined
  let stop = () => {}
  const start = async () => {
    vi.resetModules()
    const { connectEvents, loadFromService } = await import('./source')
    const app = await import('./app')
    render(<app.App />)
    await act(async () => void (await loadFromService()))
    stop = connectEvents()
    await act(() => new Promise(r => setTimeout(r, 30)))
  }
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    kept = { rev: 3, mailboxes: [{ id: 'r', name: 'Receipts', words: 'receipt' }] }
    found = [thread(2), thread(1, true)]
    asked = []
    events = {}
    refuse = false
    answer = () => undefined
    vi.stubGlobal('EventSource', class { addEventListener(name: string, l: (e: { data: string }) => void) { events[name] = l } close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      const instead = answer(init?.method ?? 'GET', url)
      if (instead) return instead
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: [], next: null, total: 0, totals: {} })
      if (url === '/api/drafts') return Response.json({ drafts: [] })
      if (url === '/api/smart-mailboxes') {
        if (init?.method !== 'PUT') return Response.json(kept)
        const body = JSON.parse(init.body as string) as typeof kept
        if (refuse || body.rev !== kept.rev) return Response.json(kept, { status: 409 })
        kept = { rev: kept.rev + 1, mailboxes: body.mailboxes }
        return Response.json(kept)
      }
      if (url.startsWith('/api/search?')) {
        const those = url.includes('unread=1') ? found.filter(t => t.unread) : found
        return Response.json(url.includes('count=1') ? { query: 'receipt', count: those.length, more: false } : { query: 'receipt', hits: those.map((t, i) => ({ thread: t, score: 9 - i, messageId: t.latest!.id, passage: null, from: null, at: null, files: null })), next: null })
      }
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    stop()
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const hit = (t: ThreadJson) => ({ thread: t, score: 1, messageId: t.latest!.id, passage: null, from: null, at: null, files: null })
  /** The service says mail came or changed: [t], as it then is. */
  const mail = (...ts: ThreadJson[]) => act(() => events['threads']!({ data: JSON.stringify({ kind: 'mail', ids: ts.map(t => t.id) }) }))
  const byId = (ts: ThreadJson[]) => Response.json({ me: ADA, mine: [ADA], threads: ts, next: null, total: 0, totals: {} })
  const rows = () => screen.queryAllByRole('option').map(r => /Receipt \d/.exec(r.textContent ?? '')?.[0])

  it('asks for it newest first, shows the service’s unread count, and opens there the next time', async () => {
    await start()
    await waitFor(() => expect(place(/^Receipts/).textContent).toBe('Receipts1'))
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    expect(asked.some(a => a.startsWith('GET /api/search?q=receipt&') && a.includes('order=newest'))).toBe(true)
    expect(JSON.parse(localStorage.getItem('mail.whereLeft')!)).toMatchObject({ place: 'smart:r' })
    stop()
    cleanup()
    await start()
    await waitFor(() => expect(place(/^Receipts/).getAttribute('aria-current')).toBe('page'))
  })

  const searches = () => asked.filter(a => a.startsWith('GET /api/search?') && !a.includes('count=1') && !a.includes('order=newest'))
  const settle = () => act(() => new Promise(r => setTimeout(r, 300)))

  it('a search whose sender is only known once its mail has come is asked for as its parts then say', async () => {
    await start()
    type('Search mail', 'from shop')
    await waitFor(() => expect(screen.getByRole('button', { name: /^From: Shop/ })).toBeTruthy())
    await settle()
    expect(searches().at(-1)).toContain('from=')
    expect(rows()).toEqual(['Receipt 1', 'Receipt 2'])
    // Asked for once more, not each time.
    expect(searches()).toHaveLength(2)
  })

  it('a search isn’t asked for again as someone is chosen for it, nor as the address books come', async () => {
    answer = (_, url) => (url === '/api/contacts' ? Response.json({ people: [{ name: 'Mum', also: [], addresses: ['anna@example.org'] }] }) : undefined)
    await start()
    type('Search mail', 'receipt')
    await waitFor(() => expect(searches()).toHaveLength(1))
    await settle()
    fireEvent.click(screen.getByRole('button', { name: /^Add to what it finds/ }))
    fireEvent.click(screen.getByRole('option', { name: 'From someone…' }))
    const input = await screen.findByRole('combobox', { name: 'From' })
    await waitFor(() => expect(asked).toContain('GET /api/contacts'))
    await settle()
    expect(searches()).toHaveLength(1)
    fireEvent.change(input, { target: { value: 'mum' } })
    fireEvent.keyDown(input, { key: 'Enter' })
    await waitFor(() => expect(field('Search mail').value).toBe('receipt from mum'))
    await waitFor(() => expect(searches()).toHaveLength(2))
    expect(searches()[1]).toContain('anna@example.org')
  })

  it('a search asked for again, as mail comes from another its sender names, keeps its rows and the one chosen until answered', async () => {
    // Words only the service knows why they match.
    await start()
    type('Search mail', 'zebra from shop')
    await waitFor(() => expect(rows()).toEqual(['Receipt 2', 'Receipt 1']))
    await settle()
    fireEvent.click(screen.getAllByRole('option')[1]!)
    const chosen = () => screen.getAllByRole('option', { selected: true }).map(r => /Receipt \d/.exec(r.textContent!)?.[0])
    expect(chosen()).toEqual(['Receipt 1'])
    const before = searches().length
    let say = () => {}
    const said = new Promise<void>(done => (say = done))
    answer = (_, url) => {
      if (url.startsWith('/api/threads?ids=')) return byId([thread(3)])
      if (url.startsWith('/api/search?') && !url.includes('order=newest')) return said.then(() => Response.json({ query: 'zebra', hits: [thread(3), ...found].map(hit), next: null }))
    }
    mail(thread(3))
    await waitFor(() => expect(searches().length).toBe(before + 1), { timeout: 5000 })
    expect(searches().at(-1)).toContain('shop3@example.com')
    expect(rows()).toEqual(['Receipt 2', 'Receipt 1'])
    expect(chosen()).toEqual(['Receipt 1'])
    say()
    await waitFor(() => expect(rows()).toHaveLength(3))
    expect(chosen()).toEqual(['Receipt 1'])
    // A space typed after them: the same words still.
    type('Search mail', 'zebra from shop ')
    expect(rows()).toHaveLength(3)
    // Other words are another search: none of these rows are its own.
    type('Search mail', 'giraffe from shop')
    expect(rows()).toEqual([])
  })

  it('another smart mailbox, or another kind of result, never shows the rows of the one before while it is asked for', async () => {
    kept.mailboxes.push({ id: 'z', name: 'Zebras', words: 'zebra' })
    await start()
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    await settle()
    fireEvent.click(place(/^Zebras/))
    expect(rows()).toEqual([])
    // Media's answer has no files; back on All, what is here that matches shows at once.
    type('Search mail', 'receipt')
    await waitFor(() => expect(searches()).toHaveLength(1))
    fireEvent.click(screen.getByRole('radio', { name: 'Media' }))
    await waitFor(() => expect(searches()).toHaveLength(2))
    await settle()
    fireEvent.click(screen.getByRole('radio', { name: 'All', checked: false }))
    expect(rows()).toHaveLength(2)
  })

  it('the search cleared with who it is from being chosen, the next asks for no address books', async () => {
    await start()
    type('Search mail', 'receipt')
    fireEvent.click(screen.getByRole('button', { name: /^Add to what it finds/ }))
    fireEvent.click(screen.getByRole('option', { name: 'From someone…' }))
    await screen.findByRole('combobox', { name: 'From' })
    const books = () => asked.filter(a => a === 'GET /api/contacts').length
    // The service has none to give, so each need asks again.
    await waitFor(() => expect(books()).toBeGreaterThan(0))
    type('Search mail', '')
    expect(screen.queryByRole('combobox', { name: 'From' })).toBeNull()
    await settle()
    const before = books()
    type('Search mail', 'lunch')
    await settle()
    expect(books()).toBe(before)
  })

  it('mail that comes and matches appears in it by itself, and is counted', async () => {
    await start()
    await waitFor(() => expect(place(/^Receipts/).textContent).toBe('Receipts1'))
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    found = [thread(0, true), ...found]
    act(() => events['threads']!({ data: JSON.stringify({ kind: 'mail', ids: [thread(0).id] }) }))
    await waitFor(() => expect(rows()).toEqual(['Receipt 0', 'Receipt 1', 'Receipt 2']), { timeout: 5000 })
    await waitFor(() => expect(place(/^Receipts/).textContent).toBe('Receipts2'), { timeout: 5000 })
  })

  it('a change over another window’s is refused, said so, and shows what is kept', async () => {
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    refuse = true
    menu(/^Receipts/, 'Delete')
    await waitFor(() => expect(screen.getByText(/changed in another window/)).toBeTruthy())
    await waitFor(() => expect(named()).toEqual(['Receipts']), { timeout: 4000 })
  })

  it('opens on nothing until the service has answered, so no row found here meanwhile is read unasked', async () => {
    let say = () => {}
    const said = new Promise<void>(done => (say = done))
    // Here already, and matching here, but not to the service.
    const near = { ...thread(5, true), subject: 'Receipt 5', mailbox: 'inbox' } as ThreadJson
    answer = (_, url) => {
      if (url.startsWith('/api/threads?place=inbox')) return Response.json({ me: ADA, mine: [ADA], threads: [near], next: null, total: 1, totals: {} })
      if (url.includes('order=newest')) return said.then(() => Response.json({ query: 'receipt', hits: found.map(hit), next: null }))
    }
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    // Not the Inbox's, which Mail opened on.
    fireEvent.click(place(/^Sent/))
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(asked.some(a => a.includes('order=newest'))).toBe(true))
    expect(screen.queryAllByRole('option', { selected: true })).toHaveLength(0)
    say()
    await waitFor(() => expect(screen.getAllByRole('option', { selected: true }).map(r => /Receipt \d/.exec(r.textContent!)?.[0])).toEqual(['Receipt 1']))
  })

  it('Unread keeps one read there when it is found again, though only the service knows why it matched', async () => {
    kept = { rev: 1, mailboxes: [{ id: 'r', name: 'Shops', words: 'zebra' }] }
    found = [thread(1, true), thread(2, true)]
    await start()
    await waitFor(() => expect(named()).toEqual(['Shops']))
    fireEvent.click(place(/^Shops/))
    fireEvent.click(screen.getByRole('radio', { name: 'Unread' }))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    fireEvent.click(screen.getAllByRole('option')[0]!)
    const before = asked.length
    found = [thread(1), thread(2, true)]
    answer = (_, url) => (url.startsWith('/api/threads?ids=') ? byId([thread(1)]) : undefined)
    mail(thread(1))
    await waitFor(() => expect(asked.slice(before).some(a => a.includes('order=newest'))).toBe(true), { timeout: 5000 })
    await act(() => new Promise(r => setTimeout(r, 30)))
    expect(rows()).toEqual(['Receipt 1', 'Receipt 2'])
  })

  it('New message from one opened over an account’s own mailbox is from no account in particular', async () => {
    const other = 'work@example.org'
    answer = (_, url) => (url === '/api/accounts' ? Response.json({ accounts: [ADA, other].map(email => ({ id: `gmail:${email}`, email, name: null, state: 'signed-in' })), canSignIn: true, signIn: null }) : undefined)
    await start()
    const { desk } = await import('./app')
    const open = vi.spyOn(desk, 'open')
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    const inboxes = within(places()).getAllByRole('button', { name: /^Inbox/ })
    expect(inboxes).toHaveLength(3)
    fireEvent.click(inboxes[2]!)
    press('New message')
    expect(open.mock.lastCall![1]).toMatchObject({ route: 'new:work@example.org' })
    act(() => desk.focus('mail'))
    fireEvent.click(place(/^Receipts/))
    press('New message')
    expect(open.mock.lastCall![1]).toMatchObject({ route: 'new' })
  })

  it('one unflagged leaves a smart mailbox of flagged mail at once', async () => {
    kept = { rev: 1, mailboxes: [{ id: 'r', name: 'To pay', words: 'flagged receipt' }] }
    found = [{ ...thread(1), flagged: true }, { ...thread(2), flagged: true }]
    await start()
    await waitFor(() => expect(named()).toEqual(['To pay']))
    fireEvent.click(place(/^To pay/))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    fireEvent.contextMenu(screen.getAllByRole('option')[0]!)
    fireEvent.click(screen.getByRole('menuitem', { name: /^Unflag/ }))
    expect(rows()).toEqual(['Receipt 2'])
    expect(screen.getAllByRole('option', { selected: true })).toHaveLength(1)
  })

  it('one unflagged in a search typed over it: left, the row that took its place is chosen', async () => {
    kept = { rev: 1, mailboxes: [{ id: 'r', name: 'To pay', words: 'flagged receipt' }] }
    found = [1, 2, 3].map(n => ({ ...thread(n), flagged: true }))
    await start()
    await waitFor(() => expect(named()).toEqual(['To pay']))
    fireEvent.click(place(/^To pay/))
    await waitFor(() => expect(rows()).toHaveLength(3))
    fireEvent.click(screen.getAllByRole('option')[1]!)
    type('Search mail', 'receipt')
    await waitFor(() => expect(screen.getAllByText('About: receipt')).not.toHaveLength(0))
    answer = (_, url) => {
      if (url.startsWith('/api/threads?ids=')) return byId(found.filter(t => url.includes(t.id)))
      if (url !== '/api/threads/change') return undefined
      found = found.map(t => (t.id === thread(2).id ? { ...t, flagged: false } : t))
      return Response.json({ failed: [] })
    }
    const row = screen.getAllByRole('option').find(r => r.textContent?.includes('Receipt 2'))!
    fireEvent.click(row)
    fireEvent.contextMenu(row)
    fireEvent.click(screen.getByRole('menuitem', { name: /^Unflag/ }))
    type('Search mail', '')
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 3']))
    expect(screen.getByRole('option', { selected: true }).textContent).toContain('Receipt 3')
  })

  it('with the Trash too: the service is asked for it, to list and to count, and what it finds there is shown', async () => {
    found = [{ ...thread(1, true), mailbox: 'trash' }, thread(2)]
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    fireEvent.click(place(/^Receipts/))
    // Left out though a service gave it, unless asked for.
    await waitFor(() => expect(rows()).toEqual(['Receipt 2']))
    expect(asked.some(a => a.includes('trash='))).toBe(false)
    menu(/^Receipts/, 'Edit…')
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Include messages from Trash' }))
    press('Save')
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    expect(kept.mailboxes).toEqual([{ id: 'r', name: 'Receipts', words: 'receipt', trash: true }])
    for (const how of ['order=newest', 'unread=1']) await waitFor(() => expect(asked.some(a => a.includes('trash=1') && a.includes(how))).toBe(true))
    // Edited again, it says so, and can be left out again.
    menu(/^Receipts/, 'Edit…')
    const box = await screen.findByRole<HTMLInputElement>('checkbox', { name: 'Include messages from Trash' })
    expect(box.checked).toBe(true)
    fireEvent.click(box)
    press('Save')
    await waitFor(() => expect(rows()).toEqual(['Receipt 2']))
  })

  it('“from” someone is read as them once mail from them has come', async () => {
    kept = { rev: 1, mailboxes: [{ id: 'r', name: 'Shop', words: 'from shop' }] }
    await start()
    await waitFor(() => expect(asked.some(a => a.includes('q=shop&count=1'))).toBe(true))
    fireEvent.click(place(/^Shop/))
    expect(screen.getByText('About: shop')).toBeTruthy()
    const before = asked.length
    answer = (_, url) => (url.startsWith('/api/threads?ids=') ? byId([thread(1, true)]) : undefined)
    mail(thread(1))
    await waitFor(() => expect(screen.getByText('From: Shop 1')).toBeTruthy())
    await waitFor(() => expect(asked.slice(before).some(a => a.includes('count=1') && a.includes('from=shop1@example.com'))).toBe(true))
  })

  it('a count still being made when mail comes is not begun again, but made once more after', async () => {
    kept = { rev: 1, mailboxes: [{ id: 'r', name: 'Receipts', words: 'receipt' }, { id: 's', name: 'Slow', words: 'other' }] }
    let say = () => {}
    const said = new Promise<void>(done => (say = done))
    answer = (_, url) => (url.includes('q=other&count=1') ? said.then(() => Response.json({ query: 'other', count: 4, more: false })) : undefined)
    await start()
    const counted = () => asked.filter(a => a.includes('q=receipt&count=1')).length
    await waitFor(() => expect(asked.some(a => a.includes('q=other&count=1'))).toBe(true))
    expect(counted()).toBe(1)
    mail(thread(1))
    await act(() => new Promise(r => setTimeout(r, 1300)))
    expect(counted()).toBe(1)
    say()
    await waitFor(() => expect(place(/^Slow/).textContent).toBe('Slow4'))
    await waitFor(() => expect(counted()).toBe(2))
  })

  it('left in one, and the service slow to say which there are: what is done meanwhile stands', async () => {
    localStorage.setItem('mail.whereLeft', JSON.stringify({ place: 'smart:r', threads: [] }))
    let say = () => {}
    const said = new Promise<void>(done => (say = done))
    answer = (_, url) => (url === '/api/smart-mailboxes' ? said.then(() => Response.json(kept)) : undefined)
    await start()
    fireEvent.click(screen.getByRole('radio', { name: 'Unread' }))
    say()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    expect(place(/^Inbox/).getAttribute('aria-current')).toBe('page')
  })

  describe('left in one, on a message (#769)', () => {
    const id = (n: number) => `gmail:${ADA}:t:${n}`
    const leftOn = (n: number) => localStorage.setItem('mail.whereLeft', JSON.stringify({ place: 'smart:r', threads: [id(n)] }))
    const left = () => JSON.parse(localStorage.getItem('mail.whereLeft')!) as { place: string; threads: string[] }
    const chosen = () => screen.queryAllByRole('option', { selected: true }).map(o => (o as HTMLElement).dataset.thread)
    const opened = () => asked.filter(a => /\/api\/threads\/|POST|PUT/.test(a))
    /** The search's answer, a page at a time. */
    const pages = (...all: ThreadJson[][]) => (_: string, url: string) => {
      if (!url.startsWith('/api/search?') || url.includes('count=1')) return undefined
      const at = Number(/after=(\d+)/.exec(url)?.[1] ?? 0)
      return Response.json({ query: 'receipt', hits: all[at]!.map((t, i) => ({ thread: t, score: 9 - i, messageId: t.latest!.id, passage: null, from: null, at: null, files: null })), next: at + 1 < all.length ? String(at + 1) : null })
    }

    it('opens with it selected; one left unread stays unread until it is chosen', async () => {
      leftOn(1)
      await start()
      await waitFor(() => expect(chosen()).toEqual([id(1)]))
      const { threadById } = await import('./store')
      await act(() => new Promise(r => setTimeout(r, 50)))
      expect(threadById(id(1))!.unread).toBe(true)
      expect(left()).toEqual({ place: 'smart:r', threads: [id(1)] })
      fireEvent.click(document.getElementById(`row-${id(1)}`)!)
      await waitFor(() => expect(threadById(id(1))!.unread).toBe(false))
    })

    it('remembers the one chosen there, and nothing once it is left for a place', async () => {
      await start()
      fireEvent.click(place(/^Receipts/))
      await waitFor(() => expect(document.getElementById(`row-${id(2)}`)).toBeTruthy())
      fireEvent.click(document.getElementById(`row-${id(2)}`)!)
      await waitFor(() => expect(left()).toEqual({ place: 'smart:r', threads: [id(2)] }))
      fireEvent.click(place(/^Archive/))
      await waitFor(() => expect(left().place).toBe('archive'))
    })

    it('remembers the one chosen there when it is opened over Media too, which itself keeps none', async () => {
      await start()
      fireEvent.click(place(/^Media/))
      fireEvent.click(place(/^Receipts/))
      await waitFor(() => expect(document.getElementById(`row-${id(2)}`)).toBeTruthy())
      fireEvent.click(document.getElementById(`row-${id(2)}`)!)
      await waitFor(() => expect(left()).toEqual({ place: 'smart:r', threads: [id(2)] }))
    })

    it('one on a page further down is looked for there', async () => {
      const many = Array.from({ length: 60 }, (_, i) => thread(i + 10))
      answer = pages(many, [thread(80), thread(81, true)])
      leftOn(81)
      await start()
      await waitFor(() => expect(chosen()).toEqual([id(81)]))
      expect(document.getElementById(`row-${id(10)}`)).toBeTruthy()
    })

    it('one it doesn’t find, or too far down: nothing is selected, and no more is asked for', async () => {
      const many = (from: number) => Array.from({ length: 60 }, (_, i) => thread(from + i))
      answer = pages(many(100), many(200), many(300), many(400), many(500), [thread(7)])
      leftOn(7)
      await start()
      await waitFor(() => expect(asked.filter(a => a.includes('after=3'))).toHaveLength(1))
      await waitFor(() => expect(left()).toEqual({ place: 'smart:r', threads: [] }))
      expect(asked.some(a => a.includes('after=4'))).toBe(false)
      expect(chosen()).toEqual([])
      expect(opened()).toEqual([])
    })

    it('a page that doesn’t come: nothing is selected, and Mail goes on', async () => {
      const many = Array.from({ length: 60 }, (_, i) => thread(i + 10))
      const those = pages(many, [thread(7)])
      answer = (method, url) => (url.includes('after=') ? Response.json({ error: 'no' }, { status: 500 }) : those(method, url))
      vi.spyOn(console, 'warn').mockImplementation(() => {})
      leftOn(7)
      await start()
      await waitFor(() => expect(left()).toEqual({ place: 'smart:r', threads: [] }))
      expect(chosen()).toEqual([])
    })

    it('its search failing: nothing is selected, it says so, and Mail goes on', async () => {
      answer = (_, url) => (url.startsWith('/api/search?') ? Response.json({ error: 'no' }, { status: 500 }) : undefined)
      vi.spyOn(console, 'warn').mockImplementation(() => {})
      leftOn(1)
      await start()
      await waitFor(() => expect(left()).toEqual({ place: 'smart:r', threads: [] }))
      expect(chosen()).toEqual([])
      expect(screen.getByText(/couldn’t search all your mail/)).toBeTruthy()
    })

    it('one whose words ask the service for nothing is not waited for', async () => {
      kept = { rev: 1, mailboxes: [{ id: 'r', name: 'All', words: 'all my mail' }] }
      leftOn(1)
      await start()
      await waitFor(() => expect(left()).toEqual({ place: 'smart:r', threads: [] }))
      expect(asked.some(a => a.includes('order=newest'))).toBe(false)
    })

    it('the list scrolled while a further page is asked for stays where it is', async () => {
      const many = Array.from({ length: 60 }, (_, i) => thread(i + 10))
      const those = pages(many, [thread(7)])
      let say = () => {}
      const said = new Promise<void>(done => (say = done))
      answer = (method, url) => (url.includes('after=') ? said.then(() => those(method, url)!) : those(method, url))
      leftOn(7)
      await start()
      await waitFor(() => expect(asked.some(a => a.includes('after='))).toBe(true))
      fireEvent.scroll(screen.getByRole('listbox', { name: 'Receipts' }))
      say()
      await waitFor(() => expect(document.getElementById(`row-${id(7)}`)).toBeTruthy())
      expect(chosen()).toEqual([])
      expect(left()).toEqual({ place: 'smart:r', threads: [] })
    })

    it('“from” someone, the address books come after its search: asked again, it stays selected and unread', async () => {
      kept = { rev: 1, mailboxes: [{ id: 'r', name: 'Mum', words: 'from mum' }] }
      let say = () => {}
      const said = new Promise<void>(done => (say = done))
      answer = (_, url) => (url === '/api/contacts' ? said.then(() => Response.json({ people: [{ name: 'Mum', also: [], addresses: ['shop1@example.com'] }] })) : undefined)
      leftOn(1)
      await start()
      await waitFor(() => expect(chosen()).toEqual([id(1)]))
      say()
      await waitFor(() => expect(asked.some(a => a.includes('from=shop1@example.com') && a.includes('order=newest'))).toBe(true))
      await act(() => new Promise(r => setTimeout(r, 100)))
      expect(chosen()).toEqual([id(1)])
      const { threadById } = await import('./store')
      expect(threadById(id(1))!.unread).toBe(true)
    })

    it('one in the Trash, where that is asked for too; and again as the window is closed and opened', async () => {
      kept = { rev: 1, mailboxes: [{ id: 'r', name: 'Receipts', words: 'receipt', trash: true }] }
      found = [thread(2), { ...thread(1, true), mailbox: 'trash' }]
      leftOn(1)
      await start()
      await waitFor(() => expect(chosen()).toEqual([id(1)]))
      cleanup()
      const app = await import('./app')
      render(<app.App />)
      await waitFor(() => expect(chosen()).toEqual([id(1)]))
      await act(() => new Promise(r => setTimeout(r, 50)))
      const { threadById } = await import('./store')
      expect(threadById(id(1))!.unread).toBe(true)
      expect(left()).toEqual({ place: 'smart:r', threads: [id(1)] })
    })

    it('deleted since: the Inbox, with nothing selected', async () => {
      kept = { rev: 4, mailboxes: [] }
      leftOn(1)
      await start()
      await waitFor(() => expect(left()).toEqual({ place: 'inbox', threads: [] }))
      expect(chosen()).toEqual([])
    })

    it('another message chosen before its search has answered stands', async () => {
      let say = () => {}
      const said = new Promise<void>(done => (say = done))
      const those = pages([thread(2), thread(1)])
      answer = (method, url) => {
        if (url.startsWith('/api/threads?place=archive')) return byId([thread(2), thread(1)])
        return url.startsWith('/api/search?') && !url.includes('count=1') ? said.then(() => those(method, url)!) : undefined
      }
      leftOn(1)
      await start()
      await waitFor(() => expect(document.getElementById(`row-${id(2)}`)).toBeTruthy())
      expect(chosen()).toEqual([])
      fireEvent.click(document.getElementById(`row-${id(2)}`)!)
      expect(chosen()).toEqual([id(2)])
      say()
      await act(() => new Promise(r => setTimeout(r, 300)))
      expect(chosen()).toEqual([id(2)])
    })
  })

  it('a service still starting is asked for them again', async () => {
    let up = false
    answer = (_, url) => (url === '/api/smart-mailboxes' && !up ? Response.json({ error: 'The Mail service is starting' }, { status: 503 }) : undefined)
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      await start()
      expect(section()).toBeNull()
      up = true
      await act(() => vi.advanceTimersByTimeAsync(5000))
      expect(named()).toEqual(['Receipts'])
    } finally {
      vi.useRealTimers()
    }
  })

  it('an answer from before a change, come after it, doesn’t have the next one refused', async () => {
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    const old = structuredClone(kept)
    let say = () => {}
    const said = new Promise<void>(done => (say = done))
    answer = (method, url) => (method === 'GET' && url === '/api/smart-mailboxes' ? said.then(() => Response.json(old)) : undefined)
    // The window opened again asks for them again.
    cleanup()
    const app = await import('./app')
    render(<app.App />)
    const rename = async (from: RegExp, to: string) => {
      menu(from, 'Edit…')
      await waitFor(() => expect(field('Name')).toBeTruthy())
      type('Name', to)
      press('Save')
      await waitFor(() => expect(screen.queryByLabelText('Name')).toBeNull())
    }
    await rename(/^Receipts/, 'Paid')
    say()
    await act(() => new Promise(r => setTimeout(r, 10)))
    await rename(/^Paid/, 'Bills')
    expect(kept).toMatchObject({ rev: 5, mailboxes: [{ name: 'Bills' }] })
  })

  it('Save pressed again, the first one’s answer lost, makes no second one', async () => {
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^New smart mailbox/ }))
    await waitFor(() => expect(field('Search').value).toBe(''))
    type('Search', 'invoice')
    let lost = false
    const plain = globalThis.fetch
    vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
      const res = await plain(url, init)
      if (init?.method !== 'PUT' || lost) return res
      lost = true
      throw new TypeError('Failed to fetch')
    })
    press('Save')
    await waitFor(() => expect(screen.getByText('Mail couldn’t reach its service.')).toBeTruthy())
    await waitFor(() => expect(named()).toEqual(['Receipts', 'Invoice']))
    press('Save')
    await waitFor(() => expect(screen.queryByLabelText('Name')).toBeNull())
    expect(kept.mailboxes.map(m => m.name)).toEqual(['Receipts', 'Invoice'])
  })

  it('a service that keeps none: nothing of them shows, and it isn’t asked again', async () => {
    answer = (_, url) => (url === '/api/smart-mailboxes' ? Response.json({ error: 'This Mail service keeps no smart mailboxes.' }, { status: 404 }) : undefined)
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      await start()
      await act(() => vi.advanceTimersByTimeAsync(6000))
    } finally {
      vi.useRealTimers()
    }
    expect(asked.filter(a => a === 'GET /api/smart-mailboxes')).toHaveLength(1)
    expect(section()).toBeNull()
    type('Search mail', 'receipt')
    expect(screen.getByRole('button', { name: 'Open in window' })).toBeTruthy()
    expect(screen.queryByRole('button', { name: 'Save as smart mailbox…' })).toBeNull()
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    expect(screen.getByRole('menuitem', { name: /^New smart mailbox/ }).getAttribute('aria-disabled')).toBe('true')
  })

  it('a page on its way as the first is found again, all of it new: the page after that one is asked for instead', async () => {
    let say = () => {}
    const said = new Promise<void>(done => (say = done))
    const page = (next: string | null, ...ts: ThreadJson[]) => Response.json({ query: 'receipt', hits: ts.map(hit), next })
    let fresh = false
    answer = (_, url) => {
      if (url.startsWith('/api/threads?ids=')) return byId([thread(1)])
      if (!url.includes('order=newest')) return undefined
      if (url.includes('after=old')) return said.then(() => page(null, thread(6)))
      if (url.includes('after=new')) return page(null, thread(4))
      return fresh ? page('new', thread(1)) : page('old', thread(5))
    }
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(asked.some(a => a.includes('after=old'))).toBe(true))
    fresh = true
    mail(thread(1))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1']), { timeout: 5000 })
    say()
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 4']))
  })

  it('words that ask for nothing are given no count, as the service finds nothing for them', async () => {
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^New smart mailbox/ }))
    await waitFor(() => expect(field('Search').value).toBe(''))
    type('Search', 'receipt')
    await waitFor(() => expect(screen.getByText('2 conversations')).toBeTruthy())
    type('Search', 'all my mail')
    await act(() => new Promise(r => setTimeout(r, 350)))
    expect(screen.queryByText(/conversations?$/)).toBeNull()
    expect(asked.some(a => a.includes('q=&count=1'))).toBe(false)
  })
})
