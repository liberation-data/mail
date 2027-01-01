/*
 * The accounts Mail is signed in to, as the service lists them (GET /api/accounts), and the changes the window can
 * make: signing in (in the browser, through the desktop app), naming an account, and signing out.
 */
import { deskStorageKey } from '@liberation-data/desk'
import { useSyncExternalStore } from 'react'
import type { DownloadChoice } from './attachments'
import { forgetSavedPeople } from './savedPeople'
import { serviceSetting } from './serviceSetting'
import { loadFromService, setAccountsTold, SOURCE } from './source'
import { dropPhotos, setChangePlace, setKeyringOpens } from './store'
import { forgetWhereLeft } from './whereLeft'
import { rewritePageStorage } from './pageStorage'

export interface AccountJson {
  readonly id: string
  /** When a sign-in to it last completed (#844); none while it is signed out, or can't be told to be signed in to (its keyring locked), or from a service from before. */
  readonly signedInAt?: RunTime | null
  readonly email: string
  /**
   * What everything here that names an account calls it ([accountName]): a draft, the Outbox, a route, a thread, the sidebar. Its
   * address, or `<address>/<provider>` where another account had the address first (#840); the same for as long as it is
   * listed. A service from before gives none: its address.
   */
  readonly handle?: string
  readonly name: string | null
  /**
   * refused: the IMAP server turned down the password Mail has, or Google or Microsoft its sign-in, so no new mail comes in until it is signed in to again.
   * send-refused: the SMTP server turned it down: new mail still comes in, but nothing is sent until it is signed in to again.
   */
  readonly state: 'signed-in' | 'signed-out' | 'refused' | 'send-refused'
  /**
   * gmail, imap (Zoho Mail, iCloud Mail, another server) or microsoft (Outlook.com, Hotmail, Microsoft 365, through
   * Graph); a service from before IMAP gives none: Gmail.
   */
  readonly provider?: 'gmail' | 'imap' | 'microsoft'
  /** For IMAP: whose servers; none when they were lost with the list of accounts ([serversLost]). */
  readonly service?: ImapService | null
  /** Added from GNOME's Settings, which has its password (#308); signed-out: removed, or its mail turned off, there. */
  readonly gnome?: boolean
  /** Its other addresses, the person's own too (#275), lower case. A service from before gives none. */
  readonly aliases?: readonly string[]
  /** Someone else's addresses it may send as (#275), lower case: offered in From, set apart, and never the person's own. A service from before gives none. */
  readonly sendsAs?: readonly string[]
  /** For Zoho Mail: its data centre. */
  readonly region?: string | null
  /** For another server: its names, ports, security and username (never its password), for Sign in again. */
  readonly server?: {
    readonly imapHost: string
    readonly imapPort: number
    readonly imapSecurity: string
    readonly smtpHost?: string | null
    readonly smtpPort?: number | null
    readonly smtpSecurity?: string | null
    readonly username: string
  } | null
  /**
   * Its address books, where Mail can read them (Zoho's, iCloud's, Google's): whether their people are suggested, and
   * why they can't be read: turned down by the provider until it is signed in to again (Google's: its permission taken
   * back, and they are off), not offered to this copy of Mail, or failing for now. Null or none: it has none. `ask`:
   * turning them on asks Google for its permission, in the browser.
   */
  readonly contacts?: { readonly on: boolean; readonly problem?: 'refused' | 'unavailable' | 'failing' | null; readonly ask?: boolean } | null
}

/**
 * An account Mail has a sign-in for, whether or not its server takes it now: its mail is shown, and it is listed in
 * the sidebar. A refused one has its mail, and is signed in to again from Settings.
 */
export const hasSignIn = (a: Pick<AccountJson, 'state'>): boolean => a.state !== 'signed-out'

/** The name an account's section of the sidebar remembers its fold under (#734): Desk keeps it in Mail's storage scope. */
export const accountFold = (name: string): string => `mail.account.${name}`

/** What a draft, the Outbox, a route, a thread and the sidebar call [a] (`handle`). */
export const accountName = (a: Pick<AccountJson, 'email' | 'handle'>): string => a.handle ?? a.email

/** The address of the account called [name]: no domain has a slash, so what follows one is its provider. */
export const addressOf = (name: string): string => {
  const slash = name.indexOf('/', name.lastIndexOf('@'))
  return slash < 0 ? name : name.slice(0, slash)
}

/** The account called [name] among [accounts]; none when that one is gone, though another is at its address, as the service has it (Accounts.idOf). */
export const accountNamed = <A extends Pick<AccountJson, 'email' | 'handle'>>(name: string | null | undefined, accounts: readonly A[] | null | undefined): A | undefined => {
  const of = name?.toLowerCase()
  return of ? accounts?.find(a => accountName(a).toLowerCase() === of) : undefined
}

/** An account as a person is shown it: its address, and whose it is where another of [accounts] has the same (#840). */
export const accountShown = (a: Pick<AccountJson, 'email' | 'provider' | 'service'>, accounts: readonly Pick<AccountJson, 'email'>[] | null | undefined): string =>
  (accounts ?? []).filter(x => x.email.toLowerCase() === a.email.toLowerCase()).length > 1 ? `${a.email} (${providerName(a)})` : a.email

/** Forgets the fold of an account called [names] as it signs out: signed in again, it opens as a new one. */
function forgetFold(names: readonly string[]): void {
  try {
    for (const name of names) localStorage.removeItem(deskStorageKey('mail', 'sidebar', accountFold(name)))
  } catch {
    // Storage refused: nothing is kept.
  }
}

/**
 * An account From lists: one signed in, or one whose password was turned down for sending only (a send from it is
 * refused in words, saying to sign in again).
 */
export const canSendFrom = (a: Pick<AccountJson, 'state'>): boolean => a.state === 'signed-in' || a.state === 'send-refused'

/** An account in GNOME's Settings that Mail can have (#308): an IMAP one is added as it is, a Google one through Mail's own sign-in. */
export interface GnomeAccountJson {
  readonly id: string
  readonly email: string
  readonly kind: 'imap' | 'google'
  /** Whose mail, in words: Gmail, Zoho Mail, iCloud Mail, or a server's name. */
  readonly service: string
  readonly inMail: boolean
}

export interface SignInJson {
  readonly state: 'waiting' | 'signed-in' | 'failed' | 'cancelled'
  readonly email?: string | null
  readonly error?: string | null
  /** The account whose contacts it asks to read; none: a sign-in for mail. */
  readonly contacts?: string | null
}
/**
 * Where the sign-ins are kept, for every account at once: open; opening, as the service starts; locked; or missing, the
 * keyring that has them not answering. A service from before gives none: open.
 */
export type KeyringState = 'open' | 'opening' | 'locked' | 'missing'

export interface AccountsJson {
  readonly accounts: readonly AccountJson[]
  /** When they were listed: a sign-in to one not among them is later. A service from before gives none. */
  readonly now?: RunTime | null
  /** The ids of those left out as they are being signed out of (#252): that may still fail, and they are listed again then. */
  readonly leaving?: readonly string[]
  readonly keyring?: KeyringState
  /** The entries of accounts signed out of that the keyring, open, didn't let go of (#843); a service from before gives none. */
  readonly left?: readonly string[]
  readonly canSignIn: boolean
  /** Whether Microsoft accounts can be added: Mail has its Microsoft client. A service from before gives none: no. */
  readonly canSignInMicrosoft?: boolean
  readonly signIn: SignInJson | null
}

