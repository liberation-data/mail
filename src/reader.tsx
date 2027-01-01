import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import type { MouseEvent } from 'react'
import { Button, menuAction, useContextMenu, useDesk, useTextScale } from '@liberation-data/desk/react'
import type { MenuItem } from '@liberation-data/desk/react'
import { ConversationSummary } from './conversationSummary'
import { calledIn, person, ME } from './data'
import type { Message, Thread } from './data'
import { Drawn } from './drawn'
import { Icon } from './icons'
import { askFirst, LinkAlert } from './junk'
import { MessageInvite } from './inviteBanner'
import { showWords } from './citedWords'
import { edgeOf, heedGestures, keepPlace, settlePlace } from './readingPlace'
import { JUNK_SANDBOX, passKeys, SANDBOX, setMailTextScale, srcdoc, whenParsed } from './mailHtml'
import { opensWith } from './quotes'
import { letFilesFall } from './sendFiles'
import { PlainBody } from './plainView'
import { inReadingOrder, useLoadImages, useNewestFirst } from './readingPrefs'
import { loadBodies, loadStarts, SOURCE } from './source'
import { modelDoes } from './models'
import { accountHolding, canMoveBack, canSplit, MOVE_BACK_LABEL, picturesOf, placeOf, rowThreads, SPLIT_LABEL, threadById, threadsShowing } from './store'
import { Avatar, Commands, FileThumb, fullDate, MODELS, ModelNote, snippet, useLatest, When } from './ui'
import { openQuickLook } from './quickLook'
import { SenderName, SentFrom, useBrands, useSenderClaim } from './senderCard'
import type { CardActions } from './senderCard'
import type { Brands } from './senderCheck'
import { useCommand } from '@liberation-data/desk/react'

/*
 * One conversation, read top to bottom. Earlier messages fold to a line each; the newest, and any unread,
 * open. A long thread starts with a summary, and says which model wrote it. Real mail's bodies come from the
 * service as the thread opens (the snippet shows meanwhile); HTML mail is shown in a sandboxed frame (MailHtml).
 */

/**
 * A message's HTML, in a frame that runs nothing and loads nothing from the web (see mailHtml.ts). Pictures from the
 * web wait for Load images, as Apple Mail's privacy default does; in Junk they never load ([onLink], what its links are
 * given to, is there for those alone: junk.tsx). The frame grows to fit what it shows.
 */
