/*
 * The Outbox: messages that have been sent from Compose and haven't gone yet. Send closes Compose and puts the
 * message here, where it waits UNDO_SECONDS (Undo Send), then goes; sent, it leaves the Outbox. Not sent, it stays,
 * with the reason, until it is taken back to Compose to fix or sent again.
 *
 * It belongs to the app, not to a window, so a message keeps going after its Compose window has closed. Each message
 * keeps its sendId for every try, so the service sends it once however often it is tried (OnceOutbox); a try after
 * the first says so (`retry`), so a service that knows nothing of it looks for it first (in Gmail, or an IMAP account's
 * Sent). One that may have gone and isn't found there is sent again only if the person, told so, presses Send again.
 *
 * One the service couldn't try for want of the keyring (locked, or not answering) is held, not failed: no try was made,
 * and it goes by itself once the keyring is open, however that came about.
 *
 * A message is a draft too until it is sent, so it opens again should Mail stop or its page die. One that is none (an
 * invitation, an answer to one, a cancellation) is kept in the page's own storage meanwhile, and is back in the Outbox at
 * the next start, not sent, for the person to send again or not (#512).
 */
import { useSyncExternalStore } from 'react'
import { accountsKept, isCopyOf, isSignedOutOf, keyringOpen, knownAccounts, nameOfId, refreshAccounts, whenKeyringOpens, whenSignedOut } from './accounts'
import { accountLabel, duration, filesWords, kindOf, logRef, seconds, toAppLog } from './outboxLog'
import { sendMessage, SOURCE } from './source'
import type { Outgoing, SendResult } from './source'
import { draftIdOf, draftRoute, drafts, elsewhereRoute, serverDraftOf } from './drafts'
import type { Draft, Drafts } from './drafts'
import type { ChangeStart } from './invites'
import { quietStorage } from './storage'
import type { SignedOut } from './accounts'
import { COPY_PREFIXES, copyStorage, whenCopyUnkept } from './pageStorage'
import { messageHolding } from './store'

/** How long a sent message waits, with Undo, before it goes. */
export const UNDO_SECONDS = 10

/** How long after the person is told a message may have gone Send again does nothing: the rest of a double press, not their answer. */
export const UNREAD_MS = 1000

export type OutboxState =
  | { readonly k: 'waiting'; readonly until: number }
  /** [since]: when this try began (epoch ms), for the row to say how long it has taken. */
  | { readonly k: 'sending'; readonly since?: number }
  /** Not tried: the keyring is locked, or not answering (missing). */
  | { readonly k: 'held'; readonly keyring: 'locked' | 'missing' }
  | { readonly k: 'failed'; readonly error: string; readonly uncertain: boolean; readonly looked?: boolean }

/** A message in the Outbox: what goes, and the Compose route it came from, to reopen it as it was. */
export interface Queued {
  readonly message: Omit<Outgoing, 'retry'>
  /** The Compose window's route ("reply:<thread>"), so a message taken back reopens as the same reply. */
  readonly route: string
  /** Who it goes to, as shown. */
  readonly toShown: string
  /** An invitation's answer: the event it answers (invites.ts), whose every banner holds its buttons meanwhile. Never sent. */
  readonly event?: string
  readonly state: OutboxState
  /** A change to an invitation sent before: what it changes, for its window should it be edited again (newInvite.tsx). */
  readonly changes?: ChangeStart
  /** Tries made so far: the second and later are retries. */
  readonly tries: number
  /** Send again was pressed on one said to have been looked for and not found: this try sends it whether or not it went. */
  readonly anyway?: boolean
  /** A try of it may have gone, whatever was said or changed since (a keyring locked, Undo of a later try, an edit): an invitation's From stays, and it is sent even if changed back (#241). */
  readonly maybe?: boolean
  /** When it was last said not to have been sent, or that it may have been. */
  readonly toldAt?: number
}

/**
 * What happened to a message, for the window that shows the Outbox to tell: taken back is Undo Send or Edit. `already`,
 * with sent: an earlier try had sent it, and this one only found that out; `draft`: what was changed since is kept in it;
 * `organised`: an invitation sent from Mail, the event the service keeps for it (its calendar copy, #238); `answered`: an
 * invitation answered yes or maybe, the event to hand to the calendar app now that the answer has gone (#289);
 * `restored`, with failed: it is back from before Mail stopped (#512), which kept it from going, or it had failed before.
 */