interface Native {
  readonly platform?: unknown
  readonly startSignIn?: (contacts?: string | null, email?: string) => Promise<{ ok?: boolean; error?: string } | null>
  /** Opens Microsoft's sign-in page in the browser; [again], an account's address, to sign in to it again. */
  readonly startMicrosoftSignIn?: (again?: string) => Promise<{ ok?: boolean; error?: string } | null>
  readonly accountsChanged?: () => void
  /**
   * An account was signed out of, and the page has dropped what it kept of it: the desktop app drops its cache and
   * deletes the account's files opened from Mail in other apps, by [id] as the service has it (#819), and the copies'
   * files (electron/page-copies.cjs) kept under each of [copies] (its id, and its address when no other account has that,
   * [SignedOut]), and keeps none of them until a sign-in to it completes ([signedIn]).
   */
  readonly signedOut?: (id: string, copies: readonly string[], at: RunTime | null) => void
  /** The ids, as the service has them, of the accounts asked to be signed out of in this run of the app that no page said were ([signedOut]). */
  readonly signingOut?: () => readonly string[]
  /**
   * A sign-in completed ([signedInTo]): the account's id and what it is called, lowercased. The app keeps copies under them again.
   * With [at], an account the service lists as signed in to then: it lifts what [signedOut] refuses only when that is later
   * than the sign-out, as the list may have been asked for before it ([heardOf]).
   */
  readonly signedIn?: (accounts: readonly string[], at?: RunTime) => void
}
const native = (): Native | undefined => (globalThis as { mailNative?: Native }).mailNative

/** What is known: null until the service has answered. */
let known: AccountsJson | null = null
/** What each account listed since the page started is called ([accountName]), by its id, lowercased: one on its way out is known by its id alone. */
const names = new Map<string, string>()
/**
 * What the account [id] may be called. One never listed here, as the page loaded again while it was signed out of: its address,
 * unless another listed is called that, or its address with its provider, which no other ever is.
 */
const namesOfId = (id: string): readonly string[] => {
  const name = names.get(id.toLowerCase())
  if (name) return [name]
  const address = addressIn(id)
  const own = `${address}/${id.slice(0, id.indexOf(':'))}`
  return known?.accounts.some(a => a.id.toLowerCase() !== id.toLowerCase() && accountName(a).toLowerCase() === address.toLowerCase()) ? [own] : [address, own]
}
/** What the account [id] is called, as far as is known ([namesOfId]). */
export const nameOfId = (id: string): string => namesOfId(id)[0]!
const listeners = new Set<() => void>()
const keyringListeners = new Set<() => void>()
const set = (next: AccountsJson) => {
  const opens = known !== null && keyringOpen(next) && !keyringOpen(known)
  known = next
  for (const a of next?.accounts ?? []) {
    names.set(a.id.toLowerCase(), accountName(a))
    arrived.delete(a.id.toLowerCase())
  }
  heldWith ??= aliasesIn(next)
  listeners.forEach(l => l())
  if (opens) keyringListeners.forEach(l => l())
}

/**
 * When something happened, as the service says it (its RunTime.kt): the [n]th thing of its run [run], started at
 * [started].
 */
export interface RunTime {
  readonly started: number
  readonly run: string
  readonly n: number
}

/**
 * Whether [a] is later than [b] (electron/page-copies.cjs has the same). Not when either isn't known, nor of two runs that
 * started at once: then a sign-out goes on refusing.
 */
const later = (a: RunTime | null | undefined, b: RunTime | null | undefined): boolean =>
  !!a && !!b && (a.run === b.run ? a.n > b.n : a.started > b.started)

/**
 * The ids of the accounts signed out of from this page, lowercased, each with when (null: not known), until a sign-in to
 * one completes here ([signedInTo]), or the service lists it as signed in to later than that ([heardOf], #844): one
 * finished in the browser after Cancel was pressed here. An answer asked for before the sign-out lists it with an earlier
 * time, and never takes it out. Mail starting again starts with none.
 */
const signedOutOf = new Map<string, RunTime | null>()
/**
 * Those whose sign-out gave no answer, or failed, by id lowercased, each as the service has it: signed out of once it lists
 * them no more, and they aren't on their way out, which may fail yet ([refreshAccounts]). With those an earlier page asked
 * for, as it may have loaded again before the answer: the desktop app remembers them. A sign-in since leaves it here, as it
 * may be one from before, heard of late; a list from before the latest heard of says nothing ([signedInHeard]).
 */
const unanswered = new Map<string, string>((native()?.signingOut?.() ?? []).map(id => [id.toLowerCase(), id]))
/** The latest sign-in to each account this page heard of, and told the desktop app. */
const signedInHeard = new Map<string, RunTime>()

/**
 * What the accounts listed in [now] say of sign-ins and sign-outs this page didn't see finish. The app is told of each
 * time once: it may hold a sign-out from before the page loaded again, and goes by its own.
 */
function heardOf(now: AccountsJson): void {
  for (const { id: as, signedInAt: at, ...a } of now.accounts) {
    if (!at) continue
    const id = as.toLowerCase()
    if (later(at, signedOutOf.get(id))) signedOutOf.delete(id)
    const heard = signedInHeard.get(id)
    if (heard?.run === at.run && heard.n >= at.n) continue
    signedInHeard.set(id, at)
    native()?.signedIn?.([id, accountName(a).toLowerCase()], at)
  }
}

/**
 * A sign-in to [a] completed (Google's, Microsoft's, an IMAP account's, one of GNOME's): what is kept of it is kept
 * again, in the page's storage and in the desktop app's files, under its id and what it is called (a listed account is
 * now, so a copy naming only that is kept, as [isSignedOutOf] has it). Another account called that, signed out
 * of, stays so, by its id.
 */
function signedInTo(a: Pick<AccountJson, 'id' | 'email' | 'handle' | 'signedInAt'>): void {
  const id = a.id.toLowerCase()
  names.set(id, accountName(a))
  // Signed out of again since: the answer that says so came late (#844).
  if (later(signedOutOf.get(id), a.signedInAt)) return
  signedOutOf.delete(id)
  arrived.add(id)
  // Without a time, there is none to tell a list from before it by.
  if (!a.signedInAt) unanswered.delete(id)
  else if (!later(signedInHeard.get(id), a.signedInAt)) signedInHeard.set(id, a.signedInAt)
  native()?.signedIn?.([id, accountName(a).toLowerCase()])
}
/** Accounts signed in to here that no list says yet, by id: one counts as having its name at once ([listedAs]). */
const arrived = new Set<string>()
const signOutListeners = new Set<(out: SignedOut) => void>()

/**
 * An account signed out of, lowercased: its id, and what it was called ([namesOfId]) where no other account Mail lists is
 * called that, as one signed in to since may be. A copy naming its id is of it; one naming it as it is called (a
 * draft, a new invitation) is only when no other account is: a copy that can't be told apart is kept, never erased on doubt.
 * Another account at its address is called something else (#840), and its copies are its own.
 */
export interface SignedOut {
  readonly id: string
  readonly names: readonly string[]
}

/** Whether a copy naming the account [id] (its id: null when it says only what it is called, [name]) is of [out]. */
export const isCopyOf = (out: SignedOut, name: string | null | undefined, id: string | null = null): boolean =>
  id ? id.toLowerCase() === out.id : !!name && out.names.includes(name.toLowerCase())

