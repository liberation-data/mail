import { act, fireEvent, screen } from '@testing-library/react'
import { expect } from 'vitest'
import { isApplePlatform, parseShortcut } from '@liberation-data/desk'
import { archiveKey, attachKey, BCC_KEY, SEND_KEY, TO_INBOX_KEY } from './ui'

/* For tests: what an open sheet covers can't be reached from it (#770). Desk keeps it so (desk#526); each sheet of Mail's is pressed here. */

/** The menus' items that are the app's own, and so stay on over a sheet. */
const APPS = /^(New message|New invitation|Get new mail|Make text (bigger|smaller)|Default text size)/
/** Keys of a mail window's and Compose's commands, as the menu bar has them (app.tsx). */
const KEYS: readonly KeyboardEventInit[] = [
  'mod+backspace', archiveKey(), TO_INBOX_KEY, 'mod+shift+l', 'mod+shift+m', 'mod+z', 'mod+r', 'mod+shift+r', 'mod+shift+f',
  'mod+shift+u', 'mod+alt+t', 'mod+alt+arrowdown', 'mod+alt+arrowup', SEND_KEY, attachKey(), BCC_KEY, 'alt+w',
].map(text => {
  const { key, mod, ctrl, shift, alt } = parseShortcut(text)
  const apple = isApplePlatform()
  return { key, ctrlKey: ctrl || (mod && !apple), metaKey: mod && apple, shiftKey: shift, altKey: alt }
})

/**
 * Presses, on each of [sheet]'s buttons and with the keyboard nowhere, the keys of what is behind it, and looks at the
 * menu bar: nothing of [behind], what those would change, is changed, and the sheet stays open.
 */
export async function reachesNothingBehind(sheet: HTMLElement, behind: () => unknown) {
  // What was under way as it opened first: an address field still making addresses of what was typed.
  await act(async () => {})
  const before = JSON.stringify(behind())
  const at = document.activeElement as HTMLElement | null
  const buttons = [...sheet.querySelectorAll<HTMLElement>('button:not(:disabled)')]
  expect(buttons.length, 'its buttons').toBeGreaterThan(0)
  for (const target of [...buttons, document.body]) {
    act(() => (target === document.body ? (document.activeElement as HTMLElement | null)?.blur() : target.focus()))
    for (const key of KEYS) fireEvent.keyDown(target, key)
  }
  await act(async () => {})
  expect(sheet.isConnected, 'the sheet is open').toBe(true)
  expect(JSON.stringify(behind()), 'what is behind it').toBe(before)
  for (const name of ['File', 'Edit', 'View', 'Message']) {
    const menu = screen.getByRole('menuitem', { name })
    fireEvent.click(menu)
    const items = screen.getAllByRole('menuitem').filter(i => i.closest('[role="menu"]'))
    expect(items.length, `the ${name} menu’s`).toBeGreaterThan(0)
    const on = items.filter(i => i.getAttribute('aria-disabled') !== 'true').map(i => i.textContent ?? '')
    expect(on.filter(t => !APPS.test(t)), `the ${name} menu’s, on`).toEqual([])
    fireEvent.click(menu)
  }
  act(() => at?.focus())
}
