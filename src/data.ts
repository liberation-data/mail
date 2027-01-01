/*
 * A made-up mailbox for the prototype. Every person, company and message here is invented. The image
 * captions and tags stand in for what Qwen3-VL 4B would write when the mail arrives; the summaries for
 * what Gemma 4 E4B would write. Nothing here is real mail.
 */
import type { Invite } from './invites'

/** `spam` is Junk, by the service's name for it. */
export type MailboxId = 'inbox' | 'drafts' | 'sent' | 'archive' | 'trash' | 'spam'

export type Scene =
  | 'falls'
  | 'forest-trail'
  | 'ridge-sunrise'
  | 'beach'
  | 'dogs-park'
  | 'skyline'
  | 'receipt'
  | 'whiteboard'
  | 'kitchen'
  | 'floorplan'

export interface Person {
  readonly id: string
  readonly name: string
  readonly email: string
  readonly org?: string
  readonly role?: string
  /** A hue for the initials. */
  readonly hue: number
  /**
   * Made-up mail only: their photo in your contacts (#481), drawn. Real mail's come from the service: on a message that
   * proves it is from them (`Message.photo`), and from the address books themselves (savedPeople.ts, `contactPhoto`).
   */
  readonly photo?: string
}

export interface Attachment {
  readonly id: string
  readonly name: string
  /**
   * A picture, a PDF, plain text, or any other file. Real mail's is the service's (its FileKind); made-up mail's is
   * written here.
   */
  readonly kind: 'photo' | 'pdf' | 'text' | 'file'
  readonly size: string
  /** Real mail: where the service serves the file (fetched from the mail server when first opened, if it isn't kept yet). */
  readonly url?: string
  /** Real mail: its thumbnail, when the service has made one (pictures, and a PDF's first page). */
  readonly thumbUrl?: string
  /** Real mail: whether the file is on this computer already. */
  readonly local?: boolean
  readonly mimeType?: string
  /** Photos: the picture drawn for it. */
  readonly scene?: Scene
  /** What the vision model said, shown under the picture and searched. */
  readonly caption?: string
  readonly tags: readonly string[]
}

/** Someone as a message's header names them: the name may be missing. */
export interface Named {
  readonly name?: string
  readonly email: string
}

export interface Message {
  readonly id: string
  /** Made-up mail: the meeting invitation it carries, as the service would read it (invites.ts). */
  readonly invite?: Invite
  readonly from: string
  /**
   * The sender's name as this message gives it, when it differs by message: one address can carry many names
   * (GitHub sends as "<whoever acted> <notifications@github.com>"), so the person's one name would be wrong.
   */
  readonly fromName?: string
  /** Real mail: who it is from and went to, as it names them, yours among them (as ids, you are only ME): a forward says so. */
  readonly header?: { readonly from?: Named; readonly to: readonly Named[]; readonly cc: readonly Named[] }
  /** Everyone it went to: To and Cc together, as replies and the list use it. You alone when it names nobody (`toNobody`). */
  readonly to: readonly string[]
  /** Real mail: its To and Cc are empty (it went to people in Bcc only, or is a draft to no one yet). */
  readonly toNobody?: true
  /** Those of `to` who were Cc, for the reader to show apart. */
  readonly cc?: readonly string[]
  /** Its Reply-To, as ids: where Reply and Reply all send in place of the sender (#272). Absent with none. */
  readonly replyTo?: readonly string[]
  /** ISO time. */
  readonly at: string
  /** The text: the whole body, or for real mail its snippet until the body has come (`loaded` false). */
  readonly body: string
  /** Real mail: the body as HTML, already made safe by the service (no scripts, remote pictures held back). */
  readonly html?: string
  /** The HTML has pictures from the web, not loaded until asked. */
  readonly remoteImages?: boolean
  /** Real mail only: false until its body has come from the service (`body` is the snippet till then). */
  readonly loaded?: boolean
  readonly attachments?: readonly Attachment[]
  /** Real mail, once its body has come: the pictures in its text too small to be among its files (a logo, or a small photo). */
  readonly pictures?: readonly Attachment[]
  /** Real mail, a draft made elsewhere: it has words `body` and `html` don't, so Compose can't show them (#438). */
  readonly apart?: boolean
  /** Its mail server no longer gives its text (gone, or refused): `body` is its first words only, all there is. */
  readonly bodyless?: boolean
  /** Real mail: its Message-ID header. Copies of one message in two accounts share it, and a conversation shows it once. */
  readonly messageId?: string
  /**
   * Real mail: where the service serves its sender's picture (a brand's logo, by BIMI), when it passed DMARC for its
   * From domain and the domain has one; else theirs from the web, or their domain's icon (isDomainIcon). Shown in the avatar's circle instead of the initials.
   */
  readonly picture?: string
  /**
   * Where the service serves its sender's photo from your contacts (#481): only when it passed DMARC for its From domain,
   * as a logo, since anyone can write an address in From. Shown before the logo (ui.tsx, `picturesInOrder`).
   */
  readonly photo?: string
  /**
   * Real mail: it starts its conversation in its account, as the service works it out (by what answers what, not by
   * dates), so it can't be moved to a new conversation. False: it can; absent: not known yet (made-up mail, or a
   * list page's thread before the reader loads the mark).
   */
  readonly first?: boolean
  /** Real mail: a draft in the account's Drafts, made elsewhere (another device, the provider's web mail): opens in Compose (#43). */
  readonly draft?: boolean
  /**
   * Such a draft's own subject ('' for none) and addresses, as Compose opens it: the thread's subject is its
   * conversation's, or "(no subject)", and in `to` the account's own addresses are ME, as is no one. `answers`: the
   * message it is a reply to and that message's thread, by their ids, when its own account holds it. `bcc` only in the
   * made-up mail: real mail's is read from its server as it opens (`draftBcc`, #254), as the sync keeps none.
   */
  readonly written?: { readonly subject: string; readonly to: string; readonly cc: string; readonly bcc?: string; readonly answers?: { readonly id: string; readonly thread: string } }
}