function MailHtml({ html, remote, leaving, onLink }: { readonly html: string; readonly remote: boolean; readonly leaving: boolean; readonly onLink?: ((href: string) => void) | undefined }) {
  const always = useLoadImages()
  const [asked, setImages] = useState(false)
  const images = !onLink && (always || asked)
  const link = useLatest(onLink)
  const sandbox = onLink ? JUNK_SANDBOX : SANDBOX
  const [height, setHeight] = useState(80)
  const frame = useRef<HTMLIFrameElement>(null)
  const doc = useMemo(() => srcdoc(html, { origin: location.origin, images }), [html, images])
  const observer = useRef<ResizeObserver | null>(null)
  useEffect(() => () => observer.current?.disconnect(), [])
  // Another conversation chosen (#520): once the click is drawn the frame is hidden, so neither its page nor a picture
  // still coming is laid out again while the next is drawn, and it goes with that one. Taken away with the click, or
  // hidden in its frame, it held up the list showing the click.
  const hidden = useRef(false)
  useEffect(() => {
    const f = frame.current
    if (!leaving) {
      // Back on show: fitted again, as what came while it was hidden (its pictures) was not.
      if (hidden.current) {
        hidden.current = false
        if (f) f.style.display = ''
        fit()
      }
      return
    }
    // After the next frame is drawn (a task queued in it runs after its paint).
    let t = 0
    const id = requestAnimationFrame(() => {
      t = window.setTimeout(() => {
        hidden.current = true
        if (f) f.style.display = 'none'
      })
    })
    return () => {
      cancelAnimationFrame(id)
      clearTimeout(t)
    }
  }, [leaving])
  const fit = () => {
    if (hidden.current) return
    const d = frame.current?.contentDocument
    // The height of everything shown, including what overflows a body of fixed height, and the page's own margin
    // around the body (its padding).
    if (d?.body) {
      const pad = d.documentElement.getBoundingClientRect().height - d.body.getBoundingClientRect().height
      setHeight(Math.max(40, Math.ceil(Math.max(d.body.getBoundingClientRect().height, d.body.scrollHeight) + Math.max(0, pad))))
    }
  }
  // The window's size and the page's zoom change the width its text has.
  useEffect(() => {
    const resized = () => settlePlace(scrollerOf(frame.current))
    window.addEventListener('resize', resized)
    return () => window.removeEventListener('resize', resized)
  }, [])
  useLayoutEffect(() => keepPlace(scrollerOf(frame.current)), [height])
  const attached = useRef<Document | null>(null)
  const scale = useTextScale()
  const sized = useRef(scale)
  const loaded = () => {
    const d = frame.current?.contentDocument
    if (d?.documentElement) {
      // Its text is about to change size; not as the page first comes, or each time something in it has loaded.
      if (d === attached.current && sized.current !== scale) settlePlace(scrollerOf(frame.current))
      sized.current = scale
      setMailTextScale(d, scale)
    }
    fit()
    if (!d?.body || d === attached.current) return
    attached.current = d
    if (frame.current) passKeys(d, frame.current)
    heedGestures(d, () => scrollerOf(frame.current))
    // In Junk, given to the window to ask about: the frame itself can open none.
    const press = (e: globalThis.MouseEvent) => link.current && askFirst(link.current)(e)
    d.addEventListener('click', press, true)
    d.addEventListener('auxclick', press, true)
    // A frame keeps its drops to itself too.
    letFilesFall(d)
    // Pictures arrive after the frame loads; each one may make it taller.
    for (const img of d.images) img.addEventListener('load', fit)
    observer.current?.disconnect()
    try {
      observer.current = new ResizeObserver(fit)
      observer.current.observe(d.body)
    } catch {
      observer.current = null
    }
  }
  // Fitted as soon as the page is parsed, not only at load, which waits for its pictures (whenParsed).
  // And again at a new text size, which makes its text taller.
  useEffect(() => (frame.current ? whenParsed(frame.current, loaded) : undefined), [doc, scale, sandbox])
  return (
    <>
      {remote && !images && !onLink && (
        <div className="remote-bar" role="note">
          <Icon name="photo" size={14} />
          <span>Pictures from the web are not loaded, so the sender can’t tell when you read this.</span>
          <Button size="small" onClick={() => setImages(true)}>Load images</Button>
        </div>
      )}
      <iframe
        // A new frame for each page (Load images), so whenParsed never takes the one it shows for the next; and as the
        // message goes to Junk or comes out, since a frame keeps the sandbox it was made with.
        key={`${sandbox} ${doc}`}
        ref={frame}
        className="mail-html"
        title="Message"
        sandbox={sandbox}
        referrerPolicy="no-referrer"
        srcDoc={doc}
        // Light, as the message is drawn on white: a frame is told its owner's scheme, and the window's dark one made
        // messages with dark styles of their own (Google Calendar's) use pale text on that white (#225).
        style={{ blockSize: height, colorScheme: 'light' }}
        onLoad={loaded}
      />
    </>
  )
}

/** The nearest ancestor that scrolls: the reader's pane. */
function scrollerOf(el: HTMLElement | null): HTMLElement | null {
  for (let e = el?.parentElement ?? null; e; e = e.parentElement) {
    const y = getComputedStyle(e).overflowY
    if ((y === 'auto' || y === 'scroll') && e.scrollHeight > e.clientHeight) return e
  }
  return null
}

function Body({ m, leaving, onLink }: { readonly m: Message; readonly leaving: boolean; readonly onLink?: ((href: string) => void) | undefined }) {
  if (m.html) return <MailHtml html={m.html} remote={Boolean(m.remoteImages)} leaving={leaving} onLink={onLink} />
  return (
    <div className={m.loaded === false ? 'message-text loading' : 'message-text'} aria-busy={m.loaded === false || undefined}>
      <PlainBody text={m.body} />
    </div>
  )
}

/**
 * A message's own menu (its ⋯ button), for conversation [t] as the reader shows it: Move to a new conversation, there
 * only when the conversation has more than one message, and unavailable for the first; Move back to the original
 * conversation, there only for a message in a conversation split off another (by the service, so after a reload too).
 * None when it has nothing.
 */