/** Whether an account other than those signed out of here is listed as [name] (lowercased), signed in to and not listed yet, or on its way out, as that may fail yet. */
const listedAs = (name: string, but: string | null = null): boolean =>
  [...(known?.accounts ?? []).map(a => ({ id: a.id, name: accountName(a) })), ...[...(known?.leaving ?? []), ...arrived].map(id => ({ id, name: nameOfId(id) }))].some(a => a.name.toLowerCase() === name && a.id.toLowerCase() !== but && !signedOutOf.has(a.id.toLowerCase()))
/** The address in an account's id (`imap:ada@example.org`). */
const addressIn = (id: string): string => id.slice(id.indexOf(':') + 1)

/**
 * Whether what names the account [id] (null: only what it is called, [name]) is of an account signed out of since the page started, and
 * not signed in to again: nothing of it is kept in the page's storage (a draft's copy, a message of the Outbox), as
 * signing out erases the account's data from disk, not only from Mail's view. Named only as it is called, it is when no
 * other account is called that.
 */
export const isSignedOutOf = (name: string | null | undefined, id: string | null = null): boolean => {
  if (id) return signedOutOf.has(id.toLowerCase())
  const of = name?.toLowerCase()
  return !!of && [...signedOutOf.keys()].some(s => namesOfId(s).some(n => n.toLowerCase() === of)) && !listedAs(of)
}

/** Told each account signed out of, once it is: to drop what is kept of it in the page's storage at once. */
export function whenSignedOut(listener: (out: SignedOut) => void): () => void {
  signOutListeners.add(listener)
  return () => void signOutListeners.delete(listener)
}

/** The accounts as last known: null until the service has answered. */
export const knownAccounts = (): AccountsJson | null => known

/** Whether Mail can read the sign-ins now. */
export const keyringOpen = (a: Pick<AccountsJson, 'keyring'> | null): boolean => (a?.keyring ?? 'open') === 'open'

/** Told each time the keyring is found open after it wasn't, by Unlock or by anything else. */
export function whenKeyringOpens(listener: () => void): () => void {
  keyringListeners.add(listener)
  return () => {
    keyringListeners.delete(listener)
  }
}

setKeyringOpens(
  () =>
    new Promise<void>(opened => {
      const stop = whenKeyringOpens(() => {
        stop()
        opened()
      })
      // Opened as it was asked, the change may be told already: asked once more, a moment later.
      setTimeout(() => void refreshAccounts().then(now => now && keyringOpen(now) && (stop(), opened())), 2000)
    }),
)

/** Said wherever new mail can't come for want of the keyring; null: it can. */
export function keyringWords(state: KeyringState | undefined): string | null {
  if (state === 'locked') return KEYRING_LOCKED
  if (state === 'missing') return 'Your keyring isn’t answering. Mail gets new mail once it does.'
  return null
}

export const KEYRING_LOCKED = 'Your keyring is locked. Unlock it to get new mail.'

/** Has the system ask the person to unlock the keyring. What comes of it is told by the service (an `accounts` event). */
export async function unlockKeyring(fetcher: typeof fetch = fetch): Promise<void> {
  await write(fetcher, 'POST', '/api/keyring/unlock')
}

/** The sign-ins in [entries], in words: the address each is for. */
export function leftWords(entries: readonly string[]): string {
  const emails = [...new Set(entries.map(e => entryName(e).replace(/^(imap|microsoft):/, '')))]
  const one = entries.length === 1
  return `You signed out of ${list(emails)}, but the old sign-in${one ? '' : 's'} ${one ? 'is' : 'are'} still in ${keyringName()}.`
}
/** Said once [entries] are removed. */
export const leftGone = (entries: readonly string[]): string => `The old sign-in${entries.length === 1 ? ' was' : 's were'} removed from ${keyringName()}.`
const list = (of: readonly string[]) => (of.length < 2 ? (of[0] ?? '') : `${of.slice(0, -1).join(', ')} and ${of[of.length - 1]}`)
const entryName = (entry: string) => entry.slice(entry.indexOf('|') + 1)
const keyringName = () => ({ win32: 'Credential Manager', darwin: 'your Keychain' })[String(native()?.platform)] ?? 'your keyring'

/** What to do about [entries] that Mail couldn't remove, in the system's own app. */
function removeYourself(entries: readonly string[]): string {
  const platform = native()?.platform
  const it = entries.length === 1 ? 'it' : 'them'
  const named = list(entries.map(e => `“${platform === 'darwin' ? entryName(e) : e}”`))
  if (platform === 'win32') return `To remove ${it} yourself, open Credential Manager, choose Windows Credentials, and remove ${named}, and any with “#” after that name.`
  if (platform === 'darwin') return `To remove ${it} yourself, open Keychain Access, search for “Liberation Data Mail”, and delete the ${entries.length === 1 ? 'one with the account' : 'ones with the accounts'} ${named}.`
  return `To remove ${it} yourself, open your keyring app (Passwords and Keys, KWalletManager or KeePassXC) and delete ${named}.`
}

/** Removes what accounts signed out of left in the keyring, which may ask the person. Gives an error in words, or null: all gone. */
export async function removeLeft(fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'POST', '/api/keyring/remove')
  await refreshAccounts(fetcher)
  if (typeof res === 'string') return res
  const { left = [] } = (await res.json().catch(() => ({}))) as { left?: readonly string[] }
  return left.length ? `Mail couldn’t remove ${left.length === 1 ? 'it' : 'them'} from ${keyringName()}. ${removeYourself(left)}` : null
}

/** The requests made, and the one `known` is from: an answer to an earlier one never replaces it, however late (#84). */
let asked = 0
let knownFrom = 0

/**
 * Asks the service again. Gives its answer, or a later request's that came first; null when it gave none: what was
 * known before may be an earlier sign-in's progress, which a sign-in waiting on its own mustn't take for its answer.
 */
export async function refreshAccounts(fetcher: typeof fetch = fetch): Promise<AccountsJson | null> {
  if (SOURCE !== 'service') return null
  const at = ++asked
  try {
    const res = await fetcher('/api/accounts')
    if (!res.ok) return null
    const next = (await res.json()) as AccountsJson
    if (at > knownFrom) {
      knownFrom = at
      // Before anyone hears of the accounts: what they keep then is kept.
      heardOf(next)
      set(next)
      for (const [key, id] of [...unanswered]) {
        if (!next.accounts.some(a => a.id === id) && !next.leaving?.includes(id) && !later(signedInHeard.get(key), next.now)) dropKept(id, next.now ?? null)
      }
    }
    return known
  } catch {
    // The service is starting: asked again later.
    return null
  }
}

/**
 * What the accounts whose copies kept here stay as the page starts are called: those listed, and those on their way out, as
 * that may fail yet (once it is done, theirs are dropped: `unanswered`). Null: not known.
 */
