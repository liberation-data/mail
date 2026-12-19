// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { drafts } from './drafts'
import { outbox, reopen } from './outbox'
import { OutboxList } from './outboxView'
import { THREADS } from './data'
import type { Thread } from './data'
import { mergeThreads } from './store'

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
const field = (form: HTMLElement, label: string) => within(form).getByLabelText<HTMLInputElement>(label)
const type = (form: HTMLElement, label: string, value: string) => fireEvent.change(field(form, label), { target: { value } })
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
    expect(field(again.form(), 'To').value).toBe('tess@example.org')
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

  it('a message in the Outbox: its buttons are named by what they do, and described by who it goes to and its subject', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Saturday')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const list = render(<OutboxList />)
    const undo = within(list.container).getByRole('button', { name: 'Undo' })
    const described = undo.getAttribute('aria-describedby')!.split(' ').map(x => document.getElementById(x)!.textContent)
    expect(described).toEqual(['tess@example.org', 'Saturday'])
  })

  it('Send with no one to send to says so, and leaves the window and its text', async () => {
    const { id, form } = open()
    await write(form(), 'To whom?')
    fireEvent.submit(form())
    await settle()
    expect(screen.getByText('Add someone to send this to.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
    expect(form().querySelector('.ProseMirror')!.textContent).toBe('To whom?')
  })

  it('a draft made elsewhere shows its Cc, and is sent to it, after Undo Send too', async () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org', 'sam@example.org'], cc: ['sam@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi both', draft: true }] }
    act(() => mergeThreads([made]))
    const { form } = open('server-draft:m-web')
    expect(field(form(), 'To').value).toBe('tess@example.org')
    expect(field(form(), 'Cc').value).toBe('sam@example.org')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const sendId = outbox.items[0]!.message.sendId
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', cc: 'sam@example.org' })
    act(() => void reopen(sendId))
    expect(field(form(), 'Cc').value).toBe('sam@example.org')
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
    expect(field(again.form(), 'Cc').value).toBe('sam@example.org')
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
      await waitFor(() => expect(screen.getByText(/Mail couldn’t get this draft’s text/)).toBeTruthy())
      expect(document.querySelector('form.compose')).toBeNull()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it("a draft made elsewhere with a table keeps its cells apart in the message", () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'Prices', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: '10 20', html: '<table><tbody><tr><td>10</td><th width="9">20</th></tr><tr><td>30</td></tr></tbody></table>', draft: true }] }
    act(() => mergeThreads([made]))
    const { form } = open('server-draft:m-web')
    expect([...form().querySelectorAll('.ProseMirror p')].map(p => p.textContent)).toEqual(['10', '20', '30'])
    act(() => mergeThreads([], ['t-web']))
  })
})
