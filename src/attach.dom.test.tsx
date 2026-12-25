// @vitest-environment happy-dom
import { act, cleanup, createEvent, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { drafts } from './drafts'
import { outbox, reopen } from './outbox'
import { OutboxList } from './outboxView'
import { THREADS } from './data'
import type { Attachment, Thread } from './data'
import { fileBackend, NotAttached } from './sendFiles'
import type { Kept } from './sendFiles'
import { mergeThreads } from './store'
import { lookAt } from './attachments'
import { attachKey } from './ui'

/* Attaching files in Compose (#137) and forwarding a message's (#94): a person in a window of the app, over made-up mail. */

const open = (route = 'new') => {
  let id = ''
  act(() => {
    id = desk.openInstance('compose', { route })
    desk.setRoute(id, route)
  })
  // Its own form, whichever window is in front.
  return { id, form: () => document.querySelector<HTMLElement>(`[data-desk-window="${id}"] form.compose`)! }
}
const close = (id: string) => act(() => desk.close(id))
const type = (form: HTMLElement, label: string, value: string) => fireEvent.change(within(form).getByLabelText(label), { target: { value } })
const press = (inside: HTMLElement, name: string | RegExp) => fireEvent.click(within(inside).getByRole('button', { name }))
const settle = (ms = 20) => act(() => new Promise(r => setTimeout(r, ms)))
const write = (form: HTMLElement, text: string) =>
  act(async () => {
    form.querySelector('.ProseMirror p')!.textContent = text
    await new Promise(r => setTimeout(r, 50))
  })
const file = (name: string, type = 'application/pdf', bytes = 2048) => {
  const f = new File(['x'], name, { type })
  Object.defineProperty(f, 'size', { value: bytes })
  return f
}
const choose = async (form: HTMLElement, ...files: File[]) => {
  fireEvent.change(form.querySelector('input[type=file]')!, { target: { files } })
  await settle()
}
const list = (form: HTMLElement) => within(form).queryByRole('list', { name: 'Attachments' })
/** The names listed, in order. */
const names = (form: HTMLElement) => [...form.querySelectorAll('.attached-name')].map(e => e.getAttribute('title'))
const states = (form: HTMLElement) => [...form.querySelectorAll('[data-state]')].map(e => e.getAttribute('data-state'))
/** What the window says of its files; To's own words (who it suggests) are empty here. */
const said = (form: HTMLElement) => [...form.querySelectorAll('.compose-fields > [role=status]')].map(s => s.textContent).join('')
const sent = () => outbox.items.map(i => i.message)

/** Uploads that end when told to: each call waits for its turn. */
function slowly(which: 'keep' | 'keepReceived' = 'keep') {
  const real = fileBackend[which].bind(fileBackend) as (f: never, n: never, s: never) => Promise<Kept>
  const asks: { readonly name: string; readonly signal: AbortSignal; readonly end: (how?: Error) => Promise<void> }[] = []
  vi.spyOn(fileBackend, which).mockImplementation(((f: File | Attachment, n: unknown, s: unknown) =>
    new Promise<Kept>((ok, no) => {
      const signal = (which === 'keep' ? s : n) as AbortSignal
      signal.addEventListener('abort', () => no(new DOMException('stopped', 'AbortError')))
      asks.push({
        name: f.name,
        signal,
        end: how => act(async () => {
          if (how) no(how)
          else await real(f as never, n as never, s as never).then(ok)
          await new Promise(r => setTimeout(r, 20))
        }),
      })
    })) as never)
  return asks
}

beforeEach(() => void render(<App />))
afterEach(async () => {
  act(() => {
    for (const id of [...desk.getState().stack]) if (id !== 'mail') desk.close(id)
  })
  await settle()
  cleanup()
  vi.restoreAllMocks()
  for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
  for (const d of [...drafts.items]) await drafts.remove(d.id)
})

describe('attaching', () => {
  it('several files chosen are listed in order under the subject, with their size and kind, and go with the message', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    const picked = vi.spyOn(HTMLInputElement.prototype, 'click').mockImplementation(() => {})
    press(form(), 'Attach files…')
    expect(picked).toHaveBeenCalledOnce()
    expect(form().querySelector<HTMLInputElement>('input[type=file]')!.multiple).toBe(true)
    await choose(form(), file('lease.pdf'), file('falls.jpg', 'image/jpeg', 3 * 1024 * 1024))
    expect(names(form())).toEqual(['lease.pdf', 'falls.jpg'])
    expect(list(form())!.textContent).toContain('PDF · 2 KB')
    expect(list(form())!.textContent).toContain('JPG · 3.0 MB')
    expect(form().querySelector('img.attached-thumb')!.getAttribute('src')).toMatch(/^blob:/)
    expect(said(form())).toBe('2 files are attached.')
    // Over the body, under the subject.
    expect(within(form()).getByLabelText('Subject').compareDocumentPosition(list(form())!)).toBe(Node.DOCUMENT_POSITION_FOLLOWING)
    fireEvent.submit(form())
    const [message] = sent()
    expect(message!.attachments).toHaveLength(2)
    expect((await fileBackend.read(message!.attachments!)).files.map(k => k.file.name)).toEqual(['lease.pdf', 'falls.jpg'])
  })

  it('a message without files names none, as before', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await write(form(), 'Here it is.')
    fireEvent.submit(form())
    expect(sent()[0]).not.toHaveProperty('attachments')
  })

  it('one chosen or dropped keeps its name, though it is the one a browser gives a pasted picture', async () => {
    const { form } = open()
    await choose(form(), file('image.png', 'image/png'))
    fireEvent.drop(form(), { dataTransfer: { files: [file('image.pdf')], types: ['Files'], items: [] } })
    await settle()
    expect(names(form())).toEqual(['image.png', 'image.pdf'])
  })

  it('File › Attach files… and its key act on the message in front, and are off with none', async () => {
    const picked = vi.spyOn(HTMLInputElement.prototype, 'click').mockImplementation(() => {})
    const item = async () => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
      return screen.findByRole('menuitem', { name: /^Attach files…/ })
    }
    expect((await item()).getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    const { form } = open()
    fireEvent.click(await item())
    expect(picked).toHaveBeenCalledOnce()
    const body = form().querySelector('.ProseMirror')!
    const key = { key: 'E', code: 'KeyE', ctrlKey: true, shiftKey: true, bubbles: true, cancelable: true }
    expect(attachKey()).toBe('mod+shift+e')
    fireEvent.keyDown(body, key)
    expect(picked).toHaveBeenCalledTimes(2)
    // Held down, it opens one chooser.
    fireEvent.keyDown(body, { ...key, repeat: true })
    expect(picked).toHaveBeenCalledTimes(2)
  })

  it('a PDF shows its first page, or only its kind when the service can’t draw it (#148)', async () => {
    const real = fileBackend.keep.bind(fileBackend)
    vi.spyOn(fileBackend, 'keep').mockImplementation(async (f, name, signal) => {
      const kept = await real(f, name, signal)
      return { ...kept, file: { ...kept.file, thumbUrl: `/thumb/${name}` } }
    })
    const { form } = open()
    await choose(form(), file('lease.pdf'))
    const picture = form().querySelector<HTMLImageElement>('img.attached-thumb')!
    expect(picture.getAttribute('src')).toBe('/thumb/lease.pdf')
    fireEvent.error(picture)
    expect(form().querySelector('img.attached-thumb')).toBeNull()
    expect(form().querySelector('.attached-doc')).toBeTruthy()
  })

  it('one opened shows in Quick Look, named, stepping through them', async () => {
    const { form } = open()
    await choose(form(), file('notes.txt', 'text/plain'), file('falls.jpg', 'image/jpeg'))
    press(form(), 'Quick Look falls.jpg')
    await settle()
    const look = document.querySelector<HTMLElement>('.quicklook')!
    expect(look.getAttribute('aria-label')).toBe('Quick Look: falls.jpg')
    expect(look.textContent).toContain('2 of 2')
    expect(look.querySelector('img')!.getAttribute('src')).toMatch(/^blob:/)
  })

  it('a PDF opened shows the pages the service draws of it; in the made-up mail, says it can’t be shown (#148)', async () => {
    const { form } = open()
    await choose(form(), file('made-up.pdf'))
    press(form(), 'Quick Look made-up.pdf')
    await settle()
    const look = () => document.querySelector<HTMLElement>('.quicklook')!
    expect(look().textContent).toContain('A PDF attached in the made-up mail can’t be shown here.')

    const real = fileBackend.keep.bind(fileBackend)
    vi.spyOn(fileBackend, 'keep').mockImplementation(async (f, name, signal) => {
      const kept = await real(f, name, signal)
      return { ...kept, file: { ...kept.file, id: 'outgoing:p1', url: '/api/outgoing/p1/content' } }
    })
    const asked = vi.spyOn(globalThis, 'fetch').mockImplementation(async () => Response.json({ count: 2, of: 2 }))
    await choose(form(), file('lease.pdf'))
    press(form(), 'Quick Look lease.pdf')
    await waitFor(() => expect([...look().querySelectorAll('img')].map(i => i.getAttribute('src'))).toEqual(['/api/outgoing/p1/pages/0', '/api/outgoing/p1/pages/1']))
    expect(asked).toHaveBeenCalledWith('/api/outgoing/p1/pages')
    // Another file with its id, opened there: that one's pages (#600).
    lookAt([{ id: 'outgoing:p1', name: 'b.pdf', kind: 'pdf', size: '', tags: [], url: '/api/outgoing/p1/content?f=b.pdf' }], 'outgoing:p1')
    act(() => mergeThreads([THREADS[0]!]))
    await waitFor(() => expect(look().querySelector('img')?.getAttribute('src')).toBe('/api/outgoing/p1/pages/0?f=b.pdf'))
  })

  it('a long name is cut in its middle, its ending and its whole name still there', async () => {
    const { form } = open()
    const name = 'Minutes of the residents’ committee, the long one, December 2026 final.pdf'
    await choose(form(), file(name))
    const [head, tail] = [...form().querySelector('.attached-name')!.children].map(e => e.textContent!)
    expect(head! + tail!).toBe(name)
    expect(tail).toBe('inal.pdf')
    expect(within(form()).getByRole('button', { name: `Remove ${name}` })).toBeTruthy()
  })

  it('Remove takes one off, the keyboard going on to the next, then the one before, then Attach files…; Undo puts it back in its place', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await write(form(), 'Here it is.')
    await choose(form(), file('a.pdf'), file('b.pdf'), file('c.pdf'))
    press(form(), 'Remove b.pdf')
    expect(names(form())).toEqual(['a.pdf', 'c.pdf'])
    expect(document.activeElement!.getAttribute('aria-label')).toBe('Remove c.pdf')
    expect(screen.getByText('“b.pdf” removed.')).toBeTruthy()
    // The same words again are said again.
    expect(said(form())).toBe('')
    press(document.body, 'Undo')
    expect(names(form())).toEqual(['a.pdf', 'b.pdf', 'c.pdf'])
    await settle()
    for (const name of ['c.pdf', 'b.pdf', 'a.pdf']) press(form(), `Remove ${name}`)
    expect(list(form())).toBeNull()
    expect(document.activeElement!.textContent).toBe('Attach files…')
    // The last one's Undo, and not once the message has gone.
    press(document.body, 'Undo')
    expect(names(form())).toEqual(['a.pdf'])
    press(form(), 'Remove a.pdf')
    fireEvent.submit(form())
    await settle()
    expect(screen.queryByText('“a.pdf” removed.')).toBeNull()
  })

  it('one the service refuses says why in its row, in its words; nothing goes while it is listed', async () => {
    vi.spyOn(fileBackend, 'keep').mockRejectedValueOnce(new NotAttached('This file is over 100 MB, more than Mail can attach. Send a link to it instead.', false))
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await write(form(), 'Here it is.')
    await choose(form(), file('film.mov', 'video/quicktime'))
    expect(list(form())!.textContent).toContain('This file is over 100 MB, more than Mail can attach. Send a link to it instead.')
    expect(said(form())).toContain('film.mov: This file is over 100 MB')
    expect(within(form()).queryByRole('button', { name: /^Try again/ })).toBeNull()
    expect(document.querySelector('[role=alertdialog], [role=dialog]')).toBeNull()
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. “film.mov” isn’t attached. Remove it, then send.')).toBeTruthy()
    press(form(), 'Remove film.mov')
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(1)
  })

  it('one that failed as the service was away is tried again', async () => {
    const asks = slowly()
    const { form } = open()
    await choose(form(), file('lease.pdf'))
    await asks[0]!.end(new NotAttached('Mail couldn’t reach its service to attach this file.', true))
    expect(states(form())).toEqual(['failed'])
    press(form(), 'Try again: lease.pdf')
    // Its button goes; the keyboard stays on the file.
    expect(document.activeElement!.getAttribute('aria-label')).toMatch(/lease\.pdf$/)
    await settle()
    expect(states(form())).toEqual(['coming'])
    await asks[1]!.end()
    expect(states(form())).toEqual(['kept'])
  })

  it('one on its way says so and can be cancelled', async () => {
    const asks = slowly()
    const { form } = open()
    await choose(form(), file('film.mov', 'video/quicktime'), file('lease.pdf'))
    expect(within(form()).getAllByText('Attaching')).toHaveLength(2)
    press(form(), 'Cancel film.mov')
    expect(asks[0]!.signal.aborted).toBe(true)
    await asks[1]!.end()
    expect(names(form())).toEqual(['lease.pdf'])
    expect(states(form())).toEqual(['kept'])
    // Cancelled, it was never there: nothing to undo.
    expect(screen.queryByText(/removed\./)).toBeNull()
  })

  it('three are copied at a time, the rest in turn, and one cancelled in the queue never starts', async () => {
    const asks = slowly()
    const { form } = open()
    await choose(form(), ...['a', 'b', 'c', 'd', 'e'].map(n => file(`${n}.pdf`)))
    expect(asks.map(a => a.name)).toEqual(['a.pdf', 'b.pdf', 'c.pdf'])
    press(form(), 'Cancel d.pdf')
    await asks[1]!.end()
    expect(asks.map(a => a.name)).toEqual(['a.pdf', 'b.pdf', 'c.pdf', 'e.pdf'])
    for (const a of [asks[0]!, asks[2]!, asks[3]!]) await a.end()
    expect(names(form())).toEqual(['a.pdf', 'b.pdf', 'c.pdf', 'e.pdf'])
    expect(new Set(states(form()))).toEqual(new Set(['kept']))
  })

  it('more than the service takes on a message: the rest aren’t attached, and it says so', async () => {
    const { form } = open()
    await choose(form(), ...Array.from({ length: 102 }, (_, n) => file(`${n}.pdf`)))
    expect(names(form())).toHaveLength(100)
    expect(within(form()).getByText('A message can have 100 files at most. 2 weren’t attached.')).toBeTruthy()
    // Finding a hundred rows by their names is slow on a busy machine.
  }, 30_000)
})

