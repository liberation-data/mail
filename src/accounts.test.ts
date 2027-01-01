import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/** The accounts module with real mail (SOURCE 'service'), against a made-up service and desktop app. */
describe('accounts', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
  })
  afterEach(() => {
    vi.unstubAllEnvs()
    delete (globalThis as { mailNative?: unknown }).mailNative
  })

  const ada = { id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in' as const }
  const answer = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
  /** A service whose sign-in finishes after [after] asks; then lists Ada. */
  const service = (after = 2, outcome: 'signed-in' | 'failed' = 'signed-in') => {
    let asks = 0
    const calls: string[] = []
    const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
      calls.push(`${init?.method ?? 'GET'} ${url}`)
      if (url.startsWith('/api/accounts') && (init?.method ?? 'GET') === 'GET') {
        asks++
        const done = asks > after
        return answer({
          accounts: done && outcome === 'signed-in' ? [ada] : [],
          canSignIn: true,
          signIn: done ? (outcome === 'signed-in' ? { state: 'signed-in', email: 'ada@example.org' } : { state: 'failed', error: 'Google wasn’t given permission.' }) : { state: 'waiting' },
        })
      }
      if (url.startsWith('/api/threads')) return answer({ me: 'ada@example.org', mine: ['ada@example.org'], threads: [], next: null, total: 0 })
      return answer({})
    })
    return { fetcher: fetcher as unknown as typeof fetch, calls }
  }
  const noWait = () => Promise.resolve()

  it('opens the sign-in through the app, waits for the service, then shows the new account’s mail', async () => {
    const accountsChanged = vi.fn()
    ;(globalThis as { mailNative?: unknown }).mailNative = { startSignIn: async () => ({ ok: true }), accountsChanged }
    const { signIn } = await import('./accounts')
    const { fetcher, calls } = service()
    expect(await signIn(fetcher, noWait)).toEqual({ email: 'ada@example.org' })
    expect(calls.filter(c => c.startsWith('GET /api/threads')).length).toBeGreaterThan(0)
    expect(accountsChanged).toHaveBeenCalled()
  })

  it('what is held is asked for again when the service says an account’s aliases changed (#275), and only then', async () => {
    const alias = 'ada.l@example.net'
    let aliases: string[] = []
    let state = 'signed-in'
    let pages = 0
    const from = { email: alias, name: 'Ada' }
    const to = [{ email: 'bo@example.net', name: 'Bo' }]
    const at = '2026-12-15T09:00:00Z'
    const fetcher = vi.fn(async (url: string) => {
      if (url === '/api/accounts') return answer({ accounts: [{ ...ada, state, aliases }], canSignIn: true, signIn: null })
      pages++
      const threads = [{ id: 't1', subject: 'Plans', mailbox: 'sent', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, latest: { id: 'm1', from, to, at, snippet: 'Hi' }, messages: [{ id: 'm1', from, to, cc: [], at, snippet: 'Hi', subject: 'Plans', hasAttachments: false }] }]
      return answer({ me: ada.email, mine: [ada.email, ...aliases], threads, next: null, total: 1 })
    }) as unknown as typeof fetch
    vi.stubGlobal('fetch', fetcher)
    const { refreshAccounts } = await import('./accounts')
    const { connectEvents, loadFromService } = await import('./source')
    const { threadById } = await import('./store')
    const { knownPeople } = await import('./data')
    const listeners: Record<string, (e: unknown) => void> = {}
    await refreshAccounts()
    await loadFromService(fetcher)
    const stop = connectEvents(fetcher, () => ({ addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close() {} }) as unknown as EventSource)
    try {
      expect(threadById('t1')!.messages[0]!.from).toBe(alias)
      const before = pages
      state = 'refused'
      listeners.accounts!({ data: '{}' })
      await new Promise(r => setTimeout(r, 20))
      expect(pages).toBe(before)
      aliases = [alias]
      listeners.accounts!({ data: '{}' })
      await vi.waitFor(() => expect(threadById('t1')!.messages[0]!.from).toBe('me'))
      // Nor is it someone a search by name finds, where it would find none of the mail that is now from you.
      expect(knownPeople().map(p => p.email)).toEqual(['bo@example.net'])
    } finally {
      stop()
      vi.unstubAllGlobals()
    }
  })

  it('says why a sign-in failed, and what the app said when it couldn’t start one', async () => {
    ;(globalThis as { mailNative?: unknown }).mailNative = { startSignIn: async () => ({ ok: true }) }
    const { signIn } = await import('./accounts')
    expect(await signIn(service(1, 'failed').fetcher, noWait)).toEqual({ error: 'Google wasn’t given permission.' })
    ;(globalThis as { mailNative?: unknown }).mailNative = { startSignIn: async () => ({ error: 'The sign-in page isn’t Google’s, so Mail didn’t open it.' }) }
    expect((await signIn(service().fetcher, noWait)).error).toContain('isn’t Google’s')
  })

  it('a sign-in after a failed one waits for the service, even when an ask gets no answer', async () => {
    ;(globalThis as { mailNative?: unknown }).mailNative = { startSignIn: async () => ({ ok: true }) }
    const { signIn } = await import('./accounts')
    expect((await signIn(service(0, 'failed').fetcher, noWait)).error).toBeDefined()
    // The service doesn't answer the first ask: the earlier failure isn't taken for this sign-in's.
    const { fetcher } = service(1)
    let first = true
    const flaky = (async (url: string, init?: RequestInit) => {
      if (first && url.startsWith('/api/accounts')) {
        first = false
        throw new TypeError('fetch failed')
      }
      return fetcher(url, init)
    }) as unknown as typeof fetch
    expect(await signIn(flaky, noWait)).toEqual({ email: 'ada@example.org' })
  })

  it('counts as signed in only with an account signed in', async () => {
    const { signedIn } = await import('./accounts')
    expect(signedIn({ accounts: [], canSignIn: true, signIn: null })).toBe(false)
    expect(signedIn({ accounts: [{ ...ada, state: 'signed-out' }], canSignIn: true, signIn: null })).toBe(false)
    expect(signedIn({ accounts: [{ ...ada, state: 'signed-out' }, { ...ada, id: 'gmail:b@example.org', email: 'b@example.org' }], canSignIn: true, signIn: null })).toBe(true)
  })

  it('an answer asked for before a sign-in that comes after never replaces the one that has it (#84)', async () => {
    const { refreshAccounts } = await import('./accounts')
    const open: ((r: Response) => void)[] = []
    const later = (() => new Promise<Response>(r => open.push(r))) as unknown as typeof fetch
    const both = [refreshAccounts(later), refreshAccounts(later)]
    open[1]!(answer({ accounts: [ada], canSignIn: true, signIn: null }))
    expect((await both[1])!.accounts).toEqual([ada])
    open[0]!(answer({ accounts: [], canSignIn: true, signIn: null }))
    // What is known, which was asked for since.
    expect((await both[0])!.accounts).toEqual([ada])
  })

  it('in a browser tab, says to sign in from the app', async () => {
    const { signIn } = await import('./accounts')
    expect((await signIn(service().fetcher, noWait)).error).toContain('Sign in from the Mail app')
  })

  it('names an account, sending a blank name as none, and gives the service’s refusal in words', async () => {
    const { renameAccount } = await import('./accounts')
    const sent: RequestInit[] = []
    const ok = vi.fn(async (_url: string, init?: RequestInit) => {
      if (init) sent.push(init)
      return answer({ accounts: [ada], canSignIn: true, signIn: null })
    }) as unknown as typeof fetch
    expect(await renameAccount(ada.id, '   ', ok)).toBeNull()
    expect(JSON.parse(sent[0]!.body as string)).toEqual({ name: null })
    expect(sent[0]!.method).toBe('PUT')
    const no = (async () => answer({ error: 'no such account' }, 404)) as unknown as typeof fetch
    expect(await renameAccount(ada.id, 'Ada', no)).toBe('no such account')
  })

  it('signs out, then shows the mail again without that account', async () => {
    const { signOut } = await import('./accounts')
    const { fetcher, calls } = service(0)
    expect(await signOut(ada.id, fetcher)).toEqual({ error: null, notice: null })
    expect(calls[0]).toBe(`DELETE /api/accounts/${encodeURIComponent(ada.id)}`)
    expect(calls.some(c => c.startsWith('GET /api/threads'))).toBe(true)
  })

  it('a sign-out that fails asks for the accounts again: one left out while on its way out is listed again (#252)', async () => {
    const { signOut, refreshAccounts } = await import('./accounts')
    const calls: string[] = []
    let failed = false
    const fetcher = (async (url: string, init?: RequestInit) => {
      calls.push(`${init?.method ?? 'GET'} ${url}`)
      if (init?.method === 'DELETE') return ((failed = true), answer({ error: 'Mail couldn’t forget the account.' }, 500))
      // Left out while it is on its way out; listed again, signed out, once its sign-out has failed.
      return answer({ accounts: failed ? [{ ...ada, state: 'signed-out' }] : [], canSignIn: true, signIn: null })
    }) as unknown as typeof fetch
    expect((await refreshAccounts(fetcher))?.accounts).toEqual([])
    expect(await signOut(ada.id, fetcher)).toEqual({ error: 'Mail couldn’t forget the account.', notice: null })
    expect(calls.at(-1)).toBe('GET /api/accounts')
  })

  it('stops waiting when cancelled, without asking the service again', async () => {
    ;(globalThis as { mailNative?: unknown }).mailNative = { startSignIn: async () => ({ ok: true }) }
    const { signIn } = await import('./accounts')
    const { fetcher, calls } = service(1000)
    let asks = 0
    const done = await signIn(fetcher, async () => { asks++ }, () => asks >= 3)
    expect(done).toEqual({ cancelled: true })
    expect(calls.filter(c => c.startsWith('GET /api/accounts')).length).toBe(2)
  })
})

