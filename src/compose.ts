/*
 * What a new message, a reply or a forward starts with in Compose. Kept apart from the window so it can be
 * tested without a DOM.
 */
import { fromPlainText, quote, toHTML } from '@liberation-data/desk/editor'
import { closeHistory } from 'prosemirror-history'
import type { Node as PMNode, Slice } from 'prosemirror-model'
import { Plugin, PluginKey } from 'prosemirror-state'
import type { EditorState, Transaction } from 'prosemirror-state'
import { accountName, addressOf, type AccountJson } from './accounts'
import { ME, person } from './data'
import type { Message, Named, Thread } from './data'

export type ComposeMode = 'new' | 'reply' | 'replyAll' | 'forward'

const FORWARD_LINE = 'Begin forwarded message:'

/** Whether a forward's kept text [html] holds the message it forwards, as [quotedOriginal] puts it there (its first line may have been deleted). */
export const holdsForwarded = (html: string): boolean => html.includes(FORWARD_LINE) || html.includes('<blockquote')

/** As much of a message's text as the Mail service keeps (ContentFetcher.MAX_TEXT): one this long was cut there. */
export const TEXT_KEPT = 100_000

/** Who [m] is from and went to, by its own header; the made-up mail has none, and its people say. */
function headerOf(m: Message): { from: Named; to: readonly Named[]; cc: readonly Named[] } {
  if (m.header) return { ...m.header, from: m.header.from ?? { name: 'Unknown sender', email: '' } }
  const cc = m.cc ?? []
  return { from: { ...person(m.from), ...(m.fromName ? { name: m.fromName } : {}) }, to: m.to.filter(id => !cc.includes(id)).map(person), cc: cc.map(person) }
}
/** "Tess Calder <tess@harbourside.example>", or what there is of it. */
const written = ({ name, email }: Named): string => (name && name !== email ? (email ? `${name} <${email}>` : name) : email)
/** A header's text on one line: a line break a sender put in a name or subject starts no line of its own. */
const oneLine = (s: string): string => s.replace(/[\r\n]+/g, ' ')

/**
 * The original, quoted from its plain text, as Apple Mail starts a reply or forward. Plain text because every
 * message has it and it quotes exactly; desk/editor's fromHTML is only best-effort on other clients' HTML.
 * Empty for a new message, and while the message's body is still loading (`loaded` false): its text is then only
 * the snippet, which must not pass for the whole message. Nor for a forward whose text the mail server no longer gives. `date` formats the message's time, as the reader shows it.
 */
export function quotedOriginal(mode: ComposeMode, thread: Thread | null | undefined, date: (iso: string) => string): string {
  const last = thread?.messages.at(-1)
  if (!thread || !last || mode === 'new' || last.loaded === false || (mode === 'forward' && last.bodyless && last.body)) return ''
  const { from, to, cc } = headerOf(last)
  if (mode === 'forward') {
    const headers = [
      `From: ${written(from)}`,
      `Subject: ${thread.subject}`,
      `Date: ${date(last.at)}`,
      ...(to.length ? [`To: ${to.map(written).join(', ')}`] : []),
      ...(cc.length ? [`Cc: ${cc.map(written).join(', ')}`] : []),
    ].map(oneLine).join('\n')
    return `${FORWARD_LINE}\n\n${quote(`${headers}\n\n${last.body}`)}`
  }
  return `On ${date(last.at)}, ${oneLine(from.name ?? from.email)} wrote:\n${quote(last.body)}`
}

/**
 * The body as the editor's HTML: what the person has written (an empty line for the caret when nothing yet),
 * then the quoted original. HTML because plain text can't start with an empty line.
 */
export function startingBody(written: string, original: string): { html: string } {
  const above = written ? toHTML(fromPlainText(written)) : '<p><br></p>'
  return { html: original ? withOriginal(above, original) : above }
}

