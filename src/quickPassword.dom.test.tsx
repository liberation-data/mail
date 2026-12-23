// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Adding a Zoho Mail or iCloud Mail account: a password pasted in the provider's own form signs in at once (#219), against a made-up service. */

describe('pasting an app password', () => {
  let posts: Record<string, unknown>[]
  let answer: () => Response
  let hold: Promise<void> | null
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    posts = []
    hold = null
    answer = () => Response.json({ id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'imap' })
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/accounts/imap' && init?.method === 'POST') {
        posts.push(JSON.parse(String(init.body)) as Record<string, unknown>)
        await hold
        return answer()
      }
      if (url === '/api/accounts') return Response.json({ accounts: [], canSignIn: true, signIn: null })
      return Response.json({})
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  const open = async (service: 'zoho' | 'icloud' | 'other') => {
    const { ImapSheet } = await import('./accountsView')
    const onDone = vi.fn()
    render(<ImapSheet service={service} onDone={onDone} />)
    return onDone
  }
  const address = (value: string) => fireEvent.change(screen.getByLabelText('Email address'), { target: { value } })
  const field = () => screen.getByLabelText(/^(App password|Password)$/) as HTMLInputElement
  // A paste as the browser sends it: the event carries what was copied. Not cancelled, the browser would put it in itself.
  const paste = (text: string) => {
    const input = field()
    const event = new Event('paste', { bubbles: true, cancelable: true })
    Object.defineProperty(event, 'clipboardData', { value: { getData: (kind: string) => (kind === 'text/plain' ? text : '') } })
    act(() => void input.dispatchEvent(event))
    return event.defaultPrevented
  }

  it('Apple’s xxxx-xxxx-xxxx-xxxx signs in at once, as Add account does', async () => {
    const onDone = await open('icloud')
    address('ada@example.org')
    expect(paste('abcd-efgh-ijkl-mnop')).toBe(true)
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(posts).toEqual([{ provider: 'icloud', email: 'ada@example.org', password: 'abcd-efgh-ijkl-mnop' }])
  })

  it('tidies what copying adds: a line end, spaces, spaces for hyphens, a typographic hyphen', async () => {
    const { pastedAppPassword } = await import('./accounts')
    expect(pastedAppPassword('icloud', '  abcd-efgh-ijkl-mnop\n')).toBe('abcd-efgh-ijkl-mnop')
    expect(pastedAppPassword('icloud', 'abcd - efgh - ijkl - mnop')).toBe('abcd-efgh-ijkl-mnop')
    expect(pastedAppPassword('icloud', 'abcd efgh ijkl mnop')).toBe('abcd-efgh-ijkl-mnop')
    expect(pastedAppPassword('icloud', 'abcd\u2011efgh\u2011ijkl\u2011mnop')).toBe('abcd-efgh-ijkl-mnop')
    expect(pastedAppPassword('icloud', 'abcdefghijklmnop')).toBe('abcd-efgh-ijkl-mnop')
    expect(pastedAppPassword('zoho', 'a1b2 c3d4 e5f6')).toBe('a1b2c3d4e5f6')
    expect(pastedAppPassword('zoho', ' A1b2C3d4E5f6 ')).toBe('A1b2C3d4E5f6')
    expect(pastedAppPassword('zoho', 'a1b2\tc3d4\ne5f6')).toBe('a1b2c3d4e5f6')
  })

  it('leaves anything else as pasted: another form, a service’s other form, another server', async () => {
    const { pastedAppPassword } = await import('./accounts')
    for (const other of ['abcd-efgh-ijkl', 'ABCD-EFGH-IJKL-MNOP', 'abcd-efgh-ijkl-mnop-qrst', 'abc1-efgh-ijkl-mnop', 'correct horse battery', 'abcd-efgh-ijkl-mnop x', ''])
      expect(pastedAppPassword('icloud', other)).toBeNull()
    // Zoho shows its groups with spaces: hyphens may be a Zoho account password's own (no two-factor), so are kept.
    for (const other of ['a1b2c3d4e5f', 'a1b2c3d4e5f6g', 'a1b2 c3d4 e5f!', 'abcd-efgh-ijkl-mnop', 'a1b2-c3d4-e5f6', 'a1b2\u2011c3d4\u2011e5f6'])
      expect(pastedAppPassword('zoho', other)).toBeNull()
    expect(pastedAppPassword('other', 'abcd-efgh-ijkl-mnop')).toBeNull()
    expect(pastedAppPassword('other', 'a1b2c3d4e5f6')).toBeNull()
  })

  it('Zoho’s 12, in groups, are sent without spaces, to the data centre chosen', async () => {
    const onDone = await open('zoho')
    address('ada@example.org')
    expect(paste('a1b2 c3d4 e5f6')).toBe(true)
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(posts).toEqual([{ provider: 'zoho', email: 'ada@example.org', password: 'a1b2c3d4e5f6', region: 'com' }])
  })

  it('anything else pasted goes in as it is, and waits for Add account', async () => {
    await open('icloud')
    address('ada@example.org')
    expect(paste('my apple password')).toBe(false)
    await act(async () => {})
    expect(posts).toEqual([])
    expect(screen.getByRole('button', { name: 'Add account' })).toBeTruthy()
  })

  it('another server’s password never signs in on a paste', async () => {
    await open('other')
    address('ada@example.org')
    expect(paste('abcd-efgh-ijkl-mnop')).toBe(false)
    await act(async () => {})
    expect(posts).toEqual([])
  })

  it('with no address yet, or half of one, puts the password in, tidied, and waits', async () => {
    await open('icloud')
    expect(paste(' abcd-efgh-ijkl-mnop ')).toBe(true)
    expect(field().value).toBe('abcd-efgh-ijkl-mnop')
    address('ada@')
    expect(paste('abcd-efgh-ijkl-mnop')).toBe(true)
    await act(async () => {})
    expect(posts).toEqual([])
    expect(screen.queryByRole('alert')).toBeNull()
    // Then Add account sends it.
    address('ada@example.org')
    fireEvent.click(screen.getByRole('button', { name: 'Add account' }))
    await waitFor(() => expect(posts).toHaveLength(1))
    expect(posts[0]!.password).toBe('abcd-efgh-ijkl-mnop')
  })

  it('while it signs in shows Signing in…, as Add account does; a second paste meanwhile sends nothing more', async () => {
    let release!: () => void
    hold = new Promise(r => (release = r))
    const onDone = await open('icloud')
    address('ada@example.org')
    paste('abcd-efgh-ijkl-mnop')
    const busy = await screen.findByRole('button', { name: 'Signing in…' })
    expect((busy as HTMLButtonElement).disabled).toBe(true)
    expect((screen.getByRole('button', { name: 'Cancel' }) as HTMLButtonElement).disabled).toBe(true)
    // Focus stays in the field, so a screen reader is told.
    expect(screen.getByRole('status').textContent).toBe('Signing in…')
    // Taken, so the browser doesn't add it to the one being sent: the field keeps what is being tried.
    expect(paste('qrst-uvwx-yzab-cdef')).toBe(true)
    expect(field().value).toBe('abcd-efgh-ijkl-mnop')
    await act(async () => release())
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(posts).toHaveLength(1)
  })

  it('a paste then Return, or then Add account, signs in once', async () => {
    let release!: () => void
    hold = new Promise(r => (release = r))
    const onDone = await open('icloud')
    address('ada@example.org')
    paste('abcd-efgh-ijkl-mnop')
    fireEvent.submit(document.getElementById('imap-add')!)
    fireEvent.click(screen.getByRole('button', { name: 'Signing in…' }))
    await act(async () => release())
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(posts).toHaveLength(1)
  })

  it('a refused password says what Add account says, beside the field, and the sheet stays', async () => {
    const refused = 'iCloud Mail turned down the address and password. Use an app-specific password made at account.apple.com (Sign-In and Security › App-Specific Passwords), not your Apple Account password, and check the address.'
    answer = () => Response.json({ error: refused }, { status: 401 })
    const onDone = await open('icloud')
    address('ada@example.org')
    paste('abcd-efgh-ijkl-mnop')
    await waitFor(() => expect(document.querySelector('.desk-error')?.textContent).toBe(refused))
    expect(field().getAttribute('aria-invalid')).toBe('true')
    expect(screen.getByRole('status').textContent).toBe(refused)
    expect(field().value).toBe('abcd-efgh-ijkl-mnop')
    expect(onDone).not.toHaveBeenCalled()
    expect((screen.getByRole('button', { name: 'Add account' }) as HTMLButtonElement).disabled).toBe(false)
    // A new one pasted tries again.
    answer = () => Response.json({ id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'imap' })
    paste('qrst-uvwx-yzab-cdef')
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(posts.map(p => p.password)).toEqual(['abcd-efgh-ijkl-mnop', 'qrst-uvwx-yzab-cdef'])
  })

  it('signing in again: the address is kept, so a paste signs in at once', async () => {
    const { ImapSheet } = await import('./accountsView')
    const onDone = vi.fn()
    render(<ImapSheet service="zoho" again={{ id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state: 'refused', provider: 'imap', service: 'zoho', region: 'eu' } as never} onDone={onDone} />)
    paste('a1b2c3d4e5f6')
    await waitFor(() => expect(onDone).toHaveBeenCalled())
    expect(posts).toEqual([{ provider: 'zoho', email: 'ada@example.org', password: 'a1b2c3d4e5f6', region: 'eu' }])
  })

  it('says so under the steps, and the Data centre comes before the password', async () => {
    await open('zoho')
    expect(document.body.textContent).toContain('With your address filled in, Mail signs in as soon as the password is pasted.')
    const order = [...document.querySelectorAll('.desk-label')].map(l => l.textContent)
    expect(order.indexOf('Data centre')).toBeLessThan(order.indexOf('App password'))
  })
})