describe('accountLabels', () => {
  it('names an account by its domain, as Apple Mail does, and tells apart two that would share a name', async () => {
    const { accountLabels } = await import('./accounts')
    const l = accountLabels(['ada.lovelace@gmail.com', 'ada@northwind.example', 'ada@summit.example'])
    expect([...l.values()]).toEqual(['Gmail', 'Northwind', 'Summit'])
    const two = accountLabels(['ada@gmail.com', 'ada.work@googlemail.com', 'ada@example.org'])
    expect([...two.values()]).toEqual(['Gmail · ada', 'Gmail · ada.work', 'Example'])
  })

  it('two at one address are told apart by whose each is, and one beside them by its domain as ever (#840)', async () => {
    const { accountLabels, accountName, accountNamed, accountShown, addressOf, providerName } = await import('./accounts')
    const gmail = { email: 'ada@northwind.example', provider: 'gmail' as const, service: null }
    const outlook = { ...gmail, provider: 'microsoft' as const, handle: 'ada@northwind.example/microsoft' }
    const bo = { email: 'bo@summit.example', provider: 'gmail' as const, service: null }
    const all = [gmail, outlook, bo]
    const l = accountLabels(all.map(accountName), name => providerName(accountNamed(name, all)!))
    expect([...l]).toEqual([
      ['ada@northwind.example', 'Northwind · Gmail'],
      ['ada@northwind.example/microsoft', 'Northwind · Outlook'],
      ['bo@summit.example', 'Summit'],
    ])
    // Both twice, at two domains of one name: by the whole address too.
    const two = ['ada@example.com', 'ada@example.com/imap', 'ada@example.org', 'ada@example.org/imap']
    expect([...accountLabels(two, n => (n.endsWith('/imap') ? 'IMAP' : 'Gmail')).values()]).toEqual(['ada@example.com · Gmail', 'ada@example.com · IMAP', 'ada@example.org · Gmail', 'ada@example.org · IMAP'])
    expect(accountNamed('Ada@Northwind.example/microsoft', all)).toBe(outlook)
    expect(accountNamed('ada@northwind.example', all)).toBe(gmail)
    // The first at the address, when the one called so has gone; none at another.
    expect(accountNamed('ada@northwind.example', [bo, outlook])).toBe(outlook)
    expect(accountNamed('di@northwind.example', all)).toBeUndefined()
    expect(accountShown(outlook, [outlook, bo])).toBe('ada@northwind.example')
    // A slash may be in an address's name, never in its domain.
    expect(['a/b@x.example', 'a/b@x.example/imap', 'local'].map(addressOf)).toEqual(['a/b@x.example', 'a/b@x.example', 'local'])
  })

  it('falls back to the whole address when the name and its own part would still be shared, or there is no domain', async () => {
    const { accountLabels } = await import('./accounts')
    const l = accountLabels(['ada@northwind.example', 'ada@northwind.test', 'local', 'Ada@EXAMPLE.org'])
    expect([...l.values()]).toEqual(['ada@northwind.example', 'ada@northwind.test', 'local', 'Example'])
  })
})

