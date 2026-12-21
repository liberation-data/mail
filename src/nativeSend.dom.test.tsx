// @vitest-environment happy-dom
import { act, cleanup, render, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import type { HostMenu } from '@liberation-data/desk/react'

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
})
