import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import type { Root } from 'react-dom/client'
import '@liberation-data/desk/desk.css'
import '@liberation-data/desk/css/editor.css'
import './mail.css'
import { App, restoreDrafts } from './app'
import { connectEvents, loadFromService, SOURCE } from './source'
import { replaceThreads } from './store'
import { loadDownloadChoice } from './attachments'
import { watchSlowWindow } from './slowWindow'

// Hot reload re-runs this module: reuse the root rather than make a second one on the same container.
const container = document.getElementById('root') as (HTMLElement & { reactRoot?: Root }) | null
// Real mail from the Mail service when asked for (VITE_MAIL_SOURCE=service); the list fills in once it answers, and
// changes come in live from then on.
// Hot reload re-runs this module: the stream it opened before is closed first.
const live = globalThis as { mailEvents?: () => void; mailSlowWindow?: () => void; mailNative?: { slowWindow?: Parameters<typeof watchSlowWindow>[0] } }
// How slow the window is to answer, for the app's log.
live.mailSlowWindow?.()
live.mailSlowWindow = watchSlowWindow(live.mailNative?.slowWindow)
// Never the made-up mailbox in service mode: it would pass for real mail. The lists stay empty until the service
// answers, and it is asked again every few seconds (it may still be starting, or have no account synced yet).
if (SOURCE === 'service') {
  live.mailEvents?.()
  replaceThreads([])
  const attempt = () =>
    void loadFromService().then(ok => {
      if (ok) {
        live.mailEvents = connectEvents()
        // Which files the service keeps ahead: a picture not kept isn't fetched just to be shown when it's "only when opened".
        void loadDownloadChoice()
        // The messages being written when Mail last stopped, in their Compose windows again.
        void restoreDrafts()
      }
      else live.mailEvents = (t => () => window.clearTimeout(t))(window.setTimeout(attempt, 5000))
    })
  attempt()
}

if (container) {
  container.reactRoot ??= createRoot(container)
  container.reactRoot.render(
    <StrictMode>
      <App />
    </StrictMode>,
  )
}
