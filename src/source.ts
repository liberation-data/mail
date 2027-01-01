import { useSyncExternalStore } from 'react'
import type { Repeat } from './repeat'
import { pictureFrom } from './pictureUrls'
import { addPeople, hueOf, knownPeople, ME, ownAddresses, setOwnAddresses } from './data'
import type { Attachment, MailboxId, Message, Named, Person, Thread } from './data'
import { allThreads, asking, conversationById, dropThreadsBefore, mergeThreads, messageHolding, newestFirst, setBodies, setChangeSink, setSplitter, threadById, threadsBefore } from './store'
import type { Change, Failed, StepOf, ViewId } from './store'
import type { Draft } from './drafts'
import type { Filters, Hit } from './search'
import type { MediaKind } from './others'
import { aroundMonth, matching, searchedIn } from './search'
import { plainPreview } from './plainPreview'
import { shownName } from './senderCheck'
import { placeOfId } from './selection'
import { whereLeft } from './whereLeft'
import { savedPeopleChanged } from './savedPeople'
import { summariesChanged } from './summaryEvents'
import { playSound } from './sounds'

/*
 * Where the mail comes from. By default the made-up mailbox in data.ts, as the screenshots and tests use. With
 * VITE_MAIL_SOURCE=service the threads come from the Mail service (service/, on 127.0.0.1:5198, reached through
 * Vite's /api proxy): the first page of each place at start, more as a list is scrolled (`loadMore`), changes as
 * they happen (`connectEvents`, Server-Sent Events), a thread's bodies when it is opened (`loadBodies`), and search
 * over every body (`searchService`). Nothing is sent back yet: reading, flagging and moving change only this
 * window's copy.
 */

export const SOURCE: 'fake' | 'service' = import.meta.env?.VITE_MAIL_SOURCE === 'service' ? 'service' : 'fake'

/** The places loaded at start, and how many threads each page holds. */
const PLACES = ['inbox', 'quiet', 'flagged', 'sent', 'drafts', 'archive', 'trash', 'spam', 'media'] as const
export const PAGE = 100

interface PersonJson {
  readonly email: string
  readonly name: string | null
  /** What the message itself calls them, in its To or Cc: none when it gives the address alone, or it isn't known yet. */
  readonly given?: string
}
interface AttachmentJson {
  readonly id: string
  readonly name: string | null
  readonly mimeType: string | null
  readonly size: number | null
  readonly inline: boolean
  readonly local: boolean
  /** It has a thumbnail (GET …/thumb): a picture, or a PDF's first page. A service from before gives none. */
  readonly thumb?: boolean
  /**
   * What it is, as the service decides from its type and name (one place, its FileKind): a picture the window shows,
   * a PDF, plain text, or any other file. A service from before gives none: a file (Save…, Open).
   */
  readonly kind?: string
}
interface MessageJson {
  readonly id: string
  readonly from: PersonJson | null
  readonly to: readonly PersonJson[]
  readonly cc: readonly PersonJson[]
  /** Its Reply-To, by address: only when it has one (a service from before gives none). */
  readonly replyTo?: readonly PersonJson[]
  readonly at: string | null
  readonly snippet: string | null
  readonly subject: string | null
  readonly hasAttachments: boolean
  readonly attachments?: readonly AttachmentJson[]
  /** Its Message-ID header: copies in two accounts share it. */
  readonly messageId?: string | null
  /** Its sender's picture, by hash (GET /api/pictures/<hash>): only on mail that passed DMARC. */
  readonly picture?: string | null
  /** Its sender's photo from the address books (#481), by hash, served as `picture` is: only on mail that passed DMARC. */
  readonly photo?: string | null
  /** The picture is only their domain's icon: only when true. */
  readonly icon?: boolean
  /** A draft in the account's Drafts made elsewhere (#43): only when true. */
  readonly draft?: boolean
  /** Such a draft's: the message it is a reply to, and its thread, when its account holds it. */
  readonly answers?: { readonly id: string; readonly thread: string }
  /**
   * It starts its conversation in its account: the service won't move it to a new conversation. Only in threads
   * fetched by id (`ids`) or alone; list pages, search and Media leave it out (unknown: see loadStarts).
   */
  readonly first?: boolean
}
export interface ThreadJson {
  readonly id: string
  readonly subject: string | null
  readonly mailbox: string | null
  readonly inSent?: boolean
  readonly inDrafts?: boolean
  readonly quiet: 'newsletter' | 'notification' | null
  /** Who the message that has it in Quiet is from: only there. */
  readonly quietFrom?: PersonJson
  readonly unread: boolean
  readonly flagged: boolean
  readonly hasAttachments: boolean
  readonly messageCount: number
  readonly latest: { readonly id: string | null; readonly from: PersonJson | null; readonly to: readonly PersonJson[]; readonly at: string | null; readonly snippet: string | null }
  readonly messages: readonly MessageJson[]
  /** The address of the account it is in. */
  readonly account?: string | null
  /** The conversation it is part of: one row in a list for all its threads. */
  readonly conversation?: string | null
  /** The split it is the part of (Move to a new conversation): null for a thread that wasn't moved. */
  readonly split?: string | null
}
export interface ThreadsJson {
  readonly me: string | null
  /** Every signed-in account's address, and their aliases (#275): each is "me". */
  readonly mine?: readonly string[]
  readonly threads: readonly ThreadJson[]
  /** Where the next page starts, the service's to make: only handed back (`before`). Null: no more. */
  readonly next: string | null
  readonly total?: number
  /** Each account's own count of the place, by address. */
  readonly totals?: Readonly<Record<string, number>>
  readonly missing?: readonly string[]
}
export interface BodyJson {
  readonly id: string
  readonly text: string | null
  readonly html: string | null
  readonly remoteImages: boolean
  readonly fetched: boolean
  readonly pictures?: readonly AttachmentJson[]
  readonly apart?: boolean
}
export interface HitJson {
  readonly thread: ThreadJson
  readonly score: number
  readonly messageId: string
  readonly passage: string | null
  readonly from: PersonJson | null
  readonly at: string | null
  /** A file search's hit: the ids of the thread's files it found. */
  readonly files?: readonly string[]
}

const UNKNOWN = 'unknown'
const MAILBOXES: readonly MailboxId[] = ['inbox', 'drafts', 'sent', 'archive', 'trash', 'spam']

/** The account's own address, from the first page that named it. */
let me: string | null = null
/** Every signed-in account's address and its aliases, as the service last said: mail from any of them is from ME. */
let mine: ReadonlySet<string> = new Set()

