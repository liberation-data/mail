import { useCallback, useEffect, useReducer, useState } from 'react'
import type { ReactNode } from 'react'
import { createDesk, DeskCommands, focusedId, isHostWindow, isInstalledApp, localLayoutStore, matchesShortcut, parseShortcut, setTextScale, steppedTextScale, TEXT_SCALES, textScale, watchTextSizeKeys, windowType, WINDOW_SIZES } from '@liberation-data/desk'
import type { HostWindow } from '@liberation-data/desk'
import type { WindowLimits } from '@liberation-data/desk'
import { EditorCommands } from '@liberation-data/desk/editor'
import {
  Button,
  appWindowTitle,
  Desktop,
  DeskShell,
  MenuBar,
  RadioGroup,
  menuAction,
  menuCommand,
  menuSeparator,
  openSettings,
  Section,
  Toggle,
  useCommand,
  useDeskApp,
  useDeskState,
  useDocumentTitle,
  useLook,
  useShortcuts,
  useTextScale,
  useWindowId,
  windowMenuItems,
} from '@liberation-data/desk/react'
import type { DeskApp, Menu, MenuHost, MenuItem } from '@liberation-data/desk/react'
import { person } from './data'
import { Icon } from './icons'
import { MailWindow } from './mailWindow'
import { Compose, PersonPage } from './others'
import { setChangeOpener } from './invites'
import { changedBy, changeRoute, INVITE_ROUTE, inviteRoute, NewInvitation } from './newInvite'
import { KeptFiles, QuickLook, quickLookTitle } from './quickLook'
import { DOWNLOAD_CHOICES, setDownloadChoice } from './attachments'
import type { DownloadChoice } from './attachments'
import { useCanUndo } from './store'
import { QuietRulesSettings } from './quietRules'
import { archiveKey, attachKey, BCC_KEY, Commands, isEditing, MODELS, SEND_KEY, TO_INBOX_KEY } from './ui'
import { bccFieldShown, useBccFields } from './bccField'
import { junkChosen, useJunkChosen } from './junk'
import { openedElsewhere, originalRoute, outbox, setComposeOpener, takenBack, tellCameBack } from './outbox'
import { draftIdOf, drafts, reopenDrafts, sameDraftRoutes, sameOnlyThroughAdopt, serverDraftOf } from './drafts'
import { letFilesFall, sendFiles } from './sendFiles'
import { OutboxToasts } from './outboxView'
import { signedIn, useAccounts, usePreferences, watchPreferences } from './accounts'
import { useGetMail } from './getMail'
import { SOURCE } from './source'
import { ServiceAccountsSettings, Welcome } from './accountsView'
import { saveFields } from './keptField'
import { ServiceModelsSettings } from './modelsView'
import { nativeUpdates } from './updates'
import { developmentBuild, RELEASE } from './version'
import { checkForUpdates, UpdatesSettings } from './updatesView'
import { setNewestFirst, useNewestFirst } from './readingPrefs'
import { playSound } from './sounds'
import { FirstLook, sizeWindow, useFirstLook } from './firstLook'
import { FornaxOffer } from './fornaxOffer'
import { LoadPictures, MailSounds, PICTURE_LOOKUPS_HELP, PictureServices, ServicePictureLookups } from './settingsRows'
import { askingFirst } from './closeGuard'
import { flushAnswer, tellComposeWindows } from './draftLog'
import appIcon from './app-icon.png'

// Each kind of window opens where it was last left (Compose where the last message was written), kept in this browser.
export const desk = createDesk({ storageScope: 'mail', layouts: localLayoutStore('mail', 'mail') })
// A window may ask before it closes (closeGuard.ts): its close button, Close window and its key all close it through here.
desk.close = askingFirst(desk.close)

type Kind = 'mail' | 'compose' | 'invite' | 'person' | 'preview'

const LIMITS: Record<Kind, WindowLimits | null> = {
  mail: { minWidth: 760, minHeight: 420 },
  compose: { ...WINDOW_SIZES.form, minWidth: 420, minHeight: 360 },
  invite: { ...WINDOW_SIZES.form, minWidth: 420, minHeight: 420 },
  person: { ...WINDOW_SIZES.form, minWidth: 380 },
  // Quick Look: a document's size, so a page or a photo has room; free, beside the mail.
  preview: { ...WINDOW_SIZES.document, minWidth: 360, minHeight: 300 },
}

/** New invitation (#238): a window of its own each, as a message is; one taken back from the Outbox opens in one too. */
const newInvitation = (route: string = INVITE_ROUTE) => {
  const id = desk.openInstance('invite', { route })
  desk.setRoute(id, route)
}

