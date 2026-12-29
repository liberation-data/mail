// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { HostMenu } from '@liberation-data/desk/react'

/*
 * One press, one change, whoever has the key. Desk gives a menu action's key to the page (0.78), where it only showed
 * it: a row's right-click menu shows the keys the Message menu has, and a Mac's own bar answers some itself.
 */

const native = globalThis as { mailNative?: unknown }
const rows = () => screen.getAllByRole('option').length

async function mail(mailNative: unknown, platform: string) {
  vi.spyOn(navigator, 'platform', 'get').mockReturnValue(platform)
  native.mailNative = mailNative
  vi.resetModules()
  const { App, desk } = await import('./app')
  const { allThreads, undo } = await import('./store')
  render(<App />)
  act(() => desk.focus('mail'))
  await waitFor(() => expect(screen.getAllByRole('option').length).toBeGreaterThan(2))
  fireEvent.click(screen.getAllByRole('option')[0]!)
  act(() => screen.getByRole('listbox').focus())
  // How many changes were made, by taking each back: a second on the same conversation, before it is drawn again, shows nowhere else.
  const changes = () => {
    let n = 0
    act(() => {
      while (undo()) n++
    })
    return n
  }
  return { flagged: () => allThreads().filter(t => t.flagged).length, changes }
}

afterEach(() => {
  cleanup()
  delete native.mailNative
  vi.restoreAllMocks()
})

describe('a key pressed with a conversation’s right-click menu open (Linux)', () => {
  const press = (init: KeyboardEventInit) => act(() => void fireEvent.keyDown(document.activeElement!, { ctrlKey: true, ...init }))
  const openMenu = (row = 0) => {
    fireEvent.contextMenu(screen.getAllByRole('option')[row]!)
    expect(screen.getByRole('menuitem', { name: /^Move to Trash/ })).toBeTruthy()
  }

  it.each([
    ['Move to Trash', { key: 'Backspace', code: 'Backspace' }],
    ['Archive', { key: 'A', code: 'KeyA', shiftKey: true }],
  ])('%s files one conversation', async (_, init) => {
    const { changes } = await mail({ platform: 'linux' }, 'Linux x86_64')
    const before = rows()
    openMenu()
    press(init)
    expect(rows()).toBe(before - 1)
    expect(changes()).toBe(1)
  })

  it.each([
    ['Move to Trash', { key: 'Backspace', code: 'Backspace' }],
    ['Archive', { key: 'A', code: 'KeyA', shiftKey: true }],
  ])('%s files the menu’s conversation, not the one selected', async (_, init) => {
    await mail({ platform: 'linux' }, 'Linux x86_64')
    const ids = () => screen.getAllByRole('option').map(o => o.id)
    const before = ids()
    openMenu(2)
    press(init)
    expect(before.filter(id => !ids().includes(id))).toEqual([before[2]])
  })

  it('still the menu’s conversation after a right-click on the menu itself, which leaves it open', async () => {
    await mail({ platform: 'linux' }, 'Linux x86_64')
    const ids = () => screen.getAllByRole('option').map(o => o.id)
    const before = ids()
    openMenu(2)
    fireEvent.contextMenu(screen.getByRole('menuitem', { name: /^Move to Trash/ }))
    press({ key: 'Backspace', code: 'Backspace' })
    expect(before.filter(id => !ids().includes(id))).toEqual([before[2]])
  })

  it('never the selected conversation, when the menu’s leaves the list under it', async () => {
    await mail({ platform: 'linux' }, 'Linux x86_64')
    const { moveTo, threadById } = await import('./store')
    const options = () => screen.getAllByRole('option')
    const before = options().map(o => o.id)
    const gone = options()[2]!.dataset.thread!
    openMenu(2)
    act(() => void moveTo([gone], 'archive'))
    expect(screen.getByRole('menu')).toBeTruthy()
    press({ key: 'Backspace', code: 'Backspace' })
    expect(options().map(o => o.id)).toEqual(before.filter(id => id !== before[2]))
    expect(threadById(gone)?.mailbox).toBe('trash')
  })

  it('a key the menu doesn’t show files nothing', async () => {
    const { changes } = await mail({ platform: 'linux' }, 'Linux x86_64')
    openMenu(2)
    press({ key: 'Delete', code: 'Delete' })
    expect(changes()).toBe(0)
  })

  it('Archive on a conversation already archived leaves the one selected where it is', async () => {
    await mail({ platform: 'linux' }, 'Linux x86_64')
    const { allThreads, moveTo, setFlagged, threadById } = await import('./store')
    const [chosen, archived] = allThreads().filter(t => t.mailbox === 'inbox').map(t => t.id) as [string, string]
    act(() => {
      moveTo([archived], 'archive')
      setFlagged([chosen, archived], true)
    })
    // Flagged shows both.
    fireEvent.click(document.querySelector('[data-item="flagged"]')!)
    const row = (id: string) => screen.getAllByRole('option').findIndex(o => o.dataset.thread === id)
    fireEvent.click(screen.getAllByRole('option')[row(chosen)]!)
    openMenu(row(archived))
    press({ key: 'A', code: 'KeyA', shiftKey: true })
    expect(screen.queryByRole('menu', { name: 'Message actions' })).toBeNull()
    expect(threadById(chosen)?.mailbox).toBe('inbox')
  })

  it('Move to Inbox on a conversation in the Inbox leaves the Quiet one selected in Quiet', async () => {
    await mail({ platform: 'linux' }, 'Linux x86_64')
    const { allThreads, placeOf, setFlagged, threadById } = await import('./store')
    const chosen = allThreads().find(t => placeOf(t) === 'quiet')!.id
    const inbox = allThreads().find(t => placeOf(t) === 'inbox')!.id
    act(() => void setFlagged([chosen, inbox], true))
    // Flagged shows both.
    fireEvent.click(document.querySelector('[data-item="flagged"]')!)
    const row = (id: string) => screen.getAllByRole('option').findIndex(o => o.dataset.thread === id)
    fireEvent.click(screen.getAllByRole('option')[row(chosen)]!)
    openMenu(row(inbox))
    press({ key: 'J', code: 'KeyJ', shiftKey: true })
    expect(placeOf(threadById(chosen)!)).toBe('quiet')
  })

  it('Move to Inbox moves the menu’s Quiet conversation, not the one selected', async () => {
    await mail({ platform: 'linux' }, 'Linux x86_64')
    const { placeOf, threadById } = await import('./store')
    fireEvent.click(document.querySelector('[data-item="quiet"]')!)
    const ids = () => screen.getAllByRole('option').map(o => o.dataset.thread!)
    const [chosen, , other] = ids() as [string, string, string]
    fireEvent.click(screen.getAllByRole('option')[0]!)
    fireEvent.contextMenu(screen.getAllByRole('option')[2]!)
    press({ key: 'J', code: 'KeyJ', shiftKey: true })
    expect(placeOf(threadById(other)!)).toBe('inbox')
    expect(placeOf(threadById(chosen)!)).toBe('quiet')
  })

  it('Flag changes one, once', async () => {
    const { flagged, changes } = await mail({ platform: 'linux' }, 'Linux x86_64')
    const before = flagged()
    openMenu()
    press({ key: 'L', code: 'KeyL', shiftKey: true })
    expect(Math.abs(flagged() - before)).toBe(1)
    expect(changes()).toBe(1)
  })
})

