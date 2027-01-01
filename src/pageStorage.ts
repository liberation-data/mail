/*
 * Where the page keeps its last-resort copies (#814): drafts the service hasn't taken, Discards it hasn't answered, and
 * the Outbox's messages that are no draft. In the desktop app, in files of the app's (electron/page-copies.cjs), which
 * signing out of an account deletes; Chromium's localStorage would keep a removed value's bytes until its files next
 * compact. Without the app (development in a browser), in localStorage, as before.
 *
 * The copies keep the keys they had in localStorage (`mail.draftCopy:<id>` and the others), so drafts.ts and outbox.ts
 * read and write them through a Storage either way.
 */

/** What the desktop app's preload lends for it (electron/preload.cjs). */
export interface PageCopiesNative {
  readonly list: (kind: CopyKind) => readonly { readonly id: string; readonly value: string }[]
  readonly put: (kind: CopyKind, id: string, account: string | null, value: string) => void
  readonly remove: (kind: CopyKind, id: string) => void
  readonly adopt: (copies: readonly { kind: CopyKind; id: string; account: string | null; value: string }[]) => boolean
  /** [listener] told of a put the app couldn't keep, as `put` itself returns before the app has answered. */
  readonly onUnkept?: (listener: (kind: CopyKind, id: string) => void) => () => void
}
interface Native {
  readonly pageCopies?: PageCopiesNative
  /** Clears the page's whole localStorage, the page waiting: true once it is. */
  readonly clearPageStorage?: () => boolean
  /** [listener] told when a clear answered false (not done in time) is done after all. Gives an unsubscribe. */
  readonly onPageStorageCleared?: (listener: () => void) => () => void
}
const native = (): Native | undefined => (globalThis as { mailNative?: Native }).mailNative

export type CopyKind = 'draft' | 'removal' | 'outbox'

const KINDS: readonly CopyKind[] = ['draft', 'removal', 'outbox']

/** Each kind's localStorage prefix. */
export const COPY_PREFIXES: Readonly<Record<CopyKind, string>> = { draft: 'mail.draftCopy:', removal: 'mail.draftRemoval:', outbox: 'mail.outbox:' }

/** The kind and id a key names, or null: a key of no copy. */
function copyOf(key: string, kinds: readonly CopyKind[]): { kind: CopyKind; id: string } | null {
  for (const kind of kinds) if (key.startsWith(COPY_PREFIXES[kind])) return { kind, id: key.slice(COPY_PREFIXES[kind].length) }
  return null
}

/**
 * The account a copy is of, from its value as read: its id where the copy names that (`imap:ada@…`), else its address;
 * null: none, or none can be told. The app keeps each in a folder of its own, and a sign-out deletes the account's id's,
 * and its address's only when no other account has that (accounts.ts, SignedOut).
 */
export type AccountOf = (kind: CopyKind, value: unknown) => string | null

const accountIn = (accountOf: AccountOf, kind: CopyKind, value: string): string | null => {
  try {
    return accountOf(kind, JSON.parse(value))?.toLowerCase() || null
  } catch {
    return null
  }
}

/**
 * Noted in the page's storage once it has been written anew (#870): a Mail before this removed values from it (copies
 * sent or signed out of, where Mail was left) and left their bytes in Chromium's files. Until noted, each start writes
 * it anew, whether or not it finds copies to move.
 */
export const WRITTEN_ANEW_KEY = 'mail.pageStorageWrittenAnew'

/**
 * The copies of [kinds] as a Storage: the app's files where the app lends them, else undefined (localStorage is used).
 * The first one asked for a kind moves what localStorage kept of it before into the app's files, once each is in one
 * (a crash between leaves both, and the copy kept already wins), then has the page's storage written anew; so too when
 * it finds none, until that has been done once in this profile (WRITTEN_ANEW_KEY). When the app can't keep them,
 * localStorage is used this time, as before.
 */
