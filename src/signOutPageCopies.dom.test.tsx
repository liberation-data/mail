// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Draft } from './drafts'
import type { Queued } from './outbox'

/*
 * Signing out erases the account's data from disk, not only from Mail's view: the page's own storage too. The copies it
 * keeps there of drafts and of messages in the Outbox go as the account is signed out of, not at the next start, and
 * none of the account's is kept there again. Against a made-up service.
 */

describe('signing out drops what the page keeps of the account', () => {
  const ADA = 'ada@example.org'
  const BOB = 'bob@example.org'
  let accounts: string[]
  /** What the service says of a draft saved; null: as it does when it takes it. */
  let saves: (() => Response) | null
  const draft = (id: string, account: string): Draft => ({ id, rev: 3, account, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: '', subject: `Plans of ${account}`, html: '<p>Hi</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
  const invitation = (sendId: string, account: string) => ({ message: { to: 'kai@example.org', subject: `Planning with ${account}`, text: '', html: '', sendId, account, event: { summary: 'Planning' } } as unknown as Queued['message'], route: 'invite', toShown: 'Kai Lund', tries: 0 })
  const keys = () => Object.keys(localStorage).filter(k => k.startsWith('mail.draftCopy:') || k.startsWith('mail.outbox:')).sort()

  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    accounts = [ADA, BOB]
    saves = null
    localStorage.setItem('mail.draftCopy:d-00000000000000a1', JSON.stringify(draft('d-00000000000000a1', ADA)))
    localStorage.setItem('mail.draftCopy:d-00000000000000b1', JSON.stringify(draft('d-00000000000000b1', BOB)))
    localStorage.setItem('mail.outbox:send-0000000000a1', JSON.stringify(invitation('send-0000000000a1', ADA)))
    localStorage.setItem('mail.outbox:send-0000000000b1', JSON.stringify(invitation('send-0000000000b1', BOB)))
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      if (url === '/api/accounts') return Response.json({ accounts: accounts.map(a => ({ id: `gmail:${a}`, email: a, name: null, state: 'signed-in', provider: 'gmail', contacts: null })), canSignIn: true, signIn: null })
      if (init?.method === 'DELETE' && url.startsWith('/api/accounts/')) {
        accounts = accounts.filter(a => `/api/accounts/gmail:${a}` !== url)
        return Response.json({ revoked: true })
      }
      if (url.endsWith('/drafts') && init?.method === 'POST') return Response.json({ notCopied: 0 })
      if (url.endsWith('/copies')) return Response.json({ notInSent: 0 })
      if (url.startsWith('/api/drafts/')) return saves ? saves() : Response.json({ ...JSON.parse(init!.body as string), modifiedAt: 1 })
      if (url.startsWith('/api/threads')) return Response.json({ threads: [], next: null, me: accounts[0] ?? null, mine: accounts })
      return Response.json({})
    }))
  })
  afterEach(() => {
    cleanup()
    localStorage.clear()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  /** Signs out of Ada's account in Settings › Accounts, as the app has its drafts and Outbox. */
  const signOutOfAda = async () => {
    await import('./drafts')
    await import('./outbox')
    const { ServiceAccountsSettings } = await import('./accountsView')
    const { ToastProvider } = await import('@liberation-data/desk/react')
    render(<ToastProvider><ServiceAccountsSettings /></ToastProvider>)
    await screen.findAllByRole('button', { name: 'Sign out…' })
    fireEvent.click(screen.getAllByRole('button', { name: 'Sign out…' })[0]!)
    const box = await screen.findByRole('alertdialog', { name: `Sign out of ${ADA}?` })
    fireEvent.click(within(box).getByRole('button', { name: 'Sign out' }))
    await waitFor(() => expect(accounts).toEqual([BOB]))
    await waitFor(() => expect(screen.queryAllByRole('button', { name: 'Sign out…' })).toHaveLength(1))
  }

  it('its copies of drafts and of the Outbox’s messages go at once, the other account’s stay', async () => {
    await signOutOfAda()
    await waitFor(() => expect(keys()).toEqual(['mail.draftCopy:d-00000000000000b1', 'mail.outbox:send-0000000000b1']))
  })

  it('the desktop app is told once they are dropped, to have them written and its cache cleared', async () => {
    const told: string[][] = []
    ;(globalThis as { mailNative?: unknown }).mailNative = { signedOut: (account: string) => told.push([account, ...keys()]) }
    try {
      await signOutOfAda()
      await waitFor(() => expect(told).toEqual([[`gmail:${ADA}`, 'mail.draftCopy:d-00000000000000b1', 'mail.outbox:send-0000000000b1']]))
    } finally {
      delete (globalThis as { mailNative?: unknown }).mailNative
    }
  })

  it('a draft of it whose save fails after is not copied there again, nor a message of it in the Outbox', async () => {
    await signOutOfAda()
    const { drafts } = await import('./drafts')
    const { outbox } = await import('./outbox')
    saves = () => Response.json({ error: 'away' }, { status: 503 })
    drafts.change('d-00000000000000a2', () => ({ ...draft('d-00000000000000a2', ADA), open: true }))
    await drafts.flush('d-00000000000000a2')
    outbox.add({ message: invitation('send-0000000000a2', ADA).message, route: 'invite', toShown: 'Kai Lund' })
    // Bob's are kept as before.
    drafts.change('d-00000000000000b2', () => ({ ...draft('d-00000000000000b2', BOB), open: true }))
    await drafts.flush('d-00000000000000b2')
    await waitFor(() => expect(keys()).toEqual(['mail.draftCopy:d-00000000000000b1', 'mail.draftCopy:d-00000000000000b2', 'mail.outbox:send-0000000000b1']))
  })
})