export type OutboxEvent = {
  readonly kind: 'added' | 'again' | 'sent' | 'failed' | 'held' | 'taken'
  readonly item: Queued
  readonly already?: boolean
  readonly draft?: Draft
  readonly organised?: string
  readonly answered?: string
  readonly restored?: 'stopped' | 'failed'
}

type Send = (message: Outgoing) => Promise<SendResult>

/** How late the Undo timer may fire before the log says so: a hidden window's timers are slowed to about once a second. */
export const LATE_MS = 3000

/** How long after the service didn't answer the restore asks again which accounts are signed in. */
const ACCOUNTS_AGAIN_MS = 2000

/** How long a send may take before the log says it is still going, once. */
export const SLOW_SEND_MS = 30_000

/** What the log says of a message as it enters the Outbox, beyond what it holds (outboxLog.ts). */
export interface QueuedAbout {
  /** Its files' size together, in bytes. */
  readonly bytes?: number
  /** How long Send waited in Compose before it came here, in ms: for a forward's text or files. */
  readonly waited?: number
}

/** What the log is told of the page around it: whether its window can be seen, and whether the computer has a network. */
export interface LogContext {
  readonly hidden: () => boolean
  readonly offline: () => boolean
}

const pageContext: LogContext = {
  hidden: () => globalThis.document?.visibilityState === 'hidden',
  offline: () => globalThis.navigator?.onLine === false,
}

/** One kept as it was; `why`: what was wrong, if it had failed. */
export type Kept = Omit<Queued, 'state'> & { readonly why?: string }

/** Where the messages that are no draft are kept until they are sent, by send id. */
export interface KeptMessages {
  /** False when it couldn't be kept. */
  readonly put: (item: Kept) => boolean
  readonly remove: (sendId: string) => void
  readonly list: () => readonly Kept[]
  /**
   * [listener] told of one whose `put` turned out not to be kept, after it answered true: the desktop app writes its
   * files after the page has gone on (pageStorage.ts).
   */
  readonly onUnkept?: (listener: (sendId: string) => void) => void
}

const KEPT_KEY = COPY_PREFIXES.outbox

/** Whether [v], read from storage, is one [KeptMessages.put] there. */
function isKept(v: unknown, sendId: string): v is Kept {
  if (typeof v !== 'object' || v === null) return false
  const { message, route, toShown, tries, why } = v as Partial<Kept>
  return (
    typeof message === 'object' && message !== null && message.sendId === sendId && typeof message.to === 'string' && typeof message.subject === 'string' &&
    Boolean(message.event ?? message.invite ?? message.cancel) && typeof route === 'string' && typeof toShown === 'string' && Number.isSafeInteger(tries) && (why === undefined || typeof why === 'string')
  )
}

/**
 * What the account a message goes from is called (accounts.ts `accountName`), lowercased, as the service chooses it: for a change or cancellation, the account that
 * organised the event (its id begins with the account's, whatever the message names); for an answer to an invitation, the
 * account the invitation is in (the same); else the one it names. Null when it can't tell: only a new invitation naming
 * none ([needsFrom]), which the service would send from whichever account is first.
 */
export function accountOfMessage(message: Pick<Outgoing, 'account' | 'invite' | 'change' | 'cancel'>): string | null {
  const id = accountIdOfMessage(message)
  if (id) return nameOfId(id).toLowerCase()
  return message.account ? message.account.toLowerCase() : null
}

/**
 * The account a message goes from, by its id, lowercased, when the message names that: a change's, a cancellation's or an
 * answer's event or invitation id begins with it. Null for one that says only what it is called ([accountOfMessage]).
 */
export function accountIdOfMessage(message: Pick<Outgoing, 'invite' | 'change' | 'cancel'>): string | null {
  const id = (message.change ?? message.cancel)?.event ?? message.invite?.message
  const its = id && /^((?:gmail|imap|microsoft):[^:]+):[mtlo]:/.exec(id)
  return its ? its[1]!.toLowerCase() : null
}

/**
 * A new invitation that names no account to go from (no account could send when it was made, or Mail made it before it
 * named one): sent again as it is, it would go from whichever account is first. It waits for Edit, where From is chosen.
 */
