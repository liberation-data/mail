/*
 * The files on a message being written (#137, #94): each Compose window's list, by its draft's id. A file attached is
 * copied at once, to the service (POST /api/outgoing) or, for the made-up mail, in memory: what happens to the original
 * after that changes nothing. The service names it by an id of its own, which the draft and the send name it by.
 *
 * The list belongs to the app, not to its window, so a file on its way when the window closes still arrives: on its own
 * draft, never another's. Everything listed is in the draft, whatever became of it (`ids`): a file kept, by the service's
 * id; one of a forwarded message, or a draft made elsewhere (#157), not fetched yet, as `received:<its id>`, fetched when the draft is next opened; one whose
 * upload hasn't ended, or failed, as `unfinished:<its name>`, which a draft opened after a restart says wasn't attached;
 * and `forwarded:`, while it isn't known yet what files a forwarded message has.
 * So none goes from a draft without a word. Only files kept go on a send: Send waits for the rest, or says why not.
 */
import type { Attachment } from './data'
import { drafts as appDrafts, RECEIVED } from './drafts'
import type { Drafts } from './drafts'
import { filesWith } from './attachments'
import { size, SOURCE } from './source'
import { allThreads } from './store'

/** A file kept to send: its id, its size in bytes, and the file as the app shows any. */
export interface Kept {
  readonly id: string
  readonly bytes: number
  readonly file: Attachment
}

/** Why a file isn't attached, in words to show. [again]: trying again may help. */
export class NotAttached extends Error {
  constructor(message: string, readonly again: boolean) {
    super(message)
  }
}

/** Where files to send are kept: the service, or (the made-up mail, and tests) memory. All but `limit` reject with [NotAttached]. */
export interface FileBackend {
  keep(file: File, name: string, signal: AbortSignal): Promise<Kept>
  /** One made of a received file, fetched first if it isn't on this computer. */
  keepReceived(file: Attachment, signal: AbortSignal): Promise<Kept>
  read(ids: readonly string[]): Promise<{ readonly files: readonly Kept[]; readonly missing: readonly string[] }>
  /** The most an account's files may be together, in bytes; null when it isn't known. Never rejects. */
  limit(account: string | null): Promise<number | null>
}

/** How Quick Look and the desktop app's Open name a file to send: never taken for a received file's id. */
const OUTGOING = 'outgoing:'
export const isOutgoing = (id: string): boolean => id.startsWith(OUTGOING)

interface KeptJson {
  readonly id: string
  readonly name: string
  readonly type: string
  readonly size: number
  readonly kind: string
}

const keptOf = ({ id, name, type, size: bytes, kind }: KeptJson): Kept => ({
  id,
  bytes,
  file: {
    id: OUTGOING + id,
    name,
    kind: kind === 'photo' || kind === 'pdf' || kind === 'text' ? kind : 'file',
    size: size(bytes),
    url: `/api/outgoing/${encodeURIComponent(id)}/content`,
    // A picture is shown itself: it is on this computer.
    ...(kind === 'pdf' ? { thumbUrl: `/api/outgoing/${encodeURIComponent(id)}/thumb` } : {}),
    local: true,
    mimeType: type,
    tags: [],
  },
})

