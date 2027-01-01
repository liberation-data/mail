// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Compose's From on real mail's path, against a made-up service: an account's aliases, and someone else's addresses (#275). */

const ADA = 'ada@example.org'
const SHOP = 'shop@example.net'
const BOSS = 'boss@example.org'
const THREAD = `gmail:${ADA}:t:1`

describe('From, with aliases', () => {
  let to: { email: string; name: null }[]
  /** Null: they can't be read. */
  let accounts: object[] | null
  let kept: Record<string, unknown>[]
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    to = [{ email: 'bo@example.net', name: null }, { email: 'Shop@Example.net', name: null }]
    accounts = [{ id: `gmail:${ADA}`, email: ADA, name: 'Ada', state: 'signed-in', provider: 'gmail', aliases: ['ada.l@example.net', SHOP], sendsAs: [BOSS] }]
    kept = []
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      if (url === '/api/accounts' && accounts) return Response.json({ accounts, canSignIn: true, signIn: null })
      if (url.endsWith('/bodies')) return Response.json({ messages: [{ id: `gmail:${ADA}:m:1`, text: 'Hi', html: null, remoteImages: false, fetched: true }] })
      if (url.startsWith('/api/threads')) {
        const tess = { email: 'tess@example.com', name: 'Tess' }
        const m = { id: `gmail:${ADA}:m:1`, from: tess, to, cc: [], at: '2026-12-21T08:00:00Z', snippet: 'Hi', subject: 'Order', hasAttachments: false }
        const thread = { id: THREAD, subject: 'Order', mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, latest: m, messages: [m], account: ADA }
        return Response.json({ me: ADA, mine: [ADA, 'ada.l@example.net', SHOP], threads: [thread], next: null, total: 1, totals: { [ADA]: 1 } })
      }
      if (url === '/api/drafts') return Response.json({ drafts: kept })
      if (url.startsWith('/api/drafts/') && init?.method === 'PUT') return Response.json(JSON.parse(init.body as string))
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const compose = async (route: string) => {
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    const { threadById } = await import('./store')
    render(<app.App />)
    await waitFor(() => expect(threadById(THREAD)).toBeTruthy())
    act(() => {
      const id = app.desk.openInstance('compose', { route })
      app.desk.setRoute(id, route)
    })
    await waitFor(() => expect(document.querySelector('form.compose')).toBeTruthy())
    const form = within(document.querySelector<HTMLElement>('form.compose')!)
    return { form, outbox, from: () => form.getByRole('button', { name: /^From/ }) }
  }
  /** Types in the body, as a browser does, then sends. */
  const send = async () => {
    const form = document.querySelector<HTMLElement>('form.compose')!
    await act(async () => {
      form.querySelector('.ProseMirror p')!.textContent = 'Thanks'
      await new Promise(r => setTimeout(r, 50))
    })
    fireEvent.click(within(form).getByRole('button', { name: 'Send' }))
  }
  const options = () => [...document.querySelectorAll('.desk-popup-list [role=option]')].map(o => o.textContent!.replace('✓', ''))

  it('a reply starts from the alias its message was sent to, and sends from it', async () => {
    const { outbox, from } = await compose(`reply:${THREAD}`)
    await waitFor(() => expect(from().textContent).toContain(SHOP))
    fireEvent.click(from())
    expect(options()).toEqual([`Ada <${ADA}>`, 'Ada <ada.l@example.net>', `Ada <${SHOP}>`, `${BOSS}Someone else’s address. ${ADA} can send as it.`])
    fireEvent.click(from())
    await send()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ account: ADA, fromAddress: SHOP, to: 'tess@example.com' })
  })

  it('of two accounts at one address, says whose each is, and sends from the one chosen, as no one else (#840)', async () => {
    accounts = [{ ...accounts![0], aliases: [], sendsAs: [] }, { id: `microsoft:${ADA}`, email: ADA, handle: `${ADA}/microsoft`, name: null, state: 'signed-in', provider: 'microsoft' }]
    const { outbox, form, from } = await compose('new')
    await waitFor(() => expect(from().textContent).toContain(`Ada <${ADA}> (Gmail)`))
    fireEvent.click(from())
    expect(options()).toEqual([`Ada <${ADA}> (Gmail)`, `${ADA} (Outlook)`])
    fireEvent.click([...document.querySelectorAll('.desk-popup-list [role=option]')][1]!)
    await waitFor(() => expect(from().textContent).toContain('(Outlook)'))
    const to = form.getByRole('combobox', { name: 'To' })
    fireEvent.change(to, { target: { value: 'tess@example.com' } })
    fireEvent.change(form.getByRole('textbox', { name: 'Subject' }), { target: { value: 'Plans' } })
    await send()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ account: `${ADA}/microsoft`, to: 'tess@example.com' })
    expect(outbox.items[0]!.message.fromAddress).toBeUndefined()
  })

  it('one written to go from an account signed out of since asks for another in From, though only one is left, and goes from that (#840)', async () => {
    accounts = [{ id: `microsoft:${ADA}`, email: ADA, handle: `${ADA}/microsoft`, name: 'Ada', state: 'signed-in', provider: 'microsoft' }]
    kept = [{ id: 'd-gone', rev: 1, account: ADA, fromAddress: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.com', cc: '', bcc: '', subject: 'Order', html: '<p>Yes</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 }]
    // The service keeps no draft of an account it doesn't have.
    const others = globalThis.fetch
    const saves: unknown[] = []
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      if (init?.method !== 'PUT' || !input.startsWith('/api/drafts/')) return others(input, init)
      const { account } = JSON.parse(init.body as string)
      saves.push(account)
      return account === ADA ? Response.json({ error: 'Not signed in.' }, { status: 422 }) : others(input, init)
    }))
    const { drafts, draftRoute } = await import('./drafts')
    await drafts.load()
    const { outbox, from } = await compose(draftRoute('d-gone'))
    await waitFor(() => expect(from().textContent).not.toContain(ADA))
    await waitFor(() => expect(drafts.get('d-gone')).toBeUndefined(), { timeout: 3000 })
    expect(saves).toEqual([ADA])
    fireEvent.click(from())
    fireEvent.click(document.querySelector('.desk-popup-list [role=option]')!)
    // It stays, with the keyboard in it, once one is chosen.
    await waitFor(() => expect(from().textContent).toContain(`Ada <${ADA}>`))
    // Kept again, whole, now that it goes from one the service has.
    await waitFor(() => expect(drafts.get('d-gone')).toMatchObject({ account: `${ADA}/microsoft`, subject: 'Order', html: '<p>Yes</p>' }), { timeout: 3000 })
    await waitFor(() => expect(saves).toEqual([ADA, `${ADA}/microsoft`]), { timeout: 3000 })
    await send()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ account: `${ADA}/microsoft`, to: 'tess@example.com' })
  })

  describe('one whose account is signed out of with it open (#864)', () => {
    const KIT = 'kit@example.net'
    const gmail = (email: string) => ({ id: `gmail:${email}`, email, name: null, state: 'signed-in', provider: 'gmail' })
    beforeEach(() => {
      accounts = [gmail(ADA), gmail(KIT)]
      const others = globalThis.fetch
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        if (init?.method !== 'PUT' || !input.startsWith('/api/drafts/')) return others(input, init)
        const { account } = JSON.parse(init.body as string)
        return account === null || (accounts as { email: string }[]).some(a => a.email === account) ? others(input, init) : Response.json({ error: 'Not signed in.' }, { status: 422 })
      }))
    })
    const write = (text: string) => act(async () => {
      document.querySelector('form.compose .ProseMirror p')!.textContent = text
      await new Promise(r => setTimeout(r, 50))
    })
    const now = async (list: object[]) => {
      accounts = list
      const { refreshAccounts } = await import('./accounts')
      await act(async () => void (await refreshAccounts()))
    }
    const note = () => [...document.querySelectorAll('.compose-note [role=status]')].map(s => s.textContent)
    const close = async () => {
      const { desk } = await import('./app')
      act(() => desk.close(desk.getState().windows.find(w => w.id.startsWith('compose'))!.id))
      return within(document.body).queryByRole('dialog', { name: 'This draft isn’t saved' })
    }
    const windows = () => document.querySelectorAll('form.compose').length

    /** Kit's account chosen in From: a message no one chose it for goes from an account there is. */
    const fromKit = async (from: () => HTMLElement) => {
      fireEvent.click(from())
      fireEvent.click([...document.querySelectorAll('.desk-popup-list [role=option]')].find(o => o.textContent!.includes(KIT))!)
      await waitFor(() => expect(from().textContent).toContain(KIT))
    }

    it('says it isn’t being saved, asks before its window closes, and keeps it once another From is chosen', async () => {
      const { noAccountWords, CLOSE_NO_ACCOUNT } = await import('./others')
      const { from } = await compose('new')
      await fromKit(from)
      await write('The long answer.')
      expect(note()).toEqual([])
      await now([gmail(ADA)])
      expect(note()).toEqual([noAccountWords(true)])
      const asked = await close()
      expect(asked?.textContent).toContain(CLOSE_NO_ACCOUNT)
      const cancel = within(asked!).getByRole('button', { name: 'Cancel' })
      expect(document.activeElement).toBe(cancel)
      fireEvent.click(cancel)
      expect(windows()).toBe(1)
      fireEvent.click(from())
      fireEvent.click(document.querySelector('.desk-popup-list [role=option]')!)
      await waitFor(() => expect(note()).toEqual([]))
      const { drafts } = await import('./drafts')
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.html.includes('The long answer.')])).toEqual([[ADA, true]]), { timeout: 3000 })
      await close()
      await waitFor(() => expect(windows()).toBe(0))
      expect(drafts.items.map(d => d.open)).toEqual([false])
    })

    it('signed in to again, is saved as it is then, with no more written', async () => {
      const { from } = await compose('new')
      const { drafts } = await import('./drafts')
      await fromKit(from)
      await now([gmail(ADA)])
      await write('While signed out.')
      await waitFor(() => expect(drafts.items).toEqual([]), { timeout: 3000 })
      await now([gmail(ADA), gmail(KIT)])
      expect(note()).toEqual([])
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.html.includes('While signed out.')])).toEqual([[KIT, true]]), { timeout: 3000 })
    })

    it('a reply says to sign in again, as From can’t be another; Close anyway closes it, and nothing is kept', async () => {
      const { noAccountWords } = await import('./others')
      await compose(`reply:${THREAD}`)
      const { drafts } = await import('./drafts')
      await write('My answer.')
      await now([gmail(KIT)])
      expect(note()).toEqual([noAccountWords(false)])
      const asked = await close()
      const anyway = within(asked!).getByRole('button', { name: 'Close anyway' })
      expect(anyway.dataset.intent).toBe('destructive')
      fireEvent.click(anyway)
      await waitFor(() => expect(windows()).toBe(0))
      await waitFor(() => expect(drafts.items).toEqual([]), { timeout: 3000 })
    })

    const saved = () => vi.mocked(globalThis.fetch).mock.calls.filter(([url, init]) => init?.method === 'PUT' && String(url).startsWith('/api/drafts/')).map(([, init]) => JSON.parse(init!.body as string).account)

    it('one no account was chosen for goes from another, and is saved again as that one’s, with no more written', async () => {
      await compose('new')
      const { drafts } = await import('./drafts')
      await write('From whichever.')
      await waitFor(() => expect(saved()).toEqual([ADA]), { timeout: 3000 })
      await now([gmail(KIT)])
      expect(note()).toEqual([])
      await waitFor(() => expect(saved()).toEqual([ADA, KIT]), { timeout: 3000 })
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.html.includes('From whichever.')])).toEqual([[KIT, true]]))
    })

    it('so is one that moved while its account was refused, as that is signed out of after', async () => {
      await compose('new')
      await write('From whichever.')
      await waitFor(() => expect(saved()).toEqual([ADA]), { timeout: 3000 })
      await now([{ ...gmail(ADA), state: 'refused' }, gmail(KIT)])
      await now([gmail(KIT)])
      await waitFor(() => expect(saved()).toEqual([ADA, KIT]), { timeout: 3000 })
      // Once: the accounts read again change nothing.
      await now([gmail(KIT)])
      await act(() => new Promise(r => setTimeout(r, 1300)))
      expect(saved()).toEqual([ADA, KIT])
    })

    it('one opened again with its account gone is saved once that is signed in to again', async () => {
      accounts = [gmail(KIT)]
      kept = [{ id: 'd-gone', rev: 1, account: ADA, fromAddress: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.com', cc: '', bcc: '', subject: 'Order', html: '<p>Yes</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 }]
      const { drafts, draftRoute } = await import('./drafts')
      await drafts.load()
      await now(accounts)
      await compose(draftRoute('d-gone'))
      await waitFor(() => expect(saved()).toEqual([ADA]), { timeout: 3000 })
      await waitFor(() => expect(drafts.items).toEqual([]))
      await now([gmail(ADA), gmail(KIT)])
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.subject])).toEqual([[ADA, 'Order']]), { timeout: 3000 })
    })

    it('a reply left as it opened isn’t saved as its account comes back, and closes without asking', async () => {
      await compose(`reply:${THREAD}`)
      await now([gmail(KIT)])
      await now([gmail(ADA), gmail(KIT)])
      await act(() => new Promise(r => setTimeout(r, 1300)))
      expect(saved()).toEqual([])
      await now([gmail(KIT)])
      expect(await close()).toBeNull()
      await waitFor(() => expect(windows()).toBe(0))
    })

    it('one whose account is still listed, signed out or refused, is saved, and nothing is said', async () => {
      await compose(`reply:${THREAD}`)
      for (const state of ['signed-out', 'refused']) {
        await now([{ ...gmail(ADA), state }, gmail(KIT)])
        expect(note()).toEqual([])
      }
      await write('My answer.')
      await waitFor(() => expect(saved()).toEqual([ADA]), { timeout: 3000 })
      expect(await close()).toBeNull()
    })

    it('closed anyway while Send waits for a file, it isn’t said to be in Drafts', async () => {
      const others = globalThis.fetch
      vi.stubGlobal('fetch', vi.fn((input: string, init?: RequestInit) => (input.startsWith('/api/outgoing?name=') ? new Promise(() => {}) : others(input, init))))
      await compose(`reply:${THREAD}`)
      await write('My answer.')
      fireEvent.change(document.querySelector('form.compose input[type=file]')!, { target: { files: [new File(['abc'], 'plan.pdf')] } })
      const send = within(document.querySelector<HTMLElement>('form.compose')!).getByRole<HTMLButtonElement>('button', { name: 'Send' })
      fireEvent.click(send)
      await waitFor(() => expect(send.disabled).toBe(true))
      await now([gmail(KIT)])
      fireEvent.click(within((await close())!).getByRole('button', { name: 'Close anyway' }))
      await waitFor(() => expect(windows()).toBe(0))
      await act(() => new Promise(r => setTimeout(r, 50)))
      expect(document.body.textContent).not.toContain('The message is in Drafts')
    })

    it('its files, which went with its account, are kept again as it is saved from another; one that can’t be is said to be gone', async () => {
      const others = globalThis.fetch
      // As the service has it: signing out removes the files only that account's drafts name.
      const held = new Map<string, string>()
      const json = (id: string) => ({ id, name: held.get(id), type: 'application/pdf', size: 3, kind: 'pdf' })
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const url = new URL(input, 'http://mail')
        if (url.pathname !== '/api/outgoing') return others(input, init)
        if (init?.method === 'POST') {
          const id = `f${++made}`
          held.set(id, url.searchParams.get('name')!)
          return Response.json(json(id))
        }
        const ids = url.searchParams.get('ids')!.split(',')
        return Response.json({ files: ids.filter(i => held.has(i)).map(json), missing: ids.filter(i => !held.has(i)) })
      }))
      let made = 0
      held.set('f0', 'old.pdf')
      kept = [{ id: 'd-files', rev: 1, account: ADA, fromAddress: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.com', cc: '', bcc: '', subject: 'Order', html: '<p>Yes</p>', attachments: ['f0'], sendId: null, open: true, modifiedAt: 1 }]
      const { drafts, draftRoute } = await import('./drafts')
      await drafts.load()
      const { from } = await compose(draftRoute('d-files'))
      const form = document.querySelector<HTMLElement>('form.compose')!
      await waitFor(() => expect(form.textContent).toContain('old.pdf'))
      fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: [new File(['abc'], 'plan.pdf')] } })
      await waitFor(() => expect(drafts.get('d-files')?.attachments).toEqual(['f0', 'f1']), { timeout: 3000 })
      held.clear()
      await now([gmail(KIT)])
      fireEvent.click(from())
      fireEvent.click(document.querySelector('.desk-popup-list [role=option]')!)
      await waitFor(() => expect(drafts.get('d-files')).toMatchObject({ account: KIT, attachments: ['f0', 'f2'] }), { timeout: 3000 })
      expect([...held]).toEqual([['f2', 'plan.pdf']])
      expect(form.textContent).toContain('This file isn’t on this computer any more')
    })

    it('with no account left and none chosen, is kept for none at once, its files too', async () => {
      const held = new Map<string, string>()
      let made = 0
      const others = globalThis.fetch
      const json = (id: string) => ({ id, name: held.get(id), type: 'application/pdf', size: 3, kind: 'pdf' })
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const url = new URL(input, 'http://mail')
        if (url.pathname !== '/api/outgoing') return others(input, init)
        if (init?.method === 'POST') {
          const id = `f${++made}`
          held.set(id, url.searchParams.get('name')!)
          return Response.json(json(id))
        }
        const ids = url.searchParams.get('ids')!.split(',')
        return Response.json({ files: ids.filter(i => held.has(i)).map(json), missing: ids.filter(i => !held.has(i)) })
      }))
      await compose('new')
      const { drafts } = await import('./drafts')
      await write('Here it is.')
      fireEvent.change(document.querySelector('form.compose input[type=file]')!, { target: { files: [new File(['abc'], 'plan.pdf')] } })
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.attachments])).toEqual([[ADA, ['f1']]]), { timeout: 3000 })
      held.clear()
      await now([])
      expect(note()).toEqual([])
      await close()
      await waitFor(() => expect(windows()).toBe(0))
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.attachments, d.open])).toEqual([[null, ['f2'], false]]), { timeout: 3000 })
      expect([...held]).toEqual([['f2', 'plan.pdf']])
    })

    describe('while it is saved from another, its files gone with its account', () => {
      let held: Map<string, string>
      let answer: () => void
      /** A message with plan.pdf on it, moved to Kit's account as Ada's goes, that save not answered until [answer]. */
      const moved = async () => {
        const others = globalThis.fetch
        held = new Map()
        let made = 0
        const waits = new Promise<void>(ok => (answer = ok))
        const json = (id: string) => ({ id, name: held.get(id), type: 'application/pdf', size: 3, kind: 'pdf' })
        vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
          const url = new URL(input, 'http://mail')
          if (init?.method === 'PUT' && url.pathname.startsWith('/api/drafts/') && JSON.parse(init.body as string).account === KIT) await waits
          if (url.pathname !== '/api/outgoing') return others(input, init)
          if (init?.method === 'POST') {
            const id = `f${++made}`
            held.set(id, url.searchParams.get('name')!)
            return Response.json(json(id))
          }
          const ids = url.searchParams.get('ids')!.split(',')
          return Response.json({ files: ids.filter(i => held.has(i)).map(json), missing: ids.filter(i => !held.has(i)) })
        }))
        await compose('new=tess%40example.com')
        const { drafts } = await import('./drafts')
        const form = document.querySelector<HTMLElement>('form.compose')!
        fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: 'Plans' } })
        await write('Here it is.')
        fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: [new File(['abc'], 'plan.pdf')] } })
        await waitFor(() => expect(drafts.items[0]?.attachments).toEqual(['f1']), { timeout: 3000 })
        held.clear()
        await now([gmail(KIT)])
        return { drafts, form }
      }

      it('Send waits for them, and it goes with them as they are kept again', async () => {
        const { form } = await moved()
        const { outbox } = await import('./outbox')
        fireEvent.click(within(form).getByRole('button', { name: 'Send' }))
        expect(outbox.items).toEqual([])
        await act(async () => answer())
        await waitFor(() => expect(outbox.items.map(i => [i.message.account, i.message.attachments])).toEqual([[KIT, ['f2']]]), { timeout: 3000 })
      })

      it('its window closed then, they are kept again in its draft', async () => {
        const { drafts } = await moved()
        expect(await close()).toBeNull()
        await waitFor(() => expect(windows()).toBe(0))
        await act(() => new Promise(r => setTimeout(r, 50)))
        await act(async () => answer())
        await waitFor(() => expect(drafts.items).toMatchObject([{ account: KIT, open: false, attachments: ['f2'] }]), { timeout: 3000 })
      })
    })

    it('a forward left as it opened is no draft still, closed as its file is looked for once its account is back', async () => {
      const others = globalThis.fetch
      let found = () => {}
      let fetched = 0
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const url = decodeURIComponent(input)
        if (url.startsWith('/api/outgoing?attachment=')) return Response.json({ id: `f${++fetched}`, name: 'lease.pdf', type: 'application/pdf', size: 3, kind: 'pdf' })
        if (url.startsWith('/api/outgoing?ids=')) return new Promise<Response>(ok => (found = () => ok(Response.json({ files: [], missing: ['f1'] }))))
        const res = await others(input, init)
        if (!url.startsWith('/api/threads') || url.endsWith('/bodies')) return res
        const page = await res.json()
        for (const t of page.threads) for (const m of t.messages) m.attachments = [{ id: 'att:1', name: 'lease.pdf', mimeType: 'application/pdf', size: 3, inline: false, local: false, kind: 'pdf' }]
        return Response.json(page)
      }))
      await compose(`forward:${THREAD}`)
      const { drafts } = await import('./drafts')
      await waitFor(() => expect(drafts.items.map(d => [d.account, d.attachments])).toEqual([[ADA, ['f1']]]), { timeout: 3000 })
      await now([gmail(KIT)])
      await now([gmail(ADA), gmail(KIT)])
      await waitFor(() => expect(vi.mocked(globalThis.fetch).mock.calls.some(([url]) => String(url).startsWith('/api/outgoing?ids='))).toBe(true))
      expect(await close()).toBeNull()
      await waitFor(() => expect(windows()).toBe(0))
      await waitFor(() => expect(drafts.items).toEqual([]))
      await act(async () => {
        found()
        await new Promise(r => setTimeout(r, 1300))
      })
      expect(drafts.items).toEqual([])
      expect(fetched).toBe(1)
    })

    it('is counted for the desktop app, which asks before Mail quits, only while something written in it would be lost (#866)', async () => {
      const told: number[][] = []
      vi.stubGlobal('mailNative', { outbox: (...counts: number[]) => void told.push(counts) })
      const { from } = await compose('new')
      await fromKit(from)
      await now([gmail(ADA)])
      const none = [0, 0, 0, 0, 0]
      const one = [0, 0, 0, 0, 1]
      expect(told.at(-1)).toEqual(none)
      // In the body, which doesn't draw the window again, and emptied; then in a field.
      await write('Here it is.')
      expect(told.at(-1)).toEqual(one)
      await write('')
      expect(told.at(-1)).toEqual(none)
      const subject = within(document.querySelector<HTMLElement>('form.compose')!).getByLabelText('Subject')
      fireEvent.change(subject, { target: { value: 'Plans' } })
      expect(told.at(-1)).toEqual(one)
      await now([gmail(ADA), gmail(KIT)])
      expect(told.at(-1)).toEqual(none)
      await now([gmail(ADA)])
      expect(told.at(-1)).toEqual(one)
      fireEvent.click(within((await close())!).getByRole('button', { name: 'Close anyway' }))
      await waitFor(() => expect(told.at(-1)).toEqual(none))
    })

    it('each is counted, a reply too, and one too large to save as well only once (#866)', async () => {
      const told: number[][] = []
      vi.stubGlobal('mailNative', { outbox: (...counts: number[]) => void told.push(counts) })
      const { from } = await compose('new')
      await fromKit(from)
      await write('x'.repeat(10 * 1024 * 1024))
      const { drafts } = await import('./drafts')
      await act(async () => void (await drafts.flushAll()))
      expect(told.at(-1)).toEqual([0, 1, 0, 0, 0])
      await now([gmail(ADA)])
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 1])
      const { desk } = await import('./app')
      act(() => desk.setRoute(desk.openInstance('compose', { route: `reply:${THREAD}` }), `reply:${THREAD}`))
      await waitFor(() => expect(windows()).toBe(2))
      const reply = [...document.querySelectorAll<HTMLElement>('form.compose')].find(f => !f.textContent!.includes('xxxx'))!
      await act(async () => {
        reply.querySelector('.ProseMirror p')!.textContent = 'My answer.'
        await new Promise(r => setTimeout(r, 50))
      })
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 1])
      await now([])
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 2])
    })

    it('sent, then taken back at once, is counted in its new window, not cleared by the one it was sent from (#866)', async () => {
      const told: number[][] = []
      vi.stubGlobal('mailNative', { outbox: (...counts: number[]) => void told.push(counts) })
      const { form, from, outbox } = await compose('new=tess%40example.com')
      await fromKit(from)
      fireEvent.change(form.getByLabelText('Subject'), { target: { value: 'Plans' } })
      await write('Here it is.')
      await now([gmail(ADA)])
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 1])
      fireEvent.click(form.getByRole('button', { name: 'Send' }))
      expect(outbox.items).toHaveLength(1)
      expect(told.at(-1)![4]).toBe(0)
      const { reopen } = await import('./outbox')
      act(() => void reopen(outbox.items[0]!.message.sendId))
      expect(windows()).toBe(1)
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 1])
      await act(() => new Promise(r => setTimeout(r, 50)))
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 1])
    })

    it('saved before its account was signed out of, isn’t said to be saved, or kept, as Mail quits (#866)', async () => {
      let flush: (() => Promise<unknown>) | undefined
      vi.stubGlobal('mailNative', { onFlushDrafts: (save: () => Promise<unknown>) => ((flush = save), () => {}) })
      const { from } = await compose('new')
      await fromKit(from)
      await write('Here it is.')
      await waitFor(() => expect(saved()).toEqual([KIT]), { timeout: 3000 })
      expect(await flush!()).toEqual({ unsaved: [], saved: 1 })
      await now([gmail(ADA)])
      expect(await flush!()).toEqual({ unsaved: [], saved: 0 })
    })

    it('a forward left as it opened, with its file, isn’t counted, as its window closes without asking (#866)', async () => {
      const told: number[][] = []
      vi.stubGlobal('mailNative', { outbox: (...counts: number[]) => void told.push(counts) })
      const others = globalThis.fetch
      vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
        const url = decodeURIComponent(input)
        if (url.startsWith('/api/outgoing?attachment=')) return Response.json({ id: 'f1', name: 'lease.pdf', type: 'application/pdf', size: 3, kind: 'pdf' })
        const res = await others(input, init)
        if (!url.startsWith('/api/threads') || url.endsWith('/bodies')) return res
        const page = await res.json()
        for (const t of page.threads) for (const m of t.messages) m.attachments = [{ id: 'att:1', name: 'lease.pdf', mimeType: 'application/pdf', size: 3, inline: false, local: false, kind: 'pdf' }]
        return Response.json(page)
      }))
      await compose(`forward:${THREAD}`)
      const { drafts } = await import('./drafts')
      await waitFor(() => expect(drafts.items.map(d => d.attachments)).toEqual([['f1']]), { timeout: 3000 })
      await now([gmail(KIT)])
      expect(note()).toHaveLength(1)
      expect(told.every(counts => counts[4] === 0)).toBe(true)
      fireEvent.change(within(document.querySelector<HTMLElement>('form.compose')!).getByLabelText('Subject'), { target: { value: 'Plans' } })
      expect(told.at(-1)).toEqual([0, 0, 0, 0, 1])
    })

    it('one with nothing written closes without asking', async () => {
      const { from } = await compose('new')
      await fromKit(from)
      await now([gmail(ADA)])
      expect(await close()).toBeNull()
      await waitFor(() => expect(windows()).toBe(0))
    })
  })

  it('with one account, From isn’t shown before the accounts are known, nor after, nor as its sign-in ends (#840)', async () => {
    accounts = null
    const { form } = await compose('new')
    const none = () => expect(form.queryByRole('button', { name: /^From/ }) ?? form.queryByRole('group', { name: 'From' })).toBeNull()
    none()
    const { refreshAccounts } = await import('./accounts')
    for (const state of ['signed-in', 'signed-out', 'signed-in']) {
      accounts = [{ id: `gmail:${ADA}`, email: ADA, name: null, state, provider: 'gmail' }]
      await act(async () => void (await refreshAccounts()))
      none()
    }
  })

  it('a new reply isn’t sent before the accounts are known, as it would go from another address than its message was sent to', async () => {
    let answer = () => {}
    const asked = globalThis.fetch
    const held = new Promise<void>(r => (answer = r))
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      if (input === '/api/accounts') await held
      return asked(input, init)
    }))
    const { outbox, from } = await compose(`reply:${THREAD}`)
    await send()
    await waitFor(() => expect(document.body.textContent).toContain('Not sent yet. Mail is still getting your accounts. Try again in a moment.'))
    expect(outbox.items).toHaveLength(0)
    await act(async () => answer())
    await waitFor(() => expect(from().textContent).toContain(SHOP))
    fireEvent.click(document.querySelector<HTMLElement>('form.compose')!.querySelector('button[type=submit]')!)
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.fromAddress).toBe(SHOP)
  })

  it('a new reply in an account that can’t send now still goes from the alias its message was sent to, once it can', async () => {
    accounts = [{ ...accounts![0], state: 'refused' }]
    const { outbox } = await compose(`reply:${THREAD}`)
    const { refreshAccounts } = await import('./accounts')
    await act(async () => void (await refreshAccounts()))
    await send()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ account: ADA, fromAddress: SHOP })
  })

  it('a new reply sent when the accounts couldn’t be read asks for them again', async () => {
    const good = accounts
    accounts = null
    const { from } = await compose(`reply:${THREAD}`)
    accounts = good
    await send()
    await waitFor(() => expect(document.body.textContent).toContain('Not sent yet.'))
    await waitFor(() => expect(from().textContent).toContain(SHOP))
  })

  it('an address Gmail has for someone else’s that is another account of the person’s is their own, under that account’s name', async () => {
    accounts = [...accounts!, { id: `gmail:${BOSS}`, email: BOSS, name: 'Ada, the boss', state: 'signed-in', provider: 'gmail' }]
    const { from } = await compose('new')
    await waitFor(() => expect(from().textContent).toContain(ADA))
    fireEvent.click(from())
    expect(options()).toEqual([`Ada <${ADA}>`, 'Ada <ada.l@example.net>', `Ada <${SHOP}>`, `Ada, the boss <${BOSS}>Sent by ${ADA}.`, `Ada, the boss <${BOSS}>Sent by ${BOSS}.`])
  })

  it('a reply to mail sent to someone else’s address starts from the account’s own, which goes as no other', async () => {
    to = [{ email: BOSS, name: null }]
    const { outbox, from } = await compose(`reply:${THREAD}`)
    await waitFor(() => expect(from().textContent).toContain(ADA))
    await send()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.fromAddress).toBeUndefined()
  })

  it('a new message starts from the account’s own; the address chosen is kept with its draft', async () => {
    const { drafts } = await import('./drafts')
    const { from } = await compose('new')
    await waitFor(() => expect(from().textContent).toContain(ADA))
    fireEvent.click(from())
    fireEvent.click([...document.querySelectorAll('.desk-popup-list [role=option]')].at(-1)!)
    expect(from().textContent).toContain(BOSS)
    await waitFor(() => expect(drafts.items.map(d => [d.account, d.fromAddress])).toEqual([[ADA, BOSS]]))
  })

  it('an address two accounts have goes from the one it was chosen under, there and back, by the keyboard too', async () => {
    const BOB = 'bob@example.org'
    accounts = [...accounts!, { id: `imap:${BOB}`, email: BOB, name: 'Bob', state: 'signed-in', provider: 'imap', aliases: [SHOP] }]
    const { drafts } = await import('./drafts')
    const { from } = await compose('new')
    await waitFor(() => expect(from().textContent).toContain(ADA))
    const pick = (key: string, times: number) => {
      fireEvent.keyDown(from(), { key: 'ArrowDown' })
      for (let i = 0; i < times; i++) fireEvent.keyDown(document.querySelector('.desk-popup-list')!, { key })
      fireEvent.keyDown(document.querySelector('.desk-popup-list')!, { key: 'Enter' })
    }
    const goes = () => drafts.items.map(d => [d.account, d.fromAddress])
    pick('ArrowDown', 4)
    expect(from().textContent).toContain(`Bob <${SHOP}>`)
    await waitFor(() => expect(goes()).toEqual([[BOB, SHOP]]))
    pick('ArrowUp', 2)
    expect(from().textContent).toContain(`Ada <${SHOP}>`)
    await waitFor(() => expect(goes()).toEqual([[ADA, SHOP]]))
    pick('ArrowUp', 2)
    await waitFor(() => expect(goes()).toEqual([[ADA, null]]))
  })

  it('a draft kept from the account’s own stays so, whichever alias its message was sent to; one from an alias since gone goes to the account’s', async () => {
    const draft = (id: string, fromAddress: string | null) => ({ id, rev: 1, account: ADA, fromAddress, kind: 'reply', route: `reply:${THREAD}`, threadId: THREAD, inReplyTo: `gmail:${ADA}:m:1`, to: 'tess@example.com', cc: '', bcc: '', subject: 'Re: Order', html: '<p>Yes</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    kept = [draft('d-own', null), draft('d-gone', 'gone@example.net'), draft('d-alias', 'ada.l@example.net')]
    const { drafts, draftRoute } = await import('./drafts')
    const app = await import('./app')
    render(<app.App />)
    await act(() => drafts.load())
    expect(drafts.items).toHaveLength(3)
    for (const [id, shown] of [['d-own', `<${ADA}>`], ['d-gone', `<${ADA}>`], ['d-alias', '<ada.l@example.net>']] as const) {
      act(() => {
        const w = app.desk.openInstance('compose', { route: draftRoute(id) })
        app.desk.setRoute(w, draftRoute(id))
      })
      await waitFor(() => expect(within([...document.querySelectorAll<HTMLElement>('form.compose')].at(-1)!).getByRole('button', { name: /^From/ }).textContent).toContain(shown))
    }
  })

  it('while the accounts aren’t known, or its own can’t send now, a draft from an alias stays from it, saved and sent', async () => {
    const good = accounts!
    for (const now of [null, [{ ...good[0], state: 'refused' }]]) {
      vi.resetModules()
      accounts = now
      kept = [{ id: 'd-alias', rev: 1, account: ADA, fromAddress: SHOP, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.com', cc: '', bcc: '', subject: 'Order', html: '<p>Yes</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 }]
      const { drafts, draftRoute } = await import('./drafts')
      const { outbox } = await import('./outbox')
      const app = await import('./app')
      render(<app.App />)
      await act(async () => void (await drafts.load()))
      act(() => {
        const w = app.desk.openInstance('compose', { route: draftRoute('d-alias') })
        app.desk.setRoute(w, draftRoute('d-alias'))
      })
      await waitFor(() => expect(document.querySelector('form.compose')).toBeTruthy())
      fireEvent.change(within(document.querySelector<HTMLElement>('form.compose')!).getByLabelText('Subject'), { target: { value: 'Orders' } })
      await waitFor(() => expect(drafts.items.map(d => [d.subject, d.fromAddress])).toEqual([['Orders', SHOP]]))
      await send()
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message).toMatchObject({ account: ADA, fromAddress: SHOP })
      cleanup()
    }
  })

  it('with one account and no other address there is no From, as before; a reply in one of two accounts shows it fixed', async () => {
    accounts = [{ id: `gmail:${ADA}`, email: ADA, name: 'Ada', state: 'signed-in' }]
    const { form } = await compose(`reply:${THREAD}`)
    expect(form.queryByText('From')).toBeNull()
    cleanup()
    vi.resetModules()
    accounts = [...accounts!, { id: 'gmail:bob@example.org', email: 'bob@example.org', name: null, state: 'signed-in' }]
    const two = await compose(`reply:${THREAD}`)
    expect((await two.form.findByRole('group', { name: 'From' })).textContent).toContain(`Ada <${ADA}>`)
  })
})
