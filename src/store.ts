import { useSyncExternalStore } from 'react'
import { ME, THREADS } from './data'
import type { MailboxId, Message, Thread } from './data'

/*
 * The mail, held in memory. Every change goes through `change`, which keeps what came before so Undo
 * (the toast's button, the Edit menu, ⌘Z) can put it back. With the Mail service each change, and each Undo, is saved to
 * Gmail (`save`); the made-up mail keeps nothing between visits.
 */

/** A place in the sidebar: a real mailbox, or a view over them (Flagged, Quiet, Media) that moves nothing. */
export type ViewId = MailboxId | 'flagged' | 'quiet' | 'media'

interface Step {
  readonly label: string
  /** The step's name to the service, by which it takes back what the step did to each message ([undo]). */
  readonly id: string
  /** Each step keeps only the threads it changed, as they were, so undoing it leaves later quiet changes (markRead) alone. */
  readonly before: readonly Thread[]
  /** The same threads as the step left them, by id: Undo puts back what differs. None on a `revert` step. */
  readonly after?: ReadonlyMap<string, Thread>
  /** A step that changes how threads are grouped (Move to a new conversation), or none (a draft deleted), takes itself back: no `before` to put back. */
  readonly revert?: () => void
}

interface State {
  readonly threads: readonly Thread[]
  readonly undo: readonly Step[]
}

let state: State = { threads: THREADS, undo: [] }
const listeners = new Set<() => void>()

const set = (next: State) => {
  state = next
  for (const l of listeners) l()
}

export const subscribe = (l: () => void) => {
  listeners.add(l)
  return () => listeners.delete(l)
}

/** Every thread, re-rendering on each change: the one way components read the store. */
export const useThreads = (): readonly Thread[] => useSyncExternalStore(subscribe, () => state.threads)
/** The label of the step Undo would take back ("Move to Trash"), or null: for the Edit menu's item. */
export const useCanUndo = (): string | null => useSyncExternalStore(subscribe, () => state.undo.at(-1)?.label ?? null)
export const threadById = (id: string | null): Thread | undefined => state.threads.find(t => t.id === id)
/** Every thread now, for code outside React (a window's title). */
export const allThreads = (): readonly Thread[] => state.threads

/** Every thread replaced, as the Mail service loads them (source.ts): not a step, and it clears Undo. */
export const replaceThreads = (threads: readonly Thread[]) => {
  touched.clear()
  set({ threads, undo: [] })
}

/**
 * Contacts turned off or an account signed out of (accounts.ts): the photos from them (#481) that loaded mail names go at
 * once, as the service's do, not when that mail is next loaded, nor from an answer asked for before then that comes
 * after (#828). Mail loaded again brings those still kept.
 */
export function dropPhotos() {
  photosFrom = asking()
  if (state.threads.some(hasPhoto)) set({ ...state, threads: state.threads.map(withoutPhotos) })
}
/** What was asked for before this has no photos to show ([dropPhotos]). */
let photosFrom = 0
const hasPhoto = (t: Thread) => t.messages.some(m => m.photo)
const withoutPhotos = (t: Thread): Thread => (hasPhoto(t) ? { ...t, messages: t.messages.map(({ photo: _, ...m }): Message => m) } : t)

/**
 * Threads changed in this window (moved, flagged, read) whose change hasn't been settled: when the service sends one
 * of them meanwhile, what was done here stays. With the Mail service, a thread leaves once its change is saved (the
 * service then sends it as Gmail holds it); with the made-up mail, which saves nothing, it stays.
 */
const touched = new Set<string>()

/**
 * The order of what is known of each thread: an answer of the service's counts from when it was asked for (`asking`,
 * taken as its request begins), a change made here from when it was saved. What was asked for earlier than what is
 * known of a thread never replaces it, however late it comes: not with an old state, nor back once it is gone, as a
 * thread that left keeps its place in the order. Asked for later, it is taken, so one restored comes back. A change not
 * saved yet needs no place: it is `touched`. A count, not a clock: one window asks, and no two askings are the same.
 */
let order = 0
export const asking = (): number => ++order
const known = new Map<string, number>()
/** What was asked for before this says nothing: every thread was loaded afresh since (an account signed out of). */
let afresh = 0
const knownAt = (id: string): number => Math.max(known.get(id) ?? 0, afresh)

/** A thread's state as Gmail keeps it: what a change sends to the service (its ThreadChange). */
export interface Change {
  readonly unread?: boolean
  readonly flagged?: boolean
  readonly mailbox?: 'inbox' | 'archive' | 'trash' | 'spam'
  readonly quiet?: 'none' | 'newsletter' | 'notification'
}
/** A thread whose change couldn't be saved, and why. `forgotten`: an Undo whose step the service no longer knows, as it restarted since. `left`: an Undo made but for a message moved since. `gone`: the conversation or message was moved or deleted since. */
export interface Failed {
  readonly id: string
  readonly error: string
  readonly waits?: boolean
  readonly forgotten?: boolean
  readonly left?: boolean
  readonly gone?: boolean
}
/** The step a change is of, by its id; [undo]: it is taken back, in what it changed and no more, and the change only says what this shows. */
export interface StepOf {
  readonly id: string
  readonly undo?: true
}
/** Saves a change of threads; answers those that failed, each with why. */
export type ChangeSink = (ids: readonly string[], change: Change, step?: StepOf) => Promise<readonly Failed[]>
let sink: ChangeSink | null = null
/** Loads threads again as the service has them, once their changes are settled. */
let reload: ((ids: readonly string[]) => void) | null = null
/**
 * With the Mail service, changes are saved to Gmail through it (source.ts), and threads are loaded again once their
 * changes are settled; without, they stay in this window.
 */