/** "48 KB", "1.2 MB", "2.3 GB". */
export function size(bytes: number | null | undefined): string {
  if (bytes == null) return ''
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${Math.round(bytes / 1024)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`
  return `${(bytes / 1024 / 1024 / 1024).toFixed(1)} GB`
}

export { isDomainIcon, pictureFrom, senderPictureUrl } from './pictureUrls'

/** Where the service serves a file. */
export const fileUrl = (id: string) => `/api/attachments/${encodeURIComponent(id)}/content`
/** Where the service serves a file's thumbnail: a few KB, for the list, Media and a message's files. */
export const thumbUrl = (id: string) => `/api/attachments/${encodeURIComponent(id)}/thumb`
/** A PDF's pages for Quick Look: how many (`/pages`), and each drawn (`/pages/<n>`). */
export const pagesUrl = (id: string, n?: number) => `${id.startsWith('outgoing:') ? `/api/outgoing/${encodeURIComponent(id.slice('outgoing:'.length))}` : `/api/attachments/${encodeURIComponent(id)}`}/pages${n === undefined ? '' : `/${n}`}`

const addresses = (people: readonly PersonJson[]): string => people.map(p => p.email).join(', ')

const KINDS: ReadonlySet<Attachment['kind']> = new Set(['photo', 'pdf', 'text', 'file'])

export function toAttachment(a: AttachmentJson): Attachment {
  return {
    id: a.id,
    name: a.name || 'Attachment',
    kind: KINDS.has(a.kind as Attachment['kind']) ? (a.kind as Attachment['kind']) : 'file',
    size: size(a.size),
    url: fileUrl(a.id),
    ...(a.thumb ? { thumbUrl: thumbUrl(a.id) } : {}),
    local: a.local,
    mimeType: a.mimeType ?? undefined,
    tags: [],
  }
}

/** Someone it went to, as the message calls them: never by the last name seen for the address, which may be what someone else does. */
const recipient = (p: PersonJson): Named => named({ email: p.email, name: p.given ?? null })
/** The sender as the message's header has them, the name as it may be shown. */
const named = (p: PersonJson): Named => {
  const name = shownName(p.name ?? '').trim()
  return { ...(name ? { name } : {}), email: p.email }
}

/**
 * The service's threads as the UI's: people become ids (the account's own address is ME), each message's body is
 * its snippet until its body is loaded (`loaded` false), and its listed files are attachments. A thread whose
 * messages the page left out keeps its latest. Whom only mail in Junk names is apart, in `junkPeople` (#850).
 */
export function toThreads(pages: readonly ThreadsJson[]): { threads: Thread[]; people: Person[]; junkPeople: Person[] } {
  me = pages.find(p => p.me)?.me?.toLowerCase() ?? me
  const said = pages.find(p => p.mine)?.mine
  if (said) mine = new Set(said.map(e => e.toLowerCase()))
  setOwnAddresses(me ? [me, ...mine] : mine)
  const known = new Map<string, Person>()
  const inJunk = new Map<string, Person>()
  let people = known
  const idOf = (p: PersonJson | null): string => {
    if (!p) {
      people.set(UNKNOWN, { id: UNKNOWN, name: 'Unknown sender', email: '', hue: 0 })
      return UNKNOWN
    }
    const email = p.email.toLowerCase()
    if (email === me || mine.has(email)) return ME
    const known = people.get(email)
    if (!known || (!known.name.includes(' ') && p.name)) people.set(email, { id: email, name: (p.name && shownName(p.name)) || email, email, hue: hueOf(email) })
    return email
  }
  const seen = new Set<string>()
  const threads: Thread[] = []
  for (const page of pages) {
    for (const t of page.threads) {
      if (seen.has(t.id) || !MAILBOXES.includes(t.mailbox as MailboxId)) continue
      seen.add(t.id)
      people = t.mailbox === 'spam' ? inJunk : known
      const at = (iso: string | null) => iso ?? t.latest.at ?? new Date(0).toISOString()
      // The list names the first recipient of a sent message: give one even when the header had none (`toNobody`).
      // `to` is everyone it went to, To and Cc together (as replies and lists use it); `cc` says which were Cc.
      const message = (id: string, from: PersonJson | null, to: readonly PersonJson[], when: string | null, body: string | null, files?: readonly AttachmentJson[], messageId?: string | null, copied: readonly PersonJson[] = [], picture?: string | null, icon?: boolean, answerTo?: readonly PersonJson[], photo?: string | null): Message => {
        const cc = copied.map(idOf)
        const replyTo = answerTo?.length ? [...new Set(answerTo.map(idOf))] : undefined
        const ids = [...new Set([...to.map(idOf), ...cc])]
        const attachments = files?.length ? files.map(toAttachment) : undefined
        const fromName = shownName(from?.name ?? '').trim() || undefined
        const header = { ...(from ? { from: named(from) } : {}), to: to.map(recipient), cc: copied.map(recipient) }
        const pictureUrl = pictureFrom(picture, icon === true)
        const photoUrl = pictureFrom(photo)
        return { id, header, from: idOf(from), ...(fromName ? { fromName } : {}), to: ids.length ? ids : [ME], ...(cc.length ? { cc } : {}), ...(replyTo ? { replyTo } : {}), at: at(when), body: body ?? '', loaded: false, ...(attachments ? { attachments } : {}), ...(messageId ? { messageId } : {}), ...(pictureUrl ? { picture: pictureUrl } : {}), ...(photoUrl ? { photo: photoUrl } : {}) }
      }
      const messages: Message[] = t.messages.length
        ? t.messages.map(m => ({ ...message(m.id, m.from, m.to, m.at, m.snippet, m.attachments, m.messageId, m.cc, m.picture, m.icon, m.replyTo, m.photo), ...(m.from && !m.to.length && !m.cc?.length ? { toNobody: true as const } : {}), ...(typeof m.first === 'boolean' ? { first: m.first } : {}), ...(m.draft === true ? { draft: true, written: { subject: m.subject ?? '', to: addresses(m.to), cc: addresses(m.cc), ...(m.answers ? { answers: m.answers } : {}) } } : {}) }))
        : [message(t.latest.id ?? `${t.id}:latest`, t.latest.from, t.latest.to, t.latest.at, t.latest.snippet)]
      const also = [...(t.inSent && t.mailbox !== 'sent' ? ['sent' as const] : []), ...(t.inDrafts && t.mailbox !== 'drafts' ? ['drafts' as const] : [])]
      threads.push({
        id: t.id,
        subject: t.subject || '(no subject)',
        mailbox: t.mailbox as MailboxId,
        unread: t.unread,
        flagged: t.flagged,
        quiet: t.quiet ?? undefined,
        ...(t.quietFrom ? { quietFrom: idOf(t.quietFrom) } : {}),
        ...(also.length ? { also } : {}),
        ...(t.account ? { account: t.account.toLowerCase() } : {}),
        ...(t.conversation && t.conversation !== t.id ? { conversation: t.conversation } : {}),
        ...(t.split ? { split: t.split } : {}),
        messages,
      })
    }
  }
  return { threads, people: [...known.values()], junkPeople: [...inJunk.values()].filter(p => !known.has(p.id)) }
}

// ---- each place's paging: where its next page starts, and how many it has ------------------------------------

interface PlaceState {
  readonly next: string | null
  /** The last thread of its last page, as it came: what is further down may be here (a search's), but not the mail above it. */
  readonly end?: Thread
  readonly total: number | null
  readonly totals?: Readonly<Record<string, number>>
  readonly loading: boolean
  /** Its rows down to one further down are on their way (`loadThrough`). */
  readonly reaching?: boolean
  /** Its first page failed when the service answered (an error, not a service still starting): said, not "Loading". */
  readonly failed?: boolean
  /** When the first page its paging starts from was asked for (the store's `asking`); 0: none has come. */
  readonly paged: number
  /** When the page its count is from was asked for. */
  readonly counted: number
  /** Its first page holds the message Mail was left on (whereLeft.ts). */
  readonly holdsLeft?: boolean
}
let places: Readonly<Record<string, PlaceState>> = {}
const placeListeners = new Set<() => void>()
const setPlace = (place: string, s: Partial<PlaceState>) => {
  places = { ...places, [place]: { next: null, total: null, loading: false, paged: 0, counted: 0, ...places[place], ...s } }
  for (const l of placeListeners) l()
}
const subscribePlaces = (l: () => void) => {
  placeListeners.add(l)
  return () => placeListeners.delete(l)
}
/** How many threads the service says a place has (null when unknown, as for the made-up mailbox). */
export const usePlaceTotal = (place: ViewId, account?: string | null): number | null =>
  useSyncExternalStore(subscribePlaces, () => (account ? places[place]?.totals?.[account] : places[place]?.total) ?? null)
export const placeState = (place: string): PlaceState | undefined => places[place]
/**
 * Whether a place's first page has come from the service since the window opened: until it has, an empty list is
 * mail still on its way, not an empty mailbox (issue #37). Always true for the made-up mailbox, which has no wait.
 */
export const usePlaceLoaded = (place: ViewId): boolean =>
  useSyncExternalStore(subscribePlaces, () => SOURCE !== 'service' || (places[place] !== undefined && !places[place]!.failed))
/** Whether a place's first page failed and none has come since: the list says so, and Mail tries again. */
export const placeFailed = (place: string): boolean => places[place]?.failed === true
export const usePlaceFailed = (place: ViewId): boolean => useSyncExternalStore(subscribePlaces, () => placeFailed(place))

async function getJson<T>(fetcher: typeof fetch, url: string, signal?: AbortSignal): Promise<T> {
  const res = await (signal ? fetcher(url, { signal }) : fetcher(url))
  if (!res.ok) throw new Error(`${url.split('?')[0]}: HTTP ${res.status}`)
  return (await res.json()) as T
}

/**
 * Threads whose bodies and files were filled in while this window didn't have them, each with when it was told (the
 * store's `asking`): one on its way then, asked for before, comes without them, and is asked for again (issue #126).
 * The newest FILLED_KEPT: what is on its way was asked for moments ago, while a first sync fills in a whole mailbox.
 */
const filledIn = new Map<string, number>()
export const FILLED_KEPT = 5000
const filledElsewhere = (ids: readonly string[]) => {
  const told = asking()
  for (const id of ids) {
    filledIn.delete(id)
    filledIn.set(id, told)
  }
  for (const id of filledIn.keys()) {
    if (filledIn.size <= FILLED_KEPT) break
    filledIn.delete(id)
  }
}
/** Asks again for threads that came as they were before they were filled in: `connectEvents` sets it, as it is told of both. */
let askFilled: (ids: readonly string[]) => void = () => {}

/** The threads of [pages], asked for at [asked] (`asking`), into the store, beside those it has; [removed] leave it. Gives them. */
const take = (pages: readonly ThreadsJson[], asked: number, removed: readonly string[] = []): readonly Thread[] => {
  const { threads, people, junkPeople } = toThreads(pages)
  addPeople(people)
  addPeople(junkPeople, true)
  mergeThreads(threads, removed, asked)
  // One not here still was too old to be taken (the store's `known`): another answer on its way may yet bring it.
  const here = threads.map(t => t.id).filter(id => filledIn.has(id) && threadById(id))
  const late = here.filter(id => filledIn.get(id)! > asked)
  for (const id of here) filledIn.delete(id)
  if (late.length) askFilled(late)
  return threads
}

/** A place's count as [page] has it, unless a page asked for later than [asked] has said. */
const counts = (place: string, page: ThreadsJson, asked: number): Partial<PlaceState> => {
  const s = places[place]
  return asked < (s?.counted ?? 0) ? {} : { total: page.total ?? s?.total ?? null, totals: page.totals ?? s?.totals, counted: asked }
}

/**
 * Loads the first page of every place into the store, each shown as soon as it answers: the Inbox never waits for
 * Trash (issue #37). Unless [merge], what no first page holds then leaves (an account signed out of). Resolves false
 * when the service can't be reached.
 *
 * The place Mail was left in is asked for first, and its first page down through the message selected there
 * (whereLeft.ts), with no gap above it; not again with [merge], which keeps what is here below the first page.
 *
 * With [restart], each place's next page is its second again: after a fresh load, as what was further down has left, or
 * when changes may have been missed, which only asking again finds. Else a place goes on from where it was: every change
 * since was fetched as it came, so what is held down to there is whole.
 */
export async function loadFromService(fetcher: typeof fetch = fetch, merge = false, restart = !merge): Promise<boolean> {
  // What was here before and neither the first pages nor anything asked for since holds (more of a place already
  // shown, a search, changed threads) leaves.
  const asked = asking()
  const left = merge ? null : whereLeft()
  const leftIn = left && placeOfId(left.place).view
  try {
    await Promise.all(
      [...PLACES].sort((a, b) => Number(b === leftIn) - Number(a === leftIn)).map(async place => {
        try {
          const threads = place === leftIn ? left!.threads : []
          const through = threads.length ? `&through=${threads.map(encodeURIComponent).join(',')}` : ''
          const page = await getJson<ThreadsJson>(fetcher, `/api/threads?place=${place}&limit=${PAGE}${through}`)
          const end = take([page], asked).at(-1)
          const paged = places[place]?.paged ?? 0
          const first = !paged || (restart && asked > paged)
          setPlace(place, { ...counts(place, page, asked), ...(first ? { next: page.next, end, loading: false, paged: asked } : {}), failed: false, holdsLeft: page.threads.some(t => threads.includes(t.id)) })
        } catch (e) {
          // The service answered with an error (fetch itself throws a TypeError when it can't be reached: still starting).
          if (!(e instanceof TypeError) && !places[place]) setPlace(place, { failed: true })
          throw e
        }
      }),
    )
    if (!merge) dropThreadsBefore(asked)
    return true
  } catch (e) {
    console.warn('Mail service unavailable; trying again shortly.', e)
    return false
  }
}

/**
 * The next page of a place, older than what it has, as its list is scrolled to the end. Once at a time. One that brings
 * nothing new, its paging having started again, leads on to the next: the list doesn't grow, so it may not ask again.
 */
export async function loadMore(place: ViewId, fetcher: typeof fetch = fetch): Promise<void> {
  const s = places[place]
  if (!s || s.loading || s.next == null) return
  setPlace(place, { loading: true })
  // Its paging started again meanwhile: where this page ends is not where the next one starts.
  const goesOn = () => places[place]?.paged === s.paged
  const asked = asking()
  try {
    const page = await getJson<ThreadsJson>(fetcher, `/api/threads?place=${place}&limit=${PAGE}&before=${encodeURIComponent(s.next)}`)
    const held = page.threads.every(t => threadById(t.id))
    const end = take([page], asked).at(-1)
    setPlace(place, { ...counts(place, page, asked), ...(goesOn() ? { next: page.next, end: end ?? s.end, loading: false } : {}) })
    if (held) await loadMore(place, fetcher)
  } catch (e) {
    console.warn(`More of ${place} could not be loaded.`, e)
    if (goesOn()) setPlace(place, { loading: false })
  }
}

/**
 * A row chosen in a search, of the threads [ids], may be further down a place than its pages go: the mail above it isn't
 * here. Its first page down through it is asked for (as at start, `through`), so the list is one run to it, and paging
 * goes on after it. Further down than the service reaches, the list is paged as it was.
 */
export async function loadThrough(place: ViewId, ids: readonly string[], fetcher: typeof fetch = fetch): Promise<void> {
  const s = places[place]
  const newest = ids.flatMap(id => threadById(id) ?? []).sort(newestFirst)[0]
  if (!s || s.reaching || s.next == null || !s.end || !newest || newestFirst(newest, s.end) <= 0) return
  // As loading, so that scrolling asks for no page of the rows on their way.
  setPlace(place, { loading: true, reaching: true })
  const asked = asking()
  let reached = false
  try {
    const page = await getJson<ThreadsJson>(fetcher, `/api/threads?place=${place}&limit=${PAGE}&through=${ids.map(encodeURIComponent).join(',')}`)
    reached = page.threads.some(t => ids.includes(t.id))
    const end = take([page], asked).at(-1)
    // Unless its paging started again meanwhile, from a page asked for later.
    setPlace(place, { ...counts(place, page, asked), ...(reached && asked > places[place]!.paged ? { next: page.next, end, paged: asked } : {}) })
  } catch (e) {
    console.warn(`${place} could not be loaded down to the message chosen.`, e)
  }
  setPlace(place, { loading: false, reaching: false })
  if (!reached) await loadMore(place, fetcher)
}
export const usePlaceReaching = (place: ViewId): boolean => useSyncExternalStore(subscribePlaces, () => places[place]?.reaching === true)

/** Threads fetched again by id, as the service says they changed; those gone (or now in no list) leave the store. */
export async function refreshThreads(ids: readonly string[], fetcher: typeof fetch = fetch): Promise<void> {
  for (let i = 0; i < ids.length; i += 100) {
    const asked = asking()
    const chunk = ids.slice(i, i + 100)
    const read = chunk.filter(id => filesUntold.has(id))
    const page = await getJson<ThreadsJson>(fetcher, `/api/threads?ids=${chunk.map(encodeURIComponent).join(',')}`)
    const shown = new Set(toThreads([page]).threads.map(t => t.id))
    take([page], asked, chunk.filter(id => !shown.has(id)))
    read.forEach(id => filesUntold.delete(id))
  }
}

/**
 * The `first` marks of an opened conversation's threads [ids], which list pages leave out (they cost the service a
 * look at whole conversations): its threads loaded again by id, which carry them. Once at a time for the same threads.
 */
const startsLoading = new Map<string, Promise<void>>()
export function loadStarts(ids: readonly string[], fetcher: typeof fetch = fetch): Promise<void> {
  const key = ids.join('\n')
  const now = startsLoading.get(key)
  if (now) return now
  const p = refreshThreads(ids, fetcher).catch(() => {}).finally(() => startsLoading.delete(key))
  startsLoading.set(key, p)
  return p
}

/** How often, at most, mail seen is told (ms): a big sync's stream of changes asks Media again now and then, not on each. */
export const MAIL_SEEN_EVERY = 2000
let mailSeen = 0
let mailToldAt = -Infinity
let mailTelling: ReturnType<typeof setTimeout> | null = null
const mailListeners = new Set<() => void>()
const tellMail = () => {
  mailTelling = null
  mailToldAt = Date.now()
  mailSeen++
  for (const l of mailListeners) l()
}
/**
 * Mail came or changed (or files were filled in on threads here): what a narrowed Media asks the service again for.
 * At once, then at most once every MAIL_SEEN_EVERY, the last of a burst told when the time comes.
 */
const sawMail = () => {
  if (mailTelling) return
  const wait = mailToldAt + MAIL_SEEN_EVERY - Date.now()
  if (wait <= 0) tellMail()
  else mailTelling = setTimeout(tellMail, wait)
}
/** Told (throttled) each time mail comes or changes. */
export const subscribeMail = (l: () => void) => {
  mailListeners.add(l)
  return () => mailListeners.delete(l)
}
/** How many times mail has come or changed since the window opened. */
export const mailSeenNow = (): number => mailSeen

/**
 * Told when an account changed: its sign-in, or its aliases (#275). Set by accounts.ts, which asks the service which, and
 * says whether the addresses that are the person's own are others now.
 */
let accountsTold: () => Promise<boolean> = () => Promise.resolve(false)
export const setAccountsTold = (told: () => Promise<boolean>) => {
  accountsTold = told
}
/** Told when guests' answers to events sent from Mail were counted (#244), by event; null: any may have been. Set by invites.ts. */
let answersTold: (events: readonly string[] | null) => void = () => {}
export const setAnswersTold = (told: (events: readonly string[] | null) => void) => {
  answersTold = told
}

/** How long after mail changes each place is counted again (ms), and how often at most: the service counts every thread. */
export const RECOUNT_AFTER = 60_000
/** How soon a stream refused for good is asked for again (ms), as a browser does by itself after a drop. */
export const REOPEN_AFTER = 3000

/**
 * Live changes from the service. New mail, mail gone and labels changed (`mail`) are fetched whatever they are;
 * bodies and files filled in (`content`) only for threads this window has, or whose page was on its way when they
 * were, once it has come (`filledIn`). After the stream drops and comes back,
 * the first pages are loaded again, for what changed meanwhile; and within RECOUNT_AFTER of any change, for each place's
 * count, which a thread fetched by id doesn't bring, and for changes that couldn't be fetched; so too once after the
 * stream first opens, for what changed between the first pages and it. After a drop, that first time, or a change that
 * couldn't be fetched, each place's paging starts again too, as one further down may have been missed, and what is held
 * below the first pages is asked for again by id, so a thread deleted or changed meanwhile doesn't stay as it was; else
 * a place keeps its own. Mail the service says has just arrived in the Inbox (`arrived`, beside its `mail`; the service's
 * NewMail decides) is [newMail]'s: the sound.
 * An account's sign-in that stopped working, or works again, one signed in to or out of, or its aliases (`accounts`), is [setAccountsTold]'s, as is each time the
 * stream opens, for what changed while it wasn't; so too guests' answers counted (`answers`, #244), [setAnswersTold]'s,
 * and summaries written (`summaries`, #12), [onSummaries]'s. Photos in the address books that changed (`photos`, #828) have
 * the mail held from their addresses asked for again, and within RECOUNT_AFTER all held, as what was on its way came without them.
 */
export function connectEvents(
  fetcher: typeof fetch = fetch,
  open: (url: string) => EventSource = url => new EventSource(url),
  newMail: () => void = () => playSound('newMail'),
): () => void {
  let es: EventSource
  let dropped = false
  let stopped = false
  let reopening: ReturnType<typeof setTimeout> | undefined
  let recounting: ReturnType<typeof setTimeout> | undefined
  /** A change may have been missed since the first pages were last loaded. */
  let missed = false
  /** When the latest run that asks for all held was begun (`asking`): an earlier one still asking leaves them to it. */
  let latest = 0
  const again = async () => {
    const restart = missed
    missed = false
    const asked = asking()
    if (restart) latest = asked
    if (await loadFromService(fetcher, true, restart)) {
      sawMail()
      if (!restart) return
      try {
        // A request's worth at a time: what came by itself meanwhile isn't asked for again.
        for (let held = threadsBefore(asked); held.length && latest === asked && !stopped; held = threadsBefore(asked)) {
          await refreshThreads(held.slice(0, PAGE), fetcher)
          // Media again too: its threads come with its files' messages, however old, which these leave out.
          sawMail()
        }
        return
      } catch (err) {
        console.warn('Threads further down could not be asked for again.', err)
      }
    }
    missed ||= restart
    recount()
  }
  const recount = () => {
    if (stopped) return
    recounting ??= setTimeout(() => {
      recounting = undefined
      void again()
    }, RECOUNT_AFTER)
  }
  /** Asks for threads the service says changed. */
  const changed = (ids: readonly string[]) => {
    if (stopped || !ids.length) return
    recount()
    refreshThreads(ids, fetcher)
      .then(() => {
        sawMail()
        // Opened before the service could fetch its bodies: they may be what came.
        for (const id of ids) if (unfetched.has(id)) void loadBodies(id, fetcher)
      })
      .catch(err => {
        missed = true
        recount()
        console.warn('Changed threads could not be loaded.', err)
      })
  }
  askFilled = changed
  const connect = () => {
    es = open('/api/events')
    es.addEventListener('threads', e => {
      const { kind, ids } = JSON.parse((e as MessageEvent<string>).data) as { kind: 'mail' | 'content' | 'arrived'; ids: string[] }
      if (kind === 'arrived') return newMail()
      if (kind === 'content') filledElsewhere(ids.filter(id => !threadById(id)))
      changed(kind === 'mail' ? ids : ids.filter(id => threadById(id)))
    })
    es.addEventListener('accounts', () => {
      // What is held has who is "me" worked into it: asked for again, all of it, when that changed (#275).
      void accountsTold().then(mine => {
        if (!mine || stopped) return
        missed = true
        void again()
      })
    })
    es.addEventListener('answers', e => answersTold((JSON.parse((e as MessageEvent<string>).data) as { ids: string[] }).ids))
    es.addEventListener('summaries', e => summariesChanged((JSON.parse((e as MessageEvent<string>).data) as { ids: string[] }).ids))
    // Contacts turned on, or read again (#828): the mail here from those whose photo changed is asked for again, as each message names its own.
    es.addEventListener('photos', e => {
      const of = new Set((JSON.parse((e as MessageEvent<string>).data) as { ids: string[] }).ids)
      savedPeopleChanged()
      // By the header's address: yours are all ME as `from`.
      changed(allThreads().filter(t => t.messages.some(m => of.has(m.header?.from?.email.toLowerCase() ?? m.from))).map(t => t.id))
      // And mail asked for before they were read, still on its way: from further down a place or a search too, so all held.
      missed = true
      recount()
    })
    es.addEventListener('error', () => {
      dropped = true
      // Closed (2): an answer that is no stream (the service away, 502 or 503), which a browser never asks again after.
      if (es.readyState === 2) reopening = setTimeout(connect, REOPEN_AFTER)
    })
    es.addEventListener('open', () => {
      void accountsTold()
      answersTold(null)
      summariesChanged(null)
      missed = true
      if (dropped) void again()
      // The first time too, as something may have changed since the first pages were asked for, but without haste.
      else recount()
      dropped = false
    })
  }
  connect()
  return () => {
    stopped = true
    clearTimeout(reopening)
    clearTimeout(recounting)
    es.close()
  }
}

// ---- bodies ----------------------------------------------------------------------------------------------------

const bodiesLoading = new Map<string, Promise<void>>()
/** Threads opened with a body the service couldn't fetch then: asked for again once it says content came (`connectEvents`). */
const unfetched = new Set<string>()
/** Threads with a body read here, not told again by the service since: it only knows a message's files once it has read it. */
const filesUntold = new Set<string>()

/** The bodies of a thread's messages, once: the service fetches any it hasn't yet, ahead of its background work. */
export function loadBodies(threadId: string, fetcher: typeof fetch = fetch): Promise<void> {
  const t = threadById(threadId)
  if (!t || t.messages.every(m => m.loaded !== false)) return Promise.resolve()
  const running = bodiesLoading.get(threadId)
  if (running) return running
  const p = getJson<{ messages: readonly BodyJson[] }>(fetcher, `/api/threads/${encodeURIComponent(threadId)}/bodies`)
    .then(({ messages }) => {
      setBodies(threadId, bodyPatches(messages))
      filesUntold.add(threadId)
      if (messages.some(b => !b.fetched)) unfetched.add(threadId)
      else unfetched.delete(threadId)
    })
    .catch(e => console.warn('Bodies could not be loaded.', e))
    .finally(() => bodiesLoading.delete(threadId))
  bodiesLoading.set(threadId, p)
  return p
}

/** Why a message's text can't be forwarded: it couldn't be asked for, it is no longer here, or its server no longer gives it. */
export type NoText = 'unreachable' | 'gone' | 'refused'

/**
 * The message [which] finds in the conversation of one of [threadIds], the first that holds it, as [account]'s own mailbox
 * shows it. A forward's draft names the thread its message is in and the one it was begun from, and either may be the
 * only one here, without it (#371). [junk]: it was begun in Junk ([conversationById]).
 */
function heldIn(threadIds: readonly string[], account: string | null, which: (t: Thread) => Message | undefined, junk: boolean): Message | undefined {
  for (const id of threadIds) {
    const t = conversationById(id, account, undefined, junk)
    const m = t && which(t)
    if (m) return m
  }
  return undefined
}

/**
 * The text of the message a forward forwards ([which] of the conversation of one of [threadIds], as [heldIn] looks). Resolves null when the text is here, else why not. Never throws. Its files are asked for after (`loadForwardedFiles`).
 */
export async function loadForwarded(threadIds: readonly string[], account: string | null, which: (t: Thread) => Message | undefined, fetcher: typeof fetch = fetch, junk = false): Promise<NoText | null> {
  const held = () => heldIn(threadIds, account, which, junk)
  // Not here yet (a window opened again as Mail starts), or no more.
  if (!held() && !(await refreshThreads(threadIds, fetcher).then(() => true, () => false))) return 'unreachable'
  const asked = held()
  const thread = asked && messageHolding(asked.id)?.thread.id
  if (!thread) return 'gone'
  await loadBodies(thread, fetcher)
  const m = held()
  if (!m) return 'gone'
  if (m.loaded === false) return 'unreachable'
  if (m.bodyless && m.body) return 'refused'
  return null
}

/**
 * The files on the message a forward forwards, its text here ([which] as above): the service only knows them once it
 * has read it, so a message that shows none is asked for again. Null when they can't be known now. Never throws.
 */
export async function loadForwardedFiles(threadIds: readonly string[], account: string | null, which: (t: Thread) => Message | undefined, fetcher: typeof fetch = fetch, junk = false): Promise<readonly Attachment[] | null> {
  const held = () => heldIn(threadIds, account, which, junk)
  let m = held()
  if (SOURCE !== 'service') return m?.attachments ?? []
  try {
    // Not here yet: a draft opened again as Mail starts, of a message older than the first pages.
    if (!m) {
      await refreshThreads(threadIds, fetcher)
      m = held()
    }
    if (m?.attachments) return m.attachments
    const thread = m && messageHolding(m.id)?.thread.id
    if (!thread) return null
    await refreshThreads([thread], fetcher)
  } catch {
    return null
  }
  const now = held()
  return now ? (now.attachments ?? []) : null
}

/**
 * A draft made elsewhere, about to open in Compose: told again by the service, then its body. Its own thread isn't told
 * as changed when the message it answers comes, or moves to another id (IMAP: filed on another device), and a reply
 * naming one that has gone couldn't be sent. As it is here when the service can't be asked. A reply's draft asks so for the
 * conversation it is still to quote, too (#368). Its files are only known once the service has read it (#157), so one read
 * here that shows none, and not told since, is asked for again: false when that couldn't be asked, as it may have some. Never throws.
 */
export async function loadDraft(threadId: string, fetcher: typeof fetch = fetch): Promise<boolean> {
  await loadStarts([threadId], fetcher)
  await loadBodies(threadId, fetcher)
  const unknown = filesUntold.has(threadId) && threadById(threadId)?.messages.some(m => m.draft && m.loaded !== false && !m.attachments)
  return !unknown || refreshThreads([threadId], fetcher).then(() => true, () => false)
}

/** A draft's own account has to be signed in to again before its server can be asked: [signIn] says so, in words (#364). */
export interface SignInNeeded {
  readonly signIn: string
}

/** What a refusal to ask a draft's server says of its sign-in; null when that isn't why. */
async function signInNeeded(res: Response): Promise<SignInNeeded | null> {
  const { error, signIn } = (await res.json()) as { error?: string; signIn?: boolean }
  return signIn && error ? { signIn: error } : null
}

/**
 * The Bcc of a draft made elsewhere (#254), [messageId] as the store holds it, read from its server as it opens in
 * Compose: the sync keeps no message's Bcc. Its addresses, as such a draft's To is given (empty: none); `gone` when its
 * server no longer has it (changed or deleted elsewhere), null when it couldn't be asked now, or why it won't be until
 * the person signs in again. Never throws.
 */
export async function draftBcc(messageId: string, fetcher: typeof fetch = fetch): Promise<string | 'gone' | SignInNeeded | null> {
  try {
    const res = await fetcher(`/api/messages/${encodeURIComponent(messageId)}/bcc`)
    if (res.status === 404) return 'gone'
    if (!res.ok) return await signInNeeded(res)
    const { bcc } = (await res.json()) as { bcc?: readonly PersonJson[] }
    return Array.isArray(bcc) ? addresses(bcc) : null
  } catch {
    return null
  }
}

/** Whether a draft made elsewhere is as Compose read it: else whether it is known to be changed (not deleted), and its newer version here, if known. */
export interface AsOpened {
  readonly same: boolean
  readonly changed: boolean
  readonly latest: { readonly id: string; readonly thread: string } | null
}

/**
 * Asked before draft [draft] is sent, opened from the draft made elsewhere [from] (its message's id): whether that one is
 * still the version read (#347). [messageId], its Message-ID, finds its newer version. Null when its server couldn't be
 * asked now, or why it won't be until the person signs in again. Never throws.
 */
export async function draftAsOpened(draft: string, from: string, messageId?: string, fetcher: typeof fetch = fetch): Promise<AsOpened | SignInNeeded | null> {
  try {
    const res = await fetcher(`/api/drafts/${encodeURIComponent(draft)}/opened?from=${encodeURIComponent(from)}${messageId ? `&messageId=${encodeURIComponent(messageId)}` : ''}`)
    // Its account signed out of, or it isn't one of its drafts now.
    if (res.status === 404) return { same: false, changed: false, latest: null }
    if (!res.ok) return await signInNeeded(res)
    const { same, changed, latest } = (await res.json()) as Partial<AsOpened>
    return typeof same === 'boolean' ? { same, changed: changed === true, latest: latest ?? null } : null
  } catch {
    return null
  }
}

/** A draft another device may have sent: the message in Sent it looks to be, if that is here. */
export interface SentElsewhere {
  readonly message: { readonly id: string; readonly thread: string } | null
}

/** How long Send waits to hear whether another device sent the draft: the service looks at its server, then waits for a sync. */
export const SENT_WAIT_MS = 15_000

/**
 * Asked before draft [draft] is sent: whether another device may have sent it already (#179). Null when nothing says so, or it
 * couldn't be asked, which is no reason to keep a message from going. Never throws.
 */
export async function draftSentElsewhere(draft: string, fetcher: typeof fetch = fetch): Promise<SentElsewhere | null> {
  try {
    const res = await fetcher(`/api/drafts/${encodeURIComponent(draft)}/sent`, { signal: AbortSignal.timeout(SENT_WAIT_MS) })
    if (!res.ok) return null
    const { sent, message } = (await res.json()) as { sent?: boolean; message?: SentElsewhere['message'] }
    return sent === true ? { message: message ?? null } : null
  } catch {
    return null
  }
}

/** What each message gets from its body: the text (the snippet stays when there is none) and the safe HTML. */
export function bodyPatches(messages: readonly BodyJson[]): Map<string, Partial<Message>> {
  return new Map(
    messages.map(b => [
      b.id,
      {
        ...(b.text ? { body: b.text } : {}),
        ...(b.html ? { html: b.html, remoteImages: b.remoteImages } : {}),
        // Not fetched now (the server away): still the snippet, and asked for again when the thread is next opened, or the service has it.
        loaded: b.fetched,
        ...(b.pictures?.length ? { pictures: b.pictures.map(toAttachment) } : {}),
        // Said either way: a body not fetched may have said so of the words kept meanwhile, and whole now, it has them all.
        apart: b.apart === true,
        ...(b.fetched && !b.text && !b.html ? { bodyless: true } : {}),
      },
    ]),
  )
}

// ---- search ----------------------------------------------------------------------------------------------------

/** The addresses a search is for mail from, as the service knows them: yours are under ME here, the one named or each. */
const searchedFrom = (filters: Filters): readonly string[] => {
  if (!filters.from) return []
  const { label, ids } = filters.from
  return ids.flatMap(id => (id !== ME ? [id] : ownAddresses().has(label) ? [label] : [...ownAddresses()])).filter(a => a.includes('@'))
}

/** How many addresses the service takes in one search. */
const MOST_SENDERS = 100

/** What narrows a search, as the service takes it (GET /api/search); '' when nothing does. */
const narrowing = (filters: Filters): string => {
  const from = searchedFrom(filters)
  const { since } = filters
  return Object.entries({
    // Of more senders than it takes: with words all their mail is searched, and the hits narrowed here.
    from: filters.topic.length && from.length > MOST_SENDERS ? '' : from.slice(0, MOST_SENDERS).join(','),
    since: since?.at.toISOString(),
    until: since?.until?.toISOString(),
    names: since?.names?.join(','),
    unread: filters.unread && '1',
    flagged: filters.flagged && '1',
    kind: filters.has,
    trash: filters.trash && '1',
    junk: filters.junk && '1',
  })
    .map(([name, value]) => (value ? `&${name}=${encodeURIComponent(value)}` : ''))
    .join('')
}

/** Whether there is anything to ask the service for: words, or what narrows a search (the Trash too, or Junk, only says where). */
export const asksService = (filters: Filters): boolean => filters.topic.length > 0 || narrowing({ ...filters, trash: false, junk: false }) !== ''

/** A page of the service's search: its hits, and where the next page starts (null: no more). */
export interface SearchPage {
  readonly hits: Hit[]
  readonly next: string | null
}

/**
 * A search of all the mail, by the service: the topic's words in every body, subject and sender (its full-text index),
 * best first (the words' relevance and how recent), narrowed by the other filters (who from, unread, flagged, since,
 * kind of file); with no words, the newest mail they leave. A page at a time: `after`, the page before's `next`. The
 * threads found join the store, so they can be opened like any other.
 */
export async function searchService(
  filters: Filters,
  keep: ReadonlySet<string> | undefined,
  fetcher: typeof fetch = fetch,
  signal?: AbortSignal,
  after: string | null = null,
): Promise<SearchPage> {
  const q = filters.topic.join(' ')
  // Looking for files: the service finds them by name too, not only by the words of their messages.
  const files = filters.has ? '&files=1' : ''
  const narrowed = narrowing(filters)
  // More when anything narrows them: an older service ignores it, and the hits are narrowed here after it ranks them.
  const limit = narrowed || filters.from ? 200 : 60
  const asked = asking()
  const page = `${filters.newest ? '&order=newest' : ''}${after ? `&after=${encodeURIComponent(after)}` : ''}`
  const res = await fetcher(`/api/search?q=${encodeURIComponent(q)}&limit=${limit}${files}${narrowed}${page}`, signal ? { signal } : undefined)
  if (!res.ok) throw new Error(`/api/search: HTTP ${res.status}`)
  // An older service gives no `next`: its one page is all.
  const { hits, next } = (await res.json()) as { hits: readonly HitJson[]; next?: string | null }
  // Asked for no more (other words, the search left) by the time it came: nothing changes.
  if (signal?.aborted) throw new DOMException('Search aborted.', 'AbortError')
  take([{ me, threads: hits.map(h => h.thread), next: null }], asked)
  return { hits: toHits(hits, filters, keep), next: next ?? null }
}

/** How many conversations a search finds in all the mail, 999 at most. */
export async function countService(filters: Filters, fetcher: typeof fetch = fetch, signal?: AbortSignal): Promise<number> {
  const { count } = await getJson<{ count: number }>(fetcher, `/api/search?q=${encodeURIComponent(filters.topic.join(' '))}&count=1${filters.has ? '&files=1' : ''}${narrowing(filters)}`, signal)
  return count
}

/** A search's hits with the next page's after them, each thread once (the first, ranked higher, stays). */
export const withNextPage = (had: readonly Hit[], page: readonly Hit[]): Hit[] => {
  const ids = new Set(had.map(h => h.thread.id))
  return [...had, ...page.filter(h => !ids.has(h.thread.id))]
}

/**
 * A smart mailbox's hits, its first page [found] again over what it [had]: what was read of an unread one stays ([keep]),
 * and so do the pages below, with where they go on from. Those begin after the last row both have, not counting one that
 * new mail moved up: one above it that isn't found now no longer matches. With none in both, there may be mail between
 * them, so it is paged afresh.
 */
export function foundAgain(had: SearchPage, found: SearchPage, keep: ReadonlySet<string>): SearchPage {
  const newest = (h: Hit) => h.thread.messages.at(-1)?.id
  const was = new Map(had.hits.map(h => [h.thread.id, newest(h)]))
  const last = found.next === null ? undefined : found.hits.findLast(h => was.has(h.thread.id) && was.get(h.thread.id) === newest(h))
  const at = last ? had.hits.findIndex(h => h.thread.id === last.thread.id) + 1 : had.hits.length
  const read = (h: Hit) => keep.has(h.thread.id) && threadById(h.thread.id)?.unread === false
  const stay = had.hits.filter((h, i) => read(h) || (i >= at && threadById(h.thread.id)))
  return { hits: withNextPage(found.hits, stay), next: had.hits.some((h, i) => i >= at && !read(h)) ? had.next : found.next }
}

/** The service's hits as the UI's, narrowed as `search` does: an older service doesn't, nor does one know what changed here since. */
export function toHits(hits: readonly HitJson[], filters: Filters, keep?: ReadonlySet<string>): Hit[] {
  const out: Hit[] = []
  const asked = aroundMonth(filters)
  for (const h of hits) {
    // As the store has it, which took the hits: not there, it is in no list, or gone since it was searched for.
    const thread = threadById(h.thread.id)
    if (!thread || !searchedIn(thread, filters)) continue
    if (filters.unread && !thread.unread && !keep?.has(thread.id)) continue
    if (filters.flagged && !thread.flagged) continue
    const from = h.from ? ((h.from.email.toLowerCase() === me || mine.has(h.from.email.toLowerCase())) ? ME : h.from.email.toLowerCase()) : UNKNOWN
    const messages = matching(thread, asked)
    if (!messages.length) continue
    const found = h.files ? new Set(h.files) : null
    const files = messages
      .flatMap(m => m.attachments ?? [])
      .filter(a => !found || found.has(a.id))
      .filter(a => !filters.has || filters.has === 'attachment' || a.kind === filters.has)
    if (filters.has && !files.length) continue
    out.push({
      thread,
      score: h.score,
      matched: filters.has ? files : [],
      passage: h.passage ? { text: plainPreview(h.passage, h.passage.endsWith('…')), from, at: h.at ?? thread.messages.at(-1)!.at } : null,
    })
  }
  return out
}

// ---- Media's own search ------------------------------------------------------------------------------------------

/** A file of Media the service found, by id, with the thread and message it came in. */
interface MediaFileJson {
  readonly id: string
  readonly thread: string
  readonly message: string
}
/** A page of Media's search, as the service answers /api/media: the files' threads, each file's message among them. */
export interface MediaJson {
  readonly me: string | null
  readonly mine?: readonly string[]
  readonly threads: readonly ThreadJson[]
  readonly files: readonly MediaFileJson[]
  /** Where the next page starts; null: no more. */
  readonly next: string | null
}

/** How many files a page of Media's search holds: more than a screenful. */
export const MEDIA_PAGE = 60

/** The most files the service gives in one page (its `limit` is held to 200). */
export const MEDIA_MOST = 200

/** The service's page of Media's files of a kind holding the words, after `before` when given. */
export const mediaUrl = (kind: MediaKind, query: string, before: string | null = null, limit = MEDIA_PAGE): string =>
  `/api/media?kind=${kind}&q=${encodeURIComponent(query.trim())}&limit=${limit}${before ? `&before=${encodeURIComponent(before)}` : ''}`

/** A page of Media's search; its threads join the store, so a file's message can be opened like any other. */
export async function mediaPage(fetcher: typeof fetch, url: string, signal?: AbortSignal): Promise<MediaJson> {
  const asked = asking()
  const res = await fetcher(url, signal ? { signal } : undefined)
  if (!res.ok) throw new Error(`/api/media: HTTP ${res.status}`)
  const page = (await res.json()) as MediaJson
  // Asked for no more (other words, Media left) by the time it came: nothing changes.
  if (signal?.aborted) throw new DOMException('Media search aborted.', 'AbortError')
  take([{ me: page.me, mine: page.mine, threads: page.threads, next: null }], asked)
  return page
}

// ---- senders ------------------------------------------------------------------------------------------------------

/** Mail from these people before a time, in these threads: what `earlierMail` counts in the made-up mailbox. Not Junk's, as the service: a sender there is no acquaintance. */
export const earlierIn = (threads: readonly Thread[], ids: ReadonlySet<string>, before: string): number =>
  threads.reduce((n, t) => (t.mailbox === 'spam' ? n : n + t.messages.filter(m => ids.has(m.from) && m.at < before).length), 0)

/** The answers kept, newest last: a few hundred, so a long session's reading doesn't grow it without end. */
const earlier = new Map<string, Promise<number | null>>()
const EARLIER_KEPT = 500

/**
 * How many messages from [address] there are from before [before] (ISO), in every account shown: none makes it a
 * first-time sender (senderCheck.ts). Real mail asks the service (GET /api/sender), once an address and time; null
 * when it can't say. The made-up mailbox counts what it holds.
 */
export function earlierMail(address: string, before: string, fetcher: typeof fetch = fetch): Promise<number | null> {
  const email = address.toLowerCase()
  if (SOURCE === 'fake') {
    const ids = new Set(knownPeople().filter(p => p.email.toLowerCase() === email).map(p => p.id))
    return Promise.resolve(earlierIn(allThreads(), ids, before))
  }
  const key = `${email} ${before}`
  let p = earlier.get(key)
  if (!p) {
    const ms = new Date(before).getTime()
    p = getJson<{ earlier: number }>(fetcher, `/api/sender?address=${encodeURIComponent(email)}&before=${ms}`)
      .then(r => r.earlier)
      .catch(() => {
        earlier.delete(key)
        return null
      })
    earlier.set(key, p)
    if (earlier.size > EARLIER_KEPT) earlier.delete(earlier.keys().next().value!)
  }
  return p
}

// ---- sending ------------------------------------------------------------------------------------------------------

/** What Compose sends: the fields as typed and the body in both forms. `inReplyTo`: the answered message's id. */
export interface Outgoing {
  readonly to: string
  readonly cc?: string
  /** Who it goes to unseen (#254): the service never puts them in a header that anyone it goes to gets. */
  readonly bcc?: string
  readonly subject: string
  readonly text: string
  readonly html: string
  readonly inReplyTo?: string
  /** The address to send from; none: the reply's own account, else the first. */
  readonly account?: string
  /** The address it says it is from, when not its account's own (#275): an alias, or someone else's the account may send as. */
  readonly fromAddress?: string
  /** Made when Send is first pressed, the same for every retry of this message: the service sends it once. */
  readonly sendId: string
  /** Sent before (a retry): a service that has forgotten that try looks for it (in Gmail, or an IMAP account's Sent) before sending. */
  readonly retry?: boolean
  /** The person was told it may have gone and isn't in Sent (`looked`), and pressed Send again: sent all the same. */
  readonly anyway?: boolean
  /** The draft it was written in (drafts.ts): the service forgets it once the message has been sent, and only then. */
  readonly draft?: string
  /** Its files, by the service's ids of the files to send (sendFiles.ts), in order. None: left out. */
  readonly attachments?: readonly string[]
  /** An answer to an invitation (invites.ts): the service writes the message from it; To, Subject and the text are only shown. */
  readonly invite?: { readonly message: string; readonly answer: 'accepted' | 'tentative' | 'declined' }
  /** A new invitation (newInvite.tsx): the service writes the message and its calendar from it; To is the guests. */
  readonly event?: NewEvent
  /** `event` changes this event sent from Mail (#241): everyone invited gets it, and those taken off it are told. */
  readonly change?: EventVersion
  /** Cancels this event sent from Mail (#241): the service writes the message to its guests; To and Subject are only shown. */
  readonly cancel?: EventVersion
}

/** An event sent from Mail as the page had it (#241): its id, and the SEQUENCE it had. */
export interface EventVersion {
  readonly event: string
  readonly sequence: number
  /** One date of a repeating event alone (#567), by the day the series has it on, `2027-01-05`; none: all of it. */
  readonly date?: string
  /** With date: that date and all after it, cancelled (#617) or changed (#618). */
  readonly after?: boolean
}

/**
 * A meeting as New invitation sets it (#238): its first day, its wall times in the person's own zone (an IANA name, or `UTC-10:00`; none: the service's),
 * or all day with a last day; where, as typed (a place or a meeting link); a note.
 */
export interface NewEvent {
  readonly summary: string
  readonly date: string
  readonly start?: string
  readonly end?: string
  readonly endDate?: string
  readonly allDay?: boolean
  readonly zone?: string
  readonly location?: string
  readonly note?: string
  /** How it repeats (#242); none for a single meeting. */
  readonly repeat?: Repeat | null
}

/**
 * The outcome of a send. Not sent: `error` says why, for the person. `uncertain`: Gmail may have sent it before its
 * answer was lost, so it shouldn't simply be sent again. `looked`: it was looked for and not found in Sent, so only the
 * person can say whether to send it. `already`: an earlier try had sent it; `draft`: the draft of its own that what has
 * been changed since is kept in. `event`: an invitation sent from Mail, the event kept for it (#238); `calendar`: an
 * invitation answered yes or maybe, the event whose copy the desktop hands to the calendar app now (#289).
 */
export type SendResult =
  | { readonly sent: true; readonly id: string; readonly already?: boolean; readonly draft?: Draft; readonly event?: string; readonly calendar?: string }
  | { readonly sent: false; readonly error: string; readonly uncertain: boolean; readonly looked?: boolean; readonly locked?: 'locked' | 'missing' }

/** Sends through the Mail service (POST /api/send). Never throws: a failure is a result Compose shows. */
export async function sendMessage(message: Outgoing, fetcher: typeof fetch = fetch): Promise<SendResult> {
  let res: Response
  try {
    res = await fetcher('/api/send', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(message) })
  } catch {
    // The request may have reached the service before the connection went.
    return { sent: false, error: "Mail lost touch with its service while sending. Look in Sent; Send again won't send it twice.", uncertain: true }
  }
  const body = (await res.json().catch(() => ({}))) as { id?: string; already?: boolean; draft?: Draft; event?: string; calendar?: string; error?: string; uncertain?: boolean; looked?: boolean; locked?: boolean; keyring?: string }
  if (res.ok && body.id) return { sent: true, id: body.id, ...(body.already ? { already: true } : {}), ...(body.draft ? { draft: body.draft } : {}), ...(typeof body.event === 'string' ? { event: body.event } : {}), ...(typeof body.calendar === 'string' ? { calendar: body.calendar } : {}) }
  // A server error with no reason of the service's (a proxy's, a crash's) may have come after Gmail took it.
  if (body.error === undefined && res.status >= 500) {
    return { sent: false, error: `The Mail service didn't confirm it was sent (HTTP ${res.status}). Look in Sent; Send again won't send it twice.`, uncertain: true }
  }
  return {
    sent: false,
    error: body.error ?? `The Mail service didn't send it (HTTP ${res.status}).`,
    uncertain: body.uncertain === true,
    ...(body.looked ? { looked: true } : {}),
    // Not tried: it waits for the keyring (outbox.ts).
    ...(body.locked ? { locked: body.keyring === 'locked' ? ('locked' as const) : ('missing' as const) } : {}),
  }
}

