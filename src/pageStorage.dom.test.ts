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
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      clearPageStorage: async () => {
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

  it('writes back what it kept but what is dropped, and a copy of a kind not moved to the app’s files', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('desk.mail.sidebar.mail.account.ada@example.org', 'folded')
    localStorage.setItem('mail.draftCopy:d-1', '{"id":"d-1"}')
    await rewritePageStorage(undefined, key => key.includes('ada@example.org'))
    expect(clears).toBe(1)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.draftCopy:d-1', 'mail.newestFirst'])
  })

  it('leaves everything as it was when the app doesn’t clear it', async () => {
    answer = false
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.account.x', '1')
    await rewritePageStorage(undefined, () => true)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.account.x', 'mail.newestFirst'])
  })

  it('does nothing without the desktop app, and gives no Storage of its files', async () => {
    delete (globalThis as { mailNative?: unknown }).mailNative
    localStorage.setItem('mail.newestFirst', '0')
    await rewritePageStorage()
    expect(localStorage.getItem('mail.newestFirst')).toBe('0')
    expect(copyStorage(['draft'], () => null)).toBeUndefined()
  })
})
