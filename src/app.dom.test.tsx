// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'

/* The app menu the page draws (#55): Quit, last, where the desktop app has no menu bar of the system's. */

const native = globalThis as { mailNative?: unknown }
async function appMenu() {
  const { App } = await import('./app')
  render(<App />)
  fireEvent.click(screen.getByRole('menuitem', { name: 'Liberation Mail' }))
  return screen.getAllByRole('menuitem').map(i => i.textContent)
}

describe('Quit in the app menu', () => {
  afterEach(() => {
    cleanup()
    delete native.mailNative
  })

  it('off a Mac it is last, with its key, and quits the desktop app', async () => {
    const quit = vi.fn()
    native.mailNative = { platform: 'linux', quit }
    const items = await appMenu()
    expect(items.some(i => i?.startsWith('Settings'))).toBe(true)
    const item = screen.getByRole('menuitem', { name: /^Quit/ })
    expect(item.textContent).toMatch(/Q$/)
    expect(item.parentElement!.querySelectorAll('[role="menuitem"]').item(item.parentElement!.querySelectorAll('[role="menuitem"]').length - 1)).toBe(item)
    fireEvent.click(item)
    expect(quit).toHaveBeenCalledOnce()
  })

  it('a Mac has it in the system’s menu bar, and a browser tab has none', async () => {
    native.mailNative = { platform: 'darwin', quit: () => {} }
    expect((await appMenu()).some(i => i?.startsWith('Quit'))).toBe(false)
    cleanup()
    delete native.mailNative
    expect((await appMenu()).some(i => i?.startsWith('Quit'))).toBe(false)
  })
})