export function messageMenu(
  t: Thread,
  id: string,
  onSplit: (id: string) => void,
  onMoveBack?: (id: string) => void,
  movedBackable: (id: string) => boolean = canMoveBack,
): MenuItem[] {
  return [
    ...(t.messages.length > 1 ? [menuAction(SPLIT_LABEL, () => onSplit(id), { disabled: !canSplit(t, id) })] : []),
    ...(onMoveBack && movedBackable(id) ? [menuAction(MOVE_BACK_LABEL, () => onMoveBack(id))] : []),
  ]
}

/**
 * The message a Message menu command acts on in conversation [t]: [last], the one last clicked or focused in the
 * reader, while [t] shows it; else the newest.
 */
export function messageTarget(t: Thread, last: string | null): string | null {
  return last && t.messages.some(m => m.id === last) ? last : (t.messages.at(-1)?.id ?? null)
}

/**
 * A message's ⋯ button: its own menu, opened by a click, Return, Space, the Menu key or Shift+F10, focus back on it
 * after. From the keyboard the menu opens on its first item, as the Menu key opens it, so the focus is seen (HIG §2).
 */
function MessageMore({ items, from }: { readonly items: () => readonly MenuItem[]; readonly from: string }) {
  const context = useContextMenu({ items, label: `Actions for the message from ${from}` })
  return (
    <>
      <Button
        intent="quiet"
        size="small"
        className="message-more"
        aria-haspopup="menu"
        aria-expanded={context.open}
        aria-label={`More actions for the message from ${from}`}
        {...context.target}
        onKeyDown={e => {
          const opens = (e.key === 'Enter' || e.key === ' ') && !e.shiftKey && !e.altKey && !e.ctrlKey && !e.metaKey
          if (!opens) return context.target.onKeyDown(e)
          // As the Menu key: its preventDefault keeps the button's own click from opening it again.
          context.target.onKeyDown({ key: 'ContextMenu', shiftKey: false, currentTarget: e.currentTarget, preventDefault: () => e.preventDefault() } as typeof e)
        }}
        onClick={e => {
          // As a right-click on it, the menu under the button.
          const box = e.currentTarget.getBoundingClientRect()
          e.currentTarget.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true, clientX: box.left, clientY: box.bottom }))
        }}
      >
        ⋯
      </Button>
      {context.menu}
    </>
  )
}

/** A message's head: who it is from (with their address beside the name when the name misleads), to whom, when. */
function MessageHead({ m, isOpen, toggle, actions, brands, menu }: {
  readonly m: Message
  readonly isOpen: boolean
  readonly toggle: () => void
  readonly actions: CardActions
  readonly brands: Brands
  /** Its own menu's items, built as it opens; none: no ⋯ button. */
  readonly menu?: () => readonly MenuItem[]
}) {
  const claim = useSenderClaim(m, brands)
  // New message goes from the account this message came to, in a conversation that spans two.
  const account = accountHolding(m.id)
  const here: CardActions = account ? { ...actions, onNewMessage: address => actions.onNewMessage(address, account) } : actions
  const fromName = m.fromName ?? person(m.from).name
  const cc = new Set(m.cc ?? [])
  const names = (ids: readonly string[]) =>
    ids.map((id, i) => (
      <span key={id}>
        {i > 0 && ', '}
        <SenderName id={id} name={calledIn(m, id)} ofPerson actions={here} />
      </span>
    ))
  const to = m.to.filter(id => !cc.has(id))
  return (
    <div className="message-head" data-open={isOpen || undefined}>
      {/* The whole head opens and folds the message; the names on it open their cards, above it. */}
      <button type="button" className="message-toggle" aria-expanded={isOpen} aria-label={`${fromName}, ${fullDate(m.at)}`} onClick={toggle} />
      <Avatar id={m.from} size={36} {...(m.fromName ? { name: m.fromName } : {})} picture={m.picture} photo={m.photo} />
      <span className="message-who">
        <span className="message-from">
          {isOpen ? <strong><SenderName id={m.from} name={fromName} picture={m.picture} photo={m.photo} actions={here} claim={claim} /></strong> : <strong>{fromName}</strong>}
          {claim && <SentFrom address={person(m.from).email} />}
        </span>
        {isOpen ? (
          <span className="message-to">
            {m.toNobody ? (m.draft ? 'No recipients' : 'Undisclosed recipients') : to.length > 0 && <>To: {names(to)}</>}
            {to.length > 0 && cc.size > 0 && ' · '}
            {cc.size > 0 && <>Cc: {names([...cc])}</>}
          </span>
        ) : (
          <span className="message-snippet">{snippet(m)}</span>
        )}
      </span>
      <time dateTime={m.at} title={fullDate(m.at)}><When iso={m.at} /></time>
      {menu && <MessageMore items={menu} from={fromName} />}
    </div>
  )
}

