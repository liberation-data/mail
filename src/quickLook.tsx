import { useEffect, useRef, useState } from 'react'
import type { Desk } from '@liberation-data/desk'
import { Button, Loading, Toolbar, useDesk, useToast, useWindowId, useWindowRoute } from '@liberation-data/desk/react'
import type { Attachment } from './data'
import { Icon } from './icons'
import { filesWith, lookAt, opensNatively, openWithSystem, position, previewKind, quickLookKey, saveFile, step, TEXT_LIMIT, watchKeptFiles, whenFree } from './attachments'
import { pagesUrl } from './source'
import { allThreads, useThreads } from './store'
import { FileThumb } from './ui'

/*
 * Quick Look: a file shown whole in a window of its own, beside the mail rather than over it (a preview is one thing
 * to look at, so a window, not a sheet that would block the reader). One Quick Look window: opening another file
 * shows it there. Pictures fit the window; a PDF's first pages come drawn by the service; plain text is shown as
 * text. Save… downloads it under its name; Open hands a read-only copy to the system's app for its kind (the desktop app). The
 * arrow keys step through the message's files; Escape, or Space as on a Mac, closes it.
 */

export const QUICK_LOOK = 'preview'

/** Shows [id] in Quick Look, stepping through [files] (its message's). */
export function openQuickLook(desk: Pick<Desk, 'open' | 'setRoute'>, files: readonly Attachment[], id: string): void {
  const route = lookAt(files, id)
  desk.open(QUICK_LOOK, { route })
  desk.setRoute(QUICK_LOOK, route)
}

/** Tells, as Mail starts and as an account is signed out of, which files opened from it were changed although read-only, and kept (#819). Stays until it is read, beside one said before: it is said once. */
export function KeptFiles() {
  const toast = useToast()
  useEffect(() => watchKeptFiles(message => toast.show({ message, duration: 0 })), [toast])
  return null
}

/** The window's title: the file's own name, as a window showing one document takes (HIG). */
export const quickLookTitle = (route: string): string =>
  filesWith(route, allThreads()).find(f => f.id === route)?.name ?? 'Quick Look'

export function QuickLook() {
  const [route, setRoute] = useWindowRoute()
  const threads = useThreads()
  const desk = useDesk()
  const windowId = useWindowId()
  const files = filesWith(route, threads)
  const file = files.find(f => f.id === route) ?? null
  const root = useRef<HTMLDivElement>(null)
  const [error, setError] = useState<string | null>(null)

  // The keyboard is here as soon as it opens, and after each step, so the arrows and Escape answer at once.
  useEffect(() => {
    root.current?.focus({ preventScroll: true })
    setError(null)
  }, [route])

  const go = (by: -1 | 1) => {
    const next = file && step(files, file.id, by)
    if (next && next.id !== file?.id) setRoute(lookAt(files, next.id))
  }
  const close = () => windowId && desk.close(windowId)
  const at = file ? position(files, file.id) : ''
  const first = file ? files[0]?.id === file.id : true
  const last = file ? files.at(-1)?.id === file.id : true

  return (
    <div
      ref={root}
      className="quicklook"
      tabIndex={-1}
      aria-label={file ? `Quick Look: ${file.name}` : 'Quick Look'}
      onKeyDown={e => {
        // Not while a button has the keyboard and Space would press it.
        if (e.key === ' ' && e.target !== e.currentTarget) return
        const act = quickLookKey(e.key)
        if (!act) return
        e.preventDefault()
        if (act === 'close') close()
        else go(act === 'back' ? -1 : 1)
      }}
    >
      <Toolbar
        label="Quick Look"
        trailing={
          file?.url ? (
            <>
              <Button size="small" onClick={() => saveFile(file)}>Save…</Button>
              <Button size="small" onClick={() => void openWithSystem(file).then(setError)} title={opensNatively() ? 'Open a read-only copy in the app your computer uses for this kind of file. To edit the file, save it first.' : 'Download it to open'}>
                Open
              </Button>
            </>
          ) : undefined
        }
      >
        {files.length > 1 && (
          <>
            <Button intent="quiet" size="small" aria-label="Previous file" disabled={first} onClick={() => go(-1)}>
              ‹
            </Button>
            <Button intent="quiet" size="small" aria-label="Next file" disabled={last} onClick={() => go(1)}>
              ›
            </Button>
            <span className="quicklook-position desk-text-small desk-text-muted" aria-live="polite">{at}</span>
          </>
        )}
      </Toolbar>
      {error && <p className="quicklook-error" role="alert">{error}</p>}
      <div className="quicklook-body">{file ? <Preview key={file.id} file={file} /> : <Missing />}</div>
    </div>
  )
}

function Missing() {
  return (
    <div className="quicklook-none">
      <Icon name="doc" size={48} />
      <p>This file isn’t in the mail shown. Open its message, then choose the file again.</p>
    </div>
  )
}

