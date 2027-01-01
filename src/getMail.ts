/*
 * Get new mail (#75): asks the service to check every signed-in account now. Quiet when all is well; an account that
 * couldn't be checked is named, with what to do. Pulling a message list down past its top does the same (#749).
 */
import { useSyncExternalStore } from 'react'
import { openSettings, useDesk, useToast, type Pull } from '@liberation-data/desk/react'
import { hasSignIn, KEYRING_LOCKED, nameShown, refreshAccounts, unlockKeyring, useAccounts } from './accounts'
import { SOURCE } from './source'

/** An account that wasn't checked: the service's POST /api/sync names each. */
export interface NotChecked {
  /** What it is called (accounts.ts `accountName`). */
  readonly account: string
  /** locked: the keyring with its sign-in, which the person was asked to unlock once, for every account. */
  readonly problem: 'unreachable' | 'sign-in' | 'locked' | 'limited' | 'failed'
}

/** Asks for new mail, and answers once every account is checked (a first sync goes on past it). Null: no service. */
export async function getMail(fetcher: typeof fetch = fetch): Promise<readonly NotChecked[] | null> {
  try {
    const res = await fetcher('/api/sync', { method: 'POST' })
    return res.ok ? ((await res.json()) as { failed: NotChecked[] }).failed : null
  } catch {
    return null
  }
}

const names = (failed: readonly NotChecked[]) => new Intl.ListFormat('en', { type: 'conjunction' }).format(failed.map(f => nameShown(f.account)))

/** One message for all of [failed]: each kind of trouble with its accounts and what to do about it. */
export function notChecked(failed: readonly NotChecked[]): string {
  const of = (problem: NotChecked['problem']) => failed.filter(f => f.problem === problem)
  const say = (some: readonly NotChecked[], text: (names: string) => string) => (some.length ? [text(names(some))] : [])
  return [
    // Said once for them all: the keyring is one.
    ...(of('locked').length ? [KEYRING_LOCKED] : []),
    ...say(of('unreachable'), n => `Mail couldn’t reach the server for ${n}. Check your internet connection.`),
    ...say(of('sign-in'), n => `Mail isn’t signed in to ${n}. Sign in again in Settings.`),
    ...say(of('limited'), n => `${n} can’t be checked again yet, because its provider limits how often. Mail will check by itself in a few minutes.`),
    ...say(of('failed'), n => `Mail couldn’t check ${n}. It will try again in a few minutes.`),
  ].join(' ')
}

const TOAST = 'get-mail'
/** The message is up at least this long, so a quick check doesn't flash it. */
const SHOWN_MS = 1000

/** Whether a check asked for is going on: one for the whole app, whichever window or the menu asked. */
let checking = false
const listeners = new Set<() => void>()
const setChecking = (on: boolean) => {
  checking = on
  listeners.forEach(l => l())
}
const watch = (l: () => void) => {
  listeners.add(l)
  return () => void listeners.delete(l)
}

export interface GetMail {
  readonly run: () => void
  readonly enabled: boolean
  /** The same by pulling a message list down: its spinner says it is checking, in place of the message. Undefined where there is nothing to check. */
  readonly pull: Pull | undefined
}

/** The command: what it does, and whether it can. Off with the made-up mail, with no account, and while it is checking. */
export function useGetMail(): GetMail {
  const toast = useToast()
  const desk = useDesk()
  const accounts = useAccounts()
  const busy = useSyncExternalStore(watch, () => checking, () => false)
  const check = async (pulled: boolean) => {
    if (checking) return
    setChecking(true)
    // Pulled, the list says so itself; what the last check said goes either way.
    if (pulled) toast.dismiss(TOAST)
    else toast.show({ id: TOAST, message: 'Checking for new mail…', duration: 0 })
    const [failed] = await Promise.all([getMail(), new Promise(done => setTimeout(done, SHOWN_MS))])
    setChecking(false)
    const signIn = failed?.some(f => f.problem === 'sign-in')
    const locked = failed?.some(f => f.problem === 'locked')
    // Settings then says the same of its sign-in, with the button that mends it; one turned away that works again is back.
    if (signIn || locked || (failed && accounts?.accounts.some(a => a.state === 'refused'))) void refreshAccounts()
    if (failed?.length === 0) return toast.dismiss(TOAST)
    toast.show({
      id: TOAST,
      message: failed ? notChecked(failed) : 'Mail couldn’t check for new mail. Quit Mail and open it again.',
      tone: 'bad',
      duration: 10_000,
      ...(locked
        ? { action: { label: 'Unlock', onSelect: () => void unlockKeyring() } }
        : signIn
          ? { action: { label: 'Settings…', onSelect: () => openSettings(desk, 'accounts') } }
          : {}),
    })
  }
  const can = SOURCE === 'service' && Boolean(accounts?.accounts.some(hasSignIn))
  return {
    run: () => void check(false),
    enabled: can && !busy,
    pull: can ? { label: 'Checking for new mail', busy, onPull: () => void check(true) } : undefined,
  }
}
