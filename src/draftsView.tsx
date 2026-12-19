/*
 * Drafts kept on this computer (drafts.ts), in the Drafts place: the messages being written that aren't open in a
 * Compose window. Opening one resumes it; Delete draft deletes it, with Undo.
 */
import { Button, menuAction, useContextMenu, useToast } from '@liberation-data/desk/react'
import { Icon } from './icons'
import { closedDrafts, draftRoute, drafts as appDrafts, textOf, useDrafts } from './drafts'
import type { Draft, DraftInput, Drafts } from './drafts'
import { when } from './ui'

/** Who a draft goes to, as its row shows it. */
export const draftTo = (d: Draft): string => d.to.trim() || 'No recipients'

/** Deletes a draft, saying so with Undo, which keeps it again (in Drafts). */
export function deleteDraft(d: DraftInput, toast: ReturnType<typeof useToast>, drafts: Drafts = appDrafts) {
  void drafts.remove(d.id)
  toast.show({
    message: 'Draft deleted.',
    action: {
      label: 'Undo',
      onSelect: () => {
        drafts.change(d.id, () => ({ ...d, open: false }))
        void drafts.flush(d.id)
      },
    },
  })
}

function DraftRow({ draft, onOpen, onDelete }: { readonly draft: Draft; readonly onOpen: () => void; readonly onDelete: () => void }) {
  const { target, menu } = useContextMenu({
    label: 'Draft',
    items: () => [menuAction('Open', onOpen), menuAction('Delete draft', onDelete)],
  })
  const words = textOf(draft.html)
  return (
    <li className="draft-row" {...target}>
      <button type="button" className="draft-open" onClick={onOpen}>
        <span className="draft-line">
          <span className="draft-to">{draftTo(draft)}</span>
          <span className="draft-when">{when(new Date(draft.modifiedAt).toISOString())}</span>
        </span>
        <span className="draft-subject">
          {draft.subject.trim() || 'No subject'}
          {words && <span className="draft-words"> — {words}</span>}
        </span>
      </button>
      <Button size="small" intent="quiet" icon={<Icon name="trash" />} aria-label="Delete draft" onClick={onDelete} />
      {menu}
    </li>
  )
}

/**
 * The drafts kept on this computer and not open, an account's only when one is shown (`account`, its address), above
 * the account's own Drafts from its mail server. Nothing when there are none: the list below says whether Drafts is
 * empty.
 */
export function SavedDrafts({ account, onOpen, drafts = appDrafts }: { readonly account: string | null; readonly onOpen: (route: string) => void; readonly drafts?: Drafts }) {
  const toast = useToast()
  const list = closedDrafts(useDrafts(drafts), account)
  if (!list.length) return null
  return (
    <section className="saved-drafts" aria-labelledby="saved-drafts-title">
      <h3 id="saved-drafts-title" className="saved-drafts-title">
        On this computer
      </h3>
      <ul aria-labelledby="saved-drafts-title">
        {list.map(d => (
          <DraftRow key={d.id} draft={d} onOpen={() => onOpen(draftRoute(d.id))} onDelete={() => deleteDraft(d, toast, drafts)} />
        ))}
      </ul>
    </section>
  )
}

/** Drafts' empty state, when neither this computer nor the mail server holds one. */
export const DRAFTS_EMPTY = 'No drafts. A message you start writing is kept here until you send it, even if Mail closes.'