/** The Mail service's files to send. */
export function serviceFiles(fetcher: typeof fetch = fetch): FileBackend {
  const refusal = async (res: Response) => {
    const said = (await res.json().catch(() => null)) as { error?: string } | null
    // Too big, gone, or not a file it can keep: the same the next time.
    return new NotAttached(said?.error ?? `The Mail service said no (HTTP ${res.status}).`, ![400, 403, 404, 413].includes(res.status))
  }
  const post = async (url: string, init: RequestInit): Promise<Kept> => {
    const res = await fetcher(url, { method: 'POST', ...init })
    if (!res.ok) throw await refusal(res)
    return keptOf((await res.json()) as KeptJson)
  }
  const away = (e: unknown) => (e instanceof NotAttached ? e : new NotAttached('Mail couldn’t reach its service to attach this file.', true))
  return {
    async keep(file, name, signal) {
      try {
        return await post(`/api/outgoing?name=${encodeURIComponent(name)}`, { headers: { 'Content-Type': 'application/octet-stream' }, body: file, signal })
      } catch (e) {
        // A file moved, changed or deleted since it was chosen can't be read, and a folder never can.
        // The desktop app's handler answers for such a file as for a service away (502).
        const readable = (e instanceof NotAttached && !e.again) || (await file.slice(0, 1).arrayBuffer().then(() => true, () => false))
        throw readable ? away(e) : new NotAttached('Mail can’t read this file. It may have been moved or changed. Remove it and attach it again.', false)
      }
    },
    keepReceived: (file, signal) => post(`/api/outgoing?attachment=${encodeURIComponent(file.id)}`, { signal }).catch(e => Promise.reject(away(e))),
    async read(ids) {
      try {
        const res = await fetcher(`/api/outgoing?ids=${ids.map(encodeURIComponent).join(',')}`)
        if (!res.ok) throw await refusal(res)
        const { files, missing } = (await res.json()) as { files: KeptJson[]; missing: string[] }
        return { files: files.map(keptOf), missing }
      } catch {
        throw new NotAttached('Mail couldn’t reach its service to look for this file.', true)
      }
    },
    async limit(account) {
      if (!account) return null
      try {
        const res = await fetcher(`/api/outgoing/limit?account=${encodeURIComponent(account)}`)
        const { bytes } = (await res.json()) as { bytes?: number | null }
        return res.ok && typeof bytes === 'number' ? bytes : null
      } catch {
        return null
      }
    },
  }
}

/** The kinds the service gives (its FileKind), near enough for the made-up mail. */
const memoryKind = (type: string): Attachment['kind'] =>
  /^image\/(?:jpeg|png|gif|webp|bmp|avif)$/.test(type) ? 'photo' : type === 'application/pdf' ? 'pdf' : type === 'text/plain' ? 'text' : 'file'

/** "82 KB" back in bytes: made-up mail has no other size. */
const bytesOf = (shown: string): number => {
  const [, n = '0', unit = 'B'] = /([\d.]+)\s*(B|KB|MB)/.exec(shown) ?? []
  return Math.round(Number(n) * { B: 1, KB: 1024, MB: 1024 * 1024 }[unit as 'B' | 'KB' | 'MB'])
}

/** Files kept in memory only, gone with the page: the made-up mail's, whose one account is a Gmail one (25 MB). */
export function memoryFiles(): FileBackend {
  const kept = new Map<string, Kept>()
  const put = (bytes: number, file: Attachment): Kept => {
    const id = crypto.randomUUID()
    const k = { id, bytes, file: { ...file, id: OUTGOING + id } }
    kept.set(id, k)
    return k
  }
  return {
    keep: async (file, name) => put(file.size, { id: '', name, kind: memoryKind(file.type), size: size(file.size), url: URL.createObjectURL(file), local: true, mimeType: file.type, tags: [] }),
    keepReceived: async file => put(bytesOf(file.size), file),
    read: async ids => ({ files: ids.flatMap(id => kept.get(id) ?? []), missing: ids.filter(id => !kept.has(id)) }),
    limit: async () => 25 * 1024 * 1024,
  }
}

/**
 * Where a file in the list is: kept; on its way (an upload, or a forwarded message's file being fetched); not attached,
 * and why; or gone, one its draft named that the service has no more, or whose upload never ended.
 */
export type RowState = 'kept' | 'coming' | 'failed' | 'gone'

export interface Row {
  /** Its own in this list, whatever becomes of the file. */
  readonly key: string
  readonly name: string
  readonly state: RowState
  /** The service's id, once it has one. */
  readonly id?: string
  readonly bytes?: number
  /** The file as the app shows it: kept, or the forwarded message's. */
  readonly file?: Attachment
  /** The forwarded message's file this one is made of. */
  readonly received?: Attachment
  /** Why it isn't attached. */
  readonly error?: string
  /** Try again may help. */
  readonly again?: boolean
}

/** A name near enough as the service keeps it (OutgoingFiles.safeName): a received file's own may be written otherwise (é as two characters, say). */
const asKept = (name: string) => name.split(/[\\/]/).pop()!.normalize('NFC').replace(/\s+/g, ' ').replace(/[\p{Cc}\p{Cf}]/gu, '').trim()

/**
 * Those of a forwarded message's [files] not among [rows]. A draft opened again names its files, not what they were made
 * of: a row then stands for one file of its name, no more, as several may share one (a picture with none is image.png).
 */
