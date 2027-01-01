// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { THREADS } from './data'
import type { Message, Thread } from './data'
import { asksOf, linkAt } from './junk'
import { setLoadImages } from './readingPrefs'
import { filesIn } from './others'
import { allThreads, diff, replaceThreads, threadById, undo } from './store'

/** Junk (#850): each account's junk as a mailbox, the way in and out of it, and what is held back while reading it. */

const LINK = 'https://parcels.example/track?id=7'
const message = (id: string, more: Partial<Message> = {}): Message => ({ id: `${id}:1`, from: 'tess', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: `About the ${id} picnic: ${LINK}`, ...more })
const thread = (id: string, more: Partial<Thread> = {}): Thread => ({ id, subject: `Subject ${id}`, mailbox: 'inbox', unread: false, flagged: false, messages: [message(id)], ...more })
const file = { id: 'f1', name: 'Parcel.pdf', kind: 'pdf' as const, size: '1 KB', tags: [] }
const HTML = `<p>Your parcel <a href="${LINK}">parcels.example</a> <a id="in" href="#top">Top</a></p><img data-remote-src="https://parcels.example/seen.png">`
const MAIL = [
  thread('inbox'),
  thread('quiet', { quiet: 'newsletter' }),
  thread('archive', { mailbox: 'archive' }),
  thread('sent', { mailbox: 'sent' }),
  thread('drafts', { mailbox: 'drafts' }),
  thread('trash', { mailbox: 'trash' }),
  thread('junk', { mailbox: 'spam', unread: true, flagged: true, messages: [message('junk', { attachments: [file] })] }),
  thread('junkHtml', { mailbox: 'spam', messages: [message('junkHtml', { html: HTML, remoteImages: true, at: '2026-12-13T02:00:00.000Z' })] }),
  thread('html', { messages: [message('html', { html: HTML, remoteImages: true, at: '2026-12-13T02:00:00.000Z' })] }),
]
const sidebar = () => screen.getByRole('navigation', { name: 'Mailboxes' })
const mailbox = (name: RegExp) => fireEvent.click(within(sidebar()).getByRole('button', { name }))
const option = (id: string) => document.getElementById(`row-${id}`)!
const rows = () => [...document.querySelectorAll('.list-pane [role=option]')].map(e => e.id.replace('row-', ''))
const rowMenu = (id: string) => {
  fireEvent.contextMenu(option(id))
  const items = screen.getAllByRole('menuitem').map(i => i.textContent ?? '')
  return { items, choose: (name: RegExp) => fireEvent.click(screen.getAllByRole('menuitem', { name }).at(-1)!) }
}
const messageMenu = () => {
  const title = screen.getByRole('menuitem', { name: 'Message' })
  fireEvent.click(title)
  const items = within(screen.getByRole('menu')).getAllByRole('menuitem').filter(i => i.getAttribute('aria-disabled') !== 'true').map(i => i.textContent ?? '')
  fireEvent.click(title)
  return items
}
const has = (items: readonly string[], name: string) => items.some(i => i.startsWith(name))
const bar = () => screen.queryByRole('group', { name: 'Junk' })
const alert = () => screen.queryByRole('alertdialog')

// A frame's page left out: happy-dom's would be parsed and fitted (reader.tsx), and would ask for its pictures.
const had = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'contentDocument')!
beforeAll(() => {
  Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', { configurable: true, get: () => null })
})
afterAll(() => {
  Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', had)
})

