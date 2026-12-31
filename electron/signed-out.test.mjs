import { afterEach, describe, expect, it, vi } from 'vitest'
import { existsSync, mkdtempSync, rmSync } from 'node:fs'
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
    expect(next.cutOff()).toBe(true)
    await next.clearLeft()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
    expect(ses.clearStorageData).toHaveBeenCalledWith({ storages: ['cookies'] })
    expect(existsSync(note)).toBe(false)
    expect(next.cutOff()).toBe(false)
    await next.clearLeft()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
  })

  it('is cleared as the page says the sign-out is done, and the note goes', async () => {
    const note = join(tmp(), 'signing-out')
    const ses = chromium()
    const clearer = createClearer({ note, session: () => ses })
    clearer.noted()
    await clearer.clear()
    expect(ses.flushStorageData).toHaveBeenCalled()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
    expect(existsSync(note)).toBe(false)
  })

  it('stays noted when it couldn’t be cleared, or another sign-out is asked for meanwhile', async () => {
    const note = join(tmp(), 'signing-out')
    const ses = chromium()
    const logError = vi.fn()
    const clearer = createClearer({ note, session: () => ses, logError })
    clearer.noted()
    ses.clearCache.mockRejectedValueOnce(new Error('no'))
    await clearer.clear()
    expect(logError).toHaveBeenCalledTimes(1)
    expect(existsSync(note)).toBe(true)
    ses.clearCache.mockImplementationOnce(async () => clearer.noted())
    await clearer.clear()
    expect(existsSync(note)).toBe(true)
    await clearer.clear()
    expect(existsSync(note)).toBe(false)
  })

  it('stays noted while a sign-out asked for before the first was done goes on', async () => {
    const note = join(tmp(), 'signing-out')
    const clearer = createClearer({ note, session: chromium })
    clearer.noted()
    clearer.noted()
    await clearer.clear()
    expect(existsSync(note)).toBe(true)
    await clearer.clear()
    expect(existsSync(note)).toBe(false)
  })

  it('a note that can’t be written stops nothing', async () => {
    const ses = chromium()
    const logError = vi.fn()
    const clearer = createClearer({ note: join(tmp(), 'none', 'signing-out'), session: () => ses, logError })
    clearer.noted()
    expect(logError).toHaveBeenCalledTimes(1)
    await clearer.clear()
    expect(ses.clearCache).toHaveBeenCalledTimes(1)
  })

  it('is of a sign-out only', () => {
    expect(signsOut('DELETE', '/api/accounts/gmail%3Aada%40example.org')).toBe(true)
    expect(signsOut('DELETE', '/api/accounts/sign-in')).toBe(false)
    expect(signsOut('PUT', '/api/accounts/gmail%3Aada%40example.org')).toBe(false)
    expect(signsOut('DELETE', '/api/drafts/1')).toBe(false)
  })
})