describe('dropping and pasting', () => {
  const dragged = (files: File[], types = ['Files'], items?: unknown[]) => ({ files, types, items: items ?? files.map(f => ({ kind: 'file', getAsFile: () => f })), getData: () => '', dropEffect: 'none' })
  const win = (form: HTMLElement) => form.closest<HTMLElement>('.desk-window')!

  it('a drop anywhere on its window attaches, its title bar too; a sign shows while files are over it, and goes with them', async () => {
    const { form } = open()
    const bar = win(form()).querySelector('.desk-titlebar')!
    const data = dragged([file('lease.pdf'), file('plan.pdf')])
    expect(fireEvent.dragOver(bar, { dataTransfer: data })).toBe(false)
    expect(within(form()).getByText('Drop to attach')).toBeTruthy()
    fireEvent.dragLeave(bar, { relatedTarget: document.body })
    expect(within(form()).queryByText('Drop to attach')).toBeNull()
    fireEvent.dragOver(form().querySelector('.ProseMirror')!, { dataTransfer: data })
    // It isn't cancelled between the window's own parts.
    const within_ = createEvent.dragLeave(form().querySelector('.ProseMirror')!)
    Object.defineProperty(within_, 'relatedTarget', { value: bar })
    fireEvent(form().querySelector('.ProseMirror')!, within_)
    expect(within(form()).getByText('Drop to attach')).toBeTruthy()
    const took = fireEvent.drop(form().querySelector('.ProseMirror')!, { dataTransfer: data })
    expect(took).toBe(false)
    await settle()
    expect(within(form()).queryByText('Drop to attach')).toBeNull()
    expect(names(form())).toEqual(['lease.pdf', 'plan.pdf'])
    expect(form().querySelector('.ProseMirror')!.textContent).toBe('')
  })

  it('a drag that ends with no word of it takes its sign away', async () => {
    const { form } = open()
    fireEvent.dragOver(form(), { dataTransfer: dragged([file('lease.pdf')]) })
    expect(within(form()).getByText('Drop to attach')).toBeTruthy()
    await settle(700)
    expect(within(form()).queryByText('Drop to attach')).toBeNull()
  })

  /** The page's own picture of a received file, and a drag begun on it: what it carries is written as it begins. */
  const pictureDragged = (src: string, inside: HTMLElement = document.body) => {
    const img = document.createElement('img')
    img.setAttribute('src', src)
    inside.append(img)
    const held: Record<string, string> = {}
    // As a browser gives a picture dragged from a page: as a file too.
    const types = ['text/uri-list', 'text/html', 'Files']
    const dataTransfer = { ...dragged([file('image.png', 'image/png')], types), setData: (type: string, value: string) => void (types.push(type), (held[type] = value)), getData: (type: string) => held[type] ?? '' }
    fireEvent.dragStart(img, { dataTransfer })
    img.remove()
    return dataTransfer
  }

  it('a received file’s picture dragged onto a message attaches that file, once (#158)', async () => {
    const theirs = THREADS.flatMap(t => t.messages.flatMap(m => m.attachments ?? []))[0]!
    const { form } = open()
    const data = pictureDragged(`/api/attachments/${encodeURIComponent(theirs.id)}/thumb?f=beach.jpg+900`)
    expect(fireEvent.dragOver(form(), { dataTransfer: data })).toBe(false)
    expect(within(form()).getByText('Drop to attach')).toBeTruthy()
    const keep = vi.spyOn(fileBackend, 'keepReceived')
    fireEvent.drop(form(), { dataTransfer: data })
    await settle()
    expect(names(form())).toEqual([theirs.name])
    expect(keep.mock.calls.map(c => c[0])).toEqual([theirs])
    expect(states(form())).toEqual(['kept'])
    // It is the person's change: kept as a draft.
    await act(() => drafts.flushAll())
    expect(drafts.items[0]!.attachments).toHaveLength(1)
  })

  it('any other picture of Mail’s, or one in a message being written, isn’t attached', async () => {
    const { form } = open()
    for (const data of [pictureDragged('/api/people/abc/picture'), pictureDragged('/api/attachments/a%3A1/content', form().querySelector<HTMLElement>('.compose-body')!)]) {
      fireEvent.dragOver(form(), { dataTransfer: data })
      expect(within(form()).queryByText('Drop to attach')).toBeNull()
      fireEvent.drop(form().querySelector('.compose-fields')!, { dataTransfer: data })
    }
    await settle()
    expect(names(form())).toEqual([])
  })

  it('text dragged is the editor’s: no sign, nothing attached', () => {
    const { form } = open()
    fireEvent.dragOver(form(), { dataTransfer: dragged([], ['text/plain']) })
    expect(within(form()).queryByText('Drop to attach')).toBeNull()
  })

  it('a folder is said not to be attached, the files beside it are', async () => {
    const { form } = open()
    const folder = { kind: 'file', getAsFile: () => file('Photos', ''), webkitGetAsEntry: () => ({ isDirectory: true }) }
    const one = { kind: 'file', getAsFile: () => file('lease.pdf'), webkitGetAsEntry: () => ({ isDirectory: false }) }
    fireEvent.drop(form(), { dataTransfer: dragged([], ['Files'], [folder, one]) })
    await settle()
    expect(names(form())).toEqual(['lease.pdf'])
    expect(within(form()).getByText('“Photos” is a folder. Compress it, then attach that.')).toBeTruthy()
  })

  it('a file let fall beside a message isn’t opened by the browser in Mail’s place', () => {
    open()
    const mail = document.querySelector('[data-desk-window="mail"]')!
    expect(fireEvent.drop(mail, { dataTransfer: dragged([file('lease.pdf')]) })).toBe(false)
    expect(fireEvent.drop(mail, { dataTransfer: dragged([], ['text/plain']) })).toBe(true)
  })

  const pasted = (files: File[], text: Record<string, string> = {}) => ({ files, types: [...Object.keys(text), ...(files.length ? ['Files'] : [])], items: [], getData: (t: string) => text[t] ?? '' })
  const image = () => file('image.png', 'image/png')
  it.each([
    ['a picture alone', [image()], {}, ['Pasted picture.png']],
    ['a picture copied in a web page, with only its HTML', [image()], { 'text/html': '<meta charset="utf-8"><img src="https://example.org/a.png">' }, ['Pasted picture.png']],
    ['cells of a spreadsheet, with their picture', [image()], { 'text/plain': '10\t20', 'text/html': '<table><tr><td>10<td>20</table>' }, []],
    ['words with only HTML beside their picture', [image()], { 'text/html': '<p>Ten</p>' }, []],
    ['files copied in a file manager, which gives their names as text', [file('lease.pdf'), file('my plan.pdf')], { 'text/plain': '/home/me/lease.pdf\nfile:///home/me/my%20plan.pdf' }, ['lease.pdf', 'my plan.pdf']],
    ['a file really named image.png, copied in a file manager (#158)', [image()], { 'text/plain': '/home/me/image.png' }, ['image.png']],
    ['words alone', [], { 'text/plain': 'Hello' }, []],
  ])('a paste in the body of %s', async (_, files, text, attached) => {
    const { form } = open()
    fireEvent.paste(form().querySelector('.ProseMirror')!, { clipboardData: pasted(files, text) })
    await settle()
    expect(names(form())).toEqual(attached)
    const words = form().querySelector('.ProseMirror')!.textContent!
    if (attached.length) expect(words).toBe('')
    else expect(words).toMatch(/Hello|10|Ten/)
  })

  it('pictures pasted one after another are told apart by name; a paste in the subject is the field’s', async () => {
    const { form } = open()
    const body = form().querySelector('.ProseMirror')!
    for (let i = 0; i < 2; i++) fireEvent.paste(body, { clipboardData: pasted([image()]) })
    expect(fireEvent.paste(within(form()).getByLabelText('Subject'), { clipboardData: pasted([image()]) })).toBe(true)
    await settle()
    expect(names(form())).toEqual(['Pasted picture.png', 'Pasted picture 2.png'])
  })
})

