// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { copyStorage, resetPageStorageForTests, rewritePageStorage } from './pageStorage'

/* The page's storage written anew (#814), against a made-up desktop app. */
describe('the page’s storage written anew', () => {
  let answer: boolean
  let clears: number
  beforeEach(() => {
    localStorage.clear()
    resetPageStorageForTests()
    answer = true
    clears = 0
    // As the app's: the page waits for its answer (preload.cjs, sendSync).
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      clearPageStorage: () => {
        clears++
        if (answer) localStorage.clear()
        return answer
      },
    }
  })
  afterEach(() => {
    delete (globalThis as { mailNative?: unknown }).mailNative
    localStorage.clear()
  })

  it('writes back what it kept but what is dropped', () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('desk.mail.sidebar.mail.account.ada@example.org', 'folded')
    rewritePageStorage(undefined, key => key.includes('ada@example.org'))
    expect(clears).toBe(1)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.newestFirst'])
  })

  it('is done by the time it returns, so nothing of the page reads the storage cleared, as the first look would be shown again', () => {
    localStorage.setItem('mail.firstLook', 'seen 2')
    rewritePageStorage()
    // Read at once, as a render just after it would.
    expect(localStorage.getItem('mail.firstLook')).toBe('seen 2')
    expect(clears).toBe(1)
  })

  it('removes each value before it sets it again, so a page whose cache of the storage still holds it sends it to the storage', () => {
    const done: string[] = []
    const values = new Map([['mail.newestFirst', '0']])
    const page = {
      get length() {
        return values.size
      },
      key: (i: number) => [...values.keys()][i] ?? null,
      getItem: (k: string) => values.get(k) ?? null,
      setItem: (k: string, v: string) => void (done.push(`set ${k}`), values.set(k, v)),
      removeItem: (k: string) => void (done.push(`remove ${k}`), values.delete(k)),
      clear: () => values.clear(),
    } as unknown as Storage
    // The app clears Chromium's storage, which this page's cache hears of only later: its values are still there.
    ;(globalThis as { mailNative?: unknown }).mailNative = { clearPageStorage: () => true }
    rewritePageStorage(() => page)
    expect(done).toEqual(['remove mail.newestFirst', 'set mail.newestFirst'])
  })

  it('doesn’t clear it while it holds a copy of a kind not moved to the app’s files, as a crash before it is written back would lose that draft', () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.draftCopy:d-1', '{"id":"d-1"}')
    rewritePageStorage(undefined, () => false)
    expect(clears).toBe(0)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.draftCopy:d-1', 'mail.newestFirst'])
  })

  it('leaves everything as it was when the app doesn’t clear it', () => {
    answer = false
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.account.x', '1')
    rewritePageStorage(undefined, () => true)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.account.x', 'mail.newestFirst'])
  })

  it('does nothing without the desktop app, and gives no Storage of its files', () => {
    delete (globalThis as { mailNative?: unknown }).mailNative
    localStorage.setItem('mail.newestFirst', '0')
    rewritePageStorage()
    expect(localStorage.getItem('mail.newestFirst')).toBe('0')
    expect(copyStorage(['draft'], () => null)).toBeUndefined()
  })
})
