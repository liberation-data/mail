/*
 * The accounts Mail is signed in to, as the service lists them (GET /api/accounts), and the changes the window can
 * make: signing in (in the browser, through the desktop app), naming an account, and signing out.
 */
import { useEffect, useState, useSyncExternalStore } from 'react'
import { loadFromService, SOURCE } from './source'

export interface AccountJson {
  readonly id: string
  readonly email: string
  readonly name: string | null
  readonly state: 'signed-in' | 'signed-out'
}
export interface SignInJson {
  readonly state: 'waiting' | 'signed-in' | 'failed'
  readonly email?: string | null
  readonly error?: string | null
}
export interface AccountsJson {
  readonly accounts: readonly AccountJson[]
  readonly canSignIn: boolean
  readonly signIn: SignInJson | null
}

interface Native {
  readonly startSignIn?: () => Promise<{ ok?: boolean; error?: string } | null>
  readonly accountsChanged?: () => void
}
const native = (): Native | undefined => (globalThis as { mailNative?: Native }).mailNative

/** What is known: null until the service has answered. */
let known: AccountsJson | null = null
const listeners = new Set<() => void>()
const set = (next: AccountsJson) => {
  known = next
  listeners.forEach(l => l())
}

/**
 * Asks the service again. Gives its answer, or null when it gave none: what was known before may be an earlier
 * sign-in's progress, which a sign-in waiting on its own mustn't take for its answer.
 */
export async function refreshAccounts(fetcher: typeof fetch = fetch): Promise<AccountsJson | null> {
  if (SOURCE !== 'service') return null
  try {
    const res = await fetcher('/api/accounts')
    if (!res.ok) return null
    set((await res.json()) as AccountsJson)
    return known
  } catch {
    // The service is starting: asked again later.
    return null
  }
}

export function useAccounts(): AccountsJson | null {
  return useSyncExternalStore(
    l => {
      listeners.add(l)
      if (listeners.size === 1 && !known) void refreshAccounts()
      return () => {
        listeners.delete(l)
      }
    },
    () => known,
  )
}

/** Signed in to at least one account (or the made-up mail, which needs none). */
export const signedIn = (a: AccountsJson | null): boolean => SOURCE !== 'service' || Boolean(a?.accounts.some(x => x.state === 'signed-in'))

/** After a sign-in or sign-out: the mail shown again from every account now signed in, and the app told. */
async function changed(fetcher: typeof fetch) {
  await refreshAccounts(fetcher)
  await loadFromService(fetcher)
  native()?.accountsChanged?.()
}

/**
 * Signs in: the desktop app opens Google's page in the browser, then this asks the service how it went every second,
 * for up to ten minutes. Resolves with the account signed in, or an error in words.
 */
export async function signIn(
  fetcher: typeof fetch = fetch,
  wait = (ms: number) => new Promise(r => setTimeout(r, ms)),
  /** Asked between checks: true stops waiting (Google can block a sign-in on its own page, and never come back). */
  cancelled: () => boolean = () => false,
): Promise<{ email?: string; error?: string; cancelled?: true }> {
  const start = native()?.startSignIn
  if (!start) return { error: 'Sign in from the Mail app: a browser tab can’t sign in.' }
  const opened = await start()
  if (!opened?.ok) return { error: opened?.error ?? 'Mail couldn’t start the sign-in.' }
  for (let i = 0; i < 600; i++) {
    await wait(1000)
    // A sign-in started later ends this one in the service, so stopping here leaves nothing behind.
    if (cancelled()) return { cancelled: true }
    const now = await refreshAccounts(fetcher)
    const s = now?.signIn
    if (s?.state === 'signed-in') {
      await changed(fetcher)
      return { email: s.email ?? undefined }
    }
    if (s?.state === 'failed') return { error: s.error ?? 'Mail couldn’t finish signing in.' }
  }
  return { error: 'The sign-in took too long. Try again.' }
}

/** A change the service makes: its answer, or an error in words. */
async function write(fetcher: typeof fetch, method: 'PUT' | 'DELETE', path: string, body?: unknown): Promise<Response | string> {
  try {
    const res = await fetcher(path, {
      method,
      ...(body === undefined ? {} : { headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) }),
    })
    if (res.ok) return res
    const said = (await res.json().catch(() => null)) as { error?: string } | null
    return said?.error ?? `The Mail service said no (HTTP ${res.status}).`
  } catch {
    return 'Mail couldn’t reach its service.'
  }
}

const accountPath = (id: string) => `/api/accounts/${encodeURIComponent(id)}`

