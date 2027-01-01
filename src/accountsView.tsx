/*
 * Accounts as people see them: the first-run screen that signs in (HIG §8: one question, then hand over), and
 * Settings › Accounts, the one home for your name (one for every account, or a different one on an account), signing
 * out, and adding another.
 */
import { useEffect, useId, useRef, useState } from 'react'
import type { ClipboardEvent } from 'react'
import { flushSync } from 'react-dom'
import { ActionSheet, Alert, Button, PopUpButton, Section, SegmentedControl, Sheet, TextField, Toggle } from '@liberation-data/desk/react'
import { notAddressWords, readField } from './addresses'
import { drafts } from './drafts'
import type { Draft } from './drafts'
import { FirstRunPicture } from './firstRunPicture'
import { useKeptField } from './keptField'
import { sendFiles } from './sendFiles'
import { KeyringNotice, LeftInKeyring } from './keyringView'
import {
  addGnomeAccount,
  addImapAccount,
  accountName,
  accountShown,
  appPasswordPage,
  cancelContacts,
  COMPUTER_CONTACTS_HELP,
  contactsHelp,
  contactsPlace,
  contactsProblem,
  copiesLost,
  copiesNotInSent,
  draftsLost,
  draftsNotCopied,
  emptyImapForm,
  gnomeAccounts,
  IMAP_SERVICES,
  nameChange,
  pastedAppPassword,
  refreshAccounts,
  providerName,
  renameAccount,
  setAliases,
  sentAs,
  signIn,
  signInAgainForm,
  serversLost,
  signInProblem,
  signedOut,
  signOut,
  suggestContacts,
  useAccounts,
  useComputerContacts,
  usePreferences,
  wholeAddress,
  ZOHO_REGIONS,
} from './accounts'
import type { AccountJson, GnomeAccountJson, ImapField, ImapForm, ImapService, Preferences, Security } from './accounts'

/**
 * Signing in, as one button: waiting on the browser, and what went wrong. Shared by first run and Add account, and,
 * with an account's id, by its contacts' switch: Google is asked to let Mail read them too. With [microsoft], it is
 * Microsoft's sign-in, for a new account or ([microsoft].again) one Mail has.
 */
function useSignIn(contacts?: string, microsoft?: { readonly again?: string }) {
  const [phase, setPhase] = useState<{ k: 'idle' } | { k: 'waiting' } | { k: 'allowed' } | { k: 'failed'; error: string }>({ k: 'idle' })
  // Each attempt's own flag: Cancel stops the one waiting, and a later attempt isn't stopped by an earlier Cancel.
  const attempt = useRef<{ cancelled: boolean } | null>(null)
  // The last Cancel, on its way to the service: it ends whatever asks then, so the next asking waits for it.
  const ending = useRef<Promise<void> | null>(null)
  // What started it: Cancel goes as it is pressed, and the keyboard goes back there, not to the top of the page.
  const opener = useRef<Element | null>(null)
  const start = async (email?: string) => {
    opener.current = document.activeElement
    const mine = { cancelled: false }
    if (attempt.current) attempt.current.cancelled = true
    attempt.current = mine
    setPhase({ k: 'waiting' })
    await ending.current
    if (mine.cancelled) return
    const done = await signIn(fetch, undefined, () => mine.cancelled, contacts, microsoft, email)
    if (attempt.current !== mine) return
    setPhase(done.error ? { k: 'failed', error: done.error } : contacts && !done.cancelled ? { k: 'allowed' } : { k: 'idle' })
  }
  const cancel = () => {
    if (attempt.current) attempt.current.cancelled = true
    attempt.current = null
    // At once: what started it may be disabled until then, and couldn't take the focus.
    flushSync(() => setPhase({ k: 'idle' }))
    if (phase.k === 'waiting' && opener.current instanceof HTMLElement) opener.current.focus()
    // Ended in the service too: a yes in the browser after that must not turn them on.
    if (contacts && phase.k === 'waiting') ending.current = cancelContacts(contacts)
  }
  return { phase, start, cancel }
}