/** The reader with no conversation: blank while the list's first row is on its way (`waiting`). */
export const ReaderEmpty = ({ waiting }: { waiting: boolean }) => (
  <div className="reader-empty">
    {!waiting && (
      <>
        <Icon name="inbox" size={40} />
        <p>No message selected</p>
      </>
    )}
  </div>
)

/** [then], with the keyboard in the list, as after Archive: the bar pressed goes, or stays for the next conversation, which Return would move too. */
const toList = (then: () => void) => (e: MouseEvent<HTMLElement>) => {
  e.currentTarget.closest('[data-desk-window]')?.querySelector<HTMLElement>('.list-pane [role="listbox"]')?.focus()
  then()
}

/** At the top of a conversation in Junk (#850): what Mail holds back there, and the way out. */
const JunkBar = ({ onInbox }: { readonly onInbox: () => void }) => (
  <div className="quiet-bar" role="group" aria-label="Junk">
    <Icon name="junk" />
    <p>In Junk: pictures from the web aren’t loaded, and links ask before they open.</p>
    <div className="quiet-bar-actions">
      <Button size="small" onClick={toList(onInbox)}>Not junk</Button>
    </div>
  </div>
)

/**
 * Why a conversation is in Quiet, in words, and the way out (#427): at the top of the reader, where it is opened on
 * purpose, rather than on every row of the list. Its buttons sit together at the end: Move to Inbox for this one, and
 * Always keep in Inbox for all its sender's mail, a rule (#428): with real mail it asks first, as that changes Gmail.
 */
export function QuietBar({ quiet, onInbox, onAlways }: { readonly quiet: NonNullable<Thread['quiet']>; readonly onInbox: () => void; readonly onAlways?: () => void }) {
  const kind = quiet === 'newsletter' ? 'a newsletter' : 'a notification'
  return (
    <div className="quiet-bar" role="group" aria-label="Quiet">
      <Icon name="quiet" />
      <p>{modelDoes('quiet') ? `In Quiet: ${MODELS.quiet} takes this for ${kind}.` : `In Quiet: Gmail files this as ${kind}.`}</p>
      <div className="quiet-bar-actions">
        {onAlways && <Button size="small" onClick={toList(onAlways)}>{SOURCE === 'service' ? 'Always keep in Inbox…' : 'Always keep in Inbox'}</Button>}
        <Button size="small" onClick={toList(onInbox)}>Move to Inbox</Button>
      </div>
    </div>
  )
}