export const needsFrom = (item: Pick<Queued, 'message'>): boolean => Boolean(item.message.event && !item.message.change && !item.message.account)

/** What the Outbox says of a message [needsFrom]. */
export const NEEDS_FROM = 'Mail can’t tell which account it goes from. Choose Edit to send it from there.'

/** Kept where drafts the service hasn't taken are (drafts.ts, pageCopies): in the desktop app, files of the app's (#814). */
export const pageMessages = (): KeptMessages => {
  const files = copyStorage(['outbox'], (_, v) => {
    const message = (v as Partial<Kept> | null)?.message
    // Its account's id where it names that, else its address: an IMAP and a Microsoft account may share one.
    return message && typeof message === 'object' ? (accountIdOfMessage(message) ?? accountOfMessage(message)) : null
  })
  return files ? { ...storedMessages(() => files), onUnkept: listener => void whenCopyUnkept('outbox', listener) } : storedMessages()
}

/** Kept in a Storage: localStorage unless given another. */
export function storedMessages(storage: () => Storage | undefined = () => globalThis.localStorage): KeptMessages {
  const quietly = quietStorage(storage)
  return {
    put: item => quietly(s => (s.setItem(KEPT_KEY + item.message.sendId, JSON.stringify(item)), true), false),
    remove: sendId => quietly(s => s.removeItem(KEPT_KEY + sendId), undefined),
    list: () =>
      quietly(s => {
        const keys = Array.from({ length: s.length }, (_, i) => s.key(i)).filter(k => k?.startsWith(KEPT_KEY)) as string[]
        return keys.flatMap(key => {
          const item = quietly<unknown>(() => JSON.parse(s.getItem(key) ?? ''), null)
          if (isKept(item, key.slice(KEPT_KEY.length))) return [item]
          s.removeItem(key)
          return []
        })
      }, []),
  }
}

