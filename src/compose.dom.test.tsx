// @vitest-environment happy-dom
import { act, cleanup, createEvent, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { fromHTML, toPlainText } from '@liberation-data/desk/editor'
import { App, desk } from './app'
import { closedDrafts, drafts } from './drafts'
import type { Draft } from './drafts'
import { outbox, reopen } from './outbox'
import type { OutboxEvent } from './outbox'
import { OutboxList } from './outboxView'
import { person, THREADS } from './data'
import type { Thread } from './data'
import { mergeThreads } from './store'
import { addressInput, addressValue, removeToken, replaceAddresses, tokenNamed, tokensOf } from './addressTesting'
import { reachesNothingBehind } from './sheetTesting'

/*
 * Compose in a DOM (issue #50): a person writing in a real window of the app, over the made-up mail, whose drafts
 * and Outbox are in memory. What drafts.test.ts checks of the store is taken as given here: these check that Compose
 * hands it the right thing at the right moment.
 */

const open = (route = 'new') => {
  let id = ''
  act(() => {
    id = desk.openInstance('compose', { route })
    desk.setRoute(id, route)
  })
  return { id, form: () => [...document.querySelectorAll<HTMLElement>('form.compose')].at(-1)! }
}
const field = (form: HTMLElement, label: string) => (['To', 'Cc', 'Bcc', 'Guests'].includes(label) ? addressInput(form, label) : within(form).getByLabelText<HTMLInputElement>(label))
const type = (form: HTMLElement, label: string, value: string) => (['To', 'Cc', 'Bcc', 'Guests'].includes(label) ? replaceAddresses(field(form, label), value) : fireEvent.change(field(form, label), { target: { value } }))
const press = (within_: HTMLElement, name: string) => fireEvent.click(within(within_).getByRole('button', { name }))

/** A moment on: a closing window keeps its draft just after it has gone (drafts.ts, `closing`). */
const settle = () => act(() => new Promise(r => setTimeout(r, 20)))

/** Types in the body as a browser does: the text changes in the page, and the editor reads it back. */
async function write(form: HTMLElement, text: string) {
  const body = form.querySelector<HTMLElement>('.ProseMirror')!
  await act(async () => {
    body.querySelector('p')!.textContent = text
    await new Promise(r => setTimeout(r, 50))
  })
}

describe('what became of a message', () => {
  afterEach(cleanup)

  it("found to have gone before, it names nobody: To may have been changed since, and that didn't go", () => {
    const watch = vi.spyOn(outbox, 'watch')
    render(<App />)
    const heard = watch.mock.calls.map(c => c[0])
    watch.mockRestore()
    const message = { to: 'new@example.org', subject: 'Hi', text: '', html: '', sendId: 'id-0000000000000009' }
    act(() => heard.forEach(h => h({ kind: 'sent', already: true, item: { message, route: 'new', toShown: 'new@example.org', state: { k: 'sending' }, tries: 1 } })))
    expect(screen.getByText(/An earlier try had sent this message/).textContent).toBe("An earlier try had sent this message, so it wasn't sent again. See it in Sent.")
  })

  it('a send that takes long says so on its row, counted each second, and the count stops with the row (#664)', () => {
    vi.useFakeTimers()
    const message = { to: 'tess@example.org', subject: 'Hi', text: '', html: '', sendId: 'id-0000000000000012', attachments: ['f1'] }
    const items = vi.spyOn(outbox, 'items', 'get').mockReturnValue([{ message, route: 'new', toShown: 'tess@example.org', tries: 0, state: { k: 'sending', since: Date.now() } }])
    try {
      const before = vi.getTimerCount()
      const list = render(<OutboxList />)
      expect(list.container.textContent).toContain('Sending…')
      act(() => void vi.advanceTimersByTime(9_000))
      expect(list.container.textContent).toContain('Sending…')
      act(() => void vi.advanceTimersByTime(1_000))
      expect(list.container.textContent).toContain('Still sending, 10 s so far. A message with files can take a few minutes.')
      act(() => void vi.advanceTimersByTime(1_000))
      expect(list.container.textContent).toContain('Still sending, 11 s so far.')
      list.unmount()
      expect(vi.getTimerCount()).toBe(before)
    } finally {
      items.mockRestore()
      vi.useRealTimers()
    }
  })

  it("Send again is disabled for the first second a person is told it may have gone, so a press then isn't ignored without a word", async () => {
    vi.useFakeTimers()
    const message = { to: 'tess@example.org', subject: 'Hi', text: '', html: '', sendId: 'id-0000000000000011' }
    const told = (toldAt: number) => [{ message, route: 'new', toShown: 'tess@example.org', tries: 2, toldAt, state: { k: 'failed', error: 'Why.', uncertain: true, looked: true } as const }]
    const items = vi.spyOn(outbox, 'items', 'get').mockReturnValue(told(Date.now()))
    const button = () => screen.getByRole<HTMLButtonElement>('button', { name: 'Send again' })
    try {
      render(<OutboxList />)
      expect(button().disabled).toBe(true)
      act(() => void vi.advanceTimersByTime(1000))
      expect(button().disabled).toBe(false)
      cleanup()
      // Told a while ago, and only looked at now.
      items.mockReturnValue(told(Date.now() - 5000))
      render(<OutboxList />)
      expect(button().disabled).toBe(false)
    } finally {
      items.mockRestore()
      vi.useRealTimers()
    }
  })

  it("found to have gone before it was changed, the change is in Drafts, and the toast says so and opens it", async () => {
    const watch = vi.spyOn(outbox, 'watch')
    render(<App />)
    const heard = watch.mock.calls.map(c => c[0])
    watch.mockRestore()
    const message = { to: 'new@example.org', subject: 'Hi', text: '', html: '<p>Friday, then.</p>', sendId: 'id-0000000000000010', draft: 'old-draft' }
    const draft: Draft = {
      id: 'new-draft', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'new@example.org', cc: '', bcc: '', subject: 'Hi',
      html: '<p>Friday, then.</p>', attachments: [], sendId: null, open: false, modifiedAt: 1,
    }
    // app.tsx's own watcher was there before this one was spied on.
    const kept = (e: OutboxEvent) => void (e.draft && drafts.add(e.draft))
    const tell = () => act(() => [...heard, kept].forEach(h => h({ kind: 'sent', already: true, draft, item: { message, route: 'new', toShown: 'new@example.org', state: { k: 'sending' }, tries: 1 } })))
    tell()
    expect(closedDrafts(drafts.items, null).map(d => d.id)).toEqual(['new-draft'])
    const toast = screen.getByText(/An earlier try had sent this message/)
    expect(toast.textContent).toBe("An earlier try had sent this message, so it wasn't sent again. What you changed since didn't go: it's kept in Drafts, as a new message.")
    fireEvent.click(within(toast.closest<HTMLElement>('.desk-toast')!).getByRole('button', { name: 'Open draft' }))
    const form = document.querySelector<HTMLElement>('form.compose')!
    expect(addressValue(addressInput(form, 'To'))).toBe('new@example.org')
    expect(form.textContent).toContain('Friday, then.')
    // Open in its window now: the toast's button opens no second one.
    tell()
    act(() => drafts.opened('new-draft'))
    fireEvent.click(screen.getByRole('button', { name: 'Open draft' }))
    expect(document.querySelectorAll('form.compose')).toHaveLength(1)
    fireEvent.click(within(form).getByRole('button', { name: 'Discard' }))
  })
})

describe('Compose, in its window', () => {
  beforeEach(() => void render(<App />))
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    await settle()
    cleanup()
    for (const d of [...drafts.items]) await drafts.remove(d.id)
    for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
  })

  it('type, then close the window: the text is kept, in Drafts', async () => {
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Saturday')
    await write(form(), 'Hello Tess')
    act(() => desk.close(id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ to: 'tess@example.org', subject: 'Saturday', open: false, sendId: null })
    expect(drafts.items[0]!.html).toContain('Hello Tess')
  })

  it('a window closed with nothing written leaves no draft; nor does a reply left as it opened', async () => {
    const blank = open()
    const reply = open(`reply:${THREADS[0]!.id}`)
    expect(field(reply.form(), 'Subject').value).toMatch(/^Re: /)
    act(() => desk.close(blank.id))
    act(() => desk.close(reply.id))
    await settle()
    expect(drafts.items).toHaveLength(0)
  })

  it('only the message written, or its fields cleared again: what is there as the window closes decides', async () => {
    const written = open()
    await write(written.form(), 'Just this')
    act(() => desk.close(written.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]!.html).toContain('Just this')
    await drafts.remove(drafts.items[0]!.id)

    const cleared = open()
    type(cleared.form(), 'Subject', 'Saturday')
    await act(() => drafts.flushAll())
    expect(drafts.items).toHaveLength(1)
    type(cleared.form(), 'Subject', '')
    act(() => desk.close(cleared.id))
    await waitFor(() => expect(drafts.items).toHaveLength(0))
  })

  it.each(['reply', 'forward'])('a %s closed with only its fields changed keeps the original below it', async mode => {
    for (const saved of [false, true]) {
      const { id, form } = open(`${mode}:${THREADS[0]!.id}`)
      const shown = form().querySelector('.ProseMirror')!.textContent!
      expect(shown.trim()).not.toBe('')
      type(form(), 'To', 'tess@example.org')
      // Closed before the save due a second later, and after it.
      if (saved) await act(() => drafts.flushAll())
      act(() => desk.close(id))
      await waitFor(() => expect(drafts.items.map(d => d.open)).toEqual([false]))
      expect(drafts.items[0]!.to).toBe('tess@example.org')
      const again = open(`draft:${drafts.items[0]!.id}`)
      expect(again.form().querySelector('.ProseMirror')!.textContent).toBe(shown)
      act(() => desk.close(again.id))
      await settle()
      await drafts.remove(drafts.items[0]!.id)
    }
  })

  it('type, then quit before the save is due: the text is kept, still open, so it opens again at the next start', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    await write(form(), 'Half a thou')
    expect(drafts.items).toHaveLength(0)
    // The page going, as it does when Mail quits (app.tsx).
    await act(async () => void window.dispatchEvent(new Event('pagehide')))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ to: 'tess@example.org', open: true })
    expect(drafts.items[0]!.html).toContain('Half a thou')
  })

  it('a draft keeps its tokens, and an address still being typed, and opens again with each a token (#671)', async () => {
    const first = open()
    type(first.form(), 'To', 'Tess Calder <tess@harbourside.example>, ')
    type(first.form(), 'Cc', '"Reed, Sam" <sam@example.org>, kai@exa')
    expect(tokensOf(field(first.form(), 'To'))).toEqual(['Tess Calder <tess@harbourside.example>'])
    expect(tokensOf(field(first.form(), 'Cc'))).toEqual(['"Reed, Sam" <sam@example.org>'])
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    // The text the service reads, as before: the half-typed address kept too.
    expect(drafts.items[0]).toMatchObject({ to: 'Tess Calder <tess@harbourside.example>', cc: '"Reed, Sam" <sam@example.org>, kai@exa' })
    const again = open(`draft:${drafts.items[0]!.id}`)
    expect(tokensOf(field(again.form(), 'To'))).toEqual(['Tess Calder <tess@harbourside.example>'])
    expect(tokenNamed(field(again.form(), 'To'), 'Tess Calder')).toBeTruthy()
    expect(tokensOf(field(again.form(), 'Cc'))).toEqual(['"Reed, Sam" <sam@example.org>', 'kai@exa'])
    expect(tokenNamed(field(again.form(), 'Cc'), 'kai@exa').dataset.invalid).toBe('true')
    expect(addressValue(field(again.form(), 'Cc'))).toBe('"Reed, Sam" <sam@example.org>, kai@exa')
  })

  it('a token moved to Bcc, Bcc hidden, is shown there and no longer in To; moved back, in To alone (#671)', async () => {
    const { id, form } = open()
    type(form(), 'To', 'Tess Calder <tess@harbourside.example>, bo@example.net, ')
    const move = (from: string, label: string, to: string) => {
      act(() => void fireEvent.contextMenu(tokenNamed(field(form(), from), label)))
      act(() => void fireEvent.click(screen.getByRole('menuitem', { name: `Move to ${to}` })))
    }
    move('To', 'Tess Calder', 'Bcc')
    expect(tokensOf(field(form(), 'To'))).toEqual(['bo@example.net'])
    expect(tokensOf(field(form(), 'Bcc'))).toEqual(['Tess Calder <tess@harbourside.example>'])
    move('Bcc', 'Tess Calder', 'To')
    expect(tokensOf(field(form(), 'To'))).toEqual(['bo@example.net', 'Tess Calder <tess@harbourside.example>'])
    expect(tokensOf(field(form(), 'Bcc'))).toEqual([])
    act(() => desk.close(id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ to: 'bo@example.net, Tess Calder <tess@harbourside.example>', bcc: '' })
  })

  it('a kept draft opened again has its fields and text, and keeps its id', async () => {
    const first = open()
    type(first.form(), 'To', 'tess@example.org')
    type(first.form(), 'Subject', 'Saturday')
    await write(first.form(), 'Hello Tess')
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]!.open).toBe(false)
    const { id } = drafts.items[0]!
    const again = open(`draft:${id}`)
    expect(addressValue(field(again.form(), 'To'))).toBe('tess@example.org')
    expect(field(again.form(), 'Subject').value).toBe('Saturday')
    expect(again.form().querySelector('.ProseMirror')!.textContent).toBe('Hello Tess')
    // Listed as open at once, and to be saved as open, so it opens again at the next start too.
    expect(drafts.items[0]!.open).toBe(true)
    expect(drafts.dirty).toBe(true)
    await act(() => drafts.flushAll())
    expect(drafts.items.map(d => d.id)).toEqual([id])
  })

  it('Discard deletes the draft and closes the window; Undo keeps it again, in Drafts', async () => {
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    await write(form(), 'Never mind')
    await act(() => drafts.flushAll())
    expect(drafts.items).toHaveLength(1)
    press(form(), 'Discard')
    await waitFor(() => expect(drafts.items).toHaveLength(0))
    expect(desk.getState().stack).not.toContain(id)
    expect(screen.getByText('Draft discarded.')).toBeTruthy()
    press(document.body, 'Undo')
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ to: 'tess@example.org', open: false })
    expect(drafts.items[0]!.html).toContain('Never mind')
  })

  it('Send saves the draft with the send id the Outbox sends with, so a restart before it goes is a retry', async () => {
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Late')
    await write(form(), 'On my way')
    await act(() => drafts.flushAll())
    expect(drafts.items[0]!.sendId).toBeNull()
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    await settle()
    expect(desk.getState().stack).not.toContain(id)
    const [queued] = outbox.items
    expect(queued!.message).toMatchObject({ to: 'tess@example.org', text: 'On my way' })
    expect(queued!.message.sendId).toBeTruthy()
    expect(drafts.items).toHaveLength(1)
    // Open until the send succeeds, and not closed by its window going.
    expect(drafts.items[0]).toMatchObject({ id: queued!.message.draft, sendId: queued!.message.sendId, open: true })
    expect(drafts.items[0]!.html).toContain('On my way')
  })

  it('the title bar says which message it is: its subject, as typed, and a kept draft’s when opened again', async () => {
    const { id, form } = open()
    const bar = (f: HTMLElement) => f.closest('.desk-window')!.querySelector('.desk-titlebar')!.textContent
    expect(bar(form())).toBe('New Message')
    type(form(), 'Subject', 'Saturday')
    await settle()
    expect(bar(form())).toContain('New Message')
    expect(bar(form())).toContain('Saturday')
    act(() => desk.close(id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    const again = open(`draft:${drafts.items[0]!.id}`)
    await settle()
    expect(bar(again.form())).toContain('Saturday')
  })

  it('taken back from the Outbox and sent as it was, it is the same message: not one changed since', async () => {
    const { form } = open('reply:t-agent')
    type(form(), 'To', 'tess@example.org')
    await write(form(), 'Friday works')
    fireEvent.submit(form())
    const { message } = outbox.items[0]!
    expect(message.html).toMatch(/Friday works.*<blockquote/s)
    act(() => void reopen(message.sendId))
    await settle()
    fireEvent.submit(form())
    expect(outbox.items.map(i => i.message)).toEqual([message])
  })

  it('spaces the editor drops as it opens a message again are no change of the person\'s, nor are they lost', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Friday')
    await write(form(), 'Friday works.  See you there. ')
    fireEvent.submit(form())
    const { message } = outbox.items[0]!
    expect(message.html).toBe('<p>Friday works.  See you there. </p>')
    act(() => void reopen(message.sendId))
    await settle()
    fireEvent.submit(form())
    expect(outbox.items.map(i => i.message.html)).toEqual([message.html])
    // Changed, it is what the editor holds.
    act(() => void reopen(message.sendId))
    await settle()
    await write(form(), 'Saturday works. ')
    fireEvent.submit(form())
    expect(outbox.items.map(i => i.message.html)).toEqual(['<p>Saturday works. </p>'])
  })

  it('a message in the Outbox: its buttons are named by what they do, and described by who it goes to and its subject', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Saturday')
    await write(form(), 'See you')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const list = render(<OutboxList />)
    const undo = within(list.container).getByRole('button', { name: 'Undo' })
    const described = undo.getAttribute('aria-describedby')!.split(' ').map(x => document.getElementById(x)!.textContent)
    expect(described).toEqual(['tess@example.org', 'Saturday'])
  })

  it('a new message shows To, Cc and Subject, in that order, Cc empty; Cc alone is sent to, and kept in its draft (#269)', async () => {
    const { id, form } = open()
    const inputs = [...form().querySelectorAll<HTMLInputElement>('input')].filter(i => ['To', 'Cc', 'Subject'].includes(i.labels?.[0]?.textContent ?? ''))
    expect(inputs.map(i => i.labels![0]!.textContent)).toEqual(['To', 'Cc', 'Subject'])
    expect(addressValue(field(form(), 'Cc'))).toBe('')
    type(form(), 'Cc', 'sam@example.org')
    type(form(), 'Subject', 'Friday')
    act(() => desk.close(id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ to: '', cc: 'sam@example.org', subject: 'Friday' })
    const again = open(`draft:${drafts.items[0]!.id}`)
    await settle()
    expect(addressValue(field(again.form(), 'Cc'))).toBe('sam@example.org')
    await write(again.form(), 'Are you in?')
    fireEvent.submit(again.form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: '', cc: 'sam@example.org', subject: 'Friday' })
  })

  it('a reply, Reply all and a forward show Cc too, empty as before, To as before; Cc typed there is sent to (#269)', async () => {
    for (const mode of ['reply', 'replyAll', 'forward']) {
      const { form } = open(`${mode}:${THREADS[0]!.id}`)
      expect(addressValue(field(form(), 'Cc'))).toBe('')
      if (mode !== 'forward') expect(addressValue(field(form(), 'To'))).not.toBe('')
    }
    const { form } = open(`reply:${THREADS[0]!.id}`)
    type(form(), 'Cc', 'sam@example.org')
    await write(form(), 'Yes')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.cc).toBe('sam@example.org')
    expect(outbox.items[0]!.message.to).not.toBe('')
  })

  it('Reply all keeps the Cc people in Cc, in the window, the draft kept and the message sent; Reply leaves Cc empty (#272)', async () => {
    act(() => mergeThreads([{ ...THREADS[0]!, id: 't-cc', subject: 'Ride', messages: [
      { id: 'm-cc', from: 'tess', to: ['me', 'priya', 'noah', 'lena'], cc: ['noah', 'lena'], at: '2026-12-19T01:00:00Z', body: 'Saturday?' },
    ] }]))
    const plain = open('reply:t-cc')
    expect([addressValue(field(plain.form(), 'To')), addressValue(field(plain.form(), 'Cc'))]).toEqual([person('tess').email, ''])
    act(() => desk.close(plain.id))
    const kept = open('replyAll:t-cc')
    expect(addressValue(field(kept.form(), 'To'))).toBe(`${person('tess').email}, ${person('priya').email}`)
    expect(addressValue(field(kept.form(), 'Cc'))).toBe(`${person('noah').email}, ${person('lena').email}`)
    // A token each (#671), nothing left typed.
    expect(tokensOf(field(kept.form(), 'To'))).toEqual([person('tess').email, person('priya').email])
    expect(tokensOf(field(kept.form(), 'Cc'))).toEqual([person('noah').email, person('lena').email])
    expect(field(kept.form(), 'To').value).toBe('')
    await write(kept.form(), 'In')
    act(() => desk.close(kept.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ kind: 'replyAll', to: `${person('tess').email}, ${person('priya').email}`, cc: `${person('noah').email}, ${person('lena').email}` })
    const again = open(`draft:${drafts.items[0]!.id}`)
    expect(addressValue(field(again.form(), 'Cc'))).toBe(`${person('noah').email}, ${person('lena').email}`)
    fireEvent.submit(again.form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: `${person('tess').email}, ${person('priya').email}`, cc: `${person('noah').email}, ${person('lena').email}`, inReplyTo: 'm-cc' })
    // Its Cc emptied and sent, then taken back with Undo Send: the Cc people stay out.
    act(() => void reopen(outbox.items[0]!.message.sendId))
    type(again.form(), 'Cc', '')
    fireEvent.submit(again.form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.cc).toBeUndefined()
    act(() => void reopen(outbox.items[0]!.message.sendId))
    expect(addressValue(field(again.form(), 'Cc'))).toBe('')
    act(() => mergeThreads([], ['t-cc']))
  })

  it('Reply all opened before its thread has come fills Cc once it does, leaving a Cc already typed (#272)', () => {
    // Each window's own form: `form()` gives the newest.
    const blank = open('replyAll:t-late')
    const blankForm = blank.form()
    const typed = open('replyAll:t-late2')
    type(typed.form(), 'Cc', 'zoe@example.org')
    expect(addressValue(field(blankForm, 'Cc'))).toBe('')
    const ride = (id: string) => ({ ...THREADS[0]!, id, subject: 'Ride', messages: [
      { id: `m-${id}`, from: 'tess', to: ['me', 'priya', 'noah'], cc: ['noah'], at: '2026-12-19T01:00:00Z', body: 'Saturday?' },
    ] })
    act(() => mergeThreads([ride('t-late'), ride('t-late2')]))
    const to = `${person('tess').email}, ${person('priya').email}`
    expect([addressValue(field(blankForm, 'To')), addressValue(field(blankForm, 'Cc'))]).toEqual([to, person('noah').email])
    expect([addressValue(field(typed.form(), 'To')), addressValue(field(typed.form(), 'Cc'))]).toEqual([to, 'zoe@example.org'])
    act(() => {
      desk.close(blank.id)
      desk.close(typed.id)
    })
    act(() => mergeThreads([], ['t-late', 't-late2']))
  })

  it('Send with no one to send to says so, and leaves the window and its text', async () => {
    const { id, form } = open()
    await write(form(), 'To whom?')
    fireEvent.submit(form())
    await settle()
    expect(screen.getByText('Add someone to send this to, in To or Cc.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
    expect(form().querySelector('.ProseMirror')!.textContent).toBe('To whom?')
  })

  it('a draft made elsewhere shows its Cc, and is sent to it, after Undo Send too', async () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org', 'sam@example.org'], cc: ['sam@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi both', draft: true }] }
    act(() => mergeThreads([made]))
    const { form } = open('server-draft:m-web')
    expect(addressValue(field(form(), 'To'))).toBe('tess@example.org')
    expect(addressValue(field(form(), 'Cc'))).toBe('sam@example.org')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const sendId = outbox.items[0]!.message.sendId
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', cc: 'sam@example.org' })
    act(() => void reopen(sendId))
    expect(addressValue(field(form(), 'Cc'))).toBe('sam@example.org')
    type(form(), 'Cc', '')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.cc).toBeUndefined()
    act(() => mergeThreads([], ['t-web']))
  })

  it('a draft made elsewhere, changed and closed, opens again with its Cc, and is sent to it', async () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], cc: ['sam@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi both', draft: true }] }
    act(() => mergeThreads([made]))
    const first = open('server-draft:m-web')
    type(first.form(), 'Subject', 'Changed')
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]).toMatchObject({ cc: 'sam@example.org', server: 'm-web', open: false })
    const again = open(`draft:${drafts.items[0]!.id}`)
    expect(addressValue(field(again.form(), 'Cc'))).toBe('sam@example.org')
    await write(again.form(), 'Are you in?')
    fireEvent.submit(again.form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ cc: 'sam@example.org', subject: 'Changed' })
    act(() => mergeThreads([], ['t-web']))
  })

  it("a draft made elsewhere whose text doesn't come isn't opened with its first words alone", async () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi Te', draft: true, loaded: false }] }
    act(() => mergeThreads([made]))
    let fetched = false
    vi.stubGlobal('fetch', async () => Response.json({ messages: [{ id: 'm-web', text: fetched ? 'Hi Tess' : null, html: null, remoteImages: false, fetched }] }))
    const refreshed = vi.spyOn(drafts, 'refresh')
    try {
      fireEvent.click(screen.getAllByText('Drafts')[0]!)
      // Showing Drafts also asks for the drafts kept here again: one may have been finished on another device.
      await waitFor(() => expect(refreshed).toHaveBeenCalled())
      const openDraft = () => {
        fireEvent.contextMenu(screen.getAllByText('From the phone')[0]!)
        fireEvent.click(screen.getByRole('menuitem', { name: 'Open draft' }))
      }
      openDraft()
      await waitFor(() => expect(screen.getByText(/Mail couldn’t get this draft’s text/)).toBeTruthy())
      expect(document.querySelector('form.compose')).toBeNull()
      fetched = true
      openDraft()
      await waitFor(() => expect(document.querySelector('form.compose .ProseMirror')?.textContent).toBe('Hi Tess'))
    } finally {
      refreshed.mockRestore()
      vi.unstubAllGlobals()
      act(() => mergeThreads([], ['t-web']))
    }
  })
  it("a draft made elsewhere that went while its text was asked for isn't opened as a blank message", async () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi Te', draft: true, loaded: false }] }
    act(() => mergeThreads([made]))
    vi.stubGlobal('fetch', async () => {
      act(() => mergeThreads([], ['t-web']))
      return Response.json({ messages: [] })
    })
    try {
      fireEvent.click(screen.getAllByText('Drafts')[0]!)
      fireEvent.contextMenu(screen.getAllByText('From the phone')[0]!)
      fireEvent.click(screen.getByRole('menuitem', { name: 'Open draft' }))
      await waitFor(() => expect(screen.getByText(/changed, sent or deleted on another device/)).toBeTruthy())
      expect(document.querySelector('form.compose')).toBeNull()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('a draft whose next version comes while its text is asked for opens as that one, read whole (#379)', async () => {
    const made = (version: string, loaded: boolean): Thread => ({ ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: `outlook:me:AAk~${version}`, from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: loaded ? 'Hi Tess, all of it' : 'Hi Te', draft: true, loaded }] })
    act(() => mergeThreads([made('00000000000000a1', false)]))
    let asked = 0
    vi.stubGlobal('fetch', async (url: string) => {
      if (!url.includes('/bodies')) return Response.json({}, { status: 404 })
      // Flagged a moment before: the sync brings its new version as the one before is read.
      act(() => mergeThreads([made('00000000000000a2', ++asked > 1)]))
      return Response.json({ messages: [] })
    })
    try {
      fireEvent.click(screen.getAllByText('Drafts')[0]!)
      fireEvent.contextMenu(screen.getAllByText('From the phone')[0]!)
      fireEvent.click(screen.getByRole('menuitem', { name: 'Open draft' }))
      await waitFor(() => expect(document.querySelector('form.compose')?.textContent).toContain('Hi Tess, all of it'))
      expect(asked).toBe(2)
      expect(screen.queryByText(/changed, sent or deleted on another device/)).toBeNull()
    } finally {
      vi.unstubAllGlobals()
      act(() => mergeThreads([], ['t-web']))
    }
  })

  it('a reply goes as the one it was opened as, from its account, though its message is then filed, deleted or followed by another', async () => {
    const lunch: Thread = { ...THREADS[0]!, account: 'second@example.com', subject: 'Lunch', id: 't-lunch', messages: [
      { id: 'm-first', from: 'sam', to: ['me'], at: '2026-12-19T01:00:00Z', body: 'Who is in?' },
      { id: 'm-tess', from: 'tess', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Saturday?' },
    ] }
    const changes: [string, () => void][] = [
      ['filed: another id, another thread', () => mergeThreads([{ ...lunch, id: 't-filed', messages: [{ ...lunch.messages[1]!, id: 'm-filed' }] }], ['t-lunch'])],
      ['deleted: gone', () => mergeThreads([], ['t-lunch'])],
      ['deleted: the rest of its conversation left', () => mergeThreads([{ ...lunch, messages: [lunch.messages[0]!] }])],
      ['a newer message come', () => mergeThreads([{ ...lunch, messages: [...lunch.messages, { id: 'm-kai', from: 'kai', to: ['me'], at: '2026-12-19T03:00:00Z', body: 'Sunday' }] }])],
    ]
    for (const [what, change] of changes) {
      act(() => mergeThreads([lunch], ['t-filed']))
      const { form } = open('reply:t-lunch')
      act(change)
      await settle()
      await write(form(), 'Yes')
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message, what).toMatchObject({ to: 'tess@harbourside.example', inReplyTo: 'm-tess', account: 'second@example.com' })
      expect(drafts.items[0], what).toMatchObject({ inReplyTo: 'm-tess', account: 'second@example.com' })
      outbox.takeBack(outbox.items[0]!.message.sendId)
      await drafts.remove(drafts.items[0]!.id)
    }
    act(() => mergeThreads([], ['t-lunch', 't-filed']))
  })

  it('a follow-up to your own message, or a forward, stays what it was opened as, from its account, though an answer then comes to another account', async () => {
    const sent: Thread = { ...THREADS[0]!, account: 'first@example.com', subject: 'Lunch', id: 't-sent', conversation: 't-sent', messages: [
      { id: 'm-mine', from: 'me', to: ['tess'], at: '2026-12-19T01:00:00Z', body: 'Saturday?' },
    ] }
    const answer: Thread = { ...sent, account: 'second@example.com', id: 't-answer', messages: [{ id: 'm-answer', from: 'tess', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Yes' }] }
    for (const mode of ['reply', 'forward']) {
      act(() => mergeThreads([sent], ['t-answer']))
      const { form } = open(`${mode}:t-sent`)
      type(form(), 'To', 'tess@example.org')
      act(() => mergeThreads([answer]))
      await settle()
      if (mode === 'reply') await write(form(), 'Saturday it is')
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message, mode).toMatchObject({ account: 'first@example.com' })
      expect(outbox.items[0]!.message, mode).not.toHaveProperty('inReplyTo')
      // Undone and sent again: not as a reply to the answer, which its account doesn't hold.
      act(() => void reopen(outbox.items[0]!.message.sendId))
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message, mode).toMatchObject({ account: 'first@example.com' })
      expect(outbox.items[0]!.message, mode).not.toHaveProperty('inReplyTo')
      outbox.takeBack(outbox.items[0]!.message.sendId)
    }
    act(() => mergeThreads([], ['t-sent', 't-answer']))
  })

  it('Draft a reply greets the one the reply answers, though another has written since', async () => {
    const lunch: Thread = { ...THREADS[0]!, subject: 'Lunch', id: 't-lunch', messages: [{ id: 'm-tess', from: 'tess', to: ['me'], at: '2026-12-19T01:00:00Z', body: 'Saturday?' }] }
    act(() => mergeThreads([lunch]))
    const { form } = open('reply:t-lunch')
    act(() => mergeThreads([{ ...lunch, messages: [...lunch.messages, { id: 'm-kai', from: 'kai', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Sunday' }] }]))
    press(form(), 'Draft a reply')
    await waitFor(() => expect(form().querySelector('.ProseMirror')!.textContent).toMatch(/get back to you shortly/))
    expect(form().querySelector('.ProseMirror')!.textContent).toMatch(/^Hi Tess,/)
    act(() => mergeThreads([], ['t-lunch']))
  })

  it('Draft a reply in a follow-up to your own message greets no one who has written since: it may not go to them', async () => {
    const lunch: Thread = { ...THREADS[0]!, subject: 'Lunch', id: 't-lunch', messages: [{ id: 'm-mine', from: 'me', to: ['tess'], at: '2026-12-19T01:00:00Z', body: 'Saturday?' }] }
    act(() => mergeThreads([lunch]))
    const { form } = open('reply:t-lunch')
    act(() => mergeThreads([{ ...lunch, messages: [...lunch.messages, { id: 'm-kai', from: 'kai', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Sunday' }] }]))
    expect(addressValue(field(form(), 'To'))).toBe('tess@harbourside.example')
    press(form(), 'Draft a reply')
    await waitFor(() => expect(form().querySelector('.ProseMirror')!.textContent).toMatch(/get back to you shortly/))
    expect(form().querySelector('.ProseMirror')!.textContent).toMatch(/^Hi there,/)
    act(() => mergeThreads([], ['t-lunch']))
  })

  it('a quote that comes late is of the message it was opened on, never another of its conversation', async () => {
    const at = (n: number) => `2026-12-19T0${n}:00:00Z`
    const sam = { id: 'm-sam', from: 'sam', to: ['me'], at: at(1), body: 'Between us two' }
    const tess = { id: 'm-tess', from: 'tess', to: ['me'], at: at(2), body: 'Satur', loaded: false }
    const kai = { id: 'm-kai', from: 'kai', to: ['me'], at: at(3), body: 'Only for you' }
    const lunch: Thread = { ...THREADS[0]!, subject: 'Lunch', id: 't-lunch', messages: [sam, tess] }
    for (const then of [[sam], [sam, tess, kai]]) {
      act(() => mergeThreads([], ['t-lunch']))
      act(() => mergeThreads([lunch]))
      const { id, form } = open('reply:t-lunch')
      act(() => mergeThreads([{ ...lunch, messages: then }]))
      await settle()
      const text = () => form().querySelector('.ProseMirror')!.textContent
      expect(text()).toBe('')
      act(() => mergeThreads([{ ...lunch, messages: [...then.filter(m => m !== tess), { ...tess, body: 'Saturday?', loaded: true }].sort((a, b) => a.at.localeCompare(b.at)) }]))
      await settle()
      expect(text()).toContain('Saturday?')
      expect(text()).not.toMatch(/Between us two|Only for you/)
      act(() => desk.close(id))
      await settle()
    }
    act(() => mergeThreads([], ['t-lunch']))
  })

  describe('a reply begun on another device', () => {
    const at = (n: number) => `2026-12-19T0${n}:00:00Z`
    const base = { ...THREADS[0]!, account: 'me@example.com', subject: 'Lunch' }
    /** Tess's message, a newer one of Sam's in the same conversation, and the reply to Tess's, its quote in it. */
    const lunch: Thread = { ...base, id: 'gmail:me@example.com:t:1', messages: [
      { id: 'm-tess', from: 'tess@example.org', to: ['me'], at: at(1), body: 'Saturday?' },
      { id: 'm-sam', from: 'sam@example.org', to: ['me'], at: at(2), body: 'Or Sunday?' },
    ] }
    const reply: Thread = { ...base, id: 't-reply', mailbox: 'drafts', messages: [{
      id: 'm-reply', from: 'me', to: ['tess@example.org', 'kai@example.org'], cc: ['kai@example.org'], at: at(3), body: 'Yes. Saturday?', draft: true,
      html: '<div>Yes.</div><div>Tess wrote:</div><blockquote>Saturday?</blockquote>',
      written: { subject: 'RE: Lunch!', to: 'tess@example.org', cc: 'kai@example.org', answers: { id: 'm-tess', thread: lunch.id } },
    }] }
    const route = `reply@me@example.com:${lunch.id}`
    const text = (form: HTMLElement) => form.querySelector('.ProseMirror')!.textContent
    const bar = (form: HTMLElement) => form.closest('.desk-window')!.querySelector('.desk-titlebar')!.textContent
    /** The reply it is, as written, its quote once. */
    const isReply = (form: HTMLElement, body = 'Yes.Tess wrote:Saturday?') => {
      expect(bar(form)).toMatch(/^Reply/)
      expect(addressValue(field(form, 'To'))).toBe('tess@example.org')
      expect(addressValue(field(form, 'Cc'))).toBe('kai@example.org')
      expect(field(form, 'Subject').value).toBe('RE: Lunch!')
      expect(text(form)).toBe(body)
    }
    beforeEach(() => act(() => mergeThreads([lunch, reply])))
    afterEach(() => act(() => mergeThreads([], ['t-reply', lunch.id])))

    it('opens as that reply, as written, its original not quoted again, though a newer message has come; opened alone, nothing is saved', async () => {
      const { id, form } = open('server-draft:m-reply')
      isReply(form())
      // Its conversation told again: still not quoted.
      act(() => mergeThreads([{ ...lunch, messages: lunch.messages.map(m => ({ ...m, body: `${m.body} ` })) }]))
      await settle()
      isReply(form())
      expect(drafts.dirty).toBe(false)
      act(() => desk.close(id))
      await settle()
      expect(drafts.items).toHaveLength(0)
    })

    it('one left without a quote on purpose isn’t given one, even as its conversation comes after it', async () => {
      act(() => mergeThreads([{ ...reply, messages: [{ ...reply.messages[0]!, html: '<div>Yes.</div>' }] }], [lunch.id]))
      const { form } = open('server-draft:m-reply')
      isReply(form(), 'Yes.')
      act(() => mergeThreads([lunch]))
      await settle()
      isReply(form(), 'Yes.')
    })

    it('stays the same reply once saved, taken over, sent, undone, sent again, and opened from Drafts', async () => {
      // Plain text: the reader beside it draws HTML in a frame happy-dom hasn't got.
      act(() => mergeThreads([{ ...reply, messages: [{ ...reply.messages[0]!, body: 'Yes.\nTess wrote:\n> Saturday?', html: undefined }] }]))
      fireEvent.click(screen.getAllByText('Drafts')[0]!)
      fireEvent.doubleClick(document.querySelector<HTMLElement>('#row-t-reply')!)
      await waitFor(() => expect(document.querySelector('form.compose')).toBeTruthy())
      const form = () => [...document.querySelectorAll<HTMLElement>('form.compose')].at(-1)!
      await write(form(), 'Yes!')
      await act(() => drafts.flushAll())
      const asReply = { kind: 'reply', route, threadId: lunch.id, inReplyTo: 'm-tess', account: 'me@example.com' }
      expect(drafts.items).toHaveLength(1)
      expect(drafts.items[0]).toMatchObject({ ...asReply, server: 'm-reply', to: 'tess@example.org', cc: 'kai@example.org', subject: 'RE: Lunch!' })
      // Taken over: its message goes from the store, its window still open.
      act(() => mergeThreads([], ['t-reply']))
      type(form(), 'Subject', 'RE: Lunch')
      type(form(), 'Subject', 'RE: Lunch!')
      await settle()
      isReply(form(), 'Yes!Tess wrote:> Saturday?')
      const isSent = async () => {
        fireEvent.submit(form())
        await waitFor(() => expect(outbox.items).toHaveLength(1))
        expect(outbox.items[0]!.message).toMatchObject({ inReplyTo: 'm-tess', account: 'me@example.com', to: 'tess@example.org', cc: 'kai@example.org', subject: 'RE: Lunch!' })
        return outbox.items[0]!.message.sendId
      }
      const sendId = await isSent()
      act(() => void reopen(sendId))
      isReply(form(), 'Yes!Tess wrote:> Saturday?')
      expect(await isSent()).toBe(sendId)
      act(() => void outbox.takeBack(sendId))
      // As at the next start, or from Drafts: its conversation not loaded yet.
      act(() => mergeThreads([], [lunch.id]))
      const again = open(`draft:${drafts.items[0]!.id}`)
      isReply(again.form(), 'Yes!Tess wrote:> Saturday?')
      act(() => mergeThreads([lunch]))
      await settle()
      isReply(again.form(), 'Yes!Tess wrote:> Saturday?')
      await act(() => drafts.flushAll())
      expect(drafts.items[0]).toMatchObject(asReply)
      await isSent()
    })

    it('one that answers no message its account holds is a new message, sent as one', async () => {
      const { answers: _, ...written } = reply.messages[0]!.written!
      act(() => mergeThreads([{ ...reply, messages: [{ ...reply.messages[0]!, id: 'm-alone', written }] }]))
      const { form } = open('server-draft:m-alone')
      expect(bar(form())).toMatch(/^New Message/)
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message).not.toHaveProperty('inReplyTo')
    })

    it('a forward its provider marked as a reply keeps who it goes to (no one yet) and its words', async () => {
      act(() => mergeThreads([{ ...reply, messages: [{ ...reply.messages[0]!, to: ['me'], cc: [], html: '<div>Forwarded message</div>', written: { subject: 'Fwd: Lunch', to: '', cc: '', answers: { id: 'm-tess', thread: lunch.id } } }] }]))
      const { form } = open('server-draft:m-reply')
      await settle()
      expect(addressValue(field(form(), 'To'))).toBe('')
      expect(field(form(), 'Subject').value).toBe('Fwd: Lunch')
      expect(text(form())).toBe('Forwarded message')
      fireEvent.submit(form())
      await settle()
      expect(outbox.items).toHaveLength(0)
    })
  })

  describe('opening a draft from the Drafts place', () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi Tess', draft: true }] }
    const forms = () => document.querySelectorAll('form.compose')
    const row = () => document.querySelector<HTMLElement>('#row-t-web')!
    const list = () => row().closest<HTMLElement>('[role="listbox"]')!
    beforeEach(() => {
      act(() => mergeThreads([made]))
      fireEvent.click(screen.getAllByText('Drafts')[0]!)
    })
    afterEach(() => act(() => void mergeThreads([], ['t-web'])))

    it('a click on one made elsewhere reads it, a double-click opens it, its text ready to go on with, and again brings its window forward', async () => {
      fireEvent.click(row())
      await settle()
      expect(row().getAttribute('aria-selected')).toBe('true')
      expect(forms()).toHaveLength(0)
      fireEvent.doubleClick(row())
      await waitFor(() => expect(forms()).toHaveLength(1))
      expect(forms()[0]!.querySelector('.ProseMirror')!.textContent).toBe('Hi Tess')
      await waitFor(() => expect(document.activeElement?.classList.contains('ProseMirror')).toBe(true))
      act(() => desk.focus('mail'))
      fireEvent.doubleClick(row())
      await settle()
      expect(forms()).toHaveLength(1)
      expect(desk.getState().stack.at(-1)).toMatch(/^compose/)
    })

    it('Return on it opens it; held down, or with a modifier, it does not', async () => {
      fireEvent.click(row())
      fireEvent.keyDown(list(), { key: 'Enter', repeat: true })
      fireEvent.keyDown(list(), { key: 'Enter', ctrlKey: true })
      await settle()
      expect(forms()).toHaveLength(0)
      fireEvent.keyDown(list(), { key: 'Enter' })
      await waitFor(() => expect(forms()).toHaveLength(1))
    })

    it('the Message menu opens it, and shows the command dimmed on mail that holds no draft', async () => {
      const item = async () => {
        fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
        return screen.findByRole('menuitem', { name: 'Open draft' })
      }
      fireEvent.click(row())
      await settle()
      fireEvent.click(await item())
      await waitFor(() => expect(forms()).toHaveLength(1))
      act(() => desk.close(desk.getState().stack.at(-1)!))
      fireEvent.click(screen.getAllByText('Inbox')[0]!)
      await settle()
      expect((await item()).getAttribute('aria-disabled')).toBe('true')
    })

    it('the button above the message opens it; mail that holds no draft has none, and a double-click there opens nothing', async () => {
      fireEvent.click(row())
      fireEvent.click(await screen.findByRole('button', { name: 'Open draft' }))
      await waitFor(() => expect(forms()).toHaveLength(1))
      act(() => desk.close(desk.getState().stack.at(-1)!))
      fireEvent.click(screen.getAllByText('Inbox')[0]!)
      await settle()
      expect(screen.queryByRole('button', { name: 'Open draft' })).toBeNull()
      const mail = document.querySelector<HTMLElement>('.row')!
      fireEvent.doubleClick(mail)
      fireEvent.keyDown(mail.closest('[role="listbox"]')!, { key: 'Enter' })
      await settle()
      expect(forms()).toHaveLength(0)
    })

    it('says where each was written only while both kinds are there; a double-click on one written here opens that one alone', async () => {
      expect(screen.queryByText('Written elsewhere')).toBeNull()
      for (const n of [1, 2]) {
        const { id, form } = open()
        type(form(), 'Subject', `Here ${n}`)
        act(() => desk.close(id))
        await waitFor(() => expect(drafts.items).toHaveLength(n))
      }
      expect(screen.getByRole('heading', { name: 'Written here' })).toBeTruthy()
      expect(screen.getByRole('heading', { name: 'Written elsewhere' })).toBeTruthy()
      // The browser's second press of a double-click lands on the row that moved up.
      const first = document.querySelector<HTMLElement>('.draft-open')!
      fireEvent.click(first, { detail: 1 })
      await waitFor(() => expect(document.querySelectorAll('.draft-open')).toHaveLength(1))
      fireEvent.click(document.querySelector<HTMLElement>('.draft-open')!, { detail: 2 })
      await settle()
      expect(forms()).toHaveLength(1)
    })

    it('one made elsewhere to no one yet says so', () => {
      act(() => mergeThreads([{ ...made, messages: [{ ...made.messages[0]!, to: ['me'], written: { subject: '', to: '', cc: '' } }] }]))
      expect(row().textContent).toContain('No recipients')
    })
  })

  it('a draft made elsewhere in a conversation is neither quoted, forwarded nor answered: nothing in it was sent', async () => {
    act(() => mergeThreads([{ ...THREADS[0]!, id: 't-half', subject: 'Lease', messages: [
      { id: 'm-tess', from: 'tess', to: ['me'], at: '2026-12-19T01:00:00Z', body: 'Shall we sign?' },
      { id: 'm-half', from: 'me', to: ['sam'], at: '2026-12-19T02:00:00Z', body: 'Between us, offer less', draft: true },
    ] }]))
    for (const mode of ['replyAll', 'forward']) {
      const { form } = open(`${mode}:t-half`)
      expect(addressValue(field(form(), 'To'))).not.toContain(person('sam').email)
      expect(form().querySelector('.ProseMirror')!.textContent).toContain('Shall we sign?')
      expect(form().querySelector('.ProseMirror')!.textContent).not.toContain('offer less')
    }
    act(() => mergeThreads([], ['t-half']))
  })

  it('a draft made elsewhere opens with its lines as written: none run together, no empty one added', () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'Prices', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: '10 20', html: '<div class="mail-body"><div dir="ltr"><font face="Arial">Pay 10<br></font>20</div></div>', draft: true }] }
    act(() => mergeThreads([made]))
    const { form } = open('server-draft:m-web')
    const lines = form().querySelector('.ProseMirror')!
    expect(lines.children).toHaveLength(1)
    expect(lines.querySelector('p')!.innerHTML).toBe('Pay 10<br>20')
    act(() => void mergeThreads([], ['t-web']))
  })

  it('a draft made elsewhere, sent or saved as it opened, goes with its words alone: none of its styling, the HTML and the text the same', async () => {
    const html = '<div class="mail-body"><style>p { color: red }</style><div dir="ltr" style="font-family: Georgia"><font face="Arial" color="#c00">Friday  works, </font><b style="color: blue">Tess</b>.<br></div><section data-from="web"><h2 style="margin: 0">See <a href="https://example.org/menu" style="color: red" target="_blank">the menu</a></h2></section><ul type="disc"><li class="x"><u>Soup</u></li></ul></div>'
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'Lunch', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: 'Friday works', html, draft: true }] }
    act(() => mergeThreads([made]))
    const plain = (sent: string) => {
      const page = new DOMParser().parseFromString(sent, 'text/html').body
      expect(new Set([...page.querySelectorAll('*')].map(e => e.localName))).toEqual(new Set(['p', 'strong', 'a', 'ul', 'li']))
      expect(new Set([...page.querySelectorAll('*')].flatMap(e => [...e.attributes].map(a => a.name)))).toEqual(new Set(['href', 'rel'])) // The editor's own `rel`, as on any link.
    }
    const { form } = open('server-draft:m-web')
    fireEvent.submit(form())
    const { message } = outbox.items[0]!
    plain(message.html)
    expect(message.html).toContain('Friday works, <strong>Tess</strong>.')
    expect(message.text).toBe(toPlainText(fromHTML(message.html)))
    expect(message.text).toContain('Friday works, Tess.')
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]!.html).toBe(message.html)
    // Undo Send, and sent again unchanged: the same message.
    act(() => void reopen(message.sendId))
    await settle()
    fireEvent.submit(form())
    expect(outbox.items.map(i => i.message)).toEqual([message])
    outbox.takeBack(message.sendId)
    await drafts.remove(drafts.items[0]!.id)
    // Only its subject changed: kept the same way.
    const again = open('server-draft:m-web')
    type(again.form(), 'Subject', 'Lunch on Friday')
    act(() => desk.close(again.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]!.html).toBe(message.html)
    act(() => void mergeThreads([], ['t-web']))
  })

  it("a draft made elsewhere with a table keeps its cells apart in the message", () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'Prices', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: '10 20', html: '<table><tbody><tr><td>10</td><th width="9">20</th></tr><tr><td>30</td></tr></tbody></table>', draft: true }] }
    act(() => mergeThreads([made]))
    const { form } = open('server-draft:m-web')
    expect([...form().querySelectorAll('.ProseMirror p')].map(p => p.textContent)).toEqual(['10', '20', '30'])
    act(() => mergeThreads([], ['t-web']))
  })
})

