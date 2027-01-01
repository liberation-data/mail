/*
 * The keyring Mail keeps its sign-ins in, when it can't read them: one quiet line, for every account at once, at the foot
 * of the mailboxes and in Settings › Accounts. Unlock has the system ask; once it is unlocked, by that or anything
 * else, the line goes and new mail comes by itself.
 * And in Settings › Accounts alone, the sign-ins of accounts signed out of that it didn't let go of (#843).
 */
import { Button } from '@liberation-data/desk/react'
import { useState } from 'react'
import { keyringWords, leftWords, removeLeft, unlockKeyring, useAccounts } from './accounts'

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
  const left = useAccounts()?.left ?? []
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  if (!left.length) return null
  const remove = async () => {
    setBusy(true)
    setError(null)
    const failed = await removeLeft()
    setBusy(false)
    setError(failed)
  }
  return (
    <aside className="keyring-left" aria-label="Old sign-ins">
      <div className="keyring-notice keyring-settings">
        <p role="status">{leftWords(left)}</p>
        <Button size="small" disabled={busy} onClick={() => void remove()}>
          {busy ? 'Removing…' : left.length === 1 ? 'Remove old sign-in' : 'Remove old sign-ins'}
        </Button>
      </div>
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </aside>
  )
}
