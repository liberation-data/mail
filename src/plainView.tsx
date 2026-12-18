import { memo, useMemo } from 'react'
import { historyStart, linkify, parseBody } from './plainText'
import type { MailBlock } from './plainText'

/*
 * A plain-text body drawn as Apple Mail draws one (plainText.ts reads it): paragraphs and lists, each quote level with
 * its own bar and muted, nested quotes nested, the "wrote:" line with its quote, the signature muted. Everything is
 * React text, escaped: a plain body never becomes HTML. Links go only to the web and to mail; they open outside the
 * app (the desktop app's guardWindow, a browser's new tab).
 */

/** A line of text with its web and mail addresses as links. */
function Linked({ text }: { readonly text: string }) {
  return linkify(text).map((s, i) =>
    s.href ? (
      <a key={i} href={s.href} target="_blank" rel="noopener noreferrer nofollow">
        {s.text}
      </a>
    ) : (
      s.text
    ),
  )
}

function Blocks({ blocks, start = -1 }: { readonly blocks: readonly MailBlock[]; readonly start?: number }) {
  return blocks.map((b, i) => {
    const first = i === start ? 'quote-start' : undefined
    switch (b.kind) {
      case 'para':
        return <p key={i} className={first}><Linked text={b.text} /></p>
      case 'list': {
        const items = b.items.map((item, j) => <li key={j}><Linked text={item} /></li>)
        return b.ordered ? <ol key={i} start={b.start}>{items}</ol> : <ul key={i}>{items}</ul>
      }
      case 'signature':
        return <div key={i} className="mail-signature"><Blocks blocks={b.blocks} /></div>
      case 'quote': {
        const quote = (
          <blockquote key={i} className={b.attribution || !first ? 'mail-quote' : 'mail-quote quote-start'}>
            <Blocks blocks={b.blocks} />
          </blockquote>
        )
        if (!b.attribution) return quote
        // The line that introduced the quote, drawn with it: the two are one piece of the history.
        return (
          <div key={i} className={first ? 'mail-cited quote-start' : 'mail-cited'}>
            <p className="mail-attribution"><Linked text={b.attribution} /></p>
            {quote}
          </div>
        )
      }
    }
  })
}

/**
 * A message's plain text, its quoted history set apart by a faint line as HTML mail's is: only when something is
 * above it (a reply written below the quote needs no line at the top of the message). Drawn again only when the text
 * changes: a long body is a pass over every line and link.
 */
export const PlainBody = memo(function PlainBody({ text }: { readonly text: string }) {
  const blocks = useMemo(() => parseBody(text), [text])
  const start = historyStart(blocks)
  return <Blocks blocks={blocks} start={start > 0 ? start : -1} />
})
