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
 *    referrer.
 */

export const SANDBOX = 'allow-same-origin allow-popups allow-popups-to-escape-sandbox'

/** The policy: nothing remote, unless pictures are let in. */
export function policy(origin: string, images: boolean): string {
  const img = ['data:', origin, ...(images ? ['https:', 'http:'] : [])].join(' ')
  return `default-src 'none'; style-src 'unsafe-inline'; font-src data:; img-src ${img}; base-uri 'none'; form-action 'none'`
}

/** Pictures from the web put back, for "Load images": only web addresses, as the service kept them. */
export const withRemoteImages = (html: string): string => html.replace(/ data-remote-src="(https?:[^"]*)"/gi, ' src="$1"')

/**
 * The look a message gets before its own styles: the reader's type, pictures no wider than the pane. Long words
 * break with `break-word`, never `anywhere`: `anywhere` lets a table column shrink to one letter (a "Status" header
 * stood on end, a letter per line, in GitHub's mail).
 */
const BASE = `
  :root { color-scheme: light; }
  html, body { margin: 0; padding: 0; background: #fff; }
  body { font: 14px/1.5 -apple-system, BlinkMacSystemFont, "SF Pro Text", "Segoe UI", Cantarell, Roboto, "Helvetica Neue", sans-serif;
    color: #1d1d1f; overflow-wrap: break-word; padding: 12px 16px; }
  img { max-width: 100%; height: auto; }
  img:not([src]) { visibility: hidden; }
  table { max-width: 100%; }
  pre { white-space: pre-wrap; }
  a { color: #0a63d1; }
  blockquote { margin: 0 0 0 0.5em; padding-left: 0.8em; border-left: 2px solid #c8c8cc; color: #444; }
`

export function srcdoc(html: string, opts: { readonly origin: string; readonly images: boolean }): string {
  const csp = policy(opts.origin, opts.images).replace(/"/g, '&quot;')
  const body = opts.images ? withRemoteImages(html) : html
  return `<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="${csp}"><meta name="referrer" content="no-referrer"><base target="_blank"><style>${BASE}</style></head><body>${body}</body></html>`
}
