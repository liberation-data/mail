// The page's copies in the app's files (#814): made-up drafts in a temp folder, and crashes made at each step.
import * as realFs from 'node:fs'
import { existsSync, mkdirSync, mkdtempSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import copies from './page-copies.cjs'
const { createPageCopies, folderOf } = copies

const ADA = 'ada@example.org'
const BOB = 'bob@example.org'
const draft = (id, account, words = 'Hi') => JSON.stringify({ id, account, subject: `Plans of ${account}`, html: `<p>${words}</p>` })

/** Node's fs, but the step named throws once, as if Mail stopped there. */
const crashingAt = step => {
  let crashed = false
  return new Proxy(realFs, {
    get(target, name) {
      if (name !== step) return target[name]
      return (...args) => {
        if (!crashed) {
          crashed = true
          throw Object.assign(new Error(`stopped at ${step}`), { code: 'ECRASH' })
        }
        return target[name](...args)
      }
    },
  })
}

describe('the page’s copies in the app’s files', () => {
  let dir
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'page-copies-'))
  })
  afterEach(() => rmSync(dir, { recursive: true, force: true }))
  const files = () => readdirSync(dir, { recursive: true }).filter(f => f.endsWith('.json') || f.endsWith('.tmp')).sort()

  it('keeps each by kind and id, in its account’s folder, and lists them at the next start', () => {
    const one = createPageCopies(dir)
    expect(one.put('draft', 'd-1', ADA, draft('d-1', ADA))).toBe(true)
    expect(one.put('outbox', 'send-1', BOB, '{"message":{}}')).toBe(true)
    expect(one.put('removal', 'd-2', null, '{"rev":3}')).toBe(true)
    expect(files()).toEqual([join(folderOf(BOB), 'outbox-send-1.json'), join(folderOf(ADA), 'draft-d-1.json'), join('none', 'removal-d-2.json')].sort())
    const again = createPageCopies(dir).list()
    expect(again).toHaveLength(3)
    expect(again.find(c => c.kind === 'draft')).toEqual({ kind: 'draft', id: 'd-1', value: draft('d-1', ADA) })
  })

  it('names an account’s folder by no address, the same for any case, of fixed length', () => {
    expect(folderOf('Ada@Example.org')).toBe(folderOf(ADA))
    expect(folderOf(ADA)).toMatch(/^[0-9a-f]{32}$/)
    expect(folderOf(null)).toBe('none')
    expect(folderOf(`microsoft:${'x'.repeat(320)}`)).toMatch(/^[0-9a-f]{32}$/)
    expect(folderOf(`${'x'.repeat(320)}/microsoft`)).toMatch(/^[0-9a-f]{32}$/)
    expect(folderOf('x'.repeat(341))).toBe(null)
  })

  it('refuses a kind, an id or a value it doesn’t know, so no path is made of what the page says', () => {
    const c = createPageCopies(dir)
    expect(c.put('cookie', 'd-1', ADA, '{}')).toBe(false)
    expect(c.put('draft', '../d-1', ADA, '{}')).toBe(false)
    expect(c.put('draft', 'd-1', ADA, 7)).toBe(false)
    expect(c.put('draft', 'd-1', 12, '{}')).toBe(false)
    expect(files()).toEqual([])
  })

  it('refuses a copy over 32 MiB, keeping the one before, and logs it, as the page is told it isn’t kept', () => {
    const logError = vi.fn()
    const c = createPageCopies(dir, { logError })
    c.put('outbox', 'send-1', ADA, '{"before":1}')
    expect(c.put('outbox', 'send-1', ADA, 'x'.repeat(32 * 1024 * 1024 + 1))).toBe(false)
    expect(logError).toHaveBeenCalledTimes(1)
    expect(c.list()).toEqual([{ kind: 'outbox', id: 'send-1', value: '{"before":1}' }])
  })

  it('replaces a copy with a newer one, and moves it when its account changes', () => {
    const c = createPageCopies(dir)
    c.put('draft', 'd-1', ADA, draft('d-1', ADA, 'first'))
    c.put('draft', 'd-1', ADA, draft('d-1', ADA, 'second'))
    expect(c.list()).toEqual([{ kind: 'draft', id: 'd-1', value: draft('d-1', ADA, 'second') }])
    c.put('draft', 'd-1', BOB, draft('d-1', BOB))
    expect(files()).toEqual([join(folderOf(BOB), 'draft-d-1.json')])
  })

  it('removes one, and signing out deletes the account’s folder, the other account’s kept', () => {
    const c = createPageCopies(dir)
    c.put('draft', 'd-1', ADA, draft('d-1', ADA))
    c.put('draft', 'd-2', ADA, draft('d-2', ADA))
    c.put('draft', 'd-3', BOB, draft('d-3', BOB))
    c.remove('draft', 'd-2')
    expect(c.list().map(x => x.id).sort()).toEqual(['d-1', 'd-3'])
    c.eraseAccount('ADA@example.org')
    expect(existsSync(join(dir, folderOf(ADA)))).toBe(false)
    expect(c.list().map(x => x.id)).toEqual(['d-3'])
    expect(createPageCopies(dir).list().map(x => x.id)).toEqual(['d-3'])
    // None kept for it: nothing to do.
    c.eraseAccount('kai@example.org')
    c.eraseAccount(null)
    expect(files()).toEqual([join(folderOf(BOB), 'draft-d-3.json')])
  })

  it('refuses a copy of an account signed out of in this run until it is signed in to again, and forgets that at the next start', () => {
    const logError = vi.fn()
    const c = createPageCopies(dir, { logError })
    c.put('draft', 'd-1', ADA, draft('d-1', ADA))
    c.eraseAccount(ADA)
    // A put the page made late, after the sign-out: none of it is kept again, nor moved from localStorage.
    expect(c.put('draft', 'd-2', 'Ada@Example.org', draft('d-2', ADA))).toBe(false)
    expect(c.adopt([{ kind: 'outbox', id: 'send-1', account: ADA, value: '{}' }])).toBe(true)
    expect(existsSync(join(dir, folderOf(ADA)))).toBe(false)
    expect(logError).toHaveBeenCalled()
    // Another account's, and one of none, are kept as before.
    expect(c.put('draft', 'd-3', BOB, draft('d-3', BOB))).toBe(true)
    expect(c.put('removal', 'd-4', null, '{"rev":1}')).toBe(true)
    c.signedIn([BOB.toUpperCase()])
    expect(c.put('draft', 'd-2', ADA, draft('d-2', ADA))).toBe(false)
    c.signedIn([BOB, 'ADA@example.org'])
    expect(c.put('draft', 'd-2', ADA, draft('d-2', ADA))).toBe(true)
    // Refused again once signed out of again; the next start refuses none.
    c.eraseAccount(ADA)
    expect(c.put('draft', 'd-5', ADA, draft('d-5', ADA))).toBe(false)
    expect(createPageCopies(dir).put('draft', 'd-5', ADA, draft('d-5', ADA))).toBe(true)
  })

  it('signed out of at a time, keeps its copies again only once it is listed as signed in to later (#844)', () => {
    const at = (started, run, n) => ({ started, run, n })
    const c = createPageCopies(dir)
    const kept = () => c.put('draft', 'd-1', ADA, draft('d-1', ADA))
    c.eraseAccount(ADA, at(100, 'b', 5))
    // Of this run before it, of a run before, and of another that started at once.
    for (const before of [at(100, 'b', 4), at(100, 'b', 5), at(90, 'a', 9), at(100, 'c', 9)]) {
      c.signedIn([ADA], before)
      expect(kept(), JSON.stringify(before)).toBe(false)
    }
    c.signedIn([ADA], at(100, 'b', 6))
    expect(kept()).toBe(true)
    // The service started again since.
    c.eraseAccount(ADA, at(100, 'b', 7))
    c.signedIn([ADA], at(200, 'd', 0))
    expect(kept()).toBe(true)
    // When isn't known: only a sign-in the page saw complete.
    c.eraseAccount(ADA)
    c.signedIn([ADA], at(300, 'e', 9))
    expect(kept()).toBe(false)
    c.signedIn([ADA])
    expect(kept()).toBe(true)
  })

  it('keeps two accounts of one address apart by their ids, signing out of one keeping the other’s', () => {
    const c = createPageCopies(dir)
    c.put('outbox', 'send-1', `imap:${ADA}`, '{"imap":1}')
    c.put('outbox', 'send-2', `microsoft:${ADA}`, '{"microsoft":1}')
    c.put('draft', 'd-1', ADA, draft('d-1', ADA))
    c.eraseAccount(`imap:${ADA}`)
    expect(c.list().map(x => x.id).sort()).toEqual(['d-1', 'send-2'])
    expect(c.put('outbox', 'send-3', `microsoft:${ADA}`, '{}')).toBe(true)
    expect(c.put('outbox', 'send-4', `imap:${ADA}`, '{}')).toBe(false)
    // Signed in to: the Microsoft account and the address; the IMAP one stays refused.
    c.signedIn([`microsoft:${ADA}`, ADA])
    expect(c.put('outbox', 'send-4', `imap:${ADA}`, '{}')).toBe(false)
  })

  it('gives the value kept of a copy, or null', () => {
    const c = createPageCopies(dir)
    c.put('draft', 'd-1', ADA, draft('d-1', ADA))
    expect(c.get('draft', 'd-1')).toBe(draft('d-1', ADA))
    expect(c.get('draft', 'd-2')).toBe(null)
    expect(c.get('draft', '../d-1')).toBe(null)
  })

  it('erases an account whose folder being erased was left by an erase that failed, none of its copies staying', () => {
    const c = createPageCopies(dir)
    c.put('draft', 'd-1', ADA, draft('d-1', ADA))
    // An earlier erase of it this run that couldn't delete its folder once renamed.
    mkdirSync(join(dir, `${folderOf(ADA)}.erasing`))
    writeFileSync(join(dir, `${folderOf(ADA)}.erasing`, 'draft-d-0.json'), draft('d-0', ADA))
    c.eraseAccount(ADA)
    expect(readdirSync(dir)).toEqual([])
  })

  it('takes copies from localStorage, keeping one it has already', () => {
    const c = createPageCopies(dir)
    c.put('draft', 'd-1', ADA, draft('d-1', ADA, 'newer'))
    expect(c.adopt([{ kind: 'draft', id: 'd-1', account: ADA, value: draft('d-1', ADA, 'older') }, { kind: 'outbox', id: 'send-1', account: null, value: '{}' }])).toBe(true)
    expect(c.list().sort((a, b) => a.id.localeCompare(b.id))).toEqual([{ kind: 'draft', id: 'd-1', value: draft('d-1', ADA, 'newer') }, { kind: 'outbox', id: 'send-1', value: '{}' }])
    expect(c.adopt([{ kind: 'draft', id: '../x', account: null, value: '{}' }])).toBe(false)
    expect(c.adopt('nothing')).toBe(false)
  })

  it('keeps none it took from localStorage when it couldn’t take them all, so the newer ones the page keeps there win at the next start', () => {
    // The second copy's write fails: the page goes on with localStorage this run.
    let writes = 0
    const failing = new Proxy(realFs, { get: (t, n) => (n === 'writeSync' ? (...a) => { if (++writes === 2) throw new Error('disk full'); return t.writeSync(...a) } : t[n]) })
    const c = createPageCopies(dir, { fs: failing })
    expect(c.adopt([{ kind: 'draft', id: 'd-1', account: ADA, value: draft('d-1', ADA, 'older') }, { kind: 'draft', id: 'd-2', account: BOB, value: draft('d-2', BOB) }])).toBe(false)
    expect(c.list()).toEqual([])
    expect(files()).toEqual([])
    // The next start: d-1 changed in localStorage since.
    const next = createPageCopies(dir)
    expect(next.adopt([{ kind: 'draft', id: 'd-1', account: ADA, value: draft('d-1', ADA, 'newer') }])).toBe(true)
    expect(next.list()).toEqual([{ kind: 'draft', id: 'd-1', value: draft('d-1', ADA, 'newer') }])
  })

  describe('Mail stopping at any step leaves the copy before or the one after, never neither', () => {
    for (const step of ['openSync', 'writeSync', 'fsyncSync', 'renameSync']) {
      it(`a replacement stopped at ${step}`, () => {
        createPageCopies(dir).put('draft', 'd-1', ADA, draft('d-1', ADA, 'before'))
        const logError = vi.fn()
        const c = createPageCopies(dir, { fs: crashingAt(step), logError })
        expect(c.put('draft', 'd-1', ADA, draft('d-1', ADA, 'after'))).toBe(false)
        expect(logError).toHaveBeenCalledTimes(1)
        expect(createPageCopies(dir).list()).toEqual([{ kind: 'draft', id: 'd-1', value: draft('d-1', ADA, 'before') }])
      })
    }

    it('a temp file a crash left is never read, and goes at the next start', () => {
      createPageCopies(dir).put('draft', 'd-1', ADA, draft('d-1', ADA, 'before'))
      writeFileSync(join(dir, folderOf(ADA), 'draft-d-1.json.99-1.tmp'), '{"half')
      expect(createPageCopies(dir).list()).toEqual([{ kind: 'draft', id: 'd-1', value: draft('d-1', ADA, 'before') }])
      expect(files()).toEqual([join(folderOf(ADA), 'draft-d-1.json')])
    })

    it('a move to another account stopped before the old copy went keeps the newer one alone', () => {
      const c = createPageCopies(dir, { fs: crashingAt('rmSync') })
      c.put('draft', 'd-1', ADA, draft('d-1', ADA))
      c.put('draft', 'd-1', BOB, draft('d-1', BOB)) // the old one's removal fails, as if Mail stopped
      // Made older than the new one, as it was written first.
      realFs.utimesSync(join(dir, folderOf(ADA), 'draft-d-1.json'), new Date(1000), new Date(1000))
      expect(createPageCopies(dir).list()).toEqual([{ kind: 'draft', id: 'd-1', value: draft('d-1', BOB) }])
      expect(files()).toEqual([join(folderOf(BOB), 'draft-d-1.json')])
    })

    it('an account’s erase stopped part way is finished at the next start', () => {
      const c = createPageCopies(dir)
      c.put('draft', 'd-1', ADA, draft('d-1', ADA))
      c.put('draft', 'd-2', BOB, draft('d-2', BOB))
      const stopped = createPageCopies(dir, { fs: new Proxy(realFs, { get: (t, n) => (n === 'rmSync' ? () => { throw new Error('stopped') } : t[n]) }) })
      stopped.eraseAccount(ADA)
      expect(existsSync(join(dir, `${folderOf(ADA)}.erasing`))).toBe(true)
      expect(createPageCopies(dir).list().map(x => x.id)).toEqual(['d-2'])
      expect(existsSync(join(dir, `${folderOf(ADA)}.erasing`))).toBe(false)
    })
  })

  it('takes a folder of no copies’ shape for none of its own', () => {
    mkdirSync(join(dir, 'other'))
    writeFileSync(join(dir, 'other', 'draft-d-1.json'), '{}')
    mkdirSync(join(dir, 'none'))
    writeFileSync(join(dir, 'none', 'notes.txt'), 'x')
    expect(createPageCopies(dir).list()).toEqual([])
  })
})
