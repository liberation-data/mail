// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { copyStorage, resetPageStorageForTests, rewritePageStorage, WRITTEN_ANEW_KEY } from './pageStorage'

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
    expect(rewritePageStorage(undefined, key => key.includes('ada@example.org'))).toBe(true)
    expect(clears).toBe(1)
    // Noted as written anew, so no start does it again unasked (#870).
    expect(Object.keys(localStorage).sort()).toEqual(['mail.newestFirst', WRITTEN_ANEW_KEY])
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
    expect(done).toEqual(['remove mail.newestFirst', 'set mail.newestFirst', `remove ${WRITTEN_ANEW_KEY}`, `set ${WRITTEN_ANEW_KEY}`])
  })

  it('doesn’t clear it while it holds a copy of a kind not moved to the app’s files, as a crash before it is written back would lose that draft', () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.draftCopy:d-1', '{"id":"d-1"}')
    expect(rewritePageStorage(undefined, () => false)).toBe(false)
    expect(clears).toBe(0)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.draftCopy:d-1', 'mail.newestFirst'])
  })

  it('leaves everything as it was when the app doesn’t clear it', () => {
    answer = false
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.account.x', '1')
    expect(rewritePageStorage(undefined, () => true)).toBe(false)
    // Not noted as written anew: the next start tries again.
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

/* The first start with #870: the page's storage written anew once in each profile, whether or not copies are found. */
describe('the page’s storage written anew once, with no copies to move', () => {
  let answer: boolean
  let clears: number
  const files = { list: () => [], put: () => {}, remove: () => {}, adopt: () => true }
  const nextTick = () => new Promise(resolve => setTimeout(resolve, 0))
  beforeEach(() => {
    localStorage.clear()
    resetPageStorageForTests()
    answer = true
    clears = 0
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      pageCopies: files,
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

  it('writes it anew at the first start, though it finds no copy, keeping what is live, then notes it', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.firstLook', 'seen 2')
    copyStorage(['draft', 'removal'], () => null)
    copyStorage(['outbox'], () => null)
    await nextTick()
    // Once for both kinds' modules.
    expect(clears).toBe(1)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.firstLook', 'mail.newestFirst', WRITTEN_ANEW_KEY])
    expect(localStorage.getItem('mail.newestFirst')).toBe('0')
  })

  it('doesn’t at a later start, once noted', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    copyStorage(['draft', 'removal'], () => null)
    copyStorage(['outbox'], () => null)
    await nextTick()
    expect(clears).toBe(1)
    resetPageStorageForTests()
    copyStorage(['draft', 'removal'], () => null)
    copyStorage(['outbox'], () => null)
    await nextTick()
    expect(clears).toBe(1)
  })

  it('isn’t noted when the app didn’t clear it, so the next start tries again', async () => {
    answer = false
    localStorage.setItem('mail.newestFirst', '0')
    copyStorage(['draft', 'removal'], () => null)
    copyStorage(['outbox'], () => null)
    await nextTick()
    expect(clears).toBe(1)
    expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBeNull()
    answer = true
    resetPageStorageForTests()
    copyStorage(['draft', 'removal'], () => null)
    copyStorage(['outbox'], () => null)
    await nextTick()
    expect(clears).toBe(2)
    expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBe('1')
  })

  it('isn’t noted while a copy of a kind not yet moved keeps it from being cleared, and is once that has moved', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.outbox:send-1', '{}')
    const adopted: { kind: string; id: string }[] = []
    ;(globalThis as { mailNative?: { pageCopies: unknown } }).mailNative!.pageCopies = { ...files, adopt: (list: { kind: string; id: string }[]) => (adopted.push(...list), true) }
    // Only the drafts' module has asked: the Outbox's copy is kept only here, so the storage isn't cleared.
    copyStorage(['draft', 'removal'], () => null)
    await nextTick()
    expect(clears).toBe(0)
    expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBeNull()
    // The Outbox's asks later: its copy moves, and the storage is written anew then, once.
    copyStorage(['outbox'], () => null)
    await nextTick()
    expect(adopted.map(c => `${c.kind}:${c.id}`)).toEqual(['outbox:send-1'])
    expect(clears).toBe(1)
    expect(Object.keys(localStorage).sort()).toEqual(['mail.newestFirst', WRITTEN_ANEW_KEY])
  })

  it('isn’t noted when writing it back is cut short, so the next start writes it anew again', async () => {
    localStorage.setItem('mail.newestFirst', '0')
    const real = localStorage.setItem.bind(localStorage)
    let refuse = true
    // The storage refuses what is written back after the clear.
    const spy = vi.spyOn(localStorage, 'setItem').mockImplementation((key: string, value: string) => {
      if (refuse && clears) throw new Error('QuotaExceededError')
      real(key, value)
    })
    try {
      copyStorage(['draft', 'removal'], () => null)
      copyStorage(['outbox'], () => null)
      await nextTick()
      expect(clears).toBe(1)
      expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBeNull()
      refuse = false
      resetPageStorageForTests()
      copyStorage(['draft', 'removal'], () => null)
      copyStorage(['outbox'], () => null)
      await nextTick()
      expect(clears).toBe(2)
      expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBe('1')
    } finally {
      spy.mockRestore()
    }
  })

  it('writes back what it kept when a clear the app stopped waiting for is done after all, but what was set since', () => {
    let clearedLate: (() => void) | null = null
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      clearPageStorage: () => (clears++, false),
      onPageStorageCleared: (listener: () => void) => ((clearedLate = listener), () => (clearedLate = null)),
    }
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('mail.firstLook', 'seen 2')
    expect(rewritePageStorage()).toBe(false)
    expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBeNull()
    // Done later: the storage is empty, but for what the page set since.
    localStorage.clear()
    localStorage.setItem('mail.newestFirst', '1')
    clearedLate!()
    expect(localStorage.getItem('mail.newestFirst')).toBe('1')
    expect(localStorage.getItem('mail.firstLook')).toBe('seen 2')
    expect(localStorage.getItem(WRITTEN_ANEW_KEY)).toBe('1')
    // Heard once.
    expect(clearedLate).toBeNull()
  })

  it('writes each value again when told of a late clear before this page’s cache of the storage has heard of it', () => {
    let clearedLate: (() => void) | null = null
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      clearPageStorage: () => (clears++, false),
      onPageStorageCleared: (listener: () => void) => ((clearedLate = listener), () => (clearedLate = null)),
    }
    const done: string[] = []
    const values = new Map([['mail.newestFirst', '0']])
    const page = {
      get length() {
        return values.size
      },
      key: (i: number) => [...values.keys()][i] ?? null,
      getItem: (k: string) => values.get(k) ?? null,
      setItem: (k: string, v: string) => void (done.push(`set ${k}=${v}`), values.set(k, v)),
      removeItem: (k: string) => void (done.push(`remove ${k}`), values.delete(k)),
      clear: () => values.clear(),
    } as unknown as Storage
    expect(rewritePageStorage(() => page)).toBe(false)
    // Set since, and the cache still holds all: each sent again, as the clear took them from the storage itself.
    values.set('mail.firstLook', 'seen 2')
    clearedLate!()
    expect(done).toEqual(['remove mail.newestFirst', 'set mail.newestFirst=0', 'remove mail.firstLook', 'set mail.firstLook=seen 2', `remove ${WRITTEN_ANEW_KEY}`, `set ${WRITTEN_ANEW_KEY}=1`])
  })

  it('writes back, at a late clear, what the latest rewrite read, not an earlier one, and a copy kept only here too', () => {
    let clearedLate: (() => void) | null = null
    let answer = false
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      clearPageStorage: () => (clears++, answer),
      onPageStorageCleared: (listener: () => void) => ((clearedLate = listener), () => (clearedLate = null)),
    }
    localStorage.setItem('mail.newestFirst', '0')
    localStorage.setItem('desk.mail.sidebar.mail.account.ada@example.org', 'folded')
    expect(rewritePageStorage()).toBe(false)
    // Signing out removes the account's fold; its rewrite is held up by a copy kept only here, before it asks the app.
    localStorage.removeItem('desk.mail.sidebar.mail.account.ada@example.org')
    localStorage.setItem('mail.draftCopy:d-1', '{}')
    answer = true
    expect(rewritePageStorage()).toBe(false)
    expect(clears).toBe(1)
    // The first clear is done after all, and this page's cache has heard of it.
    localStorage.clear()
    clearedLate!()
    expect(Object.keys(localStorage).sort()).toEqual(['mail.draftCopy:d-1', 'mail.newestFirst', WRITTEN_ANEW_KEY])
  })

  it('stops hearing of a late clear once one is done in time', () => {
    let hearing = false
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      clearPageStorage: () => (clears++, localStorage.clear(), true),
      onPageStorageCleared: () => ((hearing = true), () => (hearing = false)),
    }
    localStorage.setItem('mail.newestFirst', '0')
    expect(rewritePageStorage()).toBe(true)
    expect(hearing).toBe(false)
  })
})
