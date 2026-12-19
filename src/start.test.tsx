import { describe, expect, it, vi } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { StartPage, startFailure } from './start'

/* #51: the desktop app's window while the Mail service starts, and where a start that failed says so. */

const frame = { minimize: vi.fn(), zoom: vi.fn(), close: vi.fn(), state: () => ({ focused: true, zoomed: false, fullScreen: false }), onState: () => () => {} }

describe('the start page', () => {
  it('says Mail is starting, busy, in the window as Mail’s page draws it: Desk’s menu bar its frame, with its controls', () => {
    const out = renderToStaticMarkup(<StartPage failure={null} frame={frame} mac={false} />)
    expect(out).toContain('Starting Mail')
    expect(out).toContain('role="status"')
    expect(out).toContain('desk-spinner-ring')
    // Mail's artwork as a card, decorative; the words on the frosted strip over it.
    expect(out).toMatch(/<figure class="start-card"><img src="[^"]*start-art[^"]*\.webp" alt=""/)
    expect(out).toMatch(/<figcaption class="start-strip">.*Starting Mail/)
    expect(out).toContain('role="menubar"')
    expect(out).toContain('Liberation Mail')
    expect(out).toContain('aria-label="Close"')
    expect(out).not.toContain('role="alert"')
  })

  it('draws no menu bar on a Mac, whose window has the system’s title bar and menu bar', () => {
    const out = renderToStaticMarkup(<StartPage failure={null} frame={null} mac />)
    expect(out).toContain('Starting Mail')
    expect(out).not.toContain('role="menubar"')
  })

  it('says a failed start in the window: the error as written, where the log is, Show log and Quit', () => {
    const failure = startFailure(`?${new URLSearchParams({ error: 'The Mail service exited (code 1):\n<no Java>', log: '/tmp/liberation-mail-me.log' })}`)
    expect(failure).toEqual({ error: 'The Mail service exited (code 1):\n<no Java>', log: '/tmp/liberation-mail-me.log' })
    const out = renderToStaticMarkup(<StartPage failure={failure} frame={frame} mac={false} onShowLog={() => {}} onQuit={() => {}} />)
    expect(out).toContain('role="alert"')
    expect(out).toContain('Mail couldn’t start')
    expect(out).toContain('The Mail service exited (code 1):\n&lt;no Java&gt;')
    expect(out).toContain('The log is at /tmp/liberation-mail-me.log')
    expect(out).toContain('Show log')
    expect(out).toContain('Quit')
    expect(out).not.toContain('Starting Mail')
  })

  it('is starting when the address says no error', () => {
    expect(startFailure('')).toBeNull()
    expect(startFailure('?log=/tmp/x.log')).toBeNull()
    expect(startFailure('?error=boom')).toEqual({ error: 'boom', log: null })
  })
})