export const setChangeSink = (s: ChangeSink | null, reloadThreads: ((ids: readonly string[]) => void) | null = null) => {
  sink = s
  reload = reloadThreads
}
/** Resolves once the keyring is next found open (accounts.ts sets it): a change not made for want of it is asked again then. */
let keyringOpens: () => Promise<void> = () => new Promise(() => {})
export const setKeyringOpens = (opens: () => Promise<void>) => {
  keyringOpens = opens
}
/**
 * Where a thread's changes are made, in words, by the address of its account: "in Gmail", "in Zoho Mail"… (accounts.ts
 * sets it, as it knows each account's service). Null: not known, and the toast names no place.
 */
let changePlace: (account: string | undefined) => string | null = () => null
export const setChangePlace = (f: (account: string | undefined) => string | null) => {
  changePlace = f
}
const failureListeners = new Set<(message: string) => void>()
/** Told, in words, when changes couldn't be saved and were put back: for a toast. */
export const onChangeFailed = (l: (message: string) => void) => {
  failureListeners.add(l)
  return () => {
    failureListeners.delete(l)
  }
}
/**
 * The latest change of each thread still being saved. The next change of a thread waits for it, so Gmail gets a
 * thread's changes in the order they were made (Flag, Unflag, Flag ends flagged), and a thread stays `touched` until
 * the last is answered.
 */
const inFlight = new Map<string, Promise<void>>()
/** The steps said not to have been made, each by its id and a thread's: one the service doesn't know was never asked of it. Whether that was as the conversation was gone. */
const neverMade = new Map<string, boolean>()
/** Steps' ids, no two alike, of this window or another. */
const stepIds = `${Date.now().toString(36)}${Math.random().toString(36).slice(2)}`
let steps = 0
const nextStep = (): string => `${stepIds}-${++steps}`

/**
 * What changed from one state of a thread to another, as Gmail keeps it. Quiet only when it changed within the Inbox:
 * leaving the Inbox clears it here, but Gmail keeps the category, so coming back in Quiet (Undo of Archive) sends none;
 * or coming back to the Inbox with none (Move to Inbox, #803), when `none` goes, whatever this window knew of the
 * category, else Gmail would file it in Quiet again (harmless where there is none: Primary). Out of
 * the Trash or Junk back to Sent or Drafts (Undo) counts as Archive: out of there with no Inbox. An Undo's difference is
 * only what this window shows, and isn't sent: the service goes by the step ([StepOf]).
 */
export function diff(from: Thread, to: Thread): Change {
  const kept = to.mailbox !== 'sent' && to.mailbox !== 'drafts' ? to.mailbox : binned(from) ? 'archive' : undefined
  const mailbox = to.mailbox !== from.mailbox ? kept : undefined
  const quiet = to.mailbox !== 'inbox' ? undefined : from.mailbox !== 'inbox' ? (to.quiet ? undefined : 'none') : (to.quiet ?? null) !== (from.quiet ?? null) ? (to.quiet ?? 'none') : undefined
  return {
    ...(to.unread !== from.unread ? { unread: to.unread } : {}),
    ...(to.flagged !== from.flagged ? { flagged: to.flagged } : {}),
    ...(mailbox ? { mailbox } : {}),
    ...(quiet ? { quiet } : {}),
  }
}

/**
 * Saves what changed, grouped by change (one request for many threads archived together), each thread's after its
 * change before (see `inFlight`). Those that fail are put back as they were, in what the change touched and still
 * shows (a later change stays), and the failure said. A thread whose step changed nothing in Gmail is settled at once.
 * One the service couldn't make for want of the keyring (`waits`) stays as it is here, and is asked again once that is
 * open: reading a message with the keyring locked still marks it read. [step]: the step these are of, or that is taken
 * back: then each thread given is sent, whatever this shows, as only the service knows what the step did.
 */
