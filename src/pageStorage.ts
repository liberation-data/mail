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
}
interface Native {
  readonly pageCopies?: PageCopiesNative
  readonly clearPageStorage?: () => Promise<boolean>
}
const native = (): Native | undefined => (globalThis as { mailNative?: Native }).mailNative

export type CopyKind = 'draft' | 'removal' | 'outbox'

/** Each kind's localStorage prefix. */
export const COPY_PREFIXES: Readonly<Record<CopyKind, string>> = { draft: 'mail.draftCopy:', removal: 'mail.draftRemoval:', outbox: 'mail.outbox:' }

/** The kind and id a key names, or null: a key of no copy. */
function copyOf(key: string, kinds: readonly CopyKind[]): { kind: CopyKind; id: string } | null {
  for (const kind of kinds) if (key.startsWith(COPY_PREFIXES[kind])) return { kind, id: key.slice(COPY_PREFIXES[kind].length) }
  return null
}

/** The account a copy is of, lowercased, from its value as read; null: none, or none can be told. */
export type AccountOf = (kind: CopyKind, value: unknown) => string | null

const accountIn = (accountOf: AccountOf, kind: CopyKind, value: string): string | null => {
  try {
    return accountOf(kind, JSON.parse(value))?.toLowerCase() || null
  } catch {
    return null
  }
}

/**
 * The copies of [kinds] as a Storage: the app's files where the app lends them, else undefined (localStorage is used).
 * The first one asked for a kind moves what localStorage kept of it before into the app's files, once each is in one
 * (a crash between leaves both, and the copy kept already wins), then has the page's storage written anew. When the
 * app can't keep them, localStorage is used this time, as before.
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

/** Kinds already moved from localStorage, this page. */
const adopted = new Set<CopyKind>()
let rewriteQueued = false

/** Moves the copies of [kinds] from localStorage to the app's files; false when the app couldn't keep them. */
function adoptFromStorage(copies: PageCopiesNative, kinds: readonly CopyKind[], accountOf: AccountOf, storage: () => Storage | undefined): boolean {
  const todo = kinds.filter(k => !adopted.has(k))
  if (!todo.length) return true
  let s: Storage | undefined
  let found: { key: string; kind: CopyKind; id: string; value: string }[]
  try {
    s = storage()
    if (!s) return true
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
    // Both modules ask as Mail starts: one rewrite for them, once both have moved theirs.
    if (!rewriteQueued) {
      rewriteQueued = true
      void Promise.resolve().then(() => {
        rewriteQueued = false
        return rewritePageStorage(storage)
      })
    }
  }
  for (const k of todo) adopted.add(k)
  return true
}

/**
 * Has the app clear the page's whole localStorage, then writes again what it kept, but the keys [drop] names: Chromium
 * then writes its files anew, without the bytes of the values removed (#814), which removing them leaves until the
 * files next compact. A crash before it is written again loses only those preferences. Nothing happens without the app.
 */
export async function rewritePageStorage(storage: () => Storage | undefined = () => globalThis.localStorage, drop: (key: string) => boolean = () => false): Promise<void> {
  const clear = native()?.clearPageStorage
  if (!clear) return
  let kept: [string, string][]
  try {
    const s = storage()
    if (!s) return
    kept = []
    for (let i = 0; i < s.length; i++) {
      const key = s.key(i)
      const value = key === null ? null : s.getItem(key)
      // A copy of a kind moved to the app's files is never written back: the files have it, or it is of an account
      // signed out of. One of a kind not moved yet is, as anything else kept there.
      if (key !== null && value !== null && !drop(key) && !copyOf(key, [...adopted])) kept.push([key, value])
    }
  } catch {
    return
  }
  if (!(await clear().catch(() => false))) return
  try {
    const s = storage()
    for (const [key, value] of kept) s?.setItem(key, value)
  } catch {
    // Storage refused: those preferences start as new.
  }
}

/** For tests: as a page that starts again. */
export function resetPageStorageForTests() {
  adopted.clear()
  rewriteQueued = false
}