describe('the account’s limit', () => {
  const MB = 1024 * 1024
  it('says nothing until the files come near it, then how much is used, and past it what to do, refusing Send', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await choose(form(), file('a.mov', 'video/quicktime', 12 * MB))
    expect(form().querySelector('.attached-note')).toBeNull()
    await choose(form(), file('b.mov', 'video/quicktime', 9.3 * MB))
    expect(form().querySelector('.attached-note')!.textContent).toBe('21.3 MB of the 25 MB this account can send.')
    await choose(form(), file('c.mov', 'video/quicktime', 3.71 * MB))
    expect(form().querySelector('.attached-note')!.textContent).toBe('These files are 25.1 MB together. This account can send 25 MB at most. Remove some, or send links to them instead.')
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText(/^Not sent\. These files are 25\.1 MB together/)).toBeTruthy()
    press(form(), 'Remove a.mov')
    expect(form().querySelector('.attached-note')).toBeNull()
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(1)
  })

  it('not known, nothing is said, and it goes', async () => {
    vi.spyOn(fileBackend, 'limit').mockResolvedValue(null)
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await choose(form(), file('a.mov', 'video/quicktime', 90 * MB))
    expect(form().querySelector('.attached-note')).toBeNull()
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(1)
  })
})

describe('Send, while files are on their way', () => {
  it('waits for them, saying so, and goes once with them all', async () => {
    const asks = slowly()
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await choose(form(), file('a.pdf'), file('b.pdf'))
    fireEvent.submit(form())
    fireEvent.submit(form())
    expect(within(form()).getByText('Your message will be sent once its files are attached.')).toBeTruthy()
    expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(true)
    await asks[1]!.end()
    expect(outbox.items).toHaveLength(0)
    await asks[0]!.end()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(desk.getState().stack).not.toContain(id)
    // In the order they were chosen, not the one they came in.
    expect((await fileBackend.read(sent()[0]!.attachments!)).files.map(k => k.file.name)).toEqual(['a.pdf', 'b.pdf'])
  })

  it('Don’t send yet stops the wait; one that fails stops it too, saying which', async () => {
    const asks = slowly()
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    await choose(form(), file('a.pdf'))
    fireEvent.submit(form())
    press(form(), 'Don’t send yet')
    fireEvent.submit(form())
    await asks[0]!.end(new NotAttached('Mail couldn’t reach its service to attach this file.', true))
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. “a.pdf” isn’t attached. Try it again, or remove it, then send.')).toBeTruthy()
    expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(false)
  })

  it.each([
    ['one of them has failed', 2048, 'Not sent. “a.pdf” isn’t attached. Try it again, or remove it, then send.'],
    ['they are too much together', 26 * 1024 * 1024, /^Not sent\. These files are 26\.1 MB together/],
  ])('it refuses at once when %s, whatever is still to come (#158)', async (_, bytes, words) => {
    const asks = slowly()
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    await choose(form(), file('a.pdf'), file('b.pdf', 'application/pdf', bytes))
    if (bytes === 2048) await asks[0]!.end(new NotAttached('Mail couldn’t reach its service to attach this file.', true))
    fireEvent.submit(form())
    expect(screen.getByText(words)).toBeTruthy()
    expect(within(form()).queryByText('Your message will be sent once its files are attached.')).toBeNull()
    expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(false)
    // Nor does it go once they have come.
    for (const a of asks) await a.end()
    expect(outbox.items).toHaveLength(0)
  })

  it('closed while it waits: not sent, and the file still reaches the draft', async () => {
    const asks = slowly()
    const { id, form } = open()
    type(form(), 'To', 'tess@example.org')
    await choose(form(), file('a.pdf'))
    fireEvent.submit(form())
    close(id)
    await waitFor(() => expect(screen.getByText('Not sent. The message is in Drafts.')).toBeTruthy())
    await asks[0]!.end()
    expect(outbox.items).toHaveLength(0)
    expect(drafts.items[0]!.attachments).toHaveLength(1)
  })
})