function SignInStatus({ phase, onCancel, waiting = 'Finish signing in in your browser. Mail is waiting for Google.' }: { readonly phase: ReturnType<typeof useSignIn>['phase']; readonly onCancel: () => void; readonly waiting?: string }) {
  if (phase.k === 'waiting')
    return (
      <div className="signin-waiting">
        <p className="signin-status" role="status">{waiting}</p>
        <Button size="small" onClick={onCancel}>Cancel</Button>
      </div>
    )
  if (phase.k === 'allowed') return <p className="signin-status" role="status">Google gave its permission. Mail is reading these contacts now.</p>
  if (phase.k === 'failed') return <p className="signin-status bad" role="alert">{phase.error}</p>
  return null
}

/** Said while Microsoft's page is open in the browser. */
const WAITING_FOR_MICROSOFT = 'Finish signing in in your browser. Mail is waiting for Microsoft.'

/** First run, with no account: what Mail is, and one thing to do. */
export function Welcome() {
  const accounts = useAccounts()
  const { phase, start, cancel } = useSignIn()
  const microsoft = useSignIn(undefined, {})
  const cannot = accounts && !accounts.canSignIn
  return (
    <div className="welcome">
      <FirstRunPicture title="Welcome to Liberation Mail" />
      <div className="welcome-body">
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
        <SignInStatus phase={microsoft.phase} onCancel={microsoft.cancel} waiting={WAITING_FOR_MICROSOFT} />
        <OtherAccountChoice
          onGoogle={null}
          onMicrosoft={accounts?.canSignInMicrosoft ? () => void microsoft.start() : null}
          label={accounts?.canSignInMicrosoft ? 'Use Outlook, Zoho Mail, iCloud Mail or another server…' : 'Use Zoho Mail, iCloud Mail or another server…'}
          disabled={microsoft.phase.k === 'waiting'}
        />
      </div>
    </div>
  )
}

/**
 * Add account: Google, Microsoft, or an IMAP account (Zoho Mail, iCloud Mail, another server), chosen in an action
 * sheet beside the button (HIG §7: one thing done several ways), then the IMAP sheet. [onGoogle] or [onMicrosoft]
 * null leaves that one out: Mail has no client to sign in to it with.
 */
function OtherAccountChoice({
  onGoogle,
  onMicrosoft = null,
  label,
  disabled = false,
}: {
  readonly onGoogle: (() => void) | null
  readonly onMicrosoft?: (() => void) | null
  readonly label: string
  readonly disabled?: boolean
}) {
  const anchor = useRef<HTMLButtonElement>(null)
  const [choosing, setChoosing] = useState(false)
  const [adding, setAdding] = useState<ImapService | null>(null)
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
        actions={[
          ...(onGoogle ? [{ label: 'Google', onSelect: onGoogle }] : []),
          ...(onMicrosoft ? [{ label: 'Outlook.com or Microsoft 365', onSelect: onMicrosoft }] : []),
          ...imapChoices(setAdding),
        ]}
      />
      {adding && <ImapSheet service={adding} onDone={() => setAdding(null)} />}
    </>
  )
}

/** Whose servers an IMAP account's mail is on, to choose from. */
const imapChoices = (choose: (service: ImapService) => void) =>
  (['zoho', 'icloud', 'other'] as const).map(service => ({ label: service === 'other' ? 'Another IMAP server' : IMAP_SERVICES[service].name, onSelect: () => choose(service) }))

/**
 * Adding an IMAP account: the address and app password, Zoho's data centre, or another server's names. Add signs in
 * once to check them; what went wrong is said beside its field, or under the fields. With [again], signing in to an
 * account Mail has, its address and service filled in: the new password replaces the one kept.
 */
