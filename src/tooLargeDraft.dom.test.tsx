// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { drafts, MOST_DRAFT_BYTES } from './drafts'
import { CLOSE_TOO_LARGE, TOO_LARGE } from './others'
import { outbox, reopen } from './outbox'

/*
 * A draft too large to keep (#445), over the made-up mail, whose drafts keep to the service's limit: Compose says so
 * below what is written, asks before its window closes, and saves again once it fits.
 */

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
    fireEvent.change(within(form()).getByLabelText('To'), { target: { value: 'tess@example.org' } })
    await write(form(), 'The first part.')
    await waitFor(() => expect(drafts.items[0]?.html).toContain('The first part.'), { timeout: 5000 })
    await write(form(), TOO_MUCH)
    await waitFor(() => expect(notice(form())).toBeTruthy(), { timeout: 5000 })
    act(() => desk.close(id))
    fireEvent.click(within(question()!).getByRole('button', { name: 'Close anyway' }))
    await waitFor(() => expect(drafts.items.map(d => [d.html.includes('The first part.'), d.open])).toEqual([[true, false]]))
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

  it('Send closes it without asking, the message in the Outbox; Undo Send opens it again, says so, and asks', async () => {
    const { id, form } = open()
    fireEvent.change(within(form()).getByLabelText('To'), { target: { value: 'tess@example.org' } })
    fireEvent.change(within(form()).getByLabelText('Subject'), { target: { value: 'The long one' } })
    await write(form(), TOO_MUCH)
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(question()).toBeNull()
    expect(isOpen(id)).toBe(false)
    await waitFor(() => expect(drafts.tooLargeIds).toHaveLength(1))
    act(() => void reopen(outbox.items[0]!.message.sendId))
    await settle()
    const again = [...desk.getState().stack].find(w => w.startsWith('compose'))!
    await waitFor(() => expect(notice(form())).toBeTruthy(), { timeout: 5000 })
    act(() => desk.close(again))
    expect(question()).toBeTruthy()
    expect(isOpen(again)).toBe(true)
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
