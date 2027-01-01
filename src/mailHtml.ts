/*
 * A message's HTML as the document of a sandboxed iframe. The service has already cleaned it (service/…/HtmlSafety:
 * no scripts, no event handlers, no forms or frames, remote pictures moved to `data-remote-src`); this is the
 * second line:
 *
 *  - the iframe is sandboxed without `allow-scripts`, so nothing in it runs, whatever got through;
 *  - its Content Security Policy loads nothing from the web: styles only inline, fonts and pictures only from the
 *    message itself (`data:`) or the service (`origin`, for pictures the message carries). "Load images" lets
 *    pictures from the web in, and only then, as Apple Mail's privacy default does;
 *  - links open outside the mail: `<base target="_blank">`, and the frame may open them (`allow-popups`), with no
 *    referrer. In Junk the frame may not: the window asks first, and opens them itself (junk.tsx).
 */

export const SANDBOX = 'allow-same-origin allow-popups allow-popups-to-escape-sandbox'
/** For a message in Junk: no link opens by itself, however it is pressed, nor before the window hears of the press. */
export const JUNK_SANDBOX = 'allow-same-origin'

/** The policy: nothing remote, unless pictures are let in. */
export function policy(origin: string, images: boolean): string {
  const img = ['data:', origin, ...(images ? ['https:', 'http:'] : [])].join(' ')
  return `default-src 'none'; style-src 'unsafe-inline'; font-src data:; img-src ${img}; base-uri 'none'; form-action 'none'`
}

/** Pictures from the web put back, for "Load images": only web addresses, as the service kept them. */
export const withRemoteImages = (html: string): string => html.replace(/ data-remote-src="(https?:[^"]*)"/gi, ' src="$1"')

/**
 * Where the quoted history of a reply starts, as the mail programs most people use mark it: Gmail's quote (its
 * outermost only), Thunderbird's "wrote:" line, Apple Mail's cited quote, Outlook's reply header. A faint line above
 * it sets the new message apart from what it answers; the history itself is muted, with a bar for each level. Apple
 * Mail's quote is the bar itself, so its line is drawn above the bar rather than meeting it.
 */
const APPLE_QUOTE_START = 'blockquote[type="cite"]:not(blockquote *):not(.moz-cite-prefix + blockquote)'
export const QUOTE_START = ['.gmail_quote:not(.gmail_quote .gmail_quote)', '.moz-cite-prefix', APPLE_QUOTE_START, '#divRplyFwdMsg'].join(', ')

/**
 * The look a message gets before its own styles: the reader's type, pictures no wider than the pane. Long words
 * break with `break-word`, never `anywhere`: `anywhere` lets a table column shrink to one letter (a "Status" header
 * stood on end, a letter per line, in GitHub's mail).
 */
const BASE = `
  :root { color-scheme: light; }
  /* White on the body only: a body's background (this one, or a message's own) then fills the whole page, margin
     included. */
  html { margin: 0; }
  body { margin: 0; padding: 0; background: #fff; }
  /* The reader's margin is the page's, not the body's: a message's own <body style="padding:0"> is merged onto this
     body when it is parsed, and its own styles come after these, so a body padding was lost (text against the edge).
     Nothing a message says reaches html's padding; its background still fills it. Half the reader's usual margin:
     enough for a message with none, little extra for one that pads itself. */
  html { padding: 6px 8px !important; }
  /* The text size chosen in Settings (setMailTextScale). What a message sizes itself, in px, stays as sent. */
  body { font: calc(14px * var(--mail-text-scale, 1))/1.5 -apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Cantarell, Roboto, "Helvetica Neue", sans-serif;
    color: #1d1d1f; overflow-wrap: break-word; }
  img { max-width: 100%; height: auto; }
  /* A newsletter's "height: 100%" on the page would make it as tall as this frame, which is sized to fit the page:
     the frame would never grow. The page takes the height of what it holds. */
  html, body { height: auto !important; min-height: 0 !important; }
  img:not([src]) { visibility: hidden; }
  table { max-width: 100%; }
  pre { white-space: pre-wrap; }
  a { color: #0a63d1; }
  blockquote { margin: 0 0 0 0.5em; padding-left: 0.8em; border-left: 2px solid #0a63d1; color: #6e6e73; }
  blockquote blockquote { border-left-color: #1f8a4c; }
  blockquote blockquote blockquote { border-left-color: #b8660b; }
  ${QUOTE_START} { border-top: 1px solid #d2d2d7; margin-top: 16px; padding-top: 12px; }
  ${APPLE_QUOTE_START} { border-top: 0; padding-top: 0; margin-top: 28px; position: relative; }
  ${APPLE_QUOTE_START}::before { content: ""; position: absolute; top: -14px; left: calc(-0.5em - 2px); right: 0;
    border-top: 1px solid #d2d2d7; }
  .gmail_attr, .moz-cite-prefix { color: #6e6e73; }
  /* The words a summary's sentence rests on (citedWords.ts), with an ink of their own: the message's may be white. */
  ::highlight(mail-cited) { background-color: #bcd9fb; color: #1d1d1f; }
  @media (forced-colors: active) { ::highlight(mail-cited) { background-color: Highlight; color: HighlightText; } }
`

