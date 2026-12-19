/*
 * The Outbox: messages that have been sent from Compose and haven't gone yet. Send closes Compose and puts the
 * message here, where it waits UNDO_SECONDS (Undo Send), then goes; sent, it leaves the Outbox. Not sent, it stays,
 * with the reason, until it is taken back to Compose to fix or sent again.
 *
 * It belongs to the app, not to a window, so a message keeps going after its Compose window has closed. Each message
 * keeps its sendId for every try, so the service sends it once however often it is tried (OnceOutbox); a try after
 * the first says so (`retry`), so a service that has forgotten it looks for it first (in Gmail, or an IMAP account's Sent).
 */
import { useSyncExternalStore } from 'react'
import { sendMessage, SOURCE } from './source'
import type { Outgoing, SendResult } from './source'
import { draftIdOf, drafts, elsewhereRoute, serverDraftOf } from './drafts'
import { messageHolding } from './store'

/** How long a sent message waits, with Undo, before it goes. */
export const UNDO_SECONDS = 10

export type OutboxState =
  | { readonly k: 'waiting'; readonly until: number }
  | { readonly k: 'sending' }
  | { readonly k: 'failed'; readonly error: string; readonly uncertain: boolean }

/** A message in the Outbox: what goes, and the Compose route it came from, to reopen it as it was. */
export interface Queued {
  readonly message: Omit<Outgoing, 'retry'>
  /** The Compose window's route ("reply:<thread>"), so a message taken back reopens as the same reply. */
  readonly route: string
  /** Who it goes to, as shown. */
  readonly toShown: string
  readonly state: OutboxState
  /** Tries made so far: the second and later are retries. */
  readonly tries: number
}

/**
 * What happened to a message, for the window that shows the Outbox to tell: taken back is Undo Send or Edit. `already`,
 * with sent: an earlier try had sent it, and this one only found that out.
 */
export type OutboxEvent = { readonly kind: 'added' | 'sent' | 'failed' | 'taken'; readonly item: Queued; readonly already?: boolean }

type Send = (message: Outgoing) => Promise<SendResult>

/** The queue. One per app; made separately in tests, with their own send and clock. */
export function createOutbox({ send = sendMessage as Send, now = () => Date.now(), undoSeconds = UNDO_SECONDS } = {}) {
  let items: readonly Queued[] = []
  const timers = new Map<string, ReturnType<typeof setTimeout>>()
  const listeners = new Set<() => void>()
  const watchers = new Set<(e: OutboxEvent) => void>()

  const set = (next: readonly Queued[]) => {
    items = next
    listeners.forEach(l => l())
  }
  const find = (sendId: string) => items.find(i => i.message.sendId === sendId)
  const update = (sendId: string, change: (i: Queued) => Queued) => set(items.map(i => (i.message.sendId === sendId ? change(i) : i)))
  const remove = (sendId: string) => {
    clearTimeout(timers.get(sendId))
    timers.delete(sendId)
    set(items.filter(i => i.message.sendId !== sendId))
  }

  async function deliver(sendId: string) {
    timers.delete(sendId)
    const item = find(sendId)
    if (!item || item.state.k !== 'waiting') return
    update(sendId, i => ({ ...i, state: { k: 'sending' } }))
    // A send that throws may have gone: it is kept as not sent, uncertain, never left 'sending' with nothing to do.
    const message: Outgoing = { ...item.message, ...(item.tries > 0 ? { retry: true } : {}) }
    const result: SendResult = await Promise.resolve()
      .then(() => send(message))
      .catch(() => ({
        sent: false as const,
        error: "Mail couldn't tell whether it was sent. Look in Sent; Send again won't send it twice.",
        uncertain: true,
      }))
    const now = find(sendId)
    if (!now) return
    if (result.sent) {
      remove(sendId)
      watchers.forEach(w => w({ kind: 'sent', item: now, ...(result.already ? { already: true } : {}) }))
      return
    }
    const failed: Queued = { ...now, tries: now.tries + 1, state: { k: 'failed', error: result.error, uncertain: result.uncertain } }
    update(sendId, () => failed)
    watchers.forEach(w => w({ kind: 'failed', item: failed }))
  }

  const wait = (sendId: string, seconds: number) => {
    update(sendId, i => ({ ...i, state: { k: 'waiting', until: now() + seconds * 1000 } }))
    timers.set(sendId, setTimeout(() => void deliver(sendId), seconds * 1000))
  }

  return {
    /** Sent from Compose: it waits for Undo, then goes. */
    add(item: Omit<Queued, 'state' | 'tries'> & { readonly tries?: number }) {
      if (find(item.message.sendId)) return
      const queued: Queued = { ...item, tries: item.tries ?? 0, state: { k: 'waiting', until: now() + undoSeconds * 1000 } }
      set([...items, queued])
      timers.set(item.message.sendId, setTimeout(() => void deliver(item.message.sendId), undoSeconds * 1000))
      watchers.forEach(w => w({ kind: 'added', item: queued }))
    },
    /**
     * Takes a message out to edit it again: one still waiting (Undo Send), or one that wasn't sent. Not one that is
     * going now. Gives it back, with its tries, so a message whose answer was lost keeps its sendId and is still sent
     * once.
     */
    takeBack(sendId: string): Queued | undefined {
      const item = find(sendId)
      if (!item || item.state.k === 'sending') return undefined
      remove(sendId)
      watchers.forEach(w => w({ kind: 'taken', item }))
      return item
    },
    /** A message that wasn't sent, tried again now. */
    retry(sendId: string) {
      if (find(sendId)?.state.k === 'failed') wait(sendId, 0)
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
    /** Told when a message is added, goes, fails or is taken back. */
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
export const outbox = createOutbox({ send: SOURCE === 'service' ? sendMessage : pretend })

/** Messages taken back to Compose, by sendId, for the window opened to edit them ("outbox:<sendId>"). */
export const takenBack = new Map<string, Queued>()

let openCompose: (route: string) => void = () => {}
/** How the app opens a Compose window, given once at start (app.tsx), so a taken-back message can reopen. */
export const setComposeOpener = (open: (route: string) => void) => {
  openCompose = open
}

/**
 * Undo Send, or Edit on a message that wasn't sent: out of the Outbox and back into a Compose window, as it was
 * written and with its sendId. False if it is going now and can't be taken back.
 */
export function reopen(sendId: string, box: Outbox = outbox): boolean {
  const item = box.takeBack(sendId)
  if (!item) return false
  takenBack.set(sendId, item)
  openCompose(`outbox:${sendId}`)
  return true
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
