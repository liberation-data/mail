/*
 * New versions as people see them: a notice at the foot of the mailboxes, until it is put away, and Settings › Updates,
 * where everything about them is.
 */
import { useState } from 'react'
import { Button, CodeBlock, openSettings, Popover, Spinner, Toggle } from '@liberation-data/desk/react'
import type { Desk } from '@liberation-data/desk'
import { Icon } from './icons'
import { nativeUpdates, useUpdates } from './updates'
import type { Update, UpdatesState } from './updates'

const platform = (): unknown => (globalThis as { mailNative?: { platform?: unknown } }).mailNative?.platform

function Link({ href, children }: { readonly href: string; readonly children: string }) {
  return (
    <a href={href} target="_blank" rel="noreferrer">
      {children}
    </a>
  )
}

/** How to get a version, where there is more to it than a restart. */
function HowTo({ update }: { readonly update: Update }) {
  if (update.how === 'command' && update.command) {
    return (
      <>
        <p>Copy this, quit Mail, then run it in a terminal:</p>
        <CodeBlock label="Update command" language="shell" code={update.command} />
        <p className="desk-text-small desk-text-muted">
          <Link href={update.page}>What’s new</Link>
        </p>
      </>
    )
  }
  return (
    <p>
      <Link href={update.download}>{`Download ${update.version}`}</Link>
      {update.download !== update.page && (
        <>
          {' · '}
          <Link href={update.page}>What’s new</Link>
        </>
      )}
    </p>
  )
}

function Restart({ update }: { readonly update: Update }) {
  const going = update.stage === 'restarting'
  return (
    <Button size="small" disabled={going} onClick={() => nativeUpdates()?.restart()}>
      {going ? 'Restarting…' : 'Restart to update'}
    </Button>
  )
}

const STUCK = 'Mail couldn’t install it.'

/** A restart to update that opened this version again (#715). */
const notUpdatedText = (version: string): string => `Mail couldn’t update to ${version}. Download it from the release page.`
const openPage = (page: string): void => void window.open(page, '_blank', 'noopener,noreferrer')

/** In place of the usual notice, once: the update didn't happen, and where to get it. */
function NotUpdated({ version, page }: { readonly version: string; readonly page: string }) {
  return (
    <aside className="update-notice" aria-label="Update failed">
      <div className="update-notice-words">
        <p role="status">{notUpdatedText(version)}</p>
        <button type="button" className="update-notice-close" aria-label="Put away" title="Put away" onClick={() => nativeUpdates()?.putAway()}>
          <Icon name="close" size={14} />
        </button>
      </div>
      <Button size="small" onClick={() => openPage(page)}>
        Download
      </Button>
    </aside>
  )
}

/** At the foot of the mailboxes: a new version can be had. */
export function UpdateNotice() {
  const state = useUpdates()
  const [open, setOpen] = useState(false)
  const update = state?.update
  if (state?.notUpdated) return <NotUpdated {...state.notUpdated} />
  if (!state?.announce || !update) return null
  const restarts = update.how === 'restart'
  return (
    <aside className="update-notice" aria-label="New version">
      <div className="update-notice-words">
        <p role="status">{restarts ? `Version ${update.version} is ready` : `Version ${update.version} is available`}</p>
        <button type="button" className="update-notice-close" aria-label="Put away" title="Put away" disabled={update.stage === 'restarting'} onClick={() => nativeUpdates()?.putAway()}>
          <Icon name="close" size={14} />
        </button>
      </div>
      {restarts ? (
        update.stage === 'stuck' ? (
          <p className="desk-text-small">
            {STUCK} <Link href={update.download}>Download it instead</Link>
          </p>
        ) : (
          <Restart update={update} />
        )
      ) : (
        <Popover open={open} onOpenChange={setOpen} placement="above" label={`Get version ${update.version}`} trigger={props => <Button size="small" {...props}>Update…</Button>}>
          <div className="update-how">
            <HowTo update={update} />
          </div>
        </Popover>
      )}
    </aside>
  )
}

/** What is known, said first: the sentence, and what to do about it. */
function Status({ state }: { readonly state: UpdatesState }) {
  const { update, notUpdated } = state
  const failed = (state.error || notUpdated) && (
    <>
      {notUpdated && (
        <p className="signin-status bad" role="alert">
          {`Mail couldn’t update to ${notUpdated.version}. `}
          <Link href={notUpdated.page}>Download it from the release page.</Link>
        </p>
      )}
      {state.error && <p className="signin-status bad" role="alert">Mail couldn’t reach GitHub to ask. Check that you’re online, then try again.</p>}
    </>
  )
  if (!update) {
    if (state.error) return failed
    return (
      <>
        {failed}
        <p role="status">
          {state.checkedAt === null
            ? `This is version ${state.version}.`
            : `Version ${state.version} is the latest. Checked ${new Date(state.checkedAt).toLocaleString([], { weekday: 'long', hour: 'numeric', minute: '2-digit' })}.`}
        </p>
      </>
    )
  }
  if (update.how !== 'restart') {
    return (
      <div className="update-how">
        {failed}
        <p role="status">{`Version ${update.version} is available. You have ${state.version}.`}</p>
        <HowTo update={update} />
      </div>
    )
  }
  const { stage } = update
  return (
    <div className="update-how">
      {failed}
      <p role={stage === 'downloading' ? undefined : 'status'}>
        {stage === 'downloading'
          ? `Downloading version ${update.version}… ${update.percent ?? 0}%`
          : stage === 'failed'
            ? `Version ${update.version} is available, but Mail couldn’t download it. Check again to try once more.`
            : stage === 'stuck'
              ? `Version ${update.version} is downloaded, but ${STUCK}`
              : `Version ${update.version} is ready. You have ${state.version}.`}
      </p>
      {(stage === 'ready' || stage === 'restarting') && (
        <div className="update-row">
          <Restart update={update} />
        </div>
      )}
      <p>
        {(stage === 'failed' || stage === 'stuck') && (
          <>
            <Link href={update.download}>Download it yourself</Link>
            {' · '}
          </>
        )}
        <Link href={update.page}>What’s new</Link>
      </p>
    </div>
  )
}

/** Settings › Updates › Check for new versions every day; nothing where the app can't look for any. */
export function AutomaticUpdates() {
  const state = useUpdates()
  if (!state) return null
  const restarts = platform() === 'darwin' || platform() === 'win32'
  return (
    <Toggle
      checked={state.automatic}
      onChange={on => nativeUpdates()?.setAutomatic(on)}
      label="Check for new versions every day"
      description={`Mail asks GitHub for the latest version, and sends nothing about you or your mail. ${
        restarts ? 'A new version is downloaded, then installed when you choose Restart to update.' : 'Nothing is downloaded or installed: Mail tells you how to update.'
      }`}
    />
  )
}

/** Settings › Updates. */
export function UpdatesSettings() {
  const state = useUpdates()
  if (!state) return null
  return (
    <div className="settings-rows">
      <Status state={state} />
      <div className="update-row">
        <Button size="small" disabled={state.checking || state.update?.stage === 'restarting'} onClick={() => nativeUpdates()?.check()}>
          Check now
        </Button>
        {state.checking && <Spinner label="Checking" />}
      </div>
      <AutomaticUpdates />
    </div>
  )
}

/** The app menu's Check for updates: asks, and shows the answer where it lives. */
export function checkForUpdates(desk: Desk): void {
  openSettings(desk, 'updates')
  nativeUpdates()?.check()
}
