/*
 * Accounts as people see them: the first-run screen that signs in (HIG §8: one question, then hand over), and
 * Settings › Accounts, the one home for each account's name, signing out, and adding another.
 */
import { useRef, useState } from 'react'
import { Alert, Button, Section, TextField, Toggle } from '@liberation-data/desk/react'
import { Icon } from './icons'
import { renameAccount, signIn, signOut, useAccounts, usePreferences } from './accounts'
import type { AccountJson } from './accounts'

/** Signing in, as one button: waiting on the browser, and what went wrong. Shared by first run and Add account. */
function useSignIn() {
  const [phase, setPhase] = useState<{ k: 'idle' } | { k: 'waiting' } | { k: 'failed'; error: string }>({ k: 'idle' })
  // Each attempt's own flag: Cancel stops the one waiting, and a later attempt isn't stopped by an earlier Cancel.
  const attempt = useRef<{ cancelled: boolean } | null>(null)
  const start = async () => {
    const mine = { cancelled: false }
    attempt.current = mine
    setPhase({ k: 'waiting' })
    const done = await signIn(fetch, undefined, () => mine.cancelled)
    if (attempt.current !== mine) return
    setPhase(done.error ? { k: 'failed', error: done.error } : { k: 'idle' })
  }
  const cancel = () => {
    if (attempt.current) attempt.current.cancelled = true
    attempt.current = null
    setPhase({ k: 'idle' })
  }
  return { phase, start, cancel }
}

function SignInStatus({ phase, onCancel }: { readonly phase: ReturnType<typeof useSignIn>['phase']; readonly onCancel: () => void }) {
  if (phase.k === 'waiting')
    return (
      <div className="signin-waiting">
        <p className="signin-status" role="status">Finish signing in in your browser. Mail is waiting for Google.</p>
        <Button size="small" onClick={onCancel}>Cancel</Button>
      </div>
    )
  if (phase.k === 'failed') return <p className="signin-status bad" role="alert">{phase.error}</p>
  return null
}

/** First run, with no account: what Mail is, and one thing to do. */
export function Welcome() {
  const accounts = useAccounts()
  const { phase, start, cancel } = useSignIn()
  const cannot = accounts && !accounts.canSignIn
  return (
    <div className="welcome">
      <Icon name="inbox" size={48} />
      <h1>Welcome to Liberation Mail</h1>
      <p>Sign in with Google to bring in your Gmail. Your mail is kept on this computer, and searched here too.</p>
      {cannot ? (
        <p className="signin-status bad" role="alert">
          This copy of Mail has no Google sign-in set up. Put Google&rsquo;s client_secret.json in ~/.config/mail, then open Mail again.
        </p>
      ) : (
        <Button intent="default" onClick={() => void start()} disabled={phase.k === 'waiting' || !accounts}>
          {phase.k === 'waiting' ? 'Waiting for Google…' : 'Sign in with Google'}
        </Button>
      )}
      <SignInStatus phase={phase} onCancel={cancel} />
      <p className="welcome-note">Mail asks Google to read, send and organise your mail. It can&rsquo;t delete mail for good or change your Gmail settings.</p>
    </div>
  )
}

function AccountRow({ account, onNotice }: { readonly account: AccountJson; readonly onNotice: (notice: string | null) => void }) {
  const [name, setName] = useState(account.name ?? '')
  const [error, setError] = useState<string | null>(null)
  const [asking, setAsking] = useState(false)
  const [leaving, setLeaving] = useState(false)
  // A signed-out account signs in again the same way as a new one: Google's page, choosing this account.
  const again = useSignIn()
  const save = async () => {
    if ((account.name ?? '') === name.trim()) return
    setError(await renameAccount(account.id, name))
  }
  return (
    <Section title={account.email}>
      <div className="settings-rows">
        <TextField
          label="Your name"
          value={name}
          help={`Who your mail from ${account.email} says it’s from. Left empty, it’s Gmail’s name for you, or your address alone.`}
          error={error ?? undefined}
          onChange={e => setName(e.target.value)}
          onBlur={() => void save()}
          onKeyDown={e => e.key === 'Enter' && void save()}
        />
        {account.state === 'signed-out' && <p className="signin-status bad">Mail isn&rsquo;t signed in to this account, so no new mail comes in.</p>}
        <SignInStatus phase={again.phase} onCancel={again.cancel} />
        <div className="account-actions">
          {account.state === 'signed-out' && (
            <Button onClick={() => void again.start()} disabled={again.phase.k === 'waiting'}>
              {again.phase.k === 'waiting' ? 'Waiting for Google…' : 'Sign in again…'}
            </Button>
          )}
          <Button intent="destructive" disabled={leaving} onClick={() => setAsking(true)}>
            {leaving ? 'Signing out…' : 'Sign out…'}
          </Button>
        </div>
      </div>
      <Alert
        open={asking}
        title={`Sign out of ${account.email}?`}
        message="Its mail on this computer is removed, and Mail’s access to the account ends. The mail stays in Gmail, and comes back if you sign in again."
        confirmLabel="Sign out"
        destructive
        onCancel={() => setAsking(false)}
        onConfirm={async () => {
          setAsking(false)
          setLeaving(true)
          const { error: failed, notice } = await signOut(account.id)
          setLeaving(false)
          if (failed) setError(failed)
          // Each sign-out replaces the last one's notice, so a fixed one doesn't linger.
          onNotice(notice)
        }}
      />
    </Section>
  )
}

/** Settings › Accounts with real mail: each account, and Add account. */
export function ServiceAccountsSettings() {
  const accounts = useAccounts()
  const { phase, start, cancel } = useSignIn()
  // Said after a sign-out, which outlives the account's own row.
  const [notice, setNotice] = useState<string | null>(null)
  if (!accounts) return <p className="desk-text-muted">Asking the Mail service…</p>
  return (
    <div className="accounts-list">
      {notice && <p className="signin-status" role="status">{notice}</p>}
      {accounts.accounts.map(a => (
        <AccountRow key={a.id} account={a} onNotice={setNotice} />
      ))}
      <div className="account-add">
        <div>
          <Button onClick={() => void start()} disabled={phase.k === 'waiting' || !accounts.canSignIn}>
            {phase.k === 'waiting' ? 'Waiting for Google…' : 'Add account…'}
          </Button>
        </div>
        <SignInStatus phase={phase} onCancel={cancel} />
        <p className="desk-text-small desk-text-muted">Gmail accounts only for now. Microsoft and other IMAP accounts come later.</p>
      </div>
      {accounts.accounts.length > 1 && <OwnRepliesSetting />}
    </div>
  )
}

/** Mark my own replies from my other accounts as read: the service does it as mail arrives. */
function OwnRepliesSetting() {
  const [prefs, save] = usePreferences()
  const [error, setError] = useState<string | null>(null)
  if (!prefs) return null
  return (
    <div className="account-own-replies">
      <Toggle
        checked={prefs.ownRepliesRead}
        onChange={(on: boolean) => void save({ ownRepliesRead: on }).then(setError)}
        label="Mark my own replies from my other accounts as read"
        description="A reply you send from one account arrives in the others already read. Notes to yourself stay unread."
      />
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </div>
  )
}
