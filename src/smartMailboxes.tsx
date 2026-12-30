import { useEffect, useMemo, useState, useSyncExternalStore } from 'react'
import { Button, Checkbox, Sheet, TextField } from '@liberation-data/desk/react'
import { askSetting, write } from './accounts'
import { currentTime, peopleChanged, subscribePeople } from './data'
import type { Thread } from './data'
import { isFieldKey } from './mailHtml'
import { useSavedPeople } from './savedPeople'
import { RuleChips } from './ruleChips'
import { search, understand } from './search'
import type { Filters } from './search'
import { serviceSetting } from './serviceSetting'
import { asksService, countService, SOURCE, subscribeMail } from './source'
import { useThreads } from './store'

/*
 * Smart mailboxes (#7): searches kept as mailboxes, listed newest first. Each is a name and the words as typed, read
 * afresh as it is shown, so "this year" moves on. With real mail the service keeps them (GET and PUT
 * /api/smart-mailboxes); the made-up mail's last as long as the page.
 */

export interface SmartMailbox {
  readonly id: string
  readonly name: string
  /** What it finds, as typed in a search. */
  readonly words: string
  /** Conversations in the Trash too, which are otherwise left out. */
  readonly trash?: boolean
}

interface Kept {
  readonly mailboxes: readonly SmartMailbox[]
  /** What they were read as: a change made on top of another window's is refused. */
  readonly rev?: number
}

/** The longest name and words the service keeps (SmartMailboxes.kt). */
const LONGEST_NAME = 100
const LONGEST_WORDS = 500

/** How long until a service that couldn't be asked (it is starting) is asked again (ms). */
const AGAIN = 5000

/** What the list shown was read as: a change is sent on top of it. */
let rev = 0
/** The made-up mail's, while the page lasts. */
let madeUp: Kept = { mailboxes: [] }

const kept = serviceSetting<Kept>(
  async () => {
    if (SOURCE !== 'service') return madeUp
    // Until it says: nothing else asks again, and the sidebar would be without them until the window is next opened.
    for (;;) {
      try {
        return await askSetting<Kept>('/api/smart-mailboxes')
      } catch {
        await new Promise(done => setTimeout(done, AGAIN))
      }
    }
  },
  async ({ mailboxes }) => {
    if (SOURCE !== 'service') return (madeUp = { mailboxes: mailboxes ?? [] })
    const res = await write(fetch, 'PUT', '/api/smart-mailboxes', { rev, mailboxes }, { 409: 'Your smart mailboxes were changed in another window. Try again.' })
    if (typeof res === 'string') return res
    return (res.json() as Promise<Kept>).catch(() => 'Mail couldn’t reach its service.')
  },
)
// Not of each answer as it comes: one from before a change, or while one is on its way, isn't what is shown.
kept.watch(shown => void (rev = shown.rev ?? 0))

/** The smart mailboxes in the sidebar's order, null while the service is asked or when it keeps none; and a setter that keeps them all, giving an error in words. */
export const useSmartMailboxes = (): readonly [readonly SmartMailbox[] | null, (mailboxes: readonly SmartMailbox[]) => Promise<string | null>] =>
  [kept.use()?.mailboxes ?? null, saveSmartMailboxes]

const saveSmartMailboxes = (mailboxes: readonly SmartMailbox[]) => kept.save({ mailboxes })

/** How the sidebar names a smart mailbox among the places. */
export const smartPlace = (id: string): string => `smart:${id}`
export const smartIdOf = (place: string): string | null => (place.startsWith('smart:') ? place.slice('smart:'.length) : null)

/** Whether words name a sender, so who is in the address books matters to them. */
export const asksFrom = (words: string): boolean => /\bfrom\b/i.test(words)

/** Today, for what reads "this week" from the clock: another value tomorrow, though nothing was typed. */
export const today = (): string => currentTime().toDateString()

/** What [words] mean in a mailbox: listed newest first, not best first, and with the Trash's where asked. */
export const smartFilters = ({ words, trash }: Pick<SmartMailbox, 'words' | 'trash'>, saved?: Parameters<typeof understand>[1]): Filters => ({
  ...understand(words, saved),
  newest: true,
  ...(trash ? { trash } : {}),
})

