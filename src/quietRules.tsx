import { useRef, useState } from 'react'
import { Button, Sheet, TextField } from '@liberation-data/desk/react'
import { write } from './accounts'
import { isAddress } from './addresses'
import { currentTime, ME, person } from './data'
import type { Thread } from './data'
import { modelDoes } from './models'
import { revisedList } from './revisedList'
import { SOURCE } from './source'
import { allThreads, sortQuiet, subscribe } from './store'
import { MODELS } from './ui'

/*
 * What keeps mail in the Inbox though it is filed for Quiet (#428). A rule is who it is from, and words its subject may
 * need; the service keeps them (GET and PUT /api/quiet-rules), sorts by them, and has Gmail file the mail so too, so the
 * person is asked first, with how many conversations that changes (`changeOf`). Made on the reader's Quiet bar, and
 * changed and removed in Settings › Quiet, their one home.
 */

export interface QuietRule {
  readonly id: string
  /** An address, or everyone at a domain: "@example.org". */
  readonly from: string
  /** Each begins a word of the subject; empty for any subject. */
  readonly subject: string
  /** When it was made, in millis. */
  readonly madeAt: number
  /** Gmail is changed too: not by one made before rules did that, until it is saved again. */
  readonly gmail?: boolean
  /** The model that suggested it from the person's own words, by name. */
  readonly suggestedBy?: string | null
  /** How many conversations it keeps in the Inbox now. */
  readonly keeps?: number
  /** How many of them Gmail is still to be told of. */
  readonly waiting?: number
}

/** The longest words the service keeps (QuietRules.kt). */
const LONGEST_SUBJECT = 200

const wordsOf = (text: string) => text.normalize('NFKD').replace(/\p{M}+/gu, '').toLowerCase().split(/[^\p{L}\p{N}]+/u).filter(Boolean)

/** Whether [rule] keeps mail from [email] about [subject]: as the service does (QuietRule.keeps), for the made-up mail. */
export function keeps(rule: QuietRule, email: string, subject: string): boolean {
  const [from, e] = [rule.from.toLowerCase(), email.toLowerCase()]
  if (from.startsWith('@') ? !(e.endsWith(from) || e.endsWith(`.${from.slice(1)}`)) : e !== from) return false
  const there = wordsOf(subject)
  return wordsOf(rule.subject).every(w => there.some(t => t.startsWith(w)))
}

/** Who a conversation in Quiet is from, whom a rule made on it is about: as the service sorts it, or in the made-up mail its newest message's sender; null where that is you, or no address. */
export function quietSender(t: Thread): { readonly name: string; readonly email: string } | null {
  const from = t.quietFrom ?? t.messages.findLast(m => !m.draft && m.from !== ME)?.from
  const who = from === undefined || from === ME ? undefined : person(from)
  return who?.email ? { name: who.name, email: who.email } : null
}

/** The made-up mail's rules, and the threads one of them keeps out of Quiet, each with that rule and why it was there: one that left the Inbox stays here until it is back. */
let made: readonly QuietRule[] = []
let out: ReadonlyMap<string, { readonly rule: string; readonly quiet: Thread['quiet'] }> = new Map()
/** Sorts the made-up mail by its rules, as the service would. */
function sort() {
  const next = new Map(out)
  const goes = new Map<string, Thread['quiet']>()
  for (const t of allThreads()) {
    const quiet = t.quiet ?? out.get(t.id)?.quiet
    // Not one moved to the Inbox by hand: it is there anyway.
    if (t.mailbox !== 'inbox' || !quiet) continue
    const who = quietSender(t)
    const rule = who && made.find(r => keeps(r, who.email, t.subject))
    if (rule) next.set(t.id, { rule: rule.id, quiet })
    else next.delete(t.id)
    goes.set(t.id, rule ? undefined : quiet)
  }
  // Before they move, which sorts again.
  out = next
  sortQuiet(t => (goes.has(t.id) ? goes.get(t.id) : t.quiet))
}
let sorting = false
/** [rules] over the made-up mail, each with how many it keeps; and sorted again as it changes: Undo of an earlier step puts a thread back as it was before them. */
function sorted(rules: readonly QuietRule[]): readonly QuietRule[] {
  made = rules
  if (!sorting && rules.length) {
    sorting = true
    subscribe(sort)
  }
  sort()
  const kept = allThreads().filter(t => t.mailbox === 'inbox').map(t => out.get(t.id)?.rule)
  return rules.map(r => ({ ...r, keeps: kept.filter(k => k === r.id).length }))
}

