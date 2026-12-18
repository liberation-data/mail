import { parsePlain, safeHref } from '@liberation-data/desk/editor'
import type { Block } from '@liberation-data/desk/editor'

/*
 * A PLAIN-TEXT BODY AS ITS WRITER LAID IT OUT, for the reader to draw as Apple Mail does. Desk's parsePlain reads the
 * structure every plain-text mail program writes: paragraphs, lists ("- ", "* ", "• ", "1. ", "1) "), and quotes
 * (">" lines, nested as ">>" or "> >", runs of empty quoted lines collapsed). On top of that, what is mail's own:
 *
 *  - the attribution line ("On Mon 14 Dec, Kai wrote:") goes with the quote it introduces, so the two are drawn as one;
 *  - the signature, after the "-- " line, is set apart and muted;
 *  - web and mail addresses in the text are links (`linkify`), only ever http(s) and mailto.
 *
 * Format=flowed text (RFC 3676) arrives with its soft line breaks already joined by the service (Flowed.kt), which
 * reads the part's Content-Type. Nothing here makes HTML: the reader draws these blocks as React text, escaped.
 */

export type MailBlock =
  | { readonly kind: 'para'; readonly text: string }
  | { readonly kind: 'list'; readonly ordered: boolean; readonly start: number; readonly items: readonly string[] }
  /** A quote, and the line that introduced it ("On …, Kai wrote:"), if it had one. */
  | { readonly kind: 'quote'; readonly attribution?: string; readonly blocks: readonly MailBlock[] }
  /** What follows the "-- " line, up to any quote below it. */
  | { readonly kind: 'signature'; readonly blocks: readonly MailBlock[] }

/**
 * A plain-text body as blocks to draw. Should parsePlain ever fail on a body anyway, the body is drawn as it came,
 * one paragraph of text, rather than not at all.
 */
export function parseBody(text: string): MailBlock[] {
  const lines = text.replace(/\r\n?/g, '\n').split('\n')
  try {
    return shape(parsePlain(lines.map(capped).join('\n')))
  } catch {
    return [{ kind: 'para', text: lines.join('\n') }]
  }
}

/** The most quote levels drawn: each level costs a pass over its lines, and a frame (and parsePlain a stack frame, desk#328). */
const MAX_DEPTH = 32

/**
 * A line quoted deeper than MAX_DEPTH, with its marks written again as MAX_DEPTH of them. The marks are counted by
 * peeling them exactly as parsePlain does (a ">" with a space allowed before it, then a space after it taken off),
 * in one pass, so whatever spacing parsePlain would nest, this counts.
 */
function capped(line: string): string {
  let at = 0
  let depth = 0
  for (;;) {
    const mark = line[at] === '>' ? at : line[at] === ' ' && line[at + 1] === '>' ? at + 1 : -1
    if (mark < 0) break
    at = line[mark + 1] === ' ' ? mark + 2 : mark + 1
    depth++
  }
  return depth > MAX_DEPTH ? `${'>'.repeat(MAX_DEPTH)} ${line.slice(at)}` : line
}

function shape(blocks: readonly Block[]): MailBlock[] {
  return signed(attributed(blocks.map(b => (b.kind === 'quote' ? { kind: 'quote', blocks: shape(b.blocks) } : b))))
}

/**
 * "wrote:" in the languages whose mail programs most often write it, at the end of the line or before the writer's
 * name ("schrieb Kai Nakamura <kai@…>:", as German Gmail has it). Modest on purpose: a line that only ends in a colon
 * ("Begin forwarded message:") is left a paragraph.
 */
const WROTE = /(?:^|\s)(?:wrote|schrieb|a écrit|escribió|ha scritto|schreef|skrev)(?:\s[^:]{0,100})?\s*:\s*$/i
/** How such a line starts, when a long one is wrapped over two or three lines (Gmail wraps at 78). */
const OPENS = /^(?:On|Am|Le|El|Il|Op|På|Den)\s/

/**
 * The lines at the end of a paragraph that introduce the quote below it: the "wrote:" line, and the one or two
 * before it when they are the start of the same wrapped line. -1: none.
 */
function attributionStart(lines: readonly string[]): number {
  const last = lines.length - 1
  if (last < 0 || !WROTE.test(lines[last]!) || SAID.test(lines[last]!)) return -1
  for (let i = last; i >= Math.max(0, last - 2); i--) {
    // A line ending a sentence is the message's own, not the start of a wrapped attribution.
    if (i < last && /[.!?]$/.test(lines[i]!) && !ABBREVIATION.test(lines[i]!)) break
    if (OPENS.test(lines[i]!)) return i
  }
  return last
}

/** A line-end that is a date's or a name's, not a sentence's ("10:30 p.m.", "Acme Inc."). */
const ABBREVIATION = /(?:\b[ap]\.m|\b(?:Inc|Ltd|Co|Corp|Jr|Sr|Dr|Mr|Mrs|Ms|Prof|St))\.$/i

