// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import type { Thread } from './data'
import { keeps, quietSender, ruleWords } from './quietRules'
import type { QuietRule } from './quietRules'
import { reachesNothingBehind } from './sheetTesting'
import { allThreads, replaceThreads } from './store'
import { THREADS } from './data'

/* Rules that keep mail in the Inbox though it is filed for Quiet (#428). */

const rule = (from: string, subject = ''): QuietRule => ({ id: from, from, subject, madeAt: 0 })

describe('a rule', () => {
  it('is one address, or everyone at a domain and under it', () => {
    expect(keeps(rule('ada@example.org'), 'Ada@Example.org', '')).toBe(true)
    expect(keeps(rule('ada@example.org'), 'xada@example.org', '')).toBe(false)
    for (const e of ['a@shop.example', 'a@mail.shop.example']) expect(keeps(rule('@shop.example'), e, ''), e).toBe(true)
    for (const e of ['a@myshop.example', 'a@shop.example.org']) expect(keeps(rule('@shop.example'), e, ''), e).toBe(false)
  })

  it('may need words, each the start of one in the subject, whatever their case and accents', () => {
    const r = rule('@shop.example', 'café order')
    expect(keeps(r, 'a@shop.example', 'Orders at the Cafe')).toBe(true)
    expect(keeps(r, 'a@shop.example', 'Reorder, cafe')).toBe(false)
  })

  it('says itself in a sentence', () => {
    expect(ruleWords(rule('ada@example.org'))).toBe('Keep mail from ada@example.org in the Inbox')
    expect(ruleWords(rule('@example.org', 'receipt'))).toBe('Keep mail from anyone at example.org with “receipt” in the subject in the Inbox')
  })

  it('is about whoever wrote last, not you', () => {
    const t = (...from: string[]) => ({ messages: from.map(f => ({ from: f })) }) as unknown as Thread
    expect(quietSender(t('tess', 'noah', 'me'))?.email).toBe('noah@northwind.example')
    expect(quietSender(t('me'))).toBeNull()
    // Real mail: as the service sorts it, by its newest message still in the Inbox.
    expect(quietSender({ ...t('tess', 'noah'), quietFrom: 'tess' })?.email).toBe('tess@harbourside.example')
    expect(quietSender({ ...t('tess'), quietFrom: 'me' })).toBeNull()
  })
})

const mailbox = (name: RegExp) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name }))
const quiet = () => allThreads().filter(t => t.quiet && t.mailbox === 'inbox').map(t => t.id)
const rules = () => within(screen.getByRole('list', { name: 'Rules' })).getAllByRole('listitem')
const showSettings = async () => {
  fireEvent.keyDown(document.body, { key: ',', code: 'Comma', ctrlKey: true })
  // Settings’ own, not the mailbox behind it.
  const places = screen.getByRole('navigation', { name: 'Mailboxes' })
  fireEvent.click(await waitFor(() => screen.getAllByRole('button', { name: 'Quiet' }).find(b => !places.contains(b)) ?? Promise.reject(new Error('no Quiet in Settings'))))
}