const list = revisedList<QuietRule>('/api/quiet-rules', 'rules', 'Your rules were changed in another window. Try again.', sorted)

export const useQuietRules = list.use
export const quietRulesNow = list.now

/** Whether [from] is one a rule can be about: an address, or everyone at a domain. */
const isSender = (from: string): boolean => isAddress(from.startsWith('@') ? `a${from}` : from)

/** A rule that keeps mail from [from], as it is made. */
export const ruleFor = (from: string): QuietRule => ({ id: crypto.randomUUID(), from, subject: '', madeAt: currentTime().getTime(), ...(SOURCE === 'service' ? { gmail: true } : {}) })

/** How many conversations a change of the rules files as Primary in Gmail, how many of those a rule keeps in the Inbox here already, and how many moved before it puts back. */
export interface GmailChange {
  readonly moves: number
  readonly kept: number
  readonly back: number
}

/** What [rules] in place of those there are would change in Gmail, to be asked about first: nothing for the made-up mail. Or an error in words. */
export async function changeOf(rules: readonly QuietRule[]): Promise<GmailChange | string> {
  if (SOURCE !== 'service') return { moves: 0, kept: 0, back: 0 }
  const res = await write(fetch, 'POST', '/api/quiet-rules/change', { rules })
  return typeof res === 'string' ? res : (res.json() as Promise<GmailChange>).catch(() => 'Mail couldn’t reach its service.')
}

const conversations = (n: number) => (n === 1 ? '1 conversation' : `${n} conversations`)

/** What the person can take back of a rule, and what not. */
const TAKEN_BACK = 'If you remove the rule, Mail puts back what it moved in Gmail. Gmail may also learn from the move, and Mail can’t undo that.'

/** What is asked before a rule is made, for mail [of] a kind, that does [moves] and [kept]. */
export const askWords = ({ moves, kept }: Pick<GmailChange, 'moves' | 'kept'>, of = 'from this address'): string =>
  `${moves > kept ? `${conversations(moves - kept)} in Quiet will move to the Inbox, and later mail ${of} will go there too` : `Later mail ${of} will go to the Inbox`}. Gmail changes too: it will file this mail as Primary${kept ? `, and ${conversations(kept)} that ${kept === 1 ? 'is' : 'are'} in the Inbox already by another rule` : ''}. ${TAKEN_BACK}`

/** What saving an edited rule does, before it is done. Of Gmail: a rule made before they changed it has moved the mail here already. */
const savingWords = ({ moves, back }: GmailChange): string =>
  `In Gmail, saving this ${[moves && `files ${conversations(moves)} as Primary, so in the Inbox here`, back && `puts ${conversations(back)} back where Gmail had ${back === 1 ? 'it' : 'them'}`].filter(Boolean).join(', and ')}.`

/** [rule] in a sentence. */
export const ruleWords = ({ from, subject }: QuietRule): string =>
  `Keep mail from ${from.startsWith('@') ? `anyone at ${from.slice(1)}` : from}${subject ? ` with “${subject}” in the subject` : ''} in the Inbox`

const countWords = (n: number) => `${conversations(n)} in the Inbox now`
const dayWords = (at: number) => new Date(at).toLocaleDateString(undefined, { day: 'numeric', month: 'long', year: 'numeric' })