describe('Junk (#850)', () => {
  const opened = vi.fn()
  beforeEach(async () => {
    vi.stubGlobal('open', opened)
    opened.mockClear()
    replaceThreads(MAIL)
    render(<App />)
    act(() => desk.focus('mail'))
    await waitFor(() => expect(screen.getByLabelText('Search mail')).toBeTruthy())
  })
  afterEach(() => {
    cleanup()
    act(() => setLoadImages(false))
    replaceThreads(THREADS)
    vi.unstubAllGlobals()
  })

  it('is under Trash, with its unread count, and lists what is there; nothing else does', () => {
    const names = within(sidebar()).getAllByRole('button').map(b => b.textContent ?? '')
    const at = names.findIndex(n => n.startsWith('Junk'))
    expect(names[at]).toBe('Junk1')
    expect(names[at - 1]).toMatch(/^Trash/)
    for (const other of [/^Inbox/, /^Quiet/, /^Flagged/, /^Archive/, /^Trash/]) {
      mailbox(other)
      expect(rows().filter(r => r.startsWith('junk'))).toEqual([])
    }
    mailbox(/^Junk/)
    expect(rows()).toEqual(['junk', 'junkHtml'])
    expect(screen.getByText(/^Gmail deletes mail in Junk after about 30 days/)).toBeTruthy()
    expect(filesIn(allThreads())).toEqual([])
  })

  it('Move to Junk takes mail from the Inbox, Quiet and the Archive, not what you sent or are writing, and Undo takes it back', () => {
    for (const [id, place] of [['inbox', /^Inbox/], ['quiet', /^Quiet/], ['archive', /^Archive/]] as const) {
      mailbox(place)
      const was = threadById(id)!
      rowMenu(id).choose(/^Move to Junk/)
      expect(threadById(id)).toMatchObject({ mailbox: 'spam', quiet: undefined })
      expect(screen.getByText('Moved to Junk')).toBeTruthy()
      act(() => undo())
      expect(threadById(id)).toMatchObject({ mailbox: was.mailbox, quiet: was.quiet })
    }
    for (const [id, place] of [['sent', /^Sent/], ['drafts', /^Drafts/], ['trash', /^Trash/], ['junk', /^Junk/]] as const) {
      mailbox(place)
      expect(has(rowMenu(id).items, 'Move to Junk'), id).toBe(false)
      fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
      fireEvent.click(option(id))
      expect(has(messageMenu(), 'Move to Junk'), id).toBe(false)
    }
  })

  it('Not junk, by its button, the row’s menu, the Message menu or its key, puts it in the Inbox; Undo puts it back', () => {
    mailbox(/^Junk/)
    fireEvent.click(option('junk'))
    expect(has(messageMenu(), 'Not junk')).toBe(true)
    expect(has(messageMenu(), 'Move to Inbox')).toBe(false)
    const back = () => {
      expect(threadById('junk')!.mailbox).toBe('inbox')
      expect(screen.getByText('Moved to Inbox')).toBeTruthy()
      act(() => undo())
      expect(threadById('junk')!.mailbox).toBe('spam')
      fireEvent.click(option('junk'))
    }
    fireEvent.click(within(bar()!).getByRole('button', { name: 'Not junk' }))
    back()
    const menu = rowMenu('junk')
    expect(has(menu.items, 'Move to Inbox')).toBe(false)
    menu.choose(/^Not junk/)
    back()
    fireEvent.keyDown(option('junk'), { key: 'J', code: 'KeyJ', ctrlKey: true, shiftKey: true })
    back()
    // Elsewhere it is Move to Inbox, and there is no bar.
    mailbox(/^Archive/)
    fireEvent.click(option('archive'))
    expect(has(messageMenu(), 'Move to Inbox')).toBe(true)
    expect(bar()).toBeNull()
  })

  it('a link is asked about before it opens, its whole address shown, with Cancel the one Return presses', () => {
    mailbox(/^Junk/)
    fireEvent.click(option('junk'))
    const link = screen.getByRole('link', { name: LINK })
    expect(fireEvent.click(link)).toBe(false)
    expect(alert()!.textContent).toContain('Open parcels.example?')
    expect(alert()!.textContent).toContain(LINK)
    expect(document.activeElement?.textContent).toBe('Cancel')
    fireEvent.click(within(alert()!).getByRole('button', { name: 'Cancel' }))
    expect(alert()).toBeNull()
    expect(opened).not.toHaveBeenCalled()
    fireEvent(link, new MouseEvent('auxclick', { bubbles: true, cancelable: true, button: 1 }))
    fireEvent.click(within(alert()!).getByRole('button', { name: 'Open link' }))
    expect(opened.mock.calls).toEqual([[LINK, '_blank', 'noopener,noreferrer']])
    // In the Inbox it opens as ever.
    mailbox(/^Inbox/)
    fireEvent.click(option('inbox'))
    const still = screen.getByRole('link', { name: LINK })
    // Opened by the browser: stopped here, as tests don't leave this computer.
    still.addEventListener('click', e => e.preventDefault())
    fireEvent.click(still)
    expect(alert()).toBeNull()
  })

  it('pictures from the web never load, though Settings says always, and nothing there offers to', () => {
    act(() => setLoadImages(true))
    fireEvent.click(option('html'))
    const page = () => document.querySelector<HTMLIFrameElement>('iframe.mail-html')!.srcdoc
    expect(page()).toContain(' src="https://parcels.example/seen.png"')
    mailbox(/^Junk/)
    fireEvent.click(option('junkHtml'))
    expect(page()).not.toContain(' src="https://parcels.example/seen.png"')
    expect(page()).not.toMatch(/img-src[^;]*https:/)
    act(() => setLoadImages(false))
    expect(screen.queryByRole('button', { name: 'Load images' })).toBeNull()
    // Out of Junk, they are as Settings says again.
    fireEvent.click(within(bar()!).getByRole('button', { name: 'Not junk' }))
    mailbox(/^Inbox/)
    fireEvent.click(option('junkHtml'))
    expect(screen.getByRole('button', { name: 'Load images' })).toBeTruthy()
  })

  it('a search there finds what is there alone, and none made elsewhere does', () => {
    const search = (label: string) => fireEvent.change(screen.getByLabelText(label), { target: { value: 'picnic' } })
    search('Search mail')
    expect(rows().length).toBeGreaterThan(0)
    expect(rows().filter(r => r.includes('junk'))).toEqual([])
    mailbox(/^Junk/)
    search('Search Junk')
    expect([...new Set(rows().map(r => r.replace(/^top-/, '')))].sort()).toEqual(['junk', 'junkHtml'])
  })
})