describe('Always keep in Inbox, in the made-up mail', () => {
  beforeEach(() => {
    render(<App />)
    act(() => desk.focus('mail'))
  })
  afterEach(cleanup)

  const always = async (id: string) => {
    mailbox(/^Quiet/)
    fireEvent.click(document.getElementById(`row-${id}`)!)
    fireEvent.click(within(screen.getByRole('group', { name: 'Quiet' })).getByRole('button', { name: 'Always keep in Inbox' }))
    await waitFor(() => expect(quiet()).not.toContain(id))
  }

  it('keeps the sender’s mail there, the keyboard in the list, and Undo takes the rule back', async () => {
    const before = quiet()
    expect(before).toContain('t-trip')
    await always('t-trip')
    expect(document.activeElement).toBe(screen.getByRole('listbox'))
    expect(await screen.findByText(/^Mail from .+ stays in your Inbox\.$/)).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    await waitFor(() => expect(quiet()).toEqual(before))
  })

  it('is counted afresh as Settings opens', async () => {
    const { undo, moveTo } = await import('./store')
    const before = quiet()
    await always('t-trip')
    act(() => void moveTo(['t-trip'], 'archive'))
    await showSettings()
    await waitFor(() => expect(rules()[0]!.textContent).toContain('0 conversations in the Inbox now'))
    act(() => void undo())
    fireEvent.click(within(rules()[0]!).getByRole('button', { name: /^Remove/ }))
    await waitFor(() => expect(quiet()).toEqual(before))
  })

  it('is listed in Settings › Quiet, edited there and removed', async () => {
    const before = quiet()
    await always('t-trip')
    await showSettings()
    expect(rules()).toHaveLength(1)
    expect(rules()[0]!.textContent).toMatch(/^Keep mail from .+@.+ in the Inbox1 conversation in the Inbox now · Made on .*2026/)
    fireEvent.click(within(rules()[0]!).getByRole('button', { name: /^Edit/ }))
    const [from, subject] = [screen.getByLabelText<HTMLInputElement>('From'), screen.getByLabelText<HTMLInputElement>('Subject has')]
    const domain = from.value.slice(from.value.indexOf('@'))
    // A message is shown in the mail behind Settings: the fields' keys stay theirs, and none of the sheet's reach it (#770).
    expect(screen.getAllByRole('option', { hidden: true }).some(o => o.getAttribute('aria-selected') === 'true')).toBe(true)
    const behind = () => [allThreads().map(x => [x.id, x.mailbox, x.flagged, x.unread, x.quiet]), desk.getState().stack]
    const was = JSON.stringify(behind())
    for (const field of [from, subject]) {
      act(() => field.focus())
      for (const key of ['a', 'Backspace']) expect(fireEvent.keyDown(field, { key, ctrlKey: true })).toBe(true)
    }
    expect(JSON.stringify(behind())).toBe(was)
    await reachesNothingBehind(screen.getByRole('dialog', { name: 'Edit rule' }), behind)
    fireEvent.change(from, { target: { value: 'nobody' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(document.activeElement).toBe(from)
    expect(screen.getByText(/^Type a whole address/)).toBeTruthy()
    fireEvent.change(from, { target: { value: domain } })
    fireEvent.change(subject, { target: { value: '?!' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    expect(document.activeElement).toBe(subject)
    // Words its subject hasn't: it goes back to Quiet.
    fireEvent.change(subject, { target: { value: 'invoice' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(screen.queryByLabelText('Subject has')).toBeNull())
    expect(rules()[0]!.textContent).toContain(`anyone at ${domain.slice(1)} with “invoice” in the subject in the Inbox0 conversations`)
    expect(quiet()).toEqual(before)
    fireEvent.click(within(rules()[0]!).getByRole('button', { name: /^Remove/ }))
    expect(await screen.findByText(/^No rules yet\./)).toBeTruthy()
    // Not nowhere: Settings is still what the keyboard is in.
    expect(document.activeElement).not.toBe(document.body)
  })
})

describe('Always keep in Inbox and the other steps, in the made-up mail', () => {
  const t = (id: string, from: string): Thread => ({ id, subject: id, mailbox: 'inbox', quiet: 'newsletter', unread: false, flagged: false, messages: [{ id: `${id}:1`, from, to: ['me'], at: '2026-12-14T02:00:00.000Z', body: 'Hello.' }] })
  const press = (name: string) => fireEvent.click(within(screen.getByRole('group', { name: 'Quiet' })).getByRole('button', { name }))
  const undoKey = () => fireEvent.keyDown(document.activeElement ?? document.body, { key: 'z', code: 'KeyZ', ctrlKey: true })
  const chosen = () => screen.getAllByRole('option').filter(o => o.getAttribute('aria-selected') === 'true').map(o => o.id)

  beforeEach(() => {
    replaceThreads([t('a', 'tess'), t('b', 'tess'), t('c', 'noah'), t('d', 'tess')])
    render(<App />)
    act(() => desk.focus('mail'))
    mailbox(/^Quiet/)
  })
  afterEach(() => {
    cleanup()
    replaceThreads(THREADS)
  })
  const choose = (id: string) => fireEvent.click(document.getElementById(`row-${id}`)!)

  it('goes on to the next that stays, not one that goes with it', async () => {
    choose('a')
    press('Always keep in Inbox')
    await waitFor(() => expect(quiet()).toEqual(['c']))
    expect(chosen()).toEqual(['row-c'])
    undoKey()
    await waitFor(() => expect(quiet()).toHaveLength(4))
  })

  it('Edit › Undo takes the rule back first, then the step before it, each toast going with it', async () => {
    choose('c')
    press('Move to Inbox')
    choose('a')
    press('Always keep in Inbox')
    await screen.findByText(/stays in your Inbox/)
    undoKey()
    await waitFor(() => expect(quiet()).toEqual(['a', 'b', 'd']))
    await waitFor(() => expect(screen.queryByText(/stays in your Inbox/)).toBeNull())
    undoKey()
    expect(quiet()).toEqual(['a', 'b', 'c', 'd'])
  })

  it('a conversation an Undo brings back is sorted by the rules there are by then', async () => {
    const { undo, moveTo } = await import('./store')
    const { quietRulesNow } = await import('./quietRules')
    choose('b')
    press('Move to Inbox')
    choose('a')
    press('Always keep in Inbox')
    await screen.findByText(/stays in your Inbox/)
    act(() => void moveTo(['d'], 'archive'))
    await showSettings()
    fireEvent.click(within(rules()[0]!).getByRole('button', { name: /^Remove/ }))
    await waitFor(() => expect(quietRulesNow()).toEqual([]))
    act(() => void undo())
    // Archived while a rule kept it, back once it is gone: in Quiet, as it was filed.
    expect(quiet()).toEqual(['a', 'c', 'd'])
  })

  it('one archived before a rule was about it is in the Inbox once Undo brings it back', async () => {
    const { undo, moveTo } = await import('./store')
    choose('c')
    press('Always keep in Inbox')
    await screen.findByText(/stays in your Inbox/)
    act(() => void moveTo(['b'], 'archive'))
    await showSettings()
    fireEvent.click(within(rules()[0]!).getByRole('button', { name: /^Edit/ }))
    fireEvent.change(screen.getByLabelText('From'), { target: { value: 'tess@harbourside.example' } })
    fireEvent.click(screen.getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(quiet()).toEqual(['c']))
    act(() => void undo())
    expect(quiet()).toEqual(['c'])
    expect(allThreads().find(x => x.id === 'b')!.mailbox).toBe('inbox')
  })
})

describe('Always keep in Inbox, with the service', () => {
  let kept: { rev: number; rules: QuietRule[] }
  let refuse: boolean
  let change: { moves: number; back: number; kept: number } | null
  let asked: { rules: QuietRule[] }[]
  let app: typeof import('./app')
  let store: typeof import('./store')
  const put = vi.fn()

  beforeEach(async () => {
    kept = { rev: 3, rules: [] }
    refuse = false
    change = { moves: 2, back: 0, kept: 0 }
    asked = []
    put.mockClear()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('fetch', async (input: string, init?: RequestInit) => {
      if (String(input) === '/api/quiet-rules/change') {
        asked.push(JSON.parse(init!.body as string) as { rules: QuietRule[] })
        return change ? Response.json(change) : Response.json({ error: 'Not now.' }, { status: 500 })
      }
      if (String(input) !== '/api/quiet-rules') return new Response('{}', { status: 503 })
      if (init?.method !== 'PUT') return Response.json(kept)
      const body = JSON.parse(init.body as string) as typeof kept
      put(body)
      if (refuse || body.rev !== kept.rev) return Response.json(kept, { status: 409 })
      kept = { rev: kept.rev + 1, rules: body.rules.map(r => ({ ...r, keeps: 2 })) }
      return Response.json(kept)
    })
    vi.resetModules()
    app = await import('./app')
    store = await import('./store')
    const { addPeople } = await import('./data')
    addPeople([{ id: 'news@shop.example', name: 'The Shop', email: 'news@shop.example', hue: 10 }])
    const t = (id: string): Thread => ({ id, subject: id, mailbox: 'inbox', quiet: 'newsletter', unread: false, flagged: false, messages: [{ id: `${id}:1`, from: 'news@shop.example', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: 'Hello.' }] })
    store.replaceThreads([t('q'), t('r'), { ...t('s'), quietFrom: 'tess' }])
    render(<app.App />)
    act(() => app.desk.focus('mail'))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllEnvs()
    vi.unstubAllGlobals()
    vi.resetModules()
  })

  const choose = async () => {
    mailbox(/^Quiet/)
    fireEvent.click(await waitFor(() => document.getElementById('row-q')!))
    return screen.findByRole('button', { name: 'Always keep in Inbox…' })
  }
  const question = () => screen.findByRole('alertdialog', { name: 'Always keep mail from news@shop.example in the Inbox?' })
  /** Asked, and yes. */
  const always = async () => {
    fireEvent.click(await choose())
    fireEvent.click(within(await question()).getByRole('button', { name: 'Always keep in Inbox' }))
  }

  it('asks first, with how many conversations it changes in Gmail, and does nothing on Cancel', async () => {
    fireEvent.click(await choose())
    const alert = await question()
    expect(alert.textContent).toContain('2 conversations in Quiet will move to the Inbox')
    expect(alert.textContent).toContain('Gmail changes too')
    expect(alert.textContent).toContain('Mail can’t undo that')
    expect(asked[0]!.rules).toMatchObject([{ from: 'news@shop.example', gmail: true }])
    fireEvent.click(within(alert).getByRole('button', { name: 'Cancel' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
    expect(put).not.toHaveBeenCalled()
    expect(store.allThreads().filter(t => t.quiet).map(t => t.id)).toEqual(['q', 'r', 's'])
  })

  it('says apart how many a rule keeps in the Inbox already', async () => {
    change = { moves: 3, kept: 1, back: 0 }
    fireEvent.click(await choose())
    const alert = await question()
    expect(alert.textContent).toContain('2 conversations in Quiet will move to the Inbox, and later mail from this address will go there too.')
    expect(alert.textContent).toContain('it will file this mail as Primary, and 1 conversation that is in the Inbox already by another rule.')
  })

  it('doesn’t say any will move when none in Quiet does', async () => {
    change = { moves: 2, kept: 2, back: 0 }
    fireEvent.click(await choose())
    const alert = await question()
    expect(alert.textContent).toContain('Later mail from this address will go to the Inbox. Gmail changes too: it will file this mail as Primary, and 2 conversations that are in the Inbox already by another rule.')
    expect(alert.textContent).not.toContain('will move')
  })

  it('makes no rule when it can’t say how many', async () => {
    change = null
    fireEvent.click(await choose())
    expect(await screen.findByText('Not now.')).toBeTruthy()
    expect(screen.queryByRole('alertdialog')).toBeNull()
    expect(put).not.toHaveBeenCalled()
  })

  it('an edit says what it changes in Gmail before it is saved, and again once more is typed', async () => {
    kept = { rev: 1, rules: [{ ...rule('news@shop.example'), keeps: 2 }] }
    await showSettings()
    // Made when rules were Mail's alone.
    await waitFor(() => expect(rules()[0]!.textContent).toContain('In Mail only. Edit and save it to change Gmail too.'))
    fireEvent.click(within(rules()[0]!).getByRole('button', { name: /^Edit/ }))
    const sheet = screen.getByRole('dialog', { name: 'Edit rule' })
    const save = (name: string) => fireEvent.click(within(sheet).getByRole('button', { name }))
    change = { moves: 1, back: 3, kept: 0 }
    save('Save')
    await waitFor(() => expect(sheet.textContent).toContain('In Gmail, saving this files 1 conversation as Primary, so in the Inbox here, and puts 3 conversations back where Gmail had them.'))
    expect(put).not.toHaveBeenCalled()
    fireEvent.change(within(sheet).getByLabelText('Subject has'), { target: { value: 'receipt' } })
    expect(sheet.textContent).not.toContain('In Gmail, saving this')
    save('Save')
    await waitFor(() => within(sheet).getByRole('button', { name: 'Save and change Gmail' }))
    expect(asked.at(-1)!.rules).toMatchObject([{ subject: 'receipt', gmail: true }])
    save('Save and change Gmail')
    await waitFor(() => expect(put).toHaveBeenCalledTimes(1))
    expect(put.mock.calls[0]![0]).toMatchObject({ rules: [{ subject: 'receipt', gmail: true }] })
    await waitFor(() => expect(rules()[0]!.textContent).toContain('Changes Gmail too'))
  })

  it('refused over another window’s change, an edit is counted again before it is saved', async () => {
    kept = { rev: 1, rules: [rule('news@shop.example')] }
    await showSettings()
    fireEvent.click(await screen.findByRole('button', { name: /^Edit/ }))
    const sheet = screen.getByRole('dialog', { name: 'Edit rule' })
    fireEvent.click(within(sheet).getByRole('button', { name: 'Save' }))
    const yes = await within(sheet).findByRole('button', { name: 'Save and change Gmail' })
    kept = { rev: 2, rules: [...kept.rules, rule('ada@example.org')] }
    fireEvent.click(yes)
    await within(sheet).findByText('Your rules were changed in another window. Try again.')
    change = { moves: 5, back: 0, kept: 0 }
    fireEvent.click(within(sheet).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(sheet.textContent).toContain('files 5 conversations'))
    expect(asked).toHaveLength(2)
    expect(put).toHaveBeenCalledTimes(1)
  })

  it('a rule for them made while it asks isn’t made twice', async () => {
    fireEvent.click(await choose())
    const alert = await question()
    kept = { rev: 4, rules: [{ ...rule('news@shop.example'), gmail: true }] }
    // Settings asks for the rules as it opens.
    await showSettings()
    await waitFor(() => expect(rules()).toHaveLength(1))
    fireEvent.click(within(alert).getByRole('button', { name: 'Always keep in Inbox' }))
    await waitFor(() => expect(screen.queryByRole('alertdialog')).toBeNull())
    expect(put).not.toHaveBeenCalled()
  })

  it('typed while it counts, nothing is saved or said of what was there before', async () => {
    kept = { rev: 1, rules: [rule('news@shop.example')] }
    await showSettings()
    fireEvent.click(await screen.findByRole('button', { name: /^Edit/ }))
    const sheet = screen.getByRole('dialog', { name: 'Edit rule' })
    change = { moves: 0, back: 0, kept: 0 }
    fireEvent.click(within(sheet).getByRole('button', { name: 'Save' }))
    fireEvent.change(within(sheet).getByLabelText('Subject has'), { target: { value: 'receipt' } })
    await waitFor(() => expect(within(sheet).getByRole<HTMLButtonElement>('button', { name: 'Save' }).disabled).toBe(false))
    expect(put).not.toHaveBeenCalled()
    // Nothing to change in Gmail: saved at once.
    fireEvent.click(within(sheet).getByRole('button', { name: 'Save' }))
    await waitFor(() => expect(put).toHaveBeenCalledTimes(1))
  })

  it('Settings says what Gmail is still to be told', async () => {
    kept = { rev: 1, rules: [{ ...rule('@shop.example'), gmail: true, keeps: 2, waiting: 1 }], back: 3 } as typeof kept
    await showSettings()
    await waitFor(() => expect(rules()[0]!.textContent).toContain('Changes Gmail too: 1 conversation still to go'))
    expect(screen.getByText('3 conversations have still to be put back in Gmail.')).toBeTruthy()
  })

  it('sends the rule on top of those kept, offers it once, and Undo sends it taken away', async () => {
    await always()
    expect(await screen.findByText('Mail from The Shop stays in your Inbox.')).toBeTruthy()
    expect(put.mock.calls[0]![0]).toMatchObject({ rev: 3, rules: [{ from: 'news@shop.example', subject: '' }] })
    // Out of Quiet before the service sends them so, and the next that stays is chosen.
    expect(store.allThreads().filter(t => t.quiet).map(t => t.id)).toEqual(['s'])
    expect(document.getElementById('row-s')!.getAttribute('aria-selected')).toBe('true')
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    await waitFor(() => expect(kept).toEqual({ rev: 5, rules: [] }))
  })

  it('Undo refused over another window’s change can be pressed again, and leaves that change', async () => {
    await always()
    await screen.findByText('Mail from The Shop stays in your Inbox.')
    const theirs = rule('ada@example.org')
    kept = { rev: 9, rules: [...kept.rules, theirs] }
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    await screen.findByText('Your rules were changed in another window. Try again.')
    await act(async () => {})
    fireEvent.click(screen.getAllByRole('button', { name: 'Undo' }).at(-1)!)
    await waitFor(() => expect(kept).toMatchObject({ rev: 10, rules: [{ from: theirs.from }] }))
    expect(kept.rules).toHaveLength(1)
  })

  it('refused over another window’s change, it says so', async () => {
    refuse = true
    await always()
    expect(await screen.findByText('Your rules were changed in another window. Try again.')).toBeTruthy()
    expect(screen.queryByText(/stays in your Inbox/)).toBeNull()
    // Still in Quiet, as they were.
    expect(store.allThreads().filter(t => t.quiet).map(t => t.id)).toEqual(['q', 'r', 's'])
  })

  it('has its page in Settings with real mail too', async () => {
    kept = { rev: 1, rules: [{ ...rule('@shop.example'), keeps: 2 }] }
    await showSettings()
    await waitFor(() => expect(rules()[0]!.textContent).toContain('Keep mail from anyone at shop.example in the Inbox2 conversations in the Inbox now'))
  })
})
