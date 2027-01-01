/*
 * The keyring Mail keeps its sign-ins in, when it can't read them: one quiet line, for every account at once, at the foot
 * of the mailboxes and in Settings › Accounts. Unlock has the system ask; once it is unlocked, by that or anything
 * else, the line goes and new mail comes by itself.
 * And in Settings › Accounts alone, the sign-ins of accounts signed out of that it didn't let go of (#843).
 */
import { Button } from '@liberation-data/desk/react'
import { useEffect, useRef, useState } from 'react'
import { keyringOpen, keyringWords, knownAccounts, leftGone, leftWords, removeLeft, unlockKeyring, useAccounts } from './accounts'

export function KeyringNotice({ className = 'update-notice' }: { readonly className?: string }) {
  const accounts = useAccounts()
  const words = keyringWords(accounts?.keyring)
  if (!words || !accounts?.accounts.length) return null
  return (
    <aside className={`keyring-notice ${className}`} aria-label="Keyring">
      <p role="status">{words}</p>
      {accounts.keyring === 'locked' && (
        <Button size="small" onClick={() => void unlockKeyring()}>
          Unlock
        </Button>
      )}
    </aside>
  )
}

/** The old sign-ins still in the keyring, and a button to remove them: trying may ask the person, so it waits for a press. */
export function LeftInKeyring() {
  const accounts = useAccounts()
  const left = accounts?.left ?? []
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  // Said in the row's place once they are gone, and given the focus the button had.
  const [gone, setGone] = useState<string | null>(null)
  // What was said is of the ones left then: not of others since, nor of one signed in to again or removed as the keyring opened.
  const now = `${accounts?.keyring} ${left.join()}`
  const [seen, setSeen] = useState(now)
  if (now !== seen) {
    setSeen(now)
    setError(null)
    // Nor while the keyring isn't open: what it has isn't known then, as of an account signed out of again.
    if (left.length || !keyringOpen(accounts)) setGone(null)
  }
  const said = useRef<HTMLParagraphElement>(null)
  const button = useRef<HTMLButtonElement>(null)
  const held = useRef(false)
  useEffect(() => {
    // Not taken from where the person went on to meanwhile.
    if (gone && held.current && document.activeElement === document.body) said.current?.focus()
    held.current = false
  }, [gone])
  // Found locked, the keyring has the row go (it is tried again as it opens), but not what came of the press.
  if (!left.length && error) return <p className="signin-status bad" role="alert">{error}</p>
  if (!left.length) return gone && !busy ? <p ref={said} className="signin-status" role="status" tabIndex={-1}>{gone}</p> : null
  const remove = async () => {
    if (busy) return
    const words = leftGone(left)
    setBusy(true)
    setError(null)
    setGone(null)
    held.current = document.activeElement === button.current
    const failed = await removeLeft()
    setBusy(false)
    setError(failed)
    if (!failed && !knownAccounts()?.left?.length) setGone(words)
  }
  return (
    <aside className="keyring-left" aria-label="Old sign-ins">
      <div className="keyring-notice keyring-settings">
        <p role="status">{leftWords(left)}</p>
        <Button ref={button} size="small" aria-disabled={busy} onClick={() => void remove()}>
          {busy ? 'Removing…' : left.length === 1 ? 'Remove old sign-in' : 'Remove old sign-ins'}
        </Button>
      </div>
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </aside>
  )
}
