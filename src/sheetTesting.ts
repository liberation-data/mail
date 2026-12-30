import { act, fireEvent, screen } from '@testing-library/react'
import { expect } from 'vitest'

/* For tests: what an open sheet covers can't be reached from it (#770). Desk keeps it so (desk#526); each sheet of Mail's is pressed here. */

/** Those of the menu bar's that open or show something of the app's own, and so stay on over a sheet. */
const APPS = /^(New message|New invitation|Get new mail|Settings|About|Liberation Mail|Undo|Redo|Cut|Copy|Paste|Select all|Hide|Show|Quit|Close|Minimi[sz]e|Zoom|Maximize|Keyboard|Bigger|Smaller|Actual|Enter|Exit)/i
/** Keys of a mail window's and Compose's commands: Trash, Send, Flag, Move to Inbox, read, Archive on each system, reply all, forward, Bcc, attach, Undo, expand. */
const KEYS: readonly KeyboardEventInit[] = [
  { key: 'Backspace', code: 'Backspace' },
  ...['D', 'L', 'J', 'M', 'A', 'E', 'R', 'F', 'B', 'U'].map(k => ({ key: k, code: `Key${k}`, shiftKey: true })),
  ...['e', 'r', 'z'].map(k => ({ key: k, code: `Key${k.toUpperCase()}` })),
]

/**
 * Presses, on each of [sheet]'s buttons and with the keyboard nowhere, the keys of what is behind it, and looks at the
 * Message menu: nothing of [behind], what those would change, is changed, and the sheet stays open.
 */
export async function reachesNothingBehind(sheet: HTMLElement, behind: () => unknown) {
  const before = JSON.stringify(behind())
  const at = document.activeElement as HTMLElement | null
  const buttons = [...sheet.querySelectorAll<HTMLElement>('button:not(:disabled)')]
  expect(buttons.length, 'its buttons').toBeGreaterThan(0)
  for (const target of [...buttons, document.body]) {
    act(() => (target === document.body ? (document.activeElement as HTMLElement | null)?.blur() : target.focus()))
    for (const key of KEYS) fireEvent.keyDown(target, { ctrlKey: true, ...key })
  }
  await act(async () => {})
  expect(sheet.isConnected, 'the sheet is open').toBe(true)
  expect(JSON.stringify(behind()), 'what is behind it').toBe(before)
  const menu = screen.queryByRole('menuitem', { name: 'Message' })
  if (menu) {
    fireEvent.click(menu)
    const on = screen.getAllByRole('menuitem').filter(i => i.closest('[role="menu"]') && i.getAttribute('aria-disabled') !== 'true').map(i => i.textContent ?? '')
    expect(on.filter(t => !APPS.test(t)), 'the Message menu’s, on').toEqual([])
    fireEvent.click(menu)
  }
  act(() => at?.focus())
}