describe('keys with a Mac’s own menu bar', () => {
  async function onMac() {
    let menus: readonly HostMenu[] = []
    let choose: (id: string) => void = () => {}
    const { changes } = await mail({ platform: 'darwin', menus: { publish: (m: readonly HostMenu[]) => void (menus = m), onSelect: (fn: typeof choose) => ((choose = fn), () => {}) } }, 'MacIntel')
    const items = () => menus.flatMap(m => m.items).filter(i => i.type !== 'separator')
    return { items, changes, choose: (label: string) => act(() => choose(items().find(i => i.label === label)!.id!)) }
  }
  /** A press in the page: true when the page left it, so the Mac's bar, which comes after the page, answers it. */
  const left = (init: KeyboardEventInit) => {
    let leaves = false
    act(() => void (leaves = fireEvent.keyDown(document.activeElement!, { metaKey: true, ...init })))
    return leaves
  }

  it('Move to Trash in the list is the list’s, which files one and takes the key from the bar', async () => {
    const { changes } = await onMac()
    const before = rows()
    expect(left({ key: 'Backspace', code: 'Backspace' })).toBe(false)
    expect(rows()).toBe(before - 1)
    expect(changes()).toBe(1)
  })

  it.each([
    ['Move to Trash', { key: 'Backspace', code: 'Backspace' }],
    ['Archive', { key: 'a', code: 'KeyA', ctrlKey: true }],
  ])('%s anywhere else is the bar’s: the page leaves the key, and choosing it files one', async (label, init) => {
    const { choose } = await onMac()
    act(() => (document.activeElement as HTMLElement).blur())
    const before = rows()
    expect(left(init)).toBe(true)
    expect(rows()).toBe(before)
    choose(label)
    expect(rows()).toBe(before - 1)
  })

  it('Move to Inbox is the bar’s too: the page leaves ⇧⌘J, and choosing it moves the Quiet one selected', async () => {
    const { choose } = await onMac()
    const { placeOf, threadById } = await import('./store')
    fireEvent.click(document.querySelector('[data-item="quiet"]')!)
    const chosen = screen.getAllByRole('option')[0]!
    fireEvent.click(chosen)
    act(() => (document.activeElement as HTMLElement).blur())
    expect(left({ key: 'J', code: 'KeyJ', shiftKey: true })).toBe(true)
    expect(placeOf(threadById(chosen.dataset.thread!)!)).toBe('quiet')
    choose('Move to Inbox')
    expect(placeOf(threadById(chosen.dataset.thread!)!)).toBe('inbox')
  })

  it('no item has a key both would answer: an action’s (showOnly) is the page’s, and the bar has it too', async () => {
    const { items } = await onMac()
    expect(items().length).toBeGreaterThan(20)
    // The text size's are the page's alone (below).
    expect(items().filter(i => i.showOnly).map(i => i.label)).toEqual(['Make text bigger', 'Make text smaller', 'Default text size'])
  })

  it('the text size’s keys are taken by the page, at the ends too, so the bar never steps it a second time', async () => {
    await onMac()
    const { textScale } = await import('@liberation-data/desk')
    const seen = Array.from({ length: 5 }, () => (expect(left({ key: '=', code: 'Equal' })).toBe(false), textScale()))
    expect(seen).toEqual([1.1, 1.25, 1.5, 1.5, 1.5])
    expect(left({ key: '0', code: 'Digit0' })).toBe(false)
    expect(textScale()).toBe(1)
    expect(left({ key: '0', code: 'Digit0' })).toBe(false)
  })
})