describe('savePreferences', () => {
  const answer = (body: unknown, status = 200) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
  it('sends the change and gives every setting as the service now has it, or why not', async () => {
    const { savePreferences } = await import('./accounts')
    let sent: RequestInit | undefined
    const ok = (async (_url: string, init?: RequestInit) => ((sent = init), answer({ ownRepliesRead: false }))) as unknown as typeof fetch
    expect(await savePreferences({ ownRepliesRead: false }, ok)).toEqual({ ownRepliesRead: false })
    expect(sent?.method).toBe('PUT')
    expect(JSON.parse(String(sent?.body))).toEqual({ ownRepliesRead: false })
    const refused = (async () => answer({ error: 'Only the Mail app can change settings.' }, 403)) as unknown as typeof fetch
    expect(await savePreferences({ ownRepliesRead: true }, refused)).toBe('Only the Mail app can change settings.')
    const down = (async () => {
      throw new TypeError('fetch failed')
    }) as unknown as typeof fetch
    expect(await savePreferences({ ownRepliesRead: true }, down)).toBe('Mail couldn’t reach its service.')
  })
})

describe('a write', () => {
  it('outlives the page only where a browser sends it so: a long list goes all the same', async () => {
    const { write } = await import('./accounts')
    const fetcher = vi.fn(async (_: string, __?: RequestInit) => new Response('{}'))
    await write(fetcher as unknown as typeof fetch, 'PUT', '/api/quiet-rules', ['short'])
    await write(fetcher as unknown as typeof fetch, 'PUT', '/api/quiet-rules', ['x'.repeat(65_536)])
    expect(fetcher.mock.calls.map(c => c[1]!.keepalive)).toEqual([true, undefined])
  })
})