// Change… on an invitation sent from Mail (#241): one window for each event, or date of it (#567), in front if it is open.
setChangeOpener(key => {
  const { stack, routes } = desk.getState()
  const up = stack.find(w => windowType(w) === 'invite' && changedBy(routes?.[w] ?? '') === key)
  if (up) desk.focus(up)
  else newInvitation(changeRoute(key))
})

/** Opens [route] in a Compose window, or brings the one it is in already to the front. */
export const compose = (route: string) => openCompose(route, false)

/** [asked]: the drafts' `adopt` was just asked of the service again. */
const openCompose = (route: string, asked: boolean): void => {
  // An invitation taken back from the Outbox (Undo, Edit) is edited where it was written.
  if (route.startsWith('outbox:') && inviteRoute(takenBack.get(route.slice(7))?.route)) return newInvitation(route)
  // A draft already in a window comes to the front, rather than open twice and become two: a draft made elsewhere and
  // the kept draft opened from it are one (#260).
  if (draftIdOf(route) || serverDraftOf(route)) {
    const { stack, routes } = desk.getState()
    const same = sameDraftRoutes(route, drafts.items)
    const up = stack.find(w => same.includes(routes?.[w] ?? ''))
    const upRoute = (up && routes?.[up]) || ''
    // One only through the service's `adopt` as last read is asked again first: since refused, the two are drafts of
    // their own (#267). Its change still to be saved goes first, whose answer says too. Not answered: one window still.
    // Either way decided again as the windows are then: one may have closed meanwhile.
    if (up && !asked && sameOnlyThroughAdopt(route, upRoute, drafts.items)) {
      const kept = draftIdOf(upRoute) ?? draftIdOf(route)
      const again = () => openCompose(route, true)
      void (kept ? drafts.flush(kept) : Promise.resolve()).then(() => drafts.refresh()).then(again, again)
      return
    }
    if (up) return desk.focus(up)
    const elsewhere = serverDraftOf(route)
    if (elsewhere) openedElsewhere(elsewhere)
  }
  // A second message is a second window.
  const id = desk.openInstance('compose', { route })
  desk.setRoute(id, route)
}
// Undo Send, or Edit on a message that wasn't sent, reopens it in a Compose window.
setComposeOpener(compose)

/*
 * Drafts (drafts.ts): a message sent is no draft any more; Mail quitting or its window closing (the desktop app asks,
 * and waits a few seconds at most), or the page going, saves what hasn't been yet. Hot reload runs this again: what
 * the last run started is stopped first.
 */
const live = globalThis as { mailDrafts?: () => void; mailDraftsReopened?: { done: boolean } }
live.mailDrafts?.()
live.mailDrafts = (() => {
  const offSent = outbox.watch(({ kind, item, draft }) => {
    // Its sound answers the press, of Send again here (Send's: Compose), not the message going, which may wait (#150).
    if (kind === 'again') playSound('sent')
    if (kind !== 'sent') return
    if (item.message.draft) void drafts.sent(item.message.draft)
    if (draft) drafts.add(draft)
  })
  const native = (globalThis as { mailNative?: { onFlushDrafts?: (save: () => Promise<{ unsaved: string[]; saved: number }>) => () => void; composeWindows?: (count: number) => void } }).mailNative
  // A file on its way is given a moment too, then its draft saved with it: Mail waits 3 s in all (draft-flush.cjs).
  const offFlush = native?.onFlushDrafts?.(async () => {
    // A setting typed and not left goes with them (#318), beside them: a slow one takes none of the files' moment.
    const fields = saveFields()
    let unsaved = await drafts.flushAll()
    if (sendFiles.coming) {
      await sendFiles.settled(1500)
      unsaved = await drafts.flushAll()
    }
    await fields
    // One too large to save, or whose account is signed out of, is kept nowhere: the app asks about it (outboxView.tsx), and doesn't log it as kept here.
    return flushAnswer(drafts.items, unsaved, id => drafts.tooLarge(id) || drafts.noAccountIds.includes(id))
  })
  // How many Compose windows are open, for the app's log: counts only (draftLog.ts).
  const composeWindows = native?.composeWindows
  const offWindows = composeWindows ? tellComposeWindows(desk, count => composeWindows(count)) : undefined
  const away = () => {
    void drafts.flushAll()
    void saveFields()
  }
  globalThis.addEventListener?.('pagehide', away)
  return () => {
    offSent()
    offFlush?.()
    offWindows?.()
    globalThis.removeEventListener?.('pagehide', away)
  }
})()

/** At start, once the service answers: the drafts that were open, each in its Compose window again. */
export const restoreDrafts = (): Promise<number> => reopenDrafts(drafts, compose, (live.mailDraftsReopened ??= { done: false }), opened => void tellCameBack(opened))