export function srcdoc(html: string, opts: { readonly origin: string; readonly images: boolean }): string {
  const csp = policy(opts.origin, opts.images).replace(/"/g, '&quot;')
  const body = opts.images ? withRemoteImages(html) : html
  return `<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="${csp}"><meta name="referrer" content="no-referrer"><base target="_blank"><style>${BASE}</style></head><body>${body}</body></html>`
}

/** Gives a message's page [d] the text size chosen in Settings, in place: a page made again would lose its pictures. */
export const setMailTextScale = (d: Document, scale: number): void => d.documentElement.style.setProperty('--mail-text-scale', String(scale))

/** The message's page in [frame], once parsed: null until then, or for the empty page a frame starts with. */
export function parsedIn(frame: HTMLIFrameElement): Document | null {
  const d = frame.contentDocument
  return d?.URL === 'about:srcdoc' && d.readyState !== 'loading' ? d : null
}

/**
 * Calls [then] once a frame's message is parsed: its page can be measured, though its pictures may not have arrived.
 * The frame's load event waits for every picture, and a picture the message carries (`cid:`) may first be fetched
 * from the mail server, so a frame fitted only at load kept its first height (two lines) until the picture came.
 * Checks each animation frame; gives a stop.
 */
export function whenParsed(
  frame: HTMLIFrameElement,
  then: () => void,
  frames: { readonly request: (f: () => void) => number; readonly cancel: (id: number) => void } = {
    // Called as themselves: as methods of this object, the browser's throw "Illegal invocation".
    request: f => requestAnimationFrame(f),
    cancel: id => cancelAnimationFrame(id),
  },
): () => void {
  let id = 0
  const check = () => {
    if (parsedIn(frame)) then()
    else id = frames.request(check)
  }
  check()
  return () => frames.cancel(id)
}

/**
 * A key with Ctrl, ⌘ or Alt pressed in a message's page [d] goes on to Mail, as if pressed on its [frame]: a frame keeps
 * its keys to itself, so after a click in a message Ctrl+R, Ctrl+N or Ctrl+W did nothing. Ctrl+A stays the page's own.
 */
export function passKeys(d: Document, frame: HTMLElement): void {
  d.addEventListener('keydown', e => {
    if (!(e.ctrlKey || e.metaKey || e.altKey) || isSelectAll(e)) return
    if (!frame.dispatchEvent(new KeyboardEvent('keydown', e))) e.preventDefault()
  })
}

type KeyPress = Pick<KeyboardEvent, 'key' | 'ctrlKey' | 'metaKey' | 'altKey' | 'shiftKey'>
const isSelectAll = (e: KeyPress) => e.key?.toLowerCase() === 'a' && e.ctrlKey !== e.metaKey && !e.altKey && !e.shiftKey

/** Keys a text field uses before Mail does: Select all, and delete a word or line (Move to Trash elsewhere). */
export const isFieldKey = (e: KeyPress) => isSelectAll(e) || (e.key === 'Backspace' && e.ctrlKey !== e.metaKey && !e.altKey && !e.shiftKey)
