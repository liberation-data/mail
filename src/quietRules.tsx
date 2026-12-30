import { useState } from 'react'
import { Button, Sheet, TextField } from '@liberation-data/desk/react'
import { isAddress } from './addresses'
import { currentTime, ME, person } from './data'
import type { Thread } from './data'
import { isFieldKey } from './mailHtml'
import { modelDoes } from './models'
import { revisedList } from './revisedList'
import { allThreads, sortQuiet, subscribe } from './store'
import { MODELS } from './ui'

/*
 * What keeps mail in the Inbox though it is filed for Quiet (#428). A rule is who it is from, and words its subject may
 * need; the service keeps them (GET and PUT /api/quiet-rules) and sorts by them, in Mail alone: Gmail isn't told. Made on
 * the reader's Quiet bar, and changed and removed in Settings › Quiet, their one home.
 */

export interface QuietRule {
  readonly id: string
  /** An address, or everyone at a domain: "@example.org". */
  readonly from: string
  /** Each begins a word of the subject; empty for any subject. */
  readonly subject: string
  /** When it was made, in millis. */
  readonly madeAt: number
  /** How many conversations it keeps in the Inbox now. */
  readonly keeps?: number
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
export const ruleFor = (from: string): QuietRule => ({ id: crypto.randomUUID(), from, subject: '', madeAt: currentTime().getTime() })

/** [rule] in a sentence. */
export const ruleWords = ({ from, subject }: QuietRule): string =>
  `Keep mail from ${from.startsWith('@') ? `anyone at ${from.slice(1)}` : from}${subject ? ` with “${subject}” in the subject` : ''} in the Inbox`

const countWords = (n: number) => (n === 1 ? '1 conversation in the Inbox now' : `${n} conversations in the Inbox now`)
const dayWords = (at: number) => new Date(at).toLocaleDateString(undefined, { day: 'numeric', month: 'long', year: 'numeric' })

/** Settings › Quiet: why mail is there, and the rules that keep some of it out. */
export function QuietRulesSettings() {
  const [rules, save] = useQuietRules()
  const [editing, setEditing] = useState<QuietRule | null>(null)
  const [error, setError] = useState<string | null>(null)
  const without = (id: string) => (rules ?? []).filter(r => r.id !== id)
  return (
    <div className="settings-rows">
      <p className="desk-text-small desk-text-muted">
        {modelDoes('quiet') ? `${MODELS.quiet}, on this computer, finds newsletters and notifications` : 'Gmail files newsletters and notifications'}, and Mail keeps them in Quiet. A rule keeps some of them in your Inbox
        instead. Rules work in Mail only: nothing changes in Gmail.
      </p>
      {rules?.length === 0 && <p>No rules yet. To make one, open a conversation in Quiet and choose Always keep in Inbox.</p>}
      {rules && rules.length > 0 && (
        <ul className="quiet-rules" aria-label="Rules">
          {rules.map(r => (
            <li key={r.id}>
              <div className="quiet-rule">
                <span>{ruleWords(r)}</span>
                <span className="desk-text-small desk-text-muted">
                  {countWords(r.keeps ?? 0)} · Made on {dayWords(r.madeAt)}, from a conversation in Quiet
                </span>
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
          rule={editing}
          onSave={changed => save((rules ?? []).map(r => (r.id === changed.id ? changed : r)))}
          onDone={() => setEditing(null)}
        />
      )}
    </div>
  )
}

/** Changes [rule]: whom it is about, and the words its subject needs. */
function QuietRuleSheet({ rule, onSave, onDone }: { readonly rule: QuietRule; readonly onSave: (rule: QuietRule) => Promise<string | null>; readonly onDone: () => void }) {
  const [from, setFrom] = useState(rule.from)
  const [subject, setSubject] = useState(rule.subject)
  const [busy, setBusy] = useState(false)
  const [tried, setTried] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const bad = !isSender(from.trim())
  // Only marks would be no word to look for.
  const noWord = Boolean(subject.trim()) && !wordsOf(subject).length
  const save = async () => {
    setTried(true)
    if (bad || noWord || busy) return
    setBusy(true)
    setError(null)
    const failed = await onSave({ ...rule, from: from.trim().toLowerCase(), subject: subject.trim() })
    setBusy(false)
    if (failed) setError(failed)
    else onDone()
  }
  return (
    <Sheet
      open
      onDismiss={() => !busy && onDone()}
      title="Edit rule"
      description="Mail that matches stays in the Inbox, not in Quiet."
      actions={
        <>
          <Button onClick={onDone} disabled={busy}>Cancel</Button>
          <Button intent="default" type="submit" form="quiet-rule" disabled={busy}>Save</Button>
        </>
      }
    >
      <form
        id="quiet-rule"
        className="desk-fields"
        noValidate
        onKeyDown={e => isFieldKey(e) && e.stopPropagation()}
        onSubmit={e => {
          e.preventDefault()
          // To the field whose error it is, which is read with it.
          if (bad || noWord) e.currentTarget.querySelectorAll('input')[bad ? 0 : 1]?.focus()
          void save()
        }}
      >
        <TextField
          label="From"
          help="An address, or everyone at a domain, such as @example.org."
          value={from}
          onChange={e => setFrom(e.target.value)}
          error={tried && bad ? 'Type a whole address, or a domain such as @example.org.' : undefined}
        />
        <TextField label="Subject has" placeholder="Any subject" help="Every word has to be in the subject. Leave it empty for any." maxLength={LONGEST_SUBJECT} value={subject} onChange={e => setSubject(e.target.value)} error={tried && noWord ? 'Type a word to look for in the subject.' : undefined} />
        {error && <p role="alert" className="signin-status bad">{error}</p>}
      </form>
    </Sheet>
  )
}