/** A search in a Mail window of its own, beside the first. */
const searchWindow = (query: string) => {
  const route = `search:${query}`
  const id = desk.openInstance('mail', { route })
  desk.setRoute(id, route)
}

function title(id: string): string {
  switch (windowType(id) as Kind) {
    case 'mail': {
      const route = desk.getState().routes?.[id] ?? ''
      return route.startsWith('search:') ? `“${route.slice(7)}”` : 'Liberation Mail'
    }
    case 'invite': return changedBy(desk.getState().routes?.[id] ?? '') === null ? 'New Invitation' : 'Change Invitation'
    case 'person': return person(desk.getState().routes?.[id] ?? '').name
    case 'preview': return quickLookTitle(desk.getState().routes?.[id] ?? '')
    case 'compose': {
      // A message reopened from the Outbox, or a draft opened again, keeps its title: Reply, Forward or New Message (a
      // window's name, in title case).
      const route = originalRoute(desk.getState().routes?.[id] ?? '')
      return route.startsWith('reply') ? 'Reply' : route.startsWith('forward') ? 'Forward' : 'New Message'
    }
    default: return id
  }
}

/** Whether Mail's window shows first run, not the mail: with real mail, until someone is signed in and has been through the first look. */
function useFirstRun(): boolean {
  const accounts = useAccounts()
  const { due } = useFirstLook()
  return SOURCE === 'service' && (due || Boolean(accounts && !signedIn(accounts)))
}

/** The mail; or, with real mail, the first-run sign-in while no account is signed in, then once what Mail does by default. */
function MailOrWelcome() {
  const accounts = useAccounts()
  const look = useFirstLook()
  const id = useWindowId()
  if (accounts && !signedIn(accounts)) return <Welcome />
  // Nothing until the accounts are known, a moment: the mail drawn first would open its newest message, and mark it read.
  if (SOURCE === 'service' && look.due) return accounts && <FirstLook onContinue={look.done} />
  return (
    <>
      <MailWindow onCompose={compose} onInvite={() => newInvitation()} onSearchWindow={searchWindow} />
      {SOURCE === 'service' && <FornaxOffer inFront={() => focusedId(desk.getState()) === id} />}
    </>
  )
}

const renderWindow = (id: string): ReactNode => {
  switch (windowType(id) as Kind) {
    case 'mail': return <MailOrWelcome />
    case 'compose': return <Compose />
    case 'invite': return <NewInvitation />
    case 'person': return <PersonPage />
    case 'preview': return <QuickLook />
    default: return null
  }
}

const AppCommands = { compose: Commands.compose, newInvitation: Commands.newInvitation, showMail: 'mail.showMail', closeMain: 'mail.closeMain', minimizeMain: 'mail.minimizeMain' } as const

/**
 * The desktop app's real window, when it has no title bar of the system's (desk issue): on Linux the menu bar is its
 * frame, dragging it and drawing its controls, and the main window inside has no frame of its own. A Mac draws its
 * own controls (macWindow), and in a browser tab there is no such window.
 */
const nativeWindow: HostWindow | null = (() => {
  const native = (globalThis as { mailNative?: { platform?: unknown; window?: unknown } }).mailNative
  return native?.platform === 'linux' && isHostWindow(native.window) ? native.window : null
})()

/**
 * On a Mac, the desktop app's menu bar is the system's: the page publishes its menus there (native-menus.cjs) and
 * draws none. In a browser tab, and off a Mac, the page draws Desk's.
 */
const nativeMenus: MenuHost | null = (() => {
  const native = (globalThis as { mailNative?: { platform?: unknown; menus?: MenuHost } }).mailNative
  return native?.platform === 'darwin' && native.menus ? native.menus : null
})()

/** On a Mac, the app's real window, whose own controls are over the mailboxes' first row (windowBar, electron/start-up.cjs). */
const macWindow: HostWindow | null = (() => {
  const native = (globalThis as { mailNative?: { platform?: unknown; window?: unknown } }).mailNative
  return nativeMenus && isHostWindow(native?.window) ? native.window : null
})()

/** The desktop app's window, on every platform: closing the main window closes it, not only what it shows. */
const closeNative = (): (() => void) | undefined => (globalThis as { mailNative?: { window?: { close?: () => void } } }).mailNative?.window?.close

/** The main window: the one Mail opens with, drawn bare in the desktop app's own window, whose frame is enough. */
const isMainWindow = (id: string) => id === 'mail'
const bareMain = Boolean(nativeWindow || nativeMenus)

/** In the desktop app, on every platform: asks whether there is a new version, and shows the answer in Settings. */
const updateItems = (): MenuItem[] => (nativeUpdates() ? [menuAction('Check for updates', () => checkForUpdates(desk))] : [])