function save(steps: readonly { readonly from: Thread; readonly to: Thread }[], step?: StepOf) {
  const send = sink
  if (!send) return
  const loaded = afresh
  const groups = new Map<string, { change: Change; from: Thread[]; to: Map<string, Thread> }>()
  for (const { from, to } of steps) {
    const change = diff(from, to)
    if (Object.keys(change).length === 0 && !step?.undo) {
      if (!inFlight.has(from.id)) touched.delete(from.id)
      continue
    }
    const key = JSON.stringify(change)
    const g = groups.get(key) ?? { change, from: [], to: new Map<string, Thread>() }
    g.from.push(from)
    g.to.set(from.id, to)
    groups.set(key, g)
  }
  // Undos not made for conversations gone from the window, over every group: said once, as the last is answered.
  let unanswered = groups.size
  const notUndone: Failed[] = []
  const told = new Set<string>()
  for (const { change, from, to } of groups.values()) {
    const ids = from.map(t => t.id)
    // Undo pressed once its step was said to have failed, not while that was still being asked.
    const failedBefore = new Set(ids.filter(id => step && neverMade.has(`${step.id} ${id}`)))
    // Those kept for the keyring are asked again inside this same save, so a change made after it still goes after it.
    const sendAll = async (these: readonly string[]): Promise<readonly Failed[]> => {
      const answered: readonly Failed[] = await send(these, change, step).catch(() => these.map(id => ({ id, error: 'Mail couldn’t reach its service.' })))
      const waits = answered.filter(f => f.waits).map(f => f.id)
      if (waits.length === 0) return answered
      await keyringOpens()
      return [...answered.filter(f => !f.waits), ...(await sendAll(waits))]
    }
    const done: Promise<void> = Promise.all(ids.map(id => inFlight.get(id)))
      .then(() => sendAll(ids))
      .catch((): readonly Failed[] => ids.map(id => ({ id, error: 'Mail couldn’t reach its service.' })))
      .then(answered => {
        // A step that never reached the service is unknown to it, and there is nothing to take back: said only where the
        // window showed it made all the same (the service restarted as it made it), and not only as the step was on its way.
        // Nor of one gone as the step was asked: the service noted nothing, restarted or not (#859).
        const failed = answered.filter(f => {
          const wasGone = step && neverMade.get(`${step.id} ${f.id}`)
          return !(f.forgotten && wasGone !== undefined && (wasGone || Object.keys(change).length === 0 || !failedBefore.has(f.id)))
        })
        if (failed.length > 0) {
          if (step && !step.undo) for (const f of failed) neverMade.set(`${step.id} ${f.id}`, f.gone === true)
          const back = new Map(from.filter(t => failed.some(f => f.id === t.id)).map(t => [t.id, t]))
          const restore = (t: Thread): Thread => {
            const b = back.get(t.id)
            if (!b) return t
            return {
              ...t,
              ...('unread' in change && t.unread === change.unread ? { unread: b.unread } : {}),
              ...('flagged' in change && t.flagged === change.flagged ? { flagged: b.flagged } : {}),
              // Where the step put it: Undo of Trash to Sent counts as Archive ([diff]) but shows as Sent.
              ...('mailbox' in change && t.mailbox === to.get(t.id)!.mailbox ? { mailbox: b.mailbox, also: b.also, quiet: b.quiet } : {}),
              ...('quiet' in change && (t.quiet ?? 'none') === change.quiet ? { quiet: b.quiet } : {}),
            }
          }
          set({ ...state, threads: state.threads.map(restore) })
          // One gone from the window meanwhile (its account signed out of while a change waited for the keyring) isn't back.
          const here = new Set(state.threads.map(t => t.id))
          const shown = failed.filter(f => here.has(f.id) && !f.left)
          // Not "back as it was": the rest was taken back (#353). Once, however many conversations.
          const left = failed.find(f => here.has(f.id) && f.left)
          if (left) {
            told.add(left.error)
            tellFailed(left.error)
          }
          // An Undo not made is said all the same, unless the mail was loaded afresh since (that sign-out).
          if (step?.undo && loaded === afresh) notUndone.push(...failed.filter(f => !here.has(f.id)))
          const n = shown.length
          // Named only when every failed thread's account has the same one (a selection can span Gmail and Zoho Mail).
          const places = new Set(shown.map(f => changePlace(from.find(t => t.id === f.id)?.account)))
          const where = places.size === 1 ? [...places][0] : null
          const said = `${n === 1 ? 'A conversation' : `${n} conversations`} couldn’t be changed${where ? ` ${where}` : ''}, so ${n === 1 ? 'it is' : 'they are'} back as ${n === 1 ? 'it was' : 'they were'}: ${shown[0]?.error}`
          if (n > 0) {
            const words = shown.every(f => f.forgotten) ? shown[0]!.error : said
            told.add(words)
            tellFailed(words)
          }
        }
        if (--unanswered === 0) tellNotUndone(notUndone, told)
        const settled = ids.filter(id => inFlight.get(id) === done)
        for (const id of settled) {
          inFlight.delete(id)
          touched.delete(id)
          // An answer asked for before now may hold it as it was before the change.
          known.set(id, asking())
        }
        // Each settled thread is loaded again, as Gmail now holds it: a change that failed part-way (out of the Trash,
        // then not into the Inbox), or one Gmail made differently (a thread it files in Quiet again, by a category the
        // window hadn't heard of), whose event the window may have passed over while the thread was still `touched`.
        if (settled.length > 0) reload?.(settled)
      })
    for (const id of ids) inFlight.set(id, done)
  }
}

/**
 * Threads from the service merged in, as more pages, changes and search results come: new ones are added, known ones
 * replaced, but a body already shown stays, and so does what this window changed (see `touched`). `removed` are gone.
 * Only where nothing newer than [asked] is known (see `known`). Not a step: Undo is untouched.
 */
export function mergeThreads(incoming: readonly Thread[], removed: readonly string[] = [], asked = asking()) {
  if (!incoming.length && !removed.length) return
  const byId = new Map(state.threads.map(t => [t.id, t]))
  const gone = new Set(removed.filter(id => asked >= knownAt(id)))
  for (const t of asked < photosFrom ? incoming.map(withoutPhotos) : incoming) {
    const old = byId.get(t.id)
    if (asked >= knownAt(t.id)) {
      byId.set(t.id, old ? keepLocal(old, t) : t)
      known.set(t.id, asked)
    } else if (old) byId.set(t.id, withStarts(old, t))
  }
  for (const id of gone) known.set(id, asked)
  set({ ...state, threads: [...byId.values()].filter(t => !gone.has(t.id)) })
}

/** The threads here last known from before [asked]: what was asked for since didn't bring. */
export const threadsBefore = (asked: number): readonly string[] => state.threads.filter(t => knownAt(t.id) < asked).map(t => t.id)

/**
 * Every thread last known from before [asked] leaves, and no answer asked for before it is taken any more: after the
 * first pages are loaded afresh, what neither they nor anything since holds (an account signed out of). When any
 * leaves, undo starts afresh, as with [replaceThreads]: what it would undo may be gone.
 */
