// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { drafts, MOST_DRAFT_BYTES } from './drafts'
import { CLOSE_TOO_LARGE, TOO_LARGE, TOO_LARGE_TO_SEND } from './others'
import { outbox } from './outbox'
import { fileBackend } from './sendFiles'
import { addressInput, replaceAddresses } from './addressTesting'
import { reachesNothingBehind } from './sheetTesting'

/*
 * A draft too large to keep (#445), over the made-up mail, whose drafts keep to the service's limit: Compose says so
 * below what is written, asks before its window closes, doesn't send it, and saves again once it fits. The desktop app is
 * told of it, to ask before Mail closes or quits (#454).
 */

/** What quitting asks of the page: heard once, as the app starts. */
const app = vi.hoisted(() => {
  const heard: { flush?: () => Promise<{ unsaved: string[]; saved: number }>; windows: number[] } = { windows: [] }
  ;(globalThis as { mailNative?: unknown }).mailNative = {
    onFlushDrafts: (save: () => Promise<{ unsaved: string[]; saved: number }>) => ((heard.flush = save), () => {}),
    composeWindows: (count: number) => void heard.windows.push(count),
  }
  return heard
})
delete (globalThis as { mailNative?: unknown }).mailNative

const open = () => {
  let id = ''
  act(() => {
    id = desk.openInstance('compose', { route: 'new' })
    desk.setRoute(id, 'new')
  })
  return { id, form: () => [...document.querySelectorAll<HTMLElement>('form.compose')].at(-1)! }
}

/** Types in the body as a browser does: the text changes in the page, and the editor reads it back. */
async function write(form: HTMLElement, text: string) {
  const body = form.querySelector<HTMLElement>('.ProseMirror')!
  await act(async () => {
    body.querySelector('p')!.textContent = text
    await new Promise(r => setTimeout(r, 50))
  })
}

const settle = () => act(() => new Promise(r => setTimeout(r, 20)))
const notice = (form: HTMLElement) => within(form).queryByText(TOO_LARGE)
const question = () => screen.queryByRole('dialog', { name: 'This draft is too large to save' })
const TOO_MUCH = 'a'.repeat(MOST_DRAFT_BYTES + 1)
const isOpen = (id: string) => desk.getState().windows.some(w => w.id === id)