export function copyStorage(kinds: readonly CopyKind[], accountOf: AccountOf, storage: () => Storage | undefined = () => globalThis.localStorage): Storage | undefined {
  const copies = native()?.pageCopies
  if (!copies) return undefined
  // The app couldn't keep them: localStorage this time, as before, and they are moved at the next start.
  if (!adoptFromStorage(copies, kinds, accountOf, storage)) return undefined
  const keys = () => kinds.flatMap(kind => copies.list(kind).map(c => COPY_PREFIXES[kind] + c.id))
  const at = (key: string) => {
    const c = copyOf(key, kinds)
    if (!c) throw new Error(`Not a copy’s key: ${key}`)
    return c
  }
  return {
    get length() {
      return keys().length
    },
    key: (index: number) => keys()[index] ?? null,
    getItem(key: string) {
      const c = copyOf(key, kinds)
      return (c && copies.list(c.kind).find(x => x.id === c.id)?.value) ?? null
    },
    setItem(key: string, value: string) {
      const { kind, id } = at(key)
      copies.put(kind, id, accountIn(accountOf, kind, value), value)
    },
    removeItem(key: string) {
      const c = copyOf(key, kinds)
      if (c) copies.remove(c.kind, c.id)
    },
    clear() {
      for (const key of keys()) this.removeItem(key)
    },
  }
}

/** Tells [listener] the id of each copy of [kind] the desktop app couldn't keep in its files. Gives an unsubscribe. */
export function whenCopyUnkept(kind: CopyKind, listener: (id: string) => void): () => void {
  const on = native()?.pageCopies?.onUnkept
  return on ? on((k, id) => k === kind && listener(id)) : () => {}
}

/** Kinds already moved from localStorage, this page. */
const adopted = new Set<CopyKind>()
let rewriteQueued = false
/** Stops hearing of a late clear (rewritePageStorage). */
let stopHearingLate = () => {}

/** Moves the copies of [kinds] from localStorage to the app's files; false when the app couldn't keep them. */
function adoptFromStorage(copies: PageCopiesNative, kinds: readonly CopyKind[], accountOf: AccountOf, storage: () => Storage | undefined): boolean {
  const todo = kinds.filter(k => !adopted.has(k))
  if (!todo.length) return true
  let s: Storage | undefined
  let found: { key: string; kind: CopyKind; id: string; value: string }[]
  let neverWrittenAnew: boolean
  try {
    s = storage()
    if (!s) return true
    neverWrittenAnew = s.getItem(WRITTEN_ANEW_KEY) === null
    found = []
    for (let i = 0; i < s.length; i++) {
      const key = s.key(i)
      const c = key === null ? null : copyOf(key, todo)
      const value = key === null ? null : s.getItem(key)
      if (c && value !== null) found.push({ key: key!, ...c, value })
    }
  } catch {
    return true // Storage refused: nothing kept there to move.
  }
  if (found.length) {
    // Removed from localStorage only once the app has each in a file.
    if (!copies.adopt(found.map(c => ({ kind: c.kind, id: c.id, account: accountIn(accountOf, c.kind, c.value), value: c.value })))) return false
    try {
      for (const c of found) s.removeItem(c.key)
    } catch {
      // Removed at the next start, which finds them kept already.
    }
  }
  // Both modules ask as Mail starts: one rewrite for them, once both have moved theirs. With no copies found too, in a
  // profile whose storage was never written anew: a Mail before left what it removed in the files (#870).
  if ((found.length || neverWrittenAnew) && !rewriteQueued) {
    rewriteQueued = true
    void Promise.resolve().then(() => {
      rewriteQueued = false
      rewritePageStorage(storage)
    })
  }
  for (const k of todo) adopted.add(k)
  return true
}