export function dropThreadsBefore(asked: number) {
  afresh = Math.max(afresh, asked)
  const threads = state.threads.filter(t => (known.get(t.id) ?? 0) >= asked)
  if (threads.length < state.threads.length) set({ ...state, threads, undo: [] })
}

function keepLocal(old: Thread, next: Thread): Thread {
  const bodies = new Map(old.messages.filter(m => m.loaded !== false).map(m => [m.id, m]))
  const messages = next.messages.map(m => {
    const had = bodies.get(m.id)
    return had && m.loaded === false ? { ...m, body: had.body, html: had.html, remoteImages: had.remoteImages, loaded: had.loaded, ...(had.pictures ? { pictures: had.pictures } : {}), ...(had.apart ? { apart: true } : {}), ...(had.bodyless ? { bodyless: true } : {}) } : m
  })
  const local = touched.has(old.id) ? { mailbox: old.mailbox, flagged: old.flagged, unread: old.unread, quiet: old.quiet, also: old.also } : {}
  return { ...next, ...local, messages }
}

/** [old] with the `first` marks an earlier answer has and it lacks: a list page, which leaves them out, came between. */
function withStarts(old: Thread, earlier: Thread): Thread {
  const starts = new Map(earlier.messages.map(m => [m.id, m.first]))
  if (!old.messages.some(m => m.first === undefined && starts.get(m.id) !== undefined)) return old
  return { ...old, messages: old.messages.map(m => (m.first === undefined ? { ...m, first: starts.get(m.id) } : m)) }
}

/** Bodies (and the files of each message) come for a thread's messages: not a step. */
export function setBodies(threadId: string, bodies: ReadonlyMap<string, Partial<Message>>) {
  const t = threadById(threadId)
  if (!t) return
  const messages = t.messages.map(m => (bodies.has(m.id) ? { ...m, ...bodies.get(m.id) } : m))
  set({ ...state, threads: state.threads.map(x => (x.id === threadId ? { ...x, messages } : x)) })
}

/** Changes the threads named, remembering the step for Undo. Returns the step's label. */
function change(label: string, ids: readonly string[], patch: (t: Thread) => Thread): string {
  const id = nextStep()
  for (const id of ids) touched.add(id)
  const before = state.threads.filter(t => ids.includes(t.id))
  const after = new Map(before.map(t => [t.id, patch(t)]))
  set({
    threads: state.threads.map(t => after.get(t.id) ?? t),
    // At most 50 steps: the oldest goes.
    undo: [...state.undo.slice(-49), { label, id, before, after }],
  })
  save(before.map(from => ({ from, to: after.get(from.id)! })), { id })
  return label
}

/** Takes back the last step and returns its label, or null when there is none. */
export const undo = (): string | null => {
  const last = state.undo.at(-1)
  if (!last) return null
  if (last.revert) {
    set({ ...state, undo: state.undo.slice(0, -1) })
    last.revert()
    return last.label
  }
  // What the step changed, and no more: a flag or a reply since stays (#336).
  const restore = (t: Thread): Thread => {
    const b = last.before.find(x => x.id === t.id)
    const made = last.after?.get(t.id)
    if (!b || !made) return t
    return {
      ...t,
      ...(b.unread !== made.unread ? { unread: b.unread } : {}),
      ...(b.flagged !== made.flagged ? { flagged: b.flagged } : {}),
      // Only from where the step put it: moved since, or brought to the Inbox by a reply, it stays there.
      ...(t.mailbox === made.mailbox && (b.mailbox !== made.mailbox || b.quiet !== made.quiet || b.also !== made.also) ? { mailbox: b.mailbox, quiet: b.quiet, also: b.also } : {}),
    }
  }
  const now = state.threads
  set({ threads: now.map(restore), undo: state.undo.slice(0, -1) })
  // Taken back on the server too: the service knows which messages the step changed, and how (#337). Named even where
  // nothing here differs: sent mail marked unread is never shown so on an IMAP or Outlook account (#333). Not a thread
  // that was so already (one flagged, of several flagged): the step never sent it, so the service doesn't know it.
  const sent = new Set(last.before.filter(b => Object.keys(diff(b, last.after?.get(b.id) ?? b)).length > 0).map(b => b.id))
  // One gone from here since is asked of the service too: a conversation's junk, put back, is in the conversation again,
  // and its messages can still go back (#856). Where it can't (on IMAP one moved in another app comes back as another),
  // that is said as it answers ([save]).
  const here = new Set(now.map(t => t.id))
  const gone = sink ? last.before.filter(b => sent.has(b.id) && !here.has(b.id)) : []
  for (const t of now) if (sent.has(t.id)) touched.add(t.id)
  save(
    [...now.filter(t => sent.has(t.id)).map(t => ({ from: t, to: restore(t) })), ...gone.map(b => ({ from: last.after?.get(b.id) ?? b, to: b }))],
    { id: last.id, undo: true },
  )
  return last.label
}

// ---- Move to a new conversation ----------------------------------------------------------------------------------

/** The label of a split, as the Edit menu's Undo and the toast name it. */
export const SPLIT_LABEL = 'Move to a new conversation'

/**
 * Moves a message out of its conversation and back again, with the Mail service (source.ts): there the message and
 * those that answer it by their headers go, and stay split however mail is threaded later. Without it, the made-up
 * mail moves the one message.
 */
export interface Splitter {
  readonly split: (message: string) => Promise<{ readonly split: string } | { readonly error: string }>
  readonly rejoin: (split: string) => Promise<{ readonly error: string } | null>
}
let splitter: Splitter | null = null
export const setSplitter = (s: Splitter | null) => {
  splitter = s
}