/** Off a Mac the page draws the app menu, so its Quit asks the desktop app; a Mac's own bar has one, and a tab none. */
const quitItems = (): MenuItem[] => {
  const native = (globalThis as { mailNative?: { platform?: unknown; quit?: () => void } }).mailNative
  if (!native?.quit || native.platform === 'darwin') return []
  return [menuSeparator(), menuAction('Quit', () => native.quit?.(), { shortcut: 'mod+q' })]
}

/**
 * View's text size: what ⌘= ⌘- ⌘0 (Ctrl off a Mac) do, Desk's own keys for it (HIG §5), and the same choice as Settings ›
 * Appearance. In the desktop app the page's zoom follows, with no keys: it goes further, and makes everything larger.
 */
const sizeItems = (scale: number): MenuItem[] => {
  // From the size as it is when chosen: a key may have changed it while the menu was open.
  const step = (by: 1 | -1) => () => setTextScale(steppedTextScale(textScale(), by))
  const zoom = (globalThis as { mailNative?: { zoom?: (what: 'in' | 'out' | 'actual') => void } }).mailNative?.zoom
  return [
    menuSeparator(),
    menuAction('Make text bigger', step(1), { shortcut: 'mod+=', disabled: scale >= TEXT_SCALES.at(-1)! }),
    menuAction('Make text smaller', step(-1), { shortcut: 'mod+-', disabled: scale <= TEXT_SCALES[0] }),
    menuAction('Default text size', () => setTextScale(1), { shortcut: 'mod+0', disabled: scale === 1 }),
    ...(zoom ? [menuSeparator(), menuAction('Zoom in', () => zoom('in')), menuAction('Zoom out', () => zoom('out')), menuAction('Actual size', () => zoom('actual'))] : []),
  ]
}

/** Keys Mail had before (Find's, and New message's in the desktop app): they still work, and the menu shows the new. */
const OLDER_KEYS = { 'mod+alt+f': Commands.findInMail, 'mod+alt+n': AppCommands.compose }

/** The menus there are in first run: a Mac's bar has its own Edit and View besides (native-menus.cjs). */
const FIRST_RUN_MENUS = new Set(['app', 'window'])
/** The windows that have mail to act on whatever Mail's own window shows. */
const WINDOWS_WITH_MAIL = new Set<string>(['compose', 'invite', 'person', 'preview'])
const NO_KEYS = {}

const CLOSE_KEY = parseShortcut('mod+w')
/**
 * Keys that act once however long they are held: Ctrl+W on a message would go on to close Mail, Archive and Move to Inbox
 * to move the conversations below, Flag and Mark as unread to go back and forth, and Send to press Send again in the window
 * that comes in front once it has gone. Undo repeats, as everywhere.
 */
const ONCE_KEYS = [CLOSE_KEY, ...['mod+m', 'mod+n', 'mod+alt+n', 'mod+shift+l', 'mod+shift+m', archiveKey(), TO_INBOX_KEY, attachKey(), SEND_KEY, BCC_KEY].map(parseShortcut)]
/** Move to Trash's keys: Ctrl+Backspace, and either alone in the list. In a text field they are the field's, and repeat. */
const TRASH_KEYS = ['Backspace', 'Delete']
const actsOnce = (e: KeyboardEvent) => (TRASH_KEYS.includes(e.key) ? !isEditing() : ONCE_KEYS.some(k => matchesShortcut(e, k)))

/**
 * Mail's keys, seen before Desk's menus or a Mac's menu bar, which leave a key the page has taken: a held one acts
 * once, and in an [app], Close window closes an open menu, popover or sheet first, as Escape does, not the window
 * under it.
 */
function useWindowKeys(app: boolean) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (!e.key) return
      if (e.repeat && actsOnce(e)) return e.preventDefault()
      if (!app || !matchesShortcut(e, CLOSE_KEY)) return
      // Desk's open layers listen for Escape on the document; it doesn't bubble, so nothing else takes it for its own.
      const front = document.querySelector(`[data-desk-window="${CSS.escape(focusedId(desk.getState()) ?? '')}"]`) ?? document.body
      if (!front.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape', cancelable: true }))) e.preventDefault()
    }
    globalThis.addEventListener('keydown', onKey, true)
    return () => globalThis.removeEventListener('keydown', onKey, true)
  }, [app])
}

/**
 * A Mac's menu bar shows what can act where the keyboard is, asked again as it arrives somewhere. A click in a message's
 * page has no focusin here, so it is asked again (by drawing the bar) as the keyboard leaves, too: else a draft's
 * items, off, and their keys would stay off (#96).
 */
