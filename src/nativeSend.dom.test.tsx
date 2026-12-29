// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { HostMenu } from '@liberation-data/desk/react'
import { tokensOf } from './addressTesting'

/* A Mac's menu bar, the system's (native-menus.cjs): Message › Send is the page's to publish, with its key (#234). */

const native = globalThis as { mailNative?: unknown }

describe('the Mac’s Message menu', () => {
  afterEach(() => {
    cleanup()
    delete native.mailNative
  })

  it('has Send first, with ⇧⌘D, on while a message being written is in front and off elsewhere', async () => {
    let menus: readonly HostMenu[] = []
    native.mailNative = { platform: 'darwin', menus: { publish: (m: readonly HostMenu[]) => void (menus = m), onSelect: () => () => {} } }
    const { App, desk } = await import('./app')
    render(<App />)
    const send = () => menus.find(m => m.label === 'Message')?.items[0]
    let id = ''
    act(() => {
      id = desk.openInstance('compose', { route: 'new' })
      desk.setRoute(id, 'new')
    })
    await waitFor(() => expect(send()).toMatchObject({ label: 'Send', shortcut: 'mod+shift+d', enabled: true }))
    act(() => desk.focus('mail'))
    await waitFor(() => expect(send()).toMatchObject({ label: 'Send', enabled: false }))
    act(() => desk.close(id))
  })

  it.each(['To', 'Cc', 'Bcc'])('chosen there with an address half typed in %s: it is made a token, as typed, before Send reads it (#671)', async label => {
    let menus: readonly HostMenu[] = []
    let select: (id: string) => void = () => {}
    native.mailNative = { platform: 'darwin', menus: { publish: (m: readonly HostMenu[]) => void (menus = m), onSelect: (on: (id: string) => void) => ((select = on), () => {}) } }
    // The app reads its host as it loads: loaded again for this one.
    vi.resetModules()
    const { App, desk } = await import('./app')
    render(<App />)
    const send = () => menus.find(m => m.label === 'Message')?.items[0]
    let id = ''
    act(() => {
      id = desk.openInstance('compose', { route: 'new' })
      desk.setRoute(id, 'new')
    })
    await waitFor(() => expect(send()).toMatchObject({ label: 'Send', enabled: true }))
    if (label === 'Bcc') fireEvent.click(screen.getByRole('button', { name: 'Add Bcc' }))
    const field = screen.getByRole<HTMLInputElement>('combobox', { name: label })
    field.focus()
    fireEvent.change(field, { target: { value: 'tess@example.org' } })
    act(() => select(send()!.id!))
    expect(tokensOf(field)).toEqual(['tess@example.org'])
    expect(field.value).toBe('')
    // Nothing written and no subject: asked, as Send asks; the address was read, not said to be missing.
    await waitFor(() => expect(document.querySelector('[role=dialog]')?.textContent).toContain('no subject'))
    act(() => desk.close(id))
  })
})