/**
 * Whether message [id] of the conversation [t] (as the reader shows it) can be moved to a new conversation: there is
 * more than one message, and it isn't the first of its account's in it, which would leave nothing behind (or be the
 * same as moving the rest). With the Mail service, the first is the one it marks (`first`), as it would refuse it,
 * and while a message's mark is unknown (a list page leaves it out; the reader loads it) it isn't offered; the
 * made-up mail's is the oldest. Splits are per account, as the service keeps them.
 */
export function canSplit(t: Thread, id: string): boolean {
  if (t.messages.length < 2) return false
  const m = t.messages.find(x => x.id === id)
  if (!m) return false
  if (splitter) return m.first === false
  const account = accountHolding(id)
  const first = t.messages.find(x => accountHolding(x.id) === account)
  return Boolean(first && first.id !== id && (!m.messageId || first.messageId !== m.messageId))
}

/** Tells the window, in words, that something couldn't be done: as a change that failed is told. */
const tellFailed = (message: string) => {
  for (const l of failureListeners) l(message)
}

/**
 * Tells that an Undo couldn't be made for conversations gone from the window since its step ([failed]; nothing for none),
 * in one message: those the service says were moved or deleted since as that, and the rest with its reason (#859). One
 * that is about the step, not the conversation (Mail restarted since; a message left where it was moved), is said as it is,
 * unless [told] already of one still listed.
 */
const tellNotUndone = (failed: readonly Failed[], told: ReadonlySet<string>) => {
  const some = (n: number) => (n === 1 ? 'a conversation' : `${n} conversations`)
  const gone = failed.filter(f => f.gone).length
  const why = failed.filter(f => !f.gone && !f.forgotten && !f.left)
  const ofStep = new Set(failed.filter(f => f.forgotten || f.left).map(f => f.error))
  const said = [
    ...(gone > 0 ? [`Can’t undo this for ${some(gone)} moved or deleted since.`] : []),
    ...(why.length > 0 ? [`Can’t undo this for ${some(why.length)} no longer listed: ${why[0]!.error}`] : []),
    ...[...ofStep].filter(words => !told.has(words)),
  ]
  if (said.length > 0) tellFailed(said.join(' '))
}

/**
 * Move to a new conversation: message [id] leaves its conversation for one of its own, as a step Undo takes back.
 * Answers the step's label, or why it couldn't be done.
 */
export async function splitOff(id: string): Promise<{ readonly label: string } | { readonly error: string }> {
  const push = (revert: () => void) => pushRevert(SPLIT_LABEL, revert)
  if (splitter) {
    const s = splitter
    const done = await s.split(id)
    if ('error' in done) return done
    push(() => {
      void s.rejoin(done.split).then(failed => failed && tellFailed(`The conversation couldn’t be joined again: ${failed.error}`))
    })
    return { label: SPLIT_LABEL }
  }
  const holder = threadHolding(id)
  const m = holder?.messages.find(x => x.id === id)
  if (!holder || !m || holder.messages.length < 2) return { error: 'It is the only message in its conversation.' }
  const fresh: Thread = { ...holder, id: `${holder.id}~${id}`, unread: false, flagged: false, messages: [m], conversation: undefined, members: undefined, summary: undefined }
  set({ ...state, threads: [...state.threads.map(t => (t.id === holder.id ? { ...t, messages: t.messages.filter(x => x.id !== id) } : t)), fresh] })
  push(() => {
    const back = state.threads.find(t => t.id === fresh.id)?.messages ?? [m]
    set({
      ...state,
      threads: state.threads
        .filter(t => t.id !== fresh.id)
        .map(t => (t.id === holder.id ? { ...t, messages: [...t.messages, ...back].sort((a, b) => a.at.localeCompare(b.at)) } : t)),
    })
  })
  return { label: SPLIT_LABEL }
}

/** A step that takes itself back ([Step.revert]). */
const pushRevert = (label: string, revert: () => void) => set({ ...state, undo: [...state.undo.slice(-49), { label, id: nextStep(), before: [], revert }] })

/**
 * Something done outside the threads (a draft deleted), as a step: Edit › Undo takes it back in its turn. Gives that
 * same undoing for its toast, whenever pressed: once only, whichever comes first.
 */
export function pushStep(label: string, revert: () => void): () => void {
  let done = false
  const once = () => {
    if (done) return
    done = true
    set({ ...state, undo: state.undo.filter(s => s.revert !== once) })
    revert()
  }
  pushRevert(label, once)
  return once
}

/** Move back to the original conversation, as the menus, the toast's Undo and Edit › Undo name it: a split undone after a reload. */
export const MOVE_BACK_LABEL = 'Move back to the original conversation'

/** The split message [id]'s loaded thread is the part of, while the service keeps splits: made-up mail keeps none. */
const splitHolding = (id: string): string | undefined => (splitter ? threadHolding(id)?.split : undefined)

/** Whether message [id] is in a conversation split off another, which Move back to the original conversation joins again. */
export const canMoveBack = (id: string): boolean => Boolean(splitHolding(id))

/**
 * Move back to the original conversation: the split whose part holds message [id] is undone, as Undo of the split
 * does, and Undo of this makes it again (a split is named by its message). Answers the step's label, or why not.
 */
export async function moveBack(id: string): Promise<{ readonly label: string } | { readonly error: string }> {
  const split = splitHolding(id)
  const s = splitter
  if (!split || !s) return { error: 'This message wasn’t moved from another conversation.' }
  const failed = await s.rejoin(split)
  if (failed) return failed
  pushRevert(MOVE_BACK_LABEL, () => {
    void s.split(split).then(done => 'error' in done && tellFailed(`The conversation couldn’t be split again: ${done.error}`))
  })
  return { label: MOVE_BACK_LABEL }
}

