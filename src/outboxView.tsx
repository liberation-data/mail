/*
 * The Outbox as people see it: a place in the sidebar while it holds something, its list, and the toasts that
 * say what became of each message after its Compose window closed.
 */
import { useEffect, useState } from 'react'
import { Button, useToast } from '@liberation-data/desk/react'
import { Icon } from './icons'
import { unlockKeyring } from './accounts'
import { drafts } from './drafts'
import { editable, needsFrom, openKept, outbox, reopen, UNDO_SECONDS, UNREAD_MS, useOutbox, watchCameBack } from './outbox'
import { SOURCE } from './source'
import { HasFiles } from './ui'
import { ADD_TO_CALENDAR_HELP, addToCalendar, canAddToCalendar, handOverAnswer, handOverFailedWords } from './invites'
import type { Queued } from './outbox'

const toastId = (item: Queued) => `outbox:${item.message.sendId}`

/** After Mail's window died with messages in the Outbox, or Mail was quit from outside (#494): they are open in Compose again (outbox.ts, tellCameBack). */
export const cameBackWords = (messages: number): string =>
  messages === 1
    ? 'Mail stopped and opened again. A message you had sent may not have gone, so it’s open again. Sending it won’t send it twice.'
    : `Mail stopped and opened again. ${messages} messages you had sent may not have gone, so they’re open again. Sending them won’t send them twice.`

/**
 * What is said once an invitation sent from Mail has gone, with Add to calendar beside it (#238); null for any other
 * message, and where there is nothing to add it with (a browser tab).
 */
export function invitationSentWords(item: Queued, organised: string | undefined, can: boolean = canAddToCalendar()): string | null {
  if (!item.message.event || !organised || !can) return null
  return `${item.message.change ? 'Change' : 'Invitation'} sent to ${item.toShown}. Add to calendar ${ADD_TO_CALENDAR_HELP.charAt(0).toLowerCase()}${ADD_TO_CALENDAR_HELP.slice(1)}`
}

/**
 * Tells what happens to each message: going (with Undo), sent, or not sent (with Edit). One for the app, inside its
 * DeskShell, so it is heard whichever window is in front and after the Compose window has gone.
 */