/**
 * Threads a change request names at most. The service changes them one at a time, each a label write and a read-back
 * (45 to 60 quota units) at 85 of Gmail's units a second, and the app gives a request 60 s: 25 end well inside that,
 * where the service's own limit, 500, would take minutes and be put back here while Gmail still made them.
 */
export const CHANGE_CHUNK = 25

/**
 * As CHANGE_CHUNK, for an Undo: a call or two for each message, not one a thread, so fewer threads, for long
 * conversations to be put back within the time a request has.
 */
export const UNDO_CHUNK = 5

/**
 * Saves a change of threads in Gmail through the Mail service (POST /api/threads/change), CHANGE_CHUNK at a time; or,
 * with [step].undo, has it take that step back, UNDO_CHUNK at a time.
 * Never throws: answers the threads that failed, each with why, for the store to put them back.
 */
export async function sendChanges(ids: readonly string[], change: Change, fetcher: typeof fetch = fetch, step?: StepOf): Promise<Failed[]> {
  const failed: Failed[] = []
  const what = step?.undo ? { undo: step.id } : { ...change, ...(step ? { step: step.id } : {}) }
  const size = step?.undo ? UNDO_CHUNK : CHANGE_CHUNK
  for (let i = 0; i < ids.length; i += size) {
    const chunk = ids.slice(i, i + size)
    try {
      const res = await fetcher('/api/threads/change', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ threads: chunk, ...what }) })
      if (!res.ok) {
        const said = (await res.json().catch(() => null)) as { error?: string } | null
        failed.push(...chunk.map(id => ({ id, error: said?.error ?? `The Mail service said no (HTTP ${res.status}).` })))
        continue
      }
      failed.push(...(((await res.json()) as { failed?: Failed[] }).failed ?? []))
    } catch {
      failed.push(...chunk.map(id => ({ id, error: 'Mail couldn’t reach its service.' })))
    }
  }
  return failed
}

