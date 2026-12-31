// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'

/*
 * What Mail says a model did (#103): with real mail (a made-up service) models only summarise so far (#12), so none is
 * named for anything else, and what would be its work, or a switch that changes nothing, isn't there. The made-up mailbox shows what is planned.
 */

const message = (id: string, name: string, snippet: string) => ({
  id, from: { email: `${name.toLowerCase()}@example.org`, name }, to: [{ email: 'ada@example.org', name: null }], cc: [],
  at: '2026-12-18T09:00:00Z', snippet, subject: null, hasAttachments: false, first: true,
})
const thread = (id: string, quiet: ThreadJson['quiet'], from: string, subject: string, snippet: string): ThreadJson => {
  const m = message(`${id}:m`, from, snippet)
  return { id, subject, mailbox: 'inbox', quiet, unread: false, flagged: false, hasAttachments: false, messageCount: 1, latest: m, messages: [m], account: 'ada@example.org' }
}
const ride = thread('gmail:ada@example.org:t:1', null, 'Kai', 'Saturday ride', 'We meet at the summit car park on Saturday')
const news = thread('gmail:ada@example.org:t:2', 'newsletter', 'Grocer', 'This week', 'Stone fruit is back')

const page = (threads: readonly ThreadJson[]) => ({ me: 'ada@example.org', mine: ['ada@example.org'], threads, next: null, total: threads.length })
const service = async (url: string) => {
  if (url === '/api/accounts') return Response.json({ accounts: [{ id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
  if (url.startsWith('/api/threads?place=')) return Response.json(page(url.includes('place=inbox&') ? [ride] : url.includes('place=quiet&') ? [news] : []))
  if (url.startsWith('/api/search?')) {
    const m = ride.messages[0]!
    return Response.json({ hits: [{ thread: ride, score: 2, messageId: m.id, passage: m.snippet, from: m.from, at: m.at }] })
  }
  return new Response('{}', { status: 503 })
}

/** Mail, with real mail or the made-up mailbox. */
async function open(source: 'service' | 'fake') {
  vi.stubEnv('VITE_MAIL_SOURCE', source)
  const { App, desk } = await import('./app')
  render(<App />)
  if (source === 'service') {
    const { loadFromService } = await import('./source')
    await act(async () => void (await loadFromService()))
  }
  await waitFor(() => expect(screen.getAllByRole('option').length).toBeGreaterThan(0))
  const { openSettings } = await import('@liberation-data/desk/react')
  return {
    /** A page of Settings, as its words. */
    page: async (id: string) => {
      act(() => openSettings(desk, id))
      await act(async () => {})
      return document.querySelector<HTMLElement>('[data-desk-window="settings"]')!
    },
    compose: (route: string) => {
      act(() => desk.setRoute(desk.openInstance('compose', { route }), route))
      return [...document.querySelectorAll<HTMLElement>('form.compose')].at(-1)!
    },
  }
}
const ask = (q: string) => fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: q } })
const quietTip = () => {
  fireEvent.click(screen.getByRole('button', { name: 'Why are these in Quiet?' }))
  return document.body.textContent!
}
// A model's name (each of models.json's), or where it runs, said of work no model does with real mail.
const A_MODEL = /Qwen|Gemma|on this computer/

describe('what Mail says a model did', () => {
  beforeEach(() => {
    vi.resetModules()
    vi.stubGlobal('EventSource', undefined)
    vi.stubGlobal('fetch', vi.fn(service))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  it('real mail: a question shows the passage found, with its sender and date, and names no model', async () => {
    await open('service')
    ask('where do we meet on saturday?')
    const card = await screen.findByRole('complementary', { name: 'Best match' })
    await waitFor(() => expect(card.textContent).toContain('We meet at the summit car park on Saturday'))
    expect(card.textContent).toMatch(/From Kai, /)
    expect(document.body.textContent).not.toMatch(A_MODEL)
    expect(document.body.textContent).not.toMatch(/Answered|Understood/)
    expect(screen.queryByRole('complementary', { name: 'Answer' })).toBeNull()
  })

  it('real mail: a question whose best match has no words of its own (a picture, found by its subject) shows no empty card', async () => {
    const wordless = { ...ride, messages: [{ ...ride.messages[0]!, snippet: '' }], latest: { ...ride.messages[0]!, snippet: '' } }
    const asked = vi.fn((url: string) => {
      if (url.startsWith('/api/threads?place=inbox&')) return Promise.resolve(Response.json(page([wordless])))
      if (url.startsWith('/api/search?')) return Promise.resolve(Response.json({ hits: [{ thread: wordless, score: 2, messageId: wordless.messages[0]!.id, passage: null, from: wordless.messages[0]!.from, at: wordless.messages[0]!.at }] }))
      return service(url)
    })
    vi.stubGlobal('fetch', asked)
    await open('service')
    ask('when is the saturday ride?')
    const noCard = () => expect(screen.queryByRole('complementary', { name: 'Best match' })).toBeNull()
    // The results from the mail already here, then the service's.
    noCard()
    await waitFor(() => expect(asked.mock.calls.some(([url]) => url.startsWith('/api/search?'))).toBe(true))
    await act(async () => {})
    noCard()
    expect(within(screen.getByRole('listbox', { name: 'Search results' })).getAllByRole('option')).toHaveLength(1)
  })

  it('real mail: Quiet is Gmail’s own sorting, and says so', async () => {
    await open('service')
    const said = quietTip()
    expect(said).toContain('Gmail puts these in its Promotions, Social, Updates and Forums categories, and Mail keeps those out of the Inbox. Nothing is hidden or deleted')
    expect(said).not.toMatch(A_MODEL)
  })

  it('real mail: a reply has no Draft a reply, which would put in words no model wrote', async () => {
    const { compose } = await open('service')
    const form = compose(`reply:${ride.id}`)
    expect(within(form).getByLabelText<HTMLInputElement>('Subject').value).toBe('Re: Saturday ride')
    expect(within(form).getByRole('button', { name: 'Send' })).toBeTruthy()
    expect(within(form).queryByRole('button', { name: /^Draft/ })).toBeNull()
  })

  it('real mail: Settings has no switch that changes nothing, and no page left empty by that', async () => {
    const { page } = await open('service')
    const reading = await page('reading')
    expect(within(reading).getAllByRole('switch')).toHaveLength(1)
    expect(reading.textContent).toContain('Show the newest message first')
    expect(reading.textContent).not.toMatch(/Summarise|Group messages|Mark as read/)
    expect(reading.textContent).toContain('On-device AI')
    // Quiet has the person's rules (#428), and no switch: Gmail sorts it.
    const quiet = await page('quiet')
    expect(within(quiet).queryAllByRole('switch')).toHaveLength(0)
    expect(quiet.textContent).toContain('Gmail files newsletters and notifications')
    expect(quiet.textContent).not.toMatch(A_MODEL)
  })

  it('real mail: Summarise long conversations is on On-device AI, beside its model, off until turned on, and not on Reading (#663, #719)', async () => {
    let summaries = false
    let again = 0
    let held: Promise<void> | undefined
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/summaries/again' && init?.method === 'POST') await held
      if (url === '/api/summaries/again' && init?.method === 'POST') return again++ ? Response.json({ ok: true }) : Response.json({ error: 'Fornax4j isn’t running.' }, { status: 409 })
      if (url === '/api/preferences') {
        if (init?.method === 'PUT') summaries = (JSON.parse(String(init.body)) as { summaries: boolean }).summaries
        return Response.json({ ownRepliesRead: true, summaries })
      }
      if (url.startsWith('/api/models')) return Response.json({ state: 'running', version: '0.4.5', checked: 1, roles: [{ role: 'summary', model: 'qwen3-4b', title: null, available: true, loaded: false }] })
      return service(url)
    }))
    const { page } = await open('service')
    const switchOn = (where: HTMLElement) => within(where).queryByRole<HTMLInputElement>('switch', { name: /Summarise long conversations/ })
    const on = (t: HTMLInputElement) => t.getAttribute('aria-checked') ?? String(t.checked)
    const reading = await page('reading')
    expect(reading.textContent).toContain('Show the newest message first')
    expect(switchOn(reading)).toBeNull()
    expect(reading.textContent).not.toContain('Summarise')
    const models = await page('models')
    await waitFor(() => expect(switchOn(models)).not.toBeNull())
    const toggle = switchOn(models)!
    expect(on(toggle)).toBe('false')
    expect(within(models).queryByRole('button', { name: 'Write summaries again' })).toBeNull()
    // Said plainly what it costs: recent conversations summarised before they are opened. Where, once, for all of Mail's AI (#782).
    expect(models.textContent).toContain('Recent conversations are summarised ahead of time, and older ones when you open them.')
    expect(models.textContent!.match(/on this computer/g)).toHaveLength(1)
    // In its own section, with the model it runs: the switch comes right before its Model row.
    const section = within(models).getByRole('region', { name: 'Summaries' })
    expect(section.textContent).toMatch(/Turning it off deletes the summaries\.\s*Model\s*Qwen3 4B/)
    await act(async () => toggle.click())
    await waitFor(() => expect(summaries).toBe(true))
    await waitFor(() => expect(on(switchOn(models)!)).toBe('true'))
    // Write summaries again (#739): only while they are on; why not, when it can't be, and then what happens.
    // On the section's title line, as it acts on all of them.
    const all = () => within(models).getByRole<HTMLButtonElement>('button', { name: 'Write summaries again' })
    expect(within(section).getByRole('heading', { name: 'Summaries' }).parentElement!.contains(all())).toBe(true)
    await act(async () => all().click())
    await waitFor(() => expect(within(models).getByRole('alert').textContent).toBe('Fornax4j isn’t running.'))
    expect(models.textContent).not.toContain('The old summaries were deleted')
    await act(async () => all().click())
    await waitFor(() => expect(models.textContent).toContain('The old summaries were deleted. Recent conversations get new ones in the background'))
    expect(within(models).queryByRole('alert')).toBeNull()
    // Turned off before the answer came: no new ones are promised.
    let answered = () => {}
    held = new Promise(done => { answered = done })
    await act(async () => all().click())
    expect(all().disabled).toBe(true)
    await act(async () => switchOn(models)!.click())
    await waitFor(() => expect(summaries).toBe(false))
    await act(async () => answered())
    expect(models.textContent).not.toContain('The old summaries were deleted')
    expect(switchOn(await page('reading'))).toBeNull()
  })

  it('real mail: On-device AI has no summaries switch with an older service, which has no such setting (#663)', async () => {
    const asked = vi.fn(async (url: string) => {
      if (url === '/api/preferences') return Response.json({ ownRepliesRead: true })
      if (url.startsWith('/api/models')) return Response.json({ state: 'running', version: '0.4.5', checked: 1, roles: [] })
      return service(url)
    })
    vi.stubGlobal('fetch', asked)
    const { page } = await open('service')
    const models = await page('models')
    await waitFor(() => expect(models.textContent).toContain('Fornax4j 0.4.5 is running.'))
    expect(asked.mock.calls.some(([url]) => url === '/api/preferences')).toBe(true)
    await act(async () => {})
    expect(within(models).queryByRole('switch', { name: /Summarise long conversations/ })).toBeNull()
  })

  it('Load pictures from the web is in Privacy, nowhere else, and is as it was set before it moved there (#34)', async () => {
    localStorage.setItem('mail.loadImages', '1')
    try {
      const { page } = await open('service')
      expect((await page('reading')).textContent).not.toContain('Load pictures from the web')
      const always = () => within(document.querySelector<HTMLElement>('[data-desk-window="settings"]')!).getByRole<HTMLInputElement>('switch', { name: /Load pictures from the web/ })
      await page('privacy')
      const on = () => always().getAttribute('aria-checked') ?? String(always().checked)
      expect(on()).toBe('true')
      act(() => always().click())
      expect(on()).toBe('false')
      expect(localStorage.getItem('mail.loadImages')).toBe('0')
    } finally {
      localStorage.removeItem('mail.loadImages')
    }
  })

  it('the made-up mailbox still shows what is planned', async () => {
    const { page, compose } = await open('fake')
    // Each line names the model that does the work, and not where: Settings › On-device AI says that once (#782).
    expect(quietTip()).toContain('Qwen3 4B moves mail that a sender sends to many people')
    ask('where are we meeting saturday?')
    expect(screen.getByRole('complementary', { name: 'Answer' }).textContent).toContain('Answered by Qwen3 4B')
    expect(document.body.textContent).toContain('Understood by Qwen3 4B')
    expect(document.body.textContent).not.toContain('on this computer')
    expect(within(compose('reply:t-ride')).getByRole('button', { name: 'Draft a reply' })).toBeTruthy()
    const reading = await page('reading')
    expect(reading.textContent).toMatch(/Group messages into conversations.*Mark as read when shown/s)
    expect(reading.textContent).not.toContain('Summarise long conversations')
    const models = await page('models')
    expect(models.textContent).toContain('Summarise long conversations')
    // The summaries' model as with real mail: the one list, models.json.
    expect(within(models).getByRole('region', { name: 'Summaries' }).textContent).toMatch(/Model\s*Gemma 4 E4B/)
    expect(models.textContent!.match(/on this computer/g)).toHaveLength(1)
    expect((await page('quiet')).textContent).toContain('Qwen3 4B finds newsletters and notifications')
  })
})
