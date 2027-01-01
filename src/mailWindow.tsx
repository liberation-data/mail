import { useCallback, useDeferredValue, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { flushSync } from 'react-dom'
import type { ReactNode } from 'react'
import {
  Alert,
  Button,
  InfoTip,
  menuAction,
  menuSeparator,
  SegmentedControl,
  Sidebar,
  Split,
  useCommand,
  useContextMenu,
  useDesk,
  useDeskEvent,
  useToast,
  useWindowId,
  useWindowNote,
  useWindowRoute,
} from '@liberation-data/desk/react'
import type { MenuItem } from '@liberation-data/desk/react'
import { person } from './data'
import type { Thread } from './data'
import { Drawn } from './drawn'
import { useFold } from './fold'
import { useGetMail } from './getMail'
import { Icon } from './icons'
import { setJunkChosen } from './junk'
import { listCount, listEmpty, MessageList, SearchWait } from './list'
import { listRows, noRow, orderFrom, rowHint, rowMemo, rowStep, shownRow } from './rows'
import type { RowEvent } from './rows'
import type { RowAction } from './swipe'
import { filesIn, filesMatching, foundIn, MediaGrid, mediaEmpty, threadsOf } from './others'
import type { Found, MediaKind } from './others'
import { Reader } from './reader'
import { askWords, changeOf, quietRulesNow, quietSender, ruleFor, useQuietRules } from './quietRules'
import type { GmailChange } from './quietRules'
import { contactPhoto, useSavedPeople } from './savedPeople'
import type { CardActions } from './senderCard'
import { ANSWERS, chips, foundLabel, hitSections, isQuestion, literal, marks, nothingFound, search, understand, searchedIn } from './search'
import type { Filters, Hit } from './search'
import { useUnreadStays } from './unreadStays'
import { allThreads, asConversations, backToInbox, canArchive, canBackIn, canJunk, canTrash, toInboxLabel, draftVersionNow, messageHolding, moveBack, MOVE_BACK_LABEL, splitOff, SPLIT_LABEL, conversationById, rowOf, conversationsIn, markRead, moveTo, onChangeFailed, placeOf, pushStep, readerThread, rowHolding, rowKept, rowThreads, rowThreadsThat, setFlagged, setUnread, sortQuiet, threadById, threadCount, threadsIn, threadsShowing, undo, useThreads } from './store'
import type { ViewId } from './store'
import { modelDoes } from './models'
import { archiveKey, Avatar, Commands, isEditing, MODELS, ModelNote, peekPendingThread, SHOW_THREAD, takePendingThread, TO_INBOX_KEY, useLatest, usePeopleKnown, usePerson, When } from './ui'
import { UpdateNotice } from './updatesView'
import { KeyringNotice } from './keyringView'
import { asksService, foundAgain, loadBodies, loadDraft, loadMore, loadThrough, placeState, refreshThreads, searchService, SOURCE, usePlaceFailed, usePlaceLoaded, usePlaceReaching, usePlaceTotal, withNextPage } from './source'
import { useNarrowedMedia } from './mediaQuery'
import { anchorLeaving, anchorOn, cameBack, choosing, leavingBehind, listKey, opening, placeId, placeOfId, rowsPending as pendingRows, selectedIn, settled, unchosen } from './selection'
import { isFieldKey } from './mailHtml'
import { useOutbox } from './outbox'
import { RuleChips } from './ruleChips'
import { MOST_FILES } from './sendFiles'
import { keepWhereLeft, keptSinceStart, whereLeft } from './whereLeft'
import { answerRoute, newMessageRoute } from './compose'
import { asksFrom, asMailChanges, countWords, smartIdOf, smartPlace, SmartMailboxSheet, today, useSmartFilters, useSmartMailboxes, useSmartUnread } from './smartMailboxes'
import type { SmartMailbox } from './smartMailboxes'
import { OutboxList } from './outboxView'
import { closedDrafts, drafts as savedDrafts, serverDraftRoute, useDrafts } from './drafts'
import { DRAFTS_EMPTY, ELSEWHERE_TITLE, SavedDrafts } from './draftsView'
import { accountFold, accountLabels, accountName, accountNamed, hasSignIn, providerName, useAccounts } from './accounts'
import { scrollBarWidth } from './scrollBar'
import type { Anchor } from './selection'

/*
 * The one window. Search lives in it, in one field above the list, and changes the window in place: the
 * list becomes results, All | Messages | Media chooses what kind, and Media fills the reading pane with
 * the pictures and files that match. A question gets an answer above the results. Escape goes back.
 * Media is also a place in the sidebar, for browsing every picture and file without searching.
 */

const VIEWS: Record<ViewId, string> = {
  inbox: 'Inbox',
  flagged: 'Flagged',
  quiet: 'Quiet',
  media: 'Media',
  drafts: 'Drafts',
  sent: 'Sent',
  archive: 'Archive',
  trash: 'Trash',
  spam: 'Junk',
}

/**
 * How narrow the sidebar can be dragged, in px, where scroll bars take no room: as narrow as holds its mailboxes' words
 * at 150% text size (electron/sidebar-fit.test.mjs). A bar that takes room is added to it (scrollBarWidth).
 */
const SIDEBAR_MIN = 160
/** An account's own mailboxes, under it in the sidebar. */
const ACCOUNT_MAILBOXES = ['inbox', 'drafts', 'sent', 'archive', 'trash', 'spam'] as const
/** The threads of one account (by address), or all of them. */
const inAccount = (threads: readonly Thread[], account: string | null): readonly Thread[] =>
  account ? threads.filter(t => t.account === account) : threads

const ICONS: Record<ViewId, Parameters<typeof Icon>[0]['name']> = {
  inbox: 'inbox',
  flagged: 'flag',
  quiet: 'quiet',
  media: 'photo',
  drafts: 'draft',
  sent: 'sent',
  archive: 'archive',
  trash: 'trash',
  spam: 'junk',
}

type Scope = 'all' | 'messages' | 'media'

/** Find: to the search field, with what is in it selected, so typing starts a new search. */
const findIn = (field: HTMLInputElement | null) => {
  field?.focus()
  field?.select()
}

/** The words of a passage, with the ones that matched marked. */
function Marked({ text, words }: { readonly text: string; readonly words: readonly string[] }) {
  if (!words.length) return <>{text}</>
  const re = new RegExp(`(${words.map(literal).join('|')})`, 'gi')
  return (
    <>
      {text.split(re).map((part, i) => (i % 2 ? <mark key={i}>{part}</mark> : part))}
    </>
  )
}

/** A result's picture, found by what is in it: what that is, not a sentence of the mail. */
function FoundPicture({ caption, topic }: { readonly caption: string; readonly topic: readonly string[] }) {
  return (
    <div className="row-snippet passage">
      <Icon name="photo" size={12} /> <Marked text={caption} words={marks(caption, topic)} />
    </div>
  )
}

/** A result's matching passage, and who wrote it when that isn't who wrote last ([from]). */
function Passage({ text, from, topic }: { readonly text: string; readonly from: string | null; readonly topic: readonly string[] }) {
  return (
    <div className="row-snippet passage">
      {from !== null && <FirstName id={from} />}
      “<Marked text={text} words={marks(text, topic)} />”
    </div>
  )
}
const FirstName = ({ id }: { readonly id: string }) => <strong>{usePerson(id).name.split(' ')[0]}: </strong>

/**
 * Why a message is in Quiet: a line of its own under the subject, so a long subject can't hide it. The way out is in the
 * reader (its Quiet bar), the row's menu and Message › Move to Inbox, not on the row, where it was easy to press by accident
 * while choosing one (#427).
 */
const QuietReason = ({ quiet }: { readonly quiet: NonNullable<Thread['quiet']> }) => <div className="reason">{quiet === 'newsletter' ? 'Newsletter' : 'Notification'}</div>

/** No threads. */
const NONE: ReadonlySet<string> = new Set()

/** How many conversations of a smart mailbox Mail looks through, as it opens in it, for the one it was left on: the service's pages of a search hold 60, or 200. */
const LOOKED_THROUGH = 200

/** Where Mail was left, for a window with no thread asked for (whereLeft.ts): a place it no longer has is the Inbox, as is the Outbox, which starts empty. */
function leftAt() {
  // The made-up mail always opens on its welcome.
  const left = SOURCE === 'service' && !threadById(peekPendingThread()) ? whereLeft() : null
  if (!left) return null
  const { view, account } = placeOfId(left.place)
  // A smart mailbox opens over the Inbox, once the service has said which there are.
  const smart = smartIdOf(left.place)
  if (smart) return { view: 'inbox' as const, account: null, threads: new Set(left.threads), here: false, smart }
  return Object.hasOwn(VIEWS, view)
    ? { view: view as ViewId, account, threads: new Set(left.threads), here: keptSinceStart(), smart: null }
    : { view: 'inbox' as const, account: null, threads: NONE, here: false, smart: null }
}

export function MailWindow({
  onCompose: openCompose,
  onInvite,
  onSearchWindow,
}: {
  readonly onCompose: (route: string) => void
  /** New invitation (#238): the button beside New message, as the Message menu's item. */
  readonly onInvite?: () => void
  /** Opens this search in a Mail window of its own. */
  readonly onSearchWindow: (query: string) => void
}) {
  const [route] = useWindowRoute()
  // A window opened for a search starts on it; the first Mail window has no route.
  const opened = route?.startsWith('search:') ? route.slice(7) : ''
  const threads = useThreads()
  const accounts = useAccounts()
  const signedIn = (accounts?.accounts ?? []).filter(hasSignIn).map(accountName)
  const desk = useDesk()
  const toast = useToast()
  const { pull } = useGetMail()
  const labels = useMemo(() => accountLabels(signedIn, name => providerName(accountNamed(name, accounts?.accounts)!)), [signedIn.join(',')])
  // A change Gmail refused is already back as it was: say so.
  useEffect(() => onChangeFailed(message => toast.show({ message, tone: 'bad' })), [toast])
  // Mail opens where it was left (#74); a search window neither opens there nor changes it.
  const [left] = useState(() => (opened ? null : leftAt()))
  const [view, setView] = useState<ViewId>(() => {
    if (left) return left.view
    const t = opened ? undefined : threadById(peekPendingThread())
    return t ? placeOf(t) : 'inbox'
  })
  // One account's mailbox (what it is called: accounts.ts `accountName`), chosen under that account in the sidebar; null: every account's together.
  const [account, setAccount] = useState<string | null>(left?.account ?? null)
  // Its section goes when it signs out, or when it is the only one left: back to every account's (below).
  const accountShown = account !== null && signedIn.length > 1 && signedIn.includes(account)
  const [unreadOnly, setUnreadOnly] = useState(false)
  const [query, setQuery] = useState(opened)
  // The smart mailbox open (#7), over `view`, by its id: gone (deleted, in another window too), what is behind it shows.
  const [smart, setSmart] = useState<string | null>(left?.smart ?? null)
  const [smartMailboxes, saveSmart] = useSmartMailboxes()
  const [quietRules, saveQuietRules] = useQuietRules()
  const smartOpen = smartMailboxes?.find(m => m.id === smart)
  const [scope, setScope] = useState<Scope>('all')
  // Which conversation is chosen; the selection itself is worked out from the list (see selection.ts).
  // A person's page may have asked for one before this window opened.
  /** An anchor on a thread's conversation in its own place. */
  const anchorInPlace = (t: Thread): Anchor => anchorOn(rowOf(t), listKey(placeOf(t), '', 'all', false))
  // Opened where it was left, nothing until that message is here (`returning`). Otherwise the window starting opens its
  // list: the first row, by its id once there is one (see `settled` below); a search window, nothing. The made-up mail
  // opens on its welcome.
  const [anchor, setAnchor] = useState<Anchor>(() => {
    const asked = opened ? null : takePendingThread()
    const t = asked ? threadById(asked) : undefined
    if (t) return anchorInPlace(t)
    if (left) return anchorOn(null, listKey(placeId(left.view, left.account), '', 'all', false))
    const welcome = opened ? undefined : threadById('t-banksia')
    return welcome ? anchorInPlace(welcome) : opening(unchosen, listKey(placeId('inbox', null), opened, 'all', false))
  })
  // The message Mail was left on is still to come with its place's first page, or in what its smart mailbox finds: until
  // then nothing is selected, and whatever the person does first stands (`theirs`).
  const [returning, setReturning] = useState(Boolean(left?.threads.size))
  // The threads of the message Mail opened on, until one is chosen: coming back is not reading, so it stays as it was left.
  const [back, setBack] = useState<ReadonlySet<string>>(left?.threads ?? NONE)
  const theirs = () => {
    // Nor does the smart mailbox Mail was left in open over what they do before the service has said there is one.
    if (!smartMailboxes) setSmart(null)
    notHere()
  }
  /** The message Mail was left on is waited for no longer. */
  const notHere = () => {
    if (!returningNow.current) return
    setReturning(false)
    setBack(NONE)
  }
  const returningNow = useLatest(returning)
  const onCompose = (route: string) => {
    theirs()
    openCompose(route)
  }
  // In a media place, the reading pane shows the grid until a message is opened from it.
  const [reading, setReading] = useState(false)
  // The row whose threads were unread when it was selected, until the selection moves: the reader opens it as unread.
  const [kept, setKept] = useState<ReadonlySet<string>>(new Set())
  const searchField = useRef<HTMLInputElement>(null)
  const mediaSearch = useRef<HTMLInputElement>(null)
  // New message's row gives up its room as it is drawn (#440), both buttons alike (#464): first their icons, so both
  // show words only, then their words, so both are icons.
  const [headFolded, sideHead] = useFold(2)
  const headFold = (['', 'words', 'icons'] as const)[headFolded] || undefined

  // A smart mailbox is its words' search, shown as a mailbox: what is typed searches all mail, as from any place.
  const inSmart = query.trim() ? undefined : smartOpen
  const words = inSmart?.words ?? query
  const [choosingFrom, setChoosingFrom] = useState(false)
  const people = useSavedPeople(asksFrom(words) || choosingFrom, words)
  const known = usePeopleKnown()
  const day = today()
  // The smart mailbox's stay as they are behind a search typed over it, so leaving that shows it as it was.
  const smartRead = useSmartFilters(smartOpen, smartOpen && asksFrom(smartOpen.words) ? people : undefined)
  // Read afresh as people become known, as its chips are, so what is searched is what they say.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const understood = useMemo(() => (query.trim() ? understand(query, people) : null), [query, people, known, day])
  // Run again as the words change, or where the same ones then say something else.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const typed = useMemo(() => understood, [query, JSON.stringify(understood)])
  const filters = inSmart ? smartRead : typed
  // One person "from" names, all of whose addresses have the one photo in your contacts.
  const fromPhotos = new Set(filters?.from?.ids.map(contactPhoto))
  const fromPhoto = fromPhotos.size === 1 ? [...fromPhotos][0] : undefined
  // Memoised: a new object each render would re-run the search, and the effect below, on every render.
  // In Junk, a search is of Junk alone, and no other finds what is there (#850). Not in a smart mailbox or the Outbox,
  // opened over it: `view` is still what is behind them.
  const [inOutbox, setInOutbox] = useState(false)
  const ofJunk = view === 'spam' && !smartOpen && !inOutbox
  const typedFilters: Filters | null = useMemo(
    () => typed && { ...typed, ...(scope === 'media' ? { has: typed.has ?? 'attachment' } : {}), ...(ofJunk ? { junk: true } : {}) },
    [typed, scope, ofJunk],
  )
  const openFilters: Filters | null = useMemo(() => (smartRead && unreadOnly ? { ...smartRead, unread: true } : smartRead), [smartRead, unreadOnly])
  const searchFilters = inSmart ? openFilters : typedFilters
  // One search as typed, however often it is asked again. Retyped later, it is another.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const oneSearch = useMemo(() => ({}), [query.trim(), scope === 'media', ofJunk])
  // In an unread search what is read stays, as in an unread list, or reading would empty it one by one.
  const unreadSearch = typedFilters?.unread ? `${query.trim()}|${scope}` : null
  const unreadSmart = smartOpen && openFilters?.unread ? `${smartOpen.id}|${smartOpen.words}` : null
  const [typedStays, typedShown] = useUnreadStays(unreadSearch)
  const [smartStays, smartShown] = useUnreadStays(unreadSmart)
  const foundStays = inSmart ? smartStays : typedStays
  const localHits = useMemo(() => (searchFilters ? search(threads, searchFilters, foundStays) : null), [threads, searchFilters, foundStays])
  // Real mail: the service searches all of it, by words and by what narrows them, a moment after typing stops; the
  // threads already here are searched meanwhile. `hits` null: it couldn't, and what is here is all there is. `next`:
  // where its next page starts, asked for as the list nears its end (`searchMore`); null, it found no more. `read`: in an
  // unread search, what was read here before it answered, which its answer may lack for that.
  // `of`: the search as typed.
  type Answer = { readonly filters: Filters; readonly of: object; readonly hits: readonly Hit[] | null; readonly next: string | null; readonly read: ReadonlySet<string> } | null
  const typedAnswer = useState<Answer>(null)
  const smartAnswer = useState<Answer>(null)
  const [remote, setRemote] = inSmart ? smartAnswer : typedAnswer
  const staysNow = useLatest(foundStays)
  // The next page being asked for: one at a time, dropped when the search changes.
  const paging = useRef<AbortController | null>(null)
  const searchesService = SOURCE === 'service' && searchFilters !== null && asksService(searchFilters)
  /** The service is still to answer this search. */
  const searching = searchesService && remote?.filters !== searchFilters
  /** The service couldn't search: only what is here was, so "Nothing matches" isn't known. */
  const searchFailed = searchesService && !searching && !remote?.hits
  // A smart mailbox is found again as mail comes or changes; a search only when that changes whom its words name.
  useEffect(() => {
    if (!searchesService || !searchFilters) return
    const abort = new AbortController()
    let stop = () => {}
    const ask = () =>
      // `staysNow`: this effect ran before the rows found here were shown, so before any was held.
      searchService(searchFilters, staysNow.current, fetch, abort.signal)
        .then(found =>
          setRemote(was => ({
            filters: searchFilters,
            of: oneSearch,
            ...(was?.filters === searchFilters && was.hits ? foundAgain({ hits: [...was.hits], next: was.next }, found, staysNow.current) : found),
            read: new Set([...staysNow.current].filter(id => !threadById(id)?.unread)),
          })),
        )
        .catch(e => {
          if (abort.signal.aborted) return
          console.warn('Search failed.', e)
          setRemote(was => (was?.filters === searchFilters && was.hits ? was : { filters: searchFilters, of: oneSearch, hits: null, next: null, read: NONE }))
        })
    const timer = setTimeout(() => {
      if (searchFilters.newest) stop = asMailChanges(ask)
      else void ask()
    }, 180)
    return () => {
      clearTimeout(timer)
      stop()
      abort.abort()
      paging.current?.abort()
      paging.current = null
    }
    // What is held changes as results are shown and read; the search need not run again for it.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [searchesService, searchFilters])
  /** Real mail: the next page of what the service found, as the list nears its end (nothing while one is asked for). */
  const searchMore =
    searchesService && remote?.filters === searchFilters && remote.hits && remote.next != null
      ? () => {
          if (paging.current) return
          const { filters: asked, hits: had, next } = remote
          const abort = new AbortController()
          paging.current = abort
          searchService(asked, foundStays, fetch, abort.signal, next)
            .then(page => {
              if (paging.current === abort) paging.current = null
              // Paged afresh meanwhile (`foundAgain`), this page is no part of it: drawn again all the same, so a short list asks for its own next.
              setRemote(now => now && (now.filters === asked && now.next === next && now.hits ? { ...now, hits: withNextPage(now.hits, page.hits), next: page.next } : { ...now }))
            })
            // The next scroll to the end asks again.
            .catch(e => {
              if (abort.signal.aborted) return
              console.warn('Search failed.', e)
              notHere()
            })
            .finally(() => {
              if (paging.current === abort) paging.current = null
            })
        }
      : undefined
  const hits = useMemo(() => {
    // With no words, what the service found is in the store, so among the threads here: its answer alone would lose
    // what is here but not in it (an unread one below the sender's newest 200).
    // Asked again as more people are known, the same search keeps its rows, and the one chosen, until it is answered.
    const answers = remote?.filters === searchFilters || (!inSmart && remote?.of === oneSearch)
    if (!searchesService || !searchFilters?.topic.length || !answers || !remote?.hits) return localHits
    // The threads as they are now (read since, flagged since), not as they were found; in the Trash or Junk since, not at all.
    // By id: the hits grow a page at a time (#285), so not a look through every thread for each.
    const current = new Map(threads.map(t => [t.id, t]))
    const inMail = remote.hits.map(h => ({ ...h, thread: current.get(h.thread.id) ?? h.thread })).filter(h => searchedIn(h.thread, searchFilters))
      // A smart mailbox is a mailbox: one unflagged leaves it at once, as it leaves Flagged.
      .filter(h => !searchFilters.newest || !searchFilters.flagged || h.thread.flagged)
    if (!searchFilters.unread) return inMail
    // From All to Messages is another list, of the same answer: what was read in the one is let go of here.
    const served = inMail.filter(h => h.thread.unread || foundStays.has(h.thread.id))
    // One read before it answered was no longer unread to the service: it stays, below what the service ranked. Not one
    // still unread that it leaves out: it doesn't match.
    const reading = (localHits ?? []).filter(h => remote.read.has(h.thread.id) && !served.some(s => s.thread.id === h.thread.id))
    return [...served, ...reading.map(h => ({ ...h, score: 0 }))]
  }, [searchesService, remote, searchFilters, inSmart, oneSearch, localHits, threads, foundStays])
  const hitBy = useMemo(() => new Map(hits?.map(h => [h.thread.id, h])), [hits])
  const hitOf = (t: Thread): Hit | undefined => hitBy.get(t.id)
  // As shown: Top hits, for a search with words, then every result: best first with words, newest first without (search.ts, `sections`).
  const found = useMemo(() => (hits ? hitSections(hits, Boolean(searchFilters?.topic.length) && !searchFilters?.newest) : null), [hits, searchFilters])
  // Media shows files, newest first, with no Top hits.
  const topHits: readonly Thread[] = useMemo(() => (found && scope !== 'media' ? found.top.map(h => h.thread) : []), [found, scope])

  // Going to the Outbox or a smart mailbox leaves it too, though `view` stays.
  const unreadList = unreadOnly && !inOutbox && !smartOpen ? placeId(view, account) : null
  const [stays, shownInPlace] = useUnreadStays(unreadList)
  /** The place's own rows: the list, or what a search leaves for. */
  const inPlace: readonly Thread[] = useMemo(() => {
    // One row for each conversation: in an account's own mailbox, of that account's threads only.
    const inView = asConversations(inAccount(threadsIn(threads, view), account))
    return unreadOnly ? inView.filter(t => t.unread || rowKept(t, stays)) : inView
  }, [threads, view, account, unreadOnly, stays])
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useLayoutEffect(() => shownInPlace(inPlace), [inPlace, unreadList])
  const listed: readonly Thread[] = useMemo(() => (found ? found.all.map(h => h.thread) : inPlace), [found, inPlace])
  // Both told each time: one not showing lets go of what it held once it is left, not while a search is typed over it.
  useLayoutEffect(() => {
    typedShown(inSmart ? [] : listed)
    smartShown(inSmart ? listed : [])
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [listed, inSmart, unreadSmart, unreadSearch])
  // The rows of the place a search began in: a smart mailbox's as last shown, less what has left it since (deleted, unflagged).
  const smartRows = useRef<readonly Thread[]>([])
  useLayoutEffect(() => {
    if (inSmart) smartRows.current = listed
  })
  const staysBehind = (now: Thread | undefined) => Boolean(now && searchedIn(now, smartRead ?? { topic: [] }) && (!smartRead?.flagged || now.flagged))
  const behindSearch = (): readonly Thread[] => (smartOpen && !inSmart ? smartRows.current.filter(t => staysBehind(threadById(t.id))) : inPlace)

  const mediaPlace = filters ? scope === 'media' : view === 'media'
  // Media chosen in the sidebar, not a mail search's Media: the grid takes the list's place, with its own kind and
  // search above it.
  const [mediaKind, setMediaKind] = useState<MediaKind>('all')
  const [mediaQuery, setMediaQuery] = useState('')
  const mediaBrowse = mediaPlace && !filters
  // Real mail, Media narrowed to a kind or words: the service finds the files, a page at a time, a moment after
  // typing stops; the files already here are matched meanwhile, as the mail search does.
  const mediaWords = mediaQuery.trim()
  const mediaAsks = SOURCE === 'service' && mediaBrowse && (mediaKind !== 'all' || Boolean(mediaWords))
  // What is asked and when (pages, new mail, short pages) is this window's `narrowedMedia`'s (src/mediaQuery.ts): told here.
  const [narrowedMedia, mediaFound] = useNarrowedMedia()
  useEffect(() => {
    if (!mediaAsks) return
    narrowedMedia.set(mediaKind, mediaWords)
    return () => narrowedMedia.close()
  }, [narrowedMedia, mediaAsks, mediaKind, mediaWords])
  const mediaServed = mediaAsks && mediaFound?.kind === mediaKind && mediaFound.query === mediaWords ? mediaFound : null
  const files: Found[] = useMemo(() => {
    if (!mediaPlace) return []
    if (mediaServed) return foundIn(threads, mediaServed.ids)
    if (!found) return filesMatching(filesIn(threadsIn(threads, 'media')), mediaKind, mediaQuery)
    // The files that matched, newest first (files of one time in their threads' order, newest first too); a search
    // with no topic matched every file of its kind.
    return filesIn(found.all.map(h => h.thread), new Set(found.all.flatMap(h => h.matched.map(a => a.id))))
  }, [mediaPlace, mediaServed, found, threads, mediaKind, mediaQuery])
  const showGrid = mediaPlace && !reading
  /** Nothing found yet, and the service still to answer: not "Nothing matches", nor "0 found". */
  const nothingYet = searching && !(scope === 'media' ? files : listed).length

  const place = inSmart ? smartPlace(inSmart.id) : placeId(view, account)
  const listName = listKey(place, query, scope, unreadOnly)
  /**
   * The anchor on the rows now holding what it names: a thread chosen in Media's grid is one of a row's, and a row's
   * id changes when another thread joins its conversation. So too what the place behind a search has selected.
   */
  const placed = (a: Anchor, rows = listed): Anchor => {
    const row = (x: string | null) => (x && !rows.some(t => t.id === x) ? rowHolding(rows, x) : undefined)
    const id = row(a.id)
    const next = row(a.next)
    const behind = a.behind && placed(a.behind, behindSearch())
    return id || next || behind !== a.behind ? { ...a, id: id ?? a.id, next: next ?? a.next, behind } : a
  }
  const placeTotal = usePlaceTotal(view, account)
  const placeLoaded = usePlaceLoaded(view)
  const placeFailed = usePlaceFailed(view)
  const reaching = usePlaceReaching(view)
  // An account's own place, as Mail opens there, waits to be told the account is still signed in.
  const placeHere = placeLoaded && (account === null || accounts !== null)
  // The first page is here, down through the message Mail was left on (source.ts): selected before its rows are painted.
  // Not in that page: gone, moved to another place or too far down, so nothing is, though another place's page or a
  // search may have brought it, with the mail above it not here.
  // The window closed and opened again (`here`): chosen in that list since Mail started, so not only in a first page.
  // In an effect: an anchor set while rendering is lost when an update to it from before waits its turn (React).
  // In a smart mailbox: once the service has said there is such a one and its search has answered, a page or two further
  // down if need be.
  useLayoutEffect(() => {
    if (!returning || !placeLoaded || (left?.smart && (!smartMailboxes || searching))) return
    const row = inSmart || left?.here || placeState(view)?.holdsLeft ? listed.find(t => rowKept(t, back)) : undefined
    if (!row && inSmart && searchMore && remote!.hits!.length < LOOKED_THROUGH) return searchMore()
    setReturning(false)
    if (!row) setBack(NONE)
    setAnchor(anchorOn(row?.id ?? null, listName))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [returning, placeLoaded, smartMailboxes, searching, remote])
  // The list's rows are still to come: with real mail, a place's first page (an empty place the service counts none in
  // is empty; an unread list, which never picks a first row, never waits). No first row is picked meanwhile, and none read: see `settled` below. A search picks none at all.
  const rowsPending = inSmart ? searching : SOURCE === 'service' && pendingRows({ loaded: placeLoaded, rows: listed.length, total: placeTotal, searching: Boolean(filters), unreadOnly })
  const selected = useMemo(
    () => selectedIn(listed.map(t => t.id), placed(anchor), listName, rowsPending),
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [listed, anchor, listName, rowsPending],
  )
  // Drafts written here and not open in Compose: listed in Drafts, above those written elsewhere (draftsView.tsx).
  const draftsHere = useDrafts(savedDrafts)
  const keptHere = view === 'drafts' && !filters ? closedDrafts(draftsHere, account).length : 0
  // The Outbox is a place in the sidebar only while it holds something, as in Apple Mail.
  const queued = useOutbox()
  // Not while a search typed over it shows: begun there it is of all mail, and would turn into one of Junk, had that been
  // open before (`ofJunk`).
  const typing = filters !== null
  useEffect(() => {
    if (queued.length === 0 && !typing) setInOutbox(false)
  }, [queued.length, typing])
  const showOutbox = inOutbox && !filters
  // In the Outbox no conversation is shown, so none is acted on (Delete, Archive, Reply…); nor on Media's grid, which
  // has no list beside it.
  const conversationOfRow = (id: string | null | undefined): Thread | undefined =>
    showOutbox || (mediaBrowse && showGrid) ? undefined : readerThread(listed.find(t => t.id === id), hits ? null : account)
  const thread = conversationOfRow(selected)
  // What the reader shows: the conversation chosen, drawn after the list shows it chosen, so a click on a row is seen at
  // once though the message it opens takes a while to draw (#520). The one it leaves is `leaving` meanwhile: its frames
  // are hidden once the click is drawn, or a newsletter still loading its pictures held the next one up. Only the choice
  // waits, not the conversation: a change to the one shown (a flag, a read, a message arriving) is drawn at once, and a
  // render for anything else (typing a search, a count) draws no second, deferred one. One no longer listed (just
  // archived) stays as last drawn until the next is.
  const shownId = useDeferredValue(selected)
  const lastShown = useRef<Thread | undefined>(undefined)
  const inReader = shownId === selected ? thread : shownId ? (conversationOfRow(shownId) ?? lastShown.current) : undefined
  useLayoutEffect(() => {
    lastShown.current = inReader
  })
  // Real mail: its bodies asked for as it is chosen, not once the reader draws it (which loads them too, as messages join).
  const chosenShowing = thread ? threadsShowing(thread).join('\n') : ''
  useEffect(() => {
    if (chosenShowing && SOURCE === 'service') for (const id of chosenShowing.split('\n')) void loadBodies(id)
  }, [chosenShowing])
  // Real mail: the place's count is the service's, until every thread of it is here. In an unread list, what is left to read.
  const shownCount = placeTotal != null && !unreadOnly && threadCount(listed) < placeTotal ? placeTotal : unreadOnly ? listed.filter(t => t.unread).length : listed.length
  /** Real mail: the next page of a place, as its list nears the end. */
  const more = SOURCE === 'service' && !filters ? () => void loadMore(view) : undefined
  // One account's mailbox is the pages of all accounts', filtered: a list too short to scroll would never ask for
  // more, so it is filled until it holds a screenful or all that account has there.
  const accountShort = SOURCE === 'service' && account !== null && !filters && !unreadOnly && placeTotal != null && threadCount(listed) < placeTotal && listed.length < 50
  useEffect(() => {
    if (accountShort) void loadMore(view)
  }, [accountShort, view, threads.length])
  // So too a search's rows, when what the service found is mostly left out here (read since, moved since): the next
  // page at once, as no scroll would ask for it.
  const searchShort = searchMore !== undefined && listed.length < 50
  useEffect(() => {
    if (searchShort) searchMore?.()
    // `searchMore` is made anew each render; a page come (`remote`) is what may leave the list short again.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [searchShort, remote])
  const quietTotal = usePlaceTotal('quiet')
  const quietCount = Math.max(quietTotal ?? 0, threadsIn(threads, 'quiet').length)
  const quietUnread = threadsIn(threads, 'quiet').filter(t => t.unread).length
  const question = filters && !inSmart && scope === 'all' && isQuestion(query) ? hits?.[0] : undefined

  useWindowNote(inSmart ? inSmart.name : filters ? 'Search' : showOutbox ? 'Outbox' : account && accounts ? `${VIEWS[view]} — ${labels.get(account) ?? account}` : VIEWS[view])

  // The search a row was chosen in, or taken out of: it no longer starts at its top (list.tsx, `atTop`).
  const [choseIn, setChoseIn] = useState<string | null>(null)
  if (choseIn !== null && choseIn !== listName) setChoseIn(null)
  /** Chooses a conversation in the list as it is now. */
  const choose = (id: string | null) => {
    theirs()
    setChoseIn(listName)
    setBack(NONE)
    setAnchor(a => choosing(a, id, listName))
  }
  // The rows as the list shows them: a search's Top hits, then every conversation. A conversation in both is two rows;
  // the selection is still the conversation (selection.ts), and which of its rows shows it is rows.ts's.
  const rows = useMemo(() => listRows(listed, topHits), [listed, topHits])
  const [memo, setMemo] = useState(noRow)
  const rowEvent = (e: RowEvent) => setMemo(m => rowMemo(m, e))
  const shown = shownRow(rows, selected, rowHint(memo, selected))
  /**
   * Before the person's own change takes `t` out of the list from row `row`: if it is selected, the one below it in
   * that row's section is selected next, and shown there (rows.ts). Only here: a conversation that leaves otherwise
   * (sync) leaves nothing selected (selection.ts, issue #36). [too]: those that go with it, none of which is next.
   */
  const leaving = (t: Thread, row: string | null = shown, too?: (x: Thread) => boolean) => {
    theirs()
    const stay = (ids: readonly string[], of: readonly Thread[], taken?: string) => (too ? ids.filter(id => id === taken || !of.some(x => x.id === id && too(x))) : ids)
    if (filters && !inSmart) {
      const behind = behindSearch()
      const taken = rowHolding(behind, t.id)
      setAnchor(a => leavingBehind(stay(behind.map(r => r.id), behind, taken), placed(a), taken))
    }
    if (t.id !== selected) return
    setChoseIn(listName)
    setAnchor(a => anchorLeaving(stay(orderFrom(rows, listed, row), listed, t.id), placed(a), listName))
    rowEvent({ kind: 'leave', row })
  }

  // Reading marks read, in one place: when a conversation is what the reader shows, not the Media grid; once it shows it,
  // so rows arrowed past before the reader drew them stay unread (#520).
  // One that was unread is still opened as such until the selection moves (`kept`).
  const selectedRow = listed.find(t => t.id === selected)
  // Part of what is chosen: one in Junk may have the id of a conversation elsewhere, which it began (#850).
  const inJunk = selectedRow?.mailbox === 'spam'
  // Not the one Mail opened on: that is read when it is chosen (`open`).
  const broughtBack = Boolean(selectedRow && rowKept(selectedRow, back))
  const read = () => {
    if (!selected || showGrid) return
    const row = selectedRow
    if (row?.unread || conversationById(selected, null, undefined, inJunk)?.unread) {
      setKept(new Set(row ? rowThreads(row) : [selected]))
      markRead(selected, inJunk)
    } else if (!(row ? rowKept(row, kept) : kept.has(selected))) setKept(new Set())
  }
  // The selection read once the reader shows it: not one kept unread as it came (`unreadAsCame`), nor one whose read state
  // the person set before the reader drew it (`markAs`).
  const unreadAsCame = useRef<string | null>(null)
  /** Mark as read or unread: chosen and not yet shown, it is not then read as the reader draws it, undoing this. */
  const markAs = (t: Thread, unread: boolean) => {
    if (t.id === selected) unreadAsCame.current = selected
    announce(setUnread(rowThreads(t), unread))
  }
  useEffect(() => {
    // Back from a search, what was selected before it: nor is that read until it is chosen.
    const returned = selectedRow && cameBack(anchor, listName)
    if (returned) setBack(new Set(rowThreads(selectedRow)))
    unreadAsCame.current = returned || broughtBack ? selected : null
    if (!returned && !broughtBack && selected) setBack(NONE)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selected, inJunk, showGrid])
  useEffect(() => {
    if (shownId === selected && unreadAsCame.current !== selected) read()
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selected, inJunk, shownId, showGrid])

  // A place gone to with a message further down than its pages go (chosen in a search, then left): its rows down to it.
  useEffect(() => {
    if (!filters && !mediaPlace && selectedRow) void loadThrough(view, rowThreads(selectedRow))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [listName])

  // Where Mail is, kept as it changes for the next time it opens: not a search, but the mailbox behind it as it was. Of
  // Media, the Outbox and Drafts only the place; and no message of an account being signed out of (its mail goes next).
  // Nor before the place has come: waiting for the first sign-in is not being left in an Inbox with nothing selected.
  const gone = (id: string) => {
    const of = threadById(id)?.account
    return Boolean(accounts && of && !signedIn.some(email => email.toLowerCase() === of))
  }
  const placeNow = showOutbox ? 'outbox' : place
  const threadsNow = selectedRow && !showOutbox && (inSmart || (view !== 'media' && view !== 'drafts')) ? rowThreads(selectedRow).filter(id => !gone(id)).join('\n') : ''
  const keeps = SOURCE === 'service' && !opened && (!filters || Boolean(inSmart)) && !returning && placeLoaded && (smart === null || smartMailboxes !== null)
  useEffect(() => {
    if (keeps) keepWhereLeft({ place: placeNow, threads: threadsNow ? threadsNow.split('\n') : [] })
  }, [keeps, placeNow, threadsNow])

  // Leaving the list lets go of `kept` (what was read in an unread list goes by itself: unreadStays.ts). And coming
  // back to a list is not a removal from it: the selection doesn't slide onto the next conversation (which,
  // in Unread, would mark it read unasked), so the conversation to go on to is let go, and, in a search, what was
  // selected in the place it began in.
  const listChanges = useRef(0)
  useEffect(() => {
    if (listChanges.current++ === 0) return
    setKept(new Set())
    // Not one set since this render, by a key pressed as it was drawn: that is of the list gone to (#129).
    setAnchor(a => (a === anchor && (a.next || a.behind) ? { ...a, next: null, behind: null } : a))
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [unreadOnly, view, account, smart])

  // What the list shows selected becomes the chosen one (selection.ts, `settled`): a first row picked in a place the
  // person opened stays selected as mail arrives above it, a place opened empty picks none as mail arrives in it, and a
  // list the window went to on its own (a search typed or cleared, Unread Only, an account signing out) picks nothing.
  // A place's first row waits while its rows are still to come (`rowsPending`).
  useEffect(() => {
    const ids = listed.map(t => t.id)
    setAnchor(a => {
      // Changed since this render: a key pressed as it was drawn, before this ran. These rows are the ones before it,
      // and would let go of the conversation it goes on to; the render it brings settles it by its own (#129).
      if (a !== anchor) return a
      const at = placed(a)
      const next = settled(ids, at, listName, rowsPending, behindSearch().map(t => t.id))
      return next === at ? a : next
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [listed, inPlace, listName, anchor, rowsPending])

  // Back to every account's as an account's section goes: a list the person didn't open, so no first row of it is
  // picked and read (selection.ts: only `opening` picks one).
  const accountSeen = useRef(false)
  useEffect(() => {
    if (account === null || !accounts) return
    if (accountShown) {
      accountSeen.current = true
      return
    }
    // Mail was left in an account it is no longer signed in to: the Inbox, nothing selected.
    if (!accountSeen.current && !signedIn.includes(account)) {
      theirs()
      setView('inbox')
    }
    setAccount(null)
  }, [account, accounts, accountShown])

  // A new search, kind or place starts on its grid again.
  useEffect(() => setReading(false), [query, scope, view, smart])

  const showUnreadOnly = (on: boolean) => {
    theirs()
    setUnreadOnly(on)
  }

  /** Leaves the search; the next one starts on All. */
  const clearSearch = () => {
    setQuery('')
    setScope('all')
  }

  // A person's page asks to show a thread here.
  useDeskEvent<{ id: string }>(SHOW_THREAD, e => {
    const t = threadById(e.payload.id)
    // Only the first Mail window answers: a search window keeps its search.
    if (!t || opened) return
    takePendingThread()
    clearSearch()
    setSmart(null)
    setView(placeOf(t))
    setAccount(null)
    setUnreadOnly(false)
    theirs()
    // The message Mail opened on, asked for: read now, as in `open`.
    if (broughtBack && rowHolding([selectedRow!], t.id)) read()
    setBack(NONE)
    setAnchor(anchorInPlace(t))
    rowEvent({ kind: 'place' })
    desk.focus('mail')
  })

  const announce = (label: string) =>
    toast.show({
      id: 'undo',
      message: label === 'Move to Trash' ? 'Moved to Trash' : label === 'Move to Junk' ? 'Moved to Junk' : label === 'Not junk' ? 'Moved to Inbox' : label === 'Archive' ? 'Archived' : label === SPLIT_LABEL ? 'Moved to a new conversation' : label === MOVE_BACK_LABEL ? 'Moved back to the original conversation' : label,
      action: { label: 'Undo', onSelect: () => undo() },
      duration: 7000,
    })

  /** Archive and Move to Trash, for the Message menu, the row's menu and its swipe: the threads of the row it can take, with Undo; the selection moves to the next. */
  const archive = (t: Thread, row?: string) => {
    leaving(t, row)
    announce(moveTo(rowThreadsThat(t, canArchive), 'archive'))
  }
  const trash = (t: Thread, row?: string) => {
    leaving(t, row)
    announce(moveTo(rowThreadsThat(t, canTrash), 'trash'))
  }
  const flag = (t: Thread, row?: string) => {
    leaving(t, row)
    announce(setFlagged(rowThreads(t), !t.flagged) === 'Flag' ? 'Flagged' : 'Unflagged')
  }

  const junk = (t: Thread, row?: string) => {
    leaving(t, row)
    announce(moveTo(rowThreadsThat(t, canJunk), 'spam'))
  }

  /** Move to Inbox, for the Message menu, the row's menu, the Trash's swipe and the reader's bar in Quiet and Junk. */
  const toInbox = (t: Thread, row?: string) => {
    leaving(t, row)
    announce(backToInbox(rowThreadsThat(t, canBackIn)))
  }

  // Always keep in Inbox (#428): a rule for all the sender's mail, this one's too; Undo, and Settings › Quiet, take it back.
  const canAlways = (t: Thread) => {
    const who = quietSender(t)
    return Boolean(who && quietRules && !quietRules.some(r => r.from === who.email.toLowerCase() && !r.subject))
  }
  /** Whose mail is asked about before it is kept in the Inbox for good, as that changes Gmail; and what it changes there. */
  const [always, setAlways] = useState<{ readonly thread: Thread; readonly email: string; readonly change: GmailChange } | null>(null)
  const askAlways = async (t: Thread) => {
    const email = quietSender(t)?.email.toLowerCase()
    if (!email) return
    if (SOURCE !== 'service') return alwaysInbox(t)
    const change = await changeOf([...quietRulesNow(), ruleFor(email)])
    if (typeof change === 'string') return toast.show({ message: change, tone: 'bad' })
    setAlways({ thread: t, email, change })
  }
  const alwaysInbox = async (t: Thread) => {
    const who = quietSender(t)
    if (!who) return
    const rule = ruleFor(who.email.toLowerCase())
    const goes = (x: Thread) => placeOf(x) === 'quiet' && quietSender(x)?.email.toLowerCase() === rule.from
    leaving(t, undefined, goes)
    // Shown at once, as a move is: gone only once the service sends them, the selection wouldn't go on to the next.
    const filed = new Map(SOURCE === 'service' ? allThreads().filter(goes).map(x => [x.id, x.quiet]) : [])
    sortQuiet(x => (filed.has(x.id) ? undefined : x.quiet))
    const failed = await saveQuietRules([...quietRulesNow(), rule])
    if (failed) {
      sortQuiet(x => (x.mailbox === 'inbox' ? (filed.get(x.id) ?? x.quiet) : x.quiet))
      // The rule may be kept all the same, its answer lost: then they are where the service has them.
      if (filed.size) void refreshThreads([...filed.keys()]).catch(() => {})
      return toast.show({ message: failed, tone: 'bad' })
    }
    // Refused (another window changed the rules), it can be pressed again: by then those there are have been read.
    const takeBack = async () => {
      const no = await saveQuietRules(quietRulesNow().filter(r => r.id !== rule.id))
      if (no) toast.show({ message: no, tone: 'bad', action: { label: 'Undo', onSelect: () => void takeBack() } })
    }
    toast.show({
      // In place of the last step's toast, and gone with Edit › Undo, which takes this back in its turn (as deleteDraft's).
      id: 'undo',
      message: `Mail from ${who.name || who.email} stays in your Inbox.`,
      action: { label: 'Undo', onSelect: pushStep('Always keep in Inbox', () => void takeBack()) },
      duration: 7000,
    })
  }

  // Given to every row, so the same functions from draw to draw (list.tsx), each acting on the window as it is then.
  const now = useLatest({ flag, toInbox, trash })
  const actions = useCallback((t: Thread, row: string): { leading: RowAction; trailing: RowAction } => ({
    leading: { label: t.flagged ? 'Unflag' : 'Flag', icon: <Icon name="flag" size={18} />, tone: 'flag', removes: false, run: () => now.current.flag(t, row) },
    trailing:
      t.mailbox === 'trash'
        ? { label: 'Inbox', icon: <Icon name="inbox" size={18} />, tone: 'neutral', removes: true, run: () => now.current.toInbox(t, row) }
        : { label: 'Trash', icon: <Icon name="trash" size={18} />, tone: 'bad', removes: true, run: () => now.current.trash(t, row) },
  }), [now])

  // A draft made elsewhere (in the account's Drafts, #43): opened in Compose, its body read first so it opens whole. By
  // its row double-clicked or Return on it, as in Apple Mail, the reader's button, the Message menu and the row's menu.
  const [openingDraft, setOpeningDraft] = useState<string | null>(null)
  const madeElsewhere = (t: Thread) => t.messages.findLast(m => m.draft)
  const openDraft = (t: Thread) => {
    const m = madeElsewhere(t)
    if (m && openingDraft !== m.id) openVersion(m.id, t.id)
  }
  const openVersion = (id: string, thread: string) => {
    setOpeningDraft(id)
    void (SOURCE === 'service' ? loadDraft : loadBodies)(messageHolding(id)?.thread.id ?? thread).then(filesKnown => {
      setOpeningDraft(now => (now === id ? null : now))
      // Another version of it came meanwhile (just flagged here, or edited in Outlook): that is the one to open.
      const now = messageHolding(id) ? undefined : draftVersionNow(id)
      if (now) return openVersion(now, thread)
      // Not come: opened, it would show only its first words as if they were all of it. Gone meanwhile (sent, or a newer
      // version of it made, elsewhere): a blank message.
      const held = messageHolding(id)
      if (!held) toast.show({ id: 'open-draft', message: 'This draft was changed, sent or deleted on another device. If it’s still in Drafts, open it again from there.', tone: 'bad' })
      else if (held.message.loaded === false) toast.show({ id: 'open-draft', message: 'Mail couldn’t get this draft’s text. Try again in a moment.', tone: 'bad' })
      else if (filesKnown === false) toast.show({ id: 'open-draft', message: 'Mail couldn’t find out what files are on this draft. Try again in a moment.', tone: 'bad' })
      // The service keeps no draft with more: what was written in it would be lost.
      else if ((held.message.attachments?.length ?? 0) > MOST_FILES) toast.show({ id: 'open-draft', message: `This draft has more than ${MOST_FILES} files, the most Mail can send. Open it in the app it was made in.`, tone: 'bad' })
      else onCompose(serverDraftRoute(id))
    })
  }

  // A row's right-click menu: its actions, on that row, as the Message menu names them.
  const rowMenu = (t: Thread, row: string): MenuItem[] => [
    ...(madeElsewhere(t) ? [menuAction('Open draft', () => openDraft(t)), menuSeparator()] : []),
    menuAction(t.unread ? 'Mark as read' : 'Mark as unread', () => markAs(t, !t.unread), { shortcut: 'mod+shift+m' }),
    menuAction(t.flagged ? 'Unflag' : 'Flag', () => flag(t, row), { shortcut: 'mod+shift+l' }),
    menuSeparator(),
    menuAction('Reply', () => answerWith('reply', t)),
    menuAction('Reply all', () => answerWith('replyAll', t), { shortcut: 'mod+shift+r' }),
    menuAction('Forward', () => answerWith('forward', t), { shortcut: 'mod+shift+f' }),
    menuSeparator(),
    // Those that can take any of the row's mail (#803, #806), as the Message menu has them (HIG §6 Lists).
    ...(rowThreadsThat(t, canBackIn).length ? [menuAction(toInboxLabel(rowThreadsThat(t, canBackIn)), () => toInbox(t, row), { shortcut: TO_INBOX_KEY })] : []),
    ...(rowThreadsThat(t, canArchive).length ? [menuAction('Archive', () => archive(t, row), { shortcut: archiveKey() })] : []),
    ...(rowThreadsThat(t, canJunk).length ? [menuAction('Move to Junk', () => junk(t, row))] : []),
    ...(rowThreadsThat(t, canTrash).length ? [menuAction('Move to Trash', () => trash(t, row), { shortcut: 'mod+backspace' })] : []),
  ]

  /** The person opens a place (the sidebar, a shortcut): the only list change that picks its first row (selection.ts). */
  const goTo = (v: ViewId, acct: string | null = null) => {
    clearSearch()
    // Not the mailbox already shown: the message Mail was left on still comes.
    if (v !== view || acct !== account || smart !== null) theirs()
    setInOutbox(false)
    setSmart(null)
    setView(v)
    setAccount(acct)
    setAnchor(a => opening(a, listKey(placeId(v, acct), '', 'all', unreadOnly)))
    rowEvent({ kind: 'place' })
    // Choosing Media again, while reading a message from it, goes back to the grid; like the mail search, Media's own
    // starts afresh.
    setReading(false)
    setMediaKind('all')
    setMediaQuery('')
  }

  /** Opens a smart mailbox, as [goTo] a place. */
  const goToSmart = (id: string) => {
    clearSearch()
    theirs()
    setInOutbox(false)
    setSmart(id)
    setAnchor(a => opening(a, listKey(smartPlace(id), '', 'all', unreadOnly)))
    rowEvent({ kind: 'place' })
    setReading(false)
  }
  // Made or edited in a sheet: the one there is, or the words a new one starts from.
  const [editing, setEditing] = useState<SmartMailbox | { readonly words: string } | null>(null)
  const smartUnread = useSmartUnread(smartMailboxes)
  const refused = (failed: string | null) => {
    if (failed) toast.show({ message: failed, tone: 'bad' })
  }
  // One for as long as the sheet is open: Save pressed again, as the answer to the first was lost, makes no second one.
  const nextId = useRef('')
  const keepSmart = async (said: Omit<SmartMailbox, 'id'>): Promise<string | null> => {
    const all = smartMailboxes ?? []
    const one = { id: editing && 'id' in editing ? editing.id : nextId.current, ...said }
    const failed = await saveSmart(all.some(m => m.id === one.id) ? all.map(m => (m.id === one.id ? one : m)) : [...all, one])
    if (!failed && !(editing && 'id' in editing)) {
      goToSmart(one.id)
      made.current = true
    }
    return failed
  }
  useEffect(() => {
    if (editing) nextId.current = crypto.randomUUID()
  }, [editing])
  const places = useRef<HTMLDivElement>(null)
  const made = useRef(false)
  // What a new one's sheet opened from, a search's button, goes with the search: the keyboard goes to the mailbox made.
  useEffect(() => {
    if (editing || !made.current) return
    made.current = false
    if (document.activeElement === document.body) places.current?.querySelector<HTMLElement>('[data-current]')?.focus({ preventScroll: true })
  }, [editing])
  const moveSmart = async (id: string, by: number) => {
    const all = [...(smartMailboxes ?? [])]
    const at = all.findIndex(m => m.id === id)
    const [one] = all.splice(at, 1)
    all.splice(at + by, 0, one!)
    refused(await saveSmart(all))
  }
  const deleteSmart = async (m: SmartMailbox) => {
    const at = (smartMailboxes ?? []).findIndex(x => x.id === m.id)
    // The keyboard goes from it, before it goes, to the place then open rather than nowhere.
    const item = (id: string) => places.current?.querySelector<HTMLElement>(`[data-item="${CSS.escape(id)}"]`)
    if (document.activeElement === item(smartPlace(m.id))) item(smart === m.id ? 'inbox' : place)?.focus({ preventScroll: true })
    if (smart === m.id) goTo('inbox')
    const failed = await saveSmart((smartMailboxes ?? []).filter(x => x.id !== m.id))
    if (failed) return refused(failed)
    toast.show({
      id: 'smart-deleted',
      message: `Deleted “${m.name}”. Its mail stays where it is.`,
      action: { label: 'Undo', onSelect: () => void saveSmart(smartNow.current?.toSpliced(at, 0, m) ?? [m]).then(refused) },
      duration: 7000,
    })
  }
  // An Undo pressed later puts it back among those there are then.
  const smartNow = useLatest(smartMailboxes)
  const smartItems = (id: string | undefined): MenuItem[] => {
    const all = smartMailboxes ?? []
    const at = all.findIndex(m => m.id === id)
    const m = all[at]
    return m
      ? [
          menuAction('Edit…', () => setEditing(m)),
          menuSeparator(),
          menuAction('Move up', () => void moveSmart(m.id, -1), { disabled: at === 0 }),
          menuAction('Move down', () => void moveSmart(m.id, 1), { disabled: at === all.length - 1 }),
          menuSeparator(),
          menuAction('Delete', () => void deleteSmart(m)),
        ]
      : []
  }
  // The sidebar's own menu, on a smart mailbox: elsewhere in it, none (the press isn't handed on).
  const menuFor = useRef<string | undefined>(undefined)
  const smartMenu = useContextMenu({ label: 'Smart mailbox actions', items: () => smartItems(menuFor.current) })
  const onSmart = (e: { readonly target: EventTarget; currentTarget: EventTarget }): boolean => {
    const item = (e.target as Element).closest<HTMLElement>('[data-item]')
    menuFor.current = (item && smartIdOf(item.dataset.item!)) || undefined
    if (!item || menuFor.current === undefined) return false
    // The menu's own item, not the box round the sidebar: it opens there from the keyboard, and gives the focus back to it.
    e.currentTarget = item
    return true
  }
  useCommand(Commands.newSmartMailbox, () => setEditing({ words: query.trim() }), { enabled: !opened && smartMailboxes !== null })
  // The menu bar's, on the one open.
  const smartAt = inSmart ? smartMailboxes!.indexOf(inSmart) : -1
  useCommand(Commands.editSmartMailbox, () => inSmart && setEditing(inSmart), { enabled: smartAt >= 0 })
  useCommand(Commands.moveSmartMailboxUp, () => inSmart && void moveSmart(inSmart.id, -1), { enabled: smartAt > 0 })
  useCommand(Commands.moveSmartMailboxDown, () => inSmart && void moveSmart(inSmart.id, 1), { enabled: smartAt >= 0 && smartAt < smartMailboxes!.length - 1 })
  useCommand(Commands.deleteSmartMailbox, () => inSmart && void deleteSmart(inSmart), { enabled: smartAt >= 0 })

  useCommand(Commands.trash, () => thread && trash(thread), { enabled: Boolean(thread && rowThreadsThat(thread, canTrash).length) })
  useCommand(Commands.archive, () => thread && archive(thread), { enabled: Boolean(thread && rowThreadsThat(thread, canArchive).length) })
  useCommand(Commands.toInbox, () => thread && toInbox(thread), { enabled: Boolean(thread && rowThreadsThat(thread, canBackIn).length) })
  useCommand(Commands.junk, () => thread && junk(thread), { enabled: Boolean(thread && rowThreadsThat(thread, canJunk).length) })
  const windowId = useWindowId()
  const notJunk = Boolean(thread && toInboxLabel(rowThreadsThat(thread, canBackIn)) === 'Not junk')
  useEffect(() => {
    if (!windowId) return
    setJunkChosen(windowId, notJunk)
    return () => setJunkChosen(windowId, false)
  }, [windowId, notJunk])
  useCommand(Commands.flag, () => thread && flag(thread), { enabled: Boolean(thread) })
  // The chosen one not yet read as the reader draws it (#520) is read first, as choosing read it before: the toggle then
  // leaves it unread, as arrowing onto a row and pressing Shift-Command-M always has.
  useCommand(Commands.toggleRead, () => {
    if (!thread) return
    const waiting = thread.id === selected && shownId !== selected && unreadAsCame.current !== selected
    if (waiting) read()
    markAs(thread, waiting || !thread.unread)
  }, { enabled: Boolean(thread) })
  useCommand(Commands.unreadOnly, () => showUnreadOnly(!unreadOnly))
  // Media's grid has no mail search beside it: Find searches Media.
  useCommand(Commands.findInMail, () => {
    if (!mediaBrowse) return findIn(searchField.current)
    flushSync(() => setReading(false))
    findIn(mediaSearch.current)
  })
  useCommand(Commands.showMedia, () => goTo('media'))
  // New message, the button or File › New message with this window in front, starts from the account it shows.
  const newMessage = () => onCompose(newMessageRoute(accountShown && !smartOpen ? account : null))
  useCommand(Commands.compose, newMessage)
  // From one account's own mailbox (not a search), a reply answers what that mailbox shows: the menu's or the reader's.
  const answering = accountShown && !hits ? account : null
  // The menu's answers the list's selection; the reader's buttons, what the reader shows (not yet that, just after a click: #520).
  const answerWith = (mode: 'reply' | 'replyAll' | 'forward', t = thread) => t && onCompose(answerRoute(mode, t.id, answering, t.mailbox === 'spam'))
  // Move to a new conversation: the reader stays on the conversation it shows, which the message leaves; Undo is in the toast.
  const splitMessage = (id: string) =>
    void splitOff(id).then(done => ('error' in done ? toast.show({ message: done.error, tone: 'bad' }) : announce(done.label)))
  // Move back to the original conversation: the conversation shown leaves the list, joining another, and the reader
  // goes with the message to the one it joined (not to whichever row is below).
  const moveMessageBack = (id: string) => {
    const chosen = anchor.id
    const holder = threads.find(t => t.messages.some(m => m.id === id))?.id
    void moveBack(id).then(done => {
      if ('error' in done) return toast.show({ message: done.error, tone: 'bad' })
      if (holder) setAnchor(a => (a.id === chosen ? choosing(a, holder, a.list) : a))
      announce(done.label)
    })
  }
  // A sender card's buttons: a new message to them from the account the mail shown came to (as Reply), and their mail as a search.
  const cardActions: CardActions = {
    onNewMessage: (address, from) => onCompose(newMessageRoute(from ?? inReader?.account ?? null, address)),
    onShowFrom: address => {
      setQuery(`from:${address}`)
      setScope('all')
    },
  }
  useCommand(Commands.openDraft, () => thread && openDraft(thread), { enabled: Boolean(thread && madeElsewhere(thread)) })
  useCommand(Commands.reply, () => answerWith('reply'), { enabled: Boolean(thread) })
  useCommand(Commands.replyAll, () => answerWith('replyAll'), { enabled: Boolean(thread) })
  useCommand(Commands.forward, () => answerWith('forward'), { enabled: Boolean(thread) })
  useCommand(Commands.next, () => step(1), { enabled: (mediaBrowse ? files : listed).length > 0 && !showOutbox })
  useCommand(Commands.previous, () => step(-1), { enabled: (mediaBrowse ? files : listed).length > 0 && !showOutbox })
  // The toast for what it takes back goes with it: its Undo would take back the step before (issue #131).
  const takeBack = () => {
    if (undo()) toast.dismiss('undo')
  }
  useCommand(Commands.undo, takeBack, { enabled: () => !isEditing() })

  const step = (by: number) => {
    // The list's rows, as ↓ and ↑ go them: a search's Top hits, then its results.
    if (!mediaBrowse) {
      const next = rowStep(rows, thread ? shown : null, by)
      if (next) open(next.thread.id, next.key)
      return
    }
    // In Media's grid, the messages its files came in, as the grid shows them; the list is hidden.
    // A row of the grid's is its conversation's, once: copies of a file in two accounts aren't stepped through twice.
    const rowOf = new Map(listed.flatMap(r => (r.members ?? [r.id]).map(m => [m, r.id] as const)))
    const order = [...new Set(threadsOf(files).map(t => rowOf.get(t.id) ?? t.id))]
    const i = thread ? order.indexOf(thread.id) : -1
    const next = order[Math.max(0, Math.min(order.length - 1, i + by))]
    if (next) open(next)
  }

  /** Choosing a conversation (`row`: the list's row it was chosen in, null outside the list; see rows.ts): in a media place, the grid gives way to the message. */
  const open = (id: string, row: string | null = null) => {
    // The message Mail opened on, chosen again: read now, as the selection doesn't change.
    if (id === selected && broughtBack) read()
    choose(id)
    rowEvent({ kind: 'open', row })
    if (mediaPlace) setReading(true)
  }

  const count = (v: ViewId, acct: string | null = null) => {
    const there = conversationsIn(inAccount(threads, acct), v, v !== 'drafts')
    const n = v === 'drafts' ? there + closedDrafts(draftsHere, acct).length : there
    return n > 0 ? n : undefined
  }

  // A scroll bar that takes room (Windows', GNOME's with overlay scrolling off) takes it from the sidebar's narrowest
  // width, which holds the mailboxes' words only without one: that much more (#710). Once, as Mail opens.
  const [sideBar] = useState(() => scrollBarWidth('desk-sidebar'))
  const sidebar = (
    <div className="mail-side">
      {/* A plain button, not the accent's: Return doesn't press it, and the mailbox chosen is what the accent marks (HIG §6). */}
      <div className="mail-side-head" ref={sideHead} data-fold={headFold}>
        {/* Named "New message" with its words shown or hidden (WCAG 2.5.3); its tooltip says so where only its icon is. */}
        <Button icon={<Icon name="compose" />} aria-label="New message" title={headFold === 'icons' ? 'New message' : undefined} onClick={newMessage}>
          <span className="new-message-label">New message</span>
        </Button>
        {/* A button as New message is, its height and edge (#268), and as wide a share of the row (#440). It folds as New
            message does (#464): icon and word, the word alone, the icon alone, as the row has room for both as drawn
            (useFold). Named "Invite", shown or hidden, so the name starts with what is seen (WCAG 2.5.3); its tooltip says
            what it makes. */}
        {onInvite && (
          <Button className="new-invite-button" icon={<Icon name="calendar" />} aria-label="Invite" title="New invitation" onClick={() => { theirs(); onInvite() }}>
            <span className="new-invite-label">Invite</span>
          </Button>
        )}
      </div>
      <div
        ref={places}
        className="mail-places"
        data-desk-context-menu
        onContextMenu={e => onSmart(e) && smartMenu.target.onContextMenu(e)}
        onKeyDown={e => onSmart(e) && smartMenu.target.onKeyDown(e)}
        onPointerDown={e => onSmart(e) && smartMenu.target.onPointerDown(e)}
      >
        <Sidebar
          label="Mailboxes"
          value={showOutbox ? 'outbox' : filters && !inSmart ? '' : place}
          onChange={id => {
            const chosen = smartIdOf(id)
            if (chosen) return goToSmart(chosen)
            if (id !== 'outbox') {
              const { view: v, account: acct } = placeOfId(id)
              return goTo(v as ViewId, acct)
            }
            clearSearch()
            theirs()
            setSmart(null)
            setInOutbox(true)
          }}
          sections={[
            {
              id: 'mailboxes',
              label: 'Mailboxes',
              items: [
                ...(['inbox', 'flagged', 'drafts'] as const).map(v => ({ id: v, label: VIEWS[v], icon: <Icon name={ICONS[v]} />, badge: count(v) })),
                ...(queued.length > 0 ? [{ id: 'outbox', label: 'Outbox', icon: <Icon name="sent" />, badge: queued.length }] : []),
                ...(['sent', 'archive', 'trash', 'spam'] as const).map(v => ({ id: v, label: VIEWS[v], icon: <Icon name={ICONS[v]} />, badge: count(v) })),
              ],
            },
            // With more than one account, each has its own mailboxes under it, as in Apple Mail; those above hold all.
            // Each folds away under its name (#734), remembered per account as the panes' widths are: a view, not a
            // setting. Folded, it shows its Inbox's unread count, the number its Inbox row shows, so new mail isn't
            // hidden. The mailboxes above and Sorted for you don't fold. Folding over the open mailbox keeps it open: Desk
            // marks the heading as holding it, as a Mac does.
            ...(signedIn.length > 1
              ? signedIn.map(email => {
                  const unread = count('inbox', email)
                  return {
                    id: `account:${email}`,
                    label: labels.get(email) ?? email,
                    // A name, not a label Mail chose (HIG §2 Typography); mail.css draws every heading so already.
                    asWritten: true,
                    collapsible: true,
                    remember: accountFold(email),
                    summary: unread && <span role="img" aria-label={`${unread} unread`}>{unread}</span>,
                    items: ACCOUNT_MAILBOXES.map(v => ({ id: placeId(v, email), label: VIEWS[v], icon: <Icon name={ICONS[v]} />, badge: count(v, email) })),
                  }
                })
              : []),
            // Searches kept as mailboxes (#7), once there is one: made from a search, or File › New smart mailbox….
            ...(smartMailboxes?.length
              ? [{
                  id: 'searches',
                  label: 'Smart mailboxes',
                  items: smartMailboxes.map(m => {
                    const unread = smartUnread.get(m.id)
                    return { id: smartPlace(m.id), label: m.name, icon: <Icon name="search" />, badge: unread ? countWords(unread) : undefined }
                  }),
                }]
              : []),
            {
              id: 'smart',
              label: 'Sorted for you',
              items: (['quiet', 'media'] as const).map(v => ({ id: v, label: VIEWS[v], icon: <Icon name={ICONS[v]} />, badge: v === 'quiet' ? count(v) : undefined })),
            },
          ]}
        />
      </div>
      {smartMenu.menu}
      {editing && <SmartMailboxSheet mailbox={editing} onSave={keepSmart} onDone={() => setEditing(null)} />}
      {/* A search window beside it doesn't say it twice. */}
      {!opened && <KeyringNotice />}
      {!opened && <UpdateNotice />}
    </div>
  )

  const searchFor = (words: string) => {
    theirs()
    setQuery(words)
    if (words.trim()) return
    // A new search starts on All. Its last part taken away, the chips go: the keyboard goes to the words.
    setScope('all')
    searchField.current?.focus()
  }

  // What empties Junk (#850): with Gmail's among what is listed, Gmail's rule, the one that is known.
  const junkOfGmail = SOURCE !== 'service' || (accounts?.accounts ?? []).some(a => hasSignIn(a) && (a.provider ?? 'gmail') === 'gmail' && (account === null || accountName(a) === account))

  const header = (
    <div className="list-head">
      <div className="search">
        <Icon name="search" />
        <input
          ref={searchField}
          type="search"
          aria-label={ofJunk ? 'Search Junk' : 'Search mail'}
          placeholder={ofJunk ? 'Search Junk' : SOURCE === 'service' ? 'Search' : 'Search in plain words'}
          value={query}
          onChange={e => searchFor(e.target.value)}
          onKeyDown={e => {
            if (isFieldKey(e)) return e.stopPropagation()
            // A search window has no Open in window: it is one already.
            if (e.key === 'Enter' && (e.metaKey || e.ctrlKey) && query.trim() && !opened && !ofJunk) {
              e.preventDefault()
              onSearchWindow(query.trim())
              clearSearch()
              return
            }
            // ↓ goes to the results, choosing the first when none is: a search picks none by itself (selection.ts).
            if (e.key === 'ArrowDown') {
              e.preventDefault()
              const results = e.currentTarget.closest('.list-pane')?.querySelector<HTMLElement>('[role="listbox"]')
              results?.focus()
              if (results && !selected && rows[0]) open(rows[0].thread.id, rows[0].key)
            }
          }}
        />
      </div>
      {inSmart ? (
        <div className="understood">
          <div className="list-title">
            <h2>
              {inSmart.name}
              {/* Of unread mail, what is left to read, as in any mailbox: what was read stays in the list. */}
              {listCount(!nothingYet, `${(openFilters?.unread ? listed.filter(t => t.unread) : listed).length}${searchMore ? '+' : ''}`)}
            </h2>
            <SegmentedControl
              size="small"
              label="Show"
              value={unreadOnly ? 'unread' : 'all'}
              onChange={v => showUnreadOnly(v === 'unread')}
              options={[
                { value: 'all', label: 'All' },
                { value: 'unread', label: 'Unread' },
              ]}
            />
          </div>
          <div className="list-title">
            <div className="chips">
              {chips(smartRead!).map(c => (
                <span key={c} className="chip">{c}</span>
              ))}
            </div>
            <Button intent="quiet" size="small" onClick={() => setEditing(inSmart)}>Edit…</Button>
          </div>
        </div>
      ) : filters ? (
        <div className="understood">
          <div className="list-title">
            {/* What was searched: every account's mail, whichever mailbox the search began in, but for Junk's own. */}
            <h2 aria-live="polite">
              {ofJunk ? 'Junk' : 'All mail'}
              {listCount(!nothingYet, foundLabel(scope, files.length, found))}
            </h2>
            <SegmentedControl
              size="small"
              label="Show"
              value={scope}
              onChange={setScope}
              options={[
                { value: 'all', label: 'All' },
                { value: 'messages', label: 'Messages' },
                { value: 'media', label: 'Media' },
              ]}
            />
          </div>
          <div className="list-title">
            {/* "From" one person in your contacts: their photo there (#481), as the address book has it. */}
            <RuleChips words={query} saved={people} photo={fromPhoto} onWords={searchFor} onChoosing={setChoosingFrom} />
            {/* A search window and a smart mailbox look in all mail, so never in Junk. */}
            {!opened && !ofJunk && (
              <div className="understood-actions">
                {smartMailboxes && (
                  <Button intent="quiet" size="small" onClick={() => setEditing({ words: query.trim() })}>
                    Save as smart mailbox…
                  </Button>
                )}
                <Button
                  intent="quiet"
                  size="small"
                  title="Ctrl+Enter in the search field does this too"
                  onClick={() => {
                    onSearchWindow(query.trim())
                    clearSearch()
                  }}
                >
                  Open in window
                </Button>
              </div>
            )}
          </div>
          <ModelNote job="understand" what="Understood" />
        </div>
      ) : showOutbox ? (
        <div className="list-title">
          <h2>
            Outbox
            <span className="list-count">{queued.length}</span>
          </h2>
        </div>
      ) : (
        <div className="list-title">
          <h2>
            {VIEWS[view]}
            {listCount(placeHere, view === 'media' ? `${files.length} files` : shownCount + keptHere)}
          </h2>
          {view !== 'media' && (
            <SegmentedControl
              size="small"
              label="Show"
              value={unreadOnly ? 'unread' : 'all'}
              onChange={v => showUnreadOnly(v === 'unread')}
              options={[
                { value: 'all', label: 'All' },
                { value: 'unread', label: 'Unread' },
              ]}
            />
          )}
        </div>
      )}
      {!filters && !showOutbox && ofJunk && (
        <div className="quiet-banner">
          {junkOfGmail ? 'Gmail deletes mail in Junk after about 30 days, and Mail’s copy goes too.' : 'Your mail provider may delete mail in Junk after a while, and Mail’s copy goes too.'}
        </div>
      )}
      {!filters && !showOutbox && view === 'inbox' && quietCount > 0 && (
        <div className="quiet-banner">
          <Icon name="quiet" />
          <button type="button" className="link" onClick={() => goTo('quiet')}>
            {quietCount} newsletters and notifications in Quiet{quietUnread ? `, ${quietUnread} unread` : ''}
          </button>
          <InfoTip label="Why are these in Quiet?" align="end">
            {modelDoes('quiet')
              ? `${MODELS.quiet} moves mail that a sender sends to many people (newsletters, receipts, alerts) out of the Inbox, so the Inbox is people writing to you.`
              : 'Gmail puts these in its Promotions, Social, Updates and Forums categories, and Mail keeps those out of the Inbox.'}{' '}
            Nothing is hidden or deleted: Quiet keeps them, and Move to Inbox, at the top of one opened, brings it back.
          </InfoTip>
        </div>
      )}
    </div>
  )

  // A mail found by its subject alone can have no words to show (a picture and nothing else): then no card, only the results.
  const answerText = question && (ANSWERS[question.thread.id] ?? question.passage?.text)?.trim()
  const answer = question && answerText && (
    <aside className="answer" aria-label={modelDoes('answer') ? 'Answer' : 'Best match'}>
      <p>{answerText}</p>
      <div className="answer-foot">
        <button type="button" className="link" onClick={() => open(question.thread.id)}>
          From {person(question.passage?.from ?? question.thread.messages.at(-1)!.from).name}, <When iso={question.passage?.at ?? question.thread.messages.at(-1)!.at} />
        </button>
        <ModelNote job="answer" what="Answered" />
      </div>
    </aside>
  )

  const detail = (t: Thread): ReactNode => {
    const h = hitOf(t)
    if (!h || !filters?.topic.length) return null
    // Looking for pictures: say what is in the one that matched, not a sentence of the mail.
    const picture = searchFilters?.has ? h.matched.find(a => a.caption) : undefined
    if (picture?.caption) {
      return <FoundPicture caption={picture.caption} topic={filters.topic} />
    }
    return h.passage && <Passage text={h.passage.text} from={h.passage.from === t.messages.at(-1)!.from ? null : h.passage.from} topic={filters.topic} />
  }

  // Where each was written is told only while Drafts shows both kinds.
  const bothDrafts = keptHere > 0 && listed.length > 0

  const list = (
    // Escape leaves the search from the field or the results.
    <div
      className="list-pane"
      // A smart mailbox shows rows while the one Mail was left on is looked for further down: scrolled meanwhile, the list
      // stays there, as selecting that one would bring it into sight.
      onScrollCapture={inSmart && notHere}
      onKeyDown={e => {
        if (e.key !== 'Escape') return
        clearSearch()
        // The chips go with it: the keyboard goes from them to the field.
        if ((e.target as Element).closest('.rule')) searchField.current?.focus()
      }}
    >
      {header}
      {answer}
      {view === 'drafts' && !filters && <SavedDrafts account={account} onOpen={onCompose} />}
      {bothDrafts && <h3 className="saved-drafts-title">{ELSEWHERE_TITLE}</h3>}
      <MessageList
        label={inSmart ? inSmart.name : filters ? 'Search results' : bothDrafts ? ELSEWHERE_TITLE : VIEWS[view]}
        name={listName}
        atTop={Boolean(filters) && !inSmart && choseIn !== listName}
        reaching={reaching && !filters}
        still={filters ? searching : !placeHere}
        threads={listed}
        top={topHits}
        selected={selected}
        selectedRow={shown}
        onSelect={open}
        actions={actions}
        menu={showOutbox ? undefined : rowMenu}
        // Only a draft's own row: a conversation elsewhere that holds one is for reading.
        onOpen={t => ((view === 'drafts' && !filters) || t.mailbox === 'drafts') && openDraft(t)}
        onDelete={() => thread && rowThreadsThat(thread, canTrash).length && trash(thread)}
        onEndReached={filters ? searchMore : more}
        pull={pull}
        detail={filters && !inSmart ? detail : undefined}
        extra={hits ? (scope !== 'messages' && !inSmart ? t => hitOf(t)?.matched : undefined) : view === 'media' ? t => t.messages.flatMap(m => m.attachments ?? []) : undefined}
        badge={view === 'quiet' && !filters ? t => t.quiet && <QuietReason quiet={t.quiet} /> : undefined}
        empty={listEmpty({
          loaded: placeHere,
          failed: placeFailed,
          searching: Boolean(filters),
          place: VIEWS[view],
          empty: nothingYet ? (
            <SearchWait />
          ) : searchFailed ? (
            <p>Mail couldn’t search all your mail. Try again in a moment.</p>
          ) : filters ? (
            <p>{!inSmart ? nothingFound(filters) : unreadOnly ? `No unread mail in ${inSmart.name}.` : 'No mail matches yet. Mail that matches appears here.'}</p>
          ) : unreadOnly ? (
            <p>No unread mail in {VIEWS[view]}.</p>
          ) : view === 'drafts' ? (
            // Drafts written here are listed above: nothing more to say.
            keptHere > 0 ? null : <p>{DRAFTS_EMPTY}</p>
          ) : (
            <p>{VIEWS[view]} is empty.</p>
          ),
        })}
      />
    </div>
  )

  const outboxList = (
    <div className="list-pane">
      {header}
      <OutboxList />
    </div>
  )

  const right = showOutbox ? (
    <div className="reader-empty">
      <Icon name="sent" size={40} />
      <p>Messages wait here a few seconds, so you can undo them, and then they are sent.</p>
    </div>
  ) : showGrid ? (
    <MediaGrid
      label={filters || mediaQuery.trim() || mediaKind !== 'all' ? 'Matching pictures and files' : 'Pictures and files'}
      head={
        mediaBrowse ? (
          <>
            <SegmentedControl
              size="small"
              label="Kind"
              value={mediaKind}
              onChange={setMediaKind}
              options={[
                { value: 'all', label: 'All' },
                { value: 'photo', label: 'Photos' },
                { value: 'document', label: 'Documents' },
                { value: 'file', label: 'Other' },
              ]}
            />
            <div className="search">
              <Icon name="search" />
              <input
                ref={mediaSearch}
                type="search"
                aria-label="Search Media"
                placeholder="Search Media"
                value={mediaQuery}
                onChange={e => setMediaQuery(e.target.value)}
                onKeyDown={e => {
                  if (isFieldKey(e)) return e.stopPropagation()
                  if (e.key === 'Escape' && mediaQuery) {
                    e.preventDefault()
                    setMediaQuery('')
                  }
                }}
              />
            </div>
          </>
        ) : undefined
      }
      items={files}
      empty={mediaBrowse ? (mediaAsks ? mediaEmpty(mediaKind, mediaQuery) : listEmpty({ loaded: placeLoaded, failed: placeFailed, searching: false, place: VIEWS.media, empty: mediaEmpty(mediaKind, mediaQuery) })) : nothingYet || searchFailed ? null : undefined}
      // Narrowed, real mail: the next page of what the service found (none until its first answer), not of Media.
      onEndReached={mediaServed ? narrowedMedia.scrolledToEnd : mediaAsks ? undefined : filters ? searchMore : more}
      // As a row chosen (`open`): the message takes the grid's place, and no row of the list's is remembered.
      onOpen={f => open(f.thread.id)}
    />
  ) : (
    // By its messages, each: the conversation is made anew each time the window is drawn (`readerThread`), and the list
    // of them, where it is of several threads, each time one of those is read or flagged (`asOne`).
    <Drawn failed="Mail can’t show this conversation." of={inReader?.messages ?? []}>
      <Reader
        // Another's, though it has the same id (`inJunk`): opened as any other chosen is.
        key={inReader?.mailbox === 'spam' ? 'junk' : 'mail'}
        thread={inReader}
        account={hits ? null : account}
        leaving={inReader?.id !== thread?.id}
        wasUnread={Boolean(inReader && (inReader.unread || rowKept(inReader, kept)))}
        onReply={answerWith}
        draft={inReader && madeElsewhere(inReader) ? { opening: openingDraft === madeElsewhere(inReader)!.id, onOpen: () => openDraft(inReader) } : undefined}
        onSplit={splitMessage}
        onMoveBack={moveMessageBack}
        onToInbox={t => toInbox(t)}
        onAlwaysInbox={inReader && canAlways(inReader) ? t => void askAlways(t) : undefined}
        actions={cardActions}
        back={mediaPlace ? { label: filters ? 'Matching Media' : 'Media', onBack: () => setReading(false) } : undefined}
        // The list is loading its first page: the reader stays blank until it has a row to show (issue #37),
        // or the message Mail was left on.
        waiting={(rowsPending || returning) && !showOutbox}
      />
    </Drawn>
  )

  return (
    <>
    <Split side={sidebar} size={210} min={SIDEBAR_MIN + sideBar} max="30%" remember="mail.sidebar" label="Resize mailboxes">
      {/* Media fills the window beside the sidebar, as Photos does: the list column is for mail. */}
      {mediaBrowse && !showOutbox ? (
        right
      ) : (
        <Split side={showOutbox ? outboxList : list} size={380} min={280} max="55%" remember="mail.list" label="Resize message list">
          {right}
        </Split>
      )}
    </Split>
    <Alert
      open={always !== null}
      title={always ? `Always keep mail from ${always.email} in the Inbox?` : ''}
      message={always && askWords(always.change)}
      confirmLabel="Always keep in Inbox"
      onCancel={() => setAlways(null)}
      onConfirm={() => {
        setAlways(null)
        // Not once there is one: made in Settings, or another window, while this asked.
        if (always && canAlways(always.thread)) void alwaysInbox(always.thread)
      }}
    />
    </>
  )
}