/** A body's [html] with the quoted original below it: a reply's draft kept before its text came (#140), opened with it here. */
export const withOriginal = (html: string, original: string): string => html + toHTML(fromPlainText(original))

/**
 * The quoted original added below what the editor holds, for an original whose body came after the window opened:
 * what the person typed meanwhile stays, and Undo takes the quote back (setContent would lose both).
 */
export const appendOriginal = (state: EditorState, original: string): Transaction =>
  state.tr.insert(state.doc.content.size, fromPlainText(original).content)

/**
 * A Compose window's route, "<mode>:<thread id>", read safely: anything unknown is a new message. The id is
 * everything after the first colon, since real mail's thread ids have colons of their own ("gmail:…"). A new
 * message's route may name the account (as accounts.ts `accountName` has it) to start from instead, "new:<name>": the account
 * whose mailbox was showing. A reply's or forward's may name that account too, "<mode>@<name>:<thread id>"
 * ([answerRoute]); one without it (any saved before) reads the whole conversation. A forward's, once its conversation is
 * here, names the message it forwards (`message`, [forwardRoute]), and says whether its text isn't in it yet (`without`, [withoutText]).
 * A reply's says both only while the text it quotes isn't in it (#140). One begun in Junk says so (`junk`): the id may be
 * that of a conversation elsewhere too (#850).
 */
export function composeRoute(route: string): { mode: ComposeMode; threadId: string | null; account: string | null; to?: string; message?: string; without?: boolean; junk?: boolean } {
  const at = route.indexOf(':')
  let named = at < 0 ? route : route.slice(0, at)
  const rest = at < 0 ? null : route.slice(at + 1) || null
  const decoded = (s: string) => {
    try {
      return decodeURIComponent(s) || undefined
    } catch {
      return undefined
    }
  }
  // A new message to someone: "new=<their address, URI-encoded>", so it holds no colon or @ of its own.
  let to: string | undefined
  if (named.startsWith('new=')) {
    to = decoded(named.slice(4))
    named = 'new'
  }
  // A forward of one message, or a reply to quote one: "forward=<its Message-ID or id, URI-encoded>", the same.
  let message: string | undefined
  let without = false
  const naming = /^(forward|replyAll|reply)=/.exec(named)
  if (naming) {
    const end = named.includes('@') ? named.indexOf('@') : named.length
    const m = named.slice(naming[0].length, end)
    without = m.endsWith('+')
    message = decoded(without ? m.slice(0, -1) : m)
    named = `${naming[1]}${named.slice(end)}`
  }
  const junk = named.endsWith(IN_JUNK)
  if (junk) named = named.slice(0, -IN_JUNK.length)
  const by = named.indexOf('@')
  const kind = by < 0 ? named : named.slice(0, by)
  const scope = by < 0 ? null : named.slice(by + 1) || null
  const mode: ComposeMode = kind === 'reply' || kind === 'replyAll' || kind === 'forward' ? kind : 'new'
  return mode === 'new' ? { mode, threadId: null, account: named === 'new' ? rest : null, ...(to ? { to } : {}) } : { mode, threadId: rest, account: scope, ...(message ? { message } : {}), ...(without ? { without } : {}), ...(junk ? { junk } : {}) }
}

/** Ends what comes after the @ in the route of an answer begun in Junk: no address ends so. */
const IN_JUNK = ';junk'

/**
 * A reply's or forward's route to the conversation [threadId], from [account]'s own mailbox when one is showing: there
 * the reply answers what that mailbox showed, that account's threads of the conversation only. [junk]: as Junk showed it.
 */
export const answerRoute = (mode: Exclude<ComposeMode, 'new'>, threadId: string, account: string | null, junk = false): string =>
  account || junk ? `${mode}@${account ?? ''}${junk ? IN_JUNK : ''}:${threadId}` : `${mode}:${threadId}`

