import { useEffect, useMemo, useRef, useState } from 'react'
import { Chip, Popover, PopUpButton, TokenField } from '@liberation-data/desk/react'
import type { PopUpOption } from '@liberation-data/desk/react'
import { detailOf, personAt } from './addressField'
import { notAddress, readField } from './addresses'
import { currentTime, ME, ownAddresses } from './data'
import { isFieldKey } from './mailHtml'
import { suggestPeople } from './people'
import type { Suggested } from './people'
import { asksFor, partLabel, PARTS, rewritten } from './rule'
import type { PartChange } from './rule'
import { holdersOf } from './savedPeople'
import type { SavedPerson } from './savedPeople'
import { chips, understand } from './search'
import type { Filters, Part } from './search'
import { Avatar, useLatest, usePeopleKnown } from './ui'

/*
 * What words were understood as, each part a chip that can be taken away or changed, and Add for one not there yet
 * (#766). The words stay the only rule: a chip changes them (rule.ts), so what is seen in the field is what is kept.
 */

const KINDS: readonly { readonly has: NonNullable<Filters['has']>; readonly phrase: string }[] = [
  { has: 'photo', phrase: 'photos' },
  { has: 'pdf', phrase: 'PDFs' },
  { has: 'attachment', phrase: 'attachments' },
]
const hasLabel = (has: NonNullable<Filters['has']>) => partLabel({ topic: [], has }, 'has')

const DATES = ['today', 'this week', 'this month', 'this year', 'last year']
/** "in December", and each month back from it for a year: said without the year, the latest one, as the words are read. */
const months = (): readonly string[] => {
  const now = currentTime()
  return Array.from({ length: 12 }, (_, i) => `in ${new Date(now.getFullYear(), now.getMonth() - i, 1).toLocaleDateString('en', { month: 'long' })}`)
}

/** A date by its label, as the words for it are read: the chip says what the list did. */
const dateOptions = (phrases: readonly string[]) =>
  phrases.flatMap(phrase => {
    const { since } = understand(phrase)
    return since ? [{ label: since.label, phrase, since }] : []
  })

const CANT = 'Couldn’t change this one. Edit the words above.'

