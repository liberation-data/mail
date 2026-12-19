import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { Splash, TAGLINE, splashEdge, startFailure } from './start'

/* #51, #57: the desktop app's splash while the Mail service starts, and where a start that failed says so. */

describe('the splash', () => {
  it('shows Mail’s artwork, its name and the website’s tagline, says Mail is starting (busy, read aloud) and the version', () => {
    const out = renderToStaticMarkup(<Splash failure={null} version="1.2.3" />)
    // Decorative: the words say what it is.
    expect(out).toMatch(/<img class="splash-art" src="[^"]*splash-art[^"]*\.webp" alt=""/)
    expect(out).toContain('<h1>Liberation Mail</h1>')
    expect(TAGLINE).toBe('Your mail. A little more intelligent.')
    expect(out).toContain(`<p>${TAGLINE}</p>`)
    expect(out).toMatch(/<footer class="splash-footer">.*role="status".*Starting Mail.*Version 1\.2\.3/)
    expect(out).toContain('class="splash-progress" aria-hidden="true"')
    expect(out).not.toContain('role="alert"')
    // No window chrome of its own: it is a splash, not Mail's window.
    expect(out).not.toContain('role="menubar"')
  })

  it('fills its window where the system draws the corners (a Mac, Windows), and draws its own inside the edge on Linux', () => {
    expect(renderToStaticMarkup(<Splash failure={null} version="1" />)).toContain('<main class="splash">')
    const linux = renderToStaticMarkup(<Splash failure={null} version="1" edge={24} />)
    expect(linux).toContain('<div class="splash-window" style="padding:24px">')
    expect(linux).toContain('<main class="splash splash-own-edge">')
  })

  it('keeps its footer one row, as high when a slow start says more, so nothing moves (#63)', () => {
    const css = readFileSync(new URL('./mail.css', import.meta.url), 'utf8')
    expect(css).toMatch(/\.splash-footer \{[^}]*\n {2}height: var\(--splash-footer\);/)
    expect(css).toMatch(/\.splash-loading\.desk-loading \{[^}]*flex-direction: row;[^}]*white-space: nowrap;/)
  })

  it('fades out once Mail’s window has shown', () => {
    expect(renderToStaticMarkup(<Splash failure={null} version="1" leaving />)).toContain('class="splash-window splash-leaving"')
  })

  it('says a failed start in the splash: the error as written, what to do next, where the log is, Show log, Quit and Try again', () => {
    const failure = startFailure(`?${new URLSearchParams({ error: 'The Mail service exited (code 1):\n<no Java>', log: '/tmp/liberation-mail-me.log', edge: '24' })}`)
    expect(failure).toEqual({ error: 'The Mail service exited (code 1):\n<no Java>', log: '/tmp/liberation-mail-me.log' })
    const out = renderToStaticMarkup(<Splash failure={failure} version="1" onShowLog={() => {}} onQuit={() => {}} onTryAgain={() => {}} />)
    expect(out).toContain('role="alert"')
    expect(out).toContain('Mail couldn’t start')
    expect(out).toContain('The Mail service exited (code 1):\n&lt;no Java&gt;')
    // What to do next (HIG §2 Writing), the log as the way to find out why.
    expect(out).toContain('Try again. If Mail still can’t start, the log says why.')
    expect(out).toContain('The log is at /tmp/liberation-mail-me.log')
    // Try again (#56) last and the one default, so Return presses it: it starts focused.
    const buttons = [...out.matchAll(/<button([^>]*)>(.*?)<\/button>/g)].map(([, attributes, label]) => ({ label: label!.replace(/<[^>]*>/g, ''), isDefault: /autofocus/i.test(attributes!) }))
    expect(buttons).toEqual([{ label: 'Show log', isDefault: false }, { label: 'Quit', isDefault: false }, { label: 'Try again', isDefault: true }])
    // Still Mail's splash, its name over the art; no longer starting.
    expect(out).toContain('<h1>Liberation Mail</h1>')
    expect(out).not.toContain('Starting Mail')
    expect(out).not.toContain('splash-progress')
  })

  it('says what to do after a failed start with no log too', () => {
    const out = renderToStaticMarkup(<Splash failure={{ error: 'boom', log: null }} version="1" onQuit={() => {}} onTryAgain={() => {}} />)
    expect(out).toContain('<p>Try again.</p>')
    expect(out).not.toContain('the log')
    expect(out).not.toContain('Show log')
  })

  it('is starting when the address says no error', () => {
    expect(startFailure('')).toBeNull()
    expect(startFailure('?log=/tmp/x.log')).toBeNull()
    expect(startFailure('?error=boom')).toEqual({ error: 'boom', log: null })
  })

  it('reads its edge from the address, only as a small whole number', () => {
    expect(splashEdge('?edge=24')).toBe(24)
    for (const search of ['', '?edge=', '?edge=-3', '?edge=2.5', '?edge=900', '?edge=x']) expect(splashEdge(search)).toBe(0)
  })

  it('under reduced motion fades nothing out and breathes its progress line in place, and keeps its edge in forced colours', () => {
    const css = readFileSync(new URL('./mail.css', import.meta.url), 'utf8')
    const reduced = css.slice(css.indexOf('@media (prefers-reduced-motion: reduce) {\n  .splash-window'))
    expect(reduced).toMatch(/^@media \(prefers-reduced-motion: reduce\) \{\n {2}\.splash-window \{ transition: none; \}\n(?: {2}\/\*.*\*\/\n)? {2}\.splash-progress::before \{ width: 100%; animation: desk-spinner-breathe [^;]+; \}/)
    // Desk's own reduced-motion keyframes, which the breathing line borrows, still exist.
    const desk = readFileSync(new URL('../node_modules/@liberation-data/desk/dist/desk.css', import.meta.url), 'utf8')
    expect(desk).toContain('@keyframes desk-spinner-breathe')
    // At an even pace: an eased run lingers at the edge and is gone for a third of each cycle.
    expect(css).toMatch(/animation: splash-progress [\d.]+s linear infinite;/)
    expect(css).toMatch(/\.splash-own-edge \{ outline: 1px solid CanvasText/)
    // No view transition any more: the splash and Mail's window are two windows.
    expect(css).not.toContain('@view-transition')
  })
})
