import { useEffect, useRef, useState } from 'react'
import { Button, Sheet, TextField } from '@liberation-data/desk/react'
import { write } from './accounts'
import { fetchModels, jobModelName, modelName } from './models'
import type { ModelsStatus } from './models'
import { changeOf, quietRulesNow, quietSender, ruleFor } from './quietRules'
import type { SuggestedRules } from './quietRules'
import { SOURCE } from './source'
import { allThreads } from './store'
import type { Thread } from './data'

/*
 * What Quiet got wrong, said in the person's own words (#428): a local model on this computer reads them, and Mail shows
 * the rule it makes of them, to be checked, changed and said yes to (QuietRuleSheet). Nothing is kept before that. Offered
 * only while the model is there to read them.
 */

/** The longest the service reads (RuleInWords.LONGEST). */
const LONGEST_SAID = 500

/** The model that would read the words, by name; null while there is none to. */
const reader = (s: ModelsStatus | null): string | null => {
  const r = s?.state === 'running' ? s.roles.find(r => r.role === 'summary' && r.available) : undefined
  return r ? modelName(r) : null
}

/** As last heard, so that the button is there with the next conversation at once. */
let known: string | null = null

/** The model that reads what is said, by name, or null: asked for as each conversation in Quiet ([thread], its id) is shown. */
export function useWordsReader(thread?: string): string | null {
  const [name, setName] = useState(SOURCE === 'service' ? known : jobModelName('summary'))
  useEffect(() => {
    if (SOURCE !== 'service') return
    let live = true
    void fetchModels(false).then(s => {
      known = reader(s)
      if (live) setName(known)
    })
    return () => {
      live = false
    }
  }, [thread])
  return name
}

/** What the model made of the words: rules to show, or why there are none (RuleInWords.Suggestion). */
interface Suggestion {
  readonly answer: 'rule' | 'which' | 'stay' | 'others' | 'else'
  readonly rules: readonly { readonly from: string; readonly subject: string }[]
  readonly model: string
}

/** The made-up mail's: the words of its subjects that are said, else all of the sender's mail. */
function standIn(said: string, email: string): Suggestion {
  const words = (s: string) => s.toLowerCase().split(/[^\p{L}\p{N}]+/u).filter(w => w.length > 3)
  const subjects = allThreads().filter(t => t.quiet && quietSender(t)?.email === email).flatMap(t => words(t.subject))
  const kinds = [...new Set(words(said).map(w => w.replace(/s$/, '')).filter(w => subjects.some(s => s.startsWith(w))))].slice(0, 3)
  const answer = kinds.length || said.trim().split(/\s+/).length > 2 ? 'rule' : 'which'
  return { answer, rules: answer === 'which' ? [] : (kinds.length ? kinds : ['']).map(subject => ({ from: email.toLowerCase(), subject })), model: jobModelName('summary') }
}

async function suggest(t: Thread, email: string, said: string): Promise<Suggestion | string> {
  if (SOURCE !== 'service') return standIn(said, email)
  const res = await write(fetch, 'POST', '/api/quiet-rules/suggest', { threads: t.members ?? [t.id], said })
  return typeof res === 'string' ? res : (res.json() as Promise<Suggestion>).catch(() => 'Mail couldn’t reach its service.')
}

/** What is said where the words make no rule: a question back, or what a rule can't do. */
const answerWords = (answer: Exclude<Suggestion['answer'], 'rule'>, who: string): string =>
  ({
    which: `Which mail from ${who} do you want in the Inbox? Say all of it, or name a kind, such as the receipts.`,
    stay: 'It stays in Quiet, so there is nothing to change.',
    others: `A rule made here is about mail from ${who}. For someone else’s mail, open one of their conversations in Quiet.`,
    else: `Mail can only make a rule here that keeps mail from ${who} in the Inbox: all of it, or a kind you name.`,
  })[answer]

/** Asks what is wrong with [thread] being in Quiet; [onSuggest] is given the rules made of the answer. */
export function TellMailSheet({ thread, model, onSuggest, onDone }: { readonly thread: Thread; readonly model: string; readonly onSuggest: (suggested: SuggestedRules) => void; readonly onDone: () => void }) {
  const [said, setSaid] = useState('')
  const [busy, setBusy] = useState(false)
  const [tried, setTried] = useState(false)
  const [answer, setAnswer] = useState<string | null>(null)
  const [error, setError] = useState<string | null>(null)
  // Cancelled while the model reads, its answer opens nothing.
  const open = useRef(false)
  useEffect(() => {
    open.current = true
    return () => {
      open.current = false
    }
  }, [])
  const sender = quietSender(thread)
  const who = sender?.name || sender?.email || 'this sender'
  const ask = async () => {
    setTried(true)
    if (!said.trim() || busy || !sender) return
    setBusy(true)
    setAnswer(null)
    setError(null)
    const got = await suggest(thread, sender.email, said.trim())
    const isMade = (r: Suggestion['rules'][number]) => quietRulesNow().some(k => k.from === r.from && k.subject.toLowerCase() === r.subject.toLowerCase())
    const rules = typeof got === 'string' ? [] : got.rules.filter(r => !isMade(r)).map(r => ({ ...ruleFor(r.from), subject: r.subject, suggestedBy: got.model }))
    const change = rules.length ? await changeOf([...quietRulesNow(), ...rules]) : null
    if (!open.current) return
    setBusy(false)
    if (typeof got === 'string') setError(got)
    else if (typeof change === 'string') setError(change)
    else if (change) onSuggest({ rules, model: got.model, change })
    else if (got.rules.length) setAnswer('There is a rule for that already, in Settings › Quiet.')
    else setAnswer(answerWords(got.answer === 'rule' ? 'which' : got.answer, who))
  }
  return (
    <Sheet
      open
      onDismiss={onDone}
      title="Tell Mail what’s wrong"
      description={`${model} reads your words on this computer and suggests a rule for mail from ${who}. You check it before anything changes.`}
      actions={
        <>
          <Button onClick={onDone}>Cancel</Button>
          <Button intent="default" type="submit" form="tell-mail" disabled={busy}>Suggest a rule</Button>
        </>
      }
    >
      <form
        id="tell-mail"
        className="desk-fields"
        noValidate
        onSubmit={e => {
          e.preventDefault()
          if (!said.trim()) e.currentTarget.querySelector('input')?.focus()
          void ask()
        }}
      >
        <TextField
          label="What should Quiet do instead?"
          help="In your own words, such as: I need the receipts, the rest can stay."
          maxLength={LONGEST_SAID}
          value={said}
          onChange={e => setSaid(e.target.value)}
          error={tried && !said.trim() ? 'Say what is wrong first.' : undefined}
        />
        <span role="status">{busy ? `${model} is reading…` : answer}</span>
        {error && <p role="alert" className="signin-status bad">{error}</p>}
      </form>
    </Sheet>
  )
}
