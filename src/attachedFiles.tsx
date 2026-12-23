/*
 * The files on a message being written, as Compose shows them: the list under the subject, the total against the
 * account's limit, what Send waits for, and the sign while files are dragged over the window.
 */
import { useEffect, useId, useRef, useState } from 'react'
import type { RefObject } from 'react'
import { Button, Spinner, useDesk } from '@liberation-data/desk/react'
import type { Attachment } from './data'
import { Icon } from './icons'
import { pictureUrl, useDownloadChoice } from './attachments'
import { openQuickLook } from './quickLook'
import { carriesFiles, carriesReceived } from './sendFiles'
import type { Row } from './sendFiles'
import { extension, FileThumb, graphemes } from './ui'

/** The file as it is shown: a forwarded one as it was received, whose thumbnail and pages the service has drawn. */
const shown = (row: Row): Attachment | undefined => row.received ?? row.file

/** A name on one line, cut in its middle when it is too long, so its ending always shows. */
function FileName({ name }: { readonly name: string }) {
  const all = graphemes(name)
  const end = all.length > 12 ? all.length - 8 : all.length
  return (
    <span className="attached-name" title={name} dir="auto">
      <span>{all.slice(0, end).join('')}</span>
      {end < all.length && <span>{all.slice(end).join('')}</span>}
    </span>
  )
}

function Thumb({ file }: { readonly file: Attachment | undefined }) {
  const download = useDownloadChoice()
  // One the service couldn't draw (a locked PDF, say): its kind is shown, not a broken picture.
  const [failed, setFailed] = useState<string | null>(null)
  const picture = file && pictureUrl(file, download)
  return file && (file.scene || (picture && picture !== failed)) ? (
    <FileThumb file={file} className="attached-thumb" onError={() => setFailed(picture ?? null)} />
  ) : (
    <span className="attached-thumb attached-doc">
      <Icon name="doc" size={20} />
    </span>
  )
}

/** Gives the keyboard to the file [key] in [list], on its Remove. */
export const focusFile = (list: HTMLElement | null | undefined, key: string | undefined): boolean => {
  const button = key && list?.querySelector<HTMLElement>(`[data-file="${CSS.escape(key)}"] .attached-remove`)
  if (button) button.focus()
  return Boolean(button)
}

export interface AttachedFilesProps {
  readonly rows: readonly Row[]
  readonly limit: { readonly over: boolean; readonly words: string } | null
  /** Why something a person gave wasn't attached, when it isn't in the list to say so itself. */
  readonly problem: string | null
  /** What files a forwarded message has couldn't be found out: looked for again, or left out. */
  readonly unknown: boolean
  readonly onLook: () => void
  readonly onLeaveOut: () => void
  /** Send was pressed, and waits for these. */
  readonly waiting: boolean
  readonly onWait: () => void
  readonly onRemove: (row: Row) => void
  readonly onAgain: (row: Row) => void
  /** Where the keyboard goes once the last file is removed. */
  readonly attach: RefObject<HTMLButtonElement | null>
}

