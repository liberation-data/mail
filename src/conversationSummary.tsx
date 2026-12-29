import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Button, Spinner } from '@liberation-data/desk/react'
import type { Thread } from './data'
import { modelDoes } from './models'
import { SOURCE } from './source'
import { onSummaries } from './summaryEvents'
import { fullDate, ModelNote, When } from './ui'

/*
 * The summary above a long conversation, by a local model (#12). The Mail service decides which are long and has them
 * written, recent ones ahead of time, any other when this asks: once the conversation has been open for DWELL. What the model wrote is shown as
 * plain text, never as links or HTML, since it was made from what strangers wrote.
 */

/** How long a conversation is open before its summary is asked for (ms): going through the mail asks for none. */
export const DWELL = 2000
/** Fewer messages than this never have one: the service's own rule (Summaries.MESSAGES), so it isn't asked in vain. */
const LEAST = 3

/** GET and POST /api/threads/<id>/summary. */
export interface SummaryJson {
  /** What a `summaries` event names it by. */
  readonly id: string
  readonly summary: {
    readonly text: string
    /** The name of the model that wrote it. */
    readonly model: string
    /** When, in ms. */
    readonly writtenAt: number
    /** How many messages it is from, and how many came since. */
    readonly messages: number
    readonly newer: number
  } | null
  readonly writing: boolean
  /** One would be written, or brought up to date, if it were asked for now. */
  readonly due: boolean
}

export function ConversationSummary({ thread, account, leaving }: { readonly thread: Thread; readonly account: string | null; readonly leaving: boolean }) {
  // Another mailbox chosen: until its conversation is drawn, this one is still the account's it was opened in, or its
  // summary would go and the messages below jump.
  const openedIn = useRef(account)
  useLayoutEffect(() => {
    if (!leaving) openedIn.current = account
  })
  const only = leaving ? openedIn.current : account
  if (SOURCE === 'fake') {
    return thread.summary ? (
      <aside className="summary" aria-label="Summary">
        <p>{thread.summary}</p>
        <ModelNote job="summary" what="Summarised" />
      </aside>
    ) : null
  }
  const messages = thread.messages.filter(m => !m.draft)
  if (!modelDoes('summary') || messages.length < LEAST) return null
  // By a thread of the row's own: another of the conversation's may be in the Trash or Quiet, where the service gives none.
  const path = `/api/threads/${encodeURIComponent(thread.members?.[0] ?? thread.id)}/summary${only ? `?account=${encodeURIComponent(only)}` : ''}`
  // Another message, or a body that has come: there may be one to write now.
  const content = messages.map(m => `${m.id} ${m.loaded !== false}`).join('\n')
  return <ServiceSummary key={`${thread.id} ${only ?? ''}`} path={path} content={content} count={messages.length} leaving={leaving} />
}

function ServiceSummary({ path, content, count, leaving }: { readonly path: string; readonly content: string; readonly count: number; readonly leaving: boolean }) {
  const [view, setView] = useState<SummaryJson | null>(null)
  /** The content a summary was last asked for with: once for each, or one the model can't write would be asked for without end. */
  const [asked, setAsked] = useState<string | null>(null)
  /** Summarise again was pressed for the summary written then, and hasn't been answered with another. */
  const [again, setAgain] = useState<number | null>(null)
  const latest = useRef(0)
  const id = useRef<string | null>(null)

  /** Asks the service, and shows its answer unless something was asked since: false then. A POST refused leaves what is shown. */
  const call = useCallback(async (init?: RequestInit): Promise<boolean> => {
    const n = ++latest.current
    try {
      const res = await fetch(path, init)
      // None to be had, as from a service with no models.
      const v = res.ok ? ((await res.json()) as SummaryJson) : null
      if (n === latest.current && (v || !init)) {
        id.current = v?.id ?? null
        setView(v)
        // None to be had now, as with summaries turned off: due again later, it is asked for again.
        if (!init && v && !v.due && !v.writing) setAsked(null)
      }
    } catch {
      // What is shown stays.
    }
    return n === latest.current
  }, [path])
  const write = useCallback(
    (whole: boolean) => call({ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(whole ? { again: true } : {}) }),
    [call],
  )

  useEffect(() => {
    void call()
    return () => void latest.current++
  }, [call, content])
  useEffect(() => onSummaries(ids => {
    // Any may have gone, and one being written been stopped, as with Write summaries again (#739): one due is asked for again.
    if (!ids) setAsked(null)
    if (!ids || !id.current || ids.includes(id.current)) void call()
  }), [call])

  const due = Boolean(view?.due) && asked !== content
  useEffect(() => {
    if (!due || leaving) return
    const timer = setTimeout(() => {
      setAsked(content)
      void write(false)
    }, DWELL)
    return () => clearTimeout(timer)
  }, [due, leaving, content, write])

  const kept = view?.summary
  if (!view || (!kept && !view.writing && !due)) return null
  // Its room is kept from the start, so the messages below hardly move when it comes.
  if (!kept) {
    return (
      <aside className="summary" aria-label="Summary" aria-busy="true">
        <div className="summary-writing">
          <Spinner size="small" showLabel label={`Summarising ${count} messages, on this computer`} />
        </div>
      </aside>
    )
  }
  const failed = again === kept.writtenAt && !view.writing
  return (
    <aside className="summary" aria-label="Summary">
      <p dir="auto">{kept.text}</p>
      <div className="summary-foot">
        <ModelNote job="summary" what="Summarised" model={kept.model}>
          {' · '}from {kept.messages} messages{' · '}
          <span title={fullDate(new Date(kept.writtenAt).toISOString())}><When iso={new Date(kept.writtenAt).toISOString()} /></span>
          {kept.newer > 0 && ` · ${kept.newer} newer ${kept.newer === 1 ? 'message isn’t' : 'messages aren’t'} in it yet`}
        </ModelNote>
        <Button
          intent="quiet"
          size="small"
          disabled={view.writing}
          onClick={() => {
            setAgain(null)
            void write(true).then(last => last && setAgain(kept.writtenAt))
          }}
        >
          {view.writing ? 'Summarising…' : 'Summarise again'}
        </Button>
      </div>
      {failed && <p className="signin-status bad summary-failed" role="status">Mail couldn’t summarise it again. Check that Fornax4j is running, in Settings › On-device AI.</p>}
    </aside>
  )
}