describe('A forward whose text is still on its way (#86)', () => {
  const words = 'The whole of it, to the last word.'
  const thread = (over: Partial<Thread['messages'][number]> = {}): Thread => ({ ...THREADS[0]!, id: 't-fwd', subject: 'Lease', messages: [
    { id: 'm-fwd', from: 'tess', to: ['me'], at: '2026-12-19T01:00:00Z', body: 'The whole', loaded: false, ...over },
  ] })
  /** The service's answers, one at a time: each ask for the text waits for the next. */
  let asks: ((r: Response | Error) => void)[] = []
  const answer = (r: Response | Error) => act(async () => {
    asks.shift()!(r)
    await new Promise(done => setTimeout(done, 20))
  })
  const body = (text: string | null, fetched = true) => Response.json({ messages: [{ id: 'm-fwd', text, html: null, remoteImages: false, fetched }] })
  const text = (form: HTMLElement) => form.querySelector('.ProseMirror')!.textContent
  const sendButton = (form: HTMLElement) => within(form).getByRole<HTMLButtonElement>('button', { name: 'Send' })
  const forward = async () => {
    const w = open('forward:t-fwd')
    type(w.form(), 'To', 'sam@example.org')
    await write(w.form(), 'See below')
    return w
  }

  beforeEach(() => {
    asks = []
    vi.stubGlobal('fetch', (url: string) => new Promise<Response>((ok, no) => {
      if (!String(url).endsWith('/bodies')) return no(new TypeError('offline'))
      asks.push(r => (r instanceof Error ? no(r) : ok(r)))
    }))
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    render(<App />)
    act(() => mergeThreads([thread()]))
  })
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    await settle()
    while (asks.length) await answer(new TypeError('offline'))
    cleanup()
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
    act(() => mergeThreads([], ['t-fwd']))
    for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
    for (const d of [...drafts.items]) await drafts.remove(d.id)
  })

  it('says it is coming, then holds it; a draft saved meanwhile then has it too', async () => {
    const { form } = await forward()
    expect(within(form()).getByText('Getting the forwarded text')).toBeTruthy()
    expect(text(form())).toBe('See below')
    await act(() => drafts.flushAll())
    expect(drafts.items[0]!.html).not.toContain(words)
    await answer(body(words))
    expect(text(form())).toContain(words)
    expect(within(form()).queryByText(/Getting the forwarded/)).toBeNull()
    await act(() => drafts.flushAll())
    expect(drafts.items[0]!.html).toContain(words)
  })

  describe('a reply kept before the text it answers was here (#140)', () => {
    const quotes = (form: HTMLElement) => form.querySelectorAll('.ProseMirror blockquote').length
    /** Its text, come: a reply's is loaded with its conversation. */
    const comes = async () => {
      act(() => mergeThreads([thread({ body: words, loaded: true })]))
      await settle()
    }
    const kept = async (route = 'reply:t-fwd') => {
      const w = open(route)
      await write(w.form(), 'Yes, Friday')
      act(() => desk.close(w.id))
      await waitFor(() => expect(drafts.items).toHaveLength(1))
      await settle()
      expect(drafts.items[0]!.html).not.toContain('<blockquote')
      return () => open(`draft:${drafts.items[0]!.id}`)
    }

    it.each(['reply', 'replyAll'])('%s: opened again it has the quote below what was written, once, and is then a draft like any other', async mode => {
      const again = await kept(`${mode}:t-fwd`)
      await comes()
      const first = again()
      await settle()
      expect(text(first.form())).toMatch(/^Yes, Friday.*wrote:/)
      expect(text(first.form())).toContain(words)
      expect(within(first.form()).queryByText(/forward/i)).toBeNull()
      act(() => desk.close(first.id))
      await settle()
      expect(drafts.items[0]!).toMatchObject({ route: `${mode}:t-fwd`, kind: mode })
      expect(drafts.items[0]!.html).toContain(words)
      const second = again()
      await settle()
      expect(quotes(second.form())).toBe(1)
      fireEvent.submit(second.form())
      expect(outbox.items[0]!.message.text).toContain(words)
    })

    it('opened again before the text is here, it gets it when it comes; and one deleted from it stays out', async () => {
      const again = await kept()
      const first = again()
      expect(quotes(first.form())).toBe(0)
      await comes()
      expect(quotes(first.form())).toBe(1)
      await act(async () => {
        first.form().querySelector('.ProseMirror')!.innerHTML = '<p>Yes, Friday</p>'
        await new Promise(r => setTimeout(r, 50))
      })
      act(() => desk.close(first.id))
      await settle()
      const second = again()
      await settle()
      expect(quotes(second.form())).toBe(0)
    })

    it('still in its first window as the text comes, it is kept with it though nothing more is typed, and opened again quotes once', async () => {
      const w = open('reply:t-fwd')
      await write(w.form(), 'Yes, Friday')
      await act(() => drafts.flushAll())
      expect(drafts.items[0]!.route).toBe('reply=m-fwd+:t-fwd')
      await comes()
      await act(() => drafts.flushAll())
      expect(drafts.items[0]!.route).toBe('reply:t-fwd')
      expect(drafts.items[0]!.html).toContain(words)
      act(() => desk.close(w.id))
      await settle()
      const { form } = open(`draft:${drafts.items[0]!.id}`)
      await settle()
      expect(quotes(form())).toBe(1)
    })

    it('kept with only its subject changed, it opens with an empty line above the quote, and Send still asks as nothing is written', async () => {
      const w = open('reply:t-fwd')
      type(w.form(), 'Subject', 'Re: The lease')
      act(() => desk.close(w.id))
      await waitFor(() => expect(drafts.items).toHaveLength(1))
      await comes()
      const { form } = open(`draft:${drafts.items[0]!.id}`)
      await settle()
      expect(quotes(form())).toBe(1)
      expect(form().querySelector('.ProseMirror')!.firstElementChild!.textContent).toBe('')
      fireEvent.submit(form())
      expect(outbox.items).toHaveLength(0)
      expect(screen.getByText('Send this message with nothing written?')).toBeTruthy()
    })

    it('its text here as it opens, the quote is in what is saved and sent, HTML and text alike', async () => {
      const again = await kept()
      await comes()
      const { form } = again()
      await settle()
      expect(quotes(form())).toBe(1)
      type(form(), 'Subject', 'Re: The lease')
      await act(() => drafts.flushAll())
      expect(drafts.items[0]).toMatchObject({ route: 'reply:t-fwd', subject: 'Re: The lease' })
      expect(drafts.items[0]!.html).toContain(words)
      fireEvent.submit(form())
      const { message } = outbox.items[0]!
      expect(message.html).toContain(words)
      expect(message.text).toBe(toPlainText(fromHTML(message.html)))
    })

    it('opened at launch before its conversation is here, it gets the quote as that comes, and is saved with it; who it goes to, from and answers stay', async () => {
      const scoped = { ...thread(), account: 'me@example.com' }
      act(() => mergeThreads([scoped]))
      const again = await kept('reply@me@example.com:t-fwd')
      const { to, account, inReplyTo } = drafts.items[0]!
      expect({ account, inReplyTo }).toEqual({ account: 'me@example.com', inReplyTo: 'm-fwd' })
      act(() => mergeThreads([], ['t-fwd']))
      const { form } = again()
      await settle()
      const came = { ...thread({ body: words, loaded: true }), account: 'me@example.com' }
      act(() => mergeThreads([{ ...came, messages: [...came.messages, { id: 'm-new', from: 'sam', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Not this', loaded: true }] }]))
      await settle()
      expect(text(form())).toMatch(/^Yes, Friday.*wrote:/)
      expect(text(form())).not.toContain('Not this')
      await act(() => drafts.flushAll())
      expect(drafts.items[0]).toMatchObject({ route: 'reply@me@example.com:t-fwd', kind: 'reply', to, account, inReplyTo })
      expect(drafts.items[0]!.html).toContain(words)
    })

    it('one whose Send was pressed before Mail stopped opens as it was sent, and goes so again', async () => {
      const again = await kept()
      drafts.add({ ...drafts.items[0]!, rev: drafts.items[0]!.rev + 1, sendId: 'id-0000000000000140' })
      await comes()
      const { form } = again()
      await settle()
      expect(quotes(form())).toBe(0)
      fireEvent.submit(form())
      expect(outbox.items[0]!.message).toMatchObject({ sendId: 'id-0000000000000140', text: 'Yes, Friday' })
    })

    it('quotes the message it was begun from, whatever has come to the conversation since', async () => {
      const again = await kept()
      const newer = { id: 'm-new', from: 'tess', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Not this', loaded: true }
      act(() => mergeThreads([{ ...thread({ body: words, loaded: true }), messages: [...thread({ body: words, loaded: true }).messages, newer] }]))
      const { form } = again()
      await settle()
      expect(text(form())).toContain(words)
      expect(text(form())).not.toContain('Not this')
    })

    it('names the thread that holds the message it quotes, to be asked for after a restart (#368)', async () => {
      const first = { ...thread(), id: 't-first', conversation: 't-first', messages: [{ id: 'm-first', from: 'tess', to: ['me'], at: '2026-12-18T01:00:00Z', body: 'Before it', loaded: true }] }
      act(() => mergeThreads([first, { ...thread(), conversation: 't-first' }]))
      const again = await kept('reply:t-first')
      expect(drafts.items[0]!).toMatchObject({ route: 'reply=m-fwd+:t-fwd', threadId: 't-first' })
      act(() => mergeThreads([], ['t-first', 't-fwd']))
      await comes()
      const { form } = again()
      await settle()
      expect(text(form())).toMatch(/^Yes, Friday/)
      expect(text(form())).toContain(words)
    })

    it('Send neither waits for it nor asks, and Undo Send opens the message as it was sent', async () => {
      const { form } = (await kept())()
      fireEvent.submit(form())
      expect(outbox.items).toHaveLength(1)
      const { message } = outbox.items[0]!
      expect(message.text).toBe('Yes, Friday')
      await comes()
      act(() => void reopen(message.sendId))
      await settle()
      expect(quotes([...document.querySelectorAll<HTMLElement>('form.compose')].at(-1)!)).toBe(0)
    })
  })

  it('left as it opened, it is still no draft once its text has come', async () => {
    const { id, form } = open('forward:t-fwd')
    await answer(body(words))
    expect(text(form())).toContain(words)
    act(() => desk.close(id))
    await settle()
    expect(drafts.items).toHaveLength(0)
  })

  it('Send waits for it, saying so, and then sends once, with it and what was typed meanwhile; Undo Send reopens it whole', async () => {
    const added = vi.fn()
    const off = outbox.watch(e => void (e.kind === 'added' && added()))
    const { id, form } = await forward()
    fireEvent.submit(form())
    fireEvent.submit(form())
    expect(within(form()).getByText(/will be sent once it’s here/)).toBeTruthy()
    expect(sendButton(form()).disabled).toBe(true)
    expect(outbox.items).toHaveLength(0)
    type(form(), 'Subject', 'Fwd: The lease')
    await answer(body(words))
    expect(desk.getState().stack).not.toContain(id)
    expect(added).toHaveBeenCalledOnce()
    const { message } = outbox.items[0]!
    expect(message).toMatchObject({ to: 'sam@example.org', subject: 'Fwd: The lease' })
    expect(message.text).toMatch(/^See below/)
    expect(message.text).toContain(words)
    act(() => void reopen(message.sendId))
    expect(text(form())).toContain(words)
    expect(within(form()).queryByText(/forwarded text/)).toBeNull()
    off()
  })

  it('Don’t send yet stops the wait: the text comes, and nothing is sent', async () => {
    const { id, form } = await forward()
    fireEvent.submit(form())
    press(form(), 'Don’t send yet')
    await answer(body(words))
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
    expect(text(form())).toContain(words)
    expect(sendButton(form()).disabled).toBe(false)
  })

  it('not to be had: it says so, sends nothing, and Try again gets it', async () => {
    const { id, form } = await forward()
    fireEvent.submit(form())
    await answer(new TypeError('offline'))
    expect(within(form()).getByText(/couldn’t get the text.*Check your internet/)).toBeTruthy()
    expect(screen.getByText(/^Not sent\. Mail couldn’t get/)).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    press(form(), 'Try again')
    expect(within(form()).getByText('Getting the forwarded text')).toBeTruthy()
    // The service answers, but couldn't read it: its first words are never passed off as the whole.
    await answer(body(null, false))
    expect(within(form()).getByText(/Check your internet/)).toBeTruthy()
    // Send asks again too, and goes once it is here.
    fireEvent.submit(form())
    expect(within(form()).getByText(/will be sent once/)).toBeTruthy()
    await answer(body(words))
    expect(desk.getState().stack).not.toContain(id)
    expect(outbox.items[0]!.message.text).toContain(words)
  })

  it('Send without it sends what was typed, only when asked', async () => {
    const { form } = await forward()
    await answer(new TypeError('offline'))
    press(form(), 'Send without it')
    expect(outbox.items).toHaveLength(1)
    expect(outbox.items[0]!.message.text.trim()).toBe('See below')
  })

  it('Send without it, after Send waited, with no subject: asked, and Escape leaves Send to be pressed again, as Cancel does (#230)', async () => {
    const { form } = await forward()
    type(form(), 'Subject', '')
    fireEvent.submit(form())
    await answer(new TypeError('offline'))
    for (const close of ['Escape', 'Cancel']) {
      press(form(), 'Send without it')
      const sheet = document.querySelector<HTMLElement>('[role=dialog]')!
      expect(sheet.textContent).toContain('This message has no subject. Send it anyway?')
      if (close === 'Escape') fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
      else press(sheet, 'Cancel')
      await settle()
      expect(document.querySelector('[role=dialog]')).toBeNull()
      expect(outbox.items).toHaveLength(0)
      expect(sendButton(form()).disabled).toBe(false)
    }
  })

  it('its message filed or deleted elsewhere while it loads: says it is no longer in Mail', async () => {
    vi.stubGlobal('fetch', (url: string) => (String(url).endsWith('/bodies')
      ? new Promise<Response>(ok => asks.push(r => ok(r as Response)))
      : Promise.resolve(Response.json({ me: null, threads: [], next: null }))))
    const { form } = await forward()
    act(() => mergeThreads([], ['t-fwd']))
    await answer(body(words))
    expect(within(form()).getByText(/no longer in Mail/)).toBeTruthy()
    press(form(), 'Try again')
    await settle()
    expect(within(form()).getByText(/no longer in Mail/)).toBeTruthy()
    expect(text(form())).toBe('See below')
  })

  it('one whose text its server no longer gives is not forwarded as its first words', async () => {
    const { form } = await forward()
    await answer(body(null))
    expect(within(form()).getByText(/no longer gives the text/)).toBeTruthy()
    expect(within(form()).queryByRole('button', { name: 'Try again' })).toBeNull()
    // Nor once its thread is loaded again.
    act(() => mergeThreads([thread()]))
    expect(text(form())).toBe('See below')
  })

  it('a draft closed before the text came says so when opened again, and can have it', async () => {
    const first = await forward()
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    await answer(body(words))
    const again = open(`draft:${drafts.items[0]!.id}`)
    expect(text(again.form())).toBe('See below')
    expect(within(again.form()).getByText(/you’re forwarding isn’t included/)).toBeTruthy()
    press(again.form(), 'Include it')
    await settle()
    expect(text(again.form())).toContain(words)
    act(() => desk.close(again.id))
    await settle()
    const whole = open(`draft:${drafts.items[0]!.id}`)
    expect(text(whole.form())).toContain(words)
    expect(within(whole.form()).queryByText(/you’re forwarding/)).toBeNull()
  })

  it('closed with only To changed, the text come or not: kept whole, or said to be without it, never half of it', async () => {
    for (const came of [true, false]) {
      const first = open('forward:t-fwd')
      type(first.form(), 'To', 'sam@example.org')
      if (came) await answer(body(words))
      act(() => desk.close(first.id))
      await waitFor(() => expect(drafts.items.map(d => [d.to, d.open])).toEqual([['sam@example.org', false]]))
      if (!came) await answer(body(words))
      const again = open(`draft:${drafts.items[0]!.id}`)
      if (!came) {
        expect(text(again.form())).toBe('')
        fireEvent.submit(again.form())
        expect(outbox.items).toHaveLength(0)
        press(again.form(), 'Include it')
        await settle()
      }
      expect(within(again.form()).queryByText(/you’re forwarding/)).toBeNull()
      expect(text(again.form())).toContain(words)
      fireEvent.submit(again.form())
      const { message } = outbox.items[0]!
      expect(message.text).toContain(words)
      expect(message.html).toContain(words)
      await waitFor(() => expect(drafts.items[0]!.html).toBe(message.html))
      outbox.takeBack(message.sendId)
      await drafts.remove(drafts.items[0]!.id)
      act(() => mergeThreads([], ['t-fwd']))
      act(() => mergeThreads([thread()]))
    }
  })

  it('a draft kept without it still names its message: another come to the conversation before it closed isn’t taken for it', async () => {
    const first = await forward()
    const newer = { id: 'm-new', from: 'tess', to: ['me'], at: '2026-12-19T02:00:00Z', body: 'Not this', loaded: true }
    act(() => mergeThreads([{ ...thread(), messages: [...thread().messages, newer] }]))
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    await answer(body(words))
    const again = open(`draft:${drafts.items[0]!.id}`)
    press(again.form(), 'Include it')
    await settle()
    expect(text(again.form())).toContain(words)
    expect(text(again.form())).not.toContain('Not this')
  })

  it('a draft kept without it finds its message again in whichever thread of the conversation holds it', async () => {
    const other = { ...thread(), id: 't-first', conversation: 't-first', messages: [{ id: 'm-first', from: 'tess', to: ['me'], at: '2026-12-18T01:00:00Z', body: 'Before it', loaded: true }] }
    act(() => mergeThreads([other, { ...thread(), conversation: 't-first' }]))
    const first = open('forward:t-first')
    await write(first.form(), 'See below')
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    await answer(body(null, false))
    // After a restart neither thread is here: each is asked for by its own id.
    act(() => mergeThreads([], ['t-first', 't-fwd']))
    const bodies = globalThis.fetch
    const json = (id: string, m: string) => ({ id, conversation: 't-first', subject: 'Lease', mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1,
      latest: { id: m, from: null, to: [], at: '2026-12-19T01:00:00Z', snippet: 'The whole' },
      messages: [{ id: m, from: { email: 'tess@harbourside.example', name: 'Tess Calder' }, to: [], at: '2026-12-19T01:00:00Z', snippet: 'The whole' }] })
    const held = [json('t-first', 'm-first'), json('t-fwd', 'm-fwd')]
    vi.stubGlobal('fetch', (url: string) => (String(url).endsWith('/bodies') ? bodies(url) : Promise.resolve(Response.json({ me: null, threads: held.filter(t => decodeURIComponent(url).split('=')[1]!.split(',').includes(t.id)), next: null }))))
    const again = open(`draft:${drafts.items[0]!.id}`)
    press(again.form(), 'Include it')
    await settle()
    await answer(body(words))
    expect(text(again.form())).toContain(words)
    act(() => mergeThreads([], ['t-first']))
  })

  it('a draft kept without it says so though what was typed holds a quote of its own', async () => {
    const first = await forward()
    await act(async () => {
      first.form().querySelector('.ProseMirror')!.innerHTML = '<p>See below</p><blockquote><p>What Sam said</p></blockquote>'
      await new Promise(r => setTimeout(r, 50))
    })
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(drafts.items[0]!.html).toContain('<blockquote')
    const again = open(`draft:${drafts.items[0]!.id}`)
    fireEvent.submit(again.form())
    expect(outbox.items).toHaveLength(0)
    expect(within(again.form()).getByText(/you’re forwarding isn’t included/)).toBeTruthy()
    press(again.form(), 'Include it')
    await answer(body(words))
    act(() => desk.close(again.id))
    await settle()
    const whole = open(`draft:${drafts.items[0]!.id}`)
    expect(within(whole.form()).queryByText(/you’re forwarding/)).toBeNull()
    fireEvent.submit(whole.form())
    expect(outbox.items[0]!.message.text).toContain(words)
  })

  it('Undo takes back what was typed, never the forwarded text that came meanwhile', async () => {
    const { form } = await forward()
    await answer(body(words))
    const editor = form().querySelector<HTMLElement>('.ProseMirror')!
    for (let i = 0; i < 4; i++) fireEvent.keyDown(editor, { key: 'z', code: 'KeyZ', keyCode: 90, ctrlKey: true })
    expect(text(form())).not.toContain('See below')
    expect(text(form())).toContain(words)
  })

  it('a draft kept without it finds its message filed on another device meanwhile, under a new id, in its conversation', async () => {
    const messageId = '<lease@harbourside.example>'
    const other = { ...thread(), id: 't-first', conversation: 't-first', messages: [{ id: 'm-first', from: 'tess', to: ['me'], at: '2026-12-18T01:00:00Z', body: 'Before it', loaded: true }] }
    act(() => mergeThreads([other, { ...thread({ messageId }), conversation: 't-first' }]))
    const first = open('forward:t-first')
    await write(first.form(), 'See below')
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    await answer(body(null, false))
    act(() => mergeThreads([{ ...thread({ id: 'm-filed', messageId, body: words, loaded: true }), id: 't-filed', conversation: 't-first' }], ['t-fwd']))
    const again = open(`draft:${drafts.items[0]!.id}`)
    press(again.form(), 'Include it')
    await settle()
    expect(text(again.form())).toContain(words)
    expect(text(again.form())).not.toContain('Before it')
    act(() => mergeThreads([], ['t-first', 't-filed']))
  })

  it('a draft kept without it isn’t sent so by Send, only by Send without it', async () => {
    const first = await forward()
    fireEvent.submit(first.form())
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    const again = open(`draft:${drafts.items[0]!.id}`)
    fireEvent.submit(again.form())
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. Choose Include it or Send without it.')).toBeTruthy()
    press(again.form(), 'Send without it')
    expect(outbox.items).toHaveLength(1)
  })

  it('a text too long to be kept whole: says so, or as it goes when Send waited for it', async () => {
    const cut = 'Only the first 100,000 characters of the forwarded message’s text are included.'
    const first = await forward()
    const second = await forward()
    fireEvent.submit(first.form())
    await answer(body('x'.repeat(100_000)))
    expect(outbox.items).toHaveLength(1)
    expect(within(second.form()).getByText(cut)).toBeTruthy()
    expect(screen.getAllByText(cut)).toHaveLength(2)
  })

  it('a window opened before its mail is here gets the message by its thread, then its text, and then knows its files', async () => {
    act(() => mergeThreads([], ['t-fwd']))
    const bodies = globalThis.fetch
    const json = { id: 't-fwd', subject: 'Lease', mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1,
      latest: { id: 'm-fwd', from: null, to: [], at: '2026-12-19T01:00:00Z', snippet: 'The whole' },
      messages: [{ id: 'm-fwd', from: { email: 'tess@harbourside.example', name: 'Tess Calder' }, to: [], at: '2026-12-19T01:00:00Z', snippet: 'The whole' }] }
    vi.stubGlobal('fetch', (url: string) => (String(url).endsWith('/bodies') ? bodies(url) : Promise.resolve(Response.json({ me: null, threads: [json], next: null }))))
    const { form } = await forward()
    await settle()
    expect(field(form(), 'Subject').value).toBe('Fwd: Lease')
    expect(text(form())).toBe('See below')
    await answer(body(words))
    expect(text(form())).toContain(words)
    expect(within(form()).queryByText(/you’re forwarding/)).toBeNull()
  })

  it('closing the window while it waits sends nothing, says so, and keeps the draft', async () => {
    const { id, form } = await forward()
    fireEvent.submit(form())
    act(() => desk.close(id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    expect(screen.getByText('Not sent. The message is in Drafts.')).toBeTruthy()
    await answer(body(words))
    expect(outbox.items).toHaveLength(0)
    expect(drafts.items[0]!.html).toContain('See below')
  })

  it('its files are on it once its text is here, each removable, and go with it', async () => {
    const files = THREADS.flatMap(t => t.messages).find(m => m.attachments?.length)!.attachments!
    act(() => mergeThreads([thread({ attachments: [files[0]!] })]))
    const { form } = await forward()
    // Known only with its text: nothing is listed, or promised, before.
    expect(within(form()).queryByRole('list', { name: 'Attachments' })).toBeNull()
    await answer(body(words))
    expect(within(form()).queryByText(/aren’t included|isn’t included/)).toBeNull()
    expect(within(form()).getByRole('button', { name: `Remove ${files[0]!.name}` })).toBeTruthy()
    fireEvent.submit(form())
    expect(outbox.items[0]!.message.attachments).toHaveLength(1)
  })

  it('files known only as its text comes, Send waiting: they go with it', async () => {
    const files = THREADS.flatMap(t => t.messages).find(m => m.attachments?.length)!.attachments!
    const { form } = await forward()
    fireEvent.submit(form())
    act(() => mergeThreads([thread({ attachments: [files[0]!, { ...files[0]!, id: 'a-2' }] })]))
    await answer(body(words))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.attachments).toHaveLength(2)
  })

  it('closed before its text came, then included: its files come too', async () => {
    const files = THREADS.flatMap(t => t.messages).find(m => m.attachments?.length)!.attachments!
    act(() => mergeThreads([thread({ attachments: [files[0]!] })]))
    const first = await forward()
    act(() => desk.close(first.id))
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    await answer(body(words))
    const again = open(`draft:${drafts.items[0]!.id}`)
    expect(within(again.form()).queryByRole('list', { name: 'Attachments' })).toBeNull()
    press(again.form(), 'Include it')
    await settle()
    expect(within(again.form()).getAllByRole('button', { name: `Remove ${files[0]!.name}` })).toHaveLength(1)
    act(() => desk.close(again.id))
    await settle()
    const whole = open(`draft:${drafts.items[0]!.id}`)
    await settle()
    expect(within(whole.form()).getAllByRole('button', { name: `Remove ${files[0]!.name}` })).toHaveLength(1)
  })

  it('a reply doesn’t wait for its quote', async () => {
    const { form } = open('reply:t-fwd')
    await write(form(), 'Yes')
    expect(within(form()).queryByText(/Getting/)).toBeNull()
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(1)
  })
})

describe('Return never sends; a message with nothing in it is asked about (#230)', () => {
  beforeEach(() => void render(<App />))
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    await settle()
    cleanup()
    for (const d of [...drafts.items]) await drafts.remove(d.id)
    for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
  })

  /** Types [value] in a field as a person does, the caret at its end, so the list of people is asked for. */
  const typeIn = (input: HTMLInputElement, value: string) =>
    act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value')!.set!.call(input, value)
      input.setSelectionRange(value.length, value.length)
      fireEvent(input, new Event('input', { bubbles: true }))
    })
  /**
   * Return in [input] as a browser has it: the page hears the key first, and left alone in a field of a form with a
   * submit button, it presses that button (HTML's implicit submission, which happy-dom doesn't do).
   */
  const pressReturn = (input: HTMLInputElement) => {
    input.focus()
    const e = createEvent.keyDown(input, { key: 'Enter' })
    fireEvent(input, e)
    const button = input.form && [...input.form.elements].find((b): b is HTMLButtonElement => (b as HTMLButtonElement).type === 'submit')
    if (!e.defaultPrevented && button && !button.disabled) fireEvent.click(button)
  }
  const people = () => document.querySelector<HTMLElement>('.desk-token-suggestions')
  const dialog = () => document.querySelector<HTMLElement>('[role=dialog]')

  it('the list opens with no one highlighted; ↓ then Return takes the suggestion, and sends nothing (#671)', async () => {
    const { id, form } = open()
    const to = field(form(), 'To')
    await typeIn(to, 'te')
    await waitFor(() => expect(people()?.children).toHaveLength(1))
    // Nothing highlighted: Return would take no one.
    expect(people()!.querySelector('[aria-selected=true]')).toBeNull()
    expect(to.getAttribute('aria-activedescendant')).toBeNull()
    fireEvent.keyDown(to, { key: 'ArrowDown' })
    expect(people()!.querySelector('[aria-selected=true]')!.textContent).toContain('Tess Calder')
    pressReturn(to)
    expect(tokensOf(to)).toEqual(['Tess Calder <tess@harbourside.example>'])
    expect(tokenNamed(to, 'Tess Calder')).toBeTruthy()
    expect(to.value).toBe('')
    expect(people()).toBeNull()
    // The list closed, the address a token: Return again sends nothing either.
    pressReturn(to)
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(dialog()).toBeNull()
    expect(desk.getState().stack).toContain(id)
  })

  it.each(['Enter', 'Tab', ','])('%s with no one highlighted makes a token of exactly what was typed, never the suggestion (#671)', async key => {
    const { form } = open()
    const to = field(form(), 'To')
    await typeIn(to, 'te')
    await waitFor(() => expect(people()).not.toBeNull())
    if (key === 'Enter') pressReturn(to)
    else fireEvent.keyDown(to, { key })
    expect(tokensOf(to)).toEqual(['te'])
    expect(to.value).toBe('')
    expect(people()).toBeNull()
    await settle()
    expect(outbox.items).toHaveLength(0)
  })

  it('↓ then ↑ back to the text: Return takes the text as typed (#671)', async () => {
    const { form } = open()
    const to = field(form(), 'To')
    await typeIn(to, 'te')
    await waitFor(() => expect(people()).not.toBeNull())
    fireEvent.keyDown(to, { key: 'ArrowDown' })
    fireEvent.keyDown(to, { key: 'ArrowUp' })
    pressReturn(to)
    expect(tokensOf(to)).toEqual(['te'])
  })

  it('Return in To, Cc and Subject sends nothing; Send sends', async () => {
    drafts.add({ id: 'd-cc', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: 'sam@example.org', bcc: '', subject: 'Hi', html: '<p>Hi both</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { form } = open('draft:d-cc')
    await settle()
    for (const label of ['To', 'Cc', 'Subject']) pressReturn(field(form(), label))
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(dialog()).toBeNull()
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', cc: 'sam@example.org', subject: 'Hi' })
  })

  it('Return in Cc, with no one in To, sends nothing either', async () => {
    drafts.add({ id: 'd-cc-return', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: '', cc: 'sam@example.org', bcc: '', subject: 'Hi', html: '<p>Hi Sam</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { form } = open('draft:d-cc-return')
    await settle()
    for (const label of ['To', 'Cc']) pressReturn(field(form(), label))
    await settle()
    expect(outbox.items).toHaveLength(0)
  })

  it('nothing written and no subject: asked, Cancel the default, where focus starts, and what Return does; Send sends', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(0)
    expect(dialog()!.textContent).toContain('Send this message with no subject and nothing written?')
    const cancel = within(dialog()!).getByRole('button', { name: 'Cancel' })
    await waitFor(() => expect(document.activeElement).toBe(cancel))
    expect(cancel.dataset.intent).toBe('default')
    expect(within(dialog()!).getByRole('button', { name: 'Send' }).dataset.intent).toBe('normal')
    // Return anywhere in the sheet that isn't a button presses its default, Cancel.
    fireEvent.keyDown(dialog()!, { key: 'Enter' })
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(0)
    fireEvent.submit(form())
    press(dialog()!, 'Send')
    expect(outbox.items).toHaveLength(1)
  })

  it('no subject alone is asked as Apple Mail asks; nothing written alone too; with both, nothing is', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    await write(form(), 'See you Saturday')
    fireEvent.submit(form())
    expect(dialog()!.textContent).toContain('This message has no subject. Send it anyway?')
    press(dialog()!, 'Cancel')
    type(form(), 'Subject', 'Saturday')
    await write(form(), '')
    fireEvent.submit(form())
    expect(dialog()!.textContent).toContain('Send this message with nothing written?')
    press(dialog()!, 'Cancel')
    await write(form(), 'See you Saturday')
    fireEvent.submit(form())
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
  })

  it('a reply that only quotes is asked about: the quote was written by someone else; a forward as it came is not', async () => {
    const reply = open(`reply:${THREADS[0]!.id}`)
    await settle()
    type(reply.form(), 'To', 'tess@example.org')
    fireEvent.submit(reply.form())
    expect(dialog()!.textContent).toContain('Send this message with nothing written?')
    press(dialog()!, 'Cancel')
    await write(reply.form(), 'Thanks')
    fireEvent.submit(reply.form())
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
    const forward = open(`forward:${THREADS[0]!.id}`)
    await settle()
    type(forward.form(), 'To', 'sam@example.org')
    fireEvent.submit(forward.form())
    await waitFor(() => expect(outbox.items).toHaveLength(2))
    expect(dialog()).toBeNull()
  })

  it('sent anyway, then taken back and sent as it was, it is not asked again', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    fireEvent.submit(form())
    press(dialog()!, 'Send')
    await settle()
    act(() => void reopen(outbox.items[0]!.message.sendId))
    await settle()
    fireEvent.submit(document.querySelector<HTMLElement>('form.compose')!)
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
  })

  it('Return with Shift, Ctrl or Alt, or on the keypad, in To, Cc or Subject sends nothing either', async () => {
    drafts.add({ id: 'd-mods', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: 'sam@example.org', bcc: '', subject: 'Hi', html: '<p>Hi both</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { form } = open('draft:d-mods')
    await settle()
    for (const label of ['To', 'Cc', 'Subject']) {
      for (const keys of [{ shiftKey: true }, { ctrlKey: true }, { altKey: true }, { metaKey: true }, { code: 'NumpadEnter' }]) {
        const input = field(form(), label)
        const e = createEvent.keyDown(input, { key: 'Enter', ...keys })
        fireEvent(input, e)
        expect(e.defaultPrevented, `${label} ${JSON.stringify(keys)}`).toBe(true)
      }
    }
    await settle()
    expect(outbox.items).toHaveLength(0)
  })

  it('Return on a focused button other than Send presses that button, and sends nothing', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    const discard = within(form()).getByRole('button', { name: 'Discard' })
    const attach = within(form()).getByRole('button', { name: 'Attach files…' })
    for (const button of [attach, discard]) {
      const e = createEvent.keyDown(button, { key: 'Enter' })
      fireEvent(button, e)
      // A button keeps its own Return: the browser presses it, and it is no submit button.
      expect(e.defaultPrevented).toBe(false)
      expect(button.getAttribute('type')).toBe('button')
    }
    expect(outbox.items).toHaveLength(0)
  })

  it('Cancel keeps what was written, focus back on Send; Escape does the same', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    await write(form(), 'See you Saturday')
    const send = within(form()).getByRole('button', { name: 'Send' })
    send.focus()
    fireEvent.click(send)
    expect(dialog()!.textContent).toContain('This message has no subject. Send it anyway?')
    press(dialog()!, 'Cancel')
    await settle()
    expect(dialog()).toBeNull()
    expect(document.activeElement).toBe(send)
    expect(addressValue(field(form(), 'To'))).toBe('tess@example.org')
    expect(form().querySelector('.ProseMirror')!.textContent).toBe('See you Saturday')
    send.focus()
    fireEvent.click(send)
    fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
    await settle()
    expect(dialog()).toBeNull()
    expect(document.activeElement).toBe(send)
    expect(outbox.items).toHaveLength(0)
  })

  it('Return on the sheet’s Send, reached with Tab, sends it, once', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    fireEvent.submit(form())
    const go = within(dialog()!).getByRole('button', { name: 'Send' })
    go.focus()
    const e = createEvent.keyDown(go, { key: 'Enter' })
    fireEvent(go, e)
    // Not taken for Cancel: a focused button keeps Return, and the browser presses it.
    expect(e.defaultPrevented).toBe(false)
    expect(outbox.items).toHaveLength(0)
    fireEvent.click(go)
    await settle()
    expect(outbox.items).toHaveLength(1)
    expect(dialog()).toBeNull()
  })

  it('a signature, or spaces, alone are nothing written; files with no subject ask only of the subject', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Saturday')
    await act(async () => {
      form().querySelector<HTMLElement>('.ProseMirror')!.innerHTML = '<p>   </p><p>--</p><p>Tess</p>'
      await new Promise(r => setTimeout(r, 50))
    })
    fireEvent.submit(form())
    expect(dialog()!.textContent).toContain('Send this message with nothing written?')
    press(dialog()!, 'Cancel')
    type(form(), 'Subject', '   ')
    await write(form(), 'See you')
    fireEvent.submit(form())
    expect(dialog()!.textContent).toContain('This message has no subject. Send it anyway?')
    press(dialog()!, 'Cancel')
    await settle()
    expect(outbox.items).toHaveLength(0)
  })

  it('no subject and "see attached" with nothing attached: asked one after the other, and sent once', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    await write(form(), 'The lease is attached.')
    const send = within(form()).getByRole('button', { name: 'Send' })
    send.focus()
    fireEvent.click(send)
    // Neither Send's own key nor another of the window's is heard over either question (#770).
    const behind = () => [outbox.items.length, form().textContent, desk.getState().stack]
    expect(dialog()!.textContent).toContain('This message has no subject. Send it anyway?')
    await reachesNothingBehind(dialog()!, behind)
    press(dialog()!, 'Send')
    await settle()
    expect(dialog()!.textContent).toContain('No file is attached')
    await reachesNothingBehind(dialog()!, behind)
    press(dialog()!, 'Cancel')
    await settle()
    expect(dialog()).toBeNull()
    expect(document.activeElement).toBe(send)
    expect(outbox.items).toHaveLength(0)
    // The subject was answered for this message: only the file is asked about again.
    fireEvent.click(send)
    expect(dialog()!.textContent).toContain('No file is attached')
    press(dialog()!, 'Send anyway')
    await settle()
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
  })
})