function useMenusFollowFocus() {
  const [, again] = useReducer((n: number) => n + 1, 0)
  useEffect(() => {
    if (!nativeMenus) return
    // Once the focus has gone where it is going: during focusout it is nowhere yet.
    const left = () => setTimeout(again)
    document.addEventListener('focusout', left)
    return () => document.removeEventListener('focusout', left)
  }, [])
}

function MailMenuBar() {
  useMenusFollowFocus()
  // View › Show Bcc field's tick, as the window in front's field shows or hides.
  useBccFields()
  // Message › Move to Inbox is Not junk for a conversation in Junk, as it is in its row's menu (#850).
  useJunkChosen()
  // A file dropped beside a message being written, which takes it.
  useEffect(() => letFilesFall(window), [])
  const state = useDeskState()
  // In first run there is no mail to act on: its menus come with it, their keys too. A message being written, in a window
  // in front, has them all the same.
  const front = focusedId(state)
  const bare = useFirstRun() && (!front || isMainWindow(front) || !WINDOWS_WITH_MAIL.has(windowType(front)))
  useShortcuts(bare ? NO_KEYS : OLDER_KEYS)
  useCommand(AppCommands.showMail, () => desk.open('mail'), { at: 'app' })
  // A Mail window in front answers first, starting from the account it shows; anywhere else, a plain new message.
  useCommand(AppCommands.compose, () => compose('new'), { at: 'app' })
  useCommand(AppCommands.newInvitation, () => newInvitation(), { at: 'app' })
  useCommand(AppCommands.closeMain, () => closeNative()?.(), { at: 'app' })
  useCommand(AppCommands.minimizeMain, () => nativeWindow?.minimize(), { at: 'app' })
  const getMail = useGetMail()
  useCommand(Commands.getMail, getMail.run, { at: 'app', enabled: getMail.enabled })
  const look = useLook()
  const textSize = useTextScale()
  const app = useDeskApp()
  const canUndo = useCanUndo()
  // ⌘N and ⌘R belong to the browser in a tab; an installed app takes them, as Apple Mail does. So does the desktop app,
  // which Desk's isInstalledApp takes for a tab: Electron's display-mode is a browser's.
  const installed = isInstalledApp() || Boolean((globalThis as { mailNative?: unknown }).mailNative)
  useWindowKeys(installed)
  // Open Settings in the desktop app's dialog for a sign-in that stopped working: the account's own Sign in again.
  useEffect(() => {
    const native = (globalThis as { mailNative?: { onOpenAccounts?: (open: () => void) => () => void } }).mailNative
    return native?.onOpenAccounts?.(() => openSettings(desk, 'accounts'))
  }, [])
  // The bare main window is the app's window itself, so closing it closes that.
  const closeItem = closeNative() && isMainWindow(front ?? '')
    ? menuCommand('Close window', AppCommands.closeMain, { shortcut: 'mod+w' })
    : menuCommand('Close window', DeskCommands.closeWindow, { shortcut: installed ? 'mod+w' : 'alt+w' })
  const menus: Menu[] = [
    { id: 'app', label: 'Liberation Mail', emphasis: true, items: [...updateItems(), ...quitItems()] },
    {
      id: 'file',
      label: 'File',
      items: [
        // In a browser tab ⌘N is the browser's (a new window), so the tab uses a key no browser takes.
        menuCommand('New message', AppCommands.compose, { shortcut: installed ? 'mod+n' : 'mod+alt+n' }),
        // Apple Mail's key. In a browser tab it is the browser's (a private window), so there it shows none.
        menuCommand('Get new mail', Commands.getMail, installed ? { shortcut: 'mod+shift+n' } : {}),
        menuSeparator(),
        menuCommand('New smart mailbox…', Commands.newSmartMailbox),
        // The one open's, as its own menu in the sidebar has them.
        menuCommand('Edit smart mailbox…', Commands.editSmartMailbox),
        menuCommand('Move smart mailbox up', Commands.moveSmartMailboxUp),
        menuCommand('Move smart mailbox down', Commands.moveSmartMailboxDown),
        menuCommand('Delete smart mailbox', Commands.deleteSmartMailbox),
        menuSeparator(),
        // Answered by the message being written, in front. Here, where Apple Mail has it, and where a Mac's bar keeps its
        // key while the body has the keyboard (native-menus.cjs takes the Message menu's away then).
        menuCommand('Attach files…', Commands.attachFiles, { shortcut: attachKey() }),
        menuSeparator(),
        closeItem,
      ],
    },
    {
      id: 'edit',
      label: 'Edit',
      items: [
        menuCommand(canUndo ? `Undo ${canUndo}` : 'Undo', Commands.undo, { shortcut: 'mod+z' }),
        menuSeparator(),
        // The editor's, answered while a message's body has focus (desk/editor).
        menuCommand('Paste and match style', EditorCommands.pasteAndMatchStyle, { shortcut: 'mod+alt+shift+v' }),
        menuCommand('Paste as quotation', EditorCommands.pasteAsQuotation, { shortcut: 'mod+shift+v' }),
        menuSeparator(),
        menuCommand('Find in mail…', Commands.findInMail, { shortcut: 'mod+f' }),
      ],
    },
    {
      id: 'view',
      label: 'View',
      items: [
        menuCommand('Show unread only', Commands.unreadOnly, { shortcut: 'mod+shift+u' }),
        menuCommand('Media', Commands.showMedia, { shortcut: 'mod+alt+t' }),
        menuSeparator(),
        // As Apple Mail's View › Bcc Address Field (#254): answered by the message being written, in front, ticked while
        // its Bcc field shows. Off while that field holds someone: hiding it would hide who the message goes to.
        menuCommand('Show Bcc field', Commands.bccField, { shortcut: BCC_KEY, checked: () => bccFieldShown(focusedId(desk.getState())) }),
        menuSeparator(),
        menuCommand('Expand all messages', Commands.expandAll, { shortcut: 'mod+alt+arrowright' }),
        menuCommand('Collapse all messages', Commands.collapseAll, { shortcut: 'mod+alt+arrowleft' }),
        ...sizeItems(textSize),
      ],
    },
    {
      // As Apple Mail's: what a message's body can be made, answered by the editor while it has focus.
      id: 'format',
      label: 'Format',
      items: [
        menuCommand('Bold', EditorCommands.bold, { shortcut: 'mod+b' }),
        menuCommand('Italic', EditorCommands.italic, { shortcut: 'mod+i' }),
        menuSeparator(),
        menuCommand('Bulleted list', EditorCommands.bulletList),
        menuCommand('Numbered list', EditorCommands.numberedList),
        menuSeparator(),
        menuCommand('Increase quote level', EditorCommands.quoteMore, { shortcut: "mod+'" }),
        menuCommand('Decrease quote level', EditorCommands.quoteLess, { shortcut: "mod+alt+'" }),
      ],
    },
    {
      id: 'message',
      label: 'Message',
      items: [
        // Apple Mail's, first in its Message menu: answered by a message being written, in front, as its Send button is
        // (#234). A Mac's bar keeps its key while a field has the keyboard (native-menus.cjs).
        menuCommand('Send', Commands.send, { shortcut: SEND_KEY }),
        menuSeparator(),
        // GNOME Calendar can't send invitations, so Mail does (#238). The button beside New message is its shortcut.
        menuCommand('New invitation', AppCommands.newInvitation),
        menuSeparator(),
        menuCommand('Open draft', Commands.openDraft),
        menuSeparator(),
        menuCommand('Reply', Commands.reply, installed ? { shortcut: 'mod+r' } : {}),
        menuCommand('Reply all', Commands.replyAll, { shortcut: 'mod+shift+r' }),
        menuCommand('Forward', Commands.forward, { shortcut: 'mod+shift+f' }),
        menuSeparator(),
        menuCommand('Next message', Commands.next, { shortcut: 'mod+alt+arrowdown' }),
        menuCommand('Previous message', Commands.previous, { shortcut: 'mod+alt+arrowup' }),
        menuSeparator(),
        menuCommand('Flag', Commands.flag, { shortcut: 'mod+shift+l' }),
        menuCommand('Mark as read or unread', Commands.toggleRead, { shortcut: 'mod+shift+m' }),
        menuCommand('Archive', Commands.archive, { shortcut: archiveKey() }),
        menuCommand(junkChosen(front) ? 'Not junk' : 'Move to Inbox', Commands.toInbox, { shortcut: TO_INBOX_KEY }),
        menuCommand('Move to Junk', Commands.junk),
        menuCommand('Move to Trash', Commands.trash, { shortcut: 'mod+backspace' }),
        menuSeparator(),
        menuCommand('Move to a new conversation', Commands.splitOff),
        menuCommand('Move back to the original conversation', Commands.moveBack),
      ],
    },
    {
      id: 'window',
      label: 'Window',
      items: () => [
        // File's, while there is no File menu.
        ...(bare ? [closeItem] : []),
        // The bare main window is the app's window itself: minimizing or maximizing it is the real window's.
        ...(nativeWindow && isMainWindow(front ?? '')
          ? [menuCommand('Minimize', AppCommands.minimizeMain, { shortcut: 'mod+m' }), menuAction('Maximize', () => nativeWindow.zoom())]
          : [
              menuCommand('Minimize', DeskCommands.minimizeWindow, { shortcut: 'mod+m' }),
              menuCommand(look === 'mac' ? 'Zoom' : 'Maximize', DeskCommands.zoomWindow),
            ]),
        menuCommand('Arrange', DeskCommands.arrange, { shortcut: 'mod+alt+a' }),
        menuSeparator(),
        // With no dock, this is how the main window comes back once closed, as in Apple Mail.
        menuCommand('Liberation Mail', AppCommands.showMail, { shortcut: 'mod+alt+0' }),
        menuSeparator(),
        ...windowMenuItems(state, id => desk.focus(id), id => appWindowTitle(app, id) ?? title(id)),
      ],
    },
  ]
  return <MenuBar menus={bare ? menus.filter(m => FIRST_RUN_MENUS.has(m.id)) : menus} {...(nativeMenus ? { host: nativeMenus } : nativeWindow ? { frame: nativeWindow } : {})} />
}