export function RuleChips({ words, saved, longest = Infinity, photo, onWords, onChoosing }: {
  readonly words: string
  readonly saved: readonly SavedPerson[]
  /** The most letters the words may have. */
  readonly longest?: number
  /** Of the one person it is from, in the address books. */
  readonly photo?: string | undefined
  readonly onWords: (words: string) => void
  /** Someone is being chosen, so who is in the address books matters. */
  readonly onChoosing: (choosing: boolean) => void
}) {
  // `day`: the months, and what the dates are read as, change with it; `known`: whom "from Tess" names.
  const day = currentTime().toDateString()
  const known = usePeopleKnown()
  // Kept while nothing changes: over the list it is drawn with each row chosen, and a big address book is slow to read with.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const f = useMemo(() => understand(words, saved), [words, saved, known, day])
  const [choosing, setChoosing] = useState(false)
  const [refused, setRefused] = useState<string | null>(null)
  // Said of the words it couldn't change, until they are edited: not again when the same are typed later.
  if (refused !== null && refused !== words) setRefused(null)
  const box = useRef<HTMLDivElement>(null)
  /** Where the keyboard goes once the chip it was on has gone: its place among them. */
  const left = useRef<number | null>(null)
  useEffect(() => {
    if (left.current === null) return
    const at = left.current
    left.current = null
    // The next chip's ×, the last one's, or Add.
    const removes = [...(box.current?.querySelectorAll<HTMLElement>('.desk-chip-remove') ?? [])]
    ;(removes[Math.min(at, removes.length - 1)] ?? box.current?.querySelector<HTMLElement>('.rule-add button'))?.focus()
  })
  // A list closes on Escape, not the sheet it is in: Desk's sheet hears the key on the document, before the list does (desk#532).
  useEffect(() => {
    const onEscape = (e: KeyboardEvent) => {
      const list = e.key === 'Escape' ? (e.target as Element).closest?.('.desk-popup-list') : null
      const button = list && box.current?.contains(list) ? list.parentElement?.querySelector('button') : null
      if (!button) return
      e.preventDefault()
      e.stopPropagation()
      button.click()
      button.focus()
    }
    window.addEventListener('keydown', onEscape, true)
    return () => window.removeEventListener('keydown', onEscape, true)
  }, [])
  const choose = (open: boolean) => {
    setChoosing(open)
    onChoosing(open)
  }
  // Gone while someone is being chosen (the search was cleared): no one is now.
  const stopChoosing = useLatest(() => choosing && onChoosing(false))
  useEffect(() => () => void stopChoosing.current(), [stopChoosing])
  const changed = (change: PartChange): string | null => {
    const next = rewritten(words, change, saved)
    return next !== null && next.length <= longest ? next : null
  }
  const give = (part: Part, next: string) => {
    // The last there was to add: Add goes, so the keyboard goes to the new chip.
    const others = PARTS.filter(p => p !== 'topic' && p !== part)
    if (!asksFor(f, part) && others.every(p => asksFor(f, p))) left.current = PARTS.indexOf(part)
    onWords(next)
  }
  /** Makes it, or says that it can't, with the keyboard left where it was. */
  const make = (change: PartChange): boolean => {
    const next = changed(change)
    setRefused(next === null ? words : null)
    if (next === null) return false
    give(change.part, next)
    return true
  }
  const remove = (part: Part, at: number) => {
    if (make({ part })) left.current = at
  }
  // eslint-disable-next-line react-hooks/exhaustive-deps
  const dates = useMemo(() => dateOptions([...DATES, ...months()]), [day])
  const toDate = (label: string) => {
    const date = dates.find(d => d.label === label)
    if (date) make({ part: 'since', phrases: [date.phrase], is: g => g.since?.label === label })
  }
  const toKind = (has: string) => {
    const kind = KINDS.find(k => k.has === has)
    if (kind) make({ part: 'has', phrases: [kind.phrase], is: g => g.has === has })
  }
  const shown = PARTS.filter(p => asksFor(f, p) || (p === 'from' && choosing))
  const dated = f.since && !dates.some(d => d.label === f.since!.label) ? [{ value: f.since.label, label: f.since.label }] : []

  const body = (part: Part) => {
    const label = partLabel(f, part)
    if (part === 'has') return <PopUpButton size="small" label="Kind of file" labelHidden value={f.has!} onChange={toKind} options={KINDS.map(k => ({ value: k.has, label: hasLabel(k.has) }))} />
    if (part === 'since') return <PopUpButton size="small" label="Date" labelHidden value={f.since!.label} onChange={toDate} options={[...dated, ...dates.map(d => ({ value: d.label, label: d.label }))]} />
    if (part === 'from') {
      return (
        <Popover
          open={choosing}
          onOpenChange={choose}
          label="Who it is from"
          trigger={props => (
            // Pressed to close it: the focus going there would take what is half typed as who it is, and the press then open it again.
            <button {...props} type="button" className="desk-popup-button" data-size="small" onMouseDown={e => choosing && e.preventDefault()}>
              {photo && f.from && <Avatar id={f.from.ids[0]!} size={16} photo={photo} />}
              <span className="desk-popup-value">{label || 'From: …'}</span>
              <span className="desk-popup-chevron" aria-hidden="true">⌄</span>
            </button>
          )}
        >
          <WhoFrom
            // What has an "@" and isn't an address (a stray ">" or ":") would be searched for as one, and find nothing. Someone suggested by name is found by it.
            can={who => (who.name === null && who.email.includes('@') && (notAddress(who.email) || COPIED.test(who.email)) ? null : changed(fromPerson(who, saved)))}
            onChoose={next => {
              setRefused(null)
              give('from', next)
              choose(false)
            }}
          />
        </Popover>
      )
    }
    return label
  }

  const more: PopUpOption<string>[] = [
    ...(f.from ? [] : [{ value: 'from', label: 'From someone…' }]),
    ...(f.has ? [] : KINDS.map(k => ({ value: k.has, label: hasLabel(k.has) }))),
    ...(f.unread ? [] : [{ value: 'unread', label: 'Unread' }]),
    ...(f.flagged ? [] : [{ value: 'flagged', label: 'Flagged' }]),
    ...(f.since ? [] : dates.slice(0, DATES.length).map(d => ({ value: d.label, label: d.label }))),
  ]
  const add = (what: string) => {
    if (what === 'from') choose(true)
    else if (what === 'unread' || what === 'flagged') make({ part: what, phrases: [what], is: g => g[what] === true })
    else if (KINDS.some(k => k.has === what)) toKind(what)
    else toDate(what)
  }

  return (
    // Typing who it is from, Ctrl+Backspace deletes a word there: not Move to Trash's, for the message behind.
    <div ref={box} className="rule" onKeyDown={e => choosing && isFieldKey(e) && e.stopPropagation()}>
      <div className="chips" role="group" aria-label="What it finds">
        {shown.map((part, at) => (
          <Chip key={part} className="rule-chip" {...(asksFor(f, part) ? { onRemove: () => remove(part, at), removeLabel: `Remove ${partLabel(f, part)}` } : {})}>
            {body(part)}
          </Chip>
        ))}
        {more.length > 0 && (
          <div className="rule-add">
            <PopUpButton size="small" label="Add to what it finds" labelHidden placeholder="Add…" value={null} onChange={add} options={more} />
          </div>
        )}
      </div>
      <span className="visually-hidden" aria-live="polite">{chips(f).join(', ')}</span>
      {refused !== null && <span role="alert" className="desk-error">{CANT}</span>}
    </div>
  )
}

