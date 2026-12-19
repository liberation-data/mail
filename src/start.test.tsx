import { describe, expect, it, vi } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { StartPage, startFailure, startMenus } from './start'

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

  it('gives its app menu the main page’s items, as they can be while starting: About and Settings… disabled, Quit', () => {
    const quit = vi.fn()
    const menus = startMenus(quit)
    expect(menus).toHaveLength(1)
    const [app] = menus
    expect(app).toMatchObject({ id: 'app', label: 'Liberation Mail', emphasis: true })
    const items = app!.items as readonly { type: string; label?: string; shortcut?: string; disabled?: unknown; onSelect?: () => void }[]
    expect(items.map(i => i.type === 'separator' ? '-' : i.label)).toEqual(['About Liberation Mail', '-', 'Settings…', '-', 'Quit'])
    expect(items[0]).toMatchObject({ disabled: true })
    expect(items[2]).toMatchObject({ shortcut: 'mod+comma', disabled: true })
    expect(items[4]).toMatchObject({ shortcut: 'mod+q' })
    expect(items[4]!.disabled).toBeFalsy()
    items[4]!.onSelect!()
    expect(quit).toHaveBeenCalledTimes(1)
    // In a browser tab, with nothing to quit: disabled, not hidden.
    expect(startMenus(undefined)[0]!.items).toContainEqual(expect.objectContaining({ label: 'Quit', disabled: true }))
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
    // What to do next (HIG §2 Writing), the log as the way to find out why.
    expect(out).toContain('Quit, then open Mail again. If it still can’t start, the log says why.')
    expect(out).toContain('The log is at /tmp/liberation-mail-me.log')
    expect(out).toContain('Show log')
    expect(out).toContain('Quit')
    expect(out).not.toContain('Starting Mail')
  })

  it('says what to do after a failed start with no log too', () => {
    const out = renderToStaticMarkup(<StartPage failure={{ error: 'boom', log: null }} frame={null} mac onQuit={() => {}} />)
    expect(out).toContain('Quit, then open Mail again.</p>')
    expect(out).not.toContain('the log')
  })

  it('is starting when the address says no error', () => {
    expect(startFailure('')).toBeNull()
    expect(startFailure('?log=/tmp/x.log')).toBeNull()
    expect(startFailure('?error=boom')).toEqual({ error: 'boom', log: null })
  })
})
