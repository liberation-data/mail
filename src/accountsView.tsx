/*
 * Accounts as people see them: the first-run screen that signs in (HIG §8: one question, then hand over), and
 * Settings › Accounts, the one home for each account's name, signing out, and adding another.
 */
import { useRef, useState } from 'react'
import { ActionSheet, Alert, Button, PopUpButton, Section, SegmentedControl, Sheet, TextField, Toggle } from '@liberation-data/desk/react'
import { Icon } from './icons'
import { addImapAccount, emptyImapForm, IMAP_SERVICES, providerName, renameAccount, signIn, signInAgainForm, signInProblem, signOut, useAccounts, usePreferences, ZOHO_REGIONS } from './accounts'
import type { AccountJson, ImapField, ImapForm, ImapService, Security } from './accounts'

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
      <OtherAccountChoice onGoogle={null} label="Use Zoho Mail, iCloud Mail or another server…" />
    </div>
  )
}

/**
 * Add account: Google, or an IMAP account (Zoho Mail, iCloud Mail, another server), chosen in an action sheet
 * beside the button (HIG §7: one thing done several ways), then the IMAP sheet. [onGoogle] null leaves Google out.
 */
function OtherAccountChoice({ onGoogle, label, disabled = false }: { readonly onGoogle: (() => void) | null; readonly label: string; readonly disabled?: boolean }) {
  const anchor = useRef<HTMLButtonElement>(null)
  const [choosing, setChoosing] = useState(false)
  const [adding, setAdding] = useState<ImapService | null>(null)
  const imap = (service: ImapService) => ({ label: service === 'other' ? 'Another IMAP server' : IMAP_SERVICES[service].name, onSelect: () => setAdding(service) })
  return (
    <>
      <Button ref={anchor} intent={onGoogle ? undefined : 'quiet'} disabled={disabled} onClick={() => setChoosing(true)}>
        {label}
      </Button>
      <ActionSheet
        open={choosing}
        anchor={anchor}
        title="Add an account"
        onDismiss={() => setChoosing(false)}
        actions={[...(onGoogle ? [{ label: 'Google', onSelect: onGoogle }] : []), imap('zoho'), imap('icloud'), imap('other')]}
      />
      {adding && <ImapSheet service={adding} onDone={() => setAdding(null)} />}
    </>
  )
}

/**
 * Adding an IMAP account: the address and app password, Zoho's data centre, or another server's names. Add signs in
 * once to check them; what went wrong is said beside its field, or under the fields. With [again], signing in to an
 * account Mail has, its address and service filled in: the new password replaces the one kept.
 */