function BrowserTitle() {
  useDocumentTitle(title, { app: 'Liberation Mail' })
  return null
}

function ReadingSettings() {
  const newestFirst = useNewestFirst()
  // Real mail always groups conversations and marks what is shown as read: no switch for what can't be changed yet.
  const demo = SOURCE === 'fake'
  const [threads, setThreads] = useState(true)
  const [markRead, setMarkRead] = useState(true)
  const [demoDownload, setDemoDownload] = useState<DownloadChoice>('recent')
  return (
    <div className="settings-rows">
      {demo && <Toggle checked={threads} onChange={setThreads} label="Group messages into conversations" description="Replies show under the message they answer." />}
      <Toggle
        checked={newestFirst}
        onChange={setNewestFirst}
        label="Show the newest message first"
        description="The latest message in a conversation comes right under the subject. When this is off, messages read from the first, and the reader scrolls to what’s new."
      />
      {demo && <Toggle checked={markRead} onChange={setMarkRead} label="Mark as read when shown" />}
      {SOURCE === 'service' ? <ServiceDownloads /> : <Downloads value={demoDownload} onChange={setDemoDownload} error={null} />}
    </div>
  )
}

/** Settings › Reading › Download attachments: the choice, each option explained. */
function Downloads({ value, onChange, error }: { readonly value: DownloadChoice; readonly onChange: (v: DownloadChoice) => void; readonly error: string | null }) {
  return (
    <div className="download-choice">
      <RadioGroup label="Download attachments" options={DOWNLOAD_CHOICES} value={value} onChange={onChange} />
      <p className="desk-text-small desk-text-muted">Thumbnails of pictures and PDFs are kept for every file downloaded, and any file is fetched when you open it.</p>
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </div>
  )
}