export function ImapSheet({ service, again, onDone }: { readonly service: ImapService; readonly again?: AccountJson; readonly onDone: () => void }) {
  const email = again?.email ?? ''
  const accounts = useAccounts()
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
  const helpId = useId()
  const page = appPasswordPage(service, form.region)
  const submit = async (sent: ImapForm = form) => {
    if (busy) return
    setBusy(true)
    const done = await addImapAccount(sent)
    setBusy(false)
    if (done.error) setError({ field: done.field ?? null, text: done.error })
    else onDone()
  }
  // A password pasted in the provider's own form, tidied, signs in at once once the address is whole, as Add account
  // would; anything else pasted is left as it is. Only the paste's own text is read, never the clipboard otherwise.
  const paste = (e: ClipboardEvent<HTMLInputElement>) => {
    const password = pastedAppPassword(service, e.clipboardData.getData('text/plain'))
    if (password === null) return
    // Taken while signing in too, so the browser doesn't add it to the password being tried.
    e.preventDefault()
    if (busy) return
    set('password')(password)
    if (wholeAddress(form.email)) void submit({ ...form, password })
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
      title={again ? `Sign in to ${accountShown(again, accounts?.accounts)} again` : info.title}
      description={service === 'other' ? 'Mail reads, changes and sends this account’s mail.' : 'Mail reads, changes and sends this account’s mail, and reads its contacts to suggest who to write to, find people in search and show your names for them.'}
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
        {/* Before the password: the button opens the chosen data centre's page, and a pasted password signs in there. */}
        {service === 'zoho' && (
          <PopUpButton
            label="Data centre"
            value={form.region}
            onChange={set('region')}
            options={ZOHO_REGIONS}
          />
        )}
        <TextField
          label={service === 'other' ? 'Password' : 'App password'}
          type="password"
          autoComplete="off"
          value={form.password}
          onChange={on('password')}
          onPaste={paste}
          error={fieldError('password')}
          autoFocus={Boolean(email)}
          // Desk's own description of the field (its error) gives way to ours only while there is no error.
          {...(fieldError('password') ? {} : { 'aria-describedby': helpId })}
        />
        {/* How to make one, in the provider's own words: few people know app passwords exist. */}
        <div className="app-password-help" id={helpId}>
          {info.steps.length > 0 && (
            <ol className="desk-help">
              {info.steps.map(step => (
                <li key={step}>{step}</li>
              ))}
            </ol>
          )}
          {info.notes.map(note => (
            <p key={note} className="desk-help">{note}</p>
          ))}
          {page && info.open && (
            <div>
              <Button size="small" onClick={() => window.open(page, '_blank', 'noopener,noreferrer')}>{info.open}</Button>
            </div>
          )}
        </div>
        {service === 'other' && (
          <>
            <TextField label="IMAP server" placeholder="imap.example.com" spellCheck={false} value={form.imapHost} onChange={on('imapHost')} error={fieldError('imapHost')} />
            <div className="imap-form-row">
              {security('IMAP security', form.imapSecurity, set('imapSecurity'))}
              <TextField label="IMAP port" inputMode="numeric" placeholder={form.imapSecurity === 'ssl' ? '993' : '143'} value={form.imapPort} onChange={on('imapPort')} error={fieldError('imapPort')} />
            </div>
            <TextField label="Username" spellCheck={false} value={form.username} onChange={on('username')} help="Left empty, your email address." />
            <TextField label="SMTP server" placeholder="smtp.example.com" spellCheck={false} value={form.smtpHost} onChange={on('smtpHost')} help="Needed to send from this account." error={fieldError('smtpHost')} />
            <div className="imap-form-row">
              {security('SMTP security', form.smtpSecurity, set('smtpSecurity'))}
              <TextField label="SMTP port" inputMode="numeric" placeholder={form.smtpSecurity === 'ssl' ? '465' : '587'} value={form.smtpPort} onChange={on('smtpPort')} error={fieldError('smtpPort')} />
            </div>
          </>
        )}
        {/* A paste signs in with focus still in the field, so a screen reader hears it start, and a refusal said beside a field. */}
        <span className="visually-hidden" role="status">
          {busy ? 'Signing in…' : error && error.field !== null ? error.text : ''}
        </span>
        {error && error.field === null && (
          <p className="signin-status bad" role="alert">
            {error.text}
          </p>
        )}
      </form>
    </Sheet>
  )
}

