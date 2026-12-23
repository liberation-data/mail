// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* The keys an app has and a browser tab can't (#78): the desktop app is an app, though Electron says display-mode: browser. */

const native = globalThis as { mailNative?: unknown }
const press = (key: string, more: object = {}) =>
  act(() => void fireEvent.keyDown(document.activeElement ?? document.body, { key, code: `Key${key.toUpperCase()}`, ctrlKey: true, ...more }))
const menu = () => screen.queryAllByRole('menu').length
const composes = () => screen.queryAllByRole('combobox', { name: 'To' }).length

describe('in the desktop app', () => {
  const close = vi.fn()
  const minimize = vi.fn()
  beforeEach(async () => {
    native.mailNative = { platform: 'linux', quit: () => {}, window: { minimize, zoom: () => {}, close, state: () => ({ focused: true, zoomed: false, fullScreen: false }), onState: () => () => {} } }
    vi.resetModules()
    const { App } = await import('./app')
    render(<App />)
  })
  afterEach(() => {
    cleanup()
    close.mockClear()
    delete native.mailNative
  })

  it('Ctrl+N writes a new message, and Ctrl+W closes it, leaving Mail open; with only Mail open, Ctrl+W closes Mail', () => {
    press('n')
    expect(composes()).toBe(1)
    press('w')
    expect(composes()).toBe(0)
    expect(close).not.toHaveBeenCalled()
    press('w')
    expect(close).toHaveBeenCalledOnce()
  })

  it('Ctrl+W held, or Ctrl+N, acts once: it doesn’t go on from the message to Mail', () => {
    press('n')
    press('n', { repeat: true })
    expect(composes()).toBe(1)
    press('w')
    press('w', { repeat: true })
    press('w', { repeat: true })
    expect(composes()).toBe(0)
    expect(close).not.toHaveBeenCalled()
  })

  it('Archive held files one conversation, not the next ones too (#88)', () => {
    const rows = () => screen.getAllByRole('option').length
    fireEvent.click(screen.getAllByRole('option')[0]!)
    const before = rows()
    press('a', { shiftKey: true })
    press('a', { shiftKey: true, repeat: true })
    press('a', { shiftKey: true, repeat: true })
    expect(rows()).toBe(before - 1)
  })

  it('with the message minimized, Mail is in front: Ctrl+W and Ctrl+M are the app’s window’s', () => {
    press('n')
    press('m')
    expect(minimize).not.toHaveBeenCalled()
    press('m')
    expect(minimize).toHaveBeenCalledOnce()
    press('w')
    expect(close).toHaveBeenCalledOnce()
  })

  it('Ctrl+W with a menu open closes the menu, not Mail; File › Close window closes Mail', () => {
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    expect(menu()).toBe(1)
    press('w')
    expect(menu()).toBe(0)
    expect(close).not.toHaveBeenCalled()
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Close window/ }))
    expect(close).toHaveBeenCalledOnce()
  })

  it('Ctrl+M minimizes the window, with Mail in front', () => {
    press('m')
    expect(minimize).toHaveBeenCalledOnce()
  })

  it('the key New message had before still works', () => {
    press('n', { altKey: true })
    expect(composes()).toBe(1)
  })

  it('the menus show them', () => {
    const keys = (menu: string, item: RegExp) => {
      fireEvent.click(screen.getByRole('menuitem', { name: menu }))
      return screen.getByRole('menuitem', { name: item }).textContent
    }
    expect(keys('File', /^New message/)).toMatch(/Ctrl.{0,3}N$/)
    expect(keys('Message', /^Reply(?! all)/)).toMatch(/R$/)
  })
})

it('a browser tab keeps the keys no browser takes', async () => {
  vi.resetModules()
  const { App } = await import('./app')
  render(<App />)
  press('n')
  expect(composes()).toBe(0)
  press('n', { altKey: true })
  expect(composes()).toBe(1)
  cleanup()
})
