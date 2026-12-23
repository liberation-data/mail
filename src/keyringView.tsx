/*
 * The keyring Mail keeps its sign-ins in, when it can't read them: one quiet line, for every account at once, at the foot
 * of the mailboxes and in Settings › Accounts. Unlock has the system ask; once it is unlocked, by that or anything
 * else, the line goes and new mail comes by itself.
 */
import { Button } from '@liberation-data/desk/react'
import { keyringWords, unlockKeyring, useAccounts } from './accounts'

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