/** Settings › Quiet: why mail is there, and the rules that keep some of it out. */
export function QuietRulesSettings() {
  const [rules, save, { back }] = useQuietRules()
  const [editing, setEditing] = useState<QuietRule | null>(null)
  const [error, setError] = useState<string | null>(null)
  const withRule = (changed: QuietRule) => (rules ?? []).map(r => (r.id === changed.id ? changed : r))
  const without = (id: string) => (rules ?? []).filter(r => r.id !== id)
  return (
    <div className="settings-rows">
      <p className="desk-text-small desk-text-muted">
        {modelDoes('quiet') ? `${MODELS.quiet} finds newsletters and notifications` : 'Gmail files newsletters and notifications'}, and Mail keeps them in Quiet. A rule keeps some of them in your Inbox
        instead.{SOURCE === 'service' && ` Rules change Gmail too: it files that mail as Primary. ${TAKEN_BACK}`}
      </p>
      {typeof back === 'number' && back > 0 && <span role="status" className="desk-text-small">{back === 1 ? '1 conversation has' : `${back} conversations have`} still to be put back in Gmail.</span>}
      {rules?.length === 0 && <p>No rules yet. To make one, open a conversation in Quiet and choose Always keep in Inbox.</p>}
      {rules && rules.length > 0 && (
        <ul className="quiet-rules" aria-label="Rules">
          {rules.map(r => (
            <li key={r.id}>
              <div className="quiet-rule">
                <span>{ruleWords(r)}</span>
                <span className="desk-text-small desk-text-muted">
                  {countWords(r.keeps ?? 0)} · Made on {dayWords(r.madeAt)}, {r.suggestedBy ? `suggested by ${r.suggestedBy} from your words` : 'from a conversation in Quiet'}
                </span>
                {SOURCE === 'service' && (
                  <span className="desk-text-small desk-text-muted">
                    {!r.gmail ? 'In Mail only. Edit and save it to change Gmail too.' : r.waiting ? `Changes Gmail too: ${conversations(r.waiting)} still to go` : 'Changes Gmail too'}
                  </span>
                )}
              </div>
              <div className="quiet-rule-actions">
                <Button size="small" aria-label={`Edit: ${ruleWords(r)}`} onClick={() => { setError(null); setEditing(r) }}>Edit…</Button>
                <Button
                  size="small"
                  aria-label={`Remove: ${ruleWords(r)}`}
                  onClick={e => {
                    // The keyboard goes to the rule after it, or before it, rather than nowhere.
                    const li = e.currentTarget.closest('li')!
                    const next = (li.nextElementSibling ?? li.previousElementSibling)?.querySelector<HTMLElement>('button:last-of-type')
                    ;(next ?? li.closest<HTMLElement>('[tabindex], dialog, [role="dialog"]'))?.focus()
                    void save(without(r.id)).then(setError)
                  }}
                >
                  Remove
                </Button>
              </div>
            </li>
          ))}
        </ul>
      )}
      {error && <p role="alert" className="signin-status bad">{error}</p>}
      {editing && (
        <QuietRuleSheet
          rules={[editing]}
          onAsk={([changed]) => changeOf(withRule(changed!))}
          onSave={([changed]) => save(withRule(changed!))}
          onDone={() => setEditing(null)}
        />
      )}
    </div>
  )
}

/** Rules a [model] made of what a person said (#428), one for each kind of mail, and what they would [change]. */
export interface SuggestedRules {
  readonly rules: readonly QuietRule[]
  readonly model: string
  readonly change: GmailChange
}

/**
 * Changes [rules], one but where more were [suggested], all from one sender: whom they are about, and the words the
 * subject needs for each. Where that changes Gmail ([onAsk]), Save says how much first, and does it when pressed again.
 * Those suggested aren't made yet: what they change is said from the start, and again once they are edited.
 */