export function AttachedFiles({ rows, limit, problem, unknown, onLook, onLeaveOut, waiting, onWait, onRemove, onAgain, attach }: AttachedFilesProps) {
  const desk = useDesk()
  const list = useRef<HTMLUListElement>(null)
  const id = useId()
  if (!rows.length && !problem && !unknown && !waiting) return null
  // Quick Look steps through those there is something to show of.
  const files = rows.flatMap(r => (r.state === 'gone' || r.state === 'failed' ? [] : (shown(r) ?? [])))
  const remove = (row: Row, at: number) => {
    // The keyboard goes on to the next file (else the one before, else Attach files…) rather than nowhere.
    if (!focusFile(list.current, (rows[at + 1] ?? rows[at - 1])?.key)) attach.current?.focus()
    onRemove(row)
  }
  return (
    <div className="attached">
      {rows.length > 0 && (
        <ul ref={list} className="attached-list" aria-label="Attachments">
          {rows.map((row, at) => {
            const file = shown(row)
            const bad = row.state === 'failed' || row.state === 'gone'
            const coming = row.state === 'coming'
            const about = (
              <>
                <Thumb file={bad ? undefined : file} />
                <span className="attached-text">
                  <FileName name={row.name} />
                  {coming ? (
                    <span className="attached-meta">
                      <Spinner size="small" showLabel label={row.received ? 'Fetching' : row.id ? 'Looking for it' : 'Attaching'} />
                    </span>
                  ) : bad ? (
                    <span className="attached-error">
                      <Icon name="warning" size={12} /> {row.error}
                    </span>
                  ) : (
                    <span id={`${id}${row.key}`} className="attached-meta">{[file && extension(file), row.file?.size].filter(Boolean).join(' · ')}</span>
                  )}
                </span>
              </>
            )
            const off = coming && !row.id ? 'Cancel' : 'Remove'
            return (
              <li key={row.key} data-file={row.key} data-state={row.state} className="attached-file">
                {file && !bad ? (
                  <button type="button" className="attached-open" aria-label={`Quick Look ${row.name}`} aria-describedby={coming ? undefined : `${id}${row.key}`} onClick={() => openQuickLook(desk, files, file.id)}>
                    {about}
                  </button>
                ) : (
                  <div className="attached-open">{about}</div>
                )}
                {row.state === 'failed' && row.again && (
                  <Button size="small" aria-label={`Try again: ${row.name}`} onClick={() => {
                    // This button goes: the keyboard stays on the file.
                    focusFile(list.current, row.key)
                    onAgain(row)
                  }}>
                    Try again
                  </Button>
                )}
                <Button
                  size="small"
                  intent="quiet"
                  className="attached-remove"
                  icon={<Icon name="close" size={14} />}
                  aria-label={`${off} ${row.name}`}
                  title={off}
                  onClick={() => remove(row, at)}
                />
              </li>
            )
          })}
        </ul>
      )}
      {problem && <p className="attached-note" role="status">{problem}</p>}
      {limit && (
        <p className="attached-note" data-over={limit.over || undefined} role="status">
          {limit.over && <Icon name="warning" size={14} />}
          {limit.words}
        </p>
      )}
      {unknown && (
        <div className="attached-waiting">
          <span role="status">Mail couldn’t find out what files are on the message you’re forwarding.</span>
          <Button size="small" onClick={onLook}>Try again</Button>
          <Button size="small" onClick={onLeaveOut}>Leave them out</Button>
        </div>
      )}
      {waiting && (
        <div className="attached-waiting">
          <Spinner size="small" showLabel label="Your message will be sent once its files are attached." />
          <Button size="small" onClick={onWait}>Don’t send yet</Button>
        </div>
      )}
    </div>
  )
}

/** Over the whole message while files are dragged on its window: what letting go does. */
export const DropSign = () => (
  <div className="attached-drop">
    <p>
      <Icon name="paperclip" size={20} />
      Drop to attach
    </p>
  </div>
)

/** How long without a word from the drag until the sign goes: a browser says it goes on at least every 350 ms. */
const DRAG_QUIET_MS = 600

/**
 * Takes files, and a received one's picture dragged from its message (#158), dropped anywhere on the window [inside] is in, its title bar too, before the editor sees them; gives
 * whether some are over it now.
 */
export function useFileDrop(inside: RefObject<HTMLElement | null>, onDrop: (data: DataTransfer) => void): boolean {
  const [over, setOver] = useState(false)
  const latest = useRef(onDrop)
  latest.current = onDrop
  useEffect(() => {
    const target = inside.current?.closest<HTMLElement>('.desk-window') ?? inside.current
    if (!target) return
    let quiet: ReturnType<typeof setTimeout> | undefined
    const show = (on: boolean) => {
      clearTimeout(quiet)
      setOver(on)
      // A drag called off outside the page says nothing here.
      if (on) quiet = setTimeout(() => setOver(false), DRAG_QUIET_MS)
    }
    const takes = (data: DataTransfer | null) => carriesFiles(data) || carriesReceived(data)
    const drag = (e: DragEvent) => {
      if (!takes(e.dataTransfer)) return
      e.preventDefault()
      e.stopPropagation()
      e.dataTransfer!.dropEffect = 'copy'
      show(true)
    }
    const leave = (e: DragEvent) => {
      if (!(e.relatedTarget instanceof Node && target.contains(e.relatedTarget))) show(false)
    }
    const drop = (e: DragEvent) => {
      show(false)
      if (!takes(e.dataTransfer)) return
      e.preventDefault()
      e.stopPropagation()
      latest.current(e.dataTransfer!)
    }
    const on = { capture: true }
    target.addEventListener('dragenter', drag, on)
    target.addEventListener('dragover', drag, on)
    target.addEventListener('dragleave', leave, on)
    target.addEventListener('drop', drop, on)
    return () => {
      clearTimeout(quiet)
      target.removeEventListener('dragenter', drag, on)
      target.removeEventListener('dragover', drag, on)
      target.removeEventListener('dragleave', leave, on)
      target.removeEventListener('drop', drop, on)
    }
  }, [inside])
  return over
}