describe('"See attached", with nothing attached', () => {
  const dialog = () => document.querySelector<HTMLElement>('[role=dialog]')

  it('asks before it goes: Cancel, where the keyboard starts, keeps it; Send anyway sends it', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await write(form(), 'The lease is attached.')
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(0)
    await waitFor(() => expect(document.activeElement!.textContent).toBe('Cancel'))
    press(dialog()!, 'Cancel')
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(0)
    fireEvent.submit(form())
    press(dialog()!, 'Send anyway')
    expect(outbox.items).toHaveLength(1)
  })

  it('taken back after Send anyway it isn’t asked again; with a file taken off it since, it is', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await write(form(), 'The lease is attached.')
    fireEvent.submit(form())
    press(dialog()!, 'Send anyway')
    await settle()
    act(() => void reopen(sent()[0]!.sendId))
    await settle()
    const again = () => document.querySelector<HTMLElement>('form.compose')!
    fireEvent.submit(again())
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
    await settle()
    const other = open()
    type(other.form(), 'To', 'tess@example.org')
    type(other.form(), 'Subject', 'Lease')
    await write(other.form(), 'The lease is attached.')
    await choose(other.form(), file('lease.pdf'))
    fireEvent.submit(other.form())
    await settle()
    act(() => void reopen(sent()[1]!.sendId))
    await settle()
    press(again(), 'Remove lease.pdf')
    fireEvent.submit(again())
    expect(outbox.items).toHaveLength(1)
    expect(dialog()).not.toBeNull()
    press(dialog()!, 'Cancel')
  })

  it('a file on it: nothing is asked', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await write(form(), 'The lease is attached.')
    await choose(form(), file('lease.pdf'))
    fireEvent.submit(form())
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
  })

  it('a reply that only quotes it isn’t asked about; one that says it itself is', async () => {
    // Banksia's message says the blank form is attached.
    const { id, form } = open('reply:t-banksia')
    expect(form().querySelector('.ProseMirror')!.textContent).toContain('attached')
    await write(form(), 'Thanks, Saturday suits.')
    fireEvent.submit(form())
    expect(dialog()).toBeNull()
    expect(outbox.items).toHaveLength(1)
    expect(desk.getState().stack).not.toContain(id)
    const again = open('reply:t-banksia')
    await write(again.form(), 'I attach the forms.')
    fireEvent.submit(again.form())
    expect(dialog()).not.toBeNull()
    press(dialog()!, 'Cancel')
  })
})