const WHOLE_ADDRESSES = 'Type whole addresses, with commas between.'

/**
 * An IMAP account's other addresses (#275), which its server can't say: typed as in To, and saved as the field is left
 * ([useKeptField]). One that isn't an address is said, and nothing is saved until it is put right.
 */
function OtherAddresses({ account }: { readonly account: AccountJson }) {
  const kept = (account.aliases ?? []).join(', ')
  const [typed, setTyped] = useState(kept)
  /** The field as last saved, or as the service gave it: anything else in it was typed since. */
  const saved = useRef(kept)
  // As the service keeps them, once it has: lower case, each once, the account's own left out. Never over what was typed on meanwhile.
  useEffect(() => {
    const before = saved.current
    saved.current = kept
    setTyped(now => (now === before ? kept : now))
  }, [kept])
  const { error, field, typed: changed } = useKeptField(again => {
    const { emails, bad } = readField(typed)
    if (bad.length) return notAddressWords(bad, WHOLE_ADDRESSES, WHOLE_ADDRESSES)
    if (!again && emails.map(e => e.toLowerCase()).filter(e => e !== account.email.toLowerCase()).join(', ') === kept) {
      saved.current = kept
      setTyped(kept)
      return null
    }
    saved.current = typed
    return setAliases(account.id, emails)
  }, `The other addresses for ${account.email} weren’t saved.`, () => signedOut(account.id))
  return (
    <>
      <TextField
        label="Other addresses"
        spellCheck={false}
        value={typed}
        placeholder="name@example.com"
        help={`Addresses whose mail also comes to ${account.email}, with commas between. Mail treats them as yours: Reply all leaves them out, and From offers them.`}
        error={error ?? undefined}
        onChange={e => {
          changed()
          setTyped(e.target.value)
        }}
        {...field}
      />
      {/* Said as focus leaves the field, or stays in it: a screen reader hears that nothing was saved, and why. */}
      <span className="visually-hidden" role="status">{error}</span>
    </>
  )
}

