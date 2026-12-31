import { useSyncExternalStore } from 'react'
import type { Attachment, Thread } from './data'

/*
 * A message's files beyond the mail: which picture stands for each (a thumbnail, the file itself, or its kind's icon),
 * Settings › Reading › Download attachments as the service keeps it, and what Quick Look shows and steps through.
 */

/** Which files the service fetches before they are opened (the service's `downloadAttachments`). */
export type DownloadChoice = 'all' | 'recent' | 'opened'

export const DOWNLOAD_CHOICES: readonly { readonly value: DownloadChoice; readonly label: string; readonly description: string }[] = [
  { value: 'all', label: 'All', description: 'Every file in your mail is kept on this computer, ready to open offline. Uses the most space.' },
  { value: 'recent', label: 'Recent', description: 'Files from the last 3 months are kept ahead. Older ones are fetched when you open them.' },
  { value: 'opened', label: 'Only when opened', description: 'Each file is fetched the first time you open it. Uses the least space.' },
]

export const isDownloadChoice = (v: unknown): v is DownloadChoice => v === 'all' || v === 'recent' || v === 'opened'

let choice: DownloadChoice = 'recent'
const listeners = new Set<() => void>()

export const downloadChoice = (): DownloadChoice => choice

/** The choice as the service last said it: told as it is changed (app.tsx), and once at start. */
export function setDownloadChoice(next: DownloadChoice): void {
  if (next === choice) return
  choice = next
  for (const l of listeners) l()
}

export function useDownloadChoice(): DownloadChoice {
  return useSyncExternalStore(
    l => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    downloadChoice,
    () => 'recent' as const,
  )
}

/** Asks the service for its choice once, at start (real mail only). */
export async function loadDownloadChoice(fetcher: typeof fetch = fetch): Promise<void> {
  try {
    const res = await fetcher('/api/preferences')
    if (!res.ok) return
    const prefs = (await res.json()) as { downloadAttachments?: unknown }
    if (isDownloadChoice(prefs.downloadAttachments)) setDownloadChoice(prefs.downloadAttachments)
  } catch {
    // No service yet: the default stands until Settings is opened.
  }
}

/**
 * The picture that stands for a file in the list, Media and a message's files: its thumbnail when the service has one
 * (pictures, and a PDF's first page); for a picture without one, a thumbnail made as it is asked for ([madeThumbUrl]),
 * unless it isn't on this computer and the files are fetched only when opened (showing it would fetch it); otherwise
 * none, and the file's kind is drawn instead.
 */
export function pictureUrl(f: Attachment, download: DownloadChoice = choice): string | null {
  if (f.thumbUrl) return f.thumbUrl
  if (!f.url || f.kind !== 'photo') return null
  return f.local === false && download === 'opened' ? null : madeThumbUrl(f.url)
}

/**
 * Where the service makes the thumbnail of the picture at [url], downloading the file first if it has to: small, and
 * behind whatever else it is asked for, never the whole picture (#658). A picture that isn't the service's own mail (one
 * to send, which is here already) is itself.
 */
const madeThumbUrl = (url: string) => url.replace(/^(\/api\/attachments\/[^/]+)\/content$/, '$1/thumb?make=1')

// ---- Quick Look -------------------------------------------------------------------------------------------------

/** How Quick Look shows a file: the picture, a PDF's pages, its text, or only what it is. */
export type PreviewKind = 'picture' | 'pdf' | 'text' | 'none'

export function previewKind(f: Attachment): PreviewKind {
  if (f.kind === 'photo' && (f.scene || f.url)) return 'picture'
  if (!f.url) return 'none'
  // The service draws a PDF's pages; one attached in the made-up mail is only in the page's memory.
  if (f.kind === 'pdf' && f.url.startsWith('blob:')) return 'none'
  if (f.kind === 'pdf') return 'pdf'
  // Shown as text, never as a page: the service never calls text/html text.
  if (f.kind === 'text') return 'text'
  return 'none'
}

/** How long Quick Look waits before each new asking for what the service was too busy to draw (503): then no more. */
export const BUSY_WAITS_MS: readonly number[] = [1000, 2000, 4000]

const sleep = (ms: number) => new Promise<void>(done => setTimeout(done, ms))

/**
 * Asks for [url] again after each wait in [BUSY_WAITS_MS], while the service answers 503 (its drawing slots are held
 * by other files) and [live] (it is still shown). Gives the first answer that isn't busy, or null when there was none.
 */
export async function whenFree(url: string, fetcher: typeof fetch = fetch, wait: (ms: number) => Promise<void> = sleep, live: () => boolean = () => true): Promise<Response | null> {
  for (const ms of BUSY_WAITS_MS) {
    await wait(ms)
    if (!live()) return null
    const res = await fetcher(url)
    if (res.status !== 503) return res
  }
  return null
}

