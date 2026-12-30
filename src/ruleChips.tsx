import { useEffect, useMemo, useRef, useState } from 'react'
import { Chip, Popover, PopUpButton, TokenField } from '@liberation-data/desk/react'
import type { PopUpOption } from '@liberation-data/desk/react'
import { detailOf, personAt } from './addressField'
import { currentTime } from './data'
import { suggestPeople } from './people'
import type { Suggested } from './people'
import { asksFor, partLabel, PARTS, rewritten } from './rule'
import type { Part, PartChange } from './rule'
import type { SavedPerson } from './savedPeople'
import { chips, understand } from './search'
import type { Filters } from './search'
import { Avatar } from './ui'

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

export function RuleChips({ words, saved, longest, onWords, onChoosing }: {
  readonly words: string
  readonly saved: readonly SavedPerson[]
  /** The most letters the words may have. */
  readonly longest: number
  readonly onWords: (words: string) => void
  /** Someone is being chosen, so who is in the address books matters. */
  readonly onChoosing: (choosing: boolean) => void
}) {
  const f = understand(words, saved)
  const [choosing, setChoosing] = useState(false)
  const [refused, setRefused] = useState<string | null>(null)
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
  const choose = (open: boolean) => {
    setChoosing(open)
    onChoosing(open)
  }
  const changed = (change: PartChange): string | null => {
    const next = rewritten(words, change, saved)
    return next !== null && next.length <= longest ? next : null
  }
  /** Makes it, or says that it can't, with the keyboard left where it was. */
  const make = (change: PartChange): boolean => {
    const next = changed(change)
    setRefused(next === null ? words : null)
    if (next === null) return false
    onWords(next)
    return true
  }
  const remove = (part: Part, at: number) => {
    if (make({ part })) left.current = at
  }
  const dates = useMemo(() => dateOptions([...DATES, ...months()]), [])
  const toDate = (label: string) => {
    const date = dates.find(d => d.label === label)
    if (date && label !== f.since?.label) make({ part: 'since', phrases: [date.phrase], is: g => g.since?.label === label })
  }
  const toKind = (has: string) => {
    const kind = KINDS.find(k => k.has === has)
    if (kind && has !== f.has) make({ part: 'has', phrases: [kind.phrase], is: g => g.has === has })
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
            <button {...props} type="button" className="desk-popup-button" data-size="small">
              <span className="desk-popup-value">{label || 'From: …'}</span>
              <span className="desk-popup-chevron" aria-hidden="true">⌄</span>
            </button>
          )}
        >
          <WhoFrom
            can={who => changed(fromPerson(who))}
            onChoose={next => {
              setRefused(null)
              onWords(next)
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
    <div ref={box} className="rule">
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
      {/* Only of the words it couldn't change. */}
      {refused === words && <span role="alert" className="desk-error">{CANT}</span>}
    </div>
  )
}

/** The words for one person: their name where it is read as them alone, else their address. Someone typed is whoever that names. */
function fromPerson({ name, email }: Suggested): PartChange {
  if (!email.includes('@')) return { part: 'from', phrases: [`from ${email}`], is: f => Boolean(f.from) }
  const id = personAt(email)
  return {
    part: 'from',
    phrases: [...(name ? [`from ${name}`] : []), `from:${email}`],
    is: f => Boolean(f.from && [id, email.toLowerCase()].some(i => f.from!.ids.includes(i)) && (f.from.label === name || f.from.label === email.toLowerCase())),
  }
}

/** Who it is from, suggested as in To. [can]: the words with them, null when they can't say it. */
function WhoFrom({ can, onChoose }: { readonly can: (who: Suggested) => string | null; readonly onChoose: (words: string) => void }) {
  const [who, setWho] = useState<readonly Suggested[]>([])
  const asking = useRef<AbortController>(undefined)
  useEffect(() => () => asking.current?.abort(), [])
  return (
    <div className="rule-from">
      <TokenField<Suggested>
        label="From"
        placeholder="Name or address"
        value={who}
        // One at a time: another takes the place of one that couldn't be.
        onChange={next => {
          const one = next.at(-1)
          setWho(one ? [one] : [])
          const words = one && can(one)
          if (words) onChoose(words)
        }}
        parse={text => (text.trim() ? [{ name: null, email: text.trim() }] : [])}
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
