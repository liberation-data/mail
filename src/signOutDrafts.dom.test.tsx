// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Settings › Accounts: signing out says which drafts would go with the account (#66), against a made-up service. */

describe('signing out of an account with drafts', () => {
  const ID = 'gmail:ada@example.org'
  let asked: string[]
  let answer: (init?: RequestInit) => Response | Promise<Response>
  let provider: string
  /** What it says of an IMAP account's copies in Sent. */
  let copies: () => Response | Promise<Response>
  /** What the service says of a draft saved; null: as it does when it takes it. */
  let saves: ((body: string) => Response | Promise<Response>) | null
  /** What it says of a file to send. */
  let outgoing: () => Response | Promise<Response>
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    asked = []
    saves = null
    outgoing = () => Response.json({}, { status: 500 })
    answer = () => Response.json({ notCopied: 0 })
    provider = 'gmail'
    copies = () => Response.json({ notInSent: 0 })
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method) asked.push(`${init.method} ${decodeURIComponent(url)}`)
      if (url.endsWith('/drafts') && init?.method === 'POST') return answer(init)
      if (url.endsWith('/copies')) return copies()
      if (url.startsWith('/api/drafts/')) return saves ? saves(init!.body as string) : Response.json({ ...JSON.parse(init!.body as string), modifiedAt: 1 })
      if (url.startsWith('/api/outgoing?name=')) return outgoing()
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: ID, email: 'ada@example.org', name: null, state: 'signed-in', provider, contacts: null }], canSignIn: true, signIn: null })
      return Response.json({ ownRepliesRead: true, name: null })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const open = async () => {
    const { ServiceAccountsSettings } = await import('./accountsView')
    const { ToastProvider } = await import('@liberation-data/desk/react')
    render(<ToastProvider><ServiceAccountsSettings /></ToastProvider>)
    return screen.findByRole('button', { name: 'Sign out…' })
  }
  const written = (account: string) => ({ id: 'd-0000000000000001', account, kind: 'new' as const, route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: '', subject: 'Plans', html: '<p>Hi</p>', attachments: [], sendId: null, open: true, modifiedAt: 1 })
  const question = () => screen.findByRole('alertdialog', { name: 'Sign out of ada@example.org?' })
  const REMOVED = 'The account’s mail on this computer is removed, and Mail’s access to the account ends. The mail stays in Gmail, and comes back if you sign in again.'

  it.each([
    [0, 0, REMOVED],
    [1, 0, `1 draft isn’t in the account’s Drafts yet, and will be deleted. ${REMOVED}`],
    [3, 0, `3 drafts aren’t in the account’s Drafts yet, and will be deleted. ${REMOVED}`],
    [1, 1, `1 draft isn’t in the account’s Drafts yet, and will be deleted. It may have been sent from another device. ${REMOVED}`],
    [3, 1, `3 drafts aren’t in the account’s Drafts yet, and will be deleted. 1 of them may have been sent from another device. ${REMOVED}`],
  ])('%i of them not in its own Drafts, %i perhaps sent', async (notCopied, maybeSent, words) => {
    answer = () => Response.json({ notCopied, maybeSent })
    fireEvent.click(await open())
    const box = await question()
    expect(within(box).getByText(words)).toBeTruthy()
    expect(asked).toEqual([`POST /api/accounts/${ID}/drafts`])
    fireEvent.click(within(box).getByRole('button', { name: 'Sign out' }))
    await waitFor(() => expect(asked.at(-1)).toBe(`DELETE /api/accounts/${ID}`))
  })

  it.each([
    ['none', () => Response.json({ notInSent: 0 }), ''],
    ['one', () => Response.json({ notInSent: 1 }), '1 message you sent isn’t in the account’s Sent yet. It was sent, but its copy will be lost. '],
    ['two', () => Response.json({ notInSent: 2 }), '2 messages you sent aren’t in the account’s Sent yet. They were sent, but their copies will be lost. '],
    ['not known', () => Response.json({ error: 'no' }, { status: 500 }), 'Mail couldn’t check whether every message you sent is in the account’s Sent. Any copy that isn’t will be lost. '],
    ['one still being sent (#574)', () => Response.json({ notInSent: 0, sending: 1 }), '1 message is still being sent. Its copy in Sent could be lost. '],
    ['both', () => Response.json({ notInSent: 1, sending: 2 }), '1 message you sent isn’t in the account’s Sent yet. It was sent, but its copy will be lost. 2 messages are still being sent. Their copies in Sent could be lost. '],
  ])('an IMAP account: the copies of sent messages that would be lost, after the drafts (#571) - %s', async (_, said, words) => {
    provider = 'imap'
    copies = said
    answer = () => Response.json({ notCopied: 1 })
    const button = await open()
    fireEvent.click(button)
    expect(button.textContent).toBe('Checking drafts and Sent…')
    const text = (await question()).textContent
    expect(text).toContain(`1 draft isn’t in the account’s Drafts yet, and will be deleted. ${words}The account’s mail on this computer is removed`)
    expect(asked).toContain(`POST /api/accounts/${ID}/copies`)
  })

  it('says it is looking, asks once however often it is pressed, and what is being written is saved first', async () => {
    let done = () => {}
    answer = () => new Promise(resolve => (done = () => resolve(Response.json({ notCopied: 0 }))))
    const button = await open()
    const { drafts } = await import('./drafts')
    drafts.change('d-0000000000000001', () => written('ada@example.org'))
    fireEvent.click(button)
    expect(button.textContent).toBe('Checking drafts…')
    fireEvent.click(button)
    await waitFor(() => expect(asked.length).toBeGreaterThan(1))
    expect(asked).toEqual(['PUT /api/drafts/d-0000000000000001', `POST /api/accounts/${ID}/drafts`])
    expect(screen.queryByRole('alertdialog')).toBeNull()
    done()
    // Nothing written since: saving once more changes nothing, so the count is taken.
    expect(within(await question()).getByText(REMOVED)).toBeTruthy()
    expect(button.textContent).toBe('Sign out…')
  })

  it.each([
    ['ada@example.org', true],
    ['bob@example.org', false],
  ])('one from %s written on while it looks, which the count may not have', async (from, unknown) => {
    let done = () => {}
    answer = () => new Promise(resolve => (done = () => resolve(Response.json({ notCopied: 0 }))))
    const button = await open()
    const { drafts } = await import('./drafts')
    drafts.change('d-0000000000000001', () => written(from))
    fireEvent.click(button)
    await waitFor(() => expect(asked).toContain(`POST /api/accounts/${ID}/drafts`))
    drafts.change('d-0000000000000001', () => ({ ...written(from), html: '<p>Hi, and more</p>' }))
    done()
    expect(within(await question()).getByText(unknown ? UNKNOWN : REMOVED)).toBeTruthy()
    // Saved as well, so nothing typed waits behind the question.
    expect(asked.at(-1)).toBe('PUT /api/drafts/d-0000000000000001')
  })

  it('one written on as it was being saved, whose newer save isn’t answered yet: the count may not have it', async () => {
    const answers: (() => void)[] = []
    const button = await open()
    const { drafts } = await import('./drafts')
    saves = () => new Promise(resolve => answers.push(() => resolve(Response.json({ ...drafts.get('d-0000000000000001'), modifiedAt: 1 }))))
    drafts.change('d-0000000000000001', () => written('ada@example.org'))
    fireEvent.click(button)
    drafts.change('d-0000000000000001', () => ({ ...written('ada@example.org'), html: '<p>Hi, and more</p>' }))
    void drafts.flush('d-0000000000000001')
    await waitFor(() => expect(answers).toHaveLength(1))
    answers[0]!()
    await waitFor(() => expect(answers).toHaveLength(2))
    await waitFor(() => expect(asked).toContain(`POST /api/accounts/${ID}/drafts`))
    answers[1]!()
    expect(within(await question()).getByText(UNKNOWN)).toBeTruthy()
  })

  it.each([
    ['arrives in a moment', true],
    ['doesn’t', false],
  ])('a file on its way to one of them that %s: waited for, but not for long (#450)', async (_, comes) => {
    const file = { id: '0b6a2c1e-1111-4222-8333-444455556666', name: 'plan.pdf', type: 'application/pdf', size: 3, kind: 'pdf' }
    let arrive = () => {}
    outgoing = () => new Promise(resolve => (arrive = () => resolve(Response.json(file))))
    const bodies: string[] = []
    saves = body => (bodies.push(body), Response.json({ ...JSON.parse(body), modifiedAt: 1 }))
    const button = await open()
    const { drafts } = await import('./drafts')
    const { sendFiles } = await import('./sendFiles')
    const id = 'd-0000000000000001'
    const list = sendFiles.open(id, [])
    list.start()
    list.add([{ file: new File(['abc'], 'plan.pdf'), name: 'plan.pdf' }])
    drafts.add({ ...written('ada@example.org'), rev: 1, attachments: list.ids() })
    sendFiles.leave(id, () => {})
    drafts.change(id, () => ({ ...drafts.get(id)!, attachments: list.ids() }))
    fireEvent.click(button)
    await new Promise(r => setTimeout(r, 100))
    // Pressed again while it waits: asked once still.
    expect(button.textContent).toBe('Checking drafts…')
    fireEvent.click(button)
    expect(asked).not.toContain(`POST /api/accounts/${ID}/drafts`)
    if (comes) arrive()
    await waitFor(() => expect(asked).toContain(`POST /api/accounts/${ID}/drafts`), { timeout: 3000 })
    // Not come: the service is told so, and counts the draft as not copied.
    expect(JSON.parse(bodies.at(-1)!).attachments).toEqual([comes ? file.id : 'unfinished:plan.pdf'])
    await question()
    expect(asked.filter(a => a === `POST /api/accounts/${ID}/drafts`)).toHaveLength(1)
    sendFiles.drop(id)
  })

  const UNKNOWN = `Mail couldn’t check whether your drafts are also in the account’s Drafts. Any that aren’t will be deleted. ${REMOVED}`

  it('not told, it says so, and it can still be signed out of', async () => {
    answer = () => Response.json({ error: 'no' }, { status: 500 })
    fireEvent.click(await open())
    expect(within(await question()).getByText(UNKNOWN)).toBeTruthy()
  })

  it.each([
    ['ada@example.org', UNKNOWN],
    ['bob@example.org', REMOVED],
  ])('one from %s being written that the service didn’t take, which it can’t count', async (from, words) => {
    saves = () => Response.json({ error: 'full' }, { status: 500 })
    const button = await open()
    const { drafts } = await import('./drafts')
    drafts.change('d-0000000000000001', () => written(from))
    fireEvent.click(button)
    expect(within(await question()).getByText(words)).toBeTruthy()
    await drafts.remove('d-0000000000000001')
  })

  it.each([
    ['ada@example.org', [`1 draft isn’t in the account’s Drafts yet, and will be deleted. ${REMOVED}`, ['d-0000000000000001']]],
    ['bob@example.org', [REMOVED, []]],
  ] as const)('one from %s too large to keep (#445) is named to the service, which counts it among those not there', async (from, [words, named]) => {
    saves = () => Response.json({ error: 'This draft is too large to keep.' }, { status: 413 })
    let unsaved: unknown = null
    // As the service counts: those it hasn't as they are here (none), and these.
    answer = init => {
      unsaved = (JSON.parse(String(init?.body)) as { unsaved: string[] }).unsaved
      return Response.json({ notCopied: (unsaved as string[]).length, maybeSent: 0 })
    }
    const button = await open()
    const { drafts } = await import('./drafts')
    drafts.change('d-0000000000000001', () => written(from))
    fireEvent.click(button)
    expect(within(await question()).getByText(words)).toBeTruthy()
    expect(unsaved).toEqual(named)
    expect(drafts.tooLarge('d-0000000000000001')).toBe(true)
    await drafts.remove('d-0000000000000001')
  })

  it.each([
    ['ada@example.org', UNKNOWN],
    ['bob@example.org', REMOVED],
  ])('one from %s kept here when Mail last quit, not read yet, which it can’t count', async (from, words) => {
    localStorage.setItem('mail.draftCopy:d-0000000000000001', JSON.stringify({ ...written(from), rev: 2 }))
    try {
      fireEvent.click(await open())
      expect(within(await question()).getByText(words)).toBeTruthy()
    } finally {
      localStorage.removeItem('mail.draftCopy:d-0000000000000001')
    }
  })

  it.each([
    ['never settles', () => new Promise<string[]>(() => {})],
    ['fails', () => Promise.reject(new Error('no'))],
  ])('saving what is being written %s, and it can still be signed out of', async (_, flushAll) => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true })
    const button = await open()
    const { drafts } = await import('./drafts')
    vi.spyOn(drafts, 'flushAll').mockImplementation(flushAll)
    fireEvent.click(button)
    await vi.advanceTimersByTimeAsync(15_000)
    expect(within(await question()).getByText(UNKNOWN)).toBeTruthy()
  })

  it('never answered, the same after a while', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true })
    answer = () => new Promise(() => {})
    fireEvent.click(await open())
    await waitFor(() => expect(asked).toHaveLength(1))
    expect(screen.queryByRole('alertdialog')).toBeNull()
    await vi.advanceTimersByTimeAsync(15_000)
    expect(within(await question()).getByText(UNKNOWN)).toBeTruthy()
  })

  it('an IMAP account’s copies never answered of, the same (#571)', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true })
    provider = 'imap'
    copies = () => new Promise(() => {})
    fireEvent.click(await open())
    await waitFor(() => expect(asked).toHaveLength(2))
    expect(screen.queryByRole('alertdialog')).toBeNull()
    await vi.advanceTimersByTimeAsync(15_000)
    expect((await question()).textContent).toContain('Any copy that isn’t will be lost. The account’s mail on this computer')
  })
})