describe('drafts', () => {
  it('a file alone makes a draft, which opens again with it, unchanged until something is', async () => {
    const { id, form } = open()
    await choose(form(), file('a.pdf'), file('b.jpg', 'image/jpeg'))
    close(id)
    await waitFor(() => expect(drafts.items.map(d => d.open)).toEqual([false]))
    const kept = drafts.items[0]!
    expect(kept.attachments).toHaveLength(2)
    const again = open(`draft:${kept.id}`)
    await settle()
    expect(names(again.form())).toEqual(['a.pdf', 'b.jpg'])
    expect(said(again.form())).toBe('')
    await act(() => drafts.flushAll())
    expect({ ...drafts.items[0]!, rev: 0, modifiedAt: 0 }).toEqual({ ...kept, open: true, rev: 0, modifiedAt: 0 })
  })

  it('names a file as soon as it has come, not a pause later, and all the while its window is open: the service lets go of one nothing names', async () => {
    const asks = slowly()
    const { form } = open()
    await choose(form(), file('a.pdf'))
    expect(drafts.items).toHaveLength(0)
    await asks[0]!.end()
    // Well within the second a typed change waits.
    const named = drafts.items[0]!.attachments
    expect((await fileBackend.read(named)).files.map(k => k.file.name)).toEqual(['a.pdf'])
    expect(drafts.items[0]!.open).toBe(true)
    type(form(), 'Subject', 'Lease')
    await act(() => drafts.flushAll())
    expect(drafts.items[0]).toMatchObject({ subject: 'Lease', attachments: named })
  })

  it('Discard, then Undo, brings them back', async () => {
    const { form } = open()
    await choose(form(), file('a.pdf'))
    press(form(), 'Discard')
    await settle()
    expect(drafts.items).toHaveLength(0)
    press(document.body, 'Undo')
    await waitFor(() => expect(drafts.items).toHaveLength(1))
    const again = open(`draft:${drafts.items[0]!.id}`)
    await settle()
    expect(names(again.form())).toEqual(['a.pdf'])
  })

  it.each([['comes before Undo', true], ['comes after Undo', false]])('discarded with one on its way, which %s: it is in the draft brought back', async (_, before) => {
    const asks = slowly()
    const { form } = open()
    await choose(form(), file('a.pdf'))
    press(form(), 'Discard')
    await settle()
    if (before) await asks[0]!.end()
    expect(drafts.items).toHaveLength(0)
    press(document.body, 'Undo')
    await settle()
    if (!before) await asks[0]!.end()
    const [id] = drafts.items[0]!.attachments
    expect((await fileBackend.read([id!])).files.map(k => k.file.name)).toEqual(['a.pdf'])
  })

  it('closed with one on its way: it comes to its own draft, and to no other message; opened meanwhile, it is seen to come', async () => {
    const asks = slowly()
    const first = open()
    type(first.form(), 'Subject', 'First')
    await choose(first.form(), file('a.pdf'))
    const second = open()
    type(second.form(), 'Subject', 'Second')
    await choose(second.form(), file('b.pdf'))
    expect(names(first.form())).toEqual(['a.pdf'])
    close(first.id)
    await waitFor(() => expect(drafts.items.some(d => d.subject === 'First')).toBe(true))
    const draft = () => drafts.items.find(d => d.subject === 'First')!
    expect(draft().attachments).toEqual(['unfinished:a.pdf'])
    const again = open(`draft:${draft().id}`)
    expect(states(again.form())).toEqual(['coming'])
    close(again.id)
    await settle()
    await asks[0]!.end()
    expect((await fileBackend.read(draft().attachments)).files.map(k => k.file.name)).toEqual(['a.pdf'])
    expect(draft().open).toBe(false)
    expect(names(second.form())).toEqual(['b.pdf'])
  })

  it('closed with one that then can’t be attached: it is said, and still listed when the draft is opened', async () => {
    const asks = slowly()
    const { id, form } = open()
    type(form(), 'Subject', 'Lease')
    await choose(form(), file('a.pdf'))
    close(id)
    await settle()
    await asks[0]!.end(new NotAttached('This computer’s disk has too little room.', true))
    expect(screen.getByText('“a.pdf” isn’t attached to your draft “Lease”. This computer’s disk has too little room.')).toBeTruthy()
    const again = open(`draft:${drafts.items[0]!.id}`)
    expect(states(again.form())).toEqual(['failed'])
    press(again.form(), 'Try again: a.pdf')
    await settle()
    await asks[1]!.end()
    expect(states(again.form())).toEqual(['kept'])
  })

  it('files gone since, and one whose upload never ended, are said as the draft opens; nothing goes until each is removed', async () => {
    drafts.add({ id: 'd-gone', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: '', subject: 'Hi', html: '<p>Hi</p>', attachments: ['0b6a2c1e-1111-4222-8333-444455556666', 'unfinished:my%20plan.pdf'], sendId: null, open: false, modifiedAt: 1 })
    const { form } = open('draft:d-gone')
    await settle()
    expect(states(form())).toEqual(['gone', 'gone'])
    expect(names(form())).toEqual(['Attachment', 'my plan.pdf'])
    expect(list(form())!.textContent).toContain('This file isn’t on this computer any more')
    expect(list(form())!.textContent).toContain('This file wasn’t attached before its draft was closed')
    await act(() => drafts.flushAll())
    expect(drafts.get('d-gone')!.attachments).toEqual(['0b6a2c1e-1111-4222-8333-444455556666', 'unfinished:my%20plan.pdf'])
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. 2 files aren’t attached. Remove them, then send.')).toBeTruthy()
    press(form(), 'Remove Attachment')
    press(form(), 'Remove my plan.pdf')
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(1)
  })

  it('Undo Send brings them back, and sent again as it was it is the same message; the Outbox shows its paperclip', async () => {
    const { form } = open()
    type(form(), 'To', 'tess@example.org')
    type(form(), 'Subject', 'Lease')
    await choose(form(), file('a.pdf'), file('b.pdf'))
    fireEvent.submit(form())
    const [message] = sent()
    const box = render(<OutboxList />)
    expect(within(box.container).getByRole('img', { name: 'Has attachments' })).toBeTruthy()
    box.unmount()
    await settle()
    act(() => void reopen(message!.sendId))
    await settle()
    const again = () => document.querySelector<HTMLElement>('form.compose')!
    expect(names(again())).toEqual(['a.pdf', 'b.pdf'])
    fireEvent.submit(again())
    expect(sent()).toEqual([message])
  })
})

