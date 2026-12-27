// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { App, desk } from './app'
import { drafts } from './drafts'
import { outbox, reopen } from './outbox'
import { THREADS } from './data'
import type { Thread } from './data'
import { mergeThreads } from './store'
import { addressInput, addressValue, replaceAddresses } from './addressTesting'

/*
 * Bcc in Compose (#254), over the made-up mail: a field hidden until wanted, shown by View › Show Bcc field, its key or Add
 * Bcc, and whenever the message has Bcc people; read and checked as To and Cc are, and sent with the message.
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
const bccField = (form: HTMLElement) => within(form).queryByRole<HTMLInputElement>('combobox', { name: 'Bcc', hidden: true })
const bccValue = (form: HTMLElement) => {
  const f = bccField(form)
  return f ? addressValue(f) : undefined
}
const type = (form: HTMLElement, label: string, value: string) => (['To', 'Cc', 'Bcc', 'Guests'].includes(label) ? replaceAddresses(field(form, label), value) : fireEvent.change(field(form, label), { target: { value } }))
const settle = () => act(() => new Promise(r => setTimeout(r, 20)))
async function write(form: HTMLElement, text: string) {
  const body = form.querySelector<HTMLElement>('.ProseMirror')!
  await act(async () => {
    body.querySelector('p')!.textContent = text
    await new Promise(r => setTimeout(r, 50))
  })
}
/** Ctrl+Alt+B where focus is: View › Show Bcc field's key off a Mac. */
const bccKey = (at: Element = document.activeElement ?? document.body) =>
  act(() => void fireEvent.keyDown(at, { key: 'b', code: 'KeyB', ctrlKey: true, altKey: true }))
const viewItem = async () => {
  fireEvent.click(screen.getByRole('menuitem', { name: 'View' }))
  return screen.findByRole('menuitemcheckbox', { name: /^Show Bcc field/ })
}
const said = (input: HTMLInputElement) =>
  (input.getAttribute('aria-describedby')?.split(' ') ?? []).map(id => document.getElementById(id)?.textContent ?? '').join(' ')