function AccountRow({ account, oneName, onNotice }: { readonly account: AccountJson; readonly oneName: string | null; readonly onNotice: (notice: string | null, refused?: boolean) => void }) {
  // Its address, and whose it is where another has the same: in what is said away from its section, whose first line says it.
  const shownAs = accountShown(account, useAccounts()?.accounts)
  // On: this account sends as a name of its own, over the one name. Kept here too, so turning it on with nothing to
  // prefill (no one name yet) shows the field until a name is typed.
  const [own, setOwn] = useState(account.name != null)
  const [name, setName] = useState(account.name ?? '')
  const { error, setError, field, typed, keep } = useKeptField(again => {
    const change = nameChange(account.name, name, again)
    return change === null ? null : renameAccount(account.id, change)
  }, `The name for ${shownAs} wasn’t saved.`, () => signedOut(account.id))
  const [asking, setAsking] = useState(false)
  /** What signing out would lose of its drafts and its Sent, in words, once looked at; `looking` until then. */
  const [lost, setLost] = useState('')
  const [looking, setLooking] = useState(false)
  const askToLeave = async () => {
    if (looking) return
    setLooking(true)
    // What is being written goes to the service first, then on to the account's own Drafts.
    const its = (d: Draft) => d.account?.toLowerCase() === accountName(account).toLowerCase()
    // One too large to keep (#445) is known not to be there: counted, not taken for one not known.
    const saveAll = async () => {
      const failed = (await drafts.flushAll()).filter(id => !drafts.tooLarge(id)).map(id => drafts.get(id))
      return failed.some(d => !d || its(d)) || drafts.unread.some(its) ? null : drafts.items.filter(its).map(d => `${d.id} ${d.rev}`).sort().join()
    }
    // A file on its way is given a moment, as when Mail quits: its draft isn't copied without it, so it would count as lost (#450).
    if (sendFiles.coming) await sendFiles.settled(1500)
    const tooLarge = () => drafts.tooLargeIds.filter(id => drafts.get(id)?.account?.toLowerCase() === accountName(account).toLowerCase())
    // Only an IMAP account's copies in Sent are Mail's to make.
    const [left, unsent] = await Promise.all([draftsNotCopied(account.id, saveAll, tooLarge), account.provider === 'imap' ? copiesNotInSent(account.id) : { notInSent: 0, sending: 0 }])
    setLost(draftsLost(left) + copiesLost(unsent))
    setLooking(false)
    setAsking(true)
  }
  const [leaving, setLeaving] = useState(false)
  // Off once the row is gone: the account left out of the list on its way out (#252), a sign-out failing after says so on the page.
  const shown = useRef(true)
  useEffect(() => {
    shown.current = true
    return () => void (shown.current = false)
  }, [])
  // A signed-out account signs in again the same way as a new one: Google's or Microsoft's page, or the IMAP sheet with a new password.
  const ms = account.provider === 'microsoft'
  const again = useSignIn(undefined, ms ? { again: account.email } : undefined)
  const waitingFor = ms ? 'Microsoft' : 'Google'
  const imap = account.provider === 'imap'
  const [reentering, setReentering] = useState<ImapService | null>(null)
  // Whose servers it is on is asked first when Mail no longer knows.
  const againAnchor = useRef<HTMLButtonElement>(null)
  const [choosing, setChoosing] = useState(false)
  const reenter = () => (serversLost(account) ? setChoosing(true) : setReentering(account.service ?? 'other'))
  const kind = providerName(account)
  const problem = signInProblem(account)
  // As pressed, until the service has answered.
  const [suggest, setSuggest] = useState<boolean | null>(null)
  const [suggestError, setSuggestError] = useState<string | null>(null)
  const contacts = contactsProblem(account)
  // Google's contacts take a permission of their own, given in the browser: the switch is off until then, and pressed again it asks again.
  const permission = useSignIn(account.id)
  const switchContacts = async (on: boolean) => {
    if (on && account.contacts?.ask) {
      setSuggestError(null)
      return permission.start()
    }
    permission.cancel()
    setSuggest(on)
    setSuggestError(await suggestContacts(account.id, on))
    setSuggest(null)
  }
  const switchOwn = (on: boolean) => {
    setOwn(on)
    setError(null)
    // On: the one name to start from, kept at once so it stays this account's; off: its own name cleared.
    const start = on ? (oneName ?? '') : ''
    setName(start)
    keep(again => (again || (account.name ?? '') !== start ? renameAccount(account.id, start) : null))
  }
  return (
    <Section title={account.email} className="account">
      <div className="settings-rows">
        <p className="desk-text-small desk-text-muted account-kind">
          {kind}
        </p>
        <Toggle
          checked={own}
          onChange={(on: boolean) => switchOwn(on)}
          label="Use a different name for this account"
          description={own ? undefined : sentAs(account, oneName)}
        />
        {own && (
          <TextField
            label="Name for this account"
            value={name}
            help={`Who your mail from ${shownAs} says it’s from.`}
            error={error ?? undefined}
            onChange={e => {
              typed()
              setName(e.target.value)
            }}
            {...field}
          />
        )}
        {!own && error && <p className="signin-status bad" role="alert">{error}</p>}
        {imap && account.aliases && <OtherAddresses account={account} />}
        {account.contacts && (
          <Toggle
            checked={suggest ?? account.contacts.on}
            onChange={(on: boolean) => void switchContacts(on)}
            label="Suggest people from this account’s contacts"
            description={contactsHelp(account)}
          />
        )}
        {suggestError && <p className="signin-status bad" role="alert">{suggestError}</p>}
        {/* Allowed and read are two things: what keeps them from being read is said alone. */}
        <SignInStatus phase={contacts && permission.phase.k === 'allowed' ? { k: 'idle' } : permission.phase} onCancel={permission.cancel} waiting="Allow it in your browser, and tick both boxes there: its mail and its contacts. Mail is waiting for Google." />
        {contacts && permission.phase.k !== 'waiting' && permission.phase.k !== 'failed' && <p className={imap && account.contacts?.problem === 'refused' ? 'signin-status bad' : 'signin-status'}>{contacts}</p>}
        {problem && <p className="signin-status bad">{problem}</p>}
        <SignInStatus phase={again.phase} onCancel={again.cancel} waiting={ms ? WAITING_FOR_MICROSOFT : undefined} />
        <div className="account-actions">
          {!account.gnome && (problem || (imap && contacts && account.contacts?.problem === 'refused')) && (
            <Button ref={againAnchor} onClick={() => (imap ? reenter() : void again.start())} disabled={again.phase.k === 'waiting'}>
              {again.phase.k === 'waiting' ? `Waiting for ${waitingFor}…` : 'Sign in again…'}
            </Button>
          )}
          {/* Plain, not destructive: the mail stays at the provider. The Alert keeps Return on Cancel. */}
          <Button disabled={leaving} onClick={() => void askToLeave()}>
            {leaving ? 'Signing out…' : looking ? (account.provider === 'imap' ? 'Checking drafts and Sent…' : 'Checking drafts…') : 'Sign out…'}
          </Button>
        </div>
      </div>
      <Alert
        open={asking}
        title={`Sign out of ${shownAs}?`}
        message={lost + (
          ms
            ? `The account’s mail on this computer is removed, and Mail forgets its sign-in. The mail stays in ${kind}, and comes back if you sign in again.`
            : account.gnome
            ? `The account’s mail${account.contacts ? ' and contacts' : ''} on this computer ${account.contacts ? 'are' : 'is'} removed. The account stays in GNOME’s Settings, and you can add it to Mail again.`
            : imap
            ? account.contacts
              ? `The account’s mail and contacts on this computer are removed, and Mail forgets its password. They stay in ${contactsPlace(account)}, and come back if you add the account again.`
              : `The account’s mail on this computer is removed, and Mail forgets its password. The mail stays in ${kind}, and comes back if you add the account again.`
            : account.contacts?.on
              ? 'The account’s mail and contacts on this computer are removed, and Mail’s access to the account ends. They stay at Google. The mail comes back if you sign in again; its contacts have to be turned on again.'
              : 'The account’s mail on this computer is removed, and Mail’s access to the account ends. The mail stays in Gmail, and comes back if you sign in again.'
        )}
        confirmLabel="Sign out"
        destructive
        onCancel={() => setAsking(false)}
        onConfirm={async () => {
          setAsking(false)
          setLeaving(true)
          const { error: failed, notice } = await signOut(account.id)
          setLeaving(false)
          if (failed && shown.current) setError(failed)
          // Each sign-out replaces the last one's notice, so a fixed one doesn't linger.
          if (failed && !shown.current) onNotice(`Mail couldn’t sign out of ${shownAs}. Try again.`, true)
          else onNotice(notice)
        }}
      />
      <ActionSheet open={choosing} anchor={againAnchor} title={`Sign in to ${shownAs} again`} onDismiss={() => setChoosing(false)} actions={imapChoices(setReentering)} />
      {reentering && <ImapSheet service={reentering} again={{ ...account, service: reentering }} onDone={() => setReentering(null)} />}
    </Section>
  )
}