describe('forwarding a message with files', () => {
  const files = (THREADS.flatMap(t => t.messages).find(m => m.attachments?.length)!.attachments!)
  const two: Attachment[] = [{ ...files[0]!, id: 'a-1', name: 'form.pdf' }, { ...files[0]!, id: 'a-2', name: 'falls.jpg' }]
  const thread: Thread = { ...THREADS[0]!, id: 't-files', subject: 'Lease', messages: [{ id: 'm-files', from: 'tess', to: ['me'], at: '2026-12-19T01:00:00Z', body: 'The form is attached.', attachments: two }] }
  beforeEach(() => act(() => mergeThreads([thread])))
  afterEach(() => act(() => mergeThreads([], ['t-files'])))

  it('starts with them, in order, each removable; left as it opened it is no draft', async () => {
    const { id, form } = open('forward:t-files')
    await settle()
    expect(names(form())).toEqual(['form.pdf', 'falls.jpg'])
    // Its files are named by a draft while it is open, though nothing has been changed.
    expect(drafts.items.map(d => d.attachments.length)).toEqual([2])
    expect(drafts.items[0]!.html).toContain('The form is attached.')
    close(id)
    await settle()
    expect(drafts.items).toHaveLength(0)
    const again = open('forward:t-files')
    await settle()
    type(again.form(), 'To', 'sam@example.org')
    press(again.form(), 'Remove form.pdf')
    await write(again.form(), 'See attached')
    fireEvent.submit(again.form())
    expect((await fileBackend.read(sent()[0]!.attachments!)).files.map(k => k.file.name)).toEqual(['falls.jpg'])
  })

  it('its text deleted, its files kept: opened again it says only the text is left out, and including it adds none twice', async () => {
    const { id, form } = open('forward:t-files')
    await settle()
    await act(async () => {
      form().querySelector('.ProseMirror')!.innerHTML = '<p>Only the files</p>'
      await new Promise(r => setTimeout(r, 50))
    })
    close(id)
    await waitFor(() => expect(drafts.items.map(d => d.open)).toEqual([false]))
    const again = open(`draft:${drafts.items[0]!.id}`)
    await settle()
    expect(names(again.form())).toEqual(['form.pdf', 'falls.jpg'])
    expect(within(again.form()).getByText('The text of the message you’re forwarding isn’t included.')).toBeTruthy()
    press(again.form(), 'Include it')
    await settle()
    expect(again.form().querySelector('.ProseMirror')!.textContent).toContain('The form is attached.')
    expect(names(again.form())).toEqual(['form.pdf', 'falls.jpg'])
  })

  it('a draft of one written in a Mail that couldn’t send files says they aren’t included', async () => {
    const old = { rev: 1, account: null, kind: 'forward' as const, threadId: 't-files', inReplyTo: null, to: 'sam@example.org', cc: '', bcc: '', subject: 'Fwd: Lease', attachments: [], sendId: null, open: false, modifiedAt: 1 }
    drafts.add({ ...old, id: 'd-old', route: 'forward=m-files:t-files', html: '<p>Hi</p><p>Begin forwarded message:</p><blockquote><p>The form is attached.</p></blockquote>' })
    const whole = open('draft:d-old')
    expect(list(whole.form())).toBeNull()
    expect(within(whole.form()).getByText('The forwarded message’s attachments aren’t included.')).toBeTruthy()
    // Attached by hand since, it is no longer said: it would be false.
    await choose(whole.form(), file('form.pdf'), file('falls.jpg', 'image/jpeg'))
    expect(within(whole.form()).queryByText(/aren’t included/)).toBeNull()
    // One kept before its text had come gets both.
    drafts.add({ ...old, id: 'd-without', route: 'forward=m-files+:t-files', html: '<p>Hi</p>' })
    const without = open('draft:d-without')
    press(without.form(), 'Include it')
    await settle()
    expect(names(without.form())).toEqual(['form.pdf', 'falls.jpg'])
    expect(within(without.form()).queryByText(/aren’t included/)).toBeNull()
  })

  it('Send says a file isn’t attached before it asks about the text left out (#158)', async () => {
    drafts.add({ id: 'd-both', rev: 1, account: null, kind: 'forward', route: 'forward=m-files+:t-files', threadId: 't-files', inReplyTo: null, to: 'sam@example.org', cc: '', bcc: '', subject: 'Fwd: Lease', html: '<p>Hi</p>', attachments: ['unfinished:plan.pdf'], sendId: null, open: false, modifiedAt: 1 })
    const { form } = open('draft:d-both')
    await settle()
    fireEvent.submit(form())
    expect(screen.getByText('Not sent. “plan.pdf” isn’t attached. Remove it, then send.')).toBeTruthy()
    press(form(), 'Remove plan.pdf')
    fireEvent.submit(form())
    expect(screen.getByText('Not sent. Choose Include it or Send without it.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('closed as it opened while they come, what comes isn’t waited for; a reply starts with none', async () => {
    const asks = slowly('keepReceived')
    const { id } = open('forward:t-files')
    await settle()
    close(id)
    await settle()
    expect(asks.map(a => a.signal.aborted)).toEqual([true, true])
    const reply = open('reply:t-files')
    await settle()
    expect(list(reply.form())).toBeNull()
  })

  it('those still to be fetched show so, and Send waits; one that can’t be had says why, with Try again and Remove', async () => {
    const asks = slowly('keepReceived')
    const { form } = open('forward:t-files')
    await settle()
    type(form(), 'To', 'sam@example.org')
    expect(within(form()).getAllByText('Fetching')).toHaveLength(2)
    fireEvent.submit(form())
    await asks[0]!.end()
    await asks[1]!.end(new NotAttached('Gmail didn’t give Mail the file just now, so it isn’t attached. Try again in a moment.', true))
    expect(outbox.items).toHaveLength(0)
    expect(list(form())!.textContent).toContain('Gmail didn’t give Mail the file just now')
    expect(within(form()).getByRole('button', { name: 'Remove falls.jpg' })).toBeTruthy()
    press(form(), 'Try again: falls.jpg')
    await settle()
    await asks[2]!.end()
    fireEvent.submit(form())
    expect(sent()[0]!.attachments).toHaveLength(2)
  })

  it('a draft of it kept while they come names them, and one opened again fetches what hadn’t', async () => {
    const asks = slowly('keepReceived')
    const { id, form } = open('forward:t-files')
    await settle()
    type(form(), 'To', 'sam@example.org')
    press(form(), 'Cancel falls.jpg')
    close(id)
    await waitFor(() => expect(drafts.items.map(d => d.attachments)).toEqual([['received:a-1']]))
    await asks[0]!.end()
    const [kept] = drafts.items
    expect(kept!.attachments[0]).not.toContain(':')
    // As after a restart: its draft names one that was never fetched.
    drafts.add({ ...kept!, id: 'd-restart', attachments: [kept!.attachments[0]!, 'received:a-2'], open: false })
    const again = open('draft:d-restart')
    await settle()
    expect(names(again.form())).toEqual(['form.pdf', 'falls.jpg'])
    expect(states(again.form())).toEqual(['kept', 'coming'])
    await asks.at(-1)!.end()
    expect(states(again.form())).toEqual(['kept', 'kept'])
  })
})