/** A write's refusal in words: the service's own, or what went wrong reaching it. */
async function refusal(res: Response): Promise<string> {
  const said = (await res.json().catch(() => null)) as { error?: string } | null
  return said?.error ?? `The Mail service said no (HTTP ${res.status}).`
}

const postJson = (fetcher: typeof fetch, url: string, body: unknown) =>
  fetcher(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })

/**
 * Move to a new conversation through the Mail service (POST /api/conversations/split): the message and those that
 * answer it go, here only (Gmail's own thread isn't changed). The threads it changed are loaded again before it
 * answers, so the reader and the list show the split. Never throws.
 */
export async function splitConversation(message: string, fetcher: typeof fetch = fetch): Promise<{ split: string } | { error: string }> {
  try {
    const res = await postJson(fetcher, '/api/conversations/split', { message })
    if (!res.ok) return { error: await refusal(res) }
    const { split, threads } = (await res.json()) as { split: string; threads: string[] }
    await refreshThreads(threads, fetcher)
    return { split }
  } catch {
    return { error: 'Mail couldn’t reach its service.' }
  }
}

/** Undo of [splitConversation] (POST /api/conversations/rejoin), the threads it changed loaded again. Null when done. */
export async function rejoinConversation(split: string, fetcher: typeof fetch = fetch): Promise<{ error: string } | null> {
  try {
    const res = await postJson(fetcher, '/api/conversations/rejoin', { split })
    if (!res.ok) return { error: await refusal(res) }
    const { threads } = (await res.json()) as { threads: string[] }
    await refreshThreads(threads, fetcher)
    return null
  } catch {
    return { error: 'Mail couldn’t reach its service.' }
  }
}

// With real mail, what this window changes is saved to Gmail.
if (SOURCE === 'service') {
  setChangeSink((ids, change, step) => sendChanges(ids, change, fetch, step), ids => void refreshThreads(ids).catch(() => {}))
  setSplitter({ split: id => splitConversation(id), rejoin: id => rejoinConversation(id) })
}