/** The words for one person: their name where it is read as them alone, else their address. Someone typed is whoever that names. */
function fromPerson({ name, email }: Suggested, saved: readonly SavedPerson[]): PartChange {
  if (!email.includes('@')) {
    const phrase = `from ${email}`
    // All of it names them: of "ada berg", where only another Ada is known, "berg" would be what the mail is about.
    const asks = understand(phrase, saved)
    return { part: 'from', phrases: PARTS.some(p => p !== 'from' && asksFor(asks, p)) ? [] : [phrase], is: f => Boolean(f.from) }
  }
  const address = email.toLowerCase()
  // Them and no one else: another may have the name too. All their addresses, where the address books know them.
  const theirs = new Set(ownAddresses().has(address) ? [ME] : [address, ...(holdersOf(saved).get(address)?.addresses ?? [])].map(personAt))
  return {
    part: 'from',
    phrases: [...(name ? [`from ${name}`] : []), `from:${email}`],
    is: f => Boolean(f.from && f.from.ids.every(i => theirs.has(i)) && (f.from.label === name || f.from.label === address)),
  }
}

/** The one address typed or pasted, as another app copies it too ("Ada <ada@example.org>;", "mailto:ada@example.org"); else the text. */
function entered(text: string): string {
  const { emails, bad } = readField(text)
  return emails.length === 1 && !bad.length ? emails[0]! : text.trim()
}

/** What is copied along with an address, which Compose's rule lets by: curly quotes, letters that don't show, a mailto link's "?subject=". */
const COPIED = /[\p{Cf}\p{Pi}”]|@.*\?/u

/** Who it is from, suggested as in To. [can]: the words with them, null when they can't say it. */
function WhoFrom({ can, onChoose }: { readonly can: (who: Suggested) => string | null; readonly onChoose: (words: string) => void }) {
  const [who, setWho] = useState<readonly Suggested[]>([])
  const asking = useRef<AbortController>(undefined)
  useEffect(() => () => asking.current?.abort(), [])
  // As they are entered, or once the address books have come and know them.
  const words = who[0] ? can(who[0]) : null
  useEffect(() => {
    if (words !== null) onChoose(words)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [words])
  return (
    <div className="rule-from">
      <TokenField<Suggested>
        label="From"
        placeholder="Name or address"
        value={who}
        // One at a time: another takes the place of one that couldn't be.
        onChange={next => setWho(next.slice(-1))}
        // Someone else is being typed: the one that couldn't be isn't to be chosen now, should the address books come and know them.
        onTextChange={text => text && setWho([])}
        parse={text => (text.trim() ? [{ name: null, email: entered(text) }] : [])}
        format={p => p.name ?? p.email}
        fullText={p => p.email}
        validate={p => (can(p) ? null : p.email.includes('@') ? CANT : 'Not someone in your mail. Try another name, or a whole address.')}
        suggest={text => {
          asking.current?.abort()
          asking.current = new AbortController()
          return suggestPeople(text.trim(), [], asking.current.signal)
        }}
        suggestionDetail={detailOf}
        suggestionIcon={p => <Avatar id={personAt(p.email)} size={24} name={p.name ?? p.email} photo={p.photo} />}
        markMatch
        dragType={null}
      />
    </div>
  )
}