export function notAmong(files: readonly Attachment[], rows: readonly Row[]): readonly Attachment[] {
  const made = new Set(rows.map(r => r.received?.id))
  const names = rows.filter(r => !files.some(f => f.id === r.received?.id)).map(r => asKept(r.name))
  return files.filter(f => {
    if (made.has(f.id)) return false
    const at = names.indexOf(asKept(f.name))
    if (at >= 0) names.splice(at, 1)
    return at < 0
  })
}

/** The most files the service takes on a message (its MAX_FILES). */
export const MOST_FILES = 100
/** Said when only [taken] of the [given] files fit on a message; null when all did. */
const notTaken = (given: number, taken: number): string | null =>
  taken < given ? `A message can have ${MOST_FILES} files at most. ${given - taken === 1 ? 'One wasn’t' : `${given - taken} weren’t`} attached.` : null
/** How many are copied at a time: the rest wait their turn. */
const AT_ONCE = 3

const UNFINISHED = 'unfinished:'
const FORWARDED = 'forwarded:'
const GONE = 'This file isn’t on this computer any more, so it can’t be sent. Remove it, and attach it again if you have it.'
const NOT_FINISHED = 'This file wasn’t attached before its draft was closed. Remove it and attach it again.'

const decoded = (s: string) => {
  try {
    return decodeURIComponent(s)
  } catch {
    return s
  }
}

/** Whether a draft names any file. */
export const hasFiles = (attachments: readonly string[]): boolean => attachments.some(a => a !== FORWARDED)

/** What happened to a list: the person changed it; a file arrived or failed; or one its draft named was looked for. */
export type Told = 'changed' | 'settled' | 'looked'

/** One message's files. */
export interface MessageFiles {
  readonly rows: readonly Row[]
  subscribe(listener: () => void): () => void
  /** Attaches files a person chose, in their order; gives why some weren't taken, if any. */
  add(files: readonly { readonly file: File; readonly name: string }[]): string | null
  /** Puts a forwarded message's files on it; gives why some weren't taken, if any. */
  addReceived(files: readonly Attachment[]): string | null
  /** Attaches a file of any message Mail has, by its id: a picture dragged from it (#158). Gives why it wasn't taken, if so. */
  addDragged(id: string): string | null
  /** Takes one off (one on its way is cancelled); gives how to put it back. */
  remove(key: string): (() => void) | null
  again(key: string): void
  /**
   * Looks again for the files made of received ones, and fetches any the service has let go of since: it does a day after
   * nothing names them, as when the window of a draft made elsewhere stays open as it opened (#157). Each is on its way meanwhile.
   * [saved]: for every file, once that save is answered, as signing out of a draft's account removes them all (#864); one
   * chosen here is uploaded again. On their way from now, so Send waits, and a window closed meanwhile still gets them.
   */
  lookAgain(saved?: Promise<unknown>): void
  /** Fetches and looks for what a draft opened again named. Asked twice, it does it once. */
  start(): void
  readonly coming: boolean
  /** It forwards a message whose files aren't known yet, nor listed: the draft says so (`FORWARDED`). */
  forwards: boolean
  /** What the draft keeps of it, in order: every file listed. */
  ids(): string[]
  /** The ids of the files to send: all of them, as none is sent while one isn't kept. */
  kept(): string[]
  watch(told: (what: Told, row?: Row) => void): void
}