export function Reader({
  thread,
  wasUnread,
  onReply,
  draft,
  onSplit,
  onMoveBack,
  onToInbox,
  onAlwaysInbox,
  actions,
  back,
  waiting = false,
  account = null,
  leaving = false,
}: {
  readonly thread: Thread | undefined
  /** Unread when it was chosen: choosing marks it read before it gets here. */
  readonly wasUnread?: boolean
  /**
   * Reply, Reply all or Forward from the reader's buttons: the conversation shown, which while another is chosen
   * (`leaving`, #520) is not yet the list's.
   */
  readonly onReply: (mode: 'reply' | 'replyAll' | 'forward', thread: Thread) => void
  /** It holds a draft made elsewhere (#43): opens it in Compose, saying so while its text is fetched. */
  readonly draft?: { readonly opening: boolean; readonly onOpen: () => void } | undefined
  /** Move to a new conversation, for a message: none, and the reader offers it nowhere. */
  readonly onSplit?: (id: string) => void
  /** Move back to the original conversation, for a message in a conversation split off another. */
  readonly onMoveBack?: (id: string) => void
  /** Move to Inbox, for a conversation in Quiet or Junk: none, and the reader shows no bar for it. */
  readonly onToInbox?: (t: Thread) => void
  /** Always keep in Inbox (#428): a rule for its sender; none where there is no one to make it about, or it is made. */
  readonly onAlwaysInbox?: (t: Thread) => void
  /** What a sender card's New message and Show mail from this sender do. */
  readonly actions: CardActions
  /** Opened from the media grid: a way back to it. */
  readonly back?: { readonly label: string; readonly onBack: () => void }
  /**
   * The list's rows are still on their way, and its first row will be shown once they come: blank, not "No message
   * selected", which would claim a state the window is about to leave (the list beside it says it is loading).
   */
  readonly waiting?: boolean
  /** The one account whose own mailbox this is read in: its summary is then of that account's messages, as those shown are. */
  readonly account?: string | null
  /**
   * Another conversation is chosen, and this one is still shown until the next is drawn (#520): its messages' frames are
   * hidden once the click is drawn, so a newsletter still loading its pictures is laid out no more meanwhile, and the
   * Message menu's moves act on none of it (its own Reply buttons still answer it).
   */
  readonly leaving?: boolean
}) {
  const [open, setOpen] = useState<ReadonlySet<string>>(new Set())
  const desk = useDesk()
  const brands = useBrands()

  // Real mail: its bodies, fetched now if the service hasn't yet: those of each thread whose messages it shows, again
  // when another thread or message joins the conversation while it is open (loadBodies skips any loaded or loading).
  const showing = thread ? threadsShowing(thread).join('\n') : ''
  const messageIds = thread ? thread.messages.map(m => m.id).join('\n') : ''
  useEffect(() => {
    if (showing && SOURCE === 'service') for (const id of showing.split('\n')) void loadBodies(id)
  }, [showing, messageIds])
  // Real mail: which message starts the conversation (`first`, for Move to a new conversation), which list pages
  // leave out: its threads loaded again by id once, and again only if a later page replaces them without it.
  const unmarked = Boolean(thread && thread.messages.length > 1 && thread.messages.some(m => m.first === undefined))
  useEffect(() => {
    if (showing && unmarked && SOURCE === 'service') void loadStarts(showing.split('\n'))
  }, [showing, unmarked])

  // A new thread opens its newest message, or what is new since your last reply (opensWith). Newest first (the
  // default, readingPrefs.ts), those are at the top and the reader opens at the subject; oldest first, a long thread
  // scrolls to the first of them, so the new message is in sight rather than below a page of older ones.
  const newest = useNewestFirst()
  const scrollTo = useRef<string | null>(null)
  const list = useRef<HTMLOListElement>(null)
  useEffect(() => {
    if (!thread) return
    const ids = opensWith(thread.messages, Boolean(thread.unread || wasUnread), ME)
    setOpen(new Set(ids))
    scrollTo.current = thread.messages.length > 1 ? ((newest ? ids.at(-1) : ids[0]) ?? null) : null
    // Only when the thread changes, not as it is marked read.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [thread?.id])
  useEffect(() => {
    // Once the thread's own messages are open (on a first mount this runs before setOpen has drawn them, when the
    // list is still all collapsed and too short to scroll to its end), and once only: expanding and collapsing don't.
    const id = scrollTo.current
    if (!id || !open.has(id)) return
    scrollTo.current = null
    if (newest) {
      // At the top already: the pane only has to be back at its start, where the subject is.
      scrollerOf(list.current)?.scrollTo({ top: 0 })
      return
    }
    const item = [...(list.current?.children ?? [])].find(e => (e as HTMLElement).dataset.message === id)
    item?.scrollIntoView({ block: 'start' })
  }, [open])

  // A draft changed, or only flagged on a Microsoft account, is stored under another id: open still, if it was (#372).
  const before = useRef(thread)
  useEffect(() => {
    const was = before.current
    before.current = thread
    if (!thread || was?.id !== thread.id) return
    const draftsNotIn = (t: Thread, other: Thread) => t.messages.filter(m => m.draft && !other.messages.some(o => o.id === m.id))
    const old = draftsNotIn(was, thread)
    // Each with the version before it: by its Message-ID, else (it may get another) in their order.
    const pairs = draftsNotIn(thread, was).map((m, i) => ({ now: m.id, old: (old.find(o => o.messageId && o.messageId === m.messageId) ?? old[i])?.id }))
    if (pairs.some(p => p.old)) setOpen(prev => {
      const stay = pairs.filter(p => p.old && prev.has(p.old)).map(p => p.now)
      return stay.length ? new Set([...prev, ...stay]) : prev
    })
  }, [thread])

  useCommand(Commands.expandAll, () => setOpen(new Set(thread?.messages.map(m => m.id))), { enabled: Boolean(thread && thread.messages.length > 1) })
  // Message › Move to a new conversation, Move back to the original conversation: the message last clicked or
  // focused in the reader, else the newest.
  const touched = useRef<string | null>(null)
  useEffect(() => {
    touched.current = null
  }, [thread?.id])
  const splitTarget = (): string | null => {
    // Another chosen (`leaving`): not this one the list no longer shows chosen (#520).
    const id = thread && onSplit && !leaving ? messageTarget(thread, touched.current) : null
    return id && canSplit(thread!, id) ? id : null
  }
  useCommand(Commands.splitOff, () => {
    const id = splitTarget()
    if (id) onSplit?.(id)
  }, { enabled: () => splitTarget() !== null })
  const backTarget = (): string | null => {
    const id = thread && onMoveBack && !leaving ? messageTarget(thread, touched.current) : null
    return id && canMoveBack(id) ? id : null
  }
  useCommand(Commands.moveBack, () => {
    const id = backTarget()
    if (id) onMoveBack?.(id)
  }, { enabled: () => backTarget() !== null })
  useCommand(Commands.collapseAll, () => setOpen(new Set(thread ? [thread.messages.at(-1)!.id] : [])), { enabled: Boolean(thread && thread.messages.length > 1) })

  // The words a sentence of the summary rests on (#736): their message is opened, and they are marked in it until others
  // are shown, it is folded, or another conversation is. Each press is a new one, though its words are the same.
  const [cited, setCited] = useState<{ readonly thread: string; readonly message: string; readonly words: string } | null>(null)
  const [citedNote, setCitedNote] = useState('')
  /** A link pressed in a message in Junk, asked about before it opens. */
  const [pressed, setPressed] = useState<string | null>(null)
  const citedIn = cited && thread?.id === cited.thread && open.has(cited.message) ? cited : null
  useEffect(() => {
    if (!citedIn) return
    const item = [...(list.current?.children ?? [])].find(e => (e as HTMLElement).dataset.message === citedIn.message) as HTMLElement | undefined
    if (!item) return
    return showWords(item, citedIn.words, { pane: () => scrollerOf(list.current), edge: edgeOf }, found => {
      const m = thread!.messages.find(m => m.id === citedIn.message)!
      setCitedNote(`${found ? 'Shown in' : 'Mail couldn’t find the words in'} the message from ${m.fromName ?? person(m.from).name}, ${fullDate(m.at)}`)
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [citedIn])
  // Folded, or another conversation: opened again later, it doesn't scroll to them by itself.
  useEffect(() => {
    if (cited && !citedIn) {
      setCited(null)
      setCitedNote('')
    }
  }, [cited, citedIn])
  const showCite = (message: string, words: string) => {
    setOpen(prev => (prev.has(message) ? prev : new Set([...prev, message])))
    setCitedNote('')
    setCited({ thread: thread!.id, message, words })
  }

  if (!thread) return <ReaderEmpty waiting={waiting} />

  // By message: a conversation may have some in Junk, in another account, and some not. Read in Junk, one whose copy
  // elsewhere is the one shown (joined, store.ts) is held back too: by its Message-ID, which the copies share.
  const inJunk = [...threadsShowing(thread), ...rowThreads(thread)].map(id => threadById(id)).filter(t => t?.mailbox === 'spam').flatMap(t => t!.messages)
  const junkIds = new Set(inJunk.flatMap(m => (m.messageId ? [m.id, m.messageId] : [m.id])))
  const isJunk = (m: Message) => junkIds.has(m.id) || Boolean(m.messageId && junkIds.has(m.messageId))
  const people = [...new Set(thread.messages.flatMap(m => [m.from, ...m.to]))].filter(id => id !== ME)
  const toggle = (id: string) =>
    setOpen(prev => {
      const next = new Set(prev)
      if (next.has(id)) next.delete(id)
      else next.add(id)
      return next
    })

  return (
    <article className="reader" aria-label={thread.subject}>
      <div className="reader-tools" role="toolbar" aria-label="Message">
        {back && (
          <>
            <Button intent="quiet" size="small" onClick={back.onBack} aria-label={`Back to ${back.label}`}>‹ {back.label}</Button>
            <span className="tools-rule" aria-hidden="true" />
          </>
        )}
        {draft && (
          <>
            <Button intent="quiet" size="small" icon={<Icon name="compose" />} onClick={draft.onOpen}>{draft.opening ? 'Opening…' : 'Open draft'}</Button>
            <span className="tools-rule" aria-hidden="true" />
          </>
        )}
        <Button intent="quiet" size="small" icon={<Icon name="reply" />} onClick={() => onReply('reply', thread)}>Reply</Button>
        <Button intent="quiet" size="small" icon={<Icon name="replyAll" />} onClick={() => onReply('replyAll', thread)}>Reply all</Button>
        <Button intent="quiet" size="small" icon={<Icon name="forward" />} onClick={() => onReply('forward', thread)}>Forward</Button>
      </div>
      {onToInbox && placeOf(thread) === 'spam' && <JunkBar onInbox={() => onToInbox(thread)} />}
      {onToInbox && thread.quiet && placeOf(thread) === 'quiet' && <QuietBar quiet={thread.quiet} onInbox={() => onToInbox(thread)} onAlways={onAlwaysInbox && (() => onAlwaysInbox(thread))} />}
      <header className="reader-head">
        <h1>{thread.subject}</h1>
        <p className="reader-people">
          {people.map((id, i) => (
            <span key={id}>
              {i > 0 && ', '}
              <SenderName id={id} {...picturesOf([thread], id)} actions={actions} />
            </span>
          ))}
          {thread.messages.length > 1 && <span className="reader-count"> · {thread.messages.length} messages</span>}
        </p>
      </header>
      <Drawn failed="Mail can’t show this conversation’s summary." of={thread.messages}><ConversationSummary thread={thread} account={account} leaving={leaving} onCite={showCite} /></Drawn>
      <span className="visually-hidden" role="status">{citedNote}</span>
      <LinkAlert href={pressed} onDone={() => setPressed(null)} />
      <ol className="messages" ref={list}>
        {inReadingOrder(thread.messages, newest).map(m => {
          const isOpen = open.has(m.id)
          return (
            <li
              key={m.id}
              className="message"
              data-message={m.id}
              data-open={isOpen || undefined}
              onFocus={() => (touched.current = m.id)}
              onPointerDown={() => (touched.current = m.id)}
            >
              <MessageHead
                m={m}
                isOpen={isOpen}
                toggle={() => toggle(m.id)}
                actions={actions}
                brands={brands}
                {...(onSplit && messageMenu(thread, m.id, onSplit, onMoveBack).length ? { menu: () => messageMenu(thread, m.id, onSplit, onMoveBack) } : {})}
              />
              {isOpen && (
                <div className="message-body" {...(isJunk(m) && { onClickCapture: askFirst(setPressed), onAuxClickCapture: askFirst(setPressed) })}>
                  <Drawn failed="Mail can’t show the invitation in this message." of={[m]}><MessageInvite m={m} /></Drawn>
                  <Drawn failed="Mail can’t show this message." of={[m]}><Body m={m} leaving={leaving} onLink={isJunk(m) ? setPressed : undefined} /></Drawn>
                  {m.attachments && m.attachments.length > 0 && (
                    <Drawn failed="Mail can’t show the files in this message." of={[m]}>
                      <div className="files">
                        {m.attachments.map(a => (
                          <figure key={a.id} className="file">
                            <button
                              type="button"
                              className="file-open"
                              // A click, Space or Return: Quick Look, which steps through this message's files.
                              onClick={() => openQuickLook(desk, m.attachments!, a.id)}
                              aria-label={`Quick Look ${a.name}`}
                            >
                              <FileThumb file={a} className="file-picture" />
                            </button>
                            <figcaption>
                              <span className="file-name">{a.name}</span>
                              <span className="file-meta">{a.size}</span>
                              {a.caption && a.kind === 'photo' && <span className="file-caption">{a.caption}</span>}
                            </figcaption>
                          </figure>
                        ))}
                      </div>
                    </Drawn>
                  )}
                </div>
              )}
            </li>
          )
        })}
      </ol>
      {/* Only made-up pictures are described yet, as in Media's foot (others.tsx). */}
      {thread.messages.some(m => m.attachments?.some(a => a.kind === 'photo' && a.caption)) && (
        <p className="reader-foot">
          <ModelNote job="vision" what="Pictures described" />
        </p>
      )}
    </article>
  )
}