describe('signing out at Google', () => {
  it('says where to remove access when Mail couldn’t withdraw it', async () => {
    const { signOut, NOT_REVOKED } = await import('./accounts')
    const answer = (revoked: boolean | undefined) =>
      (async (_: string, init?: RequestInit) =>
        new Response(init?.method === 'DELETE' ? JSON.stringify(revoked === undefined ? { removed: 'x' } : { removed: 'x', revoked }) : '{"accounts":[],"canSignIn":true,"signIn":null}', { status: 200, headers: { 'content-type': 'application/json' } })) as unknown as typeof fetch
    expect((await signOut('gmail:ada@example.org', answer(false))).notice).toBe(NOT_REVOKED)
    expect((await signOut('gmail:ada@example.org', answer(true))).notice).toBeNull()
    expect((await signOut('gmail:ada@example.org', answer(undefined))).notice).toBeNull()
  })

  it('says how to remove a password the keyring kept, with Google’s access where that is left too', async () => {
    const { signOut, NOT_REVOKED, leftInKeyring } = await import('./accounts')
    const answer = (done: Record<string, unknown>) =>
      (async (_: string, init?: RequestInit) =>
        new Response(init?.method === 'DELETE' ? JSON.stringify({ removed: 'x', ...done }) : '{"accounts":[],"canSignIn":true,"signIn":null}', { status: 200, headers: { 'content-type': 'application/json' } })) as unknown as typeof fetch
    const left = leftInKeyring('Liberation Data Mail|imap:ada@example.org')
    expect(left).toBe(
      'Signed out, but the password for ada@example.org is still in your keyring. Mail will remove it the next time your keyring is unlocked. To remove it yourself, open your keyring app (Passwords and Keys, KWalletManager or KeePassXC) and delete “Liberation Data Mail|imap:ada@example.org”.',
    )
    expect((await signOut('imap:ada@example.org', answer({ revoked: true, left: 'Liberation Data Mail|imap:ada@example.org' }))).notice).toBe(left)
    expect((await signOut('gmail:ada@example.org', answer({ revoked: false, left: 'Liberation Data Mail|ada@example.org' }))).notice).toBe(
      `${leftInKeyring('Liberation Data Mail|ada@example.org')} ${NOT_REVOKED}`,
    )
    // On Windows it can be several entries, in Credential Manager.
    vi.stubGlobal('mailNative', { platform: 'win32' })
    try {
      expect(leftInKeyring('Liberation Data Mail|imap:ada@example.org')).toBe(
        'Signed out, but the password for ada@example.org is still in Credential Manager. Mail will remove it the next time it starts. To remove it yourself, open Credential Manager, choose Windows Credentials, and remove “Liberation Data Mail|imap:ada@example.org”, and any with “#” after that name.',
      )
      // On a Mac it isn't tried again by itself (#843).
      vi.stubGlobal('mailNative', { platform: 'darwin' })
      expect(leftInKeyring('Liberation Data Mail|imap:ada@example.org')).toBe(
        'Signed out, but the password for ada@example.org is still in your Keychain. To remove it yourself, open Keychain Access, search for “Liberation Data Mail”, and delete the one with the account “imap:ada@example.org”.',
      )
    } finally {
      vi.unstubAllGlobals()
    }
  })
})

describe('the keyring', () => {
  const said = (keyring?: string) =>
    (async (url: string, init?: RequestInit) => {
      if (url === '/api/keyring/unlock') return new Response(init?.method === 'POST' ? '{}' : '', { status: init?.method === 'POST' ? 200 : 405 })
      return Response.json({ accounts: [], canSignIn: true, signIn: null, ...(keyring ? { keyring } : {}) })
    }) as unknown as typeof fetch

  it('is told open once it is found so after it wasn’t, by whatever opened it, and only then', async () => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    const { refreshAccounts, whenKeyringOpens, keyringOpen, keyringWords, KEYRING_LOCKED } = await import('./accounts')
    const opened = vi.fn()
    whenKeyringOpens(opened)
    await refreshAccounts(said('opening'))
    await refreshAccounts(said('locked'))
    expect(opened).not.toHaveBeenCalled()
    expect(keyringWords('locked')).toBe(KEYRING_LOCKED)
    expect(keyringWords('opening')).toBeNull()
    await refreshAccounts(said('open'))
    await refreshAccounts(said('open'))
    // A service from before says nothing of it: open.
    await refreshAccounts(said())
    expect(opened).toHaveBeenCalledTimes(1)
    expect(keyringOpen({})).toBe(true)
    await refreshAccounts(said('missing'))
    await refreshAccounts(said('open'))
    expect(opened).toHaveBeenCalledTimes(2)
    vi.unstubAllEnvs()
  })

  it('is asked to be unlocked by one write', async () => {
    const { unlockKeyring } = await import('./accounts')
    const fetcher = vi.fn(said('locked'))
    await unlockKeyring(fetcher as unknown as typeof fetch)
    expect(fetcher).toHaveBeenCalledWith('/api/keyring/unlock', { method: 'POST' })
  })
})