/** The queue. One per app; made separately in tests, with their own send and clock, and `kept` nowhere. */
export function createOutbox({
  send = sendMessage as Send,
  now = () => Date.now(),
  undoSeconds = UNDO_SECONDS,
  kept = null as KeptMessages | null,
  log = (() => {}) as (line: string) => void,
  context = pageContext,
  /** The accounts, as the log names the one a message goes from by its place among them. */
  accountsNow = () => knownAccounts()?.accounts,
  /**
   * What the accounts Mail is signed in to are called (null: not known), so a message kept for one signed out since (Mail stopped before
   * the page dropped it) is dropped at start rather than offered again, as drafts' copies are.
   */
  accounts = undefined as (() => Promise<readonly string[] | null>) | undefined,
} = {}) {
  let items: readonly Queued[] = []
  const timers = new Map<string, ReturnType<typeof setTimeout>>()
  /** When each message came into the Outbox (epoch ms), for the log. */
  const since = new Map<string, number>()
  /** A line, never failing the Outbox for it. */
  const say = (sendId: string, words: string) => {
    try {
      log(`Outbox ${logRef(sendId)}: ${words}`)
    } catch {
      // Not logged.
    }
  }
  const inBox = (sendId: string) => seconds(now() - (since.get(sendId) ?? now()))
  /** What the page was like, when that may explain a wait: its window hidden, or no network. */
  const around = () => [context.hidden() ? 'the window hidden' : '', context.offline() ? 'no network connection' : ''].filter(Boolean).join(', ')
  const listeners = new Set<() => void>()
  const watchers = new Set<(e: OutboxEvent) => void>()

  const set = (next: readonly Queued[]) => {
    items = next
    listeners.forEach(l => l())
  }
  const find = (sendId: string) => items.find(i => i.message.sendId === sendId)
  const changed = (sendId: string, change: (i: Queued) => Queued) => items.map(i => (i.message.sendId === sendId ? change(i) : i))
  const update = (sendId: string, change: (i: Queued) => Queued) => set(changed(sendId, change))
  /** Those kept as they are now ([KeptMessages]). */
  const safe = new Set<string>()
  /** Keeps a message that is no draft as it is; [going]: as one that may have gone, should nothing more be heard of it. */
  const keep = (sendId: string, going = false) => {
    const item = find(sendId)
    if (!kept || !item || item.message.draft) return
    // Not one of an account signed out of: signing out erases the account's data from disk, not only from Mail's view.
    if (isSignedOutOf(accountOfMessage(item.message), accountIdOfMessage(item.message))) {
      safe.delete(sendId)
      kept.remove(sendId)
      return
    }
    const { state, ...rest } = item
    // Not the words of one looked for and not found: they offer to send it all the same, and it is looked for again.
    const why = state.k === 'failed' && !state.looked ? { why: state.error } : {}
    if (kept.put(going ? { ...rest, tries: rest.tries + 1, maybe: true } : { ...rest, ...why })) safe.add(sendId)
    else {
      // What was kept before no longer says how it is (that it may have gone since): better none, and the app told so.
      safe.delete(sendId)
      kept.remove(sendId)
    }
  }
  // The app couldn't write it after all: as when `put` says so at once, none kept that no longer says how it is, and the
  // app told so (outboxView.tsx). One taken back into a window stays as it is, as its window may still send it.
  kept?.onUnkept?.(sendId => {
    if (!safe.delete(sendId) || !find(sendId)) return
    kept.remove(sendId)
    set(items)
  })
  /** As it is now, kept before anyone is told of it, so the app hears of it as kept, or not (outboxView.tsx). */
  const settle = (sendId: string, item: Queued) => {
    items = changed(sendId, () => item)
    keep(sendId)
    set(items)
  }
  /** [stays]: out of the Outbox only, still kept. */
  const remove = (sendId: string, stays = false) => {
    clearTimeout(timers.get(sendId))
    timers.delete(sendId)
    since.delete(sendId)
    safe.delete(sendId)
    if (!stays && !find(sendId)?.message.draft) kept?.remove(sendId)
    set(items.filter(i => i.message.sendId !== sendId))
  }

  async function deliver(sendId: string) {
    timers.delete(sendId)
    const item = find(sendId)
    if (!item || item.state.k !== 'waiting') return
    keep(sendId, true)
    const started = now()
    // A timer the page ran late: its window hidden or asleep, or the page busy.
    const late = started - item.state.until
    const then = around()
    say(sendId, `send started (try ${item.tries + 1}), after ${inBox(sendId)} in the Outbox` + (late > LATE_MS ? `; its timer ran ${seconds(late)} late${then ? `, with ${then}` : ''}` : ''))
    update(sendId, i => ({ ...i, state: { k: 'sending', since: started } }))
    const slow = setTimeout(() => say(sendId, `still sending after ${seconds(SLOW_SEND_MS)}`), SLOW_SEND_MS)
    // A send that throws may have gone: it is kept as not sent, uncertain, never left 'sending' with nothing to do.
    const message: Outgoing = { ...item.message, ...(item.tries > 0 ? { retry: true } : {}), ...(item.anyway ? { anyway: true } : {}) }
    const result: SendResult = await Promise.resolve()
      .then(() => send(message))
      .catch(() => ({
        sent: false as const,
        error: "Mail couldn't tell whether it was sent. Look in Sent; Send again won't send it twice.",
        uncertain: true,
      }))
    clearTimeout(slow)
    const took = duration(now() - started)
    const current = find(sendId)
    if (!current) return
    if (result.sent) {
      say(sendId, `${result.already ? 'found sent by an earlier try' : 'sent'} after ${inBox(sendId)} in the Outbox; the send took ${took}`)
      remove(sendId)
      watchers.forEach(w => w({ kind: 'sent', item: current, ...(result.already ? { already: true } : {}), ...(result.draft ? { draft: result.draft } : {}), ...(result.event ? { organised: result.event } : {}), ...(result.calendar ? { answered: result.calendar } : {}) }))
      return
    }
    if (result.locked && !current.anyway) {
      // Nothing was tried: its tries stay as they were.
      const held: Queued = { ...current, toldAt: now(), state: { k: 'held', keyring: result.locked === 'locked' ? 'locked' : 'missing' } }
      say(sendId, `waiting for the keyring (${result.locked === 'locked' ? 'locked' : 'not answering'}); it goes once the keyring opens`)
      settle(sendId, held)
      watchers.forEach(w => w({ kind: 'held', item: held }))
      return
    }
    const failed: Queued = {
      ...current,
      tries: current.tries + 1,
      anyway: false,
      ...(result.uncertain ? { maybe: true } : {}),
      toldAt: now(),
      state: { k: 'failed', error: result.error, uncertain: result.uncertain, ...(result.looked ? { looked: true } : {}) },
    }
    const why = around()
    say(sendId, `${result.uncertain ? 'may have been sent' : 'not sent'}${result.looked ? ', looked for in Sent and not found' : ''}; the send took ${took}${why ? `, with ${why}` : ''}. It waits for Send again or Edit`)
    settle(sendId, failed)
    watchers.forEach(w => w({ kind: 'failed', item: failed }))
  }

  const wait = (sendId: string, seconds: number) => {
    update(sendId, i => ({ ...i, state: { k: 'waiting', until: now() + seconds * 1000 } }))
    timers.set(sendId, setTimeout(() => void deliver(sendId), seconds * 1000))
  }

  return {
    /** Sent from Compose: it waits for Undo, then goes. */
    add(item: Omit<Queued, 'state' | 'tries'> & { readonly tries?: number }, about: QueuedAbout = {}) {
      if (find(item.message.sendId)) return
      const queued: Queued = { ...item, tries: item.tries ?? 0, state: { k: 'waiting', until: now() + undoSeconds * 1000 } }
      since.set(item.message.sendId, now())
      const files = filesWords(item.message.attachments?.length ?? 0, item.message.attachments?.length ? about.bytes : undefined)
      say(
        item.message.sendId,
        `queued, ${/^[aeiou]/.test(kindOf(item)) ? 'an' : 'a'} ${kindOf(item)} from ${accountLabel(item.message.account, accountsNow())} with ${files}` +
          (queued.tries ? `, tried ${queued.tries} time${queued.tries === 1 ? '' : 's'} before` : '') +
          (about.waited !== undefined ? `, after ${seconds(about.waited)} waiting in Compose` : '') +
          `; it waits ${undoSeconds} s for Undo`,
      )
      items = [...items, queued]
      settle(item.message.sendId, queued)
      timers.set(item.message.sendId, setTimeout(() => void deliver(item.message.sendId), undoSeconds * 1000))
      watchers.forEach(w => w({ kind: 'added', item: queued }))
    },
    /**
     * Puts back what was kept when Mail stopped or its page died (#512), as not sent: nothing goes unasked, so long after
     * it was pressed. Told as one that failed is.
     */
    restore() {
      const restored: string[] = []
      for (const { why, ...item } of kept?.list() ?? []) {
        const { sendId } = item.message
        if (find(sendId)) continue
        safe.add(sendId)
        since.set(sendId, now())
        const uncertain = item.tries > 0 && item.maybe === true
        say(sendId, `back from before Mail stopped, ${uncertain ? 'may have been sent' : 'not sent'}; it waits for Send again or Edit`)
        const error = why ?? (uncertain ? "Mail stopped before it could tell. Look in Sent; Send again won't send it twice." : 'Mail stopped before it went. Send again to send it.')
        const back: Queued = { ...item, anyway: false, toldAt: now(), state: { k: 'failed', error: needsFrom(item) ? NEEDS_FROM : error, uncertain } }
        set([...items, back])
        restored.push(sendId)
        watchers.forEach(w => w({ kind: 'failed', item: back, restored: why === undefined ? 'stopped' : 'failed' }))
      }
      if (!restored.length) return
      // Signing out erases the account's data from disk, not only from Mail's view: Mail may have stopped after the
      // sign-out and before the page dropped what it kept of the account. Asked until the service answers, as it may be
      // starting still. One whose account can't be told isn't dropped: it waits for Edit ([needsFrom]).
      const check = () =>
        void Promise.resolve()
          .then(() => accounts?.())
          .catch(() => null)
          .then(signedIn => {
            if (signedIn === undefined) return
            const left = restored.filter(sendId => find(sendId)?.state.k === 'failed')
            if (!signedIn) return void (left.length && setTimeout(check, ACCOUNTS_AGAIN_MS))
            const now = new Set(signedIn.map(a => a.toLowerCase()))
            for (const sendId of left) {
              const from = accountOfMessage(find(sendId)!.message)
              if (!from || now.has(from)) continue
              say(sendId, 'dropped: its account is signed out of')
              remove(sendId)
            }
          })
      check()
    },
    /** Whether a message is kept should Mail stop now: a draft of [drafts], or kept as one that is none. */
    isSafe: (item: Queued, isDraft: (id: string) => boolean): boolean => (item.message.draft ? isDraft(item.message.draft) : safe.has(item.message.sendId)),
    /**
     * Takes a message out to edit it again: one still waiting (Undo Send), or one that wasn't sent. Not one that is
     * going now. Gives it back, with its tries, so a message whose answer was lost keeps its sendId and is still sent
     * once. One that is no draft and opens in a window is kept until that closes (letGo), as it was sent: should Mail stop
     * first, it is back in the Outbox.
     */
    takeBack(sendId: string): Queued | undefined {
      const item = find(sendId)
      if (!item || item.state.k === 'sending') return undefined
      say(sendId, `taken out (Undo, Edit or Remove) after ${inBox(sendId)} in the Outbox`)
      remove(sendId, editable(item))
      watchers.forEach(w => w({ kind: 'taken', item }))
      return item
    },
    /** The window one was taken back into has closed: kept no more, unless it was sent again from there. */
    letGo(sendId: string) {
      if (!find(sendId)) kept?.remove(sendId)
    },
    /** A message that wasn't sent, tried again now; one that may have gone, only as its words say (`anyway`). */
    retry(sendId: string) {
      const item = find(sendId)
      if (item?.state.k !== 'failed' || needsFrom(item)) return
      const anyway = item.state.looked === true
      if (anyway && now() - (item.toldAt ?? 0) < UNREAD_MS) return
      update(sendId, i => ({ ...i, anyway }))
      say(sendId, `Send again pressed (try ${item.tries + 1})`)
      wait(sendId, 0)
      watchers.forEach(w => w({ kind: 'again', item }))
    },
    /** The keyring is open: what waited for it goes now. */
    release() {
      for (const i of items) {
        if (i.state.k !== 'held') continue
        say(i.message.sendId, 'the keyring is open, so it goes now')
        wait(i.message.sendId, 0)
      }
    },
    /**
     * The account [out] signed out of: what is kept of its messages goes now, not at the next start. One that says only
     * what its account is called stays while another is called that, as whose it is can't be told.
     */
    forgetAccount(out: SignedOut) {
      for (const { message } of kept?.list() ?? []) {
        if (!isCopyOf(out, accountOfMessage(message), accountIdOfMessage(message))) continue
        safe.delete(message.sendId)
        kept?.remove(message.sendId)
      }
    },
    get items() {
      return items
    },
    subscribe(listener: () => void) {
      listeners.add(listener)
      return () => {
        listeners.delete(listener)
      }
    },
    /** Told when a message is added, is asked for again, goes, fails or is taken back. */
    watch(watcher: (e: OutboxEvent) => void) {
      watchers.add(watcher)
      return () => {
        watchers.delete(watcher)
      }
    },
  }
}