describe('what a change to Junk sends, and where a link goes', () => {
  const t = (mailbox: Thread['mailbox']) => thread('x', { mailbox })
  it('goes as the service names it; out of it to Sent or Drafts (Undo) as Archive', () => {
    expect(diff(t('inbox'), t('spam'))).toEqual({ mailbox: 'spam' })
    expect(diff(t('spam'), t('inbox'))).toMatchObject({ mailbox: 'inbox', quiet: 'none' })
    expect(diff(t('spam'), t('sent'))).toEqual({ mailbox: 'archive' })
    expect(diff(t('inbox'), t('sent'))).toEqual({})
  })

  it('reads a link from what is in it, a map’s area and a drawing’s link, and none within the page', () => {
    const box = document.createElement('div')
    box.innerHTML = `<a id="a" href="${LINK}"><b id="b">x</b></a><map><area id="c" href="mailto:bo@example.net"></map><svg><a id="d" href="${LINK}"><text id="e">x</text></a></svg><a id="f" href="#top">x</a><p id="g">x</p>`
    const at = (id: string) => linkAt(box.querySelector(`#${id}`))
    expect(['a', 'b', 'c', 'd', 'e', 'f', 'g'].map(at)).toEqual([LINK, LINK, 'mailto:bo@example.net', LINK, LINK, null, null])
    expect(linkAt(null)).toBeNull()
    // As the browser reads it, not as it is written.
    box.innerHTML = '<a id="a" href=" ht\ntps://p\u0430rcels.example/">x</a><a id="b" href="javascript:x()">x</a><a id="c" href="https://[bad">x</a><a id="d">x</a>'
    expect(['a', 'b', 'c', 'd'].map(at)).toEqual(['https://xn--prcels-3nf.example/', null, null, null])
    expect([LINK, 'mailto:bo@example.net'].map(asksOf)).toEqual(['Open parcels.example?', 'Open this email link?'])
  })
})
