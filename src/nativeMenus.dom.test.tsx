// @vitest-environment happy-dom
import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import type { HostMenu } from '@liberation-data/desk/react'

/* A Mac's menu bar, the system's: what it shows as off has no key there either, so it must follow the keyboard. */

const native = globalThis as { mailNative?: unknown }

describe('the Mac’s menu bar', () => {
  afterEach(() => {
    cleanup()
    delete native.mailNative
  })

  it('is off for a draft written here, and back on once the keyboard leaves it for a message’s page (#96)', async () => {
    let menus: readonly HostMenu[] = []
    native.mailNative = { platform: 'darwin', menus: { publish: (m: readonly HostMenu[]) => void (menus = m), onSelect: () => () => {} } }
    const { App, desk } = await import('./app')
    const { drafts } = await import('./drafts')
    drafts.change('a-0000000000000001', () => ({ id: 'a-0000000000000001', account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: '', cc: '', bcc: '', subject: 'One', html: '', attachments: [], sendId: null, open: false, modifiedAt: 1 }))
    await act(() => drafts.flushAll())
    render(<App />)
    act(() => desk.focus('mail'))
    const archive = () => menus.flatMap(m => m.items).find(i => 'label' in i && i.label === 'Archive')
    act(() => screen.getByRole('button', { name: /^Drafts/ }).click())
    act(() => screen.getAllByRole('option')[0]!.click())
    await waitFor(() => expect(archive()).toMatchObject({ enabled: true }))

    const draft = screen.getByRole('button', { name: 'Open draft' })
    act(() => draft.focus())
    expect(archive()).toMatchObject({ enabled: false })
    // A click in a message's page takes the keyboard with no focusin here.
    act(() => draft.blur())
    await waitFor(() => expect(archive()).toMatchObject({ enabled: true }))
    await act(() => drafts.remove('a-0000000000000001'))
  })
})
