import { useEffect, useSyncExternalStore } from 'react'
import { SOURCE } from './source'

/*
 * The people in the person's own address books (#499), as the Mail service has read them (GET /api/contacts): what they
 * call someone, for the sender card, and all of someone's addresses, for "from" in search. Asked for when a search or a
 * card first needs it, and again then once what is held is a minute old: a book is read again only now and then.
 */

/** Someone in an address book: `also`, what else they are found by there (another name, a nickname, where they work); `addresses` in lower case. */
export interface SavedPerson {
  readonly name: string
  readonly also: readonly string[]
  readonly addresses: readonly string[]
}

const FRESH_MS = 60_000

let people: readonly SavedPerson[] = []
/** The answer `people` was made from: the same again changes nothing. */
let answer = ''
let askedAt = -Infinity
/** How many times what is held was let go of ([forgetSavedPeople]): an answer asked for before then is no use. */
let forgotten = 0
const listeners = new Set<() => void>()
const subscribe = (l: () => void) => {
  listeners.add(l)
  return () => void listeners.delete(l)
}

/** Everyone in the address books, as last read; the same list until that changes. */
export const savedPeople = (): readonly SavedPerson[] => people

const held = new WeakMap<readonly SavedPerson[], ReadonlyMap<string, SavedPerson>>()
/** Who of [people] has each address, made once for a list. Where several do (a family), the first, as when it is suggested (ContactBook.kt). */
export function holdersOf(people: readonly SavedPerson[]): ReadonlyMap<string, SavedPerson> {
  let holders = held.get(people) as Map<string, SavedPerson> | undefined
  if (!holders) {
    held.set(people, (holders = new Map()))
    for (const p of people) for (const a of p.addresses) if (!holders.has(a)) holders.set(a, p)
  }
  return holders
}

/** Who has [address] in the address books. */
export const savedAt = (address: string): SavedPerson | undefined => holdersOf(people).get(address.toLowerCase())

/** Puts [next] in place of what is held; for tests too. */
export function setSavedPeople(next: readonly SavedPerson[]) {
  people = next
  listeners.forEach(l => l())
}

/** Lets go of everyone, and has whoever shows them ask again: which contacts Mail reads has changed (accounts.ts), or their account has gone. */
export function forgetSavedPeople() {
  forgotten += 1
  answer = ''
  askedAt = -Infinity
  setSavedPeople([])
}

/** Asks the service who is in the address books, unless it was asked within the minute. When it can't say, what is held stays. */
export async function readSavedPeople(fetcher: typeof fetch = fetch, now = Date.now()): Promise<void> {
  if (SOURCE === 'fake' || now - askedAt < FRESH_MS) return
  askedAt = now
  const asked = forgotten
  try {
    const res = await fetcher('/api/contacts')
    if (!res.ok) throw new Error(`HTTP ${res.status}`)
    const text = await res.text()
    if (text === answer || asked !== forgotten) return
    setSavedPeople((JSON.parse(text) as { people: readonly SavedPerson[] }).people)
    answer = text
  } catch {
    // No service, or an older one: asked again at the next need.
    if (asked === forgotten) askedAt = -Infinity
  }
}

/** The people in the address books, asked for while they are [needed], and again with each new [use] of them, and shown again as they come. */
export function useSavedPeople(needed: boolean, use = ''): readonly SavedPerson[] {
  const times = useSyncExternalStore(subscribe, () => forgotten, () => forgotten)
  useEffect(() => {
    if (needed) void readSavedPeople()
  }, [needed, times, use])
  return useSyncExternalStore(subscribe, savedPeople, savedPeople)
}