export type Outbox = ReturnType<typeof createOutbox>

/** The made-up mail sends nothing: the prototype's Outbox only pretends. */
const pretend: Send = async () => ({ sent: true, id: 'prototype' })

/** The app's Outbox: every window of the app shares the page, so this one queue. */
export const outbox = createOutbox(
  SOURCE === 'service'
    ? { send: sendMessage, kept: pageMessages(), log: toAppLog, accounts: accountsKept }
    : { send: pretend },
)
whenKeyringOpens(() => outbox.release())
whenSignedOut(out => outbox.forgetAccount(out))
// Opened as it was asked, the change may be told already.
outbox.watch(e => {
  if (e.kind === 'held') void refreshAccounts().then(now => now && keyringOpen(now) && outbox.release())
})

/** Messages taken back to Compose, by sendId, for the window opened to edit them ("outbox:<sendId>"). */
export const takenBack = new Map<string, Queued>()

let openCompose: (route: string) => void = () => {}
/** How the app opens a Compose window, given once at start (app.tsx), so a taken-back message can reopen. */
export const setComposeOpener = (open: (route: string) => void) => {
  openCompose = open
}

/** Opens [route] in a Compose window, from one (app.tsx's own opener: Compose can't import it). */
export const openComposer = (route: string): void => openCompose(route)