export function QuietRuleSheet({ rules, suggested, onAsk, onSave, onDone }: { readonly rules: readonly QuietRule[]; readonly suggested?: SuggestedRules; readonly onAsk: (rules: readonly QuietRule[]) => Promise<GmailChange | string>; readonly onSave: (rules: readonly QuietRule[]) => Promise<string | null>; readonly onDone: () => void }) {
  const [from, setFrom] = useState(rules[0]!.from)
  const [subjects, setSubjects] = useState(rules.map(r => r.subject))
  const [busy, setBusy] = useState(false)
  const [tried, setTried] = useState(false)
  const [asked, setAsked] = useState<GmailChange | null>(suggested?.change ?? null)
  // What is typed while the service counts is asked about in its turn.
  const edits = useRef(0)
  const edited = () => {
    edits.current++
    setAsked(null)
  }
  const [error, setError] = useState<string | null>(null)
  const bad = !isSender(from.trim())
  // Only marks would be no word to look for.
  const noWord = (subject: string) => Boolean(subject.trim()) && !wordsOf(subject).length
  const wordless = subjects.findIndex(noWord)
  // Of several, one left empty is left out: it would keep any subject, and the others say nothing then.
  const named = subjects.some(s => s.trim())
  const save = async () => {
    setTried(true)
    if (bad || wordless >= 0 || busy) return
    setBusy(true)
    setError(null)
    const changed = rules
      .map((r, i) => ({ ...r, from: from.trim().toLowerCase(), subject: subjects[i]!.trim(), ...(SOURCE === 'service' ? { gmail: true } : {}) }))
      .filter((r, i) => (named ? r.subject : i === 0))
    const at = edits.current
    const change = asked ?? (await onAsk(changed))
    if (at !== edits.current) return setBusy(false)
    if (typeof change === 'string' || (!asked && (suggested || change.moves || change.back))) {
      setBusy(false)
      return typeof change === 'string' ? setError(change) : setAsked(change)
    }
    const failed = await onSave(changed)
    setBusy(false)
    if (!failed) return onDone()
    setError(failed)
    // The rules may be others by now: counted again before the next try.
    setAsked(null)
  }
  return (
    <Sheet
      open
      onDismiss={() => !busy && onDone()}
      title={suggested ? 'Check the suggested rule' : 'Edit rule'}
      description={suggested ? `${suggested.model} suggested this from your words. It can be wrong, so check it: nothing changes until you say yes.` : 'Mail that matches stays in the Inbox, not in Quiet.'}
      actions={
        <>
          <Button onClick={onDone} disabled={busy}>Cancel</Button>
          <Button intent="default" type="submit" form="quiet-rule" disabled={busy}>{suggested ? (asked ? 'Always keep in Inbox' : 'Check again') : asked ? 'Save and change Gmail' : 'Save'}</Button>
        </>
      }
    >
      <form
        id="quiet-rule"
        className="desk-fields"
        noValidate
        onSubmit={e => {
          e.preventDefault()
          // To the field whose error it is, which is read with it.
          if (bad || wordless >= 0) e.currentTarget.querySelectorAll('input')[bad ? 0 : wordless + 1]?.focus()
          void save()
        }}
      >
        {/* Above the fields, as it is what is said yes to: in view in a low window, or with large text. */}
        {suggested && SOURCE === 'service' && <span role="status">{asked ? askWords(asked, 'that matches') : 'Changed. Check again to see what it does.'}</span>}
        <TextField
          label="From"
          help="An address, or everyone at a domain, such as @example.org."
          value={from}
          onChange={e => {
            edited()
            setFrom(e.target.value)
          }}
          error={tried && bad ? 'Type a whole address, or a domain such as @example.org.' : undefined}
        />
        {subjects.map((subject, i) => (
          <TextField
            key={rules[i]!.id}
            label={i ? 'Or subject has' : 'Subject has'}
            placeholder={named && subjects.length > 1 ? undefined : 'Any subject'}
            help={i ? undefined : `Every word has to be in the subject. ${subjects.length > 1 ? 'One left empty is left out.' : 'Leave it empty for any.'}`}
            maxLength={LONGEST_SUBJECT}
            value={subject}
            onChange={e => {
              edited()
              setSubjects(subjects.map((s, at) => (at === i ? e.target.value : s)))
            }}
            error={tried && noWord(subject) ? 'Type a word to look for in the subject.' : undefined}
          />
        ))}
        {!suggested && <span role="status">{asked && savingWords(asked)}</span>}
        {error && <p role="alert" className="signin-status bad">{error}</p>}
      </form>
    </Sheet>
  )
}