describe('Compose with a draft too large to keep (#445)', () => {
  beforeEach(() => void render(<App />))
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    for (const b of screen.queryAllByRole('button', { name: 'Close anyway' })) fireEvent.click(b)
    await settle()
    cleanup()
    for (const d of [...drafts.items]) await drafts.remove(d.id)
    for (const m of [...outbox.items]) outbox.takeBack(m.message.sendId)
  })

  it('says so below what is written, and once it is shortened saves it and says nothing more', async () => {
    const { form } = open()
    fireEvent.change(within(form()).getByLabelText('Subject'), { target: { value: 'The long one' } })
    await write(form(), TOO_MUCH)
    await waitFor(() => expect(notice(form())).toBeTruthy(), { timeout: 5000 })
    expect(notice(form())!.getAttribute('role')).toBe('status')
    await write(form(), 'Shorter now.')
    await waitFor(() => expect(notice(form())).toBeNull(), { timeout: 5000 })
    const kept = drafts.items[0]!
    expect(kept.subject).toBe('The long one')
    expect(kept.html).toContain('Shorter now.')
    expect(drafts.tooLarge(kept.id)).toBe(false)
  })

  it('asks before its window closes, Cancel the default; Close anyway closes it, and nothing of it is kept', async () => {
    const { id, form } = open()
    await write(form(), TOO_MUCH)
    await waitFor(() => expect(notice(form())).toBeTruthy(), { timeout: 5000 })
    act(() => desk.close(id))
    const asked = question()!
    expect(asked).toBeTruthy()
    expect(within(asked).getByText(CLOSE_TOO_LARGE)).toBeTruthy()
    expect(isOpen(id)).toBe(true)
    const cancel = within(asked).getByRole('button', { name: 'Cancel' })
    expect(document.activeElement).toBe(cancel)
    await reachesNothingBehind(asked, () => [outbox.items.length, isOpen(id)])
    fireEvent.click(cancel)
    await waitFor(() => expect(question()).toBeNull())
    expect(isOpen(id)).toBe(true)

    act(() => desk.close(id))
    const anyway = within(question()!).getByRole('button', { name: 'Close anyway' })
    // What wasn't saved goes, with no Undo: destructive.
    expect(anyway.dataset.intent).toBe('destructive')
    fireEvent.click(anyway)
    expect(isOpen(id)).toBe(false)
    await waitFor(() => expect(drafts.items).toEqual([]))
    expect(drafts.tooLargeIds).toEqual([])
  })

  it('closed anyway, the version saved before stays in Drafts, closed', async () => {
    const { id, form } = open()
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org')
    await write(form(), 'The first part.')
    await waitFor(() => expect(drafts.items[0]?.html).toContain('The first part.'), { timeout: 5000 })
    await write(form(), TOO_MUCH)
    await waitFor(() => expect(notice(form())).toBeTruthy(), { timeout: 5000 })
    act(() => desk.close(id))
    fireEvent.click(within(question()!).getByRole('button', { name: 'Close anyway' }))
    await waitFor(() => expect(drafts.items.map(d => [d.html.includes('The first part.'), d.open])).toEqual([[true, false]]))
  })

  it('closed anyway while Send waits for a file, it isn’t said to be in Drafts', async () => {
    const keep = vi.spyOn(fileBackend, 'keep').mockReturnValue(new Promise(() => {}))
    try {
      const { id, form } = open()
      replaceAddresses(addressInput(form(), 'To'), 'tess@example.org')
      fireEvent.change(within(form()).getByLabelText('Subject'), { target: { value: 'The long one' } })
      await write(form(), TOO_MUCH)
      fireEvent.change(form().querySelector('input[type=file]')!, { target: { files: [new File(['abc'], 'plan.pdf')] } })
      const send = within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' })
      fireEvent.click(send)
      await waitFor(() => expect(send.disabled).toBe(true))
      act(() => desk.close(id))
      fireEvent.click(within(question()!).getByRole('button', { name: 'Close anyway' }))
      await settle()
      expect(isOpen(id)).toBe(false)
      expect(screen.queryByText('Not sent. The message is in Drafts.')).toBeNull()
    } finally {
      keep.mockRestore()
    }
  })

  it('asks too when its window closes before the draft was tried, just after the words were written', async () => {
    const { id, form } = open()
    await write(form(), TOO_MUCH)
    expect(drafts.tooLargeIds).toEqual([])
    act(() => desk.close(id))
    expect(question()).toBeTruthy()
    expect(isOpen(id)).toBe(true)
  })

  it('a draft that fits closes without asking', async () => {
    const { id, form } = open()
    await write(form(), 'Hello Tess')
    act(() => desk.close(id))
    expect(question()).toBeNull()
    expect(isOpen(id)).toBe(false)
  })

  it('Send says it is too large to send and leaves the window, as nothing would take it (#454)', async () => {
    const { id, form } = open()
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org')
    fireEvent.change(within(form()).getByLabelText('Subject'), { target: { value: 'The long one' } })
    await write(form(), TOO_MUCH)
    fireEvent.submit(form())
    expect(await screen.findByText(TOO_LARGE_TO_SEND)).toBeTruthy()
    expect(outbox.items).toEqual([])
    expect(isOpen(id)).toBe(true)
  })

  it('Send refuses one that can still be saved, as its text goes twice; shortened, it goes', async () => {
    const { id, form } = open()
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org')
    fireEvent.change(within(form()).getByLabelText('Subject'), { target: { value: 'The long one' } })
    await write(form(), 'a'.repeat(MOST_DRAFT_BYTES / 2 + 1))
    fireEvent.submit(form())
    expect(await screen.findByText(TOO_LARGE_TO_SEND)).toBeTruthy()
    expect(outbox.items).toEqual([])
    await drafts.flushAll()
    expect(drafts.tooLargeIds).toEqual([])
    await write(form(), 'Shorter now.')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(isOpen(id)).toBe(false)
  })

  it('Discard closes it without asking', async () => {
    const { id, form } = open()
    await write(form(), TOO_MUCH)
    fireEvent.click(within(form()).getByRole('button', { name: 'Discard' }))
    expect(question()).toBeNull()
    expect(isOpen(id)).toBe(false)
    await waitFor(() => expect(drafts.tooLargeIds).toEqual([]))
  })
})