/** A sentence that only ends in "wrote:" ("Here's what she wrote:", "as you wrote:"), which is the message's own. */
const SAID = /\b(?:what|that|which|as) +\S+ +wrote *:\s*$/i

/** A paragraph that ends in an attribution line gives that line to the quote below it. */
function attributed(blocks: readonly MailBlock[]): MailBlock[] {
  const out: MailBlock[] = []
  for (const b of blocks) {
    const before = out.at(-1)
    if (b.kind === 'quote' && before?.kind === 'para') {
      const lines = before.text.split('\n')
      const at = attributionStart(lines)
      if (at >= 0) {
        out.pop()
        if (at > 0) out.push({ kind: 'para', text: lines.slice(0, at).join('\n') })
        out.push({ ...b, attribution: lines.slice(at).join(' ') })
        continue
      }
    }
    out.push(b)
  }
  return out
}

/** The signature separator, "-- ", as it reads once trailing spaces are gone (which many programs take off). */
const SEPARATOR = '--'

/**
 * The first "-- " line at this level starts the signature: the rest of its paragraph and what follows, until a quote
 * (a reply's history below the signature, as top-posted mail has it).
 */
function signed(blocks: readonly MailBlock[]): MailBlock[] {
  const [at, cut] = separator(blocks)
  if (at < 0) return [...blocks]
  const lines = (blocks[at] as { readonly text: string }).text.split('\n')
  const end = blocks.findIndex((b, i) => i > at && b.kind === 'quote')
  const after = end < 0 ? blocks.length : end
  const rest = lines.slice(cut + 1)
  const signature: MailBlock[] = [...(rest.length ? [{ kind: 'para' as const, text: rest.join('\n') }] : []), ...blocks.slice(at + 1, after)]
  return [
    ...blocks.slice(0, at),
    ...(cut > 0 ? [{ kind: 'para' as const, text: lines.slice(0, cut).join('\n') }] : []),
    ...(signature.length ? [{ kind: 'signature' as const, blocks: signature }] : []),
    ...blocks.slice(after),
  ]
}

/** The block and line of the first "-- " line outside a ``` (or ~~~) code block (a ``` line with another ` is inline code), where "--" may be code: [-1, -1] if none. */
function separator(blocks: readonly MailBlock[]): [number, number] {
  let code = false
  for (let at = 0; at < blocks.length; at++) {
    const b = blocks[at]!
    if (b.kind !== 'para') continue
    const lines = b.text.split('\n')
    for (let cut = 0; cut < lines.length; cut++) {
      if (/^\s*(?:```(?!.*`)|~~~)/.test(lines[cut]!)) code = !code
      else if (!code && lines[cut] === SEPARATOR) return [at, cut]
    }
  }
  return [-1, -1]
}

/**
 * Where a reply's quoted history starts: its first quote (with its attribution, which is part of it), or a line
 * ending in a colon just above it ("Begin forwarded message:"). The reader draws a faint line there, as it does for
 * HTML mail, so the new message stands apart from what it answers. -1: nothing is quoted.
 */
export function historyStart(blocks: readonly MailBlock[]): number {
  const quote = blocks.findIndex(b => b.kind === 'quote')
  if (quote <= 0) return quote
  const q = blocks[quote] as { readonly attribution?: string }
  const before = blocks[quote - 1]!
  return !q.attribution && before.kind === 'para' && /:\s*$/.test(before.text) ? quote - 1 : quote
}

/** A run of text, or a link in it. */
export type Segment = { readonly text: string; readonly href?: string }

/**
 * Web addresses with their scheme, mailto: ones, and bare mail addresses. Nothing else becomes a link. A mail address
 * is tried only from the start of a run of its characters, so a long line of them costs one pass, not its square.
 */
const LINK = /\b(?:https?:\/\/|mailto:)[^\s<>"]+|(?<![\w.%+-])[\w.%+-]+@[a-z\d-]+(?:\.[a-z\d-]+)*\.[a-z]{2,}\b/gi

/** Text cut into runs and links. A link's trailing punctuation is the sentence's, and a ")" only its own if it opened one. */
export function linkify(text: string): Segment[] {
  const out: Segment[] = []
  let from = 0
  for (const m of text.matchAll(LINK)) {
    let link = m[0]
    while (/[.,;:!?'"*_]$/.test(link) || (/[)\]]$/.test(link) && !balanced(link))) link = link.slice(0, -1)
    const href = /^(https?:|mailto:)/i.test(link) ? link : `mailto:${link}`
    if (!safeHref(href) || /^(https?:\/\/|mailto:)$/i.test(link)) continue
    if (m.index > from) out.push({ text: text.slice(from, m.index) })
    out.push({ text: link, href })
    from = m.index + link.length
  }
  if (from < text.length) out.push({ text: text.slice(from) })
  return out
}

const balanced = (link: string): boolean => {
  const close = link.at(-1) === ')' ? ')' : ']'
  const open = close === ')' ? '(' : '['
  return link.split(open).length >= link.split(close).length
}
