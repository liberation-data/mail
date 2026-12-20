// @vitest-environment happy-dom
import { act, cleanup, render } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { HostWindowState } from '@liberation-data/desk'

/* On a Mac the main window's first row is beside the window's own controls, and drags the window (#168). */

const native = globalThis as { mailNative?: unknown }
const menus = { publish: () => {}, onSelect: () => () => {} }

function hostWindow() {
  let state: HostWindowState = { focused: true, zoomed: false, fullScreen: false }
  const listeners = new Set<(s: HostWindowState) => void>()
  return {
    window: { minimize() {}, zoom() {}, close() {}, state: () => state, onState: (l: (s: HostWindowState) => void) => (listeners.add(l), () => void listeners.delete(l)) },
    set: (next: Partial<HostWindowState>) => act(() => ((state = { ...state, ...next }), listeners.forEach(l => l(state)))),
  }
}

async function app(mailNative: unknown) {
  native.mailNative = mailNative
  vi.resetModules()
  const { App } = await import('./app')
  render(<App />)
  return document.querySelector('.desk-stage')!
}

describe('the main window on a Mac', () => {
  afterEach(() => {
    cleanup()
    delete native.mailNative
    document.documentElement.style.removeProperty('--mail-zoom')
  })

  it('shares its first row with the window’s controls, and has it whole in full screen', async () => {
    const host = hostWindow()
    const stage = await app({ platform: 'darwin', menus, window: host.window })
    expect(stage.matches('.mail-stage[data-host-frame]')).toBe(true)
    expect(document.querySelector('.desk-controls')).toBeNull()
    host.set({ fullScreen: true })
    expect(stage.hasAttribute('data-host-frame')).toBe(false)
  })

  it.each([
    ['Linux, where the menu bar is the frame', 'linux', {}],
    ['Windows, with its own title bar', 'win32', {}],
  ])('is as it was on %s', async (_, platform, more) => {
    const stage = await app({ platform, window: hostWindow().window, ...more })
    expect(stage.hasAttribute('data-host-frame')).toBe(false)
  })

  it('is as it was in a browser tab', async () => {
    expect((await app(undefined)).hasAttribute('data-host-frame')).toBe(false)
  })

  it('keeps the controls’ room as the page is zoomed', async () => {
    let zoom = 1
    await app({ platform: 'darwin', menus, window: hostWindow().window, zoom: () => zoom })
    const said = () => document.documentElement.style.getPropertyValue('--mail-zoom')
    expect(said()).toBe('1')
    zoom = 0.8
    act(() => void window.dispatchEvent(new Event('resize')))
    expect(said()).toBe('0.8')
  })
})