describe('Message › Send and its key, Ctrl+Shift+D off a Mac (#234)', () => {
  beforeEach(() => void render(<App />))
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    await settle()
    cleanup()
    for (const d of [...drafts.items]) await drafts.remove(d.id)
    for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
  })

  /** Ctrl+Shift+D where focus is, as a person presses it; [repeat]: held down. */
  const sendKey = (at: Element = document.activeElement ?? document.body, repeat = false) =>
    act(() => void fireEvent.keyDown(at, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true, repeat }))
  const sendItem = async () => {
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    return screen.findByRole('menuitem', { name: /^Send/ })
  }
  const dialog = () => document.querySelector<HTMLElement>('[role=dialog]')
  const ready = async (route = 'new') => {
    const opened = open(route)
    type(opened.form(), 'To', 'tess@example.org')
    type(opened.form(), 'Subject', 'Saturday')
    await write(opened.form(), 'See you there.')
    return opened
  }

  /** A message with a subject and words, nothing in To; Bcc shown if [label] is it, and [text] typed in [label], not yet a token. */
  const halfTyped = async (label: string, text: string) => {
    const opened = open()
    type(opened.form(), 'Subject', 'Saturday')
    await write(opened.form(), 'See you there.')
    if (label === 'Bcc') {
      fireEvent.click(within(opened.form()).getByRole('button', { name: 'Add Bcc' }))
      // It takes the keyboard a moment later.
      await settle()
    }
    const at = field(opened.form(), label)
    at.focus()
    fireEvent.change(at, { target: { value: text } })
    expect(tokensOf(at)).toEqual([])
    return opened
  }
  const pressSend = async (how: string, at: Element) => {
    if (how === 'menu') fireEvent.click(await sendItem())
    else sendKey(at)
  }

  it.each([['To', 'menu'], ['Cc', 'menu'], ['Bcc', 'menu'], ['To', 'key'], ['Cc', 'key'], ['Bcc', 'key']])('an address half typed in %s, Send by its %s: it goes to them, %s alone enough (#671)', async (label, how) => {
    const { id, form } = await halfTyped(label, 'tess@example.org')
    await pressSend(how, field(form(), label))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ [label.toLowerCase()]: 'tess@example.org', subject: 'Saturday' })
    expect(desk.getState().stack).not.toContain(id)
  })

  it.each([['To', 'menu'], ['Cc', 'menu'], ['Bcc', 'menu'], ['To', 'key'], ['Cc', 'key'], ['Bcc', 'key']])('half typed in %s and not an address, Send by its %s: made a token as typed first, which stops it, the keyboard on it (#671)', async (label, how) => {
    const { id, form } = await halfTyped(label, 'te')
    await pressSend(how, field(form(), label))
    await settle()
    const at = field(form(), label)
    // A token of the text as typed, never the suggestion for it (Tess Calder).
    expect(tokensOf(at)).toEqual(['te'])
    expect(at.value).toBe('')
    expect(document.activeElement).toBe(tokenNamed(at, 'te'))
    expect(form().textContent).toContain('“te” isn’t an email address. Choose someone from the list or type a whole address.')
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
  })

  it('is on while the first address is typed, before it is a token: in the menu and as the button (#671)', async () => {
    const { form } = open()
    const to = field(form(), 'To')
    to.focus()
    fireEvent.change(to, { target: { value: 'tes' } })
    expect(tokensOf(to)).toEqual([])
    expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(false)
    expect((await sendItem()).getAttribute('aria-disabled')).not.toBe('true')
    fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
  })

  it('is first in the Message menu, with its key, and on only while a message being written is in front', async () => {
    const { id } = await ready()
    const item = await sendItem()
    expect(item.getAttribute('aria-disabled')).not.toBe('true')
    expect(item.textContent).toContain('Ctrl+Shift+D')
    const items = within(item.closest<HTMLElement>('[role=menu]')!).getAllByRole('menuitem')
    expect(items[0]).toBe(item)
    fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
    act(() => desk.focus('mail'))
    expect((await sendItem()).getAttribute('aria-disabled')).toBe('true')
    fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
    expect(desk.getState().stack).toContain(id)
  })

  it('chosen, it sends as Send does: to the Outbox, the window closed, Undo bringing it back to send again, once', async () => {
    const { id, form } = await ready()
    fireEvent.click(await sendItem())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', subject: 'Saturday' })
    expect(desk.getState().stack).not.toContain(id)
    const sendId = outbox.items[0]!.message.sendId
    act(() => void reopen(sendId))
    expect(addressValue(field(form(), 'To'))).toBe('tess@example.org')
    sendKey(field(form(), 'Subject'))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.sendId).toBe(sendId)
  })

  it('pressed in To, Subject or the body, it sends, once, though pressed again or held on the way out', async () => {
    for (const where of ['To', 'Subject', 'body']) {
      const { id, form } = await ready()
      const at = where === 'body' ? form().querySelector<HTMLElement>('.ProseMirror')! : field(form(), where)
      at.focus()
      sendKey(at)
      sendKey(at)
      sendKey(at, true)
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(desk.getState().stack).not.toContain(id)
      await settle()
      expect(outbox.items).toHaveLength(1)
      outbox.takeBack(outbox.items[0]!.message.sendId)
      await settle()
    }
  })

  it('asks what Send asks: no subject and nothing written, with Cancel the default; nothing goes until answered', async () => {
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    sendKey(field(form(), 'To'))
    expect(dialog()!.textContent).toContain('Send this message with no subject and nothing written?')
    // Pressed again under the question: the question, still, and nothing sent.
    sendKey()
    await settle()
    expect(outbox.items).toHaveLength(0)
    press(dialog()!, 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(desk.getState().stack).not.toContain(id)
  })

  it('says "see attached" with nothing attached, as Send does', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'The lease')
    await write(form(), 'The lease is attached.')
    sendKey(field(form(), 'Subject'))
    expect(dialog()!.textContent).toContain('No file is attached')
    press(dialog()!, 'Cancel')
    await settle()
    expect(outbox.items).toHaveLength(0)
  })

  it('with no one to send to, says so, the window open', async () => {
    const { id, form } = open()
    sendKey(field(form(), 'To'))
    await settle()
    expect(screen.getByText('Add someone to send this to, in To or Cc.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
  })

  it('sends only the message in front, of two open; with the Mail window in front, none', async () => {
    const first = await ready()
    const second = await ready()
    const formOf = (id: string) => document.querySelector<HTMLElement>(`[data-desk-window="${CSS.escape(id)}"] form.compose`)!
    type(formOf(second.id), 'Subject', 'Sunday')
    act(() => desk.focus('mail'))
    sendKey(document.body)
    await settle()
    expect(outbox.items).toHaveLength(0)
    act(() => desk.focus(first.id))
    field(formOf(first.id), 'Subject').focus()
    sendKey()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.subject).toBe('Saturday')
    expect(desk.getState().stack).toContain(second.id)
    // The first gone, with Undo to come: the Mail window in front sends nothing more.
    act(() => desk.focus('mail'))
    sendKey(document.body)
    await settle()
    expect(outbox.items).toHaveLength(1)
  })

  it('the Send button says its key, and is no default button: Return doesn’t press it (#230)', async () => {
    const { form } = open()
    const send = within(form()).getByRole('button', { name: 'Send' })
    expect(send.getAttribute('title')).toBe('Send (Ctrl+Shift+D)')
    expect(send.getAttribute('aria-keyshortcuts')).toBe('Control+Shift+D')
    expect(send.dataset['intent']).toBe('normal')
    expect(form().querySelectorAll('[data-intent=default]')).toHaveLength(0)
  })
})