export async function accountsKept(): Promise<readonly string[] | null> {
  const now = await refreshAccounts()
  // Also one the desktop app didn't name as the page loaded: else its copies would stay until the next start.
  for (const id of now?.leaving ?? []) unanswered.set(id.toLowerCase(), id)
  return now && [...now.accounts.map(accountName), ...(now.leaving ?? []).flatMap(namesOfId)]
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

/** Whether an account has been signed out of: Mail has it no more. */
export const signedOut = (id: string): boolean => known !== null && !known.accounts.some(a => a.id === id)

/** Signed in to at least one account (or the made-up mail, which needs none). */
export const signedIn = (a: AccountsJson | null): boolean => SOURCE !== 'service' || Boolean(a?.accounts.some(hasSignIn))

/** Every alias of every account when the mail held was last asked for whole; null until the accounts are known. */
let heldWith: string | null = null

/** Every alias of every account, to compare. */
const aliasesIn = (a: AccountsJson | null): string => (a?.accounts ?? []).flatMap(x => x.aliases ?? []).sort().join()

/** The service says a sign-in stopped working, or works again: Settings says so at once, and so does the app. True: the aliases changed. */
setAccountsTold(async () => {
  const now = await refreshAccounts()
  if (!now) return false
  native()?.accountsChanged?.()
  // Not by what was known before this: another answer (Settings saving them, say) may have brought them already.
  const changed = aliasesIn(now) !== heldWith
  heldWith = aliasesIn(now)
  return changed
})

/** After a sign-in or sign-out: the mail shown again from every account now signed in, and the app told. */
async function changed(fetcher: typeof fetch) {
  const now = await refreshAccounts(fetcher)
  // Whole, so an alias that went with its account, given again later, is a change again.
  if ((await loadFromService(fetcher)) && now) heldWith = aliasesIn(now)
  native()?.accountsChanged?.()
}

/**
 * Signs in: the desktop app opens Google's page in the browser, then this asks the service how it went every second,
 * for up to ten minutes. Resolves with the account signed in, or an error in words. With [contacts], an account's id:
 * Google is asked to let Mail read its contacts too, and they are on once it resolves with no error. With [microsoft],
 * it is Microsoft's page, for a new account or ([microsoft].again) one Mail has.
 */
export async function signIn(
  fetcher: typeof fetch = fetch,
  wait = (ms: number) => new Promise(r => setTimeout(r, ms)),
  /** Asked between checks: true stops waiting (Google can block a sign-in on its own page, and never come back). */
  cancelled: () => boolean = () => false,
  contacts?: string,
  microsoft?: { readonly again?: string },
  /** For a sign-in to Google: the address it is for, filled in on Google's page. */
  email?: string,
): Promise<{ email?: string; error?: string; cancelled?: true }> {
  const n = native()
  const start = microsoft ? n?.startMicrosoftSignIn : n?.startSignIn
  if (!start) return { error: 'Sign in from the Mail app: a browser tab can’t sign in.' }
  const opened = await (microsoft ? start(microsoft.again) : contacts ? start(contacts) : email ? n!.startSignIn!(null, email) : start())
  if (!opened?.ok) return { error: opened?.error ?? 'Mail couldn’t start the sign-in.' }
  for (let i = 0; i < 600; i++) {
    await wait(1000)
    // A sign-in started later ends this one in the service, so stopping here leaves nothing behind.
    if (cancelled()) return { cancelled: true }
    const now = await refreshAccounts(fetcher)
    const s = now?.signIn
    // Another one since took this one's place, which ended it: what it says isn't about this one.
    if (s && (s.contacts ?? null) !== (contacts ?? null)) return { cancelled: true }
    if (s?.state === 'signed-in') {
      // Its account, as this answer lists it: a sign-in for contacts is to an account signed in to already.
      const email = s.email?.toLowerCase()
      const mine = !contacts && email ? now!.accounts.find(a => a.email.toLowerCase() === email && (a.provider ?? 'gmail') === (microsoft ? 'microsoft' : 'gmail')) : undefined
      if (mine) signedInTo(mine)
      await changed(fetcher)
      return { email: s.email ?? undefined }
    }
    if (s?.state === 'cancelled') return { cancelled: true }
    if (s?.state === 'failed') return { error: s.error ?? 'Mail couldn’t finish signing in.' }
  }
  return { error: 'The sign-in took too long. Try again.' }
}

/** Asks the service for a change: its answer, or why not in words ([said]: by status, where the service says it another way). */
export async function write(fetcher: typeof fetch, method: 'POST' | 'PUT' | 'DELETE', path: string, body?: unknown, said: Readonly<Record<number, string>> = {}): Promise<Response | string> {
  try {
    const text = body === undefined ? undefined : JSON.stringify(body)
    const res = await fetcher(path, {
      method,
      // A setting saved as the page goes (pagehide) still reaches the service, as a draft does; a long list can't be sent so.
      ...(method === 'PUT' && (text?.length ?? 0) < 60_000 ? { keepalive: true } : {}),
      ...(text === undefined ? {} : { headers: { 'Content-Type': 'application/json' }, body: text }),
    })
    if (res.ok) return res
    const answer = (await res.json().catch(() => null)) as { error?: string } | null
    return said[res.status] ?? answer?.error ?? `The Mail service said no (HTTP ${res.status}).`
  } catch {
    return 'Mail couldn’t reach its service.'
  }
}

const accountPath = (id: string) => `/api/accounts/${encodeURIComponent(id)}`

/** Sets the name an account's mail is sent under, over the one name for every account; empty for none. Gives an error in words, or null. */
export async function renameAccount(id: string, name: string, fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'PUT', accountPath(id), { name: name.trim() || null })
  if (typeof res === 'string') return res
  await refreshAccounts(fetcher)
  return null
}

/** Sets an IMAP account's other addresses, all of them (#275): the service tells of the change. Gives an error in words, or null. */
export async function setAliases(id: string, aliases: readonly string[], fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'PUT', accountPath(id), { aliases })
  if (typeof res === 'string') return res
  await refreshAccounts(fetcher)
  return null
}

/** Suggests people from an account's address books, or no longer: those read are then removed from this computer. Gives an error in words, or null. */
export async function suggestContacts(id: string, on: boolean, fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'PUT', accountPath(id), { contacts: on })
  if (typeof res === 'string') return res
  forgetSavedPeople()
  if (!on) dropPhotos()
  await refreshAccounts(fetcher)
  return null
}

/** Gives up asking Google for an account's contacts: a yes said in the browser after this changes nothing. */
export async function cancelContacts(id: string, fetcher: typeof fetch = fetch): Promise<void> {
  await write(fetcher, 'DELETE', `/api/accounts/sign-in?contacts=${encodeURIComponent(id)}`)
  await refreshAccounts(fetcher)
}

/** This computer's own address books (GET /api/contacts/computer): whether it has any Mail can read, whether it does, and whether it has failed to for a while. */
export interface ComputerContacts {
  readonly available: boolean
  readonly on: boolean
  readonly failing: boolean
}

/** Under "Suggest people from this computer's contacts": what is read, and that none of it is kept on disk. */
export const COMPUTER_CONTACTS_HELP =
  'Mail reads names, organisations, email addresses and photos from this computer’s address books: those GNOME Contacts and Evolution show, your online accounts’ included. They are used in search and on sender cards too. Mail never changes them, and holds them only while it runs. Turning it off forgets them.'

/** A setting as the service keeps it; null from one from before it. Throws when the service is away or starting (the app answers 502 or 503 for it). */
export async function askSetting<T>(path: string): Promise<T | null> {
  const res = await fetch(path)
  if (res.ok) return (await res.json()) as T
  if (res.status === 404) return null
  throw new Error(`HTTP ${res.status}`)
}

/** This computer's contacts were turned on or off: what the page holds of them goes. */
const contactsTurned = (on?: boolean) => {
  forgetSavedPeople()
  if (!on) dropPhotos()
}