/**
 * The accounts in GNOME's Settings (#308), each to add with one press, or in Mail already. An IMAP account's password
 * stays with GNOME; a Google account is signed in to in the browser ([onGoogle]), as GNOME's sign-in can't be used for
 * Mail's Gmail; null: Mail has no Google sign-in, and those are left out. Nothing at all where GNOME has none.
 */
function GnomeAccounts({ mine, onGoogle, busy }: { readonly mine: readonly AccountJson[]; readonly onGoogle: ((email: string) => void) | null; readonly busy: boolean }) {
  const [all, setAll] = useState<readonly GnomeAccountJson[]>([])
  const [adding, setAdding] = useState<string | null>(null)
  const [error, setError] = useState<{ readonly id: string; readonly text: string } | null>(null)
  // Asked again as Mail's own change, and as the window is come back to: from GNOME's Settings, perhaps.
  const ids = mine.map(a => `${a.id} ${a.state}`).join()
  const has = mine.some(a => a.gnome)
  useEffect(() => {
    let gone = false
    const ask = () => void gnomeAccounts().then(now => !gone && setAll(now))
    ask()
    const back = () => {
      ask()
      // One Mail has may have been switched off or on there: its own row says so.
      if (has) void refreshAccounts()
    }
    window.addEventListener('focus', back)
    return () => {
      gone = true
      window.removeEventListener('focus', back)
    }
  }, [ids, has])
  const shown = all.filter(a => a.kind === 'imap' || a.inMail || onGoogle)
  if (!shown.length) return null
  const add = async (a: GnomeAccountJson) => {
    setError(null)
    if (a.kind === 'google') return onGoogle?.(a.email)
    setAdding(a.id)
    const failed = await addGnomeAccount(a.id)
    setAdding(null)
    if (failed) setError({ id: a.id, text: failed })
  }
  return (
    <Section title="From GNOME’s Settings" className="account gnome-accounts">
      <ul>
        {shown.map(a => (
          <li key={a.id}>
            <div className="gnome-account">
              <div>
                <span>{a.email}</span>
                <span className="desk-text-small desk-text-muted">{a.service}</span>
              </div>
              {a.inMail ? (
                <span className="desk-text-small desk-text-muted">Already in Mail</span>
              ) : (
                <Button size="small" aria-label={adding === a.id ? undefined : `Add ${a.email}`} disabled={busy || adding !== null} onClick={() => void add(a)}>
                  {adding === a.id ? 'Adding…' : a.kind === 'google' ? 'Add…' : 'Add'}
                </Button>
              )}
            </div>
            {error?.id === a.id && <p className="signin-status bad" role="alert">{error.text}</p>}
          </li>
        ))}
      </ul>
      {onGoogle && shown.some(a => a.kind === 'google' && !a.inMail) && <p className="desk-text-small desk-text-muted">To add a Google account, sign in to it in your browser. Mail can’t use GNOME’s sign-in for Gmail.</p>}
    </Section>
  )
}