describe('adding an IMAP account', () => {
  const form = async (service: 'zoho' | 'icloud' | 'other', change: Record<string, string> = {}) => {
    const { emptyImapForm } = await import('./accounts')
    return { ...emptyImapForm(service), email: ' Ada@Example.org ', password: 'made-up-app-password', ...change }
  }

  it('says what to fix beside its field before asking the service', async () => {
    const { checkImapForm } = await import('./accounts')
    expect(checkImapForm(await form('zoho', { email: 'ada' }))?.field).toBe('email')
    expect(checkImapForm(await form('icloud', { password: '' }))?.field).toBe('password')
    expect(checkImapForm(await form('icloud'))).toBeNull()
    expect(checkImapForm(await form('other'))?.field).toBe('imapHost')
    expect(checkImapForm(await form('other', { imapHost: 'imap.example.org', imapPort: '99999' }))?.field).toBe('imapPort')
    expect(checkImapForm(await form('other', { imapHost: 'imap.example.org', smtpPort: 'x' }))?.field).toBe('smtpPort')
    expect(checkImapForm(await form('other', { imapHost: 'imap.example.org', imapPort: '993' }))).toBeNull()
  })

  it('sends only what the service applies to: Zoho its data centre, another server its names', async () => {
    const { imapRequestBody } = await import('./accounts')
    expect(imapRequestBody(await form('zoho', { region: 'eu', imapHost: 'ignored' }))).toEqual({
      provider: 'zoho',
      email: 'Ada@Example.org',
      password: 'made-up-app-password',
      region: 'eu',
    })
    expect(imapRequestBody(await form('icloud'))).toEqual({ provider: 'icloud', email: 'Ada@Example.org', password: 'made-up-app-password' })
    expect(imapRequestBody(await form('other', { imapHost: ' imap.example.org ', imapPort: '993', smtpHost: 'smtp.example.org', smtpSecurity: 'starttls', username: ' ada ' }))).toEqual({
      provider: 'other',
      email: 'Ada@Example.org',
      password: 'made-up-app-password',
      imapHost: 'imap.example.org',
      imapSecurity: 'ssl',
      imapPort: 993,
      smtpHost: 'smtp.example.org',
      smtpSecurity: 'starttls',
      username: 'ada',
    })
  })

  it('posts to the service, and puts a refusal beside the password', async () => {
    const { addImapAccount } = await import('./accounts')
    const calls: string[] = []
    const fetcher = (status: number, body: unknown) =>
      (async (url: string, init?: RequestInit) => {
        calls.push(`${init?.method ?? 'GET'} ${url}`)
        const reply = url === '/api/accounts/imap' ? body : url.startsWith('/api/accounts') ? { accounts: [], canSignIn: true, signIn: null } : { threads: [], next: null }
        return new Response(JSON.stringify(reply), { status: url === '/api/accounts/imap' ? status : 200, headers: { 'content-type': 'application/json' } })
      }) as unknown as typeof fetch
    const refused = await addImapAccount(await form('icloud'), fetcher(401, { error: 'iCloud Mail turned down the address and password.' }))
    expect(refused).toEqual({ error: 'iCloud Mail turned down the address and password.', field: 'password' })
    const unreachable = await addImapAccount(await form('icloud'), fetcher(502, { error: 'Mail couldn’t find the server imap.mail.me.com.' }))
    expect(unreachable.field).toBeNull()
    const ada = { id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'imap', service: 'icloud' }
    expect((await addImapAccount(await form('icloud'), fetcher(200, ada))).account).toEqual(ada)
    expect(calls).toContain('POST /api/accounts/imap')
  })

  it('names each account by its provider', async () => {
    const { providerName } = await import('./accounts')
    expect(providerName({})).toBe('Gmail')
    expect(providerName({ provider: 'gmail' })).toBe('Gmail')
    expect(providerName({ provider: 'imap', service: 'zoho' })).toBe('Zoho Mail')
    expect(providerName({ provider: 'imap', service: 'icloud' })).toBe('iCloud Mail')
    expect(providerName({ provider: 'imap', service: null })).toBe('IMAP')
  })

  it('says where a change failed by the account’s service, in the toast the window shows', async () => {
    const { changePlace, refreshAccounts } = await import('./accounts')
    expect(changePlace({ provider: 'gmail' })).toBe('in Gmail')
    expect(changePlace({})).toBe('in Gmail')
    expect(changePlace({ provider: 'imap', service: 'zoho' })).toBe('in Zoho Mail')
    expect(changePlace({ provider: 'imap', service: 'icloud' })).toBe('in iCloud Mail')
    expect(changePlace({ provider: 'imap', service: 'other' })).toBe('on the mail server')

    const gmail = { id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in' }
    const zoho = { id: 'imap:bo@example.org', email: 'bo@example.org', name: null, state: 'signed-in', provider: 'imap', service: 'zoho' }
    const listed = new Response(JSON.stringify({ accounts: [gmail, zoho], canSignIn: true, signIn: null }), { headers: { 'content-type': 'application/json' } })
    await refreshAccounts((async () => listed) as unknown as typeof fetch)
    const store = await import('./store')
    const { THREADS } = await import('./data')
    const t = THREADS.find(x => x.mailbox === 'inbox')!
    store.replaceThreads([{ ...t, account: 'Bo@example.org' }])
    store.setChangeSink(async ids => ids.map(id => ({ id, error: 'Zoho Mail has no Archive folder.' })))
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    store.moveTo([t.id], 'archive')
    await vi.waitFor(() => expect(said).toHaveLength(1))
    expect(said[0]).toBe('A conversation couldn’t be changed in Zoho Mail, so it is back as it was: Zoho Mail has no Archive folder.')
  })
})

describe('an IMAP account whose password was refused', () => {
  const refused = { id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state: 'refused', provider: 'imap', service: 'zoho', region: 'eu' } as const

  it('says what happened and what to do on its row, and nothing for one signed in', async () => {
    const { signInProblem } = await import('./accounts')
    expect(signInProblem(refused)).toBe('Zoho Mail turned down Mail’s password, so no new mail comes in. Sign in again with a new app password.')
    expect(signInProblem({ ...refused, service: 'other' })).toContain('with a new password.')
    expect(signInProblem({ ...refused, state: 'signed-out' })).toBe('Mail isn’t signed in to this account, so no new mail comes in.')
    expect(signInProblem({ ...refused, state: 'signed-in' })).toBeNull()
    // Its servers went with the list of accounts.
    expect(signInProblem({ ...refused, service: null, state: 'signed-out' })).toBe('Mail no longer has this account’s server settings, so no new mail comes in. Sign in again.')
  })

  it('a Gmail account whose sign-in Google no longer takes has no password to ask for', async () => {
    const { signInProblem } = await import('./accounts')
    expect(signInProblem({ ...refused, provider: 'gmail', service: null })).toBe('Gmail no longer accepts Mail’s sign-in, so no new mail comes in. Sign in again.')
  })

  it('signs in again with its address, service and data centre filled in, and the password empty', async () => {
    const { signInAgainForm } = await import('./accounts')
    const form = signInAgainForm(refused)
    expect(form).toMatchObject({ service: 'zoho', email: 'ada@example.org', region: 'eu', password: '' })
    expect(signInAgainForm({ ...refused, region: 'nowhere' }).region).toBe('com')
    expect(signInAgainForm({ ...refused, service: null }).service).toBe('other')
  })

  it('of another server, signs in again with its names filled in, so only the password is asked for', async () => {
    const { signInAgainForm, checkImapForm, imapRequestBody } = await import('./accounts')
    const server = { imapHost: 'imap.example.org', imapPort: 143, imapSecurity: 'starttls', smtpHost: 'smtp.example.org', smtpPort: 465, smtpSecurity: 'ssl', username: 'ada' }
    const form = signInAgainForm({ ...refused, service: 'other', region: null, server })
    expect(form).toMatchObject({ imapHost: 'imap.example.org', imapPort: '143', imapSecurity: 'starttls', smtpHost: 'smtp.example.org', smtpPort: '465', smtpSecurity: 'ssl', username: 'ada', password: '' })
    expect(checkImapForm({ ...form, password: 'new' })).toBeNull()
    expect(imapRequestBody({ ...form, password: 'new' })).toMatchObject({ provider: 'other', imapHost: 'imap.example.org', imapPort: 143, username: 'ada' })
    // The address as username is left empty, as Add account leaves it; no SMTP server, no SMTP fields.
    const plain = signInAgainForm({ ...refused, service: 'other', server: { imapHost: 'imap.example.org', imapPort: 993, imapSecurity: 'ssl', username: 'ada@example.org' } })
    expect(plain).toMatchObject({ username: '', smtpHost: '', smtpPort: '' })
  })

  it('still has its mail: it counts as signed in for the window', async () => {
    const { hasSignIn } = await import('./accounts')
    expect(hasSignIn(refused)).toBe(true)
    expect(hasSignIn({ state: 'signed-in' })).toBe(true)
    expect(hasSignIn({ state: 'signed-out' })).toBe(false)
  })
})

describe('an IMAP account whose password was turned down for sending only', () => {
  const sendRefused = { id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state: 'send-refused', provider: 'imap', service: 'zoho', region: 'eu' } as const

  it('says so on its row, without saying new mail stopped', async () => {
    const { signInProblem } = await import('./accounts')
    expect(signInProblem(sendRefused)).toBe('Zoho Mail turned down the password for sending. New mail still comes in; sign in again to send.')
    expect(signInProblem({ ...sendRefused, service: 'icloud' })).toMatch(/^iCloud Mail turned down/)
  })

  it('keeps its mail and stays in From; a refused or signed-out one leaves From', async () => {
    const { hasSignIn, canSendFrom } = await import('./accounts')
    expect(hasSignIn(sendRefused)).toBe(true)
    expect(canSendFrom(sendRefused)).toBe(true)
    expect(canSendFrom({ state: 'signed-in' })).toBe(true)
    expect(canSendFrom({ state: 'refused' })).toBe(false)
    expect(canSendFrom({ state: 'signed-out' })).toBe(false)
  })
})

describe('one name for every account', () => {
  it('saves a name field only when it changed, on one line, empty for none', async () => {
    const { nameChange } = await import('./accounts')
    expect(nameChange(null, '')).toBeNull()
    expect(nameChange(undefined, '   ')).toBeNull()
    expect(nameChange('Robin Example', ' Robin  Example ')).toBeNull()
    expect(nameChange(null, ' Robin\n Example ')).toBe('Robin Example')
    expect(nameChange('Robin Example', '  ')).toBe('')
  })

  it('says what an account without its own name sends as', async () => {
    const { sentAs } = await import('./accounts')
    expect(sentAs({ provider: 'gmail' }, 'Robin Example')).toBe('Sent as Robin Example, your name above.')
    expect(sentAs({ provider: 'imap' }, 'Robin Example')).toBe('Sent as Robin Example, your name above.')
    expect(sentAs({}, null)).toBe('Sent with Gmail’s name for you, or the address alone.')
    expect(sentAs({ provider: 'imap' }, '')).toBe('Sent with the address alone.')
  })

  it('sets the one name with the service’s settings', async () => {
    const { savePreferences } = await import('./accounts')
    const sent: unknown[] = []
    const fetcher = (async (_path: string, init?: RequestInit) => {
      sent.push(JSON.parse(String(init?.body)))
      return new Response(JSON.stringify({ ownRepliesRead: true, name: 'Robin Example' }), { status: 200 })
    }) as typeof fetch
    expect(await savePreferences({ name: 'Robin Example' }, fetcher)).toEqual({ ownRepliesRead: true, name: 'Robin Example' })
    expect(sent).toEqual([{ name: 'Robin Example' }])
  })
})

describe('making an app password', () => {
  it('opens the provider’s page: Zoho’s at the data centre chosen, Apple’s, none for another server', async () => {
    const { appPasswordPage } = await import('./accounts')
    expect(appPasswordPage('zoho', 'com')).toBe('https://accounts.zoho.com/home#security/app_password')
    expect(appPasswordPage('zoho', 'com.au')).toBe('https://accounts.zoho.com.au/home#security/app_password')
    // Each as the service has it, which picks the servers.
    const { ZOHO_REGIONS } = await import('./accounts')
    const service = readFileSync('service/src/main/kotlin/org/liberationdata/mail/imap/ImapSettings.kt', 'utf8')
    const theirs = /ZOHO_REGIONS = mapOf\(([^)]*)\)/.exec(service)![1]!
    expect(ZOHO_REGIONS.map(r => [r.value, r.domain])).toEqual([...theirs.matchAll(/"([^"]+)" to "([^"]+)"/g)].map(m => [m[1], m[2]]))
    expect(appPasswordPage('zoho', 'ca')).toBe('https://accounts.zohocloud.ca/home#security/app_password')
    expect(appPasswordPage('zoho', 'evil.example/' as never)).toBe('https://accounts.zoho.com/home#security/app_password')
    expect(appPasswordPage('icloud', 'com')).toBe('https://account.apple.com/')
    expect(appPasswordPage('other', 'com')).toBeNull()
  })

  it('gives steps and a button for Zoho Mail and iCloud Mail, and a line for another server', async () => {
    const { IMAP_SERVICES } = await import('./accounts')
    for (const s of ['zoho', 'icloud'] as const) {
      expect(IMAP_SERVICES[s].steps).toHaveLength(3)
      expect(IMAP_SERVICES[s].open).toMatch(/^Open /)
    }
    // In the providers' own words (#219): Zoho's button opens App passwords itself; Apple's the account page.
    expect(IMAP_SERVICES.zoho.steps.join(' ')).toContain('it opens at Security › App passwords')
    expect(IMAP_SERVICES.zoho.steps.join(' ')).toContain('Generate New Password')
    expect(IMAP_SERVICES.icloud.steps.join(' ')).toContain('Sign-In and Security, choose App-Specific Passwords')
    expect(IMAP_SERVICES.icloud.steps.join(' ')).toContain('Generate an app-specific password')
    for (const s of ['zoho', 'icloud'] as const) expect(IMAP_SERVICES[s].notes).toContain('With your address filled in, Mail signs in as soon as the password is pasted.')
    expect(IMAP_SERVICES.other.steps).toEqual([])
    expect(IMAP_SERVICES.other.notes).toHaveLength(1)
    expect(IMAP_SERVICES.other.open).toBeNull()
  })
})