const computerContacts = serviceSetting<ComputerContacts>(
  async () => {
    const contacts = await askSetting<ComputerContacts>('/api/contacts/computer')
    return contacts?.available ? contacts : null
  },
  async ({ on }) => {
    const res = await write(fetch, 'PUT', '/api/contacts/computer', { on })
    if (typeof res === 'string') return res
    contactsTurned(on)
    const contacts = (await res.json().catch(() => 'Mail couldn’t reach its service.')) as ComputerContacts | string
    return typeof contacts === 'string' || contacts.available ? contacts : null
  },
  // Turned, though the answer to that was lost (#561), or in another window.
  (before, now) => {
    if (before.on !== now.on) contactsTurned(now.on)
  },
)

/** This computer's contacts, or null where there are none to read or while the service is asked; and the switch, giving an error in words. */
export function useComputerContacts(): readonly [ComputerContacts | null, (on: boolean) => Promise<string | null>] {
  return [computerContacts.use(), on => computerContacts.save({ on, failing: false })] as const
}

/** The accounts in GNOME's Settings that Mail can have; none on another desktop, or while GNOME doesn't say. */
export async function gnomeAccounts(fetcher: typeof fetch = fetch): Promise<readonly GnomeAccountJson[]> {
  try {
    const res = await fetcher('/api/accounts/gnome')
    return res.ok ? (((await res.json()) as { accounts?: readonly GnomeAccountJson[] }).accounts ?? []) : []
  } catch {
    return []
  }
}

/** Adds one of GNOME's IMAP accounts, its password left there. Gives an error in words, or null. */
export async function addGnomeAccount(id: string, fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'POST', '/api/accounts/gnome', { id })
  if (typeof res === 'string') return res
  // Answered as an IMAP account's sign-in is: the account.
  const added = (await res.json().catch(() => null)) as AccountJson | null
  if (typeof added?.id === 'string' && typeof added.email === 'string') signedInTo(added)
  await changed(fetcher)
  return null
}

/** Drafts that signing out would delete for good, and how many of them may have been sent from another device. */
export interface DraftsLeft {
  readonly notCopied: number
  readonly maybeSent: number
}

/** The longest signing out waits to hear of an account's drafts, saving them here included (ms): the service gives copying them 10 s. A file on its way to one has had its moment before this (`askToLeave`). */
const DRAFTS_WAIT_MS = 15_000

/**
 * Before signing out of an account: what is being written is saved (`save`: the account's drafts as the service now has them, each with its revision; null when it didn't take them all), its
 * drafts are copied to its own Drafts, and how many still aren't there is given, and how many of those another device may have sent (#179). Null when that isn't known: the service
 * can't count what it doesn't have, one written on while it looked included. Never rejects, nor waits longer than that, so the account can always be signed out of (#66).
 * `unsaved`: its drafts too large to keep (#445), which the service hasn't as they are here, or at all: counted among them, once each.
 */
export async function draftsNotCopied(id: string, save: () => Promise<string | null>, unsaved: () => readonly string[] = () => [], fetcher: typeof fetch = fetch): Promise<DraftsLeft | null> {
  const ask = async () => {
    const saved = await save()
    const res = await write(fetcher, 'POST', `${accountPath(id)}/drafts`, { unsaved: unsaved() })
    if (saved === null || typeof res === 'string') return null
    const left = (await res.json()) as Partial<DraftsLeft>
    if ((await save()) !== saved) return null
    return typeof left.notCopied === 'number' ? { notCopied: left.notCopied, maybeSent: left.maybeSent ?? 0 } : null
  }
  return Promise.race([ask().catch(() => null), new Promise<null>(done => setTimeout(() => done(null), DRAFTS_WAIT_MS))])
}

/** What signing out would do to an account's drafts not in its own Drafts, as they are here ([left]; null: not known), to say before it is done; none when each is there. */
export const draftsLost = (left: DraftsLeft | null): string => {
  if (!left) return 'Mail couldn’t check whether your drafts are also in the account’s Drafts. Any that aren’t will be deleted. '
  const { notCopied: n, maybeSent } = left
  if (n === 0) return ''
  const sent = maybeSent === 0 ? '' : `${n === 1 ? 'It' : `${maybeSent} of them`} may have been sent from another device. `
  return `${n === 1 ? '1 draft isn’t' : `${n} drafts aren’t`} in the account’s Drafts yet, and will be deleted. ${sent}`
}

/** What signing out could do to an account's Sent: messages that went and aren't in it, and ones still being sent. */
export interface CopiesLeft {
  readonly notInSent: number
  readonly sending: number
}

/**
 * Before signing out of an account: the copies in its Sent that Mail still has to make are made (an IMAP account's, #571), and how many
 * still aren't is given, and how many messages are still being sent (#574). Null when that isn't known. Never rejects, nor waits longer than for the drafts.
 */
export async function copiesNotInSent(id: string, fetcher: typeof fetch = fetch): Promise<CopiesLeft | null> {
  const ask = async () => {
    const res = await write(fetcher, 'POST', `${accountPath(id)}/copies`)
    if (typeof res === 'string') return null
    const { notInSent, sending } = (await res.json()) as { notInSent?: unknown; sending?: unknown }
    return typeof notInSent === 'number' ? { notInSent, sending: typeof sending === 'number' ? sending : 0 } : null
  }
  return Promise.race([ask().catch(() => null), new Promise<null>(done => setTimeout(() => done(null), DRAFTS_WAIT_MS))])
}

/** What signing out would do to the copies of sent messages not in the account's Sent yet ([left]; null: not known), to say before it is done; none when each is there. */
export const copiesLost = (left: CopiesLeft | null): string => {
  if (left === null) return 'Mail couldn’t check whether every message you sent is in the account’s Sent. Any copy that isn’t will be lost. '
  const { notInSent: n, sending } = left
  const going = sending === 0 ? '' : sending === 1 ? '1 message is still being sent. Its copy in Sent could be lost. ' : `${sending} messages are still being sent. Their copies in Sent could be lost. `
  if (n === 0) return going
  return (n === 1 ? '1 message you sent isn’t in the account’s Sent yet. It was sent, but its copy will be lost. ' : `${n} messages you sent aren’t in the account’s Sent yet. They were sent, but their copies will be lost. `) + going
}

/** Drops what the page and the desktop app keep of the account [id], signed out of [at] then (null: not known). */
function dropKept(id: string, at: RunTime | null): void {
  unanswered.delete(id.toLowerCase())
  // A sign-in since, heard of already, is to be told again after this.
  signedInHeard.delete(id.toLowerCase())
  const called = namesOfId(id)
  forgetWhereLeft(id, called)
  forgetFold(called)
  // What the page keeps of it in its own storage goes now, and none is kept again ([isSignedOutOf]): by its id, and by
  // what it is called only when no other account is called that, as a copy can't be told apart then, and is kept.
  const account = id.toLowerCase()
  const out: SignedOut = { id: account, names: called.map(n => n.toLowerCase()).filter(n => !listedAs(n, account)) }
  signedOutOf.set(account, at)
  for (const l of signOutListeners) {
    try {
      l(out)
    } catch {
      // Storage refused: what is left is dropped at the next start, as its account is gone.
    }
  }
  native()?.signedOut?.(id, [account, ...out.names], at)
  // Then the page's localStorage is written anew, without the bytes of what was removed of it (where Mail was left, the
  // account's fold), which Chromium's files would keep until they next compact (#814). Nothing else there names it.
  // Its fold's key, exactly: another account's address may hold this one's (nada@…, ada@….au).
  const folds = called.map(n => deskStorageKey('mail', 'sidebar', accountFold(n)).toLowerCase())
  rewritePageStorage(undefined, key => folds.includes(key.toLowerCase()))
  forgetSavedPeople()
  dropPhotos()
}