/** How many times who is known has changed: a name is only read as one ("from Tess") once mail from them, or the address books, came. */
export const usePeopleKnown = (): number => useSyncExternalStore(subscribePeople, peopleChanged, peopleChanged)

/** The same object until it says something else, so what is read afresh to the same isn't asked for again. */
function useSame<T>(value: T): T {
  // eslint-disable-next-line react-hooks/exhaustive-deps
  return useMemo(() => value, [JSON.stringify(value)])
}

/** What the [open] one's words mean, read afresh as days pass and people become known; null with none open. */
export function useSmartFilters(open: SmartMailbox | undefined, saved?: Parameters<typeof understand>[1]): Filters | null {
  const known = usePeopleKnown()
  const day = today()
  // eslint-disable-next-line react-hooks/exhaustive-deps
  return useSame(useMemo(() => (open ? smartFilters(open, saved) : null), [open, saved, known, day]))
}

/** How long after mail changes it is counted again, so a burst is counted once (ms). */
const COUNT_WAIT = 1000

/**
 * Does [work], which never throws, now and again a moment after mail changes, one at a time: mail that comes meanwhile has
 * it done once more after, so a long sync's changes neither pile up nor keep it from ending. Gives what stops it.
 */
export function asMailChanges(work: () => Promise<void>, wait = COUNT_WAIT): () => void {
  let timer: ReturnType<typeof setTimeout> | undefined
  let going = false
  let again = false
  let stopped = false
  const run = async () => {
    again = true
    if (going) return
    going = true
    while (again && !stopped) {
      again = false
      await work()
    }
    going = false
  }
  void run()
  const stop = subscribeMail(() => {
    timer ??= setTimeout(() => {
      timer = undefined
      void run()
    }, wait)
  })
  return () => {
    stopped = true
    stop()
    clearTimeout(timer)
  }
}

/**
 * How many conversations each of [asked] finds, by its key: what is here for the made-up mail; the service's count of
 * all of it for real mail, one asked for at a time, and again as mail changes. None for one not counted yet,
 * nor for words that ask for nothing ("all my mail"), which the service finds nothing for.
 */
export function useFound(asked: ReadonlyMap<string, Filters>): ReadonlyMap<string, number> {
  const threads = useThreads()
  const [counted, setCounted] = useState<ReadonlyMap<string, number>>(new Map())
  useEffect(() => {
    if (SOURCE !== 'service' || !asked.size) return
    const abort = new AbortController()
    const stop = asMailChanges(async () => {
      for (const [key, filters] of asked) {
        if (!asksService(filters)) continue
        try {
          const n = await countService(filters, fetch, abort.signal)
          setCounted(was => (was.get(key) === n ? was : new Map(was).set(key, n)))
        } catch {
          // Left as it was: counted again as mail changes.
          if (abort.signal.aborted) return
        }
      }
    })
    return () => {
      stop()
      abort.abort()
    }
  }, [asked])
  return useMemo(() => (SOURCE === 'service' ? counted : new Map([...asked].map(([key, f]) => [key, countHere(threads, f)]))), [asked, counted, threads])
}

const countHere = (threads: readonly Thread[], f: Filters): number => search(threads, f).length

/** The unread count of each smart mailbox, by its id. */
export function useSmartUnread(mailboxes: readonly SmartMailbox[] | null): ReadonlyMap<string, number> {
  const people = useSavedPeople(mailboxes?.some(m => asksFrom(m.words)) ?? false)
  const known = usePeopleKnown()
  const day = today()
  const read = useSame(
    useMemo(
      () => (mailboxes ?? []).map(m => [m.id, { ...smartFilters(m, people), unread: true }] as const),
      // `day`: what "this week" means changes with it; `known`: whom "from Tess" names.
      // eslint-disable-next-line react-hooks/exhaustive-deps
      [mailboxes, people, known, day],
    ),
  )
  return useFound(useMemo(() => new Map(read), [read]))
}

/** A name from the words, to start from: "Receipts from this year". */
export const nameFrom = (words: string): string => {
  const clean = words.trim().replace(/\s+/g, ' ').slice(0, LONGEST_NAME)
  return clean.charAt(0).toUpperCase() + clean.slice(1)
}