/** Words of a message, as it has them: [message] is its Message-ID, or its id. */
export interface Cite {
  readonly message: string
  readonly words: string
}

/** One sentence of a conversation's summary, and the words it rests on (#736). */
export interface SummarySentence {
  readonly text: string
  readonly cites: readonly Cite[]
}

/** What [m] itself calls [id], one it went to: none when it gives only the address, or for you, who are Me. */
export const calledIn = (m: Message, id: string): string | undefined =>
  id === ME ? undefined : [...(m.header?.to ?? []), ...(m.header?.cc ?? [])].find(p => p.name && p.email.toLowerCase() === id)?.name

export interface Thread {
  readonly id: string
  readonly subject: string
  readonly mailbox: MailboxId
  readonly unread: boolean
  readonly flagged: boolean
  /** Moved out of the way of the inbox, and why. */
  readonly quiet?: 'newsletter' | 'notification'
  /** Real mail in Quiet: who the message that has it there is from, which may not be its newest. */
  readonly quietFrom?: string
  /** Other places it is listed in as well as its mailbox: a sent thread with a reply is in Sent and the Inbox. */
  readonly also?: readonly MailboxId[]
  readonly summary?: readonly SummarySentence[]
  readonly messages: readonly Message[]
  /** Real mail: the address of the account it is in, which a reply is sent from. */
  readonly account?: string
  /**
   * Real mail: the conversation it is part of, when that isn't just itself: threads whose messages are the same
   * message (in two accounts) or answer one another. A list shows one row for all of them (`asConversations`).
   */
  readonly conversation?: string
  /** A row that stands for several threads: their ids, those in its list. Flag and read reach every one (`rowThreads`), a move those it can take (`rowThreadsThat`). */
  readonly members?: readonly string[]
  /** Real mail: the split it is the part of, moved to a new conversation (Move back to the original conversation undoes it). */
  readonly split?: string
}

export const ME = 'me'

/**
 * A made-up photo, as one in an address book would be once the service has made it safe: square, on a background of
 * its own. Drawn, so no one real is shown: head and shoulders, in [skin], [hair] (short, long or curly) and [top].
 */