/** Signs out of an account: its sign-in and its mail on this computer go, and Mail's access at Google ends. Gives an error in words, or a notice when that access couldn't be ended. */
export async function signOut(id: string, fetcher: typeof fetch = fetch): Promise<{ readonly error: string | null; readonly notice: string | null }> {
  const res = await write(fetcher, 'DELETE', accountPath(id))
  if (typeof res === 'string') {
    // It may have been signed out of all the same, the service gone before it could say so: known once it is listed no more.
    unanswered.set(id.toLowerCase(), id)
    // Left out of the list while on its way out (#252), it is listed again, signed out, once that failed.
    await refreshAccounts(fetcher)
    return { error: res, notice: null }
  }
  // `revoked` false: Mail couldn't withdraw its access at Google, so the user can remove it there. `left`: the keyring
  // entry that may still be there.
  const done = (await res.json().catch(() => null)) as { revoked?: boolean; left?: string; at?: RunTime } | null
  dropKept(id, done?.at ?? null)
  await changed(fetcher)
  // The last account: whichever signs in next starts at its Inbox.
  if (known && !known.accounts.some(hasSignIn)) forgetWhereLeft()
  const notRevoked = id.startsWith('microsoft:') ? NOT_REVOKED_MICROSOFT : NOT_REVOKED
  // Settings › Accounts says so itself, with a way to remove it, while the keyring is open.
  const notices = [done?.left && !known?.left?.includes(done.left) ? leftInKeyring(done.left) : null, done?.revoked === false ? notRevoked : null].filter(n => n !== null)
  return { error: null, notice: notices.length ? notices.join(' ') : null }
}

/**
 * Said when signing out couldn't remove the sign-in from the keyring (locked, or not answering): [entry] is its name there.
 * On Windows a long one is in several entries: that name, and others with # and more after it (#237).
 */
export const leftInKeyring = (entry: string): string => {
  const name = entryName(entry)
  const email = name.replace(/^(imap|microsoft):/, '')
  // Not by itself on a Mac, where that may ask the person (#843).
  const later = { win32: ' Mail will remove it the next time it starts.', darwin: '' }[String(native()?.platform)] ?? ' Mail will remove it the next time your keyring is unlocked.'
  return `Signed out, but the ${name.startsWith('microsoft:') ? 'sign-in' : 'password'} for ${email} is still in ${keyringName()}.${later} ${removeYourself([entry])}`
}

/** Said when signing out couldn't withdraw Mail's access at Google (offline, Google refused, or no sign-in to revoke). */
export const NOT_REVOKED =
  'Signed out, but Mail couldn’t end its access at Google. To end it, remove Mail in your Google Account, under Security, Your connections to third-party apps.'

/**
 * Said on signing out of a Microsoft account: Microsoft gives apps like Mail no way to end one sign-in of their own, so
 * Mail forgets it on this computer, and the person removes Mail's access in their account if they want it gone there.
 */
export const NOT_REVOKED_MICROSOFT =
  'Signed out. Mail has forgotten its sign-in, but Microsoft still lists Mail’s access until you remove it: for an Outlook.com or Hotmail account, at account.live.com/consent/Manage; for a work or school account, at myapps.microsoft.com.'

/** The settings the Mail service acts on itself (GET /api/preferences). */
export interface Preferences {
  /** Mark my own replies from my other accounts as read. */
  readonly ownRepliesRead: boolean
  /** Who the user's mail says it's from, on every account without a name of its own; null: each service's own name, or the address alone. A service from before gives none. */
  readonly name?: string | null
  /** Settings › Reading › Download attachments: which files the service fetches before they are opened. A service from before gives none. */
  readonly downloadAttachments?: DownloadChoice
  /** Settings › Privacy › Look up sender pictures: brands' logos (BIMI) looked up as mail syncs. A service from before gives none. */
  readonly pictureLookups?: boolean
  /**
   * Settings › Privacy › Ask Gravatar and DuckDuckGo for pictures: off until someone turns it on, and nothing is asked
   * before. A service from before gives none.
   */
  readonly pictureServices?: boolean
  /** Settings › On-device AI › Summarise long conversations, by a local model. A service from before gives none. */
  readonly summaries?: boolean
}

/** A name field left: the name to save (empty for none), or null when it is what is kept already; [again] (an earlier save still going): never null. */
export function nameChange(kept: string | null | undefined, typed: string, again = false): string | null {
  const clean = typed.replace(/\s+/g, ' ').trim()
  return !again && clean === (kept ?? '') ? null : clean
}

/** Under an account's "Use a different name" switch, while it is off: what its mail says it's from. */
export function sentAs(a: Pick<AccountJson, 'provider'>, oneName: string | null | undefined): string {
  if (oneName) return `Sent as ${oneName}, your name above.`
  return a.provider === 'imap' || a.provider === 'microsoft' ? 'Sent with the address alone.' : 'Sent with Gmail’s name for you, or the address alone.'
}

const preferences = serviceSetting<Preferences>(
  () => askSetting<Preferences>('/api/preferences'),
  change => savePreferences(change),
)

/** The service's settings, or null while it is asked (or has none); and a setter that saves, giving an error in words. */
export function usePreferences(): readonly [Preferences | null, (p: Partial<Preferences>) => Promise<string | null>] {
  return [preferences.use(), preferences.save] as const
}

/** Tells [told] the service's settings as they are to be shown, each time they may have changed: a change refused after its switch has gone too. */
export const watchPreferences = preferences.watch

