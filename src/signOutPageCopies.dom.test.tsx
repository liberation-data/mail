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
    ;(globalThis as { mailNative?: unknown }).mailNative = { signedOut: () => told.push(keys()) }
    try {
      await signOutOfAda()
      await waitFor(() => expect(told).toEqual([['mail.draftCopy:d-00000000000000b1', 'mail.outbox:send-0000000000b1']]))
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

  describe('in the desktop app, which keeps the copies in files of its own (#814)', () => {
    const FOLD = (a: string) => `desk.mail.sidebar.mail.account.${a}`
    /** The app's files, by kind and id. */
    let files: Map<string, { account: string | null; value: string }>
    /** What localStorage held each time the app cleared it. */
    let cleared: string[][]
    /** The accounts (ids, and addresses) whose copies the app was told to delete, each time. */
    let told: string[][]
    /** The accounts signed in to, each time the app was told. */
    let signedIn: string[][]
    let adopts: boolean
    /** Told by the app of a copy it couldn't write. */
    let unkept: ((kind: string, id: string) => void)[]
    const fileKeys = () => [...files.keys()].sort()

    beforeEach(() => {
      files = new Map()
      cleared = []
      told = []
      signedIn = []
      adopts = true
      unkept = []
      localStorage.setItem('mail.newestFirst', '0')
      localStorage.setItem(FOLD(ADA), 'folded')
      localStorage.setItem(FOLD(BOB), 'folded')
      localStorage.setItem('mail.whereLeft', JSON.stringify({ place: 'inbox', threads: [`gmail:${ADA}:t:1`] }))
      ;(globalThis as { mailNative?: unknown }).mailNative = {
        pageCopies: {
          list: (kind: string) => [...files].filter(([k]) => k.startsWith(`${kind}:`)).map(([k, c]) => ({ id: k.slice(kind.length + 1), value: c.value })),
          put: (kind: string, id: string, account: string | null, value: string) => files.set(`${kind}:${id}`, { account, value }),
          remove: (kind: string, id: string) => files.delete(`${kind}:${id}`),
          onUnkept: (listener: (kind: string, id: string) => void) => {
            unkept.push(listener)
            return () => unkept.splice(unkept.indexOf(listener), 1)
          },
          adopt: (list: { kind: string; id: string; account: string | null; value: string }[]) => {
            if (!adopts) return false
            for (const c of list) if (!files.has(`${c.kind}:${c.id}`)) files.set(`${c.kind}:${c.id}`, { account: c.account, value: c.value })
            return true
          },
        },
        clearPageStorage: () => {
          cleared.push(Object.keys(localStorage).sort())
          localStorage.clear()
          return true
        },
        signedOut: (accounts: string[]) => told.push(accounts),
        signedIn: (addresses: string[]) => signedIn.push(addresses),
      }
    })
    afterEach(() => {
      delete (globalThis as { mailNative?: unknown }).mailNative
    })

    it('moves what localStorage kept into the app’s files, each with its account, then has the storage written anew', async () => {
      await import('./drafts')
      await import('./outbox')
      expect(fileKeys()).toEqual(['draft:d-00000000000000a1', 'draft:d-00000000000000b1', 'outbox:send-0000000000a1', 'outbox:send-0000000000b1'])
      expect(files.get('draft:d-00000000000000a1')!.account).toBe(ADA)
      expect(files.get('outbox:send-0000000000b1')!.account).toBe(BOB)
      // Cleared once both had moved their own: here imported one after the other, the first finds the Outbox's still
      // kept only in localStorage, so it isn't cleared then, as Mail stopping before they were written back would lose
      // them. None of the copies moved is written back, the rest is.
      await waitFor(() => expect(cleared).toHaveLength(1))
      expect(cleared[0]).toEqual([FOLD(ADA), FOLD(BOB), 'mail.newestFirst', 'mail.whereLeft'])
      await waitFor(() => expect(Object.keys(localStorage).sort()).toEqual([FOLD(ADA), FOLD(BOB), 'mail.newestFirst', 'mail.whereLeft']))
    })

    it('leaves them in localStorage, and uses them there, when the app can’t keep them', async () => {
      adopts = false
      const { drafts } = await import('./drafts')
      await import('./outbox')
      expect(files.size).toBe(0)
      expect(keys()).toHaveLength(4)
      expect(cleared).toEqual([])
      drafts.change('d-00000000000000b9', () => ({ ...draft('d-00000000000000b9', BOB), open: true }))
      saves = () => Response.json({ error: 'away' }, { status: 503 })
      await drafts.flush('d-00000000000000b9')
      expect(keys()).toContain('mail.draftCopy:d-00000000000000b9')
    })

    it('signing out deletes the account’s files, then has the storage written anew without what named it', async () => {
      await signOutOfAda()
      // Its id, and its address, as no other account has it: drafts' copies name only that.
      await waitFor(() => expect(told).toEqual([[`gmail:${ADA}`, ADA]]))
      expect(fileKeys()).toEqual(['draft:d-00000000000000b1', 'outbox:send-0000000000b1'])
      await waitFor(() => expect(cleared).toHaveLength(2))
      // What it held as it was cleared: the account's fold and where Mail was left removed already, so not written back.
      expect(cleared[1]).toEqual([FOLD(BOB), 'mail.newestFirst'])
      expect(Object.keys(localStorage).sort()).toEqual([FOLD(BOB), 'mail.newestFirst'])
      expect(localStorage.getItem('mail.newestFirst')).toBe('0')
    })

    it('the app is told which accounts are signed in to as that changes, so it keeps copies of one signed in to again', async () => {
      await signOutOfAda()
      await waitFor(() => expect(signedIn.at(-1)).toEqual([BOB, `gmail:${BOB}`]))
      expect(signedIn[0]).toEqual([ADA, BOB, `gmail:${ADA}`, `gmail:${BOB}`])
      const { refreshAccounts } = await import('./accounts')
      const before = signedIn.length
      await refreshAccounts()
      expect(signedIn).toHaveLength(before)
      accounts = [BOB, 'Ada@Example.org']
      await refreshAccounts()
      expect(signedIn.at(-1)).toEqual([ADA, BOB, `gmail:${ADA}`, `gmail:${BOB}`])
    })

    it('tells the app again which accounts are signed in to after a sign-out, as another account of that address stays signed in', async () => {
      // Made-up: an IMAP account of Ada's address, signed out already, and a Microsoft one of it, signed in.
      let listed = [{ id: `imap:${ADA}`, state: 'signed-out' }, { id: `microsoft:${ADA}`, state: 'signed-in' }, { id: `gmail:${BOB}`, state: 'signed-in' }]
      const others = globalThis.fetch
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const url = decodeURIComponent(input)
        if (url === '/api/accounts') return Response.json({ accounts: listed.map(a => ({ ...a, email: a.id.slice(a.id.indexOf(':') + 1), name: null, provider: a.id.slice(0, a.id.indexOf(':')), contacts: null })), canSignIn: true, signIn: null })
        if (init?.method === 'DELETE' && url.startsWith('/api/accounts/')) {
          listed = listed.filter(a => `/api/accounts/${a.id}` !== url)
          return Response.json({ revoked: true })
        }
        return others(input, init)
      }))
      const order: string[] = []
      const native = (globalThis as unknown as { mailNative: Record<string, unknown> }).mailNative
      native.signedOut = (as: string[]) => order.push(`out ${as.join(' ')}`)
      native.signedIn = (as: string[]) => order.push(`in ${as.join(' ')}`)
      const { refreshAccounts, signOut } = await import('./accounts')
      await refreshAccounts()
      expect((await signOut(`imap:${ADA}`)).error).toBe(null)
      // Only the IMAP account's: the Microsoft one has the address too, so copies naming only that stay.
      expect(order.slice(order.indexOf(`out imap:${ADA}`))).toEqual([`out imap:${ADA}`, `in ${ADA} ${BOB} gmail:${BOB} microsoft:${ADA}`])
    })

    it('a message in the Outbox the app couldn’t write isn’t called kept, as Mail tells of one before quitting', async () => {
      const { outbox } = await import('./outbox')
      const { drafts } = await import('./drafts')
      const told: number[] = []
      ;(globalThis as unknown as { mailNative: Record<string, unknown> }).mailNative.outbox = (_count: number, _large: number, notKept: number) => told.push(notKept)
      const { OutboxToasts } = await import('./outboxView')
      const { ToastProvider } = await import('@liberation-data/desk/react')
      render(<ToastProvider><OutboxToasts /></ToastProvider>)
      outbox.add({ message: invitation('send-0000000000b2', BOB).message, route: 'invite', toShown: 'Kai Lund' })
      const safe = () => outbox.isSafe(outbox.items.find(i => i.message.sendId === 'send-0000000000b2')!, id => Boolean(drafts.get(id)))
      expect(safe()).toBe(true)
      expect(told.at(-1)).toBe(0)
      for (const l of [...unkept]) l('outbox', 'send-0000000000b2')
      expect(safe()).toBe(false)
      expect(told.at(-1)).toBe(1)
      // None kept that no longer says how it is.
      expect(fileKeys()).not.toContain('outbox:send-0000000000b2')
      // One of another kind by the same id changes nothing of the Outbox's.
      outbox.add({ message: invitation('send-0000000000b3', BOB).message, route: 'invite', toShown: 'Kai Lund' })
      for (const l of [...unkept]) l('draft', 'send-0000000000b3')
      expect(outbox.isSafe(outbox.items.find(i => i.message.sendId === 'send-0000000000b3')!, () => false)).toBe(true)
    })

    it('keeps what names another account whose address holds the one signed out of', async () => {
      // Made-up neighbours of Ada's address: one ending in it, one beginning with it.
      localStorage.setItem(FOLD('nada@example.org'), 'folded')
      localStorage.setItem(FOLD('ada@example.org.au'), 'folded')
      await signOutOfAda()
      await waitFor(() => expect(cleared).toHaveLength(2))
      expect(Object.keys(localStorage).sort()).toEqual([FOLD('ada@example.org.au'), FOLD(BOB), FOLD('nada@example.org'), 'mail.newestFirst'])
    })

    it('signing out of one of two accounts of one address keeps the other’s draft and Outbox message', async () => {
      // Made-up: an IMAP and a Microsoft account of Ada's address, and Bob's.
      let listed = [`imap:${ADA}`, `microsoft:${ADA}`, `gmail:${BOB}`]
      const others = globalThis.fetch
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const url = decodeURIComponent(input)
        if (url === '/api/accounts') return Response.json({ accounts: listed.map(id => ({ id, email: id.slice(id.indexOf(':') + 1), name: null, state: 'signed-in', provider: id.slice(0, id.indexOf(':')), contacts: null })), canSignIn: true, signIn: null })
        if (init?.method === 'DELETE' && url.startsWith('/api/accounts/')) {
          listed = listed.filter(id => `/api/accounts/${id}` !== url)
          return Response.json({ revoked: true })
        }
        return others(input, init)
      }))
      // A cancellation of an event each account organised: its id names the account.
      const cancelling = (sendId: string, account: string) => ({ message: { to: 'kai@example.org', subject: 'Cancelled: Planning', text: '', html: '', sendId, cancel: { event: `${account}:o:0123456789abcdef0123456789abcdef`, sequence: 0 } }, route: 'invite', toShown: 'Kai Lund', tries: 0 })
      localStorage.setItem('mail.outbox:send-00000000imap', JSON.stringify(cancelling('send-00000000imap', `imap:${ADA}`)))
      localStorage.setItem('mail.outbox:send-000000000msa', JSON.stringify(cancelling('send-000000000msa', `microsoft:${ADA}`)))
      const { drafts } = await import('./drafts')
      await import('./outbox')
      const { refreshAccounts, signOut } = await import('./accounts')
      await refreshAccounts()
      expect((await signOut(`imap:${ADA}`)).error).toBe(null)
      expect(told).toEqual([[`imap:${ADA}`]])
      // The IMAP account's cancellation goes. Ada's draft and new invitation name only the address, which the Microsoft
      // account has too: kept, as whose they are can't be told.
      expect(fileKeys()).toEqual(['draft:d-00000000000000a1', 'draft:d-00000000000000b1', 'outbox:send-0000000000a1', 'outbox:send-0000000000b1', 'outbox:send-000000000msa'])
      expect(files.get('outbox:send-000000000msa')!.account).toBe(`microsoft:${ADA}`)
      // And a draft of the address whose save fails after is kept.
      saves = () => Response.json({ error: 'away' }, { status: 503 })
      drafts.change('d-00000000000000a3', () => ({ ...draft('d-00000000000000a3', ADA), open: true }))
      await drafts.flush('d-00000000000000a3')
      expect(fileKeys()).toContain('draft:d-00000000000000a3')
      // Signed out of the Microsoft one too, nothing of the address stays.
      expect((await signOut(`microsoft:${ADA}`)).error).toBe(null)
      expect(told.at(-1)).toEqual([`microsoft:${ADA}`, ADA])
      expect(fileKeys()).toEqual(['draft:d-00000000000000b1', 'outbox:send-0000000000b1'])
    })

    it('an answer to a question asked before the sign-out, still listing the account, doesn’t tell the app it is signed in to again', async () => {
      // The accounts asked for just before signing out, answered after the sign-out is: they list Ada as signed in.
      const others = globalThis.fetch
      /** Answers held back, while [holding]. */
      const asks: (() => void)[] = []
      let holding = false
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const answer = await others(input, init)
        if (holding && decodeURIComponent(input) === '/api/accounts') await new Promise<void>(r => asks.push(r))
        return answer
      }))
      const { drafts } = await import('./drafts')
      await import('./outbox')
      const { refreshAccounts, signOut } = await import('./accounts')
      await refreshAccounts()
      holding = true
      const stale = refreshAccounts()
      await waitFor(() => expect(asks).toHaveLength(1))
      const going = signOut(`gmail:${ADA}`)
      await waitFor(() => expect(told).toHaveLength(1))
      const after = signedIn.length
      await waitFor(() => expect(asks).toHaveLength(2))
      holding = false
      // The stale answer comes first, then the one asked after the sign-out.
      asks.shift()!()
      await stale
      asks.shift()!()
      await going
      expect(signedIn.at(-1)).toEqual([BOB, `gmail:${BOB}`])
      // The app keeps refusing Ada's copies: never told since that Ada is signed in to.
      expect(signedIn.slice(after).some(s => s.includes(ADA) || s.includes(`gmail:${ADA}`))).toBe(false)
      // And a draft of Ada's whose save fails is still not copied.
      saves = () => Response.json({ error: 'away' }, { status: 503 })
      drafts.change('d-00000000000000a4', () => ({ ...draft('d-00000000000000a4', ADA), open: true }))
      await drafts.flush('d-00000000000000a4')
      expect(fileKeys()).not.toContain('draft:d-00000000000000a4')
    })

    it('a draft of the other account whose save fails after is kept in the app’s files, none of the account signed out of', async () => {
      await signOutOfAda()
      const { drafts } = await import('./drafts')
      saves = () => Response.json({ error: 'away' }, { status: 503 })
      drafts.change('d-00000000000000a2', () => ({ ...draft('d-00000000000000a2', ADA), open: true }))
      await drafts.flush('d-00000000000000a2')
      drafts.change('d-00000000000000b2', () => ({ ...draft('d-00000000000000b2', BOB), open: true }))
      await drafts.flush('d-00000000000000b2')
      expect(fileKeys()).toEqual(['draft:d-00000000000000b1', 'draft:d-00000000000000b2', 'outbox:send-0000000000b1'])
      expect(files.get('draft:d-00000000000000b2')!.account).toBe(BOB)
      expect(keys()).toEqual([])
    })
  })
})
