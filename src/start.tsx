// start.tsx: the desktop app's window while the Mail service starts (#51). main.cjs opens the window on this page at
// once, before the service, which can take seconds on a large mailbox: a dock click shows Mail straight away, and a
// second click finds a window to bring forward. When the service answers, the app loads Mail's page in the same
// window; a start that fails comes back here, with ?error= and ?log=, and says so in the window.
//
// The window as Mail's page draws it, with nothing in it yet: off a Mac Desk's menu bar is the frame (dragging the
// window, its controls at the end), as in app.tsx; on a Mac the system's title bar and menu bar are used. A desk of its
// own, remembering nothing: the start page leaves Mail's windows as they were. In the middle, Mail's artwork (an eagle
// over red ranges at sunrise) as a card, "Starting Mail" on a frosted strip over its lower part; Mail's page fades in
// over it (mail.css, @view-transition).
//
// The artwork is the Mail page's of liberation-data.com: src/assets/mail/hero-red-ranges.jpg in
// liberation-data/liberation-data.github.io (2048×1152), here 1200 px wide as WebP (assets/start-art.webp).
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { createDesk, isHostWindow } from '@liberation-data/desk'
import type { HostWindow } from '@liberation-data/desk'
import { Button, DeskShell, Loading, MenuBar, menuAction, menuSeparator } from '@liberation-data/desk/react'
import type { Menu } from '@liberation-data/desk/react'
import '@liberation-data/desk/desk.css'
import './mail.css'
import art from './assets/start-art.webp'

/** A start that failed: what went wrong, and where the app's log is. */
export interface StartFailure {
  readonly error: string
  readonly log: string | null
}

/** The failure the app put in the page's address, or null while it is starting. */
export function startFailure(search: string): StartFailure | null {
  const params = new URLSearchParams(search)
  const error = params.get('error')
  return error === null ? null : { error, log: params.get('log') }
}

interface Native {
  platform?: unknown
  window?: unknown
  showLog?: () => void
}

/**
 * The app menu, off a Mac, as Mail's page has it (Desk puts About and Settings… there), with what can be done while
 * starting: About and Settings… need Mail's page, so they are disabled, not hidden (HIG §5 Menus); Quit, with Ctrl+Q,
 * which the app answers itself (native-menus.cjs offMacKey), closes the window, which quits off a Mac.
 */
export function startMenus(onQuit: (() => void) | undefined): Menu[] {
  const later = () => {}
  return [{
    id: 'app',
    label: 'Liberation Mail',
    emphasis: true,
    items: [
      menuAction('About Liberation Mail', later, { disabled: true }),
      menuSeparator(),
      menuAction('Settings…', later, { shortcut: 'mod+comma', disabled: true }),
      menuSeparator(),
      menuAction('Quit', onQuit ?? later, { shortcut: 'mod+q', disabled: !onQuit }),
    ],
  }]
}

export function StartPage({ failure, frame, mac, onShowLog, onQuit }: {
  failure: StartFailure | null
  /** The window this page is the frame of, off a Mac (app.tsx nativeWindow); null in a browser tab or on a Mac. */
  frame: HostWindow | null
  mac: boolean
  onShowLog?: () => void
  onQuit?: () => void
}) {
  return (
    <DeskShell desk={createDesk()} toasts={false}>
      <div className="app">
        {!mac && <MenuBar menus={startMenus(onQuit)} shortcuts={false} {...(frame ? { frame } : {})} />}
        <main className="start">
          {failure ? (
            <div className="start-failed" role="alert">
              <div className="start-message">
                <h1>Mail couldn’t start</h1>
                <p className="start-error">{failure.error}</p>
                <p>Quit, then open Mail again.{failure.log && ' If it still can’t start, the log says why.'}</p>
                {failure.log && <p className="start-log">The log is at {failure.log}</p>}
              </div>
              <div className="start-actions">
                {failure.log && onShowLog && <Button onClick={onShowLog}>Show log</Button>}
                {onQuit && <Button intent="default" onClick={onQuit} autoFocus>Quit</Button>}
              </div>
            </div>
          ) : (
            <figure className="start-card">
              {/* Decorative: the strip says what is happening. */}
              <img src={art} alt="" width={1200} height={675} draggable={false} />
              <figcaption className="start-strip">
                <Loading label="Starting Mail" slow="Mail is opening your mailbox. A large one takes a few seconds." size="regular" className="start-loading" />
              </figcaption>
            </figure>
          )}
        </main>
      </div>
    </DeskShell>
  )
}

const container = typeof document === 'undefined' ? null : document.getElementById('root')
if (container) {
  const native = (globalThis as { mailNative?: Native }).mailNative
  const frame = native?.platform === 'linux' && isHostWindow(native.window) ? native.window : null
  const quit = frame ?? (isHostWindow(native?.window) ? native.window : null)
  createRoot(container).render(
    <StrictMode>
      <StartPage
        failure={startFailure(location.search)}
        frame={frame}
        mac={native?.platform === 'darwin'}
        {...(native?.showLog ? { onShowLog: () => native.showLog?.() } : {})}
        // Closing the window of a start that failed quits Mail (main.cjs), on a Mac too.
        {...(quit ? { onQuit: () => quit.close() } : {})}
      />
    </StrictMode>,
  )
}