export function OutboxToasts() {
  const toast = useToast()
  useEffect(
    () =>
      outbox.watch(e => {
        const { kind, item, already, draft, organised, restored } = e
        const id = toastId(item)
        // An answer, yes or maybe, gone (#289): its event to the calendar app, which asks; said only when it couldn't go.
        void handOverAnswer(e)?.then(why => why && toast.show({ message: handOverFailedWords(why), tone: 'bad' }))
        if (kind === 'added') {
          toast.show({
            id,
            message: `Sending ${item.message.cancel ? 'the cancellation ' : ''}to ${item.toShown}…`,
            action: { label: 'Undo', onSelect: () => undo(item) },
            duration: UNDO_SECONDS * 1000,
          })
        } else if (kind === 'taken' || kind === 'again') {
          // Taken back, or tried again, from the Outbox's list: what its toast says and offers is over.
          toast.dismiss(id)
        } else if (kind === 'sent' && invitationSentWords(item, organised)) {
          // An invitation sent from Mail (#238): offered once, now, for the person's own calendar; never added unasked.
          toast.show({
            id,
            message: invitationSentWords(item, organised)!,
            tone: 'ok',
            action: { label: 'Add to calendar', onSelect: () => void addToCalendar(organised!).then(why => why && toast.show({ message: why, tone: 'bad' })) },
            duration: 10_000,
          })
        } else if (kind === 'sent') {
          const prototype = SOURCE === 'service' ? '' : ' (a prototype: nothing left this computer)'
          // Found to have gone before, as it was then: who it goes to may have been changed since, so nobody is named.
          const message = !already
            ? `${item.message.cancel ? 'Cancellation sent' : 'Sent'} to ${item.toShown}${prototype}`
            : draft
              ? "An earlier try had sent this message, so it wasn't sent again. What you changed since didn't go: it's kept in Drafts, as a new message."
              : "An earlier try had sent this message, so it wasn't sent again. See it in Sent."
          // Changes that didn't go are told until that is read: the person pressed Send for them.
          const open = draft && { action: { label: 'Open draft', onSelect: () => openKept(draft.id) } }
          toast.show({ id, message, ...open, tone: 'ok', duration: draft ? 0 : already ? 10_000 : 3000 })
        } else if (kind === 'held' && item.state.k === 'held') {
          toast.show({
            id,
            message: `Not sent yet to ${item.toShown}. ${heldWords(item.state.keyring)}`,
            ...(item.state.keyring === 'locked' ? { action: { label: 'Unlock', onSelect: () => void unlockKeyring() } } : {}),
            duration: 10_000,
          })
        } else if (item.state.k === 'failed') {
          toast.show({
            id,
            message: `${item.state.uncertain ? 'May have been sent' : 'Not sent'} to ${item.toShown}. ${item.state.error}`,
            tone: 'bad',
            // An invitation's answer, or an event's cancellation, has nothing to edit: it is tried again. So is one
            // Mail stopping kept from going, with nothing wrong in it; the Outbox's list has Edit.
            // One naming no account to go from waits for Edit, where From is chosen.
            action: (restored === 'stopped' || !editable(item)) && !needsFrom(item)
              ? { label: 'Send again', onSelect: () => outbox.retry(item.message.sendId) }
              : { label: 'Edit', onSelect: () => void reopen(item.message.sendId) },
            // One Mail can't be sure about stays until it is read; so does one from before, as nobody may have been there.
            duration: restored || item.state.uncertain ? 0 : 10_000,
          })
        }
      }),
    [toast],
  )

  // Those kept as Mail stopped, once what becomes of them is heard above.
  useEffect(() => outbox.restore(), [])

  // Stays until it is read: the person had pressed Send.
  useEffect(() => watchCameBack(messages => toast.show({ id: 'outbox:came-back', message: cameBackWords(messages), tone: 'bad', duration: 0 })), [toast])

  // The desktop app asks before closing or quitting while messages wait, or a draft is too large to save (#454) or its account signed out of (#866;
  // electron/outbox-guard.cjs).
  useEffect(() => {
    const native = (globalThis as { mailNative?: { outbox?: (count: number, drafts: number, unkept: number, noDraft: number, noAccount: number) => void } }).mailNative
    if (!native?.outbox) return
    let told = ''
    const tell = () => {
      // Both at once: it is its account the person has to see to first.
      const signedOut = drafts.noAccountIds
      const large = drafts.tooLargeIds.filter(id => !signedOut.includes(id)).length
      // Unkept: its draft turned down by the service for good, or the page's storage full (in the desktop app, a file it couldn't write).
      const safe = outbox.items.filter(i => outbox.isSafe(i, id => Boolean(drafts.get(id))))
      const unkept = outbox.items.length - safe.length
      const noDraft = safe.filter(i => !i.message.draft).length
      // Drafts tell of every change to any of them.
      const now = `${outbox.items.length} ${large} ${unkept} ${noDraft} ${signedOut.length}`
      if (now === told) return
      told = now
      native.outbox?.(outbox.items.length, large, unkept, noDraft, signedOut.length)
    }
    tell()
    const offs = [outbox.subscribe(tell), drafts.subscribe(tell)]
    return () => offs.forEach(off => off())
  }, [])

  const undo = (item: Queued) => {
    if (!reopen(item.message.sendId)) toast.show({ id: toastId(item), message: 'Too late to undo: it is already on its way.' })
  }
  return null
}

/** Why a message waits, and what then. */
export const heldWords = (keyring: 'locked' | 'missing'): string =>
  keyring === 'locked' ? 'Your keyring is locked. It goes once you unlock it.' : 'Your keyring isn’t answering. It goes once it does.'

/** From how many seconds into a send its row says it is still sending, and for how long. */
export const STILL_SENDING_S = 10

/** What a message in the Outbox is doing, in words. */
export function outboxStatus(item: Queued, now: number): string {
  switch (item.state.k) {
    case 'waiting': {
      // Never more than the wait itself, though `now` is a moment old.
      const s = Math.min(UNDO_SECONDS, Math.max(0, Math.ceil((item.state.until - now) / 1000)))
      return s > 0 ? `Sending in ${s} s` : 'Sending…'
    }
    case 'sending': {
      // A send that takes long says so, so a message isn't taken to be stuck (#664).
      const s = item.state.since === undefined ? 0 : Math.max(0, Math.floor((now - item.state.since) / 1000))
      if (s < STILL_SENDING_S) return 'Sending…'
      return `Still sending, ${s} s so far.${item.message.attachments?.length ? ' A message with files can take a few minutes.' : ''}`
    }
    case 'held':
      return item.state.keyring === 'locked' ? 'Waiting for your keyring to be unlocked' : 'Waiting for your keyring'
    case 'failed':
      return `${item.state.uncertain ? 'May have been sent' : 'Not sent'}. ${item.state.error}`
  }
}