describe('the desktop app, told what leaving Mail would lose (#454)', () => {
  const native = globalThis as { mailNative?: unknown }
  let told: number[][] = []
  beforeEach(() => {
    told = []
    native.mailNative = { outbox: (...counts: number[]) => void told.push(counts) }
    render(<App />)
  })
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    for (const b of screen.queryAllByRole('button', { name: 'Close anyway' })) fireEvent.click(b)
    await settle()
    cleanup()
    delete native.mailNative
    for (const d of [...drafts.items]) await drafts.remove(d.id)
  })

  it('counts a draft too large to save, until it fits, and nothing for one that is saved', async () => {
    const { form } = open()
    await write(form(), 'Hello Tess')
    await act(() => drafts.flushAll())
    expect(told).toEqual([[0, 0, 0, 0, 0]])
    await write(form(), TOO_MUCH)
    await waitFor(() => expect(told.at(-1)).toEqual([0, 1, 0, 0, 0]), { timeout: 5000 })
    await write(form(), 'Shorter now.')
    await waitFor(() => expect(told.at(-1)).toEqual([0, 0, 0, 0, 0]), { timeout: 5000 })
  })

  it('has the count of one written just now before the drafts count as saved, so it is asked about', async () => {
    const { form } = open()
    await write(form(), TOO_MUCH)
    expect(told.at(-1)).toEqual([0, 0, 0, 0, 0])
    let at: number[] | undefined
    let unsaved: string[] | undefined
    let saved: number | undefined
    await act(() => app.flush!().then(answer => void ((unsaved = answer.unsaved), (saved = answer.saved), (at = told.at(-1)))))
    expect(at).toEqual([0, 1, 0, 0, 0])
    // Not in the log as kept in the page's storage: it is kept nowhere. Nor as saved (#489).
    expect(unsaved).toEqual([])
    expect(saved).toBe(0)
  })

  it('counts apart the messages in the Outbox kept nowhere (the made-up mail keeps none that is no draft): a quit from outside asks about those (#494)', async () => {
    const { form } = open()
    await write(form(), 'Hello Tess')
    await act(() => drafts.flushAll())
    const draft = drafts.items[0]!.id
    const message = (sendId: string, more = {}) => ({ message: { to: 'tess@example.org', subject: '', text: '', html: '', sendId, ...more }, route: '', toShown: 'Tess' })
    act(() => outbox.add(message('kept', { draft })))
    expect(told.at(-1)).toEqual([1, 0, 0, 0, 0])
    act(() => outbox.add(message('answer', { invite: { message: 'imap:ada@example.org:m:1', answer: 'accepted' } })))
    expect(told.at(-1)).toEqual([2, 0, 1, 0, 0])
    act(() => void outbox.takeBack('answer'))
    expect(told.at(-1)).toEqual([1, 0, 0, 0, 0])
    // Its draft gone, as one the service turned down for good: kept no more.
    await act(() => drafts.remove(draft))
    expect(told.at(-1)).toEqual([1, 0, 1, 0, 0])
    act(() => void outbox.takeBack('kept'))
  })
})

describe('the desktop app, told how many Compose windows are open and how many drafts were saved (#489)', () => {
  beforeEach(() => void render(<App />))
  afterEach(async () => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('compose')) desk.close(id)
    })
    await settle()
    cleanup()
    for (const d of [...drafts.items]) await drafts.remove(d.id)
  })

  it('says each Compose window opening and closing, and at a flush counts the draft written in one as saved', async () => {
    expect(app.windows.at(-1)).toBe(0)
    const { id, form } = open()
    expect(app.windows.at(-1)).toBe(1)
    await write(form(), 'Hello Tess')
    let saved: number | undefined
    await act(() => app.flush!().then(answer => void (saved = answer.saved)))
    expect(saved).toBe(1)
    act(() => desk.close(id))
    expect(app.windows.at(-1)).toBe(0)
  })
})
