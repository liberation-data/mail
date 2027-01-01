import { useEffect, useRef, useState, useSyncExternalStore } from 'react'
import type { ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { formatShortcut } from '@liberation-data/desk'
import { Button, menuAction, PopUpButton, Sheet, Spinner, TextField, useCommand, useContextMenu, useDesk, usePublish, useToast, useWindowId, useWindowNote, useWindowRoute } from '@liberation-data/desk/react'
import { PEOPLE, person } from './data'
import type { Attachment, Message, Thread } from './data'
import { Icon } from './icons'
import { contactPhoto, useSavedPeople } from './savedPeople'
import { accountHolding, binned, conversationById, latest, messageHolding, newestFirst, pictureOf, threadById, useThreads } from './store'
import { Editor, fromHTML, toHTML } from '@liberation-data/desk/editor'
import { answeredMessage, answersFrom, appendOriginal, standInDraft, replySubject, composeRoute, forwardRoute, fromAccount, fromChoices, holdsForwarded, ownWords, quotedOriginal, quotedRoute, replyRecipients, speaksOfFiles, startingBody, streamDraft, TEXT_KEPT, withoutDrafts, withoutText, withOriginal } from './compose'
import { draftAsOpened, draftBcc, draftSentElsewhere, loadBodies, loadDraft, loadForwarded, loadForwardedFiles, SOURCE } from './source'
import type { NoText, SentElsewhere } from './source'
import { openComposer, originalRoute, outbox, takenBack } from './outbox'
import { composeWait } from './outboxLog'
import { asWritten, draftFromElsewhere, draftIdOf, drafts, editorLines, isBlank, liveDraft, overLimit, serverDraftOf, serverDraftRoute, triesBefore, useTooLarge } from './drafts'
import { guardClose } from './closeGuard'
import { deleteDraft } from './draftsView'
import type { DraftInput } from './drafts'
import { accountName, accountNamed, accountShown, addressOf, canSendFrom, refreshAccounts, useAccounts } from './accounts'
import type { EditorHandle } from '@liberation-data/desk/editor'
import { modelDoes } from './models'
import { askForThread, Avatar, BCC_KEY, bccKeyNamed, Commands, FileThumb, fullDate, ModelNote, SEND_KEY, sendKeyNamed, SHOW_THREAD, When } from './ui'
import { setBccFieldShown } from './bccField'
import { pictureUrl, useDownloadChoice } from './attachments'
import { AddressField } from './addressField'
import type { AddressFieldHandle, MoveTo } from './addressField'
import { entriesOf, fieldOf, noOneWords, notAddressWords, readField, recipients } from './addresses'
import { fieldShown } from './people'
import { AttachedFiles, DropSign, focusFile, useFileDrop } from './attachedFiles'
import { droppedFiles, limitWords, MOST_FILES, notAmong, pastedFiles, pastedName, receivedDropped, sendFiles } from './sendFiles'
import type { Row } from './sendFiles'
import { openQuickLook } from './quickLook'
import { playSound } from './sounds'

/* Beside the mail: a new message, one person's page, and the Media grid the mail window shows. */

/** A file with where it came from, so the Media grid can open its message. */
export interface Found {
  readonly file: Attachment
  readonly thread: Thread
  readonly from: string
  readonly at: string
}

/** Every file in these threads, with who sent it and when, newest first: none in the Trash or Junk, unless it is one of [only], found by a search made there. */
export const filesIn = (threads: readonly Thread[], only?: ReadonlySet<string>): Found[] =>
  threads
    .filter(t => only || !binned(t))
    .flatMap(t => t.messages.flatMap(m => (m.attachments ?? []).map(file => ({ file, thread: t, from: m.from, at: m.at }))))
    .filter(f => !only || only.has(f.file.id))
    .sort((a, b) => b.at.localeCompare(a.at))

/** Media's kinds of file: photos, documents (PDFs), and every other file. */
export type MediaKind = 'all' | 'photo' | 'document' | 'file'

/** Documents by their name's ending: PDFs, and office, text and spreadsheet files. */
const DOCUMENT = /\.(pdf|docx?|xlsx?|pptx?|od[tsp]|rtf|txt|csv|pages|numbers|key|md)$/i

/** A file's kind in Media: a photo, a document (not just PDFs), or any other file. */
export const mediaKindOf = (file: Attachment): Exclude<MediaKind, 'all'> =>
  file.kind === 'photo' ? 'photo' : file.kind === 'pdf' || DOCUMENT.test(file.name) ? 'document' : 'file'

/** How many words of Media's search count: the first 12, as the service's MediaSearch.MAX_WORDS, so both agree. */
export const MEDIA_WORDS = 12

/**
 * Media's own search: the files of [kind] whose name, message subject, sender (name or address), or (made-up mail's) caption and
 * tags hold every word typed, case aside. Real mail is searched the same way by the service (its MediaSearch), a page
 * at a time, and these files, those already here, show meanwhile; there pictures have no caption until the vision
 * model describes them, so it finds names, subjects ("Photos from the falls" for IMG_4471.jpg) and senders.
 */
export function filesMatching(items: readonly Found[], kind: MediaKind, query: string): Found[] {
  const words = query.toLowerCase().split(/\s+/).filter(Boolean).slice(0, MEDIA_WORDS)
  return items.filter(f => {
    if (kind !== 'all' && mediaKindOf(f.file) !== kind) return false
    if (!words.length) return true
    const text = [f.file.name, f.thread.subject, person(f.from).name, person(f.from).email, f.file.caption ?? '', ...(f.file.tags ?? [])].join(' ').toLowerCase()
    return words.every(w => text.includes(w))
  })
}

/** The messages files came in, each once, in the files' order: Media's Next and Previous message. */
export const threadsOf = (items: readonly Found[]): Thread[] => [...new Set(items.map(f => f.thread))]

/**
 * The files of [ids] in these threads, in that order: real mail's Media narrowed to a kind or words, as the service
 * found them (`useNarrowedMedia`, src/mediaQuery.ts). A file whose thread has gone to the Trash or Junk since is left out, as `filesIn` leaves it.
 */
export function foundIn(threads: readonly Thread[], ids: readonly string[]): Found[] {
  const byId = new Map(filesIn(threads).map(f => [f.file.id, f]))
  return ids.flatMap(id => byId.get(id) ?? [])
}

/** What Media's grid says when it is empty: what goes here, or how to find more. */
export function mediaEmpty(kind: MediaKind, query: string): string {
  const typed = Boolean(query.trim())
  if (!typed && kind === 'all') return 'No pictures or files yet. Those in mail you get or send show here.'
  return `No pictures or files match. Try ${typed && kind !== 'all' ? 'fewer words, or All' : typed ? 'fewer words' : 'All'}.`
}


/** The files Quick Look steps through from a file in Media: its message's. */
export const messageFilesOf = (f: Found): readonly Attachment[] =>
  f.thread.messages.find(m => m.attachments?.some(a => a.id === f.file.id))?.attachments ?? [f.file]

/**
 * Pictures and files as a grid; choosing one opens the message it came in. Space on a tile opens it in Quick Look
 * (as in the Finder), and so does its right-click menu, which also opens its message.
 */
export function MediaGrid({
  items,
  onOpen,
  label,
  onEndReached,
  head,
  empty = 'No pictures or files match.',
}: {
  readonly items: readonly Found[]
  readonly onOpen: (f: Found) => void
  readonly label: string
  /** Said (or shown: Media's first page loading) when nothing is in the grid. */
  readonly empty?: ReactNode
  /** Above the grid, staying put as it scrolls: Media's kind and search. */
  readonly head?: ReactNode
  /** Scrolled near the end: real mail loads more of Media. */
  readonly onEndReached?: () => void
}) {
  const desk = useDesk()
  const download = useDownloadChoice()
  const menuFor = useRef<Found | null>(null)
  const look = (f: Found) => openQuickLook(desk, messageFilesOf(f), f.file.id)
  const context = useContextMenu({
    label: 'File actions',
    items: () => {
      const f = menuFor.current
      return f ? [menuAction('Quick Look', () => look(f)), menuAction('Show message', () => onOpen(f))] : []
    },
  })
  return (
    <div
      className="gallery"
      onScroll={e => {
        const el = e.currentTarget
        if (onEndReached && el.scrollTop + el.clientHeight > el.scrollHeight - Math.max(800, el.clientHeight * 3)) onEndReached()
      }}
    >
      {head && <div className="gallery-head">{head}</div>}
      {items.length ? (
        <ul className="gallery-grid" aria-label={label}>
          {items.map(f => (
            <li key={f.file.id}>
              <button
                type="button"
                className="tile"
                onClick={() => onOpen(f)}
                title={f.file.caption}
                {...context.target}
                onKeyDown={e => {
                  menuFor.current = f
                  // Space is Quick Look here, not a press: Return still opens the message.
                  if (e.key === ' ' && !e.repeat) {
                    e.preventDefault()
                    look(f)
                    return
                  }
                  context.target.onKeyDown(e)
                }}
                onKeyUp={e => e.key === ' ' && e.preventDefault()}
                onContextMenu={e => {
                  menuFor.current = f
                  context.target.onContextMenu(e)
                }}
              >
                {f.file.scene || pictureUrl(f.file, download) ? <FileThumb file={f.file} className="tile-picture" /> : <span className="tile-doc"><Icon name="doc" size={32} /></span>}
                <span className="tile-name">{f.file.name}</span>
                <span className="tile-meta">{person(f.from).name} · <When iso={f.at} /></span>
              </button>
            </li>
          ))}
        </ul>
      ) : (
        <div className="list-empty">{typeof empty === 'string' ? <p>{empty}</p> : empty}</div>
      )}
      {context.menu}
      {/* Only made-up pictures are described yet: real ones wait for the vision model. */}
      {items.some(f => f.file.caption) && (
        <p className="gallery-foot">
          <ModelNote job="vision" what="Pictures described" />
        </p>
      )}
    </div>
  )
}

/** Shows a conversation in Mail, opening Mail first if it was closed. */
function useShowThread() {
  const desk = useDesk()
  const publish = usePublish()
  return (id: string) => {
    askForThread(id)
    desk.open('mail')
    publish(SHOW_THREAD, { id })
  }
}

export function PersonPage() {
  const [route] = useWindowRoute()
  const threads = useThreads()
  const showThread = useShowThread()
  const p = person(route || 'tess')
  useSavedPeople(true)
  const theirs = threads
    .filter(t => !binned(t) && t.messages.some(m => m.from === p.id || m.to.includes(p.id)))
    .sort(newestFirst)
  const files = filesIn(theirs).filter(f => f.from === p.id)
  const colleagues = p.org ? PEOPLE.filter(q => q.org === p.org && q.id !== p.id) : []
  const desk = useDesk()

  return (
    <div className="person">
      <header className="person-head">
        {/* A logo: of all their mail, the Trash's too, as one there may be what only claims to be from them. Their photo:
            the page stands for the person, so it is the one in your contacts, whatever their mail says (#481). */}
        <Avatar id={p.id} size={64} picture={pictureOf(threads, p.id)} photo={contactPhoto(p.id)} />
        <div>
          <h1>{p.name}</h1>
          <p>{[p.role, p.org].filter(Boolean).join(' · ')}</p>
          <p className="person-email">{p.email}</p>
        </div>
      </header>
      <section>
        <h2>Conversations</h2>
        <ul className="person-threads">
          {theirs.map(t => (
            <li key={t.id}>
              <button type="button" onClick={() => showThread(t.id)}>
                <span>{t.subject}</span>
                <time><When iso={latest(t)} /></time>
              </button>
            </li>
          ))}
        </ul>
      </section>
      {files.length > 0 && (
        <section>
          <h2>Files from {p.name.split(' ')[0]}</h2>
          <ul className="gallery-grid small">
            {files.map(f => (
              <li key={f.file.id}>
                <button type="button" className="tile" onClick={() => showThread(f.thread.id)} title={f.file.caption}>
                  {f.file.scene || f.file.kind === 'photo' ? <FileThumb file={f.file} className="tile-picture" /> : <span className="tile-doc"><Icon name="doc" size={28} /></span>}
                  <span className="tile-name">{f.file.name}</span>
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}
      {colleagues.length > 0 && (
        <section>
          <h2>Also at {p.org}</h2>
          <ul className="person-colleagues">
            {colleagues.map(c => (
              <li key={c.id}>
                <button type="button" onClick={() => desk.open('person', { route: c.id })}>
                  <Avatar id={c.id} size={24} photo={contactPhoto(c.id)} />
                  {c.name}
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}
    </div>
  )
}

/** Replies the draft button writes. Stand-ins for Qwen3 4B, which would read the thread. */
const DRAFTS: Record<string, string> = {
  't-agent':
    'Hi Noah, Priya,\n\nHappy with retries in the runtime, and with per-run caps living next to the budget settings. Three tries and 60 s total sounds right to start; let us log every retry so we can tune it.\n\nGo ahead with the PR.\n\nAlex',
  't-banksia': 'Hi Tess,\n\nThank you! I will send the approved-occupant forms for each adult tonight. See you Saturday at 10:15.\n\nKind regards,\nAlex',
  't-ride': 'Count me in, Kai. Sam, a lift at 5:15 would be great, thanks!\n\nAlex',
  't-tax': 'Hi Ada,\n\nI will have the December invoices and the laptop receipt to you by Friday.\n\nThanks,\nAlex',
}

/** Why a forward's text isn't there; [files]: its files aren't either (they come once its text has, but stay when the person deletes it). */
const noTextWords = (why: NoText | 'left', files: boolean): string => ({
  unreachable: `Mail couldn’t get the text of the message you’re forwarding${files ? ', or any files on it' : ''}. Check your internet connection.`,
  gone: `The message you’re forwarding is no longer in Mail, so its text${files ? ' and any files on it' : ''} can’t be included.`,
  refused: `The mail server no longer gives the text of the message you’re forwarding, so it can’t be included${files ? ', nor can any files on it' : ''}.`,
  left: `The text of the message you’re forwarding isn’t included${files ? ', nor are any files on it' : ''}.`,
})[why]

/** Where a forward's text goes, while it isn't there: that it is coming, or why not and what the person can do. */
function ForwardedText({ noText, files, waiting, onLoad, onWait, onSend }: { readonly noText: NoText | 'left' | null; readonly files: boolean; readonly waiting: boolean; readonly onLoad: () => void; readonly onWait: () => void; readonly onSend: () => void }) {
  if (!noText) {
    return (
      <>
        <Spinner size="small" showLabel label={waiting ? 'Getting the forwarded text. Your message will be sent once it’s here.' : 'Getting the forwarded text'} />
        {waiting && <Button size="small" onClick={onWait}>Don’t send yet</Button>}
      </>
    )
  }
  return (
    <>
      <span role="status">{noTextWords(noText, files)}</span>
      {noText !== 'refused' && <Button size="small" onClick={onLoad}>{noText === 'left' ? 'Include it' : 'Try again'}</Button>}
      <Button size="small" onClick={onSend}>Send without it</Button>
    </>
  )
}

/** What a message lacks, asked about before it goes: a subject, words of the person's own, or both. */
type Blank = 'subject' | 'nothing' | 'empty'

/** What it lacks, with no subject in [about] and [nothing] written; null: it lacks neither. */
export const blankness = (about: string, nothing: boolean): Blank | null =>
  nothing ? (about.trim() ? 'nothing' : 'empty') : about.trim() ? null : 'subject'

/** One of From's choices by a value of its own, as two accounts may have the same address. */
const fromKey = (c: { readonly account: string; readonly address: string }) => `${c.account} ${c.address}`

/** The question, as Apple Mail asks of a missing subject. */
export const blankWords = (blank: Blank): string =>
  blank === 'empty' ? 'Send this message with no subject and nothing written?'
    : blank === 'nothing' ? 'Send this message with nothing written?'
      : 'This message has no subject. Send it anyway?'

/** A draft in its window, or asked about at Send, for less than this can't have been sent from another device since (ms). */
const SENT_FRESH_MS = 60_000

/** What is said of a draft changed (or deleted) on another device as it is sent: [latest], its newer version can be opened; [noBcc], its Bcc was never read. */
const versionWords = (latest: boolean, noBcc: boolean) =>
  [
    latest ? 'Open the latest version to check who it goes to, or send this version as it is here.' : 'You can send this version as it is here. Check who it goes to first.',
    ...(noBcc ? ['Mail couldn’t read who was in Bcc, so they aren’t included.'] : []),
  ].join(' ')

/** How long files no draft names are surely still kept: the service lets them go after a day (its OutgoingFiles). */
const UNNAMED_MS = 12 * 3600_000

/** Said below what is written while the draft is too large to keep (#445): the service's limit (MOST_DRAFT_BYTES). */
export const TOO_LARGE = 'This draft is too large to save: it has over 10 MB of text. Shorten it, or attach the long part as a file.'
/**
 * Said as Send is pressed on one too large to send. Its text goes twice, as words and as they look, so one that can still
 * be saved may be too large to send.
 */
export const TOO_LARGE_TO_SEND = 'Not sent. This message has too much text to send. Shorten it, or attach the long part as a file.'
/** Asked as its window closes then. */
export const CLOSE_TOO_LARGE = 'Mail can’t keep a draft with over 10 MB of text. If you close this window, what wasn’t saved will be lost.'
/**
 * Said below what is written while the account it goes from is signed out of (#864): nothing of it is kept, here or by the
 * service. [chooses]: whether From offers another account.
 */
export const noAccountWords = (chooses: boolean) => `This draft isn’t being saved: Mail is signed out of its account. ${chooses ? 'Choose another account in From to keep it.' : 'To keep it, sign in to that account again in Settings.'}`
/** Asked as its window closes then. */
export const CLOSE_NO_ACCOUNT = 'Mail is signed out of its account. If you close this window, what you wrote will be lost.'

export function Compose() {
  const [route] = useWindowRoute()
  const id = useWindowId()
  const desk = useDesk()
  const toast = useToast()
  // Reopened from the Outbox (Undo Send, or Edit on one not sent): the message as it was, with its sendId and tries.
  const [restored] = useState(() => (route.startsWith('outbox:') ? takenBack.get(route.slice(7)) : undefined))
  // A kept draft opened again (at start, or from Drafts): as it was saved.
  const [kept] = useState(() => {
    const id = draftIdOf(route)
    return id ? drafts.get(id) : undefined
  })
  // A draft made elsewhere (in the account's Drafts, #43), opened from the Drafts place: as it was written there. Saved
  // once it is changed, naming it, so the service adopts it rather than keeping two.
  const [elsewhere] = useState(() => {
    const id = serverDraftOf(route)
    const made = draftFromElsewhere(id, id ? messageHolding(id) : undefined)
    // As Compose's editor holds it, its styling let go of: sent or saved unchanged, it goes as it is here (`asOpened`, below).
    return made && { ...made, html: toHTML(fromHTML(editorLines(made.html))) }
  })
  // The route it was first opened with ("reply:<thread>"): a draft saves it, to open again as the same reply.
  const [firstRoute] = useState(() => restored?.route ?? kept?.route ?? elsewhere?.route ?? originalRoute(route))
  const { mode, threadId: named, account: startFrom, to: writeTo, message: forwards, without, junk } = composeRoute(firstRoute)
  // Re-rendered as the store changes, so the original's body is quoted once it has loaded.
  useThreads()
  // The thread a forward's draft names may have gone, its message filed on another device: the conversation it was begun
  // in may hold it still, under another id. The one holding it, when only one does, as [loadForwarded] looks in both.
  const isForwarded = (m: Message) => m.id === forwards || m.messageId === forwards
  const begunIn = forwards && kept?.threadId ? conversationById(kept.threadId, startFrom, undefined, junk) : undefined
  const namedIn = begunIn && conversationById(named, startFrom, undefined, junk)
  const threadId = begunIn && (!namedIn || (!namedIn.messages.some(isForwarded) && begunIn.messages.some(isForwarded))) ? kept!.threadId : named
  // The conversation as the reader showed it: a reply answers its newest message, whichever thread holds it.
  const whole = conversationById(threadId ?? null, mode === 'new' ? null : startFrom, undefined, junk)
  const thread = whole && withoutDrafts(whole)
  // Who a reply goes to (Reply all fills Cc too, #272): worked out once, as the window opens.
  const [answerTo] = useState(() => replyRecipients(mode, thread))
  const [to, setTo] = useState(() => restored?.message.to ?? kept?.to ?? elsewhere?.to ?? (writeTo || answerTo.to))
  const [subject, setSubject] = useState(() => restored?.message.subject ?? kept?.subject ?? elsewhere?.subject ?? replySubject(mode, thread))
  // Cc always shows (#269), as in Apple Mail: To, Cc and Subject, and Bcc when wanted.
  // A message taken back from the Outbox with no one in Cc keeps none: its Cc was emptied, not never filled.
  const [cc, setCc] = useState(() => (restored ? (restored.message.cc ?? '') : (kept?.cc ?? elsewhere?.cc ?? answerTo.cc)))
  /*
   * Bcc (#254), as in Apple Mail: its field is hidden until wanted (View › Show Bcc field, its key, or Add Bcc on Cc's
   * label line), and shows whenever the message has Bcc people, so no one is sent to unseen. It can't be hidden
   * while it holds someone. The service sends to them in the envelope only, never in a header those it goes to get.
   */
  const [bcc, setBcc] = useState(() => restored?.message.bcc ?? kept?.bcc ?? elsewhere?.bcc ?? '')
  const [bccShown, setBccShown] = useState(bcc !== '')
  /*
   * A draft made elsewhere's Bcc isn't kept by the sync: read from its server as it opens (draftBcc). Until it has been,
   * the message isn't sent, as it could go without them; `gone`: its server no longer has it, so whom it was Bcc'd to
   * can't be known. A kept draft opened from one, closed before that read was answered (or kept before #254: #257),
   * names it still (`bccFrom`), and reads it as it opens again; gone then, Send asks what became of it (`versionAsked`).
   */
  const bccFrom = SOURCE !== 'service' ? null : elsewhere ? serverDraftOf(route) : kept?.bccFrom || null
  const [bccRead, setBccRead] = useState<'reading' | 'read' | 'failed' | 'gone'>(bccFrom ? 'reading' : 'read')
  // The read whose answer counts: the last asked.
  const bccAsk = useRef(0)
  // Read (a save reads this, made before the read's answer renders): the draft no longer names whose Bcc to read.
  const bccDone = useRef(!bccFrom)
  // Why it couldn't be read, when its account has to be signed in to again (#364).
  const bccSignIn = useRef<string | null>(null)
  const readBcc = async () => {
    if (!bccFrom) return null
    const ask = ++bccAsk.current
    setBccRead('reading')
    const got = await draftBcc(bccFrom)
    if (ask !== bccAsk.current) return null
    bccSignIn.current = got !== null && typeof got === 'object' ? got.signIn : null
    if (got === null || got === 'gone' || typeof got === 'object') {
      setBccRead(got === 'gone' ? 'gone' : 'failed')
      return got
    }
    if (got) {
      // Anyone typed in meanwhile stays, after them; one there already isn't put in twice.
      setBcc(now => {
        const there = readField(now).emails
        const theirs = readField(got).emails.filter(e => !there.includes(e))
        return [...theirs, ...(now.trim() ? [now] : [])].join(', ')
      })
      setBccShown(true)
    }
    bccDone.current = true
    setBccRead('read')
    // Kept with them, and as read: not read again, so one taken out of Bcc after stays out. Not once the window has
    // closed, been sent or discarded: kept closed then, naming it still, it reads it as it opens again.
    if (changed.current && !finished.current) save()
    return got
  }
  useEffect(() => {
    void readBcc()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])
  // The title bar says which message this is, beside New Message, Reply or Forward: with several open, or a draft opened
  // again, the name alone doesn't (HIG §3, a window's note).
  useWindowNote(subject.trim() || undefined)
  // A Compose window restored at launch opens before the mail has loaded: fill To, Cc and Subject once its thread
  // comes, leaving anything already typed in them.
  const filled = useRef(Boolean(thread || restored || kept || elsewhere))
  useEffect(() => {
    if (!thread || filled.current) return
    filled.current = true
    const { to: replyTo, cc: replyCc } = replyRecipients(mode, thread)
    setTo(now => now || replyTo)
    setCc(now => now || replyCc)
    setSubject(now => now || replySubject(mode, thread))
  }, [thread, mode])
  const [drafting, setDrafting] = useState(false)
  const [drafted, setDrafted] = useState(false)
  const body = useRef<EditorHandle>(null)

  const replying = mode === 'reply' || mode === 'replyAll'
  // A draft opened again: the message it names, or (a reply, or one saved before they did) the newest as it was last written.
  const newestThen = (t: Thread) => (forwards ? t.messages.find(isForwarded) : kept ? t.messages.findLast(m => Date.parse(m.at) <= kept.modifiedAt) : t.messages.at(-1))
  // A reply's own thread is the one holding the message it answers: a conversation's newest may be another account's.
  // None of this changes once its conversation is here: the message it answers may be filed or deleted elsewhere (its
  // conversation then gone from here, or holding others only) or followed by another, while To stays as it opened.
  const opened = useRef<{ readonly answers?: string; readonly answered?: Message; readonly account?: string; readonly last?: Message; readonly lastIn?: string } | null>(null)
  if (thread && !opened.current) {
    const answering = replying ? answeredMessage(thread) : undefined
    const last = newestThen(thread)
    opened.current = { answers: answering?.id, answered: answering, account: (answering && accountHolding(answering.id)) ?? thread.account, last, lastIn: last && messageHolding(last.id)?.thread.id }
  }
  // A forward's message may come after another thread of its conversation (#371): its draft then names it, with its text in it.
  if (thread && mode === 'forward' && opened.current && !opened.current.last) {
    const last = newestThen(thread)
    if (last) opened.current = { ...opened.current, last, lastIn: messageHolding(last.id)?.thread.id }
  }
  // Quoted: the conversation up to the message that was its newest then (or that one's copy in another account).
  const isLast = (m: Message) => {
    if (forwards) return isForwarded(m)
    // Read as it is asked: a forward's text may be asked for before its conversation is here ([load]).
    const last = opened.current?.last
    return m.id === last?.id || Boolean(m.messageId && m.messageId === last?.messageId)
  }
  const upTo = thread?.messages.findIndex(isLast) ?? -1
  const namedRoute = mode === 'forward' && opened.current?.last ? forwardRoute(firstRoute, opened.current.last, opened.current.lastIn) : firstRoute
  const original = quotedOriginal(mode, thread && { ...thread, messages: thread.messages.slice(0, upTo + 1) }, fullDate)

  // Replying before the original's body has loaded (real mail): load it, and quote it below what is there once it comes.
  // Again as its threads come: a Compose window restored at launch opens before the mail has loaded.
  const toLoad = threadId ? (conversationById(threadId, mode === 'new' ? null : startFrom, undefined, junk)?.members ?? [threadId]).join('\n') : ''
  useEffect(() => {
    if (toLoad && SOURCE === 'service') for (const id of toLoad.split('\n')) void loadBodies(id)
  }, [toLoad])
  const draftId = useRef(restored?.message.draft ?? kept?.id ?? crypto.randomUUID())
  const changed = useRef(Boolean(restored || kept))
  // Its files (sendFiles.ts): those it was kept with, or went to the Outbox with. A new forward's are the message's, below.
  const [files] = useState(() => {
    const list = sendFiles.open(draftId.current, restored?.message.attachments ?? kept?.attachments ?? elsewhere?.attachments ?? [])
    // One kept without its text has none of them yet, though it doesn't say so: once sent (below), or by an older Mail.
    if (mode === 'forward' && !restored && (!kept || without)) list.forwards = true
    return list
  })
  const rows = useSyncExternalStore(files.subscribe, () => files.rows)
  // A forward's text (below): in the message, or why not (`left`: a draft kept without it), or on its way.
  const keptWithout = mode === 'forward' && kept !== undefined && (without || !holdsForwarded(kept.html))
  const [textIn, setTextIn] = useState(mode !== 'forward' || (!keptWithout && (original !== '' || Boolean(restored || kept))))
  // A reply's quote: in it, or not yet (#140). Its draft says so, and has the quote put below what was written as it is
  // opened again; Send neither waits for it nor asks.
  // Its text here as it opens: it opens with the quote in it, as a new reply does. Not once Send was pressed on it: it
  // may have gone as it is.
  const [quotedNow] = useState(() => (replying && kept && without && !kept.sendId && original ? withOriginal(kept.html, original) : null))
  const [quoteIn, setQuoteIn] = useState(!replying || quotedNow !== null || (restored || kept ? !without : elsewhere !== undefined || original !== ''))
  const keptRoute = replying ? (quoteIn ? quotedRoute(firstRoute) : withoutText(opened.current?.last ? forwardRoute(firstRoute, opened.current.last, opened.current.lastIn) : firstRoute)) : textIn ? namedRoute : withoutText(namedRoute)
  const [noText, setNoText] = useState<NoText | 'left' | null>(keptWithout ? 'left' : null)
  const [fetching, setFetching] = useState(false)
  // Its files being asked for, its text here already; or they couldn't be, and the person chooses.
  const [looking, setLooking] = useState(false)
  const [unknown, setUnknown] = useState(false)
  // Send pressed before the text was here: it goes once it is. `told`: what the person had read isn't included.
  const [waiting, setWaiting] = useState(false)
  const waits = useRef(false)
  waits.current = waiting
  const told = useRef('')
  // Send without it was pressed, and waits only for files.
  const goWithout = useRef(false)
  // That wait, in the Outbox's log (#664): every way it starts and ends goes through this.
  const [sendWait] = useState(() => composeWait(() => sendId.current))
  // One written before, here or elsewhere, holds its quote already, or was left without one. A reply kept before it came
  // still gets it, unless Send was pressed on it.
  const quoted = useRef(kept && !quoteIn && !kept.sendId ? false : original !== '' || Boolean(restored || kept || elsewhere))
  // A reply still to quote a message that isn't here: older than the first pages, as Mail starts. Asked for by its thread (#368),
  // though another of its conversation is here, and by the one the reply was begun from, which may hold it now (above).
  useEffect(() => {
    if (SOURCE !== 'service' || !replying || upTo >= 0 || quoted.current) return
    for (const id of new Set([named, kept?.threadId])) if (id) void loadDraft(id)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])
  // The quote coming in is not the person's change: the draft isn't saved for it.
  const quoting = useRef(false)
  useEffect(() => {
    const editor = body.current
    if (!original || quoted.current || !editor) return
    quoted.current = true
    quoting.current = true
    try {
      const add = appendOriginal(editor.view.state, original)
      // Undo takes a reply's quote back, but a forwarded text only goes when the person deletes it.
      editor.view.dispatch(mode === 'forward' ? add.setMeta('addToHistory', false) : add)
    } finally {
      quoting.current = false
    }
    setQuoteIn(true)
    setTextIn(true)
    setNoText(null)
    // What was written before it came is a draft already: kept with it, so it isn't opened again without.
    if (changed.current) save()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [original, noText])

  /** The message forwarded, in its conversation as it is then. */
  const forwarded = (t: Thread) => (opened.current ? t.messages.find(isLast) : newestThen(withoutDrafts(t)))
  /*
   * A forward never goes without the forwarded text unasked (#86): while that text loads Compose says so, and Send waits
   * for it; when it can't be had, the person sends without it or tries again. A draft kept before the text came says it
   * isn't there, and asks. One from the Outbox went, or was to go, as the person chose.
   */
  // Where that message may be: the thread the draft names, and the one it was begun from, though only one is here (#371).
  const forwardedIn = [...new Set(forwards ? [named, kept?.threadId] : [threadId])].filter(id => id != null)
  const load = () => {
    quoted.current = false
    setNoText(null)
    setFetching(true)
    void (forwardedIn.length ? loadForwarded(forwardedIn, startFrom, forwarded, fetch, junk) : Promise.resolve('gone' as const)).then(why => {
      setFetching(false)
      // Come meanwhile another way (the service said it had it): it is in the message.
      if (!quoted.current) setNoText(why)
    })
  }
  useEffect(() => {
    if (!textIn && !noText) load()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])
  useEffect(() => {
    if (!waiting || (!goWithout.current && (fetching || (!textIn && !noText)))) return
    const ready = textIn || goWithout.current
    // With its text not to be had, the person is asked what to do at once, whatever files are still on their way.
    if (ready && filesComing()) return
    setWaiting(false)
    if (ready) send(goWithout.current)
    else {
      sendWait.end('noText')
      toast.show({ message: 'Not sent. Mail couldn’t get the text of the message you’re forwarding.', tone: 'bad' })
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [waiting, fetching, textIn, noText, rows, looking, unknown])
  // A new forward starts with the original's files on it, once its text is here and they are known. Those in its text
  // too, but for the small ones (`pictures`, below): the quote is words alone.
  const addTheirs = (theirs: readonly Attachment[]) => {
    const full = files.addReceived(theirs)
    if (full) setProblem(full)
    if (changed.current) save()
  }
  const lookForFiles = () => {
    const theirs = thread?.messages[upTo]?.attachments
    if (theirs || SOURCE !== 'service') return addTheirs(theirs ?? [])
    setUnknown(false)
    setLooking(true)
    void (forwardedIn.length ? loadForwardedFiles(forwardedIn, startFrom, forwarded, fetch, junk) : Promise.resolve(null)).then(found => {
      setLooking(false)
      // Sent, discarded or closed meanwhile (its draft looks again when it is opened), or left out.
      if (finished.current || !files.forwards) return
      if (found) addTheirs(found)
      else setUnknown(true)
    })
  }
  useEffect(() => {
    if (files.forwards && textIn && !fetching) lookForFiles()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [textIn, fetching])
  const filesComing = () => files.coming || looking || (textIn && files.forwards && !unknown)
  // Where the text goes: just below what is written, in the editor's own box.
  const [editorBox, setEditorBox] = useState<HTMLElement | null>(null)
  useEffect(() => setEditorBox(body.current?.view.dom.parentElement ?? null), [])
  // A forward kept with none of the original's files: removed, or written in a Mail from before they went with it. Not
  // once the person has attached one of them again, as its name says.
  const theirFiles = thread?.messages[upTo]?.attachments ?? []
  const theirs = theirFiles.length
  const small = thread?.messages[upTo]?.pictures ?? []
  const missing = notAmong([...theirFiles, ...small], rows)
  const noneOfTheirs = theirs > 0 && kept && !kept.attachments.length && !files.forwards && theirFiles.every(f => missing.includes(f))
  // The original's small pictures, which aren't among its files, as most are logos: said, and attached if wanted (#149).
  // Not while a file its draft named is still to be looked for: it may be one of them.
  const pictures = mode === 'forward' && textIn && !files.forwards && !rows.some(r => r.id && !r.file) ? small.filter(p => missing.includes(p)) : []
  // A draft made elsewhere that says more than Compose can hold: it stays as it is, and this is a second one.
  // As its draft was kept when this window opened: one taken back from the Outbox has it too.
  const [draftThen] = useState(() => kept ?? drafts.get(draftId.current))
  const apart = (elsewhere ?? draftThen)?.apart === true
  const leftOut = apart ? 'Some of this draft can’t be shown here and won’t be sent. Mail leaves the original in Drafts.' : mode === 'forward' && textIn ? [
    ...((thread?.messages[upTo]?.body.length ?? 0) >= TEXT_KEPT ? ['Only the first 100,000 characters of the forwarded message’s text are included.'] : []),
    ...(noneOfTheirs ? [theirs === 1 ? 'The forwarded message’s attachment isn’t included.' : 'The forwarded message’s attachments aren’t included.'] : []),
    ...(pictures.length ? [pictures.length === 1 ? 'A small picture in the forwarded message’s text isn’t included.' : `${pictures.length} small pictures in the forwarded message’s text aren’t included.`] : []),
  ].join(' ') : ''

  const draft = () => {
    setDrafting(true)
    // Whoever the reply answers, not someone who has written since; no name when it answers no one, or that message isn't here.
    const answered = thread?.messages.find(m => m.id === inReplyTo)
    // A pause like a small local model's: the draft streams in, above the quote.
    // The prototype's own threads have written drafts; real mail gets the stand-in, in the account's own name.
    const text =
      (SOURCE === 'fake' && thread && DRAFTS[thread.id]) ||
      standInDraft(answered ? (SOURCE === 'fake' ? person(answered.from).name : answered.fromName) : null, SOURCE === 'fake' ? 'Alex' : accountNamed(from, senders)?.name)
    // Only the draft's own place changes (streamDraft: what is typed above the quote, and the quote, stay), and
    // one Undo takes the whole draft back.
    const editor = body.current
    if (!editor) {
      setDrafting(false)
      return
    }
    const writing = streamDraft(editor.view)
    let i = 0
    const timer = window.setInterval(() => {
      i += 6
      if (editor.view.isDestroyed) {
        window.clearInterval(timer)
        return
      }
      // Stops, keeping what is there, once the person types in the draft.
      const done = i >= text.length
      const writes = done ? writing.finish(text) : writing.show(text.slice(0, i))
      if (writes && !done) return
      window.clearInterval(timer)
      setDrafting(false)
      setDrafted(true)
    }, 16)
  }

  /*
   * From: a new message or a forward chooses any address of any account; a reply goes from the account its conversation
   * is in (its headers come from that mailbox), so from one of that account's own (#275), fixed when it has only the one.
   */
  const accounts = useAccounts()
  const senders = SOURCE === 'service' ? (accounts?.accounts.filter(canSendFrom) ?? []) : []
  const [chosen, setChosen] = useState<string | null>(() => restored?.message.account ?? kept?.account ?? null)
  // One opened again goes from the account it was written from (kept with its draft, or its Outbox entry), as it
  // answers the message it was written to; one begun elsewhere, from the account it was in.
  const threadAccount = asWritten(restored?.message.account ?? kept?.account ?? (replying ? elsewhere?.account : null), opened.current?.account)
  // The message it answers, as when it was written if it was (a kept draft, one from the Outbox, or one begun elsewhere),
  // and never one in another account than it goes from, which couldn't send it.
  const answers = (opened.current?.account ?? null) === threadAccount ? opened.current?.answers : null
  const inReplyTo = replying ? asWritten(restored?.message.inReplyTo ?? kept?.inReplyTo ?? elsewhere?.inReplyTo, answers) : null
  const from = fromAccount({ replying, threadAccount, chosen, startFrom, senders: senders.map(accountName) })
  const fromMenu = fromChoices(senders, replying ? from : null, accounts?.accounts)
  // The account it was to go from is signed out of: another is the person's to choose, though only one is left (#840). Shown from then on.
  const chooses = useRef(false)
  const noAccount = Boolean(from && accounts && !accountNamed(from, accounts.accounts))
  if (!replying && senders.length && noAccount) chooses.current = true
  /*
   * The address it goes from: the one chosen, or kept with it as it was written, while the account still has it; a new
   * reply starts from the one its message was sent to, though its account can't send now (it goes once it can); else the
   * account's own. With the account's addresses not known (the accounts not read yet, or it can't send now), one
   * kept stays: saved or sent then, it isn't lost.
   */
  const wrote = restored?.message ?? kept ?? elsewhere
  const [chosenAddress, setChosenAddress] = useState<string | null>(() => wrote?.fromAddress ?? null)
  const wanted = chosenAddress ?? (replying && !wrote ? answersFrom(opened.current?.answered, fromChoices(accounts?.accounts ?? [], from)) : null)
  const fromChoice = fromMenu.find(c => c.account === from && c.address === wanted) ?? fromMenu.find(c => c.account === from)
  const address = fromChoice ? fromChoice.address : wanted
  const fromAddress = from && address !== addressOf(from) ? address : null
  const shownAs = (name: string) => {
    const a = accountNamed(name, accounts?.accounts)
    return a ? accountShown(a, accounts?.accounts) : addressOf(name)
  }
  /** Whose an address is when it's someone else's; and which account sends it, when two have it, as they'd look the same. */
  const fromHelp = (c: { readonly account: string; readonly address: string; readonly theirs: boolean }) =>
    c.theirs ? { description: `Someone else’s address. ${shownAs(c.account)} can send as it.` }
    // Two accounts at one address: the label says whose each is.
    : c.address === addressOf(c.account) && shownAs(c.account) !== c.address ? {}
    : fromMenu.filter(x => x.address === c.address).length > 1 ? { description: `Sent by ${shownAs(c.account)}.` }
    : {}
  const fromLabel = (c: { readonly account: string; readonly address: string; readonly theirs?: boolean }) => {
    // Whose it is, as the service names it (Accounts.nameOf): the account it goes from, else another that has it.
    const all = accounts?.accounts ?? []
    const has = (a: (typeof all)[number]) => a.email === c.address || Boolean(a.aliases?.includes(c.address))
    const name = c.theirs ? null : (all.find(a => accountName(a) === c.account && has(a)) ?? all.find(a => a.email === c.address) ?? all.find(has))?.name
    // Two accounts at one address (#840): whose this one is.
    const its = accountNamed(c.account, all)
    const whose = its?.email === c.address ? accountShown(its, all).slice(c.address.length) : ''
    return (name ? `${name} <${c.address}>` : c.address) + whose
  }

  // This message's send id, kept through Undo and every retry, so the service sends it once (OnceOutbox).
  const sendId = useRef(restored?.message.sendId ?? kept?.sendId ?? crypto.randomUUID())

  /*
   * The draft (drafts.ts): saved a second after each change the person makes, and at once as the window closes. A
   * reply left as it opened is no draft: nothing is saved until something is changed. One opened again is kept until
   * it is sent or discarded.
   */
  // Sent or discarded (or its window closed): closing the window then leaves the draft to the Outbox, or deleted.
  const finished = useRef(false)
  const asOpened = restored?.message.html ?? quotedNow ?? kept?.html ?? elsewhere?.html ?? null
  const html = useRef(asOpened)
  // What the editor made of it as it opened (double spaces and spaces at a line's end go): nothing the person changed,
  // so until they do the body is as it was, and the service doesn't take it for changed since an earlier try.
  const reopened = useRef<string>(undefined)
  // And what a new one opened with (the original it quotes) is its body until it changes: closed with only To or
  // Subject changed, it is saved once the editor has gone.
  useEffect(() => {
    if (asOpened !== null) reopened.current ??= body.current?.html()
    else html.current ??= body.current?.html() ?? null
  }, [asOpened])
  /** The body as the editor holds it; null with no editor. */
  const written = (): string | null => {
    const now = body.current?.html() ?? null
    return now !== null && now === reopened.current ? asOpened : now
  }
  // Send pressed (now, or before it was kept): the draft carries its send id, so sending it after a restart is a retry.
  const pressedSend = useRef(Boolean(restored || kept?.sendId))
  /*
   * Opened from a draft another app made (#347): Send asks its server whether that is still the version read here, as
   * whom it goes to may have changed. Mail's own changes to it are none. Each save names it, so a draft opened again, or
   * taken back from the Outbox, does before the service has answered for it.
   */
  const [madeElsewhere] = useState(() => {
    if (SOURCE !== 'service') return null
    return (elsewhere ? serverDraftOf(route) : (draftThen?.openedFrom ?? draftThen?.server)) ?? bccFrom
  })
  // Its Message-ID as it was read: the sync puts its newer version in its place, found by this.
  const [madeAs] = useState(() => (elsewhere && madeElsewhere ? messageHolding(madeElsewhere)?.message.messageId : undefined))
  const fields = useRef<Omit<DraftInput, 'html' | 'attachments' | 'sendId'>>(null as unknown as Omit<DraftInput, 'html' | 'attachments' | 'sendId'>)
  fields.current = {
    id: draftId.current,
    account: from,
    fromAddress,
    kind: mode,
    route: keptRoute,
    threadId: kept?.threadId ?? threadId ?? null,
    inReplyTo,
    to,
    cc,
    bcc,
    subject,
    open: true,
    modifiedAt: 0,
    server: draftThen?.server ?? elsewhere?.server ?? null,
    ...(draftThen?.serverFiles || elsewhere?.serverFiles ? { serverFiles: true } : {}),
    ...(madeElsewhere ? { openedFrom: madeElsewhere } : {}),
    ...(apart ? { apart } : {}),
    bccFrom: bccDone.current ? '' : (bccFrom ?? ''),
  }
  // Read when saved: the body as the editor holds it then (typing in it doesn't re-render), else as it last changed,
  // and the send id once Send is pressed (Send saves before Compose renders again).
  const now = liveDraft(fields, () => ({ html: written() ?? html.current ?? '', attachments: files.ids(), sendId: pressedSend.current ? sendId.current : null }))
  /** The files of a draft made elsewhere, left as it opened for hours: named by no draft here, the service may have let them go. */
  const [openedAt] = useState(() => Date.now())
  const lookForUnnamed = () => {
    if (elsewhere && !changed.current && Date.now() - openedAt > UNNAMED_MS) files.lookAgain()
  }
  /** The person changed something: saved a second after the last change, as it is then (`now`, read when saved). */
  const save = () => {
    lookForUnnamed()
    changed.current = true
    drafts.change(draftId.current, now)
  }
  /**
   * A file has come: named in the draft at once, as the service lets go of one nothing names for a day. Not the
   * person's change by itself: a forward otherwise left as it opened goes as its window closes.
   */
  const nameFiles = () => {
    drafts.change(draftId.current, now)
    return drafts.flush(draftId.current)
  }
  // Opened from Drafts: in a window again, so it is opened again at the next start.
  useEffect(() => {
    files.start()
    watchFiles()
    drafts.opened(draftId.current)
    if (kept && !kept.open) save()
    // Closing the window keeps what was written, in Drafts; a window closed with nothing in it leaves none.
    return () =>
      drafts.closing(draftId.current, () => {
        toast.dismiss(removedToast)
        if (finished.current) return
        finished.current = true
        // Left as it opened: no draft, so a forwarded file on its way isn't wanted.
        if (!changed.current) {
          // A draft made elsewhere is in Drafts still; a forward left so isn't, so nothing is said of it.
          if (asksVersion.current || (elsewhere && waits.current)) toast.show({ message: 'Not sent. The message is in Drafts.' })
          if (drafts.get(draftId.current)) void drafts.remove(draftId.current)
          return sendFiles.drop(draftId.current)
        }
        // Not with its account signed out of (#864): it isn't kept, as the person was told before closing it.
        if ((waits.current || asksVersion.current) && !noAccountNow.current) toast.show({ message: 'Not sent. The message is in Drafts.' })
        const last = now()
        if (isBlank(last)) void drafts.remove(last.id)
        else {
          drafts.change(last.id, () => ({ ...last, open: false }))
          // Still too large to keep (#445), closed as the person chose: what the service has of it stays.
          void drafts.flush(last.id).then(() => drafts.leaveUnsaved(last.id))
        }
        leaveFiles()
      })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [])

  /*
   * Attaching: the button, the menu's Attach files…, a drop anywhere on the window, or a paste in the body.
   */
  const form = useRef<HTMLFormElement>(null)
  const picker = useRef<HTMLInputElement>(null)
  const attachButton = useRef<HTMLButtonElement>(null)
  /** Why something given wasn't attached; and what is read out of files that came, or didn't. */
  const [problem, setProblem] = useState<string | null>(null)
  const [said, setSaid] = useState('')
  const removedToast = `removed:${draftId.current}`
  const attach = (given: readonly File[], why: string | null = null, unnamed = false) => {
    const taken = files.rows.map(r => r.name)
    const named = given.map(file => {
      const name = unnamed ? pastedName(file, taken) : file.name
      taken.push(name)
      return { file, name }
    })
    const full = files.add(named)
    setProblem([why, full].filter(Boolean).join(' ') || null)
  }
  const choose = () => {
    // Chosen in a Mac's own menu bar, its press reaches the page just after it (main.cjs).
    const open = () => picker.current?.click()
    if (navigator.userActivation?.isActive === false) setTimeout(open, 50)
    else open()
  }
  useCommand(Commands.attachFiles, choose)
  const over = useFileDrop(form, data => {
    const received = receivedDropped(data)
    if (received) return setProblem(files.addDragged(received))
    const { files: dropped, folders } = droppedFiles(data)
    attach(dropped, folders)
  })
  const came = useRef<string[]>([])
  const watchFiles = () =>
    files.watch((what, row) => {
      if (what === 'changed') {
        // The same words said again are then read out again.
        setSaid('')
        return save()
      }
      if (row && row.state !== 'kept') setSaid(`${row.name}: ${row.error}`)
      if (what === 'looked') return
      if (row?.state === 'kept') {
        // One made elsewhere and left as it opened is no draft of this computer's: kept, it would be taken over, and closed, deleted there.
        if (!elsewhere || changed.current) void nameFiles()
        came.current.push(row.name)
      } else if (changed.current) save()
      if (files.coming || !came.current.length) return
      setSaid(came.current.length === 1 ? `${came.current[0]} is attached.` : `${came.current.length} files are attached.`)
      came.current = []
    })
  /*
   * Too large to keep (#445): said below what is written, until a change fits. Closing the window then would lose what
   * isn't saved, so it asks first, Cancel the default, as closing Mail with messages in the Outbox does.
   */
  const tooLarge = useTooLarge(drafts, draftId.current)
  const [closeAsked, setCloseAsked] = useState(false)
  const closeAnyway = useRef(false)
  // Nor is one whose account is signed out of (#864): asked about too. Signed in to again, it is saved as it is then.
  const noAccountNow = useRef(noAccount)
  // So is one no account was chosen for, which goes from another once its own is gone: what was saved of it went with that.
  // Every account it went from: it may have moved before, as its own was refused, and that one be signed out of later.
  const wentFrom = useRef(new Set<string>())
  const unkept = useRef(false)
  useEffect(() => {
    noAccountNow.current = noAccount
    if (from) wentFrom.current.add(from)
    for (const was of wentFrom.current) {
      if (!accounts || accountNamed(was, accounts.accounts)) continue
      wentFrom.current.delete(was)
      unkept.current = true
    }
    if (!unkept.current || !from || noAccount) return
    unkept.current = false
    if (finished.current || !(changed.current || (!elsewhere && files.rows.length))) return
    // Its files went with what was saved of it, unless this save came first: looked for once it is answered, and kept again.
    void nameFiles().then(() => {
      if (!finished.current) files.lookAgain(true)
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [noAccount, from, accounts])
  /** Why closing the window asks: what it was as it did, as the account may come back meanwhile. */
  const [closeWhy, setCloseWhy] = useState<'large' | 'account'>('large')
  useEffect(() => {
    if (!id) return
    // Measured as closing saves it, so one written just now, not yet tried, asks too.
    return guardClose(id, () => {
      if (finished.current || closeAnyway.current || !changed.current) return true
      const last = now()
      const why = noAccountNow.current && !isBlank(last) ? 'account' : drafts.tooLargeToSave(draftId.current, { ...last, open: false }) ? 'large' : null
      if (!why) return true
      setCloseWhy(why)
      setCloseAsked(true)
      return false
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [id])
  /** The window closes, its message kept: a file on its way still comes, and one that can't is said. */
  const leaveFiles = () =>
    sendFiles.leave(draftId.current, row => {
      const about = fields.current.subject.trim()
      toast.show({ message: `“${row.name}” isn’t attached to your draft${about ? ` “${about}”` : ''}. ${row.error}`, tone: 'bad' })
    })
  const removeFile = (row: Row) => {
    const putBack = files.remove(row.key)
    setProblem(null)
    if (!putBack) return
    toast.show({
      id: removedToast,
      message: `“${row.name}” removed.`,
      action: {
        label: 'Undo',
        onSelect: () => {
          toast.dismiss(removedToast)
          putBack()
          setTimeout(() => {
            if (!document.activeElement || document.activeElement === document.body) focusFile(form.current, row.key)
          })
        },
      },
    })
  }
  // The most the account's files may be together: asked as the first is attached, and again as From changes.
  const [limit, setLimit] = useState<number | null>(null)
  const any = rows.length > 0
  useEffect(() => {
    if (!any) return
    let live = true
    setLimit(null)
    void sendFiles.limit(from).then(bytes => live && setLimit(bytes))
    return () => {
      live = false
    }
  }, [any, from])
  const room = limitWords(rows, limit, from && shownAs(from))
  // "See attached" with no file on it: asked before it goes. Send anyway answers it for this message, taken back too.
  const [asking, setAsking] = useState(false)
  const [blankAsked, setBlankAsked] = useState<Blank | null>(null)
  /** Whether the person's own words speak of a file, a new message's subject among them. */
  const speaks = (about: string, doc: Parameters<typeof ownWords>[0]) => speaksOfFiles(`${mode === 'new' ? about : ''}\n${ownWords(doc)}`)
  const [before] = useState(() => Boolean(restored && !restored.message.attachments && speaks(restored.message.subject, fromHTML(restored.message.html))))
  const answered = useRef(before)
  // Opened from a draft another app made (`madeElsewhere`): changed or gone there, and changed here too, the person
  // chooses: the newer version, or this one as this window shows it.
  const [versionAsked, setVersionAsked] = useState<{ readonly changed: boolean; readonly latest: string | null } | null>(null)
  const [checking, setChecking] = useState(false)
  // Kept a while, the draft may have been sent from another device meanwhile (#179): asked at Send, and the person when it may have.
  const [sentAsked, setSentAsked] = useState<SentElsewhere | null>(null)
  const sendAgain = useRef(false)
  const sentLooked = useRef(-Infinity)
  const showThread = useShowThread()
  const showSent = async ({ thread }: NonNullable<SentElsewhere['message']>) => {
    setSentAsked(null)
    await loadDraft(thread)
    if (threadById(thread)) showThread(thread)
    else toast.show({ message: 'Mail couldn’t open the sent message. Look for it in Sent.', tone: 'bad' })
  }
  // Send waits for the draft's server: whether it was changed, or its Bcc once its account may be signed in to again (#364).
  const asksVersion = useRef(false)
  const versionKnown = useRef(false)
  const sendNow = useRef<(without?: boolean) => void>(() => {})
  /** The newer version to open once this window has gone. */
  const replacedBy = useRef<string>(undefined)
  useEffect(() => () => {
    const latest = replacedBy.current
    if (latest) setTimeout(() => openComposer(serverDraftRoute(latest)))
  }, [])
  const openLatest = (latest: string) => {
    setVersionAsked(null)
    // Changed, this window stays, beside the newer version. Left as it opened, it goes first: opened before it has gone,
    // the newer version could be given this very window, still showing whom the old one went to.
    if (changed.current || !id) return openComposer(serverDraftRoute(latest))
    replacedBy.current = latest
    desk.close(id)
  }
  /*
   * A message with no subject, or nothing written, is asked about before it goes (#230), Cancel the default: one press
   * can't send an empty message. What a reply quotes was written by someone else; a forward's message is what it sends.
   * Sent anyway, the answer holds for this message, taken back too.
   */
  const blankOf = (about: string, doc: Parameters<typeof ownWords>[0], withFiles: boolean) =>
    blankness(about, mode !== 'forward' && !withFiles && !ownWords(doc).trim())
  const [blankBefore] = useState(() => Boolean(restored && blankOf(restored.message.subject, fromHTML(restored.message.html), Boolean(restored.message.attachments?.length))))
  const answeredBlank = useRef(blankBefore)
  const dontSend = () => {
    sendWait.end('calledOff')
    setWaiting(false)
    body.current?.focus()
  }
  // Send waited here, then didn't go: a question asked once it could was answered Cancel, or Compose said why not (#664).
  useEffect(() => {
    if (!waiting && !checking && !asking && !blankAsked && !sentAsked && !versionAsked) sendWait.end('calledOff')
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [waiting, checking, asking, blankAsked, sentAsked, versionAsked])
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => () => void sendWait.end('closed'), [])

  /*
   * An entry in To, Cc or Bcc that isn't an email address (letters typed, no one taken) is said beside its field as Send is
   * pressed, read by the service's own rule (addresses.ts), and the window stays, the keyboard in that field at the
   * end of the entry, so the list of people comes for it again (#235). Changing the entry lifts what was said.
   */
  const toField = useRef<AddressFieldHandle>(null)
  const ccField = useRef<AddressFieldHandle>(null)
  const bccField = useRef<AddressFieldHandle>(null)
  const [notAddresses, setNotAddresses] = useState<{ readonly to: readonly string[]; readonly cc: readonly string[]; readonly bcc: readonly string[]; readonly told: number }>({ to: [], cc: [], bcc: [], told: 0 })
  /** What is said of [field] once it reads [value]: the entries named still not addresses. */
  const lift = (field: 'to' | 'cc' | 'bcc', value: string) =>
    setNotAddresses(was => {
      if (!was[field].length) return was
      const bad = readField(value).bad
      return { ...was, [field]: was[field].filter(entry => bad.includes(entry)) }
    })
  useEffect(() => {
    if (!notAddresses.told) return
    const [field, bad] = notAddresses.to.length ? [toField.current, notAddresses.to] : notAddresses.cc.length ? [ccField.current, notAddresses.cc] : [bccField.current, notAddresses.bcc]
    const entry = bad[0]
    if (!field || entry === undefined) return
    // The keyboard there already (Send's key pressed in the field): no focus to read the field's words with, so said.
    if (field.hasFocus()) setSaid(notAddressWords(bad))
    // On its token, which says what is wrong with it (#671); one not a token yet, at the end of the text.
    field.focusEntry(entry)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [notAddresses.told])

  /** The message as it would go now. */
  const outgoing = () => ({
    to,
    ...(cc.trim() ? { cc } : {}),
    ...(bcc.trim() ? { bcc } : {}),
    subject,
    text: body.current?.text() ?? '',
    html: written() ?? html.current ?? '',
    sendId: sendId.current,
    draft: draftId.current,
    ...(files.rows.length ? { attachments: files.kept() } : {}),
    ...(inReplyTo ? { inReplyTo } : {}),
    ...(from ? { account: from } : {}),
    ...(fromAddress ? { fromAddress } : {}),
  })

  /*
   * Send closes the window: the message waits in the Outbox, with Undo, and goes from there (outbox.ts), so
   * nothing holds this window open while it is sent. Undo, or Edit on one not sent, reopens it here as it was.
   */
  const send = (without = false) => {
    // Sent, or discarded, already: a second press of its key on the way out sends nothing more.
    if (finished.current) return
    /** Send was pressed, and waits: its sound is the press's, so it plays now, not as the message goes to the Outbox. */
    const wait = () => {
      const onTheirWay = files.rows.filter(r => r.state === 'coming').length
      sendWait.start(coming ? 'the forwarded text' : files.coming ? `${onTheirWay === 1 ? '1 file' : `${onTheirWay} files`} still being fetched or uploaded` : 'the list of the forwarded message’s files')
      playSound('sent')
      told.current = leftOut
      setWaiting(true)
    }
    const coming = !textIn || fetching
    if (waiting && (filesComing() || (coming && !without))) return
    const refuse = (message: string) => {
      sendWait.end('refused')
      toast.show({ message, tone: 'bad' })
    }
    // Before any question: what is asked of the message comes once it can go to everyone in it.
    // A draft made elsewhere whose Bcc isn't known yet: it could go without them.
    // Gone from its server: what became of it is asked below.
    if (bccRead !== 'read' && bccRead !== 'gone') {
      if (bccRead === 'reading') return refuse('Not sent yet. Mail is still reading who this draft goes to in Bcc. Try again in a moment.')
      const notRead = 'Not sent. Mail couldn’t read who this draft goes to in Bcc just now. Try again in a moment.'
      const signIn = bccSignIn.current
      const asking = readBcc()
      if (!signIn) return refuse(notRead)
      // Said once it is asked again, as the person may have signed in since.
      asksVersion.current = true
      setChecking(true)
      void asking.then(got => {
        asksVersion.current = false
        if (finished.current) return
        setChecking(false)
        if (got === '') return refuse('Not sent yet. Mail has now checked this draft’s Bcc. You can send it now.')
        refuse(bccDone.current ? 'Not sent yet. Mail has now read who this draft goes to in Bcc. Check them, then send.' : bccSignIn.current ? `Not sent. ${bccSignIn.current}` : notRead)
      })
      return
    }
    // Which address of yours its message was sent to isn't known yet: it would go from the account's own (#275).
    if (SOURCE === 'service' && replying && !wrote && !accounts) {
      // Asked again, as a read of them that failed isn't made again by itself.
      void refreshAccounts()
      return refuse('Not sent yet. Mail is still getting your accounts. Try again in a moment.')
    }
    const toRead = readField(to)
    const ccRead = readField(cc)
    const bccEntries = readField(bcc)
    if (toRead.bad.length || ccRead.bad.length || bccEntries.bad.length) {
      sendWait.end('refused')
      setNotAddresses(was => ({ to: toRead.bad, cc: ccRead.bad, bcc: bccEntries.bad, told: was.told + 1 }))
      return
    }
    // Someone in To, Cc or Bcc is enough, as in Apple Mail (#248, #254). No one in any (nothing typed, or commas alone:
    // someone taken, then deleted, leaves ", "): not sent, as the service would say once closed, and the window stays.
    if (!recipients(to, cc, bcc).length) return refuse(noOneWords({ bcc: bccShown }))
    // Every file listed goes, or nothing does. Said at once, whatever else is on its way (#158).
    const not = files.rows.filter(r => r.state !== 'kept' && r.state !== 'coming')
    if (not.length) {
      const again = not.every(r => r.again)
      refuse(`Not sent. ${not.length === 1 ? `“${not[0]!.name}” isn’t attached. ${again ? 'Try it again, or remove it' : 'Remove it'}` : `${not.length} files aren’t attached. ${again ? 'Try them again, or remove them' : 'Remove them'}`}, then send.`)
      return
    }
    if (room?.over) return refuse(`Not sent. ${room.words}`)
    // One whose Send was pressed before, without the text, goes so again.
    if (coming && !without && !(noText === 'left' && kept?.sendId)) {
      if (noText === 'left') return refuse('Not sent. Choose Include it or Send without it.')
      goWithout.current = false
      wait()
      if (noText) load()
      return
    }
    goWithout.current = coming
    if (!waiting) lookForUnnamed()
    if (filesComing()) return wait()
    if (textIn && files.forwards) return refuse('Not sent. Mail couldn’t find out what files are on the message you’re forwarding. Try again, or leave them out.')
    // The service would refuse it, with this window closed (#454).
    if (overLimit(JSON.stringify(outgoing()))) return refuse(TOO_LARGE_TO_SEND)
    const blank = body.current ? blankOf(subject, body.current.view.state.doc, files.rows.length > 0) : null
    if (blank && !answeredBlank.current) {
      setBlankAsked(blank)
      return
    }
    if (!files.rows.length && !answered.current && body.current && speaks(subject, body.current.view.state.doc)) {
      setAsking(true)
      return
    }
    // Written a while ago (kept, or not sent from the Outbox), it may have gone from another device since (#179). Not known, it goes.
    if (SOURCE === 'service' && !sendAgain.current && (kept || restored || Date.now() - openedAt > SENT_FRESH_MS) && Date.now() - sentLooked.current > SENT_FRESH_MS) {
      if (asksVersion.current) return
      asksVersion.current = true
      setChecking(true)
      const versionAnswered = versionKnown.current
      void draftSentElsewhere(draftId.current).then(sent => {
        // Its window has gone, if only just: it is finished with a moment later, and says it wasn't sent.
        if (finished.current || !form.current) return
        asksVersion.current = false
        setChecking(false)
        if (!sent) {
          sentLooked.current = Date.now()
          // Send this version, pressed after a while, was the answer to what is asked next: not asked again.
          versionKnown.current = versionAnswered
          sendNow.current(without)
          versionKnown.current = false
          return
        }
        setWaiting(false)
        setSentAsked(sent)
      })
      return
    }
    // Opened from a draft made elsewhere: sent only if that one is still as it was read, or the person says so (#347).
    if (madeElsewhere && !versionKnown.current) {
      if (asksVersion.current) return
      asksVersion.current = true
      setChecking(true)
      void draftAsOpened(draftId.current, madeElsewhere, madeAs).then(async answer => {
        const signIn = answer && 'signIn' in answer ? answer.signIn : null
        const now = answer && 'same' in answer ? answer : null
        // The newer version opens in this window's place, when nothing was changed in this one.
        const latest = now && !now.same && now.latest ? now.latest : null
        const filesKnown = !latest || (await loadDraft(latest.thread))
        asksVersion.current = false
        if (finished.current) return
        setChecking(false)
        if (signIn) return refuse(`Not sent. ${signIn}`)
        if (!now) return refuse('Not sent. Mail couldn’t check whether this draft was changed on another device. Try again in a moment.')
        if (now.same) {
          versionKnown.current = true
          sendNow.current(without)
          // Asked again at the next press, if this one asked something else first.
          versionKnown.current = false
          return
        }
        setWaiting(false)
        if (!filesKnown) return refuse('Not sent. This draft was changed on another device, and Mail couldn’t find out what files are on it now. Try again in a moment.')
        const newest = latest && messageHolding(latest.id)?.message
        // One with more files than a message can have can't be opened here (mailWindow.tsx).
        const here = newest && newest.loaded !== false && (newest.attachments?.length ?? 0) <= MOST_FILES ? latest.id : null
        if (here && !changed.current) {
          openLatest(here)
          return refuse('Not sent. This draft was changed on another device. Check who it goes to, then send.')
        }
        setVersionAsked({ changed: now.changed || here !== null, latest: here })
      })
      return
    }
    if (!waiting) playSound('sent')
    if (waiting && leftOut && leftOut !== told.current) toast.show({ message: leftOut })
    takenBack.delete(sendId.current)
    // Kept as it was sent, open, until the send succeeds: Mail stopping before then opens it again at the next start.
    finished.current = true
    pressedSend.current = true
    html.current = written() ?? html.current
    // The draft names the files the message does: the service removes it once sent only if they say the same.
    files.forwards = false
    drafts.change(draftId.current, now)
    void drafts.flush(draftId.current)
    const waited = sendWait.end('queued')
    outbox.add(
      {
        message: outgoing(),
        route: keptRoute,
        // A message to Cc or Bcc alone is shown by who it goes to there.
        toShown: fieldShown(to) || fieldShown(cc) || fieldShown(bcc),
        tries: restored?.tries ?? triesBefore(kept),
      },
      { bytes: files.rows.reduce((sum, r) => sum + (r.bytes ?? 0), 0), ...(waited === undefined ? {} : { waited }) },
    )
    // The Outbox has them now, and gives them back with the message.
    sendFiles.drop(draftId.current)
    if (id) desk.close(id)
  }

  sendNow.current = send

  // Message › Send and its key (#234): what pressing Send does, the same questions and all.
  // It reads To, Cc and Bcc, so an address half typed in one is made a token first, as typed (#671): by the menu, which
  // never takes the keyboard, by its key, and by the host's menu.
  useCommand(Commands.send, () => send(), { enabled: !waiting && !checking, endsEditing: true })

  /** Shows the Bcc field, the keyboard in it; or hides it, when it holds no one (a comma left is no one). */
  const showBcc = (on: boolean) => {
    if (!on && readField(bcc).emails.length + readField(bcc).bad.length > 0) return
    setBccShown(on)
    if (on) setTimeout(() => bccField.current?.focus())
    else {
      if (bcc) {
        setBcc('')
        lift('bcc', '')
        save()
      }
      if (bccField.current?.hasFocus()) ccField.current?.focus()
    }
  }
  const bccHolds = readField(bcc).emails.length + readField(bcc).bad.length > 0
  // View › Show Bcc field and its key: off while the field holds someone, as hiding it would hide them.
  useCommand(Commands.bccField, () => showBcc(!bccShown), { enabled: !(bccShown && bccHolds) })
  useEffect(() => {
    if (!id) return
    setBccFieldShown(id, bccShown)
  }, [id, bccShown])
  useEffect(() => () => {
    if (id) setBccFieldShown(id, false)
  }, [id])
  /** A token's Move to: the other fields shown, Bcc shown first if it isn't (#671). */
  const moveTo = (from: 'to' | 'cc' | 'bcc'): readonly MoveTo[] => [
    ...(from !== 'to' ? [{ label: 'To', add: (e: readonly string[]) => toField.current?.add(e) }] : []),
    ...(from !== 'cc' ? [{ label: 'Cc', add: (e: readonly string[]) => ccField.current?.add(e) }] : []),
    ...(from !== 'bcc' ? [{
      label: 'Bcc',
      add: (e: readonly string[]) => {
        if (bccField.current) return bccField.current.add(e)
        setBcc(was => fieldOf([...entriesOf(was), ...e]))
        setBccShown(true)
        save()
      },
    }] : []),
  ]
  const bccHint = (
    <Button
      size="small"
      intent="quiet"
      className="compose-bcc-hint"
      title={`Show the Bcc field (${formatShortcut(BCC_KEY)}), also in View`}
      aria-keyshortcuts={bccKeyNamed()}
      onClick={() => showBcc(true)}
    >
      Add Bcc
    </Button>
  )

  return (
    <form
      ref={form}
      className="compose"
      onPasteCapture={e => {
        if (!(e.target as Element).closest('.compose-body')) return
        const pasted = pastedFiles(e.clipboardData)
        if (!pasted.files.length) return
        e.preventDefault()
        e.stopPropagation()
        attach(pasted.files, null, !pasted.named)
      }}
      onSubmit={e => {
        e.preventDefault()
        send()
      }}
      // Return in a field never sends (#230), though Send is the form's own button: the browser would press it. Send is
      // its button, nothing else.
      onKeyDown={e => {
        if (e.key === 'Enter' && e.target instanceof HTMLInputElement && !e.nativeEvent.isComposing && e.keyCode !== 229) e.preventDefault()
      }}
    >
      <div className="compose-fields">
        {from && (fromMenu.length > 1 || senders.length > 1 || chooses.current) && (
          fromMenu.length < 2 && !chooses.current ? (
            // Fixed, so shown as text rather than a field that looks as if it could be typed in.
            <div className="desk-field" role="group" aria-label="From">
              <span className="desk-label" aria-hidden="true">From</span>
              <span>{fromLabel({ account: from, address: address ?? addressOf(from) })}</span>
              <span className="desk-help">A reply goes from the account its conversation is in.</span>
            </div>
          ) : (
            <PopUpButton
              label="From"
              value={fromChoice ? fromKey(fromChoice) : null}
              onChange={v => {
                const c = fromMenu.find(x => fromKey(x) === v)!
                setChosen(c.account)
                setChosenAddress(c.address)
                save()
              }}
              options={fromMenu.map(c => ({ value: fromKey(c), label: fromLabel(c), ...fromHelp(c) }))} />
          )
        )}
        <div className="compose-address">
          <AddressField
            ref={toField}
            label="To"
            value={to}
            onChange={v => {
              setTo(v)
              lift('to', v)
              save()
            }}
            placeholder="name@example.com"
            error={notAddresses.to.length ? notAddressWords(notAddresses.to) : undefined}
            moveTo={moveTo('to')}
          />
        </div>
        <div className="compose-address">
          <AddressField
            ref={ccField}
            label="Cc"
            value={cc}
            onChange={v => {
              setCc(v)
              lift('cc', v)
              save()
            }}
            error={notAddresses.cc.length ? notAddressWords(notAddresses.cc) : undefined}
            moveTo={moveTo('cc')}
          />
          {!bccShown && bccHint}
        </div>
        {bccShown && (
          <div className="compose-address">
            <AddressField
              ref={bccField}
              label="Bcc"
              value={bcc}
              onChange={v => {
                setBcc(v)
                lift('bcc', v)
                save()
              }}
              error={notAddresses.bcc.length ? notAddressWords(notAddresses.bcc) : undefined}
              moveTo={moveTo('bcc')}
            />
          </div>
        )}
        <TextField
          label="Subject"
          value={subject}
          onChange={e => {
            setSubject(e.target.value)
            save()
          }}
        />
        <AttachedFiles
          rows={rows}
          limit={room}
          problem={problem}
          waiting={waiting && (textIn || goWithout.current)}
          unknown={unknown}
          onLook={() => {
            lookForFiles()
            body.current?.focus()
          }}
          onLeaveOut={() => {
            files.forwards = false
            setUnknown(false)
            save()
            body.current?.focus()
          }}
          onWait={dontSend}
          onRemove={removeFile}
          onAgain={row => files.again(row.key)}
          attach={attachButton}
        />
        <span className="visually-hidden" role="status">{said}</span>
      </div>
      <Editor
        ref={body}
        labelHidden
        label="Message"
        placeholder="Write your message"
        initial={restored ? { html: restored.message.html } : kept ? { html: quotedNow ?? kept.html } : elsewhere ? { html: elsewhere.html } : startingBody('', original)}
        onChange={() => {
          html.current = written()
          if (!quoting.current) save()
        }}
        autoFocus={Boolean(thread || restored || kept || elsewhere)}
        className="compose-body"
      />
      {editorBox && (!textIn || leftOut || tooLarge || noAccount) && createPortal(
        <div className="compose-note" data-missing={!textIn || undefined}>
          {!textIn && (
            <ForwardedText
              noText={noText}
              files={files.forwards}
              waiting={waiting && !goWithout.current}
              onLoad={() => {
                load()
                body.current?.focus()
              }}
              onWait={dontSend}
              onSend={() => send(true)}
            />
          )}
          {leftOut && <span role="status">{leftOut}</span>}
          {tooLarge && <span role="status">{TOO_LARGE}</span>}
          {noAccount && <span role="status">{noAccountWords(!replying && senders.length > 0)}</span>}
          {pictures.length > 0 && !apart && (
            <Button
              size="small"
              onClick={() => {
                setProblem(files.addReceived(pictures))
                save()
                body.current?.focus()
              }}
            >
              {pictures.length === 1 ? 'Attach it' : 'Attach them'}
            </Button>
          )}
        </div>,
        editorBox,
      )}
      <div className="compose-foot">
        <input
          ref={picker}
          type="file"
          multiple
          hidden
          aria-label="Files to attach"
          onChange={e => {
            const chosen = [...(e.target.files ?? [])]
            // The same file can be chosen again.
            e.target.value = ''
            if (chosen.length) attach(chosen)
          }}
        />
        <Button ref={attachButton} icon={<Icon name="paperclip" />} onClick={choose}>Attach files…</Button>
        {modelDoes('draft') && thread && mode !== 'forward' && (
          <span className="compose-ai">
            <Button size="small" intent="quiet" icon={<Icon name="sparkle" />} onClick={draft} disabled={drafting}>
              {drafting ? 'Drafting…' : drafted ? 'Draft again' : 'Draft a reply'}
            </Button>
            {(drafting || drafted) && <ModelNote job="draft" what={drafting ? 'Writing' : 'Drafted'} />}
          </span>
        )}
        <span className="grow" />
        <Button
          onClick={() => {
            // The draft goes with it, as Apple Mail's Delete Draft, with Undo (it is then kept in Drafts).
            finished.current = true
            if (changed.current && !isBlank(now())) {
              // A file on its way still comes, for Undo to bring back.
              deleteDraft(now(), toast, undefined, 'Draft discarded.', 'Discard draft')
              leaveFiles()
            } else {
              void drafts.remove(draftId.current)
              sendFiles.drop(draftId.current)
            }
            if (id) desk.close(id)
          }}
        >
          Discard
        </Button>
        {/*
          * Not the default button, in the accent: Return doesn't press it (#230), and the accent says it does (HIG §6,
          * "Return performs it"). Its key is said where it is pressed, and in Message › Send.
          */}
        <Button type="submit" icon={<Icon name="sent" />} disabled={waiting || checking} title={`Send (${formatShortcut(SEND_KEY)})`} aria-keyshortcuts={sendKeyNamed()}>Send</Button>
      </div>
      {over && <DropSign />}
      <Sheet
        open={asking}
        onDismiss={() => setAsking(false)}
        title="No file is attached"
        description="Your message says something is attached, but there is no file on it."
        actions={
          <>
            <Button onClick={() => setAsking(false)}>Cancel</Button>
            <Button
              onClick={() => {
                answered.current = true
                setAsking(false)
                send(goWithout.current)
              }}
            >
              Send anyway
            </Button>
          </>
        }
      />
      <Sheet
        open={sentAsked !== null}
        onDismiss={() => setSentAsked(null)}
        title="This may have been sent already"
        description={sentAsked?.message ? 'A message that looks like this draft is in Sent. Sending this one could send it twice.' : 'Another device sent an earlier version of it. Sending this one could send it twice.'}
        actions={
          <>
            {/* First, so focus starts on it: Return never sends it again. */}
            <Button intent={sentAsked?.message ? undefined : 'default'} onClick={() => setSentAsked(null)}>Cancel</Button>
            <Button
              onClick={() => {
                setSentAsked(null)
                sendAgain.current = true
                send(goWithout.current)
              }}
            >
              Send anyway
            </Button>
            {sentAsked?.message && <Button intent="default" onClick={() => void showSent(sentAsked.message!)}>Show sent message</Button>}
          </>
        }
      />
      <Sheet
        open={versionAsked !== null}
        onDismiss={() => setVersionAsked(null)}
        title={versionAsked?.changed ? 'This draft was changed on another device' : 'This draft was changed or deleted on another device'}
        description={versionWords(versionAsked?.latest != null, bccRead === 'gone')}
        actions={
          <>
            {/* First, so focus starts on it: Return never sends this version. */}
            <Button intent={versionAsked?.latest ? undefined : 'default'} onClick={() => setVersionAsked(null)}>Cancel</Button>
            <Button
              onClick={() => {
                setVersionAsked(null)
                // Its Bcc can't be read any more, and the person knows: not asked for again.
                bccDone.current = true
                setBccRead('read')
                versionKnown.current = true
                send(goWithout.current)
                versionKnown.current = false
              }}
            >
              Send this version
            </Button>
            {versionAsked?.latest && <Button intent="default" onClick={() => openLatest(versionAsked.latest!)}>Open latest version</Button>}
          </>
        }
      />
      <Sheet
        open={closeAsked}
        onDismiss={() => setCloseAsked(false)}
        title={closeWhy === 'large' ? 'This draft is too large to save' : 'This draft isn’t saved'}
        description={closeWhy === 'large' ? CLOSE_TOO_LARGE : CLOSE_NO_ACCOUNT}
        actions={
          <>
            {/* First, so focus starts on it, and the default: Return never loses what is written. */}
            <Button
              intent="default"
              onClick={() => {
                setCloseAsked(false)
                body.current?.focus()
              }}
            >
              Cancel
            </Button>
            {/* Destructive: what wasn't saved goes, with no Undo (HIG §6). */}
            <Button
              intent="destructive"
              onClick={() => {
                setCloseAsked(false)
                closeAnyway.current = true
                if (id) desk.close(id)
              }}
            >
              Close anyway
            </Button>
          </>
        }
      />
      <Sheet
        open={blankAsked !== null}
        onDismiss={() => setBlankAsked(null)}
        title={blankAsked === 'subject' ? 'No subject' : 'Nothing written'}
        description={blankWords(blankAsked ?? 'empty')}
        actions={
          <>
            {/* First, so focus starts on it, and the default: Return cancels. */}
            <Button
              intent="default"
              onClick={() => {
                setBlankAsked(null)
                setWaiting(false)
                body.current?.focus()
              }}
            >
              Cancel
            </Button>
            <Button
              onClick={() => {
                answeredBlank.current = true
                setBlankAsked(null)
                send(goWithout.current)
              }}
            >
              Send
            </Button>
          </>
        }
      />
    </form>
  )
}
