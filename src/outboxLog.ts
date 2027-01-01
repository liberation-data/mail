/*
 * The Outbox's life in the app's log (#664): when a message enters it, when its send starts and ends, and what it waits
 * for meanwhile, so a message that waited long can be explained afterwards from the log alone.
 *
 * Numbers and the app's own words only: never an address, a subject, a name or anything the message says. A message is
 * named by a short hash of its send id ([logRef]), which the service's lines for the same send carry too (SendLog.kt),
 * never by the send id itself, which is in the Message-ID of what is sent. An account is named by its kind and its place
 * among the accounts ("IMAP account 2"), never by its address.
 *
 * The lines reach the desktop app's log (electron/outbox-guard.cjs, outboxLines), which takes only lines of this shape.
 * Without the desktop app (a browser tab, the made-up mail) they go nowhere.
 */
import { accountNamed } from './accounts'
import type { AccountJson } from './accounts'
import type { Queued } from './outbox'

/** A message's name in the log: an FNV-1a hash of its send id, 8 hex digits, as SendLog.ref in the service. */
export function logRef(sendId: string): string {
  let h = 0x811c9dc5
  for (let i = 0; i < sendId.length; i++) {
    h ^= sendId.charCodeAt(i)
    h = Math.imul(h, 0x01000193)
  }
  return (h >>> 0).toString(16).padStart(8, '0')
}

/** What kind of message it is, as the log says it. */
export function kindOf(item: Pick<Queued, 'route' | 'message'>): string {
  const m = item.message
  if (m.invite) return 'invitation answer'
  if (m.cancel) return 'cancellation'
  if (m.event) return m.change ? 'invitation change' : 'invitation'
  if (/^forward\b/.test(item.route)) return 'forward'
  if (/^(reply|replyAll)\b/.test(item.route) || m.inReplyTo) return 'reply'
  return 'new message'
}

const KINDS: Record<string, string> = { gmail: 'Gmail', imap: 'IMAP', microsoft: 'Outlook' }

/**
 * The account [address] sends from, as the log names it: its kind and its place among [accounts], counted from 1. None
 * given: the service's choice (a reply's own account, else the first).
 */
export function accountLabel(address: string | undefined, accounts: readonly Pick<AccountJson, 'email' | 'handle' | 'provider'>[] | null | undefined): string {
  if (!address) return 'the default account'
  const at = (accounts ?? []).indexOf(accountNamed(address, accounts)!)
  if (at < 0) return 'an account not listed'
  return `${KINDS[accounts![at]!.provider ?? 'gmail'] ?? 'Other'} account ${at + 1}`
}

/** "1 file (2.3 MB)", "no files". [bytes]: unknown when not given. */
export function filesWords(count: number, bytes?: number): string {
  if (!count) return 'no files'
  const files = count === 1 ? '1 file' : `${count} files`
  return bytes === undefined ? files : `${files} (${megabytes(bytes)})`
}

const megabytes = (bytes: number) => (bytes < 100 * 1024 ? `${Math.max(1, Math.round(bytes / 1024))} KB` : `${(bytes / 1024 / 1024).toFixed(1)} MB`)

/** Whole seconds, for waits; milliseconds below 10 s, for sends. */
export const seconds = (ms: number): string => `${Math.max(0, Math.round(ms / 1000))} s`
export const duration = (ms: number): string => (ms < 10_000 ? `${Math.max(0, Math.round(ms))} ms` : seconds(ms))

/** How Send's wait in Compose ends without the message going to the Outbox, as the log says it. */
export const WAIT_ENDS = {
  /** Don't send yet, or a question asked once it could go answered Cancel. */
  calledOff: 'Send was called off',
  /** Compose said why it can't go (no one in To, a file not attached, …). */
  refused: 'not sent, as Compose says',
  /** Its window closed. */
  closed: 'Compose was closed, nothing sent,',
  /** A forward's text couldn't be had: the person is asked what to do. */
  noText: 'not sent: the forwarded text could not be had',
} as const
export type WaitEnd = keyof typeof WAIT_ENDS

/**
 * Send's wait in Compose, for a forward's text or files (#664): one way in, [start], and one way out, [end], however it
 * ends. [end] with 'queued' (the message goes to the Outbox) logs nothing and gives how long it waited, for the Outbox's
 * own line; any other end is logged with that time. A second [start] while it waits, or an [end] when it doesn't, does
 * nothing.
 */
export function composeWait(sendId: () => string, now: () => number = () => Date.now(), log: (line: string) => void = toAppLog) {
  let from: number | null = null
  return {
    /** Send was pressed, and waits here for [what]. */
    start(what: string): void {
      if (from !== null) return
      from = now()
      log(`Outbox ${logRef(sendId())}: Send pressed; it waits in Compose for ${what}`)
    },
    /** The wait ended [how]: how long it was (ms), or undefined when Send wasn't waiting. */
    end(how: WaitEnd | 'queued'): number | undefined {
      if (from === null) return undefined
      const waited = now() - from
      from = null
      if (how !== 'queued') log(`Outbox ${logRef(sendId())}: ${WAIT_ENDS[how]} after ${seconds(waited)} waiting in Compose`)
      return waited
    },
  }
}

type LogNative = { mailNative?: { outboxLog?: (line: string) => void } }

/** Writes [line] to the desktop app's log; nowhere without it. Never throws: the log is no reason for a send to fail. */
export function toAppLog(line: string): void {
  try {
    ;(globalThis as LogNative).mailNative?.outboxLog?.(line)
  } catch {
    // Not logged.
  }
}
