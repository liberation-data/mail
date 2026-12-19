// start.tsx: the desktop app's splash while the Mail service starts (#51, #57). main.cjs opens it at once, a small
// frameless window of its own, before the service, which can take seconds on a large mailbox: a dock click shows Mail
// straight away, and a second click finds a window to bring forward. When the service answers, Mail's window opens on
// Mail's page, hidden until that has painted, and then this one fades out and closes. A start that fails comes back
// here, with ?error= and ?log=, and says so in the splash.
//
// Mail's artwork fills it (an eagle soaring over red ranges at sunrise; the same light or dark, it is a picture), the
// app's name and the website's tagline over its sky, and a footer on Desk's surface, as Mail's window is, saying what
// is happening (Desk's Loading) and the version; a thin progress line along its bottom edge. Dragging the art moves the
// window. On Linux the window is transparent and the page draws the corners and the shadow, ?edge= pixels inside it
// (main.cjs, start-up.cjs splashOptions); a Mac and Windows draw their own.
//
// The artwork was made for Mail with an image model: 1536×1024, cropped to the splash's 16:10 and kept at twice its
// size, 1280×800, as WebP (assets/splash-art.webp).
import { StrictMode, useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import { createDesk, isHostWindow } from '@liberation-data/desk'
import { Button, DeskShell, Loading } from '@liberation-data/desk/react'
import '@liberation-data/desk/desk.css'
import './mail.css'
import art from './assets/splash-art.webp'

declare const __MAIL_VERSION__: string

/** The website's tagline (liberation-data.com/mail). */
export const TAGLINE = 'Your mail. A little more intelligent.'

/** How long the splash fades out once Mail's window has shown (start-up.cjs SPLASH_FADE_MS). */
const FADE_MS = 150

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

/** How far inside the window the splash is drawn, with its own corners and shadow: ?edge=, Linux only (main.cjs). */
export function splashEdge(search: string): number {
  const edge = Number(new URLSearchParams(search).get('edge'))
  return Number.isInteger(edge) && edge > 0 && edge <= 64 ? edge : 0
}

interface Native {
  platform?: unknown
  window?: unknown
  showLog?: () => void
}

export function Splash({ failure, version, edge = 0, leaving = false, onShowLog, onQuit }: {
  failure: StartFailure | null
  version: string
  /** Drawn this far inside the window, with corners and a shadow of its own (Linux); 0 fills the window. */
  edge?: number
  /** Fading out, Mail's window having shown. */
  leaving?: boolean
  onShowLog?: () => void
  onQuit?: () => void
}) {
  return (
    <DeskShell desk={createDesk()} toasts={false}>
      <div className={leaving ? 'splash-window splash-leaving' : 'splash-window'} style={edge ? { padding: edge } : undefined}>
        <main className={edge ? 'splash splash-own-edge' : 'splash'}>
          {/* Decorative: the words say what it is. */}
          <img className="splash-art" src={art} alt="" width={1280} height={800} draggable={false} />
          <div className="splash-title">
            <h1>Liberation Mail</h1>
            <p>{TAGLINE}</p>
          </div>
          {failure ? (
            <div className="splash-failed" role="alert">
              <h2>Mail couldn’t start</h2>
              <p className="start-error">{failure.error}</p>
              <p>Quit, then open Mail again.{failure.log && ' If it still can’t start, the log says why.'}</p>
              {failure.log && <p className="start-log">The log is at {failure.log}</p>}
              <div className="start-actions">
                {failure.log && onShowLog && <Button onClick={onShowLog}>Show log</Button>}
                {onQuit && <Button intent="default" onClick={onQuit} autoFocus>Quit</Button>}
              </div>
            </div>
          ) : (
            <footer className="splash-footer">
              <Loading label="Starting Mail" slow="Mail is opening your mailbox. A large one takes a few seconds." size="small" className="splash-loading" />
              <span className="splash-version">Version {version}</span>
              <span className="splash-progress" aria-hidden="true" />
            </footer>
          )}
        </main>
      </div>
    </DeskShell>
  )
}

/** Less motion asked for: no fade out (and the progress line breathes in place, in mail.css). */
const reducedMotion = () => typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches

function SplashPage({ native }: { native: Native | undefined }) {
  const [leaving, setLeaving] = useState(false)
  useEffect(() => {
    // main.cjs, on Linux, once Mail's window has shown: the splash fades out, then the app closes the window.
    const leave = () => {
      if (reducedMotion()) return Promise.resolve()
      setLeaving(true)
      return new Promise<void>(resolve => setTimeout(resolve, FADE_MS))
    }
    ;(globalThis as { mailSplashLeave?: () => Promise<void> }).mailSplashLeave = leave
  }, [])
  const quit = isHostWindow(native?.window) ? native.window : null
  return (
    <Splash
      failure={startFailure(location.search)}
      version={__MAIL_VERSION__}
      edge={splashEdge(location.search)}
      leaving={leaving}
      {...(native?.showLog ? { onShowLog: () => native.showLog?.() } : {})}
      // Closing the splash quits Mail (main.cjs), on a Mac too.
      {...(quit ? { onQuit: () => quit.close() } : {})}
    />
  )
}

const container = typeof document === 'undefined' ? null : document.getElementById('root')
if (container) {
  const native = (globalThis as { mailNative?: Native }).mailNative
  createRoot(container).render(
    <StrictMode>
      <SplashPage native={native} />
    </StrictMode>,
  )
}
