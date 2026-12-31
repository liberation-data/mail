// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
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

  it('writes back what it kept but what is dropped', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('desk.mail.sidebar.mail.account.ada@example.org', 'folded')
    await rewritePageStorage(undefined, key => key.includes('ada@example.org'))
    expect(clears).toBe(1)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.newestFirst'])
  })

  it('doesn’t clear it while it holds a copy of a kind not moved to the app’s files, as a crash before it is written back would lose that draft', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.draftCopy:d-1', '{"id":"d-1"}')
    await rewritePageStorage(undefined, () => false)
    expect(clears).toBe(0)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.draftCopy:d-1', 'mail.newestFirst'])
  })

  describe('what the page writes while the app clears it', () => {
    /** A page's storage as Chromium's is: its methods on Storage's prototype, its values none of its own properties. */
    class PageStorage {
      readonly #values = new Map<string, string>()
      get length() {
        return this.#values.size
      }
      key(i: number) {
        return [...this.#values.keys()][i] ?? null
      }
      getItem(key: string) {
        return this.#values.get(key) ?? null
      }
      setItem(key: string, value: string) {
        this.#values.set(key, value)
      }
      removeItem(key: string) {
        this.#values.delete(key)
      }
      clear() {
        this.#values.clear()
      }
    }
    let page: Storage
    const keys = () => Array.from({ length: page.length }, (_, i) => page.key(i)!).sort()
    /** The app's clears asked for, each held until [release]d, as they run in another process. */
    let held: ((after: () => void) => void)[]
    /** Lets the oldest clear asked for be done, once it is asked for; [after]: what the page does just after it. */
    const release = async (after = () => {}) => {
      await vi.waitFor(() => expect(held.length).toBeGreaterThan(0))
      held.shift()!(after)
    }
    beforeEach(() => {
      page = new PageStorage() as unknown as Storage
      held = []
      ;(globalThis as { mailNative?: unknown }).mailNative = {
        clearPageStorage: () =>
          new Promise<boolean>(done => {
            held.push(after => {
              clears++
              page.clear()
              after()
              done(true)
            })
          }),
      }
    })

    it('a value written before the app clears it is written back, not lost', async () => {
      page.setItem('mail.newestFirst', '0')
      const rewritten = rewritePageStorage(() => page)
      page.setItem('mail.whereLeft', '{"place":"inbox","threads":[]}')
      page.setItem('mail.newestFirst', '1')
      await release()
      await rewritten
      expect(page.getItem('mail.whereLeft')).toBe('{"place":"inbox","threads":[]}')
      expect(page.getItem('mail.newestFirst')).toBe('1')
    })

    it('a value written or removed after the app cleared it isn’t undone by what was kept before', async () => {
      page.setItem('mail.newestFirst', '0')
      page.setItem('mail.loadImages', '1')
      const rewritten = rewritePageStorage(() => page)
      await release(() => {
        page.setItem('mail.newestFirst', '1')
        page.removeItem('mail.loadImages')
      })
      await rewritten
      expect(page.getItem('mail.newestFirst')).toBe('1')
      expect(page.getItem('mail.loadImages')).toBe(null)
    })

    it('two at once are done one after the other, the second dropping what it drops, and the storage is left as it was', async () => {
      page.setItem('mail.newestFirst', '0')
      page.setItem('desk.mail.sidebar.mail.account.ada@example.org', 'folded')
      const first = rewritePageStorage(() => page)
      const second = rewritePageStorage(() => page, key => key.endsWith('ada@example.org'))
      await release()
      await first
      await release()
      await second
      expect(clears).toBe(2)
      expect(keys()).toEqual(['mail.newestFirst'])
      expect(PageStorage.prototype.setItem.name).toBe('setItem')
      expect(PageStorage.prototype.removeItem.name).toBe('removeItem')
    })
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