// The pictures in the lists follow the choice at once, and go back with it when it is refused, Settings open or not.
watchPreferences(({ downloadAttachments }) => {
  if (downloadAttachments) setDownloadChoice(downloadAttachments)
})

/** The real choice, kept by the Mail service, which fetches the files. */
function ServiceDownloads() {
  const [prefs, save] = usePreferences()
  const [error, setError] = useState<string | null>(null)
  const kept = prefs?.downloadAttachments
  // A service from before the setting has none to change.
  if (!prefs || !kept) return null
  return <Downloads value={kept} error={error} onChange={v => void save({ downloadAttachments: v }).then(setError)} />
}

function PrivacySettings() {
  const [demo, setDemo] = useState(true)
  const [demoServices, setDemoServices] = useState(false)
  return (
    <div className="settings-rows">
      <LoadPictures />
      {SOURCE === 'service' ? (
        <ServicePictureLookups />
      ) : (
        <>
          <Toggle checked={demo} onChange={setDemo} label="Look up sender pictures" description={PICTURE_LOOKUPS_HELP} />
          <PictureServices checked={demoServices} onChange={setDemoServices} lookups={demo} />
        </>
      )}
    </div>
  )
}

function SoundsSettings() {
  return (
    <div className="settings-rows">
      <MailSounds />
    </div>
  )
}

/**
 * Settings › On-device AI in the made-up mailbox, in the sections real mail has (Fornax4j, Summaries, and the rest): Summarise
 * long conversations is in its own, with its model, as with real mail (#719). Every model is named from models.json.
 */