/* A Microsoft account (#217): signed in through Microsoft's page, sent from and changed like the others. */
describe('a Microsoft account', () => {
  const ms = { id: 'microsoft:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'microsoft' } as const
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
  })
  afterEach(() => {
    vi.unstubAllEnvs()
    delete (globalThis as { mailNative?: unknown }).mailNative
  })

  it('is called Outlook, says Microsoft when its sign-in ends, and is in From', async () => {
    const { canSendFrom, changePlace, providerName, sentAs, signInProblem } = await import('./accounts')
    expect(providerName(ms)).toBe('Outlook')
    expect(changePlace(ms)).toBe('in Outlook')
    expect(signInProblem({ ...ms, state: 'refused' })).toBe('Microsoft no longer accepts Mail’s sign-in, so no new mail comes in. Sign in again.')
    expect(canSendFrom(ms)).toBe(true)
    expect(canSendFrom({ ...ms, state: 'refused' })).toBe(false)
    expect(sentAs(ms, null)).toBe('Sent with the address alone.')
    expect(sentAs(ms, 'Ada')).toBe('Sent as Ada, your name above.')
  })

  it('signs in through the app’s Microsoft sign-in, naming the account signed in to again', async () => {
    const opened: (string | undefined)[] = []
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      startSignIn: async () => ({ error: 'Google’s, not this one' }),
      startMicrosoftSignIn: async (again?: string) => {
        opened.push(again)
        return { ok: true }
      },
    }
    const { signIn } = await import('./accounts')
    const fetcher = (async (url: string) =>
      new Response(
        JSON.stringify(
          url.startsWith('/api/accounts')
            ? { accounts: [ms], canSignIn: false, canSignInMicrosoft: true, signIn: { state: 'signed-in', email: 'ada@example.org' } }
            : { me: 'ada@example.org', mine: ['ada@example.org'], threads: [], next: null, total: 0 },
        ),
        { headers: { 'content-type': 'application/json' } },
      )) as unknown as typeof fetch
    expect(await signIn(fetcher, () => Promise.resolve(), () => false, undefined, {})).toEqual({ email: 'ada@example.org' })
    expect(await signIn(fetcher, () => Promise.resolve(), () => false, undefined, { again: 'ada@example.org' })).toEqual({ email: 'ada@example.org' })
    expect(opened).toEqual([undefined, 'ada@example.org'])
  })

  it('signed out of, says where Microsoft still lists Mail’s access, and names its keyring entry as a sign-in', async () => {
    const { signOut, NOT_REVOKED_MICROSOFT, leftInKeyring } = await import('./accounts')
    const answer = (done: Record<string, unknown>) =>
      (async (_: string, init?: RequestInit) =>
        new Response(init?.method === 'DELETE' ? JSON.stringify({ removed: 'x', ...done }) : '{"accounts":[],"canSignIn":true,"signIn":null}', { status: 200, headers: { 'content-type': 'application/json' } })) as unknown as typeof fetch
    expect((await signOut(ms.id, answer({ revoked: false }))).notice).toBe(NOT_REVOKED_MICROSOFT)
    expect(NOT_REVOKED_MICROSOFT).toContain('account.live.com/consent/Manage')
    expect(leftInKeyring('Liberation Data Mail|microsoft:ada@example.org')).toMatch(/^Signed out, but the sign-in for ada@example\.org is still in your keyring\./)
  })

  it('reading its mail marks it read there, as for any account', async () => {
    const { refreshAccounts } = await import('./accounts')
    const listed = new Response(JSON.stringify({ accounts: [ms], canSignIn: true, signIn: null }), { headers: { 'content-type': 'application/json' } })
    await refreshAccounts((async () => listed) as unknown as typeof fetch)
    const store = await import('./store')
    const { THREADS } = await import('./data')
    const t = THREADS.find(x => x.mailbox === 'inbox')!
    store.replaceThreads([{ ...t, unread: true, account: 'ada@example.org' }])
    const saved: string[][] = []
    store.setChangeSink(async ids => {
      saved.push([...ids])
      return []
    })
    store.markRead(t.id)
    await new Promise(r => setTimeout(r, 10))
    expect(saved).toEqual([[t.id]])
    expect(store.threadById(t.id)!.unread).toBe(false)
  })
})