/** Whether [t] is in the Trash or Junk: in no other place, nor in Media, a person's page or a search made elsewhere. */
export const binned = (t: Thread): boolean => t.mailbox === 'trash' || t.mailbox === 'spam'

const MOVES: Partial<Record<MailboxId, string>> = { trash: 'Move to Trash', archive: 'Archive', spam: 'Move to Junk' }

// To the Trash or Junk, a thread leaves every place; elsewhere it stays in Sent as well, as its sent messages do.
export const moveTo = (ids: readonly string[], mailbox: MailboxId) =>
  change(MOVES[mailbox] ?? `Move to ${mailbox[0]!.toUpperCase()}${mailbox.slice(1)}`, ids, t => ({
    ...t,
    mailbox,
    quiet: mailbox === 'inbox' ? t.quiet : undefined,
    also: mailbox === 'trash' || mailbox === 'spam' ? undefined : t.also,
  }))

export const setFlagged = (ids: readonly string[], flagged: boolean) => change(flagged ? 'Flag' : 'Unflag', ids, t => ({ ...t, flagged }))

export const setUnread = (ids: readonly string[], unread: boolean) =>
  change(unread ? 'Mark as unread' : 'Mark as read', ids, t => ({ ...t, unread }))

/** Reading a message marks it read, quietly: not a step anyone would undo. [junk]: the row read is in Junk ([namedBy]). */
export const markRead = (id: string, junk = false) => {
  const reached = new Set(namedBy(id, null, state.threads, junk).map(t => t.id))
  const unread = state.threads.filter(t => t.unread && reached.has(t.id))
  if (unread.length === 0) return
  for (const t of unread) touched.add(t.id)
  const ids = new Set(unread.map(t => t.id))
  set({ ...state, threads: state.threads.map(x => (ids.has(x.id) ? { ...x, unread: false } : x)) })
  save(unread.map(t => ({ from: t, to: { ...t, unread: false } })))
}

/**
 * Whether Move to Inbox can put [t] in the Inbox (#803): from Quiet (its reason gone), the Archive, the Trash or Junk, which
 * every service moves back, out of any Gmail category too. Not from Sent or Drafts, which IMAP and Microsoft leave
 * where they are, nor the Inbox.
 */
export const canBackIn = (t: Thread) => placeOf(t) === 'quiet' || t.mailbox === 'archive' || binned(t)

/**
 * Whether Archive can take [t] (#806): from the Inbox, Quiet or the Trash. Sent mail and drafts stay where they are, at
 * every service.
 */
export const canArchive = (t: Thread) => t.mailbox === 'inbox' || t.mailbox === 'trash'

/** Whether Move to Junk can take [t] (#850): from the Inbox, Quiet or the Archive; not what you sent or are writing. */
export const canJunk = (t: Thread) => t.mailbox === 'inbox' || t.mailbox === 'archive'

/** What Move to Inbox is called for the threads [ids]: Not junk, out of Junk. */
export const toInboxLabel = (ids: readonly string[]): string => (ids.length && ids.every(id => threadById(id)?.mailbox === 'spam') ? 'Not junk' : 'Move to Inbox')

/** Whether Move to Trash can take [t]: from anywhere else, Sent and Drafts too. */
export const canTrash = (t: Thread) => t.mailbox !== 'trash'

/**
 * The threads of row [t] that an action can take, by its [can] ([canBackIn], [canArchive], [canJunk], [canTrash]): it is offered
 * when there are any, and moves only those. The row is where its newest thread is, which may be a sent one (on IMAP a
 * reply sent last), its conversation's older threads elsewhere.
 */
export const rowThreadsThat = (t: Thread, can: (t: Thread) => boolean): readonly string[] =>
  t.members ? t.members.filter(id => { const x = threadById(id); return Boolean(x && can(x)) }) : can(t) ? [t.id] : []

/**
 * Move to Inbox, out of Quiet, the Archive, the Trash or Junk (#803): in the Inbox, and out of any Gmail category that would
 * file it in Quiet. For threads that [canBackIn].
 */
export const backToInbox = (ids: readonly string[]) =>
  change(toInboxLabel(ids), ids, t => ({ ...t, mailbox: 'inbox', quiet: undefined }))

/** Files each thread in Quiet, or out of it, as [quiet] says: by the person's rules (the made-up mail's in quietRules.tsx; real mail's until the service sends it so), not a step to undo. */
export const sortQuiet = (quiet: (t: Thread) => Thread['quiet']) => {
  const threads = state.threads.map(t => {
    const q = quiet(t)
    return q === t.quiet ? t : { ...t, quiet: q }
  })
  // Nothing moved, no one is told: it is sorted again on each change.
  if (threads.some((t, i) => t !== state.threads[i])) set({ ...state, threads })
}

/** The sidebar place a thread is shown in: Quiet for quiet mail in the Inbox, else its mailbox. */
export const placeOf = (t: Thread): ViewId => (t.quiet && t.mailbox === 'inbox' ? 'quiet' : t.mailbox)

/** The threads a mailbox in the sidebar shows, newest first. */
export const threadsIn = (threads: readonly Thread[], view: ViewId): Thread[] => inView(threads, view).sort(newestFirst)