const portrait = (background: string, skin: string, hair: string, style: 'short' | 'long' | 'curly', top: string) => {
  const hairs = {
    short: `<path d="M20 26c0-10 5-15 12-15s12 5 12 15c-2-5-6-8-12-8s-10 3-12 8z" fill="${hair}"/>`,
    long: `<path d="M19 29c-1-12 5-18 13-18s14 6 13 18v14c-3 2-6 1-7-2V24c-2-3-4-5-6-5s-4 2-6 5v17c-1 3-4 4-7 2z" fill="${hair}"/>`,
    curly: `<g fill="${hair}"><circle cx="22" cy="21" r="6"/><circle cx="29" cy="15" r="6"/><circle cx="37" cy="15" r="6"/><circle cx="43" cy="21" r="6"/><circle cx="20" cy="28" r="4"/><circle cx="44" cy="28" r="4"/></g>`,
  }
  return `data:image/svg+xml,${encodeURIComponent(
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" fill="${background}"/>` +
      `<path d="M6 64c2-14 13-20 26-20s24 6 26 20z" fill="${top}"/><rect x="27" y="35" width="10" height="11" rx="3" fill="${skin}"/>` +
      `<ellipse cx="32" cy="27" rx="11" ry="13" fill="${skin}"/>${hairs[style]}</svg>`,
  )}`
}

export const PEOPLE: readonly Person[] = [
  { id: ME, name: 'Alex Morgan', email: 'alex@example.com', hue: 210 },
  { id: 'tess', name: 'Tess Calder', email: 'tess@harbourside.example', org: 'Harbourside Realty', role: 'Property manager', hue: 18 },
  { id: 'noah', name: 'Noah Okafor', email: 'noah@northwind.example', org: 'Northwind Labs', role: 'Engineering lead', hue: 160, photo: portrait('#9cc3d5', '#6b4430', '#1d1410', 'short', '#2f4f6f') },
  { id: 'priya', name: 'Priya Raman', email: 'priya@northwind.example', org: 'Northwind Labs', role: 'Product', hue: 280, photo: portrait('#e7c9a9', '#a8714f', '#23160f', 'long', '#7a3b69') },
  { id: 'lena', name: 'Lena Vos', email: 'lena.vos@example.net', role: 'Friend', hue: 330, photo: portrait('#b9d7b0', '#f1c8a6', '#c99a4b', 'long', '#3d6b4e') },
  { id: 'marco', name: 'Marco Ferri', email: 'marco@ferricycles.example', org: 'Ferri Cycles', role: 'Workshop', hue: 40 },
  { id: 'ada', name: 'Ada Lindqvist', email: 'ada@lindqvist.example', role: 'Accountant', hue: 120, photo: portrait('#d9d2ea', '#e8b894', '#5a3a2a', 'curly', '#4a4a7a') },
  { id: 'sam', name: 'Sam Whitlock', email: 'sam.whitlock@example.org', role: 'Brother-in-law', hue: 0 },
  { id: 'ruth', name: 'Ruth Moreno', email: 'ruth@example.com', role: 'Neighbour', hue: 250 },
  { id: 'kai', name: 'Kai Nakamura', email: 'kai@trailclub.example', org: 'Ridgeline Trail Club', role: 'Ride captain', hue: 95, photo: portrait('#f0d9a0', '#d9a77f', '#2a2a2a', 'short', '#c2562d') },
  { id: 'openrail', name: 'OpenRail Weekly', email: 'news@openrail.example', org: 'OpenRail', hue: 200 },
  { id: 'gitforge', name: 'GitForge', email: 'noreply@gitforge.example', org: 'GitForge', hue: 230 },
  { id: 'bank', name: 'Harbour Bank', email: 'alerts@harbourbank.example', org: 'Harbour Bank', hue: 140 },
  { id: 'airline', name: 'Southern Air', email: 'trips@southernair.example', org: 'Southern Air', hue: 190 },
  { id: 'grocer', name: 'Fresh Lane Grocer', email: 'hello@freshlane.example', org: 'Fresh Lane', hue: 60 },
  { id: 'gear', name: 'Summit Gear Co.', email: 'deals@summitgear.example', org: 'Summit Gear', hue: 15 },
  // Made up, as all of these: a first-time sender borrowing Harbour Bank's name from another domain (senderCheck.ts).
  { id: 'lookalike', name: 'Harbour Bank', email: 'security@harbourbank-alerts.example', hue: 140 },
]

/** People the Mail service named (see source.ts), by id: their address. */
const OTHERS = new Map<string, Person>()
/**
 * Those only mail in Junk names, as it names them (#850): shown by that name, and no more. They are no one a search can
 * name, their domains vouch for no one (senderCheck.ts), and a name given there never takes the place of one other mail gave.
 */
const IN_JUNK = new Map<string, Person>()
const peopleListeners = new Set<() => void>()
let peopleChanges = 0
/** By every field either has, so one added to Person later counts too. */
const samePerson = (a: Person | undefined, b: Person) => a && (Object.keys({ ...a, ...b }) as (keyof Person)[]).every(k => a[k] === b[k])
/** Takes the people named ([junk]: by mail in Junk); one who is as before stays the same object, so what shows them isn't drawn again for nothing. */
export const addPeople = (people: readonly Person[], junk = false) => {
  const named = junk ? IN_JUNK : OTHERS
  const news = people.filter(p => !samePerson(named.get(p.id), p))
  if (!news.length) return
  for (const p of news) named.set(p.id, p)
  peopleChanges++
  for (const l of peopleListeners) l()
}
/** Told when someone is new, or named differently (ui.tsx, `usePerson`). */
export const subscribePeople = (l: () => void) => {
  peopleListeners.add(l)
  return () => {
    peopleListeners.delete(l)
  }
}
/** How many times the service's people have changed, and how it last named [id]. */
export const peopleChanged = (): number => peopleChanges
export const personNamed = (id: string): Person | undefined => OTHERS.get(id) ?? IN_JUNK.get(id)
/** Your own addresses, in lower case, as the Mail service last said (source.ts): mail from any of them is from ME. */
let OWN: ReadonlySet<string> = new Set()
export const setOwnAddresses = (addresses: Iterable<string>) => {
  OWN = new Set(addresses)
}
export const ownAddresses = (): ReadonlySet<string> => OWN
const realMail = () => import.meta.env?.VITE_MAIL_SOURCE === 'service'
/**
 * Everyone a search can name: with real mail the service's people only, else the made-up ones too. Not one whose address
 * turned out to be yours (an alias learned since, #275): their mail is from ME now.
 */
export const knownPeople = (): readonly Person[] => (realMail() ? [...OTHERS.values()].filter(p => !OWN.has(p.id)) : OTHERS.size ? [PEOPLE[0]!, ...OTHERS.values()] : PEOPLE)

/** A hue for someone's initials, the same for an address every time. */
export const hueOf = (email: string): number => [...email.toLowerCase()].reduce((h, c) => (h * 31 + c.charCodeAt(0)) % 360, 7)

/** Someone who has sent nothing here yet: their address, and the hue they will have once they have. */
const unnamed = (id: string): Person => (id.includes('@') ? { id, name: id, email: id, hue: hueOf(id) } : { id, name: id, email: '', hue: 0 })

/** Who [email] is: you at any address of yours, the one the mail knows there (the made-up mail's people have ids of their own), else the address. */
export const personAt = (email: string): string => {
  const at = email.toLowerCase()
  return OWN.has(at) ? ME : OTHERS.has(at) ? at : realMail() ? email : (PEOPLE.find(p => p.email.toLowerCase() === at)?.id ?? email)
}

/** With real mail, never one of the made-up people: you are "Me", and someone not named yet is their address. */
export const person = (id: string): Person => {
  if (!realMail()) return PEOPLE.find(p => p.id === id) ?? personNamed(id) ?? (id.includes('@') ? unnamed(id) : PEOPLE[0]!)
  return personNamed(id) ?? (id === ME ? { id, name: 'Me', email: '', hue: 210 } : unnamed(id))
}

/** Hours before "now" (Tue 15 Dec 2026, 7:30 pm), as an ISO time. */
const ago = (hours: number): string => new Date(Date.UTC(2026, 11, 15, 9, 30) - hours * 3_600_000).toISOString()
/** "Now" for the made-up mailbox is fixed, so its "2 hours ago" stays true; real mail from the service uses the clock. */
export const NOW = import.meta.env?.VITE_MAIL_SOURCE === 'service' ? new Date() : new Date(Date.UTC(2026, 11, 15, 9, 30))

/** The time now: the clock's with real mail (read at each call, so a window left open past midnight moves on), the
 *  demo's fixed moment otherwise. */
export const currentTime = (): Date => (import.meta.env?.VITE_MAIL_SOURCE === 'service' ? new Date() : NOW)

const photo = (id: string, name: string, scene: Scene, caption: string, tags: string[]): Attachment => ({
  id,
  name,
  kind: 'photo',
  size: `${(1.8 + (id.length % 5) * 0.7).toFixed(1)} MB`,
  scene,
  caption,
  tags,
})
const pdf = (id: string, name: string, size: string, caption: string, tags: string[]): Attachment => ({
  id,
  name,
  kind: 'pdf',
  size,
  caption,
  tags,
})

/** A made-up brand's logo as the service would serve one (BIMI: square, its own background), for the demo's brands. */
const logo = (background: string, drawing: string) =>
  `data:image/svg+xml,${encodeURIComponent(`<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" fill="${background}"/>${drawing}</svg>`)}`

/**
 * The made-up brands that publish a logo (and whose mail passed DMARC): the lookalike Harbour Bank has none, as a
 * real lookalike's mail wouldn't pass for the bank's domain.
 */
const LOGOS = {
  bank: logo('#1f6f4a', '<path d="M14 44h36v6H14zM18 26h6v16h-6zM29 26h6v16h-6zM40 26h6v16h-6zM12 24l20-12 20 12z" fill="#fff"/>'),
  gitforge: logo('#24292f', '<path d="M16 22h32l-6 10H30v6h8v6H22V32h-6z" fill="#f0f3f6"/>'),
  openrail: logo('#1c6b48', '<path d="M22 12h4v40h-4zM38 12h4v40h-4zM16 20h32v4H16zM16 30h32v4H16zM16 40h32v4H16z" fill="#e9f5ee"/>'),
  airline: logo('#0b5394', '<path d="M10 36l44-16-8 10 8 8-14-2-6 12-4-12z" fill="#fff"/>'),
} as const

const MADE_UP: readonly Thread[] = [
  {
    id: 't-banksia',
    subject: 'Your application for 14 Banksia Street',
    mailbox: 'inbox',
    unread: true,
    flagged: true,
    summary: [
      { text: 'Tess has your application and needs one approved-occupant form for each adult who will live there.', cites: [{ message: 'm-banksia-2', words: 'Could you send an approved-occupant form for each adult who will live there?' }] },
      { text: 'The viewing is confirmed for Saturday at 10:15.', cites: [{ message: 'm-banksia-2', words: 'I have also confirmed your viewing for Saturday at 10:15.' }] },
    ],
    messages: [
      {
        id: 'm-banksia-1',
        from: ME,
        to: ['tess'],
        at: ago(30),
        body: 'Hi Tess,\n\nWe have just submitted our application for 14 Banksia Street. Happy to send anything else you need.\n\nKind regards,\nAlex',
      },
      {
        id: 'm-banksia-2',
        from: 'tess',
        to: [ME],
        at: ago(2),
        body: 'Hi Alex,\n\nThanks for your application, it is all in. Could you send an approved-occupant form for each adult who will live there? The blank form is attached.\n\nI have also confirmed your viewing for Saturday at 10:15.\n\nWarm regards,\nTess Calder\nHarbourside Realty',
        attachments: [
          pdf('a-occupant', 'Approved Occupant Application.pdf', '48 KB', 'Rental form: approved occupant details, rental history, referees', ['form', 'rental', 'document']),
          photo('a-banksia-kitchen', 'Kitchen.jpg', 'kitchen', 'A bright open-plan kitchen with timber benches and a window onto trees', ['house', 'kitchen', 'interior', 'trees']),
        ],
      },
    ],
  },
  {
    id: 't-falls',
    subject: 'Photos from the falls 🌿',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    messages: [
      {
        id: 'm-falls-1',
        from: 'lena',
        to: [ME],
        at: ago(5),
        body: 'The walk to the falls was worth every step. Sending a few photos, the light through the ferns was unreal.\n\nWe should all go back in autumn when the creek is fuller.\n\nLena',
        attachments: [
          photo('a-falls', 'IMG_4471.jpg', 'falls', 'A waterfall dropping into a rock pool, surrounded by ferns and rainforest', ['nature', 'waterfall', 'water', 'forest', 'outdoors']),
          photo('a-trail', 'IMG_4480.jpg', 'forest-trail', 'A narrow walking track winding between tall gum trees in morning light', ['nature', 'trail', 'forest', 'trees', 'outdoors']),
        ],
      },
    ],
  },
  {
    id: 't-ride',
    subject: 'Saturday dawn ride: meeting at the summit car park',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    summary: [
      { text: 'Kai is leading a 6 am loop on Saturday from the summit car park, about 25 km of mostly blue trails.', cites: [{ message: 'm-ride-1', words: 'Meet at the summit car park at 5:45 for a 6:00 roll-out. Around 25 km, mostly blue trails' }] },
      { text: 'Bring lights; coffee is after at the kiosk.', cites: [{ message: 'm-ride-1', words: 'Bring lights, it is still dark on the first climb.' }, { message: 'm-ride-3', words: 'Coffee after at the kiosk.' }] },
      { text: 'Sam offers you a lift at 5:15.', cites: [{ message: 'm-ride-2', words: 'want a lift? I can grab you at 5:15.' }] },
    ],
    messages: [
      {
        id: 'm-ride-1',
        from: 'kai',
        to: [ME, 'sam'],
        at: ago(26),
        body: 'Morning crew,\n\nDawn loop this Saturday. Meet at the summit car park at 5:45 for a 6:00 roll-out. Around 25 km, mostly blue trails, one optional black descent.\n\nBring lights, it is still dark on the first climb.\n\nKai',
      },
      {
        id: 'm-ride-2',
        from: 'sam',
        to: ['kai', ME],
        at: ago(24),
        body: 'I am in. Alex, want a lift? I can grab you at 5:15.',
      },
      {
        id: 'm-ride-3',
        from: 'kai',
        to: [ME, 'sam'],
        at: ago(20),
        body: 'Here is the view from last week at the top, for motivation. Coffee after at the kiosk.',
        attachments: [
          photo('a-ridge', 'summit-sunrise.jpg', 'ridge-sunrise', 'Sunrise over forested hills seen from a ridge, a mountain bike leaning on a rail', ['nature', 'sunrise', 'mountains', 'bike', 'outdoors']),
        ],
      },
    ],
  },
  {
    id: 't-agent',
    subject: 'Re: Agent runtime: tool-call retries',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    summary: [
      { text: 'Noah wants retries with backoff in the runtime, not in each tool.', cites: [{ message: 'm-agent-1', words: 'I think retries belong in the runtime: one policy, exponential backoff' }] },
      { text: 'Priya agrees but asks for a cap per run, so a stuck tool can’t burn the budget.', cites: [{ message: 'm-agent-2', words: 'we need a cap per run, otherwise a stuck tool burns the whole budget' }] },
      { text: 'Noah waits for your view on caps beside the budget settings.', cites: [{ message: 'm-agent-3', words: 'are you happy with per-run caps living next to the budget settings?' }] },
    ],
    messages: [
      {
        id: 'm-agent-1',
        from: 'noah',
        to: [ME, 'priya'],
        at: ago(28),
        body: 'I think retries belong in the runtime: one policy, exponential backoff, and the tool never knows. Each tool rolling its own has already bitten us twice.',
      },
      {
        id: 'm-agent-2',
        from: 'priya',
        to: ['noah', ME],
        cc: [ME],
        at: ago(27),
        body: 'Agree on the runtime. But we need a cap per run, otherwise a stuck tool burns the whole budget before anyone notices. Something like 3 tries and a total of 60 s.',
      },
      {
        id: 'm-agent-3',
        from: 'noah',
        to: [ME, 'priya'],
        at: ago(3),
        body: 'Fair. Alex, are you happy with per-run caps living next to the budget settings? If so I will put up a PR tomorrow.',
      },
    ],
  },
  {
    // Plain text as club lists write it: an agenda, replies quoting replies, signatures (plainText.ts draws it).
    id: 't-agm',
    subject: 'Re: AGM on Thursday: agenda',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    messages: [
      {
        id: 'm-agm-1',
        from: 'kai',
        to: [ME, 'sam'],
        at: ago(30),
        body:
          'Hi all,\n\nDraft agenda for the AGM, Thursday 7 pm at the clubhouse:\n\n1. Treasurer\'s report\n2. Trail fund: new drainage on the Fern Gully descent\n3. Ride captains for next season\n\n' +
          'The trail builders\' quote is at https://ridgeline.example/agm/quote if you want to read it first.\n\nKai\n-- \nKai Nakamura\nRide captain, Ridgeline Trail Club',
      },
      {
        id: 'm-agm-2',
        from: 'sam',
        to: ['kai', ME],
        at: ago(20),
        body:
          'On Mon 14 Dec 2026 at 3:30 am, Kai Nakamura <kai@trailclub.example> wrote:\n> Draft agenda for the AGM, Thursday 7 pm at the clubhouse:\n>\n>\n> 1. Treasurer\'s report\n> 2. Trail fund: new drainage on the Fern Gully descent\n> 3. Ride captains for next season\n\n' +
          'Can we add the junior coaching grant? Ten minutes is plenty.\n\nSam',
      },
      {
        id: 'm-agm-3',
        from: 'kai',
        to: ['sam', ME],
        at: ago(4),
        body:
          'Added as item 4. Things to bring on the night:\n\n- your membership card\n- a plate to share\n- ideas for the spring ride calendar\n\n' +
          'Kai\n-- \nKai Nakamura\nRide captain, Ridgeline Trail Club\n\n' +
          'On Mon 14 Dec 2026 at 1:30 pm, Sam Whitlock wrote:\n> Can we add the junior coaching grant? Ten minutes is plenty.\n>\n> Sam\n>\n' +
          '> On Mon 14 Dec 2026 at 3:30 am, Kai Nakamura <kai@trailclub.example> wrote:\n> > Draft agenda for the AGM, Thursday 7 pm at the clubhouse:\n>>\n>> 1. Treasurer\'s report\n>> 2. Trail fund: new drainage on the Fern Gully descent\n>> 3. Ride captains for next season',
      },
    ],
  },
  {
    // A meeting invitation, as Google Calendar sends one: the reader shows its banner, with Accept, Maybe and Decline (#227).
    id: 't-agm-invite',
    subject: 'Invitation: Ridgeline AGM @ Thu 17 Dec 2026 7pm - 9pm (AEDT)',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    messages: [
      {
        id: 'm-agm-invite',
        from: 'kai',
        to: [ME, 'sam'],
        at: ago(3),
        body:
          'Kai Nakamura has invited you to an event.\n\nRidgeline AGM\nThursday 17 Dec 2026, 7pm – 9pm (Australian Eastern Daylight Time)\nClubhouse, 12 Ridge Road\n\n' +
          'Reply for alex@example.com: Yes, No or Maybe.\n\nInvitation from Google Calendar. You are receiving this email because you are an attendee on the event.',
        invite: {
          method: 'request',
          cancelled: false,
          summary: 'Ridgeline AGM',
          allDay: false,
          start: '2026-12-17T08:00:00Z',
          end: '2026-12-17T10:00:00Z',
          startLocal: '2026-12-17T19:00',
          endLocal: '2026-12-17T21:00',
          zone: 'Australia/Sydney',
          location: 'Clubhouse, 12 Ridge Road',
          link: 'https://meet.google.com/abc-defg-hij',
          organizer: { email: 'kai@trailclub.example', name: 'Kai Nakamura' },
          recurring: false,
          guests: 3,
          me: { email: 'alex@example.com', name: 'Alex Morgan' },
          answer: null,
          answeredAt: null,
          answerable: true,
          why: null,
          event: 'agm-2026',
        },
      },
    ],
  },
  {
    // A guest's answer to an invitation sent from Mail (#238): one line over the message, no buttons.
    id: 't-roadmap-reply',
    subject: 'Accepted: Q1 roadmap @ Tue 22 Dec 2026 8:00 - 9:00 (AEDT)',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    messages: [
      {
        id: 'm-roadmap-reply',
        from: 'noah',
        to: [ME],
        at: ago(20),
        body: 'Noah Okafor has accepted this invitation.\n\nQ1 roadmap\nTue 22 Dec 2026 8:00 - 9:00 (AEDT)',
        invite: {
          method: 'reply',
          cancelled: false,
          summary: 'Q1 roadmap',
          allDay: false,
          start: '2026-12-21T21:00:00Z',
          end: '2026-12-21T22:00:00Z',
          startLocal: '2026-12-22T08:00',
          endLocal: '2026-12-22T09:00',
          zone: 'Australia/Sydney',
          location: 'https://meet.example.com/q1-roadmap',
          link: 'https://meet.example.com/q1-roadmap',
          organizer: { email: 'alex@example.com', name: 'Alex Morgan' },
          recurring: false,
          guests: 4,
          me: null,
          answer: null,
          answeredAt: null,
          answerable: false,
          why: null,
          event: 'roadmap-2026',
          organised: 'roadmap-2026',
          reply: { email: 'noah@northwind.example', name: 'Noah Okafor', answer: 'accepted' },
        },
      },
    ],
  },
  {
    id: 't-service',
    subject: 'Your bike is ready: service receipt',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-service-1',
        from: 'marco',
        to: [ME],
        at: ago(50),
        body: 'Hi Alex,\n\nYour bike is ready for pick-up. New chain and cassette, rear brake bled, and I trued the back wheel. Receipt attached.\n\nMarco\nFerri Cycles',
        attachments: [
          photo('a-receipt', 'receipt-1182.jpg', 'receipt', 'A printed receipt from Ferri Cycles: chain, cassette, brake bleed, wheel true, total $312.50', ['receipt', 'invoice', 'bike', 'document']),
        ],
      },
    ],
  },
  {
    id: 't-tax',
    subject: 'Quarterly BAS: a few things I need',
    mailbox: 'inbox',
    unread: false,
    flagged: true,
    summary: [
      { text: 'Ada needs the December invoices and the new laptop receipt to lodge the quarter, ideally by Friday.', cites: [{ message: 'm-tax-1', words: 'I need your December invoices and the receipt for the new laptop. Friday would be ideal.' }] },
    ],
    messages: [
      {
        id: 'm-tax-1',
        from: 'ada',
        to: [ME],
        at: ago(70),
        body: 'Hi Alex,\n\nTo lodge the quarter I need your December invoices and the receipt for the new laptop. Friday would be ideal.\n\nAda',
      },
    ],
  },
  {
    id: 't-dogs',
    subject: 'The dogs met the neighbourhood',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-dogs-1',
        from: 'ruth',
        to: [ME],
        at: ago(80),
        body: 'Your two were the stars of the park this morning. Thought you would like these.\n\nRuth',
        attachments: [
          photo('a-dogs', 'park.jpg', 'dogs-park', 'Two dogs running across a grassy park under big shade trees', ['nature', 'dogs', 'park', 'grass', 'outdoors']),
        ],
      },
    ],
  },
  {
    id: 't-launch',
    subject: 'Launch plan: whiteboard from today',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-launch-1',
        from: 'priya',
        to: [ME, 'noah'],
        at: ago(98),
        body: 'Photo of the whiteboard before it gets wiped. Three milestones, the beta list, and who owns what.',
        attachments: [
          photo('a-board', 'whiteboard.jpg', 'whiteboard', 'A whiteboard with a timeline of three milestones, a beta list and owners', ['whiteboard', 'plan', 'office', 'document']),
        ],
      },
    ],
  },
  {
    id: 't-beach',
    subject: 'Beach house for the long weekend?',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    summary: [
      { text: 'Sam has the beach house free for the long weekend in January and offers you two nights.', cites: [{ message: 'm-beach-1', words: 'The beach house is free for the long weekend in January. Want two nights?' }] },
      { text: 'You asked for the Saturday and Sunday nights, if they are still free.', cites: [{ message: 'm-beach-2', words: 'Saturday and Sunday nights if they are still free.' }] },
    ],
    messages: [
      {
        id: 'm-beach-1',
        from: 'sam',
        to: [ME],
        at: ago(120),
        body: 'The beach house is free for the long weekend in January. Want two nights? Dogs welcome, the yard is fenced now.',
        attachments: [
          photo('a-beach', 'from-the-deck.jpg', 'beach', 'An empty beach with gentle waves and dunes, seen from a timber deck', ['nature', 'beach', 'ocean', 'outdoors']),
        ],
      },
      {
        id: 'm-beach-2',
        from: ME,
        to: ['sam'],
        at: ago(118),
        body: 'Yes please! Saturday and Sunday nights if they are still free.',
      },
    ],
  },
  {
    id: 't-trip',
    subject: 'Your trip to Melbourne: check in now',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    quiet: 'notification',
    messages: [
      {
        id: 'm-trip-1',
        from: 'airline',
        picture: LOGOS.airline,
        to: [ME],
        at: ago(8),
        body: 'Check-in is open for SA 412, Sydney to Melbourne, Thursday 17 December at 7:05 am. Choose your seat now.',
      },
    ],
  },
  {
    id: 't-bank',
    subject: 'A payment of $900.00 was made',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    quiet: 'notification',
    messages: [
      {
        id: 'm-bank-1',
        from: 'bank',
        picture: LOGOS.bank,
        to: [ME],
        at: ago(11),
        body: 'A payment of $900.00 to HARBOURSIDE REALTY was made from your Everyday account.',
      },
    ],
  },
  {
    id: 't-lookalike',
    subject: 'Unusual sign-in to your account',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    messages: [
      {
        id: 'm-lookalike-1',
        from: 'lookalike',
        fromName: 'Harbour Bank Security',
        to: [ME],
        at: ago(9),
        body: 'We noticed a sign-in to your Everyday account from a new device. If this was not you, confirm your details within 24 hours to keep your account open.\n\nHarbour Bank Security',
      },
    ],
  },
  {
    id: 't-pr',
    subject: '[northwind/runtime] Retry policy for tool calls',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    quiet: 'notification',
    messages: [
      {
        id: 'm-pr-1',
        from: 'gitforge',
        picture: LOGOS.gitforge,
        to: [ME],
        at: ago(4),
        body: 'noah-okafor requested your review on #412: Retry policy for tool calls.',
      },
    ],
  },
  {
    id: 't-rail',
    subject: 'OpenRail Weekly: the case for boring infrastructure',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    quiet: 'newsletter',
    messages: [
      {
        id: 'm-rail-1',
        from: 'openrail',
        picture: LOGOS.openrail,
        to: [ME],
        at: ago(14),
        body: 'This week: why boring infrastructure wins, a tour of three tiny databases, and the reader mailbag.',
        // HTML mail as the service sends it: cleaned, its web picture held back (data-remote-src) until Load images.
        html:
          '<div class="mail-body"><table width="100%" cellpadding="0" cellspacing="0" style="max-width:560px;margin:0 auto;font-family:Georgia,serif">' +
          '<tr><td><img data-remote-src="https://openrail.example/banner.png" width="560" height="120" alt="OpenRail Weekly"></td></tr>' +
          '<tr><td style="padding:16px 0"><h2 style="margin:0 0 8px;font-size:22px">The case for boring infrastructure</h2>' +
          '<p style="color:#333">This week: why boring infrastructure wins, a tour of three tiny databases, and the reader mailbag.</p>' +
          '<p><a href="https://openrail.example/issues/112" target="_blank" rel="noopener noreferrer" style="background:#1c6b48;color:#fff;padding:8px 14px;border-radius:4px;text-decoration:none">Read the issue</a></p>' +
          '</td></tr><tr><td style="font-size:12px;color:#888;border-top:1px solid #ddd;padding-top:8px">You get this because you subscribed at openrail.example.</td></tr></table></div>',
        remoteImages: true,
      },
    ],
  },
  {
    id: 't-grocer',
    subject: 'This week at Fresh Lane: stone fruit is back',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    quiet: 'newsletter',
    messages: [
      {
        id: 'm-grocer-1',
        from: 'grocer',
        to: [ME],
        at: ago(36),
        body: 'Peaches, nectarines and apricots are back. Plus: our Christmas order form is open.',
      },
    ],
  },
  {
    id: 't-gear',
    subject: '30% off trail shoes, this weekend only',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    quiet: 'newsletter',
    messages: [
      {
        id: 'm-gear-1',
        from: 'gear',
        to: [ME],
        at: ago(60),
        body: 'Our summer sale is on: 30% off trail shoes and packs until Sunday.',
        attachments: [
          photo('a-gear', 'summer-sale.jpg', 'ridge-sunrise', 'A promotional photo of hills at sunrise with trail shoes', ['nature', 'advert', 'shoes', 'mountains']),
        ],
      },
    ],
  },
  {
    id: 't-city',
    subject: 'Dinner Friday? New place in the city',
    mailbox: 'inbox',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-city-1',
        from: 'lena',
        to: [ME],
        at: ago(140),
        body: 'There is a new rooftop place with this view. Friday at 7?',
        attachments: [
          photo('a-skyline', 'rooftop.jpg', 'skyline', 'A city skyline at dusk seen from a rooftop bar', ['city', 'skyline', 'night', 'buildings']),
        ],
      },
    ],
  },
  {
    id: 't-floorplan',
    subject: 'Floor plan for the Banksia Street place',
    mailbox: 'archive',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-floorplan-1',
        from: 'tess',
        to: [ME],
        at: ago(200),
        body: 'As promised, the floor plan. Four bedrooms, the study is off the living room.',
        attachments: [
          photo('a-plan', 'floorplan.png', 'floorplan', 'A floor plan: four bedrooms, a study off the living room, a double garage', ['floor plan', 'house', 'document']),
        ],
      },
    ],
  },
  {
    // An invitation sent from Mail (#238): its copy in Sent shows who has answered what, and Add to calendar.
    id: 't-roadmap-invite',
    subject: 'Invitation: Q1 roadmap @ Tue 22 Dec 2026 8:00 - 9:00 (AEDT)',
    mailbox: 'sent',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-roadmap-invite',
        from: ME,
        to: ['noah', 'priya', 'lena'],
        at: ago(26),
        body:
          'Alex Morgan has invited you to: Q1 roadmap\n\nWhen: Tue 22 Dec 2026 8:00 - 9:00 (AEDT)\n\nWhere: https://meet.example.com/q1-roadmap\n\n' +
          'Guests: Alex Morgan, Noah Okafor, Priya Raman, Lena Vos\n\nA first pass at what we ship in Q1. Bring one thing you would cut.',
        invite: {
          method: 'request',
          cancelled: false,
          summary: 'Q1 roadmap',
          allDay: false,
          start: '2026-12-21T21:00:00Z',
          end: '2026-12-21T22:00:00Z',
          startLocal: '2026-12-22T08:00',
          endLocal: '2026-12-22T09:00',
          zone: 'Australia/Sydney',
          location: 'https://meet.example.com/q1-roadmap',
          link: 'https://meet.example.com/q1-roadmap',
          organizer: { email: 'alex@example.com', name: 'Alex Morgan' },
          recurring: false,
          guests: 4,
          me: { email: 'alex@example.com', name: 'Alex Morgan' },
          answer: null,
          answeredAt: null,
          answerable: false,
          why: null,
          event: 'roadmap-2026',
          organised: 'roadmap-2026',
          sequence: 0,
          planned: {
            summary: 'Q1 roadmap',
            date: '2026-12-22',
            start: '08:00',
            end: '09:00',
            zone: 'Australia/Sydney',
            location: 'https://meet.example.com/q1-roadmap',
            note: 'A first pass at what we ship in Q1. Bring one thing you would cut.',
          },
          guestAnswers: [
            { email: 'noah@northwind.example', name: 'Noah Okafor', answer: 'accepted' },
            { email: 'priya@northwind.example', name: 'Priya Raman', answer: 'tentative' },
            { email: 'lena.vos@example.net', name: 'Lena Vos', answer: null },
          ],
        },
      },
    ],
  },
  {
    id: 't-invoice',
    subject: 'Invoice 2026-11 from Alex Blues',
    mailbox: 'sent',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-invoice-1',
        from: ME,
        to: ['noah'],
        at: ago(330),
        body: 'Hi Noah,\n\nInvoice for November attached. Thanks!\n\nAlex',
        attachments: [pdf('a-invoice', 'Invoice 2026-11.pdf', '82 KB', 'Invoice for November: 12 days of consulting', ['invoice', 'document'])],
      },
    ],
  },
  {
    id: 't-draft',
    subject: 'Re: Quarterly BAS: a few things I need',
    mailbox: 'drafts',
    unread: false,
    flagged: false,
    messages: [
      {
        id: 'm-draft-1',
        from: ME,
        to: ['ada'],
        at: ago(6),
        body: 'Hi Ada,\n\nAttached are the December invoices. The laptop receipt is',
      },
    ],
  },
  {
    id: 't-old',
    subject: 'Your free trial ends tomorrow',
    mailbox: 'trash',
    unread: false,
    flagged: false,
    messages: [{ id: 'm-old-1', from: 'gear', to: [ME], at: ago(400), body: 'Your free trial of Summit+ ends tomorrow.' }],
  },
  {
    id: 't-junk',
    subject: 'Your card is on hold',
    mailbox: 'spam',
    unread: true,
    flagged: false,
    messages: [{ id: 'm-junk-1', from: 'lookalike', to: [ME], at: ago(30), body: 'Dear customer,\n\nYour card is on hold. Confirm your details within 24 hours:\nhttps://harbourbank-alerts.example/confirm?card=hold\n\nHarbour Bank' }],
  },
]

/**
 * The made-up mail as the service gives mail: a message from someone with a photo in your contacts has it (#481), as
 * all of it is from whom it says. The lookalike bank is no one in them.
 */
export const THREADS: readonly Thread[] = MADE_UP.map(t => ({
  ...t,
  messages: t.messages.map(m => {
    const photo = PEOPLE.find(p => p.id === m.from)?.photo
    return photo ? { ...m, photo } : m
  }),
}))