/** The lists of one app. Made separately in tests, with their own backend and drafts. */
export function createSendFiles({ backend, drafts, received = id => filesWith(id, allThreads()).find(f => f.id === id) }: { backend: FileBackend; drafts: Drafts; received?: (id: string) => Attachment | undefined }) {
  const lists = new Map<string, MessageFiles & { drop(): void }>()
  /** Files kept, as they were last said: a message opened again shows its own at once. */
  const known = new Map<string, Kept>()
  /** A received file, as its message says it is, when Mail has that at hand. */
  const receivedFile = (id: string): Attachment => received(id) ?? { id, name: 'Attachment', kind: 'file', size: '', tags: [] }
  let running = 0
  const turns: (() => void)[] = []
  /** [work] in its turn, unless cancelled before. */
  const inTurn = async <T>(work: () => Promise<T>, signal: AbortSignal): Promise<T> => {
    if (running >= AT_ONCE) await new Promise<void>(go => turns.push(go))
    else running++
    try {
      if (signal.aborted) throw new NotAttached('', true)
      return await work()
    } finally {
      const next = turns.shift()
      if (next) next()
      else running--
    }
  }

  function create(named: readonly string[]) {
    const listeners = new Set<() => void>()
    let told: (what: Told, row?: Row) => void = () => {}
    /** How to ask again for each file that isn't kept, and how to stop each on its way. */
    const asks = new Map<string, (signal: AbortSignal) => Promise<Kept>>()
    const stops = new Map<string, AbortController>()
    let started = false
    let dropped = false
    /** How many times every file may have gone with an account (`lookAgain`): one taken off before isn't known to be there. */
    let lost = 0

    const opened = (value: string): Row => {
      const key = crypto.randomUUID()
      if (value.startsWith(RECEIVED)) {
        const id = value.slice(RECEIVED.length)
        const file = receivedFile(id)
        asks.set(key, signal => backend.keepReceived(file, signal))
        return { key, name: file.name, state: 'coming', received: file }
      }
      if (value.startsWith(UNFINISHED)) return { key, name: decoded(value.slice(UNFINISHED.length)), state: 'gone', error: NOT_FINISHED }
      const k = known.get(value)
      return k ? { key, name: k.file.name, state: 'kept', id: value, bytes: k.bytes, file: k.file } : { key, name: 'Attachment', state: 'coming', id: value }
    }
    let rows: readonly Row[] = named.filter(v => v !== FORWARDED).map(opened)

    const set = (next: readonly Row[]) => {
      rows = next
      listeners.forEach(l => l())
    }
    const patch = (key: string, change: Partial<Row>) => set(rows.map(r => (r.key === key ? { ...r, ...change } : r)))
    const arrived = (k: Kept): Partial<Row> => {
      known.set(k.id, k)
      return { id: k.id, name: k.file.name, bytes: k.bytes, file: k.file, state: 'kept' }
    }

    const run = (key: string) => {
      const ask = asks.get(key)
      if (!ask || stops.has(key)) return
      const stop = new AbortController()
      stops.set(key, stop)
      /** Changed, forgotten and told in one step: what is told of one sees the rest as they are. */
      const ended = (change: Partial<Row>) => {
        if (stops.get(key) !== stop) return
        stops.delete(key)
        patch(key, change)
        told('settled', rows.find(r => r.key === key))
      }
      void inTurn(() => ask(stop.signal), stop.signal).then(
        k => ended({ ...arrived(k), error: undefined, again: undefined }),
        (e: unknown) => ended({ state: 'failed', error: e instanceof NotAttached ? e.message : 'Mail couldn’t attach this file.', again: !(e instanceof NotAttached) || e.again }),
      )
    }
    /** Looks for the files a draft named: the service may have let one go, or have more to say of it than its id. */
    const look = async (ids: readonly string[]) => {
      // Dropped meanwhile: fetched and told of, a file would make the draft again.
      const row = (id: string) => (dropped ? undefined : rows.find(r => r.id === id))
      try {
        const { files, missing } = await backend.read(ids)
        for (const k of files) if (row(k.id)) patch(row(k.id)!.key, { ...arrived(k), error: undefined, again: undefined })
        for (const id of missing) {
          const r = row(id)
          if (r && asks.has(r.key)) {
            patch(r.key, { id: undefined, state: 'coming' })
            run(r.key)
          } else if (r) patch(r.key, { state: 'gone', error: GONE, again: undefined })
        }
      } catch (e) {
        for (const id of ids) {
          const r = row(id)
          if (r?.state === 'coming') patch(r.key, { state: 'failed', error: (e as Error).message, again: true })
        }
      }
      for (const id of ids) if (row(id)) told('looked', row(id))
    }
    const stop = (key: string) => {
      const s = stops.get(key)
      stops.delete(key)
      s?.abort()
    }
    const put = (added: readonly Row[]) => {
      set([...rows, ...added])
      for (const r of added) run(r.key)
    }

    const putReceived = (files: readonly Attachment[]) => {
      const taken = files.slice(0, Math.max(0, MOST_FILES - rows.length))
      put(
        taken.map(file => {
          const key = crypto.randomUUID()
          asks.set(key, signal => backend.keepReceived(file, signal))
          return { key, name: file.name, state: 'coming', received: file }
        }),
      )
      return notTaken(files.length, taken.length)
    }

    const list: MessageFiles & { drop(): void } = {
      forwards: named.includes(FORWARDED),
      get rows() {
        return rows
      },
      subscribe(l) {
        listeners.add(l)
        return () => {
          listeners.delete(l)
        }
      },
      add(files) {
        const taken = files.slice(0, Math.max(0, MOST_FILES - rows.length))
        put(
          taken.map(({ file, name }) => {
            const key = crypto.randomUUID()
            asks.set(key, signal => backend.keep(file, name, signal))
            return { key, name, state: 'coming', bytes: file.size }
          }),
        )
        if (taken.length) told('changed')
        return notTaken(files.length, taken.length)
      },
      addReceived(files) {
        // One dragged from the message before its files were known is on it already (#158).
        const not = putReceived(files.filter(f => !rows.some(r => r.received?.id === f.id)))
        list.forwards = false
        return not
      },
      addDragged(id) {
        const not = putReceived([receivedFile(id)])
        if (!not) told('changed')
        return not
      },
      remove(key) {
        const at = rows.findIndex(r => r.key === key)
        const row = rows[at]
        if (!row) return null
        const before = rows.slice(0, at)
        const had = new Set(rows.map(r => r.key))
        const lostThen = lost
        stop(key)
        set(rows.filter(r => r.key !== key))
        told('changed')
        // One being looked for, or that couldn't be, is still the service's; one on its way was cancelled, and one gone is no more.
        if (!row.id || row.state === 'gone') return null
        return () => {
          if (rows.some(r => r.key === key) || rows.length >= MOST_FILES) return
          // Attached again from the forwarded message since (#149): it is on it, once.
          if (rows.some(r => !had.has(r.key) && r.received && (row.received ? r.received.id === row.received.id : asKept(r.received.name) === asKept(row.name)))) return
          // Where it was: after the nearest file before it that is still there.
          const after = before.findLast(r => rows.some(x => x.key === r.key))
          const to = after ? rows.findIndex(r => r.key === after.key) + 1 : 0
          // What was found of it while it was off went nowhere.
          const unsure = row.state === 'coming' || (row.state === 'kept' && lost !== lostThen)
          set([...rows.slice(0, to), unsure ? { ...row, state: 'coming' } : row, ...rows.slice(to)])
          told('changed')
          if (unsure) void look([row.id!])
        }
      },
      again(key) {
        const row = rows.find(r => r.key === key)
        if (row?.state !== 'failed') return
        patch(key, { state: 'coming', error: undefined, again: undefined })
        if (row.id) void look([row.id])
        else run(key)
      },
      lookAgain(saved) {
        if (saved) lost++
        // One being looked for too: it may be found just before it goes.
        const ids = rows.flatMap(r => (r.id && (saved ? r.state === 'kept' || r.state === 'coming' : r.state === 'kept' && r.received && asks.has(r.key)) ? [r.id] : []))
        if (!ids.length) return
        set(rows.map(r => (r.id && ids.includes(r.id) ? { ...r, state: 'coming' as const } : r)))
        if (saved) void saved.then(() => look(ids))
        else void look(ids)
      },
      start() {
        if (started) return
        started = true
        const ids = rows.flatMap(r => r.id ?? [])
        if (ids.length) void look(ids)
        for (const r of rows) if (r.state === 'coming' && !r.id) run(r.key)
      },
      get coming() {
        return rows.some(r => r.state === 'coming')
      },
      ids: () => [...rows.map(r => r.id ?? (r.received ? RECEIVED + r.received.id : UNFINISHED + encodeURIComponent(r.name))), ...(list.forwards ? [FORWARDED] : [])],
      kept: () => rows.flatMap(r => (r.state === 'kept' && r.id ? [r.id] : [])),
      watch(next) {
        told = next
      },
      drop() {
        dropped = true
        ;[...stops.keys()].forEach(stop)
      },
    }
    return list
  }

  return {
    /** The message's files as [draft] names them, or as they stand when its window closed with one still on its way. */
    open(draft: string, named: readonly string[]): MessageFiles {
      let list = lists.get(draft)
      if (!list) lists.set(draft, (list = create(named)))
      return list
    },
    /**
     * The message's window has closed, its draft kept (or discarded, which Undo takes back). What is on its way still
     * comes, and is saved in the draft as it does; [failed] is told of one that can't be attached.
     */
    leave(draft: string, failed: (row: Row) => void): void {
      const list = lists.get(draft)
      if (!list) return
      const done = () => {
        // A failed one can be tried again from its window while Mail runs, so the list stays.
        if (!list.coming && !list.rows.some(r => r.state === 'failed') && lists.get(draft) === list) lists.delete(draft)
      }
      list.watch((what, row) => {
        // Discarded: what Undo brings back is read from here (`idsOf`). Looked for: the draft names the same files.
        if (what === 'looked' || drafts.removed(draft)) return
        if (drafts.get(draft)) {
          drafts.change(draft, () => ({ ...drafts.get(draft)!, attachments: list.ids() }))
          void drafts.flush(draft)
        }
        if (what === 'settled' && row?.state === 'failed') failed(row)
        done()
      })
      done()
    },
    /** The message has been sent, or nothing of it is kept: anything on its way is stopped. */
    drop(draft: string): void {
      lists.get(draft)?.drop()
      lists.delete(draft)
    },
    /** What a draft's list says now, when it has one still. */
    idsOf: (draft: string): string[] | undefined => lists.get(draft)?.ids(),
    limit: (account: string | null) => backend.limit(account),
    /** Whether any message has a file on its way. */
    get coming(): boolean {
      return [...lists.values()].some(l => l.coming)
    },
    /** Resolves once nothing is on its way, or after [ms]: Mail is quitting, or about to ask of signing out, and waits a moment for the last of them. */
    async settled(ms: number): Promise<void> {
      const until = Date.now() + ms
      while ([...lists.values()].some(l => l.coming) && Date.now() < until) await new Promise(r => setTimeout(r, 50))
    },
  }
}

