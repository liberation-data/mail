import { describe, expect, it } from 'vitest'
import { policy, QUOTE_START, SANDBOX, srcdoc, whenParsed, withRemoteImages } from './mailHtml'

const html = '<p>Hi</p><img data-remote-src="https://track.example/p.gif" width="1"><img src="/api/attachments/a1/content">'

describe('HTML mail in its frame', () => {
  it("keeps the reader's margin when a message's body sets none (its body attributes merge onto ours)", () => {
    const doc = srcdoc('<html><body style="margin:0;padding:0"><style>body { padding: 0 !important }</style><p>Hi</p></body></html>', { origin: 'http://localhost', images: false })
    expect(doc).toMatch(/html \{ padding: 6px 8px !important; \}/)
    expect(doc).not.toMatch(/body \{[^}]*padding: 12px/)
  })

  it('runs nothing: the sandbox has no scripts', () => {
    expect(SANDBOX.split(' ')).not.toContain('allow-scripts')
    expect(SANDBOX.split(' ')).toContain('allow-popups')
  })

  it('loads nothing from the web until pictures are asked for', () => {
    const doc = srcdoc(html, { origin: 'http://localhost:5199', images: false })
    expect(doc).toContain(`content="${policy('http://localhost:5199', false)}"`)
    expect(policy('http://localhost:5199', false)).toBe(
      "default-src 'none'; style-src 'unsafe-inline'; font-src data:; img-src data: http://localhost:5199; base-uri 'none'; form-action 'none'",
    )
    expect(doc).not.toMatch(/\ssrc="https:/)
    // The policy comes before anything of the message's.
    expect(doc.indexOf('Content-Security-Policy')).toBeLessThan(doc.indexOf('<p>Hi</p>'))
    expect(doc).toContain('<base target="_blank">')
  })

  it('Load images lets web pictures in, and only web addresses', () => {
    const doc = srcdoc(html, { origin: 'http://localhost:5199', images: true })
    expect(doc).toContain('<img src="https://track.example/p.gif" width="1">')
    expect(policy('http://localhost:5199', true)).toContain('img-src data: http://localhost:5199 https: http:')
    expect(withRemoteImages('<img data-remote-src="javascript:alert(1)">')).toBe('<img data-remote-src="javascript:alert(1)">')
  })

  it('sets a reply apart from the history it quotes: a faint line where the quote starts, the history muted', () => {
    const doc = srcdoc('<p>Thanks</p>', { origin: 'http://localhost', images: false })
    expect(doc).toContain(`${QUOTE_START} { border-top: 1px solid`)
    // Gmail's outermost quote only: a quote inside it gets no second line.
    expect(QUOTE_START).toContain('.gmail_quote:not(.gmail_quote .gmail_quote)')
    expect(doc).toMatch(/blockquote \{[^}]*color: #6e6e73/)
  })
})

describe('a newsletter that sets its page to the window’s height', () => {
  it('gets a page as tall as what it holds, so the frame can grow to fit', () => {
    const doc = srcdoc('<html><body style="height:100%"><table height="100%"><tr><td>Hi</td></tr></table></body></html>', { origin: 'http://localhost', images: true })
    expect(doc).toMatch(/html, body \{ height: auto !important; min-height: 0 !important; \}/)
  })
})

describe('a frame fitted once its message is parsed', () => {
  // A frame whose document changes as Chromium's does: the empty page it starts with, then the message, parsing and
  // then parsed. Its load event never comes here, as it doesn't while a picture the message carries is still fetched.
  const setup = () => {
    let doc: { URL: string; readyState: string } = { URL: 'about:blank', readyState: 'complete' }
    const frame = { get contentDocument() { return doc } } as unknown as HTMLIFrameElement
    const queue: (() => void)[] = []
    const frames = { request: (f: () => void) => queue.push(f), cancel: (id: number) => { queue[id - 1] = () => {} } }
    const tick = () => queue.splice(0).forEach(f => f())
    return { frame, frames, tick, set: (d: typeof doc) => { doc = d } }
  }

  it('fits when the page is parsed, without waiting for its pictures (the load event)', () => {
    const { frame, frames, tick, set } = setup()
    let fitted = 0
    whenParsed(frame, () => fitted++, frames)
    tick()
    expect(fitted).toBe(0) // the empty page the frame starts with
    set({ URL: 'about:srcdoc', readyState: 'loading' })
    tick()
    expect(fitted).toBe(0)
    set({ URL: 'about:srcdoc', readyState: 'interactive' })
    tick()
    expect(fitted).toBe(1)
    tick()
    expect(fitted).toBe(1) // once, then it stops looking
  })

  it('stops looking when the frame goes', () => {
    const { frame, frames, tick, set } = setup()
    let fitted = 0
    const stop = whenParsed(frame, () => fitted++, frames)
    stop()
    set({ URL: 'about:srcdoc', readyState: 'interactive' })
    tick()
    expect(fitted).toBe(0)
  })

  // The browser's own requestAnimationFrame, which throws "Illegal invocation" when called on another object (as a
  // method of the frames given): it threw before the frame could ever be fitted (the Electron test, frame-fit).
  it('calls the browser’s requestAnimationFrame as itself', () => {
    const { frame, set } = setup()
    const g = globalThis as unknown as Record<string, unknown>
    const queued: (() => void)[] = []
    const own = function (this: unknown, f: () => void) {
      if (this !== undefined && this !== globalThis) throw new TypeError('Illegal invocation')
      return queued.push(f)
    }
    const was = [g.requestAnimationFrame, g.cancelAnimationFrame]
    g.requestAnimationFrame = own
    g.cancelAnimationFrame = own
    try {
      let fitted = 0
      whenParsed(frame, () => fitted++)
      set({ URL: 'about:srcdoc', readyState: 'interactive' })
      queued.splice(0).forEach(f => f())
      expect(fitted).toBe(1)
    } finally {
      ;[g.requestAnimationFrame, g.cancelAnimationFrame] = was
    }
  })
})