/** The most text Quick Look shows; the rest is for another app. */
export const TEXT_LIMIT = 512 * 1024

/**
 * The files Quick Look steps through, by a file's id: its message's, as it was opened from. Kept here rather than in
 * the window's route, which holds only the file's id; a window reopened after a reload finds them in the threads.
 */
const groups = new Map<string, readonly Attachment[]>()

/** Quick Look will show [files], starting at [id]; gives the route its window opens on. */
export function lookAt(files: readonly Attachment[], id: string): string {
  for (const f of files) groups.set(f.id, files)
  return id
}

/** The files [id] is shown among: those it was opened with, else its message's in [threads], else it alone if known. */
export function filesWith(id: string, threads: readonly Thread[]): readonly Attachment[] {
  const kept = groups.get(id)
  if (kept) return kept
  for (const t of threads) for (const m of t.messages) if (m.attachments?.some(a => a.id === id)) return m.attachments
  // One only in its message's text, put on a forward (#149).
  for (const t of threads) for (const m of t.messages) if (m.pictures?.some(a => a.id === id)) return m.pictures
  return []
}

/** The file [by] steps from [id] among [files] (-1 back, 1 on), held at the ends; null when [id] isn't there. */
export function step(files: readonly Attachment[], id: string, by: -1 | 1): Attachment | null {
  const at = files.findIndex(f => f.id === id)
  if (at < 0) return null
  return files[Math.max(0, Math.min(files.length - 1, at + by))]!
}

/** "2 of 5", or nothing for a file alone. */
export function position(files: readonly Attachment[], id: string): string {
  const at = files.findIndex(f => f.id === id)
  return files.length > 1 && at >= 0 ? `${at + 1} of ${files.length}` : ''
}

/** What Quick Look does with a key: steps with the arrows, closes with Escape or Space (as Space opened it). */
export function quickLookKey(key: string): 'back' | 'on' | 'close' | null {
  if (key === 'ArrowLeft' || key === 'ArrowUp') return 'back'
  if (key === 'ArrowRight' || key === 'ArrowDown') return 'on'
  if (key === 'Escape' || key === ' ') return 'close'
  return null
}

/** Saves a real file under its own name: the browser's download, which asks where in the desktop app. */
export function saveFile(f: Attachment): void {
  if (!f.url) return
  const a = document.createElement('a')
  a.href = f.url
  a.download = f.name
  a.rel = 'noopener'
  document.body.append(a)
  a.click()
  a.remove()
}

interface NativeFiles {
  keptFiles?: () => Promise<readonly string[]>
  onFilesKept?: (listener: () => void) => () => void
  openFile?: (id: string, name: string) => Promise<{ ok?: boolean; error?: string } | null>
}

/** Whether Open hands the file to the system's app for it (the desktop app), rather than downloading it. */
export const opensNatively = (): boolean => typeof (globalThis as { mailNative?: NativeFiles }).mailNative?.openFile === 'function'

/**
 * Opens a real file in the system's app for its kind (the desktop app), or in a browser tab downloads it. Gives an
 * error in words, or null.
 */
export async function openWithSystem(f: Attachment): Promise<string | null> {
  if (!f.url) return null
  const native = (globalThis as { mailNative?: NativeFiles }).mailNative
  if (!native?.openFile) {
    saveFile(f)
    return null
  }
  const done = await native.openFile(f.id, f.name).catch(() => null)
  if (!done) return 'Mail couldn’t open the file. Save it, then open it from your files.'
  return done.error ?? null
}

/** What is said of [names], opened files that were changed although read-only, or that an older Mail left and nothing can tell of, and kept (open-file.cjs); null for none. */
export function keptFilesWords(names: readonly string[]): string | null {
  if (!names.length) return null
  if (names.length === 1) return `“${names[0]}”, opened from Mail, may have been changed since, so Mail kept it in your Downloads folder.`
  return `${names.length} files opened from Mail may have been changed since, so Mail kept them in your Downloads folder.`
}

/** Says it, once. The app gives the names to the first page that asks. */
export async function sayKeptFiles(say: (words: string) => void): Promise<void> {
  const names = await (globalThis as { mailNative?: NativeFiles }).mailNative?.keptFiles?.().catch(() => [])
  const words = keptFilesWords(names ?? [])
  if (words) say(words)
}

/** Says it as Mail starts, and as an account is signed out of, which keeps them too. Gives what stops it. */
export function watchKeptFiles(say: (words: string) => void): () => void {
  void sayKeptFiles(say)
  return (globalThis as { mailNative?: NativeFiles }).mailNative?.onFilesKept?.(() => void sayKeptFiles(say)) ?? (() => {})
}