/** Settings › Accounts with real mail: each account, and Add account. */
export function ServiceAccountsSettings() {
  const accounts = useAccounts()
  const preferences = usePreferences()
  const { phase, start, cancel } = useSignIn()
  const microsoft = useSignIn(undefined, {})
  // Said after a sign-out, which outlives the account's own row.
  const [said, setSaid] = useState<{ readonly text: string; readonly refused: boolean } | null>(null)
  const setNotice = (text: string | null, refused = false) => setSaid(text ? { text, refused } : null)
  if (!accounts) return <p className="desk-text-muted">Asking the Mail service…</p>
  const oneName = preferences[0]?.name ?? null
  return (
    <div className="accounts-list">
      {said && <p className={said.refused ? 'signin-status bad' : 'signin-status'} role={said.refused ? 'alert' : 'status'}>{said.text}</p>}
      <KeyringNotice className="keyring-settings" />
      <LeftInKeyring />
      {accounts.accounts.length > 0 && <OneNameSetting preferences={preferences} />}
      {accounts.accounts.map(a => (
        <AccountRow key={a.id} account={a} oneName={oneName} onNotice={setNotice} />
      ))}
      <GnomeAccounts mine={accounts.accounts} onGoogle={accounts.canSignIn ? email => void start(email) : null} busy={phase.k === 'waiting' || microsoft.phase.k === 'waiting'} />
      <div className="account-add">
        <div>
          <OtherAccountChoice
            onGoogle={accounts.canSignIn ? () => void start() : null}
            onMicrosoft={accounts.canSignInMicrosoft ? () => void microsoft.start() : null}
            label={phase.k === 'waiting' ? 'Waiting for Google…' : microsoft.phase.k === 'waiting' ? 'Waiting for Microsoft…' : 'Add account…'}
            disabled={phase.k === 'waiting' || microsoft.phase.k === 'waiting'}
          />
        </div>
        <SignInStatus phase={phase} onCancel={cancel} />
        <SignInStatus phase={microsoft.phase} onCancel={microsoft.cancel} waiting={WAITING_FOR_MICROSOFT} />
        <p className="desk-text-small desk-text-muted">
          {accounts.canSignInMicrosoft
            ? 'Gmail, Outlook.com, Microsoft 365, Zoho Mail, iCloud Mail and other IMAP accounts.'
            : 'Gmail, Zoho Mail, iCloud Mail and other IMAP accounts. Microsoft accounts can’t be added yet.'}
        </p>
      </div>
      <div className="settings-rows accounts-every">
        {accounts.accounts.length > 0 && <ComputerContactsSetting />}
        {accounts.accounts.length > 1 && <OwnRepliesSetting preferences={preferences} />}
      </div>
    </div>
  )
}