/**
 * Send again: disabled for UNREAD_MS after it is shown to have been looked for and not found, as outbox.retry does nothing
 * then. Counted from when that is on the screen, however slow the computer.
 */
function SendAgain({ item, about }: { readonly item: Queued; readonly about: string }) {
  const [ready, setReady] = useState(() => item.state.k !== 'failed' || !item.state.looked || Date.now() - (item.toldAt ?? 0) >= UNREAD_MS)
  useEffect(() => {
    if (ready) return
    const timer = setTimeout(() => setReady(true), UNREAD_MS)
    return () => clearTimeout(timer)
  }, [ready])
  return (
    <Button size="small" icon={<Icon name="sent" />} aria-describedby={about} disabled={!ready} onClick={() => outbox.retry(item.message.sendId)}>
      Send again
    </Button>
  )
}

/** Edit opens a message in Compose again; an invitation's answer or an event's cancellation, which has nothing to edit, is only taken out. */
const editLabel = (item: Queued) => (editable(item) ? 'Edit' : 'Remove')

/** The Outbox's list: each message with what it is doing, and Undo, Edit or Send again. */
export function OutboxList() {
  const items = useOutbox()
  const [now, setNow] = useState(() => Date.now())
  // Undo's countdown, quarter seconds; a send's time so far, seconds.
  const counting = items.some(i => i.state.k === 'waiting') ? 250 : items.some(i => i.state.k === 'sending') ? 1000 : 0
  useEffect(() => {
    if (!counting) return
    // From now, not from when the last countdown stopped: a new one doesn't start at "Sending in 300 s".
    setNow(Date.now())
    const tick = window.setInterval(() => setNow(Date.now()), counting)
    return () => window.clearInterval(tick)
  }, [counting])

  if (items.length === 0) {
    return (
      <div className="outbox-list">
        <p className="outbox-empty">Outbox is empty.</p>
      </div>
    )
  }
  return (
    <ul className="outbox-list" aria-label="Outbox">
      {items.map(item => {
        const id = item.message.sendId
        const failed = item.state.k === 'failed'
        // The buttons are named by the app, never by the message's own words (HIG §6, Name the control, not its
        // contents); who it goes to and its subject describe them, so a screen reader still tells the rows apart.
        const about = `outbox-${id}-to outbox-${id}-subject`
        return (
          <li key={id} className="outbox-row">
            <div className="outbox-text">
              <div className="outbox-line">
                <div id={`outbox-${id}-to`} className="outbox-to">{item.toShown}</div>
                {item.message.attachments && <HasFiles />}
              </div>
              <div id={`outbox-${id}-subject`} className="outbox-subject">{item.message.subject || 'No subject'}</div>
              {/* Not a live region: its countdown would be read out each second; the toasts say what happens. */}
              <div className={failed ? 'outbox-status bad' : 'outbox-status'}>
                {outboxStatus(item, now)}
              </div>
            </div>
            <div className="outbox-actions">
              {item.state.k === 'waiting' && (
                <Button size="small" aria-describedby={about} onClick={() => reopen(id)}>
                  Undo
                </Button>
              )}
              {item.state.k === 'held' && (
                <>
                  <Button size="small" aria-describedby={about} onClick={() => reopen(id)}>
                    {editLabel(item)}
                  </Button>
                  {item.state.keyring === 'locked' && (
                    <Button size="small" aria-describedby={about} onClick={() => void unlockKeyring()}>
                      Unlock
                    </Button>
                  )}
                </>
              )}
              {failed && (
                <>
                  <Button size="small" aria-describedby={about} onClick={() => reopen(id)}>
                    {editLabel(item)}
                  </Button>
                  {!needsFrom(item) && <SendAgain item={item} about={about} />}
                </>
              )}
            </div>
          </li>
        )
      })}
    </ul>
  )
}