/** Has every summary deleted and written again (POST /api/summaries/again): an error in words, or null. */
export async function summariesAgain(fetcher: typeof fetch = fetch): Promise<string | null> {
  const res = await write(fetcher, 'POST', '/api/summaries/again')
  return typeof res === 'string' ? res : null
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
 * address with no domain, by the whole address. Those at one address (#840) are told apart by whose each is, [service]
 * ("Northwind · Outlook"). Keyed by what each is called ([accountName]).
 */
export function accountLabels(names: readonly string[], service: (name: string) => string = () => ''): ReadonlyMap<string, string> {
  const emails = names.map(addressOf)
  const twice = (e: string) => emails.filter(x => x.toLowerCase() === e.toLowerCase()).length > 1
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
  const named = emails.map((e, i) => (twice(e) ? `${bases[i]} · ${service(names[i]!)}` : shared(bases[i]!) ? `${bases[i]} · ${e.slice(0, e.lastIndexOf('@'))}` : bases[i]!))
  const still = tally(named)
  return new Map(emails.map((e, i) => [names[i]!, !still(named[i]!) ? named[i]! : twice(e) ? `${e} · ${service(names[i]!)}` : e]))
}

/** The IMAP accounts Mail can add: Zoho Mail and iCloud Mail with their servers filled in, or any other by its names. */
export type ImapService = 'zoho' | 'icloud' | 'other'

/** Zoho's data centres, each by its domain (the account's own: zoho.eu for an account made in Europe), as the service has them (ImapSettings.kt). The country goes first, for a letter typed in the list to find it. */
export const ZOHO_REGIONS = [
  { value: 'com', domain: 'zoho.com', label: 'United States and most countries (zoho.com)' },
  { value: 'eu', domain: 'zoho.eu', label: 'Europe (zoho.eu)' },
  { value: 'in', domain: 'zoho.in', label: 'India (zoho.in)' },
  { value: 'com.au', domain: 'zoho.com.au', label: 'Australia (zoho.com.au)' },
  { value: 'jp', domain: 'zoho.jp', label: 'Japan (zoho.jp)' },
  { value: 'ca', domain: 'zohocloud.ca', label: 'Canada (zohocloud.ca)' },
  { value: 'sa', domain: 'zoho.sa', label: 'Saudi Arabia (zoho.sa)' },
  { value: 'ae', domain: 'zoho.ae', label: 'United Arab Emirates (zoho.ae)' },
  { value: 'com.cn', domain: 'zoho.com.cn', label: 'China (zoho.com.cn)' },
] as const
export type ZohoRegion = (typeof ZOHO_REGIONS)[number]['value']

export type Security = 'ssl' | 'starttls'

/** What the Add account sheet asks for an IMAP account. */
export interface ImapForm {
  readonly service: ImapService
  readonly email: string
  readonly password: string
  readonly region: ZohoRegion
  readonly imapHost: string
  readonly imapPort: string
  readonly imapSecurity: Security
  readonly smtpHost: string
  readonly smtpPort: string
  readonly smtpSecurity: Security
  readonly username: string
}

export const emptyImapForm = (service: ImapService): ImapForm => ({
  service,
  email: '',
  password: '',
  region: 'com',
  imapHost: '',
  imapPort: '',
  imapSecurity: 'ssl',
  smtpHost: '',
  smtpPort: '',
  smtpSecurity: 'ssl',
  username: '',
})

/** Said under Zoho's and Apple's steps: a password pasted in the provider's own form (pastedAppPassword) signs in. */
const PASTE_SIGNS_IN = 'With your address filled in, Mail signs in as soon as the password is pasted.'

/**
 * How each service is named, and how its app password is made, in the providers' own words: numbered steps, then
 * notes, under the password field, with a button to the page where it is made. Few people know app passwords exist.
 */
export const IMAP_SERVICES: Record<
  ImapService,
  { readonly name: string; readonly title: string; readonly steps: readonly string[]; readonly notes: readonly string[]; readonly open: string | null }
> = {
  zoho: {
    name: 'Zoho Mail',
    title: 'Add a Zoho Mail account',
    steps: [
      'Open Zoho Accounts, and sign in if Zoho asks: it opens at Security › App passwords.',
      'Choose Generate New Password, name it Liberation Mail, and choose Generate.',
      'Copy the password (Zoho shows it only once) and paste it here.',
    ],
    notes: [
      PASTE_SIGNS_IN,
      'Without two-factor authentication, use your Zoho password.',
      'Turn on IMAP first: in Zoho Mail, Settings › Mail accounts › your address › IMAP › IMAP access, then Save. Work accounts: your administrator may need to allow it.',
    ],
    open: 'Open Zoho Accounts',
  },
  icloud: {
    name: 'iCloud Mail',
    title: 'Add an iCloud Mail account',
    steps: [
      'Sign in at account.apple.com.',
      'In Sign-In and Security, choose App-Specific Passwords.',
      'Choose Generate an app-specific password, name it Liberation Mail, then copy the password and paste it here.',
    ],
    notes: [PASTE_SIGNS_IN, 'Your Apple Account needs two-factor authentication.'],
    open: 'Open Apple Account',
  },
  other: {
    name: 'IMAP',
    title: 'Add an IMAP account',
    steps: [],
    notes: ['The password your mail provider gives mail apps. If the account uses two-factor authentication, make an app password there.'],
    open: null,
  },
}

/**
 * The page where [service]'s app password is made, opened in the browser; null: none known. Zoho's is its App passwords
 * page itself, at the chosen data centre, as Zoho Mail's help links it
 * (https://www.zoho.com/mail/help/adminconsole/two-factor-authentication.html). Apple's is the account page: Apple's
 * help (https://support.apple.com/102654) gives no address for Sign-In and Security › App-Specific Passwords.
 */
export function appPasswordPage(service: ImapService, region: ZohoRegion): string | null {
  if (service === 'zoho') return `https://accounts.${(ZOHO_REGIONS.find(r => r.value === region) ?? ZOHO_REGIONS[0]).domain}/home#security/app_password`
  if (service === 'icloud') return 'https://account.apple.com/'
  return null
}

// Copying may add spaces, line ends or a typographic hyphen around the groups, which aren't part of the password.
const GAP = '[\\s\\-\\u2010\\u2011\\u2012\\u2013]*'
const APPLE_FORM = new RegExp(`^([a-z]{4})${GAP}([a-z]{4})${GAP}([a-z]{4})${GAP}([a-z]{4})$`)
// Zoho shows its groups with spaces; a hyphen is no part of its form, and may be in a Zoho password of the person's own.
const ZOHO_FORM = /^([a-z0-9]{4})\s*([a-z0-9]{4})\s*([a-z0-9]{4})$/i

/**
 * A password pasted in [service]'s own form, tidied of what copying adds; null for anything else, which is left as it
 * was pasted. Apple's is four groups of four lowercase letters, kept as Apple shows it, xxxx-xxxx-xxxx-xxxx. Zoho's
 * is 12 letters and digits, sometimes shown in groups, and entered "without any spaces", as Zoho Mail's help says.
 */
export function pastedAppPassword(service: ImapService, text: string): string | null {
  const t = text.trim()
  if (service === 'icloud') return APPLE_FORM.exec(t)?.slice(1).join('-') ?? null
  if (service === 'zoho') return ZOHO_FORM.exec(t)?.slice(1).join('') ?? null
  return null
}

/** Whether [email] is a whole address, such as name@example.com: a password pasted then signs in at once. */
export const wholeAddress = (email: string): boolean => ADDRESS.test(email.trim())

/** What an account is, in a word or two: Gmail, Zoho Mail, iCloud Mail, IMAP, Outlook. */
export const providerName = (a: Pick<AccountJson, 'provider' | 'service'>): string =>
  a.provider === 'imap' ? IMAP_SERVICES[a.service ?? 'other'].name : a.provider === 'microsoft' ? 'Outlook' : 'Gmail'

/** Where an account's changes are made, for "couldn’t be changed …": in Gmail, in Zoho Mail, in iCloud Mail, or on another server. */
export const changePlace = (a: Pick<AccountJson, 'provider' | 'service'>): string =>
  a.provider === 'imap' ? (a.service === 'zoho' || a.service === 'icloud' ? `in ${providerName(a)}` : 'on the mail server') : `in ${providerName(a)}`

/** [accountShown] of the account called [name], as last listed; one not listed, its address. */
export const nameShown = (name: string): string => {
  const a = accountNamed(name, known?.accounts)
  return a ? accountShown(a, known?.accounts) : addressOf(name)
}

/** [changePlace] of the account called [name], as last listed; null for one not listed. */
export const changePlaceOf = (name: string | undefined): string | null => {
  const a = accountNamed(name, known?.accounts)
  return a ? changePlace(a) : null
}
setChangePlace(changePlaceOf)

/** An IMAP account whose servers Mail no longer has: signing in again asks whose they are first. */
export const serversLost = (a: AccountJson) => a.provider === 'imap' && a.service == null

/** What is wrong with an account's sign-in, said on its row in Settings, with what to do; null when nothing is. */
export function signInProblem(a: AccountJson): string | null {
  // GNOME has its password: what is wrong is put right there, and Mail goes on by itself.
  if (a.gnome && a.state === 'signed-out') return 'This account was removed, or its mail was turned off, in GNOME’s Settings, so no new mail comes in. Turn it on there, under Online Accounts, and Mail will get new mail again.'
  if (a.gnome && a.state !== 'signed-in')
    return `${providerName(a)} turned down the password GNOME has${a.state === 'refused' ? ', so no new mail comes in' : ' for sending. New mail still comes in'}. Sign in to it again in GNOME’s Settings, under Online Accounts.`
  if (serversLost(a)) return 'Mail no longer has this account’s server settings, so no new mail comes in. Sign in again.'
  if (a.state === 'signed-out') return 'Mail isn’t signed in to this account, so no new mail comes in.'
  if (a.state === 'refused' && a.provider === 'microsoft') return 'Microsoft no longer accepts Mail’s sign-in, so no new mail comes in. Sign in again.'
  if (a.state === 'refused' && a.provider !== 'imap') return 'Gmail no longer accepts Mail’s sign-in, so no new mail comes in. Sign in again.'
  if (a.state === 'refused')
    return `${providerName(a)} turned down Mail’s password, so no new mail comes in. Sign in again with a new ${a.service === 'other' ? 'password' : 'app password'}.`
  if (a.state === 'send-refused')
    return `${providerName(a)} turned down the password for sending. New mail still comes in; sign in again to send.`
  return null
}

/** Whose contacts an account's are: iCloud's, Zoho's, Google's. */
export const contactsPlace = (a: Pick<AccountJson, 'provider' | 'service'>) => (a.provider === 'imap' ? providerName(a).replace(/ Mail$/, '') : 'Google Contacts')

/** Under an account's "Suggest people" switch: what is read, and where it stays; where turning it on asks first, that. */
export const contactsHelp = (a: Pick<AccountJson, 'provider' | 'service' | 'contacts'>): string =>
  `Mail reads names, organisations, email addresses and photos from ${contactsPlace(a)} and keeps them on this computer, for search and sender cards too. It never changes them in ${contactsPlace(a)}. ${
    a.contacts?.ask ? 'Turning it on asks for Google’s permission in your browser.' : a.provider === 'imap' ? 'Turning it off deletes the copy here.' : 'Turning it off deletes the copy here; Google’s permission lasts until you sign out.'
  }`

/** Why an account's contacts can't be read, and what to do; null when they can, or its mail's own sign-in is the trouble ([signInProblem]). */
export function contactsProblem(a: AccountJson): string | null {
  const problem = a.contacts?.problem
  if (!problem || a.state === 'signed-out' || a.state === 'refused') return null
  if (problem === 'unavailable') return 'Google Contacts isn’t set up for this copy of Mail yet, so Mail can’t read this account’s contacts. It looks again each day. Its mail still works.'
  if (problem === 'refused' && a.provider !== 'imap')
    return 'Mail no longer has Google’s permission to read this account’s contacts, so this was turned off. Turn it on to ask again. Its mail still works.'
  if (problem === 'refused') return `${contactsPlace(a)} didn’t let Mail read this account’s contacts. Sign in again${a.gnome ? ' in GNOME’s Settings' : ''} with a new app password. Its mail still works.`
  return `Mail can’t read this account’s contacts at the moment and will try again later. People it read before are still suggested.`
}

/**
 * The IMAP sheet for signing in to [a] again: its service, address, and Zoho Mail's data centre or another server's
 * names filled in, so only the password is asked for.
 */
export function signInAgainForm(a: AccountJson): ImapForm {
  const service = a.service ?? 'other'
  const region = ZOHO_REGIONS.find(r => r.value === a.region)?.value ?? 'com'
  const form = { ...emptyImapForm(service), email: a.email, region }
  const s = a.server
  if (service !== 'other' || !s) return form
  const security = (v: string | null | undefined): Security => (v === 'starttls' ? 'starttls' : 'ssl')
  return {
    ...form,
    imapHost: s.imapHost,
    imapPort: String(s.imapPort),
    imapSecurity: security(s.imapSecurity),
    smtpHost: s.smtpHost ?? '',
    smtpPort: s.smtpPort == null ? '' : String(s.smtpPort),
    smtpSecurity: security(s.smtpSecurity),
    username: s.username === a.email ? '' : s.username,
  }
}

/** A field of the sheet the error is about, to show it beside that field; null: the sheet's own. */
export type ImapField = 'email' | 'password' | 'imapHost' | 'imapPort' | 'smtpHost' | 'smtpPort' | null

const ADDRESS = /^[^@\s]+@[^@\s]+\.[^@\s]+$/
const portOk = (p: string) => p.trim() === '' || (/^\d+$/.test(p.trim()) && Number(p) >= 1 && Number(p) <= 65535)

/** What must be fixed before Mail tries to sign in, said beside its field; null when it can try. */
export function checkImapForm(f: ImapForm): { readonly field: ImapField; readonly error: string } | null {
  if (!ADDRESS.test(f.email.trim())) return { field: 'email', error: 'Enter your whole email address, such as name@example.com.' }
  if (f.password === '') return { field: 'password', error: 'Enter the app password.' }
  if (f.service !== 'other') return null
  if (f.imapHost.trim() === '') return { field: 'imapHost', error: 'Enter the IMAP server’s name, such as imap.example.com.' }
  if (!portOk(f.imapPort)) return { field: 'imapPort', error: 'A port is a number from 1 to 65535.' }
  if (!portOk(f.smtpPort)) return { field: 'smtpPort', error: 'A port is a number from 1 to 65535.' }
  return null
}

/** The body of POST /api/accounts/imap: only what the service applies to, trimmed; empty ports left to the service. */
export function imapRequestBody(f: ImapForm): Record<string, unknown> {
  const body: Record<string, unknown> = { provider: f.service, email: f.email.trim(), password: f.password }
  if (f.service === 'zoho') body.region = f.region
  if (f.service === 'other') {
    body.imapHost = f.imapHost.trim()
    body.imapSecurity = f.imapSecurity
    if (f.imapPort.trim()) body.imapPort = Number(f.imapPort)
    if (f.smtpHost.trim()) {
      body.smtpHost = f.smtpHost.trim()
      body.smtpSecurity = f.smtpSecurity
      if (f.smtpPort.trim()) body.smtpPort = Number(f.smtpPort)
    }
    if (f.username.trim()) body.username = f.username.trim()
  }
  return body
}

/** Which field the service's refusal is about, by what it says; null: the sheet's own. */
function fieldOf(status: number, error: string): ImapField {
  if (status === 401) return 'password'
  if (status !== 400) return null
  if (/email address/i.test(error)) return 'email'
  if (/IMAP server|server name/i.test(error)) return 'imapHost'
  return null
}

/**
 * Adds an IMAP account: the service logs in once to check the password, then keeps it in the keyring and starts the
 * account's sync. Gives the account, or an error in words and the field it is about.
 */
export async function addImapAccount(
  form: ImapForm,
  fetcher: typeof fetch = fetch,
): Promise<{ readonly account?: AccountJson; readonly error?: string; readonly field?: ImapField }> {
  const invalid = checkImapForm(form)
  if (invalid) return invalid
  let res: Response
  try {
    res = await fetcher('/api/accounts/imap', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(imapRequestBody(form)) })
  } catch {
    return { error: 'Mail couldn’t reach its service.', field: null }
  }
  const said = (await res.json().catch(() => null)) as (AccountJson & { error?: string }) | null
  if (!res.ok) {
    const error = said?.error ?? `The Mail service said no (HTTP ${res.status}).`
    return { error, field: fieldOf(res.status, error) }
  }
  if (typeof said?.id === 'string' && typeof said.email === 'string') signedInTo(said)
  await changed(fetcher)
  return { account: said ?? undefined }
}