export function ImapSheet({ service, again, onDone }: { readonly service: ImapService; readonly again?: AccountJson; readonly onDone: () => void }) {
  const email = again?.email ?? ''
  const [form, setForm] = useState<ImapForm>(again ? signInAgainForm(again) : emptyImapForm(service))
  const [error, setError] = useState<{ field: ImapField; text: string } | null>(null)
  const [busy, setBusy] = useState(false)
  const set = <K extends keyof ImapForm>(key: K) => (value: ImapForm[K]) => {
    setForm(f => ({ ...f, [key]: value }))
    // An error lifts as the field it is about is fixed.
    if (error && error.field === key) setError(null)
  }
  const on = (key: 'email' | 'password' | 'imapHost' | 'imapPort' | 'smtpHost' | 'smtpPort' | 'username') => (e: { target: { value: string } }) => set(key)(e.target.value)
  const fieldError = (f: ImapField) => (error && error.field === f ? error.text : undefined)
  const info = IMAP_SERVICES[service]
  const submit = async () => {
    if (busy) return
    setBusy(true)
    const done = await addImapAccount(form)
    setBusy(false)
    if (done.error) setError({ field: done.field ?? null, text: done.error })
    else onDone()
  }
  // Under a label of its own, as the port beside it is (HIG §6: every field has a visible label).
  const security = (label: string, value: Security, onChange: (v: Security) => void) => (
    <div className="desk-field">
      <span className="desk-label" aria-hidden="true">{label}</span>
      <SegmentedControl
        label={label}
        value={value}
        onChange={onChange}
        options={[
          { value: 'ssl', label: 'SSL/TLS' },
          { value: 'starttls', label: 'STARTTLS' },
        ]}
      />
    </div>
  )
  return (
    <Sheet
      open
      onDismiss={() => !busy && onDone()}
      title={again ? `Sign in to ${again.email} again` : info.title}
      description="Mail reads this account’s mail for now. Changing it and sending from it come in the next update."
      actions={
        <>
          <Button onClick={onDone} disabled={busy}>Cancel</Button>
          <Button intent="default" type="submit" form="imap-add" disabled={busy}>
            {busy ? 'Signing in…' : again ? 'Sign in' : 'Add account'}
          </Button>
        </>
      }
    >
      <form
        id="imap-add"
        className="imap-form desk-fields"
        noValidate
        onSubmit={e => {
          e.preventDefault()
          void submit()
        }}
      >
        {/* Signing in again keeps the address: another one would add a second account, not replace this one's password.
            Fixed, so shown as text rather than a field that looks as if it could be typed in, and the password is the first stop. */}
        {again ? (
          <div className="desk-field" role="group" aria-label="Email address">
            <span className="desk-label" aria-hidden="true">Email address</span>
            <span>{form.email}</span>
          </div>
        ) : (
          <TextField
            label="Email address"
            type="email"
            autoComplete="off"
            spellCheck={false}
            value={form.email}
            onChange={on('email')}
            error={fieldError('email')}
            autoFocus={!email}
          />
        )}
        <TextField
          label={service === 'other' ? 'Password' : 'App password'}
          type="password"
          autoComplete="off"
          value={form.password}
          onChange={on('password')}
          help={info.password}
          error={fieldError('password')}
          autoFocus={Boolean(email)}
        />
        {service === 'zoho' && (
          <PopUpButton
            label="Data centre"
            value={form.region}
            onChange={set('region')}
            options={ZOHO_REGIONS.map(r => ({ value: r.value, label: r.label, description: r.description }))}
          />
        )}
        {service === 'other' && (
          <>
            <TextField label="IMAP server" placeholder="imap.example.com" spellCheck={false} value={form.imapHost} onChange={on('imapHost')} error={fieldError('imapHost')} />
            <div className="imap-form-row">
              {security('IMAP security', form.imapSecurity, set('imapSecurity'))}
              <TextField label="IMAP port" inputMode="numeric" placeholder={form.imapSecurity === 'ssl' ? '993' : '143'} value={form.imapPort} onChange={on('imapPort')} error={fieldError('imapPort')} />
            </div>
            <TextField label="Username" spellCheck={false} value={form.username} onChange={on('username')} help="Left empty, your email address." />
            <TextField label="SMTP server" placeholder="smtp.example.com" spellCheck={false} value={form.smtpHost} onChange={on('smtpHost')} help="For sending, which comes in the next update." error={fieldError('smtpHost')} />
            <div className="imap-form-row">
              {security('SMTP security', form.smtpSecurity, set('smtpSecurity'))}
              <TextField label="SMTP port" inputMode="numeric" placeholder={form.smtpSecurity === 'ssl' ? '465' : '587'} value={form.smtpPort} onChange={on('smtpPort')} error={fieldError('smtpPort')} />
            </div>
          </>
        )}
        {error && error.field === null && (
          <p className="signin-status bad" role="alert">
            {error.text}
          </p>
        )}
      </form>
    </Sheet>
  )
}

function AccountRow({ account, onNotice }: { readonly account: AccountJson; readonly onNotice: (notice: string | null) => void }) {
  const [name, setName] = useState(account.name ?? '')
  const [error, setError] = useState<string | null>(null)
  const [asking, setAsking] = useState(false)
  const [leaving, setLeaving] = useState(false)
  // A signed-out account signs in again the same way as a new one: Google's page, or the IMAP sheet with a new password.
  const again = useSignIn()
  const imap = account.provider === 'imap'
  const [reentering, setReentering] = useState(false)
  const kind = providerName(account)
  const problem = signInProblem(account)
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
          help={
            imap
              ? `Who your mail from ${account.email} will say it’s from. Left empty, your address alone.`
              : `Who your mail from ${account.email} says it’s from. Left empty, it’s Gmail’s name for you, or your address alone.`
          }
          error={error ?? undefined}
          onChange={e => setName(e.target.value)}
          onBlur={() => void save()}
          onKeyDown={e => e.key === 'Enter' && void save()}
        />
        {imap && (
          <p className="desk-text-small desk-text-muted">
            {kind}. Mail reads this account&rsquo;s mail for now; changing it and sending from it come in the next update.
          </p>
        )}
        {problem && <p className="signin-status bad">{problem}</p>}
        <SignInStatus phase={again.phase} onCancel={again.cancel} />
        <div className="account-actions">
          {problem && (
            <Button onClick={() => (imap ? setReentering(true) : void again.start())} disabled={again.phase.k === 'waiting'}>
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
        message={
          imap
            ? `Its mail on this computer is removed, and Mail forgets its password. The mail stays in ${kind}, and comes back if you add the account again.`
            : 'Its mail on this computer is removed, and Mail’s access to the account ends. The mail stays in Gmail, and comes back if you sign in again.'
        }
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
      {reentering && <ImapSheet service={account.service ?? 'other'} again={account} onDone={() => setReentering(false)} />}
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
          <OtherAccountChoice
            onGoogle={accounts.canSignIn ? () => void start() : null}
            label={phase.k === 'waiting' ? 'Waiting for Google…' : 'Add account…'}
            disabled={phase.k === 'waiting'}
          />
        </div>
        <SignInStatus phase={phase} onCancel={cancel} />
        <p className="desk-text-small desk-text-muted">Gmail, Zoho Mail, iCloud Mail and other IMAP accounts. Microsoft accounts come later.</p>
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