export type SendFiles = ReturnType<typeof createSendFiles>

/** Where the app keeps them: the service with real mail; the made-up mail's only while the page is open. */
export const fileBackend: FileBackend = SOURCE === 'service' ? serviceFiles() : memoryFiles()
export const sendFiles = createSendFiles({ backend: fileBackend, drafts: appDrafts })

// ---- what a person gives Compose to attach -----------------------------------------------------------------------

/** A folder among [items], by name: a browser gives one as a file that can't be read. */
const isFolder = (item: DataTransferItem) => item.webkitGetAsEntry?.()?.isDirectory === true

/** The files dropped, and what is said of any folder among them, which can't be attached. */
export function droppedFiles(data: DataTransfer): { files: File[]; folders: string | null } {
  const items = [...(data.items ?? [])].filter(i => i.kind === 'file')
  const folders = items.filter(isFolder).map(i => i.getAsFile()?.name ?? 'A folder')
  return {
    files: items.length ? items.filter(i => !isFolder(i)).flatMap(i => i.getAsFile() ?? []) : [...data.files],
    folders: folders.length ? (folders.length === 1 ? `“${folders[0]}” is a folder. Compress it, then attach that.` : `${folders.length} folders weren’t attached. Compress them, then attach those.`) : null,
  }
}