function Preview({ file }: { readonly file: Attachment }) {
  switch (previewKind(file)) {
    case 'picture':
      return <FileThumb file={file} className="quicklook-picture" large />
    case 'pdf':
      return <PdfPages file={file} />
    case 'text':
      return <TextFile file={file} />
    default:
      return (
        <div className="quicklook-none">
          <FileThumb file={file} className="quicklook-doc" />
          <p>
            <strong>{file.name}</strong>
            {file.size && <span className="desk-text-muted"> · {file.size}</span>}
          </p>
          <p className="desk-text-small desk-text-muted">
            {file.url ? (file.kind === 'pdf' ? 'A PDF attached in the made-up mail can’t be shown here. Open it in another app, or save it.' : 'No preview for this kind of file. Open it in another app, or save it.') : 'A file in the made-up mail: there is nothing to open.'}
          </p>
        </div>
      )
  }
}

/** A PDF's first pages, each drawn by the service, loaded as they scroll into view. */
function PdfPages({ file }: { readonly file: Attachment }) {
  const [pages, setPages] = useState<{ count: number; of: number } | string | null>(null)
  useEffect(() => {
    let live = true
    const url = pagesUrl(file.id)
    fetch(url)
      .then(res => (res.status === 503 ? whenFree(url, fetch, undefined, () => live) : res))
      .then(async res => {
        if (!live) return
        if (!res) return setPages('Mail is busy drawing other files. Open the PDF in another app, or look again in a moment.')
        const body = (await res.json().catch(() => null)) as { count?: number; of?: number; error?: string } | null
        if (!live) return
        if (res.ok && typeof body?.count === 'number') setPages({ count: body.count, of: body.of ?? body.count })
        else setPages(body?.error ?? 'Mail couldn’t show this PDF. Open it in another app.')
      })
      .catch(() => live && setPages('Mail couldn’t reach its service to show this PDF.'))
    return () => {
      live = false
    }
  }, [file.id])
  if (pages === null) return <Loading label="Drawing the pages" />
  if (typeof pages === 'string') return <p className="quicklook-none">{pages}</p>
  return (
    <div className="quicklook-pages">
      {Array.from({ length: pages.count }, (_, n) => (
        <PdfPage key={n} id={file.id} n={n} of={pages.of} />
      ))}
      {pages.of > pages.count && (
        <p className="desk-text-small desk-text-muted">The first {pages.count} of {pages.of} pages. Open shows them all.</p>
      )}
    </div>
  )
}

/**
 * One page, drawn by the service as it comes into view. One the service was too busy to draw is asked for again a few
 * times ([whenFree]); one that still can't be had says so in its place, rather than showing a broken picture.
 */
function PdfPage({ id, n, of }: { readonly id: string; readonly n: number; readonly of: number }) {
  const [src, setSrc] = useState(() => pagesUrl(id, n))
  const [failed, setFailed] = useState(false)
  const asked = useRef(false)
  const live = useRef(true)
  useEffect(() => {
    live.current = true
    return () => {
      live.current = false
    }
  }, [])
  // A page fetched again is shown from memory, given back when it goes.
  useEffect(() => () => (src.startsWith('blob:') ? URL.revokeObjectURL(src) : undefined), [src])
  const retry = () => {
    if (asked.current) return setFailed(true)
    asked.current = true
    void whenFree(pagesUrl(id, n), fetch, undefined, () => live.current)
      .then(async res => (res?.ok ? res.blob() : null))
      .catch(() => null)
      .then(blob => {
        if (!live.current) return
        if (blob) setSrc(URL.createObjectURL(blob))
        else setFailed(true)
      })
  }
  if (failed) {
    return (
      <div className="quicklook-page-none" role="img" aria-label={`Page ${n + 1} of ${of}`}>
        <p className="desk-text-small desk-text-muted">Mail couldn’t show this page. Open the PDF to see it.</p>
      </div>
    )
  }
  return <img src={src} alt={`Page ${n + 1} of ${of}`} loading={n < 2 ? 'eager' : 'lazy'} decoding="async" onError={retry} />
}

/** Plain text, as text: never drawn as a page, so nothing in it runs. The first [TEXT_LIMIT] bytes. */
function TextFile({ file }: { readonly file: Attachment }) {
  const [text, setText] = useState<{ text: string; cut: boolean } | null>(null)
  const [error, setError] = useState<string | null>(null)
  useEffect(() => {
    let live = true
    fetch(file.url!)
      .then(async res => {
        if (!res.ok) throw new Error(String(res.status))
        const bytes = new Uint8Array(await res.arrayBuffer())
        if (live) setText({ text: new TextDecoder().decode(bytes.subarray(0, TEXT_LIMIT)), cut: bytes.length > TEXT_LIMIT })
      })
      .catch(() => live && setError('Mail couldn’t fetch this file. Try again when you’re online.'))
    return () => {
      live = false
    }
  }, [file.url])
  if (error) return <p className="quicklook-none">{error}</p>
  if (!text) return <Loading label="Fetching the file" />
  return (
    <div className="quicklook-text">
      <pre>{text.text}</pre>
      {text.cut && <p className="desk-text-small desk-text-muted">The start of the file. Open shows it all.</p>}
    </div>
  )
}
