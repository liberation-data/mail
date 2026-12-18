/*
 * What a new message, a reply or a forward starts with in Compose. Kept apart from the window so it can be
 * tested without a DOM.
 */
import { fromPlainText, quote, toHTML } from '@liberation-data/desk/editor'
import type { EditorState, Transaction } from 'prosemirror-state'
import { ME, person } from './data'
import type { Thread } from './data'

export type ComposeMode = 'new' | 'reply' | 'replyAll' | 'forward'

/**
 * The original, quoted from its plain text, as Apple Mail starts a reply or forward. Plain text because every
 * message has it and it quotes exactly; desk/editor's fromHTML is only best-effort on other clients' HTML.
 * Empty for a new message, and while the message's body is still loading (`loaded` false): its text is then only
 * the snippet, which must not pass for the whole message. `date` formats the message's time, as the reader shows it.
 */
export function quotedOriginal(mode: ComposeMode, thread: Thread | null | undefined, date: (iso: string) => string): string {
  const last = thread?.messages.at(-1)
  if (!thread || !last || mode === 'new' || last.loaded === false) return ''
  const from = last.fromName ?? person(last.from).name
  if (mode === 'forward') {
    const headers = [
      `From: ${from} <${person(last.from).email}>`,
      `Subject: ${thread.subject}`,
      `Date: ${date(last.at)}`,
      `To: ${last.to.map(x => person(x).name).join(', ')}`,
    ].join('\n')
    return `Begin forwarded message:\n\n${quote(`${headers}\n\n${last.body}`)}`
  }
  return `On ${date(last.at)}, ${from} wrote:\n${quote(last.body)}`
}

/**
 * The body as the editor's HTML: what the person has written (an empty line for the caret when nothing yet),
 * then the quoted original. HTML because plain text can't start with an empty line.
 */
export function startingBody(written: string, original: string): { html: string } {
  const above = written ? toHTML(fromPlainText(written)) : '<p><br></p>'
  return { html: original ? above + toHTML(fromPlainText(original)) : above }
}

/**
 * The quoted original added below what the editor holds, for an original whose body came after the window opened:
 * what the person typed meanwhile stays, and Undo takes the quote back (setContent would lose both).
 */
export const appendOriginal = (state: EditorState, original: string): Transaction =>
  state.tr.insert(state.doc.content.size, fromPlainText(original).content)

/**
 * A Compose window's route, "<mode>:<thread id>", read safely: anything unknown is a new message. The id is
 * everything after the first colon, since real mail's thread ids have colons of their own ("gmail:…"). A new
 * message's route may name the account (its address) to start from instead, "new:<address>": the account
 * whose mailbox was showing. A reply's or forward's may name that account too, "<mode>@<address>:<thread id>"
 * ([answerRoute]); one without it (any saved before) reads the whole conversation.
 */
export function composeRoute(route: string): { mode: ComposeMode; threadId: string | null; account: string | null; to?: string } {
  const at = route.indexOf(':')
  let named = at < 0 ? route : route.slice(0, at)
  const rest = at < 0 ? null : route.slice(at + 1) || null
  // A new message to someone: "new=<their address, URI-encoded>", so it holds no colon or @ of its own.
  let to: string | undefined
  if (named.startsWith('new=')) {
    try {
      to = decodeURIComponent(named.slice(4)) || undefined
    } catch {
      to = undefined
    }
    named = 'new'
  }
  const by = named.indexOf('@')
  const kind = by < 0 ? named : named.slice(0, by)
  const scope = by < 0 ? null : named.slice(by + 1) || null
  const mode: ComposeMode = kind === 'reply' || kind === 'replyAll' || kind === 'forward' ? kind : 'new'
  return mode === 'new' ? { mode, threadId: null, account: named === 'new' ? rest : null, ...(to ? { to } : {}) } : { mode, threadId: rest, account: scope }
}

/**
 * A reply's or forward's route to the conversation [threadId], from [account]'s own mailbox when one is showing: there
 * the reply answers what that mailbox showed, that account's threads of the conversation only.
 */
export const answerRoute = (mode: Exclude<ComposeMode, 'new'>, threadId: string, account: string | null): string =>
  account ? `${mode}@${account}:${threadId}` : `${mode}:${threadId}`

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

/** A reply's or forward's subject: "Re: " or "Fwd: " before the thread's, not doubled. Empty for a new message. */
export function replySubject(mode: ComposeMode, thread: Thread | null | undefined): string {
  if (!thread || mode === 'new') return ''
  return `${mode === 'forward' ? 'Fwd' : 'Re'}: ${thread.subject.replace(/^(Re|Fwd): /, '')}`
}

/** The message a reply answers: the newest one someone other than you sent. */
export const answeredMessage = (thread: Thread | null | undefined) => thread?.messages.findLast(m => m.from !== ME)

/**
 * Who a reply goes to, as addresses for the To field. Apple Mail's way: a reply answers the newest message someone
 * else sent, so replying in a thread whose newest message is your own goes to the other person, not to you. Reply
 * All adds everyone that message went to, and anyone your own later messages added. With no message from anyone
 * else (a thread of your own), it goes to whoever your newest message went to. You, and people with no address,
 * are never included. Empty for a forward.
 */
export function replyRecipients(mode: ComposeMode, thread: Thread | null | undefined): string {
  const messages = thread?.messages ?? []
  if (mode === 'forward' || mode === 'new' || !messages.length) return ''
  const answered = answeredMessage(thread)
  const i = answered ? messages.indexOf(answered) : -1
  const ids = answered
    ? mode === 'replyAll' ? [answered.from, ...answered.to, ...messages.slice(i + 1).flatMap(m => m.to)] : [answered.from]
    : (messages.at(-1)?.to ?? [])
  const emails = ids.filter(id => id !== ME).map(id => person(id).email).filter(Boolean)
  return [...new Set(emails)].join(', ')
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