/**
 * The files a paste holds, when they are what is pasted: none when there is text with them, as a spreadsheet's cells come
 * with a picture of themselves, unless the text only names them (a file copied in a file manager). HTML that says nothing
 * but shows a picture (a web page's, copied) is no text. [named]: the text names them, so each has its own name, one called
 * image.png too.
 */
export function pastedFiles(data: DataTransfer): { readonly files: File[]; readonly named: boolean } {
  const files = [...data.files]
  const none = { files: [], named: false }
  if (!files.length) return none
  const named = (line: string) => {
    const last = decoded(line.trim()).split(/[\\/]/).pop()
    return files.some(f => f.name === last)
  }
  const lines = data.getData('text/plain').split(/\r?\n/).filter(l => l.trim())
  if (lines.length) return lines.every(named) ? { files, named: true } : none
  const html = data.getData('text/html')
  return html && new DOMParser().parseFromString(html, 'text/html').body.textContent?.trim() ? none : { files, named: false }
}

/** A picture pasted has no name of its own (browsers call each image.png): it gets one, told apart from those there. */
export function pastedName(file: File, taken: readonly string[]): string {
  const ending = /^image\.(\w+)$/i.exec(file.name)?.[1] ?? (file.name ? null : (/^image\/(\w+)/.exec(file.type)?.[1] ?? 'png'))
  if (!ending) return file.name
  for (let n = 1; ; n++) {
    const name = `Pasted picture${n > 1 ? ` ${n}` : ''}.${ending}`
    if (!taken.includes(name)) return name
  }
}