/**
 * Has the app clear the page's whole localStorage, then writes again what it kept, but the keys [drop] names: Chromium
 * then writes its files anew, without the bytes of the values removed (#814), which removing them leaves until the
 * files next compact. The page waits for the app while it clears it, so nothing of the page reads the storage cleared
 * or writes to it before it is written again: done by the time this returns. A crash before it is written again loses
 * only preferences: never while it holds a copy of a kind not moved to the app's files (the app couldn't keep them), as
 * that draft or message is kept nowhere else. Nothing happens without the app. Once written again, it is noted as
 * written anew (WRITTEN_ANEW_KEY), which no start then does again unasked. True once the app has cleared it.
 */
export function rewritePageStorage(storage: () => Storage | undefined = () => globalThis.localStorage, drop: (key: string) => boolean = () => false): boolean {
  const clear = native()?.clearPageStorage
  if (!clear) return false
  let s: Storage | undefined
  let kept: [string, string][]
  /** Copies of a kind not moved to the app's files: kept only here. */
  let only: [string, string][]
  try {
    s = storage()
    if (!s) return false
    kept = []
    only = []
    for (let i = 0; i < s.length; i++) {
      const key = s.key(i)
      const value = key === null ? null : s.getItem(key)
      if (key === null || value === null || drop(key)) continue
      if (copyOf(key, KINDS)) {
        // One of a kind moved to the app's files is never written back: the files have it, or it is of an account
        // signed out of.
        if (!copyOf(key, [...adopted])) only.push([key, value])
        continue
      }
      kept.push([key, value])
    }
  } catch {
    return false
  }
  // A clear the app gave up waiting for may still be done (the app runs one at a time, so an earlier rewrite's): written
  // back then from what this one read, the latest, as an earlier one's may hold what was removed since (an account
  // signed out of). This page's cache of the storage may not have heard of the clear yet, so each value it holds is
  // written again, as the page's own, and each read here that it doesn't.
  hearLateClear(s, [...kept, ...only])
  // A copy kept only here: not cleared at all, rather than lost should Mail stop before it is written back.
  if (only.length) return false
  let cleared: boolean
  try {
    cleared = clear() === true
  } catch {
    cleared = false
  }
  if (!cleared) return false
  stopHearingLate()
  writeBack(s, kept)
  return true
}

/** Until a rewrite reads the storage again, or one is done: [read] written back should a clear be done late. */
function hearLateClear(s: Storage, read: readonly [string, string][]): void {
  stopHearingLate()
  const late = native()?.onPageStorageCleared
  if (!late) return
  const stop = late(() => {
    stop()
    let now: [string, string][]
    try {
      now = Array.from({ length: s.length }, (_, i) => s.key(i)).flatMap(key => {
        const value = key === null ? null : s.getItem(key)
        return key === null || value === null || key === WRITTEN_ANEW_KEY ? [] : [[key, value] as [string, string]]
      })
    } catch {
      now = []
    }
    const have = new Set(now.map(([key]) => key))
    writeBack(s, [...now, ...read.filter(([key]) => !have.has(key))])
  })
  stopHearingLate = stop
}

/**
 * Writes [kept] back to [s], then notes the storage as written anew, last: should Mail stop before, the next start
 * writes it anew again.
 */
function writeBack(s: Storage, kept: readonly [string, string][]): void {
  try {
    // Removed first: Chromium tells this page's cache of the storage that it was cleared only after the page goes on,
    // and a cache still holding a value may not send the same one again; changed now, it is sent, and kept then.
    for (const [key, value] of kept) {
      s.removeItem(key)
      s.setItem(key, value)
    }
    s.removeItem(WRITTEN_ANEW_KEY)
    s.setItem(WRITTEN_ANEW_KEY, '1')
  } catch {
    // Storage refused: those preferences start as new, and the next start writes it anew again.
  }
}

/** For tests: as a page that starts again. */
export function resetPageStorageForTests() {
  adopted.clear()
  rewriteQueued = false
  stopHearingLate()
  stopHearingLate = () => {}
}