/** A count for a person: the service stops at 999. */
export const countWords = (n: number): string => (n >= 999 ? '999+' : String(n))

/** Makes a smart mailbox, or changes [mailbox]: its name, and what it finds, with what that was understood as. */
export function SmartMailboxSheet({
  mailbox,
  onSave,
  onDone,
}: {
  /** The one being changed, or the words a new one starts from. */
  readonly mailbox: SmartMailbox | { readonly words: string }
  /** Keeps it; gives an error in words. */
  readonly onSave: (said: Omit<SmartMailbox, 'id'>) => Promise<string | null>
  readonly onDone: () => void
}) {
  const changing = 'id' in mailbox
  const [name, setName] = useState(changing ? mailbox.name : nameFrom(mailbox.words))
  // Named after its words until the person names it.
  const [named, setNamed] = useState(changing)
  const [words, setWords] = useState(mailbox.words)
  const [trash, setTrash] = useState(changing && Boolean(mailbox.trash))
  const [tried, setTried] = useState(false)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const [choosing, setChoosing] = useState(false)
  const people = useSavedPeople(asksFrom(words) || choosing, words)
  // A moment after typing stops: each count looks through all the mail.
  const [settled, setSettled] = useState(words)
  useEffect(() => {
    const timer = setTimeout(() => setSettled(words), 300)
    return () => clearTimeout(timer)
  }, [words])
  const asked = useMemo(() => new Map(settled.trim() ? [[`${trash}|${settled}`, smartFilters({ words: settled, trash }, people)]] : []), [settled, trash, people])
  const found = useFound(asked).get(`${trash}|${settled}`)
  const say = (next: string) => {
    setWords(next)
    if (!named) setName(nameFrom(next))
  }
  const save = async () => {
    setTried(true)
    if (!name.trim() || !words.trim() || busy) return
    setBusy(true)
    setError(null)
    const failed = await onSave({ name: name.trim(), words: words.trim(), trash })
    setBusy(false)
    if (failed) setError(failed)
    else onDone()
  }
  return (
    <Sheet
      open
      onDismiss={() => !busy && onDone()}
      title={changing ? 'Edit smart mailbox' : 'New smart mailbox'}
      description="It shows the mail that matches a search, and keeps itself up to date."
      actions={
        <>
          <Button onClick={onDone} disabled={busy}>Cancel</Button>
          <Button intent="default" type="submit" form="smart-mailbox" disabled={busy}>Save</Button>
        </>
      }
    >
      <form
        id="smart-mailbox"
        className="desk-fields"
        noValidate
        // Not Move to Trash's Ctrl+Backspace, for the message behind the sheet.
        onKeyDown={e => isFieldKey(e) && e.stopPropagation()}
        onSubmit={e => {
          e.preventDefault()
          // To the first field left empty, whose error is read with it.
          ;[...e.currentTarget.querySelectorAll('input')].find(i => !i.value.trim())?.focus()
          void save()
        }}
      >
        <div className="smart-search">
          <TextField
            label="Search"
            placeholder="receipts from this year"
            maxLength={LONGEST_WORDS}
            value={words}
            onChange={e => say(e.target.value)}
            error={tried && !words.trim() ? 'Say what belongs in it, as you would in search.' : undefined}
          />
          <div className="smart-understood">
            <RuleChips words={words} saved={people} longest={LONGEST_WORDS} onWords={say} onChoosing={setChoosing} />
            <span className="smart-found desk-text-small desk-text-muted" aria-live="polite">
              {settled === words && found !== undefined && (found === 1 ? '1 conversation' : `${countWords(found)} conversations`)}
            </span>
          </div>
        </div>
        <TextField
          label="Name"
          maxLength={LONGEST_NAME}
          value={name}
          onChange={e => {
            setNamed(true)
            setName(e.target.value)
          }}
          error={tried && !name.trim() ? 'Give it a name.' : undefined}
        />
        <Checkbox label="Include messages from Trash" checked={trash} onChange={setTrash} />
        {error && <p role="alert" className="signin-status bad">{error}</p>}
      </form>
    </Sheet>
  )
}
