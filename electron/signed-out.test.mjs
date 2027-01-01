import { afterEach, describe, expect, it, vi } from 'vitest'
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import appProtocol from './app-protocol.cjs'
import signedOut from './signed-out.cjs'
const { createClearer, signsOut } = signedOut

const scratch = []
const tmp = () => {
  const d = mkdtempSync(join(tmpdir(), 'mail-signed-out-test-'))
  scratch.push(d)
  return d
}
afterEach(() => {
  for (const d of scratch.splice(0)) rmSync(d, { recursive: true, force: true })
})
const chromium = () => ({ flushStorageData: vi.fn(), clearCache: vi.fn(async () => {}), clearStorageData: vi.fn(async () => {}) })

describe('what Chromium keeps of an account signed out of (#819)', () => {
  it('is noted before the service hears of the sign-out, and cleared at the next start when Mail stopped then', async () => {
    const note = join(tmp(), 'signing-out')
    const ses = chromium()
    const first = createClearer({ note, session: () => ses })
    const notedThen = []
    const handler = appProtocol.appHandler({ root: tmp(), service: () => 'http://127.0.0.1:1', signingOut: first.noted, fetcher: async () => (notedThen.push(existsSync(note)), new Response('{}')) })
    await handler(new Request('mail-app://mail/api/accounts/imap%3Aada%40example.org', { method: 'DELETE' }))
    expect(notedThen).toEqual([true])
    // Stopped here: the page never said it was done.
    const next = createClearer({ note, session: () => ses })
    expect(next.signedOut(null)).toEqual(['imap:ada@example.org'])
    await next.clearLeft()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
    expect(ses.clearStorageData).toHaveBeenCalledWith({ storages: ['cookies'] })
    expect(existsSync(note)).toBe(false)
    const after = createClearer({ note, session: () => ses })
    expect(after.signedOut(null)).toEqual([])
    await after.clearLeft()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
  })

  it('is cleared as the page says the sign-out is done, and the note goes', async () => {
    const note = join(tmp(), 'signing-out')
    const ses = chromium()
    const clearer = createClearer({ note, session: () => ses })
    clearer.noted('imap:ada@example.org')
    await clearer.clear('imap:ada@example.org')
    expect(ses.flushStorageData).toHaveBeenCalled()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
    expect(existsSync(note)).toBe(false)
  })

  it('stays noted when it couldn’t be cleared, until it is', async () => {
    const note = join(tmp(), 'signing-out')
    const ses = chromium()
    const logError = vi.fn()
    const clearer = createClearer({ note, session: () => ses, logError })
    clearer.noted('imap:ada@example.org')
    ses.clearCache.mockRejectedValueOnce(new Error('no'))
    await clearer.clear('imap:ada@example.org')
    expect(logError).toHaveBeenCalledTimes(1)
    expect(existsSync(note)).toBe(true)
    await clearer.clear('imap:ada@example.org')
    expect(existsSync(note)).toBe(false)
  })

  it('tells of those asked for in this run until the page says they are done, or a sign-in to them completes (#844)', async () => {
    const note = join(tmp(), 'signing-out')
    writeFileSync(note, '["imap:old@example.org"]')
    const clearer = createClearer({ note, session: chromium })
    expect(clearer.unanswered()).toEqual([])
    for (const a of ['gmail:ada@example.org', 'imap:Bo@Example.net', 'imap:kai@example.org']) clearer.noted(a)
    clearer.signedIn(['imap:bo@example.net', 'bo@example.net'])
    await clearer.clear('gmail:ada@example.org')
    expect(clearer.unanswered()).toEqual(['imap:kai@example.org'])
  })

  it('leaves another account’s sign-out noted, asked for before or meanwhile', async () => {
    const note = join(tmp(), 'signing-out')
    const ses = chromium()
    const clearer = createClearer({ note, session: () => ses })
    clearer.noted('imap:ada@example.org')
    clearer.noted('gmail:bo@example.org')
    ses.clearCache.mockImplementationOnce(async () => clearer.noted('imap:cy@example.org'))
    await clearer.clear('imap:ada@example.org')
    expect(createClearer({ note, session: chromium }).signedOut(null)).toEqual(['gmail:bo@example.org', 'imap:cy@example.org'])
    await clearer.clear('gmail:bo@example.org')
    await clearer.clear('imap:cy@example.org')
    expect(existsSync(note)).toBe(false)
  })

  it('tells the accounts signed out of from those whose sign-out failed, or that were signed in to again', () => {
    const note = join(tmp(), 'signing-out')
    const [gone, half, still] = ['imap:ada@example.org', 'gmail:bo@example.org', 'imap:cy@example.org']
    for (const account of [gone, half, still]) createClearer({ note, session: chromium }).noted(account)
    const { signedOut } = createClearer({ note, session: chromium })
    expect(signedOut([{ id: half, state: 'signed-out' }, { id: still, state: 'signed-in' }])).toEqual([gone, half])
    // The service didn't say.
    expect(signedOut(null)).toEqual([gone, half, still])
  })

  it('has the cache cleared for a note that isn’t whole', async () => {
    const note = join(tmp(), 'signing-out')
    writeFileSync(note, '')
    const ses = chromium()
    await createClearer({ note, session: () => ses }).clearLeft()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
    expect(existsSync(note)).toBe(false)
  })

  it('a note that can’t be written stops nothing', async () => {
    const ses = chromium()
    const logError = vi.fn()
    const clearer = createClearer({ note: join(tmp(), 'none', 'signing-out'), session: () => ses, logError })
    clearer.noted('imap:ada@example.org')
    expect(logError).toHaveBeenCalledTimes(1)
    await clearer.clear('imap:ada@example.org')
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
  })

  it('is of a sign-out only', () => {
    expect(signsOut('DELETE', '/api/accounts/gmail%3Aada%40example.org')).toBe('gmail:ada@example.org')
    expect(signsOut('DELETE', '/api/accounts/sign-in')).toBeNull()
    expect(signsOut('PUT', '/api/accounts/gmail%3Aada%40example.org')).toBeNull()
    expect(signsOut('DELETE', '/api/accounts/%zz')).toBeNull()
    expect(signsOut('DELETE', '/api/drafts/1')).toBeNull()
  })
})