/**
 * A forward's [route], naming the message it forwards (or a reply's, the one it is still to quote): kept with its draft, so one opened again never takes the text of
 * another that has come to the conversation since. By its Message-ID, which stays though the message is filed elsewhere.
 * And by the [thread] holding it, when given: the conversation's id may be another thread's, which asked for alone hasn't it.
 */
export const forwardRoute = (route: string, m: Pick<Message, 'id' | 'messageId'>, thread?: string): string =>
  // A draft's route is kept up to 2,048 characters.
  route.replace(/^(forward|replyAll|reply)(?:=[^@:]*)?(@[^:]*)?:(.*)$/s, (_, kind: string, by: string | undefined, id: string) =>
    `${kind}=${encodeURIComponent(m.messageId && m.messageId.length <= 300 ? m.messageId : m.id)}${by ?? ''}:${thread ?? id}`)

/** A forward's or reply's [route], saying that its draft hasn't the forwarded or quoted text: a quote among what was typed isn't it. A `+`, which [forwardRoute] encodes in an id. */
export const withoutText = (route: string): string => route.replace(/^(forward|replyAll|reply)(?:=([^@:+]*)\+?)?(?=[@:])/, (_, kind: string, message = '') => `${kind}=${message}+`)

/** A reply's [route] once the text it quotes is in it: as a new reply's, naming no message. */
export const quotedRoute = (route: string): string => route.replace(/^(replyAll|reply)=[^@:]*/, '$1')

/**
 * A new message's route, starting from [account] when one's mailbox is showing, or (the sender card's New message)
 * the account the mail came to; [to] fills the To field.
 */
export const newMessageRoute = (account: string | null, to?: string): string => {
  const kind = to ? `new=${encodeURIComponent(to)}` : 'new'
  return account ? `${kind}:${account}` : kind
}

/**
 * The account a message goes from: a reply's own thread's, else the one chosen, else the thread's, else (a new message)
 * the account whose mailbox was showing if it is still signed in, else the first signed in.
 */
export function fromAccount(o: {
  replying: boolean
  threadAccount?: string | null
  chosen: string | null
  startFrom: string | null
  senders: string[]
}): string | null {
  const start = o.startFrom && o.senders.includes(o.startFrom) ? o.startFrom : null
  return (o.replying ? o.threadAccount : null) ?? o.chosen ?? o.threadAccount ?? start ?? o.senders[0] ?? null
}

/** An address a message can go from: an account's own, an alias of its (#275), or someone else's it may send as. */
export interface FromChoice {
  /** The account that sends it, as accounts.ts `accountName` has it. */
  readonly account: string
  readonly address: string
  /** Someone else's address: set apart in the menu, and never chosen for the person. */
  readonly theirs: boolean
}

/** An account as From needs it. A Microsoft account's aliases aren't offered yet, as Exchange may put its main address in their place (#317). */
type SendsFrom = Pick<AccountJson, 'email' | 'handle' | 'provider' | 'aliases' | 'sendsAs'>

/**
 * What From offers: each account's address and then its aliases, and after them all someone else's addresses (#275).
 * An address two accounts have is offered from each, and one Gmail has for someone else's that is another account of the
 * person's in [known] (every account, those that can't send now too) is the person's own. [only]: a reply's account, whose
 * addresses alone it can go from.
 */
export function fromChoices(senders: readonly SendsFrom[], only: string | null, known: readonly SendsFrom[] = senders): FromChoice[] {
  const own = new Set(known.flatMap(a => [a.email, ...(a.aliases ?? [])]))
  const all = senders.filter(a => only === null || accountName(a) === only).flatMap(a => {
    const other = a.provider === 'microsoft' ? [] : [...(a.aliases ?? []), ...(a.sendsAs ?? [])]
    return [a.email, ...other].map(address => ({ account: accountName(a), address, theirs: !own.has(address) }))
  })
  return [...all.filter(c => !c.theirs), ...all.filter(c => c.theirs)]
}

/**
 * The address a reply to [answered] starts from (#275), as in Apple Mail and Gmail: the first of the person's own in
 * [choices] that it was sent to, in To and then Cc; null for none, and it goes from the account's own.
 */
