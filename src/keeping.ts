/*
 * Whether what is written in a Compose window is kept, and keeping it again once it can be (#445, #864). The one place
 * that says so: Compose's words below the text, the question as its window closes or Mail quits, and what is said after
 * go by it.
 *
 * Two things stop a draft being kept. Too large (drafts.ts says): what was kept before stays, and a change that fits is
 * saved as any other. Its account signed out of: the service erases all it had of the draft at once, its words and its
 * files, and refuses it (422) until it goes from an account Mail has, or from none. Then all of it is made again in one step, its
 * words saved and its files looked for after, and uploaded again where they went: never one without the other.
 */
import { useEffect, useRef } from 'react'
import { accountNamed } from './accounts'
import type { useAccounts } from './accounts'
import { isBlank, useTooLarge } from './drafts'
import type { DraftInput, Drafts } from './drafts'
import type { MessageFiles } from './sendFiles'

/** Why what is written isn't kept. */
export type Unkept = 'large' | 'account'

export interface Keeping {
  readonly tooLarge: boolean
  /** What closing its window now would lose, if anything: measured as closing saves it, so one not yet tried counts. */
  lost(): Unkept | null
  /** The person changed something: typing in the body doesn't draw the window again. */
  changed(): void
}

/**
 * For the draft [id], going from the account [from], [noAccount] as that is signed out of. [wanted]: whether it is a draft to keep (changed by
 * the person, or with files of its own, and its window not done with). [written]: whether the person changed it, so closing
 * its window asks: a forward left as it opened is lost unasked. [now]: the draft as it is; [keep] saves it at once.
 */
export function useKeeping({ drafts, id, from, noAccount, accounts, wanted, written, now, keep, files }: {
  drafts: Drafts
  id: string
  from: string | null
  noAccount: boolean
  accounts: ReturnType<typeof useAccounts>
  wanted: () => boolean
  written: () => boolean
  now: () => DraftInput
  keep: () => Promise<void>
  files: Pick<MessageFiles, 'lookAgain'>
}): Keeping {
  const tooLarge = useTooLarge(drafts, id)
  const signedOut = useRef(noAccount)
  // Every account it went from. One no account was chosen for moves to another as its own is refused or signed out of, so
  // what the service had of it may have been any of theirs.
  const wentFrom = useRef(new Set<string>())
  /** An account it went from is signed out of, and it hasn't been kept again since. */
  const erased = useRef(false)
  useEffect(() => {
    signedOut.current = noAccount
    if (from) wentFrom.current.add(from)
    for (const was of wentFrom.current) {
      if (!accounts || accountNamed(was, accounts.accounts)) continue
      wentFrom.current.delete(was)
      erased.current = true
    }
    // With no account left at all, the service keeps one that names none.
    if (!erased.current || noAccount) return
    erased.current = false
    if (wanted()) files.lookAgain(keep())
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [noAccount, from, accounts])
  // What quitting Mail would lose with it (#866): told as it is drawn, and as it changes.
  const tell = () => drafts.setNoAccount(id, signedOut.current && written() && !isBlank(now()))
  useEffect(tell)
  useEffect(() => () => drafts.setNoAccount(id, false), [drafts, id])
  return {
    tooLarge,
    changed: tell,
    lost() {
      const last = now()
      if (signedOut.current && !isBlank(last)) return 'account'
      return drafts.tooLargeToSave(id, { ...last, open: false }) ? 'large' : null
    },
  }
}