/** How many conversations those of [threads] a mailbox shows are, or with [unread], how many have mail not read: no order is needed, so none is made. */
export const conversationsIn = (threads: readonly Thread[], view: ViewId, unread = false): number =>
  new Set(inView(threads, view).filter(t => !unread || t.unread).map(conversationOf)).size

function inView(threads: readonly Thread[], view: ViewId): Thread[] {
  return threads.filter(t => {
    switch (view) {
      case 'inbox': return t.mailbox === 'inbox' && !t.quiet
      case 'quiet': return t.mailbox === 'inbox' && Boolean(t.quiet)
      case 'flagged': return t.flagged && !binned(t)
      case 'media': return !binned(t) && t.messages.some(m => m.attachments?.length)
      default: return t.mailbox === view || Boolean(t.also?.includes(view))
    }
  })
}

// ---- conversations: threads shown as one -------------------------------------------------------------------------

/** The conversation a thread is part of: its own id when it is the only thread in it. */
export const conversationOf = (t: Thread): string => t.conversation ?? t.id

/**
 * The threads shown as one: those of a conversation, its junk apart from the rest (#850). A message in Junk may name one
 * of yours as what it answers: it is never shown among the mail it claims to belong to, nor is Reply there to its sender.
 */
const shownWith = (t: Thread): string => `${t.mailbox === 'spam' ? 'junk ' : ''}${conversationOf(t)}`

/** The id of the row [t] is in, or one that finds it: its conversation's; in Junk, its own, as the conversation's is the row's elsewhere. */
export const rowOf = (t: Thread): string => (t.mailbox === 'spam' ? t.id : conversationOf(t))

/**
 * [rows] (thread ids, or the ids of rows standing for a conversation) as the loaded threads they reach: every thread in
 * the same conversation as one named, in every account, its junk only where a thread in Junk is named, or there is nothing
 * else of it. What reading a row marks read; an action stays within `rowThreads`.
 */
export function withConversations(rows: readonly string[], threads: readonly Thread[] = state.threads): string[] {
  const wanted = new Set(rows)
  const named = threads.filter(t => wanted.has(t.id) || wanted.has(rowOf(t)))
  const found = new Set(named.flatMap(t => [t.id, rowOf(t)]))
  const junk = threads.filter(t => t.mailbox === 'spam' && wanted.has(conversationOf(t)) && !found.has(conversationOf(t)))
  const reached = new Set([...named, ...junk].map(shownWith))
  return threads.filter(t => reached.has(shownWith(t))).map(t => t.id)
}

/** The row made of some threads, kept by them: each thread leads on to the next. Gone with the threads. */
interface Made {
  row?: Thread
  readonly next: WeakMap<Thread, Made>
}
const made: Made = { next: new WeakMap() }

/**
 * Threads of one conversation as one row. The same threads give the same object, so a list knows that nothing about the
 * row changed and doesn't draw it again (list.tsx).
 */
export function asOne(members: readonly Thread[]): Thread {
  if (members.length === 1 && !members[0]!.conversation) return members[0]!
  let at = made
  for (const t of members) {
    let next = at.next.get(t)
    if (!next) at.next.set(t, (next = { next: new WeakMap() }))
    at = next
  }
  return (at.row ??= joined(members))
}

/** Whether [a] began before [b]; of one time, by id. */
const startsBefore = (a: Thread, b: Thread): boolean => (a.messages[0]!.at.localeCompare(b.messages[0]!.at) || (a.id < b.id ? -1 : 1)) < 0

/**
 * Those threads joined: its id is the conversation's, or in Junk its first thread's, so one arriving there doesn't make
 * the row being read another; its subject, place and account the newest
 * thread's; unread or flagged when any is; its messages every thread's, oldest first, each message once (copies in two
 * accounts share a Message-ID; the copy in the newest thread is kept).
 */
function joined(members: readonly Thread[]): Thread {
  const byNewest = [...members].sort(newestFirst)
  const newest = byNewest[0]!
  const seen = new Set<string>()
  const messages = byNewest.flatMap(t => t.messages).filter(m => {
    const key = m.messageId ?? m.id
    if (seen.has(key)) return false
    seen.add(key)
    return true
  }).sort((a, b) => a.at.localeCompare(b.at))
  return {
    ...newest,
    id: newest.mailbox === 'spam' ? members.reduce((a, b) => (startsBefore(b, a) ? b : a)).id : conversationOf(newest),
    unread: members.some(t => t.unread),
    flagged: members.some(t => t.flagged),
    messages,
    members: members.map(t => t.id),
  }
}

/** A list's threads as conversations: one row for the threads of each ([shownWith]), newest first, each where its newest thread is. */
export function asConversations(threads: readonly Thread[]): Thread[] {
  const groups = new Map<string, Thread[]>()
  for (const t of threads) {
    const g = groups.get(shownWith(t))
    if (g) g.push(t)
    else groups.set(shownWith(t), [t])
  }
  return [...groups.values()]
    .map(g => ({ row: asOne(g), newest: g.reduce((a, b) => (newestFirst(a, b) <= 0 ? a : b)) }))
    .sort((a, b) => newestFirst(a.newest, b.newest))
    .map(x => x.row)
}

/**
 * The loaded threads [id] names, in [account] only when one is given. Where it names both a thread in Junk and the
 * conversation that began, which is elsewhere (a reply of yours to it, in Sent), [junk] says which is meant.
 */
function namedBy(id: string, account: string | null, threads: readonly Thread[], junk: boolean): readonly Thread[] {
  const reached = new Set(withConversations([id], threads))
  const all = threads.filter(t => reached.has(t.id) && (!account || t.account === account))
  const meant = all.filter(t => (t.mailbox === 'spam') === junk)
  return meant.length ? meant : all
}

