import type { ReactNode } from 'react'
import { NOW, person } from './data'
import type { Attachment, Message } from './data'
import { Picture } from './art'
import { Icon } from './icons'

/** Commands the menus and keys send; the window in front answers them. */
export const Commands = {
  compose: 'mail.compose',
  reply: 'mail.reply',
  replyAll: 'mail.replyAll',
  forward: 'mail.forward',
  trash: 'mail.trash',
  archive: 'mail.archive',
  flag: 'mail.flag',
  toggleRead: 'mail.toggleRead',
  unreadOnly: 'mail.unreadOnly',
  expandAll: 'mail.expandAll',
  collapseAll: 'mail.collapseAll',
  findInMail: 'mail.find',
  undo: 'mail.undo',
  next: 'mail.next',
  previous: 'mail.previous',
  showMedia: 'mail.showMedia',
} as const

/** The bus topic for "show this thread in the mail window", from a person's page. Only the first Mail window answers. */
export const SHOW_THREAD = 'mail.show'

/*
 * A thread asked for while no Mail window is open: the window that opens next takes it. The bus only
 * reaches windows already there, so asking opens Mail and leaves the thread here as well as publishing.
 */
let pending: string | null = null
export const askForThread = (id: string) => (pending = id)
export const peekPendingThread = () => pending
export const takePendingThread = () => {
  const id = pending
  pending = null
  return id
}

/** The models the prototype names wherever AI acts; the real app reads them from Fornax4j. */
export const MODELS = {
  understand: 'Qwen3 4B',
  embed: 'Qwen3-Embedding 0.6B',
  vision: 'Qwen3-VL 4B',
  summary: 'Qwen3 4B',
  draft: 'Qwen3 4B',
} as const

/**
 * Up to two initials for an avatar: the first character of each word that starts with a capital letter (any script)
 * or a digit ("Rose Mary" RM, "2Apply" 2, "Émile Zola" ÉZ); with none, the first letter or digit of the name, made
 * upper case ("hello" H, "王芳" 王).
 */
export function initialsOf(name: string): string {
  const words = name.split(/\s+/).map(w => w.replace(/^[^\p{L}\p{N}]+/u, '')).filter(Boolean)
  const marked = words.filter(w => /^[\p{Lu}\p{Lt}\p{N}]/u.test(w))
  const firsts = (marked.length ? marked : words.slice(0, 1)).slice(0, 2).map(w => Array.from(w)[0]!.toUpperCase())
  return firsts.join('')
}

/** A person's initials on their colour. `name`: the name this message gives them, when it isn't their usual one. */
export function Avatar({ id, size = 32, name }: { readonly id: string; readonly size?: number; readonly name?: string }) {
  const p = person(id)
  const initials = initialsOf(name ?? p.name)
  return (
    <span className="avatar" aria-hidden="true" style={{ width: size, height: size, fontSize: size * 0.4, ['--hue' as string]: p.hue }}>
      {initials}
    </span>
  )
}

/** "7:12 pm" today, "Yesterday", a weekday this week, else "3 Dec". */
export function when(iso: string): string {
  const d = new Date(iso)
  const days = Math.floor((startOfDay(NOW) - startOfDay(d)) / 86_400_000)
  if (days <= 0) return d.toLocaleTimeString('en-AU', { hour: 'numeric', minute: '2-digit' })
  if (days === 1) return 'Yesterday'
  if (days < 7) return d.toLocaleDateString('en-AU', { weekday: 'long' })
  return d.toLocaleDateString('en-AU', { day: 'numeric', month: 'short' })
}

export const fullDate = (iso: string) =>
  new Date(iso).toLocaleString('en-AU', { weekday: 'short', day: 'numeric', month: 'short', year: 'numeric', hour: 'numeric', minute: '2-digit' })

const startOfDay = (d: Date) => new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime()

/** A message's first words for a list, greeting dropped. */
export const snippet = (m: Message) => m.body.replace(/\s+/g, ' ').replace(/^(Hi|Hey|Morning)[^,]*,\s*/i, '').slice(0, 140)

/** Says which model did something, every time it shows: "Qwen3 4B, on this computer". */
export function ModelNote({ model, what, children }: { readonly model: string; readonly what: string; readonly children?: ReactNode }) {
  return (
    <span className="model-note">
      <Icon name="sparkle" size={12} />
      {what} by {model}, on this computer{children}
    </span>
  )
}

/** Whether the keyboard is in a text field: Undo there is the field's own, not the mail's. */
export const isEditing = () => {
  const a = document.activeElement
  return a instanceof Element && a.closest('input, textarea, select, [contenteditable]:not([contenteditable="false"])') !== null
}

/** The kind of a file as a short label: PDF, DOCX, ZIP. */
const extension = (f: Attachment) => (f.kind === 'pdf' ? 'PDF' : (/\.([a-z0-9]{1,5})$/i.exec(f.name)?.[1] ?? 'File').toUpperCase())

/**
 * A file as a picture: the drawn scene of a made-up one, the real picture for real mail (loaded lazily: an older
 * one is fetched from Gmail when it first shows), or the file's kind for anything else.
 */
export function FileThumb({ file, className, large }: { readonly file: Attachment; readonly className: string; readonly large?: boolean }) {
  if (file.scene) return <Picture scene={file.scene} className={className} label={large ? file.caption : undefined} />
  if (file.url && file.kind === 'photo') return <img src={file.url} className={`${className} photo`} alt={large ? file.name : ''} loading="lazy" decoding="async" />
  return (
    <span className="file-doc">
      <Icon name="doc" size={28} />
      <span>{extension(file)}</span>
    </span>
  )
}

/** A real file that isn't a picture opens outside the mail: the browser's viewer for a PDF, a download otherwise. */
export const openFile = (f: Attachment) => {
  if (f.url) window.open(f.url, '_blank', 'noopener,noreferrer')
}