function ModelsSettings() {
  const [summaries, setSummaries] = useState(true)
  const rows: [string, string][] = [
    ['Understanding searches', MODELS.understand],
    ['Drafting replies', MODELS.draft],
    ['Matching by meaning', MODELS.embed],
    ['Describing pictures', MODELS.vision],
  ]
  return (
    <div className="models-status">
      <Section title="Fornax4j">
        <p className="desk-text-small desk-text-muted">
          In this prototype the models are simulated. With real mail, Fornax4j runs them on this computer, and your mail isn’t sent anywhere to be read.
        </p>
      </Section>
      <Section title="Summaries">
        <div className="settings-rows">
          <Toggle checked={summaries} onChange={setSummaries} label="Summarise long conversations" description="A long conversation is summarised while it is open." />
          <dl className="models">
            <div>
              <dt>Model</dt>
              <dd>{MODELS.summary}</dd>
            </div>
          </dl>
        </div>
      </Section>
      <Section title="Other models">
        <dl className="models">
          {rows.map(([what, model]) => (
            <div key={what}>
              <dt>{what}</dt>
              <dd>{model}</dd>
            </div>
          ))}
        </dl>
      </Section>
    </div>
  )
}

function AccountsSettings() {
  return (
    <div className="settings-rows">
      <dl className="models">
        <div>
          <dt>Gmail</dt>
          <dd>alex@example.com · Connected</dd>
        </div>
      </dl>
      <p className="desk-text-small desk-text-muted">Gmail, Zoho Mail, iCloud Mail and other IMAP accounts. Microsoft accounts can’t be added yet.</p>
    </div>
  )
}

const APP: DeskApp = {
  name: 'Liberation Mail',
  icon: <img className="about-icon" src={appIcon} alt="" />,
  // A release's only (#845): a Mail run from source says its commit there instead.
  ...(RELEASE === null ? {} : { version: RELEASE }),
  description: (
    <>
      {RELEASE === null && <span className="about-build desk-text-muted">{developmentBuild()}</span>}
      Mail that stays on your computer, with search that understands you.
    </>
  ),
  links: [
    { label: 'Website', url: 'https://liberation-data.com/mail/' },
    { label: 'Source code', url: 'https://github.com/liberation-data/mail' },
  ],
  legal: (
    <>
      Made by Jasper Blues, with Claude as AI assistant.
      <br />
      Open source under the Apache License 2.0. © 2026 Liberation Data.
    </>
  ),
  note: SOURCE === 'service' ? 'An early build: a local model can summarise long conversations, and more is to come.' : 'A demo with made-up mail: the AI is simulated.',
  settings: {
    layout: 'sidebar',
    appearance: { scheme: true, look: true },
    sections: [
      { id: 'accounts', title: 'Accounts', group: 'Liberation Mail', icon: <Icon name="person" />, content: SOURCE === 'service' ? <ServiceAccountsSettings /> : <AccountsSettings /> },
      { id: 'reading', title: 'Reading', group: 'Liberation Mail', icon: <Icon name="inbox" />, content: <ReadingSettings /> },
      { id: 'quiet', title: 'Quiet', group: 'Liberation Mail', icon: <Icon name="quiet" />, content: <QuietRulesSettings /> },
      { id: 'sounds', title: 'Sounds', group: 'Liberation Mail', icon: <Icon name="sound" />, content: <SoundsSettings /> },
      { id: 'models', title: 'On-device AI', group: 'Liberation Mail', icon: <Icon name="sparkle" />, content: SOURCE === 'service' ? <ServiceModelsSettings /> : <ModelsSettings /> },
      { id: 'privacy', title: 'Privacy', group: 'Liberation Mail', icon: <Icon name="lock" />, content: <PrivacySettings /> },
      ...(nativeUpdates() ? [{ id: 'updates', title: 'Updates', group: 'Liberation Mail', icon: <Icon name="update" />, content: <UpdatesSettings /> }] : []),
    ],
  },
}

/*
 * Desk's own watcher for the text size's keys, started before the menu binds View's: the first to hear a key takes it.
 * The menu goes by the key's place too, and on a Swedish, Danish, Norwegian or Finnish keyboard + is where a US one has -,
 * so there Ctrl and + made the text smaller.
 */
watchTextSizeKeys()

desk.open('mail')
if (SOURCE === 'service') sizeWindow()

export function App() {
  const limits = useCallback((id: string) => LIMITS[windowType(id) as Kind] ?? null, [])
  return (
    <DeskShell desk={desk} app={APP}>
      <div className="app">
        <BrowserTitle />
        <MailMenuBar />
        <OutboxToasts />
        <KeptFiles />
        <main className="screen">
          <Desktop
            title={title}
            limits={limits}
            {...(bareMain ? { bare: isMainWindow } : {})}
            {...(macWindow ? { frame: macWindow, className: 'mail-stage' } : {})}
            renderWindow={renderWindow}
            empty={
              <div className="desk-on-wallpaper empty">
                <Button onClick={() => desk.open('mail')}>Open Liberation Mail</Button>
              </div>
            }
          />
        </main>
      </div>
    </DeskShell>
  )
}