export function answersFrom(answered: Message | undefined, choices: readonly FromChoice[]): string | null {
  const to = [...(answered?.header?.to ?? []), ...(answered?.header?.cc ?? [])].map(p => p.email.toLowerCase())
  return to.find(email => choices.some(c => !c.theirs && c.address.toLowerCase() === email)) ?? null
}

/** A reply's or forward's subject: "Re: " or "Fwd: " before the thread's, not doubled. Empty for a new message. */
export function replySubject(mode: ComposeMode, thread: Thread | null | undefined): string {
  if (!thread || mode === 'new') return ''
  return `${mode === 'forward' ? 'Fwd' : 'Re'}: ${thread.subject.replace(/^(Re|Fwd): /, '')}`
}

/** A conversation as it was sent: without a draft in it made elsewhere, which no one has had. One of drafts only is itself. */
export function withoutDrafts(t: Thread): Thread {
  const messages = t.messages.filter(m => !m.draft)
  return messages.length ? { ...t, messages } : t
}

/** The message a reply answers: the newest one someone other than you sent. */
export const answeredMessage = (thread: Thread | null | undefined) => thread?.messages.findLast(m => m.from !== ME)

/**
 * The people a message went to in To, and those in Cc, as ids. `to` holds both: `cc` says which were Cc, and real
 * mail's header which were in To as well (an address of real mail is its id).
 */
const sentTo = (m: Message) => {
  const cc = m.cc ?? []
  const inTo = new Set(m.header?.to.map(p => p.email.toLowerCase()))
  return { to: m.to.filter(id => !cc.includes(id) || inTo.has(id)), cc }
}

/**
 * Who a reply goes to, as addresses for the To and Cc fields. Apple Mail's way: a reply answers the newest message
 * someone else sent, so replying in a thread whose newest message is your own goes to the other person, not to you.
 * Reply goes to its sender alone, or its Reply-To when it has one (one that is only you leaves the sender). Reply
 * all, as in Apple Mail, Gmail and Outlook (#272): To has its sender (or that Reply-To) and everyone it went to in To; Cc has everyone it was Cc'd to; anyone your own later
 * messages added goes in To or Cc as they had them. With no message from anyone else (a thread of your own), Reply
 * goes to everyone your newest message went to, and Reply all to its To and its Cc as they were. You (every address
 * of yours), and people with no address, are never included, and no one is in both: To keeps them. Empty for a forward.
 */
export function replyRecipients(mode: ComposeMode, thread: Thread | null | undefined): { to: string; cc: string } {
  const messages = thread?.messages ?? []
  if (mode === 'forward' || mode === 'new' || !messages.length) return { to: '', cc: '' }
  const answered = answeredMessage(thread)
  const emails = (ids: readonly string[]) => [...new Set(ids.filter(id => id !== ME).map(id => person(id).email).filter(Boolean))]
  // Its Reply-To in place of its sender (RFC 5322 §3.6.2), unless that is only you.
  const answerTo = answered?.replyTo?.filter(id => id !== ME)
  const sender = answered ? (answerTo?.length ? answerTo : [answered.from]) : []
  if (mode === 'reply') return { to: emails(answered ? sender : messages.at(-1)!.to).join(', '), cc: '' }
  // Reply all: the message answered, and your own after it; or, in a thread of your own, your newest.
  const sent = answered ? [answered, ...messages.slice(messages.indexOf(answered) + 1)].map(sentTo) : [sentTo(messages.at(-1)!)]
  const to = emails([...sender, ...sent.flatMap(m => m.to)])
  const cc = emails(sent.flatMap(m => m.cc)).filter(e => !to.includes(e))
  return { to: to.join(', '), cc: cc.join(', ') }
}

