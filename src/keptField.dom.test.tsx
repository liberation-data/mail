// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { StrictMode, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* A field in Settings › Accounts typed in and not left as it goes (#318), in the app against a made-up service. */

describe('a field in Settings goes with the focus in it', () => {
  let openAccounts: () => void
  let flush: () => Promise<{ unsaved: string[]; saved: number }>
  let puts: { url: string; body: unknown }[]
  let refuse: boolean
  let slow: Promise<void> | null
  let there: boolean
  let own: string | null
  let one: string | null
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    puts = []
    refuse = false
    slow = null
    there = true
    own = 'Cy'
    one = null
    vi.stubGlobal('mailNative', {
      platform: 'linux',
      accountsChanged: () => {},
      onOpenAccounts: (l: () => void) => ((openAccounts = l), () => {}),
      onFlushDrafts: (save: () => Promise<{ unsaved: string[]; saved: number }>) => ((flush = save), () => {}),
    })
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') {
        puts.push({ url, body: JSON.parse(init.body as string) })
        const refused = refuse
        await slow
        if (!there) return Response.json({ error: 'no such account' }, { status: 404 })
        return refused ? Response.json({ error: 'Mail couldn’t write it.' }, { status: 500 }) : Response.json({ ownRepliesRead: true, name: 'Ada' })
      }
      if (url === '/api/accounts')
        return Response.json({
          accounts: [
            ...(there ? [{ id: 'imap:cy@example.net', email: 'cy@example.net', name: own, state: 'signed-in', provider: 'imap', service: 'other', contacts: null, aliases: [] }] : []),
            { id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'gmail', contacts: null },
          ],
          canSignIn: true,
          signIn: null,
        })
      if (url === '/api/preferences') return Response.json({ ownRepliesRead: true, name: one })
      return new Response('{}', { status: 503 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  const settings = () => document.querySelector<HTMLElement>('[data-desk-window="settings"]')
  const open = async () => {
    const { App } = await import('./app')
    // As main.tsx draws it: effects run twice, in development.
    render(<StrictMode><App /></StrictMode>)
    await act(async () => {})
    act(() => openAccounts())
    await waitFor(() => expect(settings()?.textContent).toContain('cy@example.net'))
    return screen.findByLabelText<HTMLInputElement>('Your name')
  }
  const type = (label: string, value: string) => {
    const field = screen.getByLabelText<HTMLInputElement>(label)
    field.focus()
    fireEvent.change(field, { target: { value } })
  }
  const close = () => act(async () => void fireEvent.click(within(settings()!).getByRole('button', { name: /^Close/ })))
  const gone = () => waitFor(() => expect(settings()).toBeNull())

  it.each([
    ['Your name', 'Ada', '/api/preferences', { name: 'Ada' }],
    ['Name for this account', 'Cy B', '/api/accounts/imap%3Acy%40example.net', { name: 'Cy B' }],
    ['Other addresses', 'shop@example.net', '/api/accounts/imap%3Acy%40example.net', { aliases: ['shop@example.net'] }],
  ])('%s: what was typed is saved, once', async (label, value, url, body) => {
    await open()
    type(label, value)
    expect(puts).toEqual([])
    await close()
    await gone()
    await waitFor(() => expect(puts).toEqual([{ url, body }]))
  })

  it('typed in the moment it shows, before its effects have run (twice, in development): saved as it goes', async () => {
    const { useKeptField } = await import('./keptField')
    const { ToastProvider } = await import('@liberation-data/desk/react')
    const saved: string[] = []
    function Field() {
      const [value, setValue] = useState('')
      const { field, typed } = useKeptField(() => (value === '' ? null : (saved.push(value), Promise.resolve(null))), 'Not saved.')
      return <input aria-label="Field" value={value} onChange={e => (typed(), setValue(e.target.value))} {...field} />
    }
    const box = document.body.appendChild(document.createElement('div'))
    // Drawn as the page draws, not in one go with its effects as act does.
    const environment = globalThis as { IS_REACT_ACT_ENVIRONMENT?: boolean }
    const was = environment.IS_REACT_ACT_ENVIRONMENT
    environment.IS_REACT_ACT_ENVIRONMENT = false
    const root = createRoot(box)
    try {
      const shows = new Promise<void>(done => {
        const seen = new MutationObserver(() => {
          const input = box.querySelector('input')
          if (!input) return
          seen.disconnect()
          Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, 'Ada')
          input.dispatchEvent(new Event('input', { bubbles: true }))
          done()
        })
        seen.observe(box, { childList: true, subtree: true })
      })
      root.render(<StrictMode><ToastProvider><Field /></ToastProvider></StrictMode>)
      await shows
      await waitFor(() => expect(box.querySelector('input')!.value).toBe('Ada'))
      root.unmount()
      await waitFor(() => expect(saved).toEqual(['Ada']))
    } finally {
      root.unmount()
      box.remove()
      environment.IS_REACT_ACT_ENVIRONMENT = was
    }
  })

  it('Your name, opened again while it is being saved, then refused: shows the name kept, and saves nothing as it is left', async () => {
    one = 'Grace'
    await open()
    refuse = true
    let answer = () => {}
    slow = new Promise(done => (answer = done))
    type('Your name', 'Ada')
    await close()
    await gone()
    await waitFor(() => expect(puts).toHaveLength(1))
    act(() => openAccounts())
    const field = await screen.findByLabelText<HTMLInputElement>('Your name')
    expect(field.value).toBe('Ada')
    await act(async () => answer())
    await waitFor(() => expect(field.value).toBe('Grace'))
    fireEvent.blur(field)
    expect(puts).toHaveLength(1)
  })

  it('as it was, or left first: nothing more is saved', async () => {
    await open()
    type('Your name', 'Ada')
    fireEvent.blur(screen.getByLabelText('Your name'))
    await waitFor(() => expect(puts).toHaveLength(1))
    type('Name for this account', 'Cy B')
    type('Name for this account', 'Cy')
    await close()
    await gone()
    expect(puts).toHaveLength(1)
  })

  it('not saved, it is said once Settings has gone: refused, refused after it was left, or no address', async () => {
    await open()
    refuse = true
    type('Your name', 'Ada')
    await close()
    const said = await screen.findByText('Your name wasn’t saved. Mail couldn’t write it. Try again in Settings.')
    expect(said.closest('.desk-toast')?.getAttribute('role')).toBe('alert')

    act(() => openAccounts())
    await screen.findByLabelText('Name for this account')
    let answer = () => {}
    slow = new Promise(done => (answer = done))
    type('Name for this account', 'Cy B')
    fireEvent.blur(screen.getByLabelText('Name for this account'))
    await close()
    await gone()
    answer()
    expect(await screen.findByText('The name for cy@example.net wasn’t saved. Mail couldn’t write it. Try again in Settings.')).toBeTruthy()

    act(() => openAccounts())
    await screen.findByLabelText('Other addresses')
    const before = puts.length
    type('Other addresses', 'shop')
    await close()
    expect(await screen.findByText('The other addresses for cy@example.net weren’t saved. “shop” isn’t an email address. Type whole addresses, with commas between. Try again in Settings.')).toBeTruthy()
    expect(puts).toHaveLength(before)
  })

  it('left by the press that closes Settings and not saved: it is tried again as it goes, and said', async () => {
    await open()
    type('Other addresses', 'shop')
    fireEvent.blur(screen.getByLabelText('Other addresses'))
    refuse = true
    type('Your name', 'Ada')
    fireEvent.blur(screen.getByLabelText('Your name'))
    await screen.findAllByText('Mail couldn’t write it.')
    refuse = false
    await close()
    await gone()
    expect(await screen.findByText('The other addresses for cy@example.net weren’t saved. “shop” isn’t an email address. Type whole addresses, with commas between. Try again in Settings.')).toBeTruthy()
    expect(puts.map(p => p.body)).toEqual([{ name: 'Ada' }, { name: 'Ada' }])
    expect(screen.queryByText(/^Your name wasn’t saved/)).toBeNull()
  })

  it('Mail quitting waits for it too, and the page going sends it', async () => {
    await open()
    let answer = () => {}
    slow = new Promise(done => (answer = done))
    type('Your name', 'Ada')
    let flushed = false
    // Not in act: one that never ends, as this test fails before the answer, would leave React drawing nothing in every test after.
    const done = flush().then(() => (flushed = true))
    await waitFor(() => expect(puts).toHaveLength(1))
    expect(flushed).toBe(false)
    await act(async () => answer())
    await done
    expect(flushed).toBe(true)
    type('Name for this account', 'Cy B')
    act(() => void dispatchEvent(new Event('pagehide')))
    await waitFor(() => expect(puts).toHaveLength(2))
    expect(vi.mocked(fetch).mock.calls.filter(c => c[1]?.method === 'PUT').every(c => c[1]!.keepalive)).toBe(true)
  })

  /** The saves from now on wait for what this gives to be called. */
  const hold = () => {
    let answer = () => {}
    slow = new Promise(done => (answer = done))
    return () => act(async () => answer())
  }

  it('Mail quitting waits for a save already going, its field left or gone', async () => {
    await open()
    const answer = hold()
    type('Your name', 'Ada')
    fireEvent.blur(screen.getByLabelText('Your name'))
    type('Name for this account', 'Cy B')
    await close()
    await gone()
    expect(puts).toHaveLength(2)
    let flushed = false
    const done = flush().then(() => (flushed = true))
    await act(() => new Promise(r => setTimeout(r, 20)))
    expect(flushed).toBe(false)
    await answer()
    await done
    expect(puts).toHaveLength(2)
  })

  it('Mail quitting: a slow save takes nothing from the moment a file on its way is given', async () => {
    await open()
    const { sendFiles } = await import('./sendFiles')
    vi.spyOn(sendFiles, 'coming', 'get').mockReturnValue(true)
    const settled = vi.spyOn(sendFiles, 'settled').mockResolvedValue()
    const answer = hold()
    type('Your name', 'Ada')
    const done = flush()
    await waitFor(() => expect(settled).toHaveBeenCalled())
    await answer()
    expect(await done).toEqual({ unsaved: [], saved: 0 })
  })

  it.each([
    ['Your name', 'Ada', '', { name: null }],
    ['Name for this account', 'Cy B', 'Cy', { name: 'Cy' }],
    ['Other addresses', 'shop@example.net', '', { aliases: [] }],
  ])('%s: put back as it was while another save is going, that is saved too', async (label, value, before, body) => {
    await open()
    const answer = hold()
    type(label, value)
    // Return, then left: one save.
    fireEvent.keyDown(screen.getByLabelText(label), { key: 'Enter' })
    fireEvent.blur(screen.getByLabelText(label))
    expect(puts).toHaveLength(1)
    type(label, before)
    await close()
    await gone()
    // At once, or, for one of the service's settings, once the save going is answered (serviceSetting.ts).
    await answer()
    await waitFor(() => expect(puts.map(p => p.body)).toEqual([expect.anything(), body]))
  })

  it('a save another has since replaced says nothing of how it went', async () => {
    await open()
    const answer = hold()
    refuse = true
    type('Other addresses', 'shop@example.net')
    fireEvent.blur(screen.getByLabelText('Other addresses'))
    type('Name for this account', 'Cy B')
    fireEvent.blur(screen.getByLabelText('Name for this account'))
    refuse = false
    type('Other addresses', 'shop')
    fireEvent.blur(screen.getByLabelText('Other addresses'))
    type('Name for this account', 'Cy C')
    await close()
    await gone()
    await answer()
    expect(puts).toHaveLength(3)
    // Only the last left is said: no address.
    expect(screen.getAllByText(/n’t saved\./).map(e => e.textContent)).toEqual([expect.stringContaining('“shop” isn’t an email address')])
  })

  it('an account signed out of with its fields typed in: nothing is said of them', async () => {
    await open()
    type('Other addresses', 'shop')
    type('Name for this account', 'Cy B')
    there = false
    const { refreshAccounts } = await import('./accounts')
    await act(async () => void (await refreshAccounts()))
    await waitFor(() => expect(screen.queryByLabelText('Other addresses')).toBeNull())
    await act(() => new Promise(r => setTimeout(r, 20)))
    expect(screen.queryByText(/n’t saved\./)?.textContent).toBeUndefined()
  })

  it('“Use a different name” off while the first name typed is being saved: it is cleared after', async () => {
    own = null
    await open()
    const toggle = () => fireEvent.click(screen.getAllByRole('switch', { name: /^Use a different name/ })[0]!)
    toggle()
    const answer = hold()
    type('Name for this account', 'Cy B')
    fireEvent.blur(screen.getByLabelText('Name for this account'))
    toggle()
    await waitFor(() => expect(puts.map(p => p.body)).toEqual([{ name: 'Cy B' }, { name: null }]))
    await answer()
  })

  it.each([
    ['on, then off', null, [{ name: 'Ada' }, { name: null }]],
    ['off, then on', 'Ada', [{ name: null }, { name: 'Ada' }]],
  ])('“Use a different name” %s while the first is being saved: the second is saved too', async (_, before, bodies) => {
    own = before
    one = 'Ada'
    await open()
    const answer = hold()
    const toggle = () => fireEvent.click(screen.getAllByRole('switch', { name: /^Use a different name/ })[0]!)
    toggle()
    toggle()
    await act(async () => {})
    expect(puts.map(p => p.body)).toEqual(bodies)
    await answer()
  })

  it('“Use a different name” on, its name cleared and Settings closed while that is being saved: the clearing is saved too', async () => {
    own = null
    one = 'Ada'
    await open()
    const answer = hold()
    fireEvent.click(screen.getAllByRole('switch', { name: /^Use a different name/ })[0]!)
    type('Name for this account', '')
    await close()
    await gone()
    expect(puts.map(p => p.body)).toEqual([{ name: 'Ada' }, { name: null }])
    await answer()
  })

  it('“Use a different name” off, not saved: it is said, in Settings or once it has gone', async () => {
    await open()
    refuse = true
    const toggle = () => fireEvent.click(screen.getAllByRole('switch', { name: /^Use a different name/ })[0]!)
    toggle()
    expect((await screen.findByText('Mail couldn’t write it.')).getAttribute('role')).toBe('alert')
    const answer = hold()
    toggle()
    toggle()
    await close()
    await gone()
    await answer()
    expect(await screen.findByText('The name for cy@example.net wasn’t saved. Mail couldn’t write it. Try again in Settings.')).toBeTruthy()
  })

  it('a save refused is tried again as the field is left again', async () => {
    await open()
    refuse = true
    type('Your name', 'Ada')
    fireEvent.blur(screen.getByLabelText('Your name'))
    await screen.findAllByText('Mail couldn’t write it.')
    refuse = false
    fireEvent.blur(screen.getByLabelText('Your name'))
    await waitFor(() => expect(puts).toHaveLength(2))
    await waitFor(() => expect(screen.queryByText('Mail couldn’t write it.')).toBeNull())
  })
})