/** Whether a message taken back opens in a window to change it: not an invitation's answer, nor an event's cancellation. */
export const editable = (item: Queued): boolean => !item.message.invite && !item.message.cancel

/**
 * Undo Send, or Edit on a message that wasn't sent: out of the Outbox and back into a Compose window, as it was
 * written and with its sendId; an invitation's answer only out of the Outbox. False if it is going now and can't be taken back.
 */
export function reopen(sendId: string, box: Outbox = outbox): boolean {
  const item = box.takeBack(sendId)
  if (!item) return false
  // An answer to an invitation has nothing to edit: taken back, it is gone, and the banner offers the answers again.
  // Nor has a cancellation (#241).
  if (!editable(item)) return true
  takenBack.set(sendId, item)
  openCompose(`outbox:${sendId}`)
  return true
}

let back: ((messages: number) => void) | null = null
/** Not yet told: the messages came back before anything listened. */
let backUntold = 0
/** Told how many messages are open in Compose again, their page having died while they were in its Outbox. */
export function watchCameBack(tell: (messages: number) => void) {
  back = tell
  if (backUntold) tell(backUntold)
  backUntold = 0
  return () => {
    if (back === tell) back = null
  }
}

type LostNative = { mailNative?: { lostOutbox?: () => Promise<number>; lostStillOpen?: (count: number) => void } }

