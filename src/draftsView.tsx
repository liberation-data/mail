/*
 * Drafts written here (drafts.ts), in the Drafts place: the messages being written that aren't open in a
 * Compose window. Opening one resumes it; Delete draft deletes it, with Undo.
 */
import { useEffect, useId, useRef } from 'react'
import { Button, menuAction, useCommand, useContextMenu, useToast } from '@liberation-data/desk/react'
import { Icon } from './icons'
import { closedDrafts, draftRoute, drafts as appDrafts, textOf, useDrafts } from './drafts'
import type { Draft, DraftInput, Drafts } from './drafts'
import { hasFiles, sendFiles } from './sendFiles'
import { pushStep } from './store'
import { Commands, CONVERSATION_COMMANDS, HasFiles, When } from './ui'

/** What a draft's row says when another device may have sent it (#179). */
export const MAYBE_SENT = 'May have been sent from another device'

/** Who a draft goes to, as its row shows it. */
export const draftTo = (d: Draft): string => d.to.trim() || d.cc.trim() || 'No recipients'

/**
 * Deletes a draft, saying so with Undo, which keeps it again (in Drafts); so does Edit › Undo, in its turn (#114).
 * `message` repeats the verb pressed: Delete draft's by default, Compose's Discard its own. Undo leaves the keyboard on
 * the draft's row, when Drafts shows it, rather than nowhere as its toast goes.
 */
export function deleteDraft(d: DraftInput, toast: ReturnType<typeof useToast>, drafts: Drafts = appDrafts, message = 'Draft deleted.', label = 'Delete draft') {
  void drafts.remove(d.id)
  // In place of the last step's toast (mailWindow.tsx's `announce`), whose Undo takes back whatever was done last: now this.
  const id = 'undo'
  const takeBack = pushStep(label, () => {
    toast.dismiss(id)
    // A file still on its way as it was discarded may have come since (sendFiles.ts).
    drafts.change(d.id, () => ({ ...d, attachments: sendFiles.idsOf(d.id) ?? d.attachments, open: false }))
    // Refused for good: its row goes again, which is said. Not when it was deleted again meanwhile: that says so itself.
    void drafts.flush(d.id).then(() => {
      if (!drafts.get(d.id) && !drafts.removed(d.id)) toast.show({ message: 'This draft can’t be brought back. It was already sent, or its account isn’t signed in.', tone: 'bad' })
    })
    setTimeout(() => {
      const doc = globalThis.document
      if (!doc || (doc.activeElement && doc.activeElement !== doc.body)) return
      doc.querySelector<HTMLElement>(`.draft-row[data-draft="${CSS.escape(d.id)}"] .draft-open`)?.focus()
    })
  })
  toast.show({ id, message, action: { label: 'Undo', onSelect: takeBack } })
}

function DraftRow({ draft, onOpen, onDelete: deleteIt }: { readonly draft: Draft; readonly onOpen: () => void; readonly onDelete: () => void }) {
  const row = useRef<HTMLLIElement>(null)
  // The keyboard goes on to the next draft (else the one before, else the list below) rather than nowhere.
  const onDelete = () => {
    const li = row.current
    const next = (li?.nextElementSibling ?? li?.previousElementSibling)?.querySelector<HTMLElement>('.draft-open') ?? li?.closest('.list-pane')?.querySelector<HTMLElement>('.list')
    // Before the row goes: with the keyboard nowhere, a second press would act on the conversation below.
    // Not scrolled to: it takes this row's place, and a scroll first would put another draft's button under the pointer.
    next?.focus({ preventScroll: true })
    deleteIt()
  }
  // With the keyboard here the menus and their keys act on this draft, or are off (#96).
  useCommand(Commands.trash, onDelete, { at: row })
  for (const command of CONVERSATION_COMMANDS) useCommand(command, () => {}, { at: row, enabled: false })
  const { target, menu } = useContextMenu({
    label: 'Draft',
    items: () => [menuAction('Open', onOpen), menuAction('Delete draft', onDelete)],
  })
  const words = textOf(draft.html)
  // Named by the app, never by the draft's own words (HIG §6, Name the control, not its contents); what it holds
  // describes it, so a screen reader still tells the drafts apart.
  const about = useId()
  return (
    // Takes the focus its closing menu gives back, and a click beside its words, and passes it to its button: left
    // nowhere, the keys would act on the conversation below (#96). Without a scroll, which would shut the menu opening.
    <li ref={row} className="draft-row" data-draft={draft.id} tabIndex={-1} onFocus={e => e.target === e.currentTarget && e.currentTarget.querySelector<HTMLElement>('.draft-open')?.focus({ preventScroll: true })} {...target}>
      <button type="button" className="draft-open" aria-label="Open draft" aria-describedby={`${about}-line ${about}-subject${draft.maybeSent ? ` ${about}-sent` : ''}${draft.keptHere ? ` ${about}-kept` : ''}`}
        // A double-click, as opens a draft in the list below, is one: its row goes as it opens, and the second press would open the next.
        onClick={e => e.detail <= 1 && onOpen()}
      >
        <span id={`${about}-line`} className="draft-line">
          <span className="draft-to">{draftTo(draft)}</span>
          <span className="draft-when">{hasFiles(draft.attachments) && <HasFiles />}<When iso={new Date(draft.modifiedAt).toISOString()} /></span>
        </span>
        <span id={`${about}-subject`} className="draft-subject">
          {draft.subject.trim() || 'No subject'}
          {words && <span className="draft-words"> — {words}</span>}
        </span>
        {draft.maybeSent && <span id={`${about}-sent`} className="draft-kept">{MAYBE_SENT}</span>}
        {draft.keptHere && <span id={`${about}-kept`} className="draft-kept">{draft.keptHere}</span>}
      </button>
      <Button size="small" intent="quiet" icon={<Icon name="trash" />} aria-label="Delete draft" aria-describedby={`${about}-line ${about}-subject`} onClick={onDelete} />
      {menu}
    </li>
  )
}

/**
 * The drafts written here and not open, an account's only when one is shown (`account`, its address), above those
 * written elsewhere, from the account's own Drafts. Headed by where each was written, not where it is kept: these are
 * copied to the account too (#43). Nothing when there are none: the list below says whether Drafts is empty.
 */
export function SavedDrafts({ account, onOpen, drafts = appDrafts }: { readonly account: string | null; readonly onOpen: (route: string) => void; readonly drafts?: Drafts }) {
  const toast = useToast()
  // One finished on another device goes from the service (#43): asked for as Drafts shows, and each minute it does.
  useEffect(() => {
    const ask = () => void drafts.refresh().catch(() => {})
    ask()
    const timer = setInterval(ask, 60_000)
    return () => clearInterval(timer)
  }, [drafts])
  const list = closedDrafts(useDrafts(drafts), account)
  if (!list.length) return null
  return (
    <section className="saved-drafts" aria-labelledby="saved-drafts-title">
      <h3 id="saved-drafts-title" className="saved-drafts-title">
        Written here
      </h3>
      <ul aria-labelledby="saved-drafts-title">
        {list.map(d => (
          <DraftRow key={d.id} draft={d} onOpen={() => onOpen(draftRoute(d.id))} onDelete={() => deleteDraft(d, toast, drafts)} />
        ))}
      </ul>
    </section>
  )
}

/** The heading of the drafts below these, made on another device or in the provider's web mail: only while both groups show. */
export const ELSEWHERE_TITLE = 'Written elsewhere'

/** Drafts' empty state, when neither this computer nor the mail server holds one. */
export const DRAFTS_EMPTY = 'No drafts. A message you start writing is kept here until you send it, even if Mail closes.'