/** The first name in a display name, or null when it isn't one (empty, or an address or a handle with no letters). */
export function firstName(name: string | null | undefined): string | null {
  const word = name?.trim().split(/\s+/)[0]?.replace(/[,"']/g, '')
  return word && !word.includes('@') && /\p{L}/u.test(word) ? word : null
}

/**
 * The stand-in for Draft a Reply until a local model writes it (#15): greets the sender by their own first name and
 * signs with the account's, leaving the name off rather than inventing one.
 */
export function standInDraft(theirName: string | null | undefined, myName: string | null | undefined): string {
  const them = firstName(theirName)
  const me = firstName(myName)
  return `Hi ${them ?? 'there'},\n\nThanks for your note. I will get back to you shortly.${me ? `\n\n${me}` : ''}`
}

/** Where the draft Draft a Reply wrote is now, kept through every edit so Draft Again finds it. */
interface DraftRange {
  readonly from: number
  readonly to: number
  /** The person changed the draft itself since Draft a Reply last wrote it: a draft still streaming stops there. */
  readonly taken?: boolean
}

const draftKey = new PluginKey<DraftRange | null>('mail.draft')

/*
 * Maps the draft's range through every change: text typed inside it (the draft edited) stays part of it, and marks it
 * taken; text typed just before or just after it doesn't. Set by Draft a Reply's own transactions.
 */
const draftTracker = new Plugin<DraftRange | null>({
  key: draftKey,
  state: {
    init: () => null,
    apply(tr, range) {
      const set = tr.getMeta(draftKey) as DraftRange | undefined
      if (set !== undefined) return set
      if (!range || !tr.docChanged) return range
      let { from, to } = range
      let taken = range.taken ?? false
      for (const map of tr.mapping.maps) {
        map.forEach((oldStart, oldEnd) => {
          if (oldStart < to && oldEnd > from) taken = true
        })
        from = map.map(from, 1)
        to = Math.max(from, map.map(to, -1))
      }
      return { from, to, taken }
    },
  },
})

const blank = (node: PMNode) => node.textContent.trim() === ''

/**
 * Where the quoted original starts: its "On … wrote:" line, the paragraph just before the first quote (when it
 * ends in a colon, as quotedOriginal's does), else the quote itself; the end when there is no quote (yet).
 */
export function quoteStart(doc: PMNode): number {
  let pos = 0
  let prev: { node: PMNode; pos: number } | null = null
  for (let i = 0; i < doc.childCount; i++) {
    const node = doc.child(i)
    if (node.type.name === 'blockquote') {
      return prev && prev.node.type.name === 'paragraph' && prev.node.textContent.trim().endsWith(':') ? prev.pos : pos
    }
    prev = { node, pos }
    pos += node.nodeSize
  }
  return doc.content.size
}

/**
 * What the person wrote: the body without what it quotes (the quotes, and the line that says whose they are) and
 * without a signature (what follows a line of "--").
 */
export function ownWords(doc: PMNode): string {
  const words: string[] = []
  let signed = false
  for (let i = 0; i < doc.childCount; i++) {
    const node = doc.child(i)
    if (node.type.name === 'blockquote') {
      signed = false
      continue
    }
    const text = node.textBetween(0, node.content.size, '\n', '\n').trim()
    const quotes = i + 1 < doc.childCount && doc.child(i + 1).type.name === 'blockquote' && /^On .+ wrote:$/s.test(text)
    if (signed || quotes || text === FORWARD_LINE) continue
    const lines = text.split('\n')
    const end = lines.findIndex(l => l.trim() === '--')
    signed = end >= 0
    words.push(...(signed ? lines.slice(0, end) : lines))
  }
  return words.join('\n')
}

/**
 * Whether [words] say that something is attached: "attached", "attachment", "enclosed" and the like, whole words
 * only. Not in a file's name or a link, nor "attached to" something, unless to this message. English for now.
 * (A name is looked for from its start only: from every letter, a long run without a space would take seconds.)
 */
export const speaksOfFiles = (words: string): boolean =>
  /(?<![\p{L}\p{N}_])(?:attach(?:e[ds]|ing|ments?)?|enclos(?:ed?|es|ing))(?![\p{L}\p{N}_])(?!\s+to\s+(?!(?:this|the)\s+(?:e-?mail|mail|message|reply|note)(?!\p{L})))/iu.test(
    words.replace(/https?:\/\/\S+|(?<![\p{L}\p{N}_./%-])[\p{L}\p{N}_./%-]+\.(?:[a-z0-9]{2,5}|[A-Z0-9]{2,5})(?![\p{L}\p{N}])/gu, ' '),
  )

/**
 * Where a new draft goes, as a range it replaces. The rule (#5): a draft replaces only what a draft wrote.
 * - Draft Again: the earlier draft, with any edits made inside it; text typed before or after it stays.
 * - First draft, nothing typed above the quote: the empty lines there.
 * - First draft, something typed above the quote: kept; the draft goes after it, before the quote.
 * The quote, and edits to it, are never touched.
 */
export function draftRange(state: EditorState): DraftRange {
  const earlier = draftKey.getState(state)
  if (earlier && earlier.to > earlier.from) return earlier
  const end = quoteStart(state.doc)
  let pos = 0
  let afterTyped = -1
  for (let i = 0; i < state.doc.childCount && pos < end; i++) {
    const node = state.doc.child(i)
    pos += node.nodeSize
    if (!blank(node)) afterTyped = pos
  }
  return afterTyped < 0 ? { from: 0, to: end } : { from: afterTyped, to: afterTyped }
}

/** What Draft a Reply writes into: an editor's view, or a state of its own in a test. */
export interface DraftTarget {
  readonly state: EditorState
  dispatch(tr: Transaction): void
  updateState(state: EditorState): void
}

/**
 * Draft a Reply's writing, streamed: `show` puts the text so far in the draft's place, `finish` the whole draft.
 * Only the draft's own range changes (draftRange's rule). While it streams nothing goes to the undo history; at
 * the end the draft goes in as one step of its own, so one Undo takes the whole draft back, leaving what was there
 * before (the empty line, or the earlier draft). Once the person changes the draft itself while it streams, they have
 * taken over: it stops there, keeping what is there, and `show` and `finish` return false (true while it writes).
 */
export function streamDraft(target: DraftTarget): { show(text: string): boolean; finish(text: string): boolean } {
  if (!target.state.plugins.includes(draftTracker)) {
    target.updateState(target.state.reconfigure({ plugins: [...target.state.plugins, draftTracker] }))
  }
  // A new draft: what the person changed in the earlier one is now its to replace.
  const { from, to } = draftRange(target.state)
  const start = { from, to }
  const before: Slice = target.state.doc.slice(start.from, start.to)
  target.dispatch(target.state.tr.setMeta(draftKey, start).setMeta('addToHistory', false))
  const range = () => draftKey.getState(target.state) ?? start
  const put = (content: PMNode['content'] | Slice, history: boolean) => {
    const { from, to } = range()
    const tr = target.state.tr
    if ('openStart' in content) tr.replace(from, to, content)
    else tr.replaceWith(from, to, content)
    // The range's blocks are whole top-level blocks, so the draft now ends where the old one did, moved by the growth.
    tr.setMeta(draftKey, { from, to: to + tr.doc.content.size - target.state.doc.content.size })
    if (history) closeHistory(tr)
    else tr.setMeta('addToHistory', false)
    target.dispatch(tr)
  }
  const taken = () => draftKey.getState(target.state)?.taken === true
  return {
    show: text => {
      if (taken()) return false
      put(fromPlainText(text).content, false)
      return true
    },
    finish: text => {
      if (taken()) return false
      put(before, false)
      put(fromPlainText(text).content, true)
      // The next thing typed is a step of its own, not part of the draft's.
      target.dispatch(closeHistory(target.state.tr))
      return true
    },
  }
}