/**
 * The drafts opened again as the page starts. After a page that died (`lost`: how many messages waited in its Outbox,
 * asked of the desktop app), those with a send id are messages the person had sent: they haven't gone, or may not have,
 * and a window open again doesn't say so by itself. So too after a quit from outside, which didn't ask (#494); after any
 * other restart nothing is said: Mail asked before it quit, or said that its page had died. The app
 * is told how many are still open (`still`), as that changes: it says them again if this page dies too, and only them.
 */
export async function tellCameBack(
  opened: readonly Pick<Draft, 'id' | 'sendId'>[],
  lost: () => Promise<number> = () => (globalThis as LostNative).mailNative?.lostOutbox?.() ?? Promise.resolve(0),
  still: (count: number) => void = count => (globalThis as LostNative).mailNative?.lostStillOpen?.(count),
  kept: Pick<Drafts, 'get' | 'subscribe'> = drafts,
) {
  const pressed = opened.filter(d => d.sendId)
  // Asked whatever was opened: it is told once, to the page after the one that died.
  const died = await lost().catch(() => 0)
  if (!died) return
  let before = -1
  const tell = () => {
    const open = pressed.filter(d => kept.get(d.id)?.open).length
    if (open !== before) still(open)
    before = open
    if (!open) stop()
  }
  const stop = kept.subscribe(tell)
  tell()
  const messages = Math.min(died, pressed.length)
  if (!messages) return
  if (back) back(messages)
  else backUntold = messages
}

/** Opens a draft kept of what was changed in a message that had gone, unless it has been opened, sent or deleted since. */
export function openKept(id: string) {
  if (drafts.get(id)?.open === false) openCompose(draftRoute(id))
}

/** The Compose route of each draft made elsewhere, as it was when its window opened (`openedElsewhere`). */
const elsewhereRoutes = new Map<string, string>()
/** A draft made elsewhere is opening: its window keeps its title though its message goes, as it does once Mail takes it over. */
export function openedElsewhere(id: string) {
  const held = messageHolding(id)
  if (held) elsewhereRoutes.set(id, elsewhereRoute(held))
}

/**
 * The Compose route a message reopened from the Outbox, or a kept draft opened again, came from, or a draft made
 * elsewhere is (a reply, or a new message), so its window is titled and filled as before.
 */
export function originalRoute(route: string): string {
  if (route.startsWith('outbox:')) return takenBack.get(route.slice(7))?.route ?? 'new'
  const elsewhere = serverDraftOf(route)
  if (elsewhere) {
    const held = messageHolding(elsewhere)
    return elsewhereRoutes.get(elsewhere) ?? (held ? elsewhereRoute(held) : 'new')
  }
  const draft = draftIdOf(route)
  return draft ? (drafts.get(draft)?.route ?? 'new') : route
}

export const useOutbox = (box: Outbox = outbox): readonly Queued[] => useSyncExternalStore(box.subscribe, () => box.items)