/**
 * The row [id] names (a thread's id, or a conversation's) as one thread: every loaded thread of its conversation, in
 * [account] only when one is given (an account's own mailboxes). What the reader shows and a reply answers. It keeps
 * [id], so it is the row selected even where a list shows threads (a search's hits). [junk]: the row is in Junk ([namedBy]).
 */
export function conversationById(id: string | null, account: string | null = null, threads: readonly Thread[] = state.threads, junk = false): Thread | undefined {
  if (!id) return undefined
  const members = namedBy(id, account, threads, junk)
  return members.length ? { ...asOne(members), id } : undefined
}

/**
 * What the reader shows for a list's [row]: its conversation ([conversationById]) in the row's place, as the list
 * shows it, so Trash and Archive act as they would there though a thread of the conversation is elsewhere.
 */
export function readerThread(row: Thread | undefined, account: string | null, threads: readonly Thread[] = state.threads): Thread | undefined {
  const c = row && conversationById(row.id, account, threads, row.mailbox === 'spam')
  // Read as the whole conversation, acted on as the row: its threads in this list (`members`), not copies elsewhere.
  return c && row && { ...c, mailbox: row.mailbox, also: row.also, quiet: row.quiet, quietFrom: row.quietFrom, unread: row.unread, flagged: row.flagged, members: row.members ?? [row.id] }
}

/**
 * The id of the row of [rows] holding [id]: a thread of it (a file's, in Media), or a conversation it stood for before
 * more threads joined it under another id.
 */
export function rowHolding(rows: readonly Thread[], id: string, threads: readonly Thread[] = state.threads): string | undefined {
  const direct = rows.find(r => r.id === id || r.members?.includes(id))
  if (direct) return direct.id
  const reached = new Set(withConversations([id], threads))
  return rows.find(r => (r.members ?? [r.id]).some(m => reached.has(m)))?.id
}

/** The loaded thread holding message [id]: a conversation's messages come from several threads. */
const threadHolding = (id: string): Thread | undefined => state.threads.find(t => t.messages.some(m => m.id === id))

/** A message by its id, with the thread holding it. */
export function messageHolding(id: string): { readonly thread: Thread; readonly message: Message } | undefined {
  const thread = threadHolding(id)
  const message = thread?.messages.find(m => m.id === id)
  return thread && message ? { thread, message } : undefined
}

/**
 * The version of draft [id] here now, [id] having gone: on a Microsoft account each version is a message of its own, named
 * by the draft's id there and, after a `~`, its version, new with each edit and each flag (#379). Only such an id: a `~` in
 * the account's address names none.
 */
export function draftVersionNow(id: string): string | undefined {
  const draft = /^(.+~)[0-9a-f]{16}$/.exec(id)?.[1]
  return draft ? state.threads.flatMap(t => t.messages).find(m => m.draft && m.id !== id && m.id.startsWith(draft))?.id : undefined
}

/** The account of the loaded thread holding message [id]: a conversation's messages come from threads of several. */
export const accountHolding = (id: string): string | undefined => threadHolding(id)?.account

/**
 * The threads holding the messages [t] shows: whose bodies the reader loads. A conversation's may be in other places
 * and accounts than the threads its row stands for (`members`).
 */
export const threadsShowing = (t: Thread): string[] => [...new Set(t.messages.map(m => threadHolding(m.id)?.id ?? t.id))]

/** The threads row [t] stands for in its list, or itself: what Flag and read change. A move takes those it can ([rowThreadsThat]). */
export const rowThreads = (t: Thread): readonly string[] => t.members ?? [t.id]

/** How many threads [rows] stand for: a place's total from the service counts threads, not rows. */
export const threadCount = (rows: readonly Thread[]): number => rows.reduce((n, r) => n + rowThreads(r).length, 0)

/**
 * Whether row [t] holds one of the threads [kept] (read while an unread list showed it): by thread, so the row stays
 * though another thread joining its conversation gives it a new id.
 */
export const rowKept = (t: Thread, kept: ReadonlySet<string>): boolean => rowThreads(t).some(id => kept.has(id))

/** When the thread last had a message, as ISO time: what lists sort by. */
export const latest = (t: Thread): string => t.messages.at(-1)!.at

/**
 * The picture for the address [id], where it stands for no one message: its newest message's in [threads]. Never an older
 * one's instead, as the newest may only claim to be from there (`Message.picture`: a message's own, once it is proven). Of one
 * time, one without a picture counts as the newest. None for ME: that is any of your addresses, or no one (`toNobody`).
 */
export const pictureOf = (threads: readonly Thread[], id: string): string | undefined => picturesOf(threads, id).picture

/** As [pictureOf], its photo from your contacts too (#481): both of the newest message, proven or not, as Avatar takes them. */
export function picturesOf(threads: readonly Thread[], id: string): { readonly picture?: string; readonly photo?: string } {
  if (id === ME) return {}
  let newest: Message | undefined
  for (const t of threads) for (const m of t.messages) if (m.from === id && (!newest || m.at > newest.at || (m.at === newest.at && !(m.picture || m.photo)))) newest = m
  return { ...(newest?.picture ? { picture: newest.picture } : {}), ...(newest?.photo ? { photo: newest.photo } : {}) }
}

/** Newest first, by `latest`, and of one time the greatest id first: the order of every list, and the service's pages (its PageCursor). */
export const newestFirst = (a: Thread, b: Thread): number => latest(b).localeCompare(latest(a)) || (a.id < b.id ? 1 : a.id > b.id ? -1 : 0)