/** Marks a drag begun in Mail's own page: a browser gives a picture dragged from a page as a file too, a thumbnail's included. */
const FROM_MAIL = 'application/x-liberation-mail'
const holdsFiles = (data: DataTransfer | null): boolean => Boolean(data && [...data.types].includes('Files'))
/** With it, the id of the received file dragged: a picture shown in its message, or a file's picture beside it. */
const RECEIVED_FILE = 'application/x-liberation-mail-file'
/** Whether a drag begun in Mail carries a received file, which a message can attach. Its id is only told as it is dropped. */
export const carriesReceived = (data: DataTransfer | null): boolean => Boolean(data && [...data.types].includes(RECEIVED_FILE))
export const receivedDropped = (data: DataTransfer): string | null => (carriesReceived(data) && data.getData(RECEIVED_FILE)) || null

/** The received file [target] is the picture of; null for any other, one in a message being written among them, which is moved in it. */
function receivedShown(target: EventTarget | null): string | null {
  // By name: one in a message's frame is of another window's class.
  const img = target as HTMLImageElement | null
  if (img?.nodeName !== 'IMG' || img.closest('.compose')) return null
  const id = /^\/api\/attachments\/([^/]+)\/(?:content|thumb(?:\?make=1)?)$/.exec(img.getAttribute('src') ?? '')?.[1]
  return id ? decoded(id) : null
}

/** Whether a drag carries files from outside Mail, so Compose would attach what is dropped. */
export const carriesFiles = (data: DataTransfer | null): boolean => holdsFiles(data) && ![...data!.types].includes(FROM_MAIL)

/**
 * A file dropped on [target] where nothing takes it is let fall: a browser would open it in Mail's place. A drag begun
 * there is marked as Mail's own, and with the received file it is of, if any. Gives how to stop.
 */
export function letFilesFall(target: Window | Document): () => void {
  const stray = (event: Event) => {
    const e = event as DragEvent
    if (e.defaultPrevented || !holdsFiles(e.dataTransfer)) return
    e.preventDefault()
    e.dataTransfer!.dropEffect = 'none'
  }
  const begun = (event: Event) => {
    const data = (event as DragEvent).dataTransfer
    if (!data?.types.length) return
    data.setData(FROM_MAIL, '1')
    const id = receivedShown(event.target)
    if (id) data.setData(RECEIVED_FILE, id)
  }
  target.addEventListener('dragstart', begun)
  target.addEventListener('dragover', stray)
  target.addEventListener('drop', stray)
  return () => {
    target.removeEventListener('dragstart', begun)
    target.removeEventListener('dragover', stray)
    target.removeEventListener('drop', stray)
  }
}

// ---- the limit ---------------------------------------------------------------------------------------------------

/** "25 MB", "21.3 MB": as the service writes sizes; one over a limit is never rounded down to it. */
const mb = (bytes: number, up = false) => `${((up ? Math.ceil : Math.round)((bytes / 1024 / 1024) * 10) / 10).toFixed(1).replace('.0', '')} MB`

/**
 * What the files' total against the account's limit says: nothing until it is near (four fifths), or when no limit is
 * known. One that isn't attached isn't counted: its row says why.
 */
export function limitWords(all: readonly Row[], limit: number | null, account: string | null): { readonly over: boolean; readonly words: string } | null {
  const rows = all.filter(r => r.state === 'kept' || r.state === 'coming')
  const total = rows.reduce((sum, r) => sum + (r.bytes ?? 0), 0)
  if (limit === null || total < limit * 0.8) return null
  if (total <= limit) return { over: false, words: `${mb(total)} of the ${mb(limit)} this account can send.` }
  const from = account ?? 'This account'
  return {
    over: true,
    words: rows.length === 1 ? `This file is ${mb(total, true)}. ${from} can send ${mb(limit)} at most. Remove it, and send a link to it instead.` : `These files are ${mb(total, true)} together. ${from} can send ${mb(limit)} at most. Remove some, or send links to them instead.`,
  }
}