/** Sets the name an account's mail is sent under; empty for none. Gives an error in words, or null. */
export async function renameAccount(id: string, name: string, fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'PUT', accountPath(id), { name: name.trim() || null })
  if (typeof res === 'string') return res
  await refreshAccounts(fetcher)
  return null
}

/** Signs out of an account: its sign-in and its mail on this computer go, and Mail's access at Google ends. Gives an error in words, or a notice when that access couldn't be ended. */
export async function signOut(id: string, fetcher: typeof fetch = fetch): Promise<{ readonly error: string | null; readonly notice: string | null }> {
  const res = await write(fetcher, 'DELETE', accountPath(id))
  if (typeof res === 'string') return { error: res, notice: null }
  // `revoked` false: Mail couldn't withdraw its access at Google, so the user can remove it there.
  const done = (await res.json().catch(() => null)) as { revoked?: boolean } | null
  await changed(fetcher)
  return { error: null, notice: done?.revoked === false ? NOT_REVOKED : null }
}

/** Said when signing out couldn't withdraw Mail's access at Google (offline, Google refused, or no sign-in to revoke). */
export const NOT_REVOKED =
  'Signed out, but Mail couldn’t end its access at Google. To end it, remove Mail in your Google Account, under Security, Your connections to third-party apps.'

/** The settings the Mail service acts on itself (GET /api/preferences). */
export interface Preferences {
  /** Mark my own replies from my other accounts as read. */
  readonly ownRepliesRead: boolean
}

/** The service's settings, or null while it is asked (or has none); and a setter that saves, giving an error in words. */
export function usePreferences(fetcher: typeof fetch = fetch): readonly [Preferences | null, (p: Partial<Preferences>) => Promise<string | null>] {
  const [prefs, setPrefs] = useState<Preferences | null>(null)
  useEffect(() => {
    let live = true
    fetcher('/api/preferences')
      .then(r => (r.ok ? (r.json() as Promise<Preferences>) : null))
      .then(p => live && setPrefs(p))
      .catch(() => {})
    return () => {
      live = false
    }
  }, [fetcher])
  const save = async (change: Partial<Preferences>): Promise<string | null> => {
    const before = prefs
    if (prefs) setPrefs({ ...prefs, ...change })
    const saved = await savePreferences(change, fetcher)
    if (typeof saved === 'string') {
      setPrefs(before)
      return saved
    }
    setPrefs(saved)
    return null
  }
  return [prefs, save] as const
}

/** Changes the service's settings (PUT /api/preferences): all of them as they now are, or an error in words. */
export async function savePreferences(change: Partial<Preferences>, fetcher: typeof fetch = fetch): Promise<Preferences | string> {
  const res = await write(fetcher, 'PUT', '/api/preferences', change)
  if (typeof res === 'string') return res
  return (res.json() as Promise<Preferences>).catch(() => 'Mail couldn’t reach its service.')
}

/** Gmail's own domains: an account there is called Gmail, as Apple Mail calls it. */
const GMAIL_DOMAINS = new Set(['gmail.com', 'googlemail.com'])

/**
 * A short name for each account, for the sidebar and the window's subtitle: an address is too long for either. By
 * its domain, as Apple Mail names accounts: "Gmail" for Gmail's own domains, else the domain's first part,
 * capitalised ("northwind.example" is Northwind). Two accounts that would share a name are told apart by the address's
 * own part ("Gmail · ada.lovelace"); two that still would (the same name at example.com and example.org), or an
 * address with no domain, by the whole address. Keyed by address.
 */
export function accountLabels(emails: readonly string[]): ReadonlyMap<string, string> {
  const base = (email: string) => {
    const at = email.lastIndexOf('@')
    const domain = at < 0 ? '' : email.slice(at + 1).toLowerCase()
    if (GMAIL_DOMAINS.has(domain)) return 'Gmail'
    const first = domain.split('.')[0]
    return first ? first[0]!.toUpperCase() + first.slice(1) : email
  }
  const tally = (labels: readonly string[]) => {
    const counts = new Map<string, number>()
    for (const l of labels) counts.set(l, (counts.get(l) ?? 0) + 1)
    return (l: string) => (counts.get(l) ?? 0) > 1
  }
  const bases = emails.map(base)
  const shared = tally(bases)
  const named = emails.map((e, i) => (shared(bases[i]!) ? `${bases[i]} · ${e.slice(0, e.lastIndexOf('@'))}` : bases[i]!))
  const still = tally(named)
  return new Map(emails.map((e, i) => [e, still(named[i]!) ? e : named[i]!]))
}
