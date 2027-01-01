import { isApplePlatform } from '@liberation-data/desk'
import { useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react'
import type { ReactNode, RefObject } from 'react'
import { currentTime, peopleChanged, person, personNamed, subscribePeople } from './data'
import type { Attachment, Message, Person } from './data'
import { Picture } from './art'
import { Icon } from './icons'
import { pictureUrl, useDownloadChoice } from './attachments'
import { isMadeNow, TilePicture } from './tilePictures'
import { isDomainIcon } from './source'
import { jobModelName, modelDoes } from './models'
import type { ModelJob } from './models'
import { plainPreview } from './plainPreview'

/** Archive's key: ⌃⌘A on a Mac, as in Apple Mail. Elsewhere that would come out as Ctrl+A, which is Select All (#85). */
export const archiveKey = (): string => (isApplePlatform() ? 'mod+ctrl+a' : 'mod+shift+a')

/**
 * Move to Inbox's key, out of Quiet, the Archive, the Trash or Junk (#427, #803, #850): ⇧⌘J, as Apple Mail's Not Junk sends a message
 * back to the Inbox; Ctrl+Shift+J elsewhere, which neither Mail nor Desk takes.
 */
export const TO_INBOX_KEY = 'mod+shift+j'

/**
 * Attach files' key: ⇧⌘A on a Mac, as in Apple Mail. Elsewhere Ctrl+Shift+A archives, so it is Ctrl+Shift+E, which
 * neither Mail, Desk nor a text field uses.
 */
export const attachKey = (): string => (isApplePlatform() ? 'mod+shift+a' : 'mod+shift+e')

/**
 * Send's key (#234): ⇧⌘D on a Mac, as in Apple Mail; Ctrl+Shift+D elsewhere, which neither Mail, Desk, its editor, a
 * text field nor GNOME, KDE or Windows takes. Return never sends (#230): this, the Send button and Message › Send do.
 */
export const SEND_KEY = 'mod+shift+d'
/** Send's key as aria-keyshortcuts names it. */
export const sendKeyNamed = (): string => (isApplePlatform() ? 'Meta+Shift+D' : 'Control+Shift+D')

/**
 * View › Show Bcc field's key (#254): ⌥⌘B on a Mac, as Apple Mail's View › Bcc Address Field; Ctrl+Alt+B elsewhere,
 * which neither Mail, Desk, its editor, a text field nor GNOME, KDE or Windows takes. A text field leaves it to the menu.
 */
export const BCC_KEY = 'mod+alt+b'
/** Its key as aria-keyshortcuts names it. */
export const bccKeyNamed = (): string => (isApplePlatform() ? 'Meta+Alt+B' : 'Control+Alt+B')

/** Commands the menus and keys send; the window in front answers them. */
export const Commands = {
  compose: 'mail.compose',
  newInvitation: 'mail.newInvitation',
  send: 'mail.send',
  attachFiles: 'mail.attachFiles',
  bccField: 'mail.bccField',
  openDraft: 'mail.openDraft',
  getMail: 'mail.getMail',
  reply: 'mail.reply',
  replyAll: 'mail.replyAll',
  forward: 'mail.forward',
  trash: 'mail.trash',
  archive: 'mail.archive',
  junk: 'mail.junk',
  toInbox: 'mail.toInbox',
  flag: 'mail.flag',
  toggleRead: 'mail.toggleRead',
  unreadOnly: 'mail.unreadOnly',
  expandAll: 'mail.expandAll',
  collapseAll: 'mail.collapseAll',
  findInMail: 'mail.find',
  undo: 'mail.undo',
  next: 'mail.next',
  previous: 'mail.previous',
  showMedia: 'mail.showMedia',
  newSmartMailbox: 'mail.newSmartMailbox',
  editSmartMailbox: 'mail.editSmartMailbox',
  moveSmartMailboxUp: 'mail.moveSmartMailboxUp',
  moveSmartMailboxDown: 'mail.moveSmartMailboxDown',
  deleteSmartMailbox: 'mail.deleteSmartMailbox',
  splitOff: 'mail.splitOff',
  moveBack: 'mail.moveBack',
} as const

/**
 * The commands about the conversation selected, which a Mail window answers for the one in its list. A row that isn't a
 * conversation (a draft written here) answers them itself while it has the keyboard, as off, so that none reaches the
 * conversation selected elsewhere in the window (#96); Move to Trash it answers in its own way.
 */
export const CONVERSATION_COMMANDS = [
  Commands.openDraft,
  Commands.reply,
  Commands.replyAll,
  Commands.forward,
  Commands.next,
  Commands.previous,
  Commands.junk,
  Commands.flag,
  Commands.toggleRead,
  Commands.archive,
  Commands.toInbox,
  Commands.expandAll,
  Commands.collapseAll,
  Commands.splitOff,
  Commands.moveBack,
] as const

/** The bus topic for "show this thread in the mail window", from a person's page. Only the first Mail window answers. */
export const SHOW_THREAD = 'mail.show'

/*
 * A thread asked for while no Mail window is open: the window that opens next takes it. The bus only
 * reaches windows already there, so asking opens Mail and leaves the thread here as well as publishing.
 */
let pending: string | null = null
export const askForThread = (id: string) => (pending = id)
export const peekPendingThread = () => pending
export const takePendingThread = () => {
  const id = pending
  pending = null
  return id
}

/**
 * [value] as last drawn, for a handler that stays the same function from one draw to the next (a list's rows are drawn
 * again only when what they are given changes) yet acts on the window as it is now.
 */
export function useLatest<T>(value: T): Readonly<RefObject<T>> {
  const latest = useRef(value)
  useLayoutEffect(() => {
    latest.current = value
  })
  return latest
}

/** [person], drawn again when the service names them differently. */
export function usePerson(id: string): Person {
  const named = () => personNamed(id)
  useSyncExternalStore(subscribePeople, named, named)
  return person(id)
}

/** How many times who is known has changed: a name is only read as one ("from Tess") once mail from them, or the address books, came. */
export const usePeopleKnown = (): number => useSyncExternalStore(subscribePeople, peopleChanged, peopleChanged)

/** The models Mail names wherever AI acts, each job's: models.json's, the service's own list (`jobModelName`). */
export const MODELS: Readonly<Record<ModelJob, string>> = {
  understand: jobModelName('understand'),
  answer: jobModelName('answer'),
  quiet: jobModelName('quiet'),
  embed: jobModelName('embed'),
  vision: jobModelName('vision'),
  summary: jobModelName('summary'),
  draft: jobModelName('draft'),
}

/** A text's user-perceived characters: "é" written as e and an accent is one, as is a flag or a Devanagari conjunct. */
export const graphemes = (s: string): string[] =>
  typeof Intl.Segmenter === 'function' ? Array.from(new Intl.Segmenter(undefined, { granularity: 'grapheme' }).segment(s), g => g.segment) : Array.from(s)

/** Scripts whose names an avatar shows one character of, as their own mail apps do: 王芳 王, 山田 太郎 山, 김철수 김. */
const ONE_INITIAL = /^[\p{Script=Han}\p{Script=Hiragana}\p{Script=Katakana}\p{Script=Hangul}]/u

/**
 * Up to two initials for an avatar: the first character of each word that starts with a capital letter, a digit, or a
 * letter of a script without capitals ("Rose Mary" RM, "2Apply" 2, "Émile Zola" ÉZ, "محمد علي" مع); with none, the first
 * letter or digit of the name, made upper case ("hello" H). Han, kana and Hangul names give one ("王芳" 王). Symbols
 * and emoji are passed over, so a name of nothing else gives none: the avatar then tries the address.
 */
export function initialsOf(name: string): string {
  const words = name.split(/\s+/).map(w => w.replace(/^[^\p{L}\p{N}]+/u, '')).filter(Boolean)
  const marked = words.filter(w => /^[\p{Lu}\p{Lt}\p{Lo}\p{N}]/u.test(w))
  const firsts = (marked.length ? marked : words.slice(0, 1)).slice(0, 2).map(w => graphemes(w)[0]!.toUpperCase())
  return firsts.length && ONE_INITIAL.test(firsts[0]!) ? firsts[0]! : firsts.join('')
}

/** The initials an avatar shows: the name's, else the address's (before the @), else none (a person drawn instead). */
export const avatarInitials = (name: string, email: string): string => initialsOf(name) || initialsOf(email.split('@')[0] ?? '')

let pictureLookups = true
const pictureListeners = new Set<() => void>()
const pictureLookupsOn = () => pictureLookups

/**
 * Settings › Privacy › Look up sender pictures, as the app last set it: turned off, avatars draw no logo at once, not
 * even one a thread loaded before names, so nothing is asked for afterwards (the service forgets them as well). Photos
 * from your contacts aren't looked up: they come with the contacts, and go with them.
 */
export function setPictureLookups(on: boolean): void {
  if (on === pictureLookups) return
  pictureLookups = on
  for (const l of pictureListeners) l()
}

const subscribePictureLookups = (l: () => void) => {
  pictureListeners.add(l)
  return () => {
    pictureListeners.delete(l)
  }
}

/**
 * The pictures a circle may show, best first (#481): the person's photo from your contacts, then what the service gave as
 * their picture (a brand's verified logo, else theirs from Gravatar, else their domain's icon: #482), only while sender
 * pictures are looked up (Settings › Privacy). With none that loads, the initials.
 */
export const picturesInOrder = ({ photo, picture }: { readonly photo?: string | undefined; readonly picture?: string | undefined }, lookups: boolean): readonly string[] =>
  [photo, lookups ? picture : undefined].filter((p): p is string => !!p)

/** Desk's type scale (HIG › Typography), smallest first: its tokens and their px at the default text size. */
const TYPE_SCALE = [['caption', 12], ['small', 13], ['body', 14], ['lead', 16], ['title', 18], ['display', 24], ['hero', 30]] as const

/** The smallest text anywhere (HIG › Typography): initials are never drawn under it. */
export const SMALLEST_TEXT = TYPE_SCALE[0][1]

/**
 * The size a circle of [size] px draws its initials at by default (#697): the largest on Desk's type scale that is at most
 * 0.4 of the circle, as a token so it follows the chosen text size, and never under the smallest (12). At other text
 * sizes mail.css keeps them inside the circle (#705): see `.avatar` there, which also picks one letter or two.
 */
export function avatarText(size: number): { readonly token: string; readonly px: number } {
  const [token, px] = TYPE_SCALE.filter(([, px]) => px <= size * 0.4).at(-1) ?? TYPE_SCALE[0]
  return { token: `--desk-text-${token}`, px }
}

/** The colour of [id]'s circle, for what else is theirs (their token in To: #704): mail.css's `--avatar-hue`. */
export const personTint = (id: string): string => `hsl(${person(id).hue} 55% 50%)`

/**
 * A person's initials on their colour, or their picture in the same circle once it has loaded: their photo from your
 * contacts, else a sender's logo or one from the web (from the service; `picturesInOrder`). The initials stay until then, and if none
 * loads; one that fails gives way to the next. A picture is only ever an <img>, which draws an SVG without running
 * anything in it. The icon of their domain is drawn small in a plain circle, so it isn't taken for a verified logo, or for a
 * picture of them. Initials are sized by `avatarText`. `name`: the name this message gives them, when it isn't their usual one.
 */
export function Avatar({ id, size = 32, name, picture, photo }: { readonly id: string; readonly size?: number; readonly name?: string; readonly picture?: string | undefined; readonly photo?: string | undefined }) {
  const p = usePerson(id)
  const text = avatarText(size)
  const two = avatarInitials(name ?? p.name, p.email)
  const one = graphemes(two)[0] ?? ''
  const [loaded, setLoaded] = useState<string | null>(null)
  const [failed, setFailed] = useState<readonly string[]>([])
  const lookups = useSyncExternalStore(subscribePictureLookups, pictureLookupsOn, pictureLookupsOn)
  const shown = picturesInOrder({ photo, picture }, lookups).find(url => !failed.includes(url))
  return (
    <span className="avatar" aria-hidden="true" style={{ width: size, height: size, ['--avatar-text' as string]: `var(${text.token})`, ['--hue' as string]: p.hue }}>
      {/* Two initials and the first alone, each whole (so a joined script keeps its joins): mail.css shows the two only
          where they fit at this text size. One initial is the only one there is. */}
      {one !== two ? (
        <>
          <span className="avatar-initials" data-letters="2">{two}</span>
          <span className="avatar-initials" data-letters="1">{one}</span>
        </>
      ) : one ? (
        <span className="avatar-initials">{one}</span>
      ) : (
        <Icon name="person" size={Math.round(size * 0.6)} />
      )}
      {shown && (
        <img
          key={shown}
          className="avatar-picture"
          src={shown}
          alt=""
          draggable={false}
          data-loaded={loaded === shown || undefined}
          data-icon={isDomainIcon(shown) || undefined}
          onLoad={() => setLoaded(shown)}
          onError={() => {
            setLoaded(null)
            setFailed(f => [...f, shown])
          }}
        />
      )}
    </span>
  )
}

/** "7:12 pm" today, "Yesterday", a weekday this week, "3 Dec" this year, else "28 May 2023". */
export function when(iso: string, at: Date = currentTime()): string {
  const d = new Date(iso)
  // Rounded: a day the clocks change on has 23 or 25 hours.
  const days = Math.round((startOfDay(at) - startOfDay(d)) / 86_400_000)
  if (days <= 0) return d.toLocaleTimeString('en-AU', { hour: 'numeric', minute: '2-digit' })
  if (days === 1) return 'Yesterday'
  if (days < 7) return d.toLocaleDateString('en-AU', { weekday: 'long' })
  if (d.getFullYear() === at.getFullYear()) return d.toLocaleDateString('en-AU', { day: 'numeric', month: 'short' })
  return d.toLocaleDateString('en-AU', { day: 'numeric', month: 'short', year: 'numeric' })
}

export const fullDate = (iso: string) =>
  new Date(iso).toLocaleString('en-AU', { weekday: 'short', day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit' })

const startOfDay = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()

/** How often, at most, the day is looked at (ms): a timer stands still while the computer sleeps, and the clock can be set. */
export const DAY_CHECK = 60_000
const dayListeners = new Set<() => void>()
let dayTimer: ReturnType<typeof setTimeout> | undefined
const today = () => startOfDay(currentTime())
/** Told when the day changes: one timer for every date shown, to the next midnight or DAY_CHECK, whichever is sooner. */
const subscribeDay = (l: () => void) => {
  const wait = () => {
    const now = currentTime()
    const midnight = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1).getTime()
    const was = startOfDay(now)
    dayTimer = setTimeout(() => {
      wait()
      if (today() !== was) for (const told of dayListeners) told()
    }, Math.min(DAY_CHECK, midnight - now.getTime()))
  }
  dayListeners.add(l)
  if (dayListeners.size === 1) wait()
  return () => {
    dayListeners.delete(l)
    if (!dayListeners.size) clearTimeout(dayTimer)
  }
}

/** [when] on the screen: drawn again, by itself, when the day changes ("7:12 pm" becomes "Yesterday"). */
export function When({ iso }: { readonly iso: string }) {
  useSyncExternalStore(subscribeDay, today, today)
  return <>{when(iso)}</>
}

/** How much of a message is read for its first words: more than is shown, so most marks have both their ends. */
const READ = 400
/** A stored snippet this long was most likely cut off: they end at about 200 characters. */
const CUT_SNIPPET = 180

/** A message's first words for a list, as plain words, greeting dropped. */
export const snippet = (m: Message) => {
  const all = m.body.replace(/\s+/g, ' ')
  const cut = all.length > READ || (m.loaded === false && all.length >= CUT_SNIPPET)
  return plainPreview(all.slice(0, READ), cut).replace(/^(Hi|Hey|Morning)[^,]*,\s*/i, '').slice(0, 140)
}

/**
 * Says which model did something, every time it shows: "Drafted by Qwen3 4B". Not where: every model runs on this computer,
 * as Settings › On-device AI says once (#782). Nothing, when none did (modelDoes).
 */
export function ModelNote({ job, what, model = MODELS[job], children }: { readonly job: ModelJob; readonly what: string; readonly model?: string; readonly children?: ReactNode }) {
  if (!modelDoes(job)) return null
  return (
    <span className="model-note">
      <Icon name="sparkle" size={12} />
      <span>{what} by {model}{children}</span>
    </span>
  )
}

/** Whether the keyboard is in a text field: Undo there is the field's own, not the mail's. */
export const isEditing = () => {
  const a = document.activeElement
  return a instanceof Element && a.closest('input, textarea, select, [contenteditable]:not([contenteditable="false"])') !== null
}

/** The kind of a file as a short label: PDF, DOCX, ZIP. */
export const extension = (f: Attachment) => (f.kind === 'pdf' ? 'PDF' : (/\.([a-z0-9]{1,5})$/i.exec(f.name)?.[1] ?? 'File').toUpperCase())

/** The mark of a message with files, beside a list's date. */
export const HasFiles = () => (
  <span role="img" aria-label="Has attachments" title="Has attachments" className="has-files">
    <Icon name="paperclip" size={12} />
  </span>
)

/**
 * A file as a picture: the drawn scene of a made-up one; for real mail its thumbnail (a picture, or a PDF's first page),
 * else one made as it comes into view (TilePicture), else the file's kind. [large] (Quick Look) shows the whole picture.
 */
export function FileThumb({ file, className, large, onError }: { readonly file: Attachment; readonly className: string; readonly large?: boolean; readonly onError?: () => void }) {
  const download = useDownloadChoice()
  // The one that couldn't be had: the file's kind stands for it.
  const [missing, setMissing] = useState<string | null>(null)
  if (file.scene) return <Picture scene={file.scene} className={className} label={large ? file.caption : undefined} />
  const src = large ? file.url : pictureUrl(file, download)
  if (src && !large && isMadeNow(src)) {
    if (missing !== src) return <TilePicture key={src} src={src} className={className} alt="" onError={() => { setMissing(src); onError?.() }} />
  } else if (src && (file.kind === 'photo' || (!large && file.kind === 'pdf'))) {
    return <img src={src} className={`${className} photo${file.kind === 'pdf' ? ' page' : ''}`} alt={large ? file.name : ''} loading="lazy" decoding="async" onError={onError} />
  }
  return (
    <span className="file-doc">
      <Icon name="doc" size={28} />
      <span>{extension(file)}</span>
    </span>
  )
}