describe('Send checks To and Cc before the window closes (#235)', () => {
  beforeEach(() => void render(<App />))
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    await settle()
    cleanup()
    for (const d of [...drafts.items]) await drafts.remove(d.id)
    for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
  })

  const dialog = () => document.querySelector<HTMLElement>('[role=dialog]')
  const said = (input: HTMLInputElement) => {
    const ids = input.getAttribute('aria-describedby')?.split(' ') ?? []
    return ids.map(id => document.getElementById(id)?.textContent ?? '').join(' ')
  }

  it('letters typed, no one taken: said beside To, before any question, the window open, the keyboard at the end of them', async () => {
    const { id, form } = open()
    type(form(), 'To', 'Tess Calder <tess@harbourside.example>, te')
    // No subject and nothing written: the address is said first, with no question over it.
    press(form(), 'Send')
    await settle()
    const to = field(form(), 'To')
    expect(said(to)).toBe('“te” isn’t an email address. Choose someone from the list or type a whole address.')
    expect(to.getAttribute('aria-invalid')).toBe('true')
    expect(document.activeElement).toBe(to)
    expect(to.selectionStart).toBe(to.value.length)
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
    expect(screen.queryByText(/not an email address/)).toBeNull()
  })

  it('is lifted once the entry is changed, and the message then goes, after the questions it has', async () => {
    const { form } = open()
    type(form(), 'To', 'te')
    press(form(), 'Send')
    await settle()
    expect(field(form(), 'To').getAttribute('aria-invalid')).toBe('true')
    type(form(), 'To', 'tess@example.org')
    expect(field(form(), 'To').getAttribute('aria-invalid')).toBeNull()
    expect(form().querySelector('.desk-error')).toBeNull()
    press(form(), 'Send')
    expect(dialog()!.textContent).toContain('Send this message with no subject and nothing written?')
    press(dialog()!, 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.to).toBe('tess@example.org')
  })

  it('stays while the entry named is still there, though another is changed', async () => {
    const { form } = open()
    type(form(), 'To', 'te, bo, ')
    press(form(), 'Send')
    await settle()
    expect(said(field(form(), 'To'))).toBe('“te” and “bo” aren’t email addresses. Choose people from the list or type whole addresses.')
    removeToken(field(form(), 'To'), 'bo')
    fireEvent.change(field(form(), 'To'), { target: { value: 'bo@example.net' } })
    expect(said(field(form(), 'To'))).toBe('“te” isn’t an email address. Choose someone from the list or type a whole address.')
  })

  it('an address with no dot in its domain, as the service has it, is no address either', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@harbourside')
    press(form(), 'Send')
    await settle()
    expect(said(field(form(), 'To'))).toContain('“tess@harbourside” isn’t an email address.')
    expect(outbox.items).toHaveLength(0)
  })

  it('commas and nothing else, someone taken then deleted: no one to send to, said with the window open', async () => {
    const { id, form } = open()
    type(form(), 'To', ' , ')
    press(form(), 'Send')
    await settle()
    expect(screen.getByText('Add someone to send this to, in To or Cc.')).toBeTruthy()
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
  })

  it('Send’s key pressed in the field itself, with no focus to move: what is wrong is read out', async () => {
    const { form } = open()
    type(form(), 'To', 'te')
    const to = field(form(), 'To')
    to.focus()
    act(() => void fireEvent.keyDown(to, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true }))
    await settle()
    const status = [...form().querySelectorAll('[role=status]')].map(s => s.textContent)
    expect(status).toContain('“te” isn’t an email address. Choose someone from the list or type a whole address.')
    // Made a token as typed before Send read it (#671), and the keyboard on it, which says what is wrong with it.
    expect(tokensOf(to)).toEqual(['te'])
    expect(document.activeElement).toBe(tokenNamed(to, 'te'))
  })

  it('Cc and no To: sent to Cc, as in Apple Mail, and shown in the Outbox by who it goes to (#248)', async () => {
    drafts.add({ id: 'd-cc-only', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: '', cc: 'Sam Reed <sam@example.org>', bcc: '', subject: 'Hi', html: '<p>Hi Sam</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { id, form } = open('draft:d-cc-only')
    await settle()
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: '', cc: 'Sam Reed <sam@example.org>', subject: 'Hi' })
    expect(outbox.items[0]!.toShown).toBe('Sam Reed <sam@example.org>')
    expect(desk.getState().stack).not.toContain(id)
    // Undo Send: back as it was, To empty and Cc kept, and sent again to Cc.
    const sendId = outbox.items[0]!.message.sendId
    act(() => void reopen(sendId))
    expect(addressValue(field(form(), 'To'))).toBe('')
    expect(addressValue(field(form(), 'Cc'))).toBe('Sam Reed <sam@example.org>')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: '', cc: 'Sam Reed <sam@example.org>', sendId })
  })

  it('no one in To or Cc: not sent, and said where to add someone, the window open', async () => {
    drafts.add({ id: 'd-no-one', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: 'sam@example.org', bcc: '', subject: 'Hi', html: '<p>Hi both</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { id, form } = open('draft:d-no-one')
    await settle()
    type(form(), 'To', ' ')
    type(form(), 'Cc', ', ')
    press(form(), 'Send')
    await settle()
    expect(screen.getByText('Add someone to send this to, in To or Cc.')).toBeTruthy()
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
  })

  it('Cc too: said beside it, the keyboard taken there when To is whole', async () => {
    drafts.add({ id: 'd-cc-bad', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: 'sam', bcc: '', subject: 'Hi', html: '<p>Hi both</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { id, form } = open('draft:d-cc-bad')
    await settle()
    act(() => void fireEvent.keyDown(field(form(), 'To'), { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true }))
    await settle()
    const cc = field(form(), 'Cc')
    expect(said(cc)).toBe('“sam” isn’t an email address. Choose someone from the list or type a whole address.')
    expect(field(form(), 'To').getAttribute('aria-invalid')).toBeNull()
    // On its token, which says what is wrong with it (#671).
    expect(document.activeElement).toBe(tokenNamed(cc, 'sam'))
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
  })
})