/** The service's settings and their setter, asked for once for the page (usePreferences). */
type PreferencesState = ReturnType<typeof usePreferences>

/** Your name: who your mail says it's from, on every account without a different one of its own. */
function OneNameSetting({ preferences: [prefs, save] }: { readonly preferences: PreferencesState }) {
  // Shown once the service has answered, so the field starts from the name kept.
  return prefs ? <OneNameField prefs={prefs} save={save} /> : null
}

function OneNameField({ prefs, save }: { readonly prefs: Preferences; readonly save: PreferencesState[1] }) {
  // Until something is typed it is the name kept, which may yet change: the last save refused, or an answer still to come.
  const [own, setOwn] = useState<string | null>(null)
  const name = own ?? prefs.name ?? ''
  const { error, field, typed } = useKeptField(again => {
    const change = nameChange(prefs.name, name, again)
    return change === null ? null : save({ name: change || null })
  }, 'Your name wasn’t saved.')
  return (
    <div className="desk-fields">
      <TextField
        label="Your name"
        value={name}
        help="Who your mail says it’s from, on every account. Left empty, each service’s own name for you, or the address alone."
        error={error ?? undefined}
        onChange={e => {
          typed()
          setOwn(e.target.value)
        }}
        {...field}
      />
    </div>
  )
}

/** People from this computer's own address books, suggested for every account; nothing where it has none. */
export function ComputerContactsSetting() {
  const [contacts, turn] = useComputerContacts()
  const [error, setError] = useState<string | null>(null)
  if (!contacts) return null
  return (
    <div>
      <Toggle
        checked={contacts.on}
        onChange={(on: boolean) => void turn(on).then(setError)}
        label="Suggest people from this computer’s contacts"
        description={COMPUTER_CONTACTS_HELP}
      />
      {contacts.on && contacts.failing && <p className="signin-status">Mail can’t read all of this computer’s contacts at the moment and will try again later. People it read before are still suggested.</p>}
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </div>
  )
}

/** Mark my own replies from my other accounts as read: the service does it as mail arrives. */
function OwnRepliesSetting({ preferences: [prefs, save] }: { readonly preferences: PreferencesState }) {
  const [error, setError] = useState<string | null>(null)
  if (!prefs) return null
  return (
    <div>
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