describe('Bcc in Compose (#254)', () => {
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

  it('a new message has no Bcc field; Add Bcc, on Cc\'s label line (#269), shows it with the keyboard in it, and goes', async () => {
    const { form } = open()
    expect(bccField(form())).toBeNull()
    const add = within(form()).getByRole('button', { name: 'Add Bcc' })
    expect(add.getAttribute('aria-keyshortcuts')).toBe('Control+Alt+B')
    expect(add.closest('.compose-address')!.contains(field(form(), 'Cc'))).toBe(true)
    expect(add.closest('.compose-address')!.contains(field(form(), 'To'))).toBe(false)
    fireEvent.click(add)
    await settle()
    expect(bccField(form())).not.toBeNull()
    expect(document.activeElement).toBe(bccField(form()))
    expect(within(form()).queryByRole('button', { name: 'Add Bcc' })).toBeNull()
  })

  it('its key shows the field and hides it again, from a field too; it stays while it holds someone', async () => {
    const { form } = open()
    field(form(), 'To').focus()
    bccKey()
    await settle()
    expect(bccField(form())).not.toBeNull()
    expect(document.activeElement).toBe(bccField(form()))
    // Hidden from inside it: the keyboard goes to Cc, the field above it (#269).
    bccKey()
    await settle()
    expect(bccField(form())).toBeNull()
    expect(document.activeElement).toBe(field(form(), 'Cc'))
    bccKey()
    await settle()
    type(form(), 'Bcc', 'boss@example.com')
    bccKey()
    await settle()
    expect(bccValue(form())).toBe('boss@example.com')
    // Commas alone are no one: hidden, and nothing left in it.
    type(form(), 'Bcc', ' , ')
    bccKey()
    await settle()
    expect(bccField(form())).toBeNull()
    bccKey()
    await settle()
    expect(bccValue(form())).toBe('')
  })

  it('View › Show Bcc field: ticked while the window in front shows it, off while it holds someone', async () => {
    const { form } = open()
    await settle()
    let item = await viewItem()
    expect(item.getAttribute('aria-checked')).toBe('false')
    fireEvent.click(item)
    await settle()
    expect(bccField(form())).not.toBeNull()
    item = await viewItem()
    expect(item.getAttribute('aria-checked')).toBe('true')
    expect(item.getAttribute('aria-disabled')).not.toBe('true')
    act(() => void fireEvent.keyDown(document.activeElement!, { key: 'Escape' }))
    type(form(), 'Bcc', 'boss@example.com')
    item = await viewItem()
    expect(item.getAttribute('aria-checked')).toBe('true')
    expect(item.getAttribute('aria-disabled')).toBe('true')
  })

  it('Bcc alone is enough: sent to them, shown in the Outbox by them; Undo Send brings the field back with them', async () => {
    const { id, form } = open()
    bccKey(field(form(), 'To'))
    await settle()
    type(form(), 'Bcc', 'Boss <boss@example.com>')
    type(form(), 'Subject', 'Plans')
    await write(form(), 'See you')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: '', bcc: 'Boss <boss@example.com>', subject: 'Plans' })
    expect(outbox.items[0]!.message.cc).toBeUndefined()
    expect(outbox.items[0]!.toShown).toBe('Boss <boss@example.com>')
    expect(desk.getState().stack).not.toContain(id)
    const sendId = outbox.items[0]!.message.sendId
    act(() => void reopen(sendId))
    expect(bccValue(form())).toBe('Boss <boss@example.com>')
    type(form(), 'To', 'tess@example.org')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', bcc: 'Boss <boss@example.com>', sendId })
    expect(outbox.items[0]!.toShown).toBe('tess@example.org')
  })

  it('a message with no Bcc sends none', async () => {
    const { form } = open()
    bccKey(field(form(), 'To'))
    await settle()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Hi')
    await write(form(), 'Hello')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect('bcc' in outbox.items[0]!.message).toBe(false)
  })

  it('an entry in Bcc that is not an address: said beside it, the keyboard taken there, nothing sent (#235)', async () => {
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    bccKey(field(form(), 'To'))
    await settle()
    type(form(), 'Bcc', 'bo')
    type(form(), 'Subject', 'Hi')
    await write(form(), 'Hello')
    fireEvent.submit(form())
    await settle()
    const bcc = bccField(form())!
    expect(said(bcc)).toBe('“bo” isn’t an email address. Choose someone from the list or type a whole address.')
    expect(document.activeElement).toBe(bcc)
    expect(outbox.items).toHaveLength(0)
    expect(desk.getState().stack).toContain(id)
    // Put right, what was said goes.
    type(form(), 'Bcc', 'bo@example.net')
    expect(said(bcc)).toBe('')
  })

  it('no one in any field, the Bcc field shown: said where to add someone', async () => {
    const { form } = open()
    bccKey(field(form(), 'To'))
    await settle()
    await write(form(), 'To whom?')
    fireEvent.submit(form())
    await settle()
    expect(screen.getByText('Add someone to send this to, in To, Cc or Bcc.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('a kept draft with Bcc opens with its field shown, saves it, and sends it', async () => {
    drafts.add({ id: 'd-bcc', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: 'boss@example.com', subject: 'Hi', html: '<p>Hi</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { id, form } = open('draft:d-bcc')
    await settle()
    expect(bccValue(form())).toBe('boss@example.com')
    type(form(), 'Bcc', 'boss@example.com, ana@example.com')
    act(() => desk.close(id))
    await waitFor(() => expect(drafts.items.find(d => d.id === 'd-bcc')).toMatchObject({ bcc: 'boss@example.com, ana@example.com', open: false }))
    const again = open('draft:d-bcc')
    fireEvent.submit(again.form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', bcc: 'boss@example.com, ana@example.com' })
  })

  it('a draft made elsewhere with Bcc opens with its field shown, and is sent to them', async () => {
    const made: Thread = { ...THREADS[0]!, id: 't-web', mailbox: 'drafts', subject: 'From the phone', messages: [{ id: 'm-web', from: 'me', to: ['tess@example.org'], at: '2026-12-19T08:00:00Z', body: 'Hi', draft: true, written: { subject: 'From the phone', to: 'tess@example.org', cc: '', bcc: 'boss@example.com' } }] }
    act(() => mergeThreads([made]))
    try {
      const { form } = open('server-draft:m-web')
      expect(bccValue(form())).toBe('boss@example.com')
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', bcc: 'boss@example.com' })
    } finally {
      act(() => mergeThreads([], ['t-web']))
    }
  })

  it('with someone in Cc, Add Bcc is beside Cc still', async () => {
    drafts.add({ id: 'd-cc', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: 'sam@example.org', bcc: '', subject: 'Hi', html: '<p>Hi</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 })
    const { form } = open('draft:d-cc')
    await settle()
    const add = within(form()).getByRole('button', { name: 'Add Bcc' })
    expect(add.closest('.compose-address')!.contains(field(form(), 'Cc'))).toBe(true)
  })
})
