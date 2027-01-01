// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { addressInput, addressValue } from './addressTesting'
import { App, desk } from './app'
import { THREADS } from './data'
import type { Message, Thread } from './data'
import { draftFromElsewhere } from './drafts'
import { asksOf, linkAt } from './junk'
import { JUNK_SANDBOX, SANDBOX } from './mailHtml'
import { outbox } from './outbox'
import { setLoadImages } from './readingPrefs'
import { filesIn } from './others'
import { loadForwarded } from './source'
import { allThreads, diff, replaceThreads, threadById, toInboxLabel, undo } from './store'

/** Junk (#850): each account's junk as a mailbox, the way in and out of it, and what is held back while reading it. */

const LINK = 'https://parcels.example/track?id=7'
const message = (id: string, more: Partial<Message> = {}): Message => ({ id: `${id}:1`, from: 'tess', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: `About the ${id} picnic: ${LINK}`, ...more })
const thread = (id: string, more: Partial<Thread> = {}): Thread => ({ id, subject: `Subject ${id}`, mailbox: 'inbox', unread: false, flagged: false, messages: [message(id)], ...more })
const file = { id: 'f1', name: 'Parcel.pdf', kind: 'pdf' as const, size: '1 KB', tags: ['picnic'] }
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
const search = (label: string) => fireEvent.change(screen.getByLabelText(label), { target: { value: 'picnic' } })
const found = () => [...new Set(rows().map(r => r.replace(/^top-/, '')))].sort()
const frame = () => document.querySelector<HTMLIFrameElement>('iframe.mail-html')!
/** Every item of the Message menu, off or not. */
const messageMenuWords = () => {
  const title = screen.getByRole('menuitem', { name: 'Message' })
  fireEvent.click(title)
  const items = within(screen.getByRole('menu')).getAllByRole('menuitem').map(i => i.textContent ?? '')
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
    search('Search mail')
    expect(rows().length).toBeGreaterThan(0)
    expect(rows().filter(r => r.includes('junk'))).toEqual([])
    mailbox(/^Junk/)
    search('Search Junk')
    expect(found()).toEqual(['junk', 'junkHtml'])
    // Its files too, in the search's Media.
    fireEvent.click(screen.getByRole('radio', { name: 'Media' }))
    expect(screen.getByRole('heading', { level: 2, name: /^Junk/ }).textContent).toContain('1 files')
  })

  it('a search typed over a smart mailbox opened from Junk is of all mail, not of Junk', async () => {
    search('Search mail')
    fireEvent.click(screen.getByRole('button', { name: 'Save as smart mailbox…' }))
    fireEvent.change(screen.getByRole('textbox', { name: 'Name' }), { target: { value: 'Picnics' } })
    await act(async () => void fireEvent.click(screen.getByRole('button', { name: 'Save' })))
    mailbox(/^Junk/)
    mailbox(/^Picnics/)
    expect(found()).toContain('inbox')
    expect(found().filter(r => r.startsWith('junk'))).toEqual([])
    search('Search mail')
    expect(found()).toContain('inbox')
    expect(found().filter(r => r.startsWith('junk'))).toEqual([])
  })

  it('a search typed over the Outbox opened from Junk stays of all mail as the last message in it goes', () => {
    mailbox(/^Junk/)
    act(() => outbox.add({ message: { to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', sendId: 'id-0000000000000850' }, route: 'new', toShown: 'Tess Calder' }))
    mailbox(/^Outbox/)
    search('Search mail')
    expect(found()).toContain('inbox')
    act(() => void outbox.takeBack('id-0000000000000850'))
    expect(within(sidebar()).queryByRole('button', { name: /^Outbox/ })).toBeNull()
    expect(found()).toContain('inbox')
    expect(found().filter(r => r.startsWith('junk'))).toEqual([])
    // Left, it is for Junk, which the Outbox was opened over.
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: '' } })
    expect(rows()).toEqual(['junk', 'junkHtml'])
  })

  it('a link asked about isn’t asked about again over the next message, when its own has gone meanwhile', () => {
    mailbox(/^Junk/)
    fireEvent.click(option('junk'))
    fireEvent.click(screen.getByRole('link', { name: LINK }))
    expect(alert()).toBeTruthy()
    act(() => replaceThreads(MAIL.filter(t => t.id !== 'junk')))
    expect(alert()).toBeNull()
    fireEvent.click(option('junkHtml'))
    expect(alert()).toBeNull()
  })

  it('a link in HTML mail is asked about too, and its frame can open none itself; out of Junk it can', () => {
    const page = document.implementation.createHTMLDocument()
    page.body.innerHTML = HTML
    Object.defineProperty(page, 'URL', { value: 'about:srcdoc' })
    Object.defineProperty(page, 'readyState', { value: 'complete' })
    Object.defineProperty(page, 'images', { value: [] })
    const none = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'contentDocument')!
    Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', { configurable: true, get: () => page })
    try {
      mailbox(/^Junk/)
      fireEvent.click(option('junkHtml'))
      expect(frame().getAttribute('sandbox')).toBe(JUNK_SANDBOX)
      for (const press of [new MouseEvent('click', { bubbles: true, cancelable: true }), new MouseEvent('auxclick', { bubbles: true, cancelable: true, button: 1 })]) {
        act(() => void page.querySelector('a')!.dispatchEvent(press))
        expect(press.defaultPrevented).toBe(true)
        expect(alert()!.textContent).toContain(LINK)
        fireEvent.click(within(alert()!).getByRole('button', { name: 'Cancel' }))
      }
      mailbox(/^Inbox/)
      fireEvent.click(option('html'))
      expect(frame().getAttribute('sandbox')).toBe(SANDBOX)
    } finally {
      Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', none)
    }
  })

  it('read in Junk, a message whose copy in another account is in the Inbox is held back all the same', () => {
    const copy = { html: HTML, remoteImages: true, messageId: '<copy@parcels.example>' }
    act(() => replaceThreads([
      ...MAIL,
      thread('junkCopy', { mailbox: 'spam', account: 'b@example.net', conversation: 'copies', messages: [message('junkCopy', copy)] }),
      thread('inboxCopy', { account: 'a@example.net', conversation: 'copies', messages: [message('inboxCopy', { ...copy, at: '2026-12-14T02:00:01.000Z' })] }),
    ]))
    mailbox(/^Junk/)
    fireEvent.click(option('junkCopy'))
    expect(document.querySelector('[data-message]')!.getAttribute('data-message')).toBe('junkCopy:1')
    expect(frame().getAttribute('sandbox')).toBe(JUNK_SANDBOX)
    expect(screen.queryByRole('button', { name: 'Load images' })).toBeNull()
    // In the Inbox, where it is read as Inbox mail, it is as any other.
    mailbox(/^Inbox/)
    fireEvent.click(option('copies'))
    expect(document.querySelector('[data-message]')!.getAttribute('data-message')).toBe('inboxCopy:1')
    expect(frame().getAttribute('sandbox')).toBe(SANDBOX)
    expect(screen.getByRole('button', { name: 'Load images' })).toBeTruthy()
  })

  describe('a message there that began a conversation elsewhere, whose id it has', () => {
    const began = thread('began', { mailbox: 'spam', unread: true, messages: [message('began', { from: 'lookalike', at: '2026-12-15T01:00:00.000Z' })] })
    const answer = thread('answer', { mailbox: 'archive', unread: true, conversation: 'began', messages: [message('answer', { from: 'noah', at: '2026-12-15T02:00:00.000Z' })] })
    beforeEach(() => act(() => replaceThreads([...MAIL, began, answer])))

    it('is read apart from it, either way', () => {
      mailbox(/^Junk/)
      fireEvent.click(option('began'))
      expect([threadById('began')!.unread, threadById('answer')!.unread]).toEqual([false, true])
      expect(document.querySelector('.message-body')!.textContent).toContain('About the began')
      // Gone to next, it is opened and read though the one before has its id.
      act(() => replaceThreads([...MAIL, began, answer]))
      mailbox(/^Archive/)
      expect(option('began').getAttribute('aria-selected')).toBe('true')
      expect([threadById('began')!.unread, threadById('answer')!.unread]).toEqual([true, false])
      expect(document.querySelector('.message-body')!.textContent).toContain('About the answer')
    })

    it('is what Reply answers from Junk, and the conversation from elsewhere', async () => {
      const answered = async (place: RegExp, how: RegExp, what: (form: HTMLElement) => string) => {
        mailbox(place)
        fireEvent.click(option('began'))
        rowMenu('began').choose(how)
        const form = await waitFor(() => {
          const shown = document.querySelector<HTMLElement>('form.compose')
          expect(shown).toBeTruthy()
          return shown!
        })
        const said = what(form)
        await act(async () => void desk.close(form.closest('[data-desk-window]')!.getAttribute('data-desk-window')!))
        act(() => desk.focus('mail'))
        return said
      }
      const to = (form: HTMLElement) => addressValue(addressInput(form, 'To'))
      const text = (form: HTMLElement) => form.querySelector('[contenteditable]')!.textContent!
      expect(await answered(/^Junk/, /^Reply(?! all)/, to)).toContain('security@harbourbank-alerts.example')
      expect(await answered(/^Junk/, /^Forward/, text)).toContain('About the began')
      expect(await answered(/^Archive/, /^Reply(?! all)/, to)).toContain('noah@northwind.example')
      // Its text asked for after, as real mail's is: looked for where it is too.
      const which = (t: Thread) => t.messages.find(m => m.id === 'began:1')
      const none = vi.fn(async () => Response.json({ me: null, threads: [], next: null })) as unknown as typeof fetch
      expect(await loadForwarded(['began'], null, which, none, true)).toBeNull()
      expect(none).not.toHaveBeenCalled()
    })

    it('is what a draft made elsewhere that answers it opens as a reply to', () => {
      const m = message('mine', { from: 'me', draft: true, written: { subject: 'Re', to: '', cc: '', answers: { id: 'began:1', thread: 'began' } } })
      const mine = thread('mine', { mailbox: 'drafts', account: 'a@example.net', conversation: 'began', messages: [m] })
      expect(draftFromElsewhere(m.id, { thread: mine, message: m })!.route).toBe('reply@a@example.net;junk:began')
    })
  })

  it('more junk of the same conversation arriving leaves the one being read as it was', () => {
    const first = thread('first', { mailbox: 'spam', conversation: 'c', messages: [message('first'), message('first', { id: 'first:2', at: '2026-12-14T03:00:00.000Z' })] })
    act(() => replaceThreads([...MAIL, first]))
    mailbox(/^Junk/)
    fireEvent.click(option('first'))
    fireEvent.click(screen.getAllByRole('link', { name: LINK })[0]!)
    expect(alert()).toBeTruthy()
    act(() => replaceThreads([...allThreads(), thread('second', { mailbox: 'spam', unread: true, conversation: 'c', messages: [message('second', { at: '2026-12-15T03:00:00.000Z' })] })]))
    expect(option('first').getAttribute('aria-selected')).toBe('true')
    expect(rows()).not.toContain('second')
    expect(alert()).toBeTruthy()
  })

  it('the menu bar says what the window in front would do, and the main one’s again once that is closed', async () => {
    mailbox(/^Junk/)
    fireEvent.click(option('junk'))
    expect(has(messageMenuWords(), 'Not junk')).toBe(true)
    let other = ''
    await act(async () => {
      other = desk.openInstance('mail', { route: 'search:picnic' })
      desk.setRoute(other, 'search:picnic')
    })
    expect(has(messageMenuWords(), 'Move to Inbox')).toBe(true)
    await act(async () => void desk.close(other))
    act(() => desk.focus('mail'))
    expect(has(messageMenuWords(), 'Not junk')).toBe(true)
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

  it('is Not junk only where all it moves is in Junk', () => {
    replaceThreads(MAIL)
    expect([['junk'], ['junk', 'junkHtml'], ['junk', 'archive'], ['trash'], []].map(toInboxLabel)).toEqual(['Not junk', 'Not junk', 'Move to Inbox', 'Move to Inbox', 'Move to Inbox'])
    replaceThreads(THREADS)
  })

  it('reads a link from what is in it, a map’s area and a drawing’s link, and none within the page', () => {
    const box = document.createElement('div')
    box.innerHTML = `<a id="a" href="${LINK}"><b id="b">x</b></a><map><area id="c" href="mailto:bo@example.net"></map><svg><a id="d" href="${LINK}"><text id="e">x</text></a></svg><a id="f" href="#top">x</a><p id="g">x</p>`
    const at = (id: string) => linkAt(box.querySelector(`#${id}`))
    expect(['a', 'b', 'c', 'd', 'e', 'f', 'g'].map(at)).toEqual([LINK, LINK, 'mailto:bo@example.net', LINK, LINK, null, null])
    expect(linkAt(null)).toBeNull()
    // A named place inside a link, as in a table's cell: the browser opens the link round it.
    const outer = document.createElement('a')
    outer.href = LINK
    const inner = document.createElement('a')
    outer.appendChild(document.createElement('table')).appendChild(inner)
    expect(linkAt(inner)).toBe(LINK)
    // As the browser reads it, not as it is written.
    box.innerHTML = '<a id="a" href=" ht\ntps://p\u0430rcels.example/">x</a><a id="b" href="javascript:x()">x</a><a id="c" href="https://[bad">x</a><a id="d">x</a>'
    expect(['a', 'b', 'c', 'd'].map(at)).toEqual(['https://xn--prcels-3nf.example/', null, null, null])
    expect([LINK, 'mailto:bo@example.net'].map(asksOf)).toEqual(['Open parcels.example?', 'Open this email link?'])
  })
})

describe('Junk, with the service', () => {
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  it('says Gmail’s rule only where Gmail’s mail is listed', async () => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.setItem('mail.firstLook', 'seen 2')
    const account = (email: string, provider: string) => ({ id: `${provider}:${email}`, email, name: null, provider, state: 'signed-in' })
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = decodeURIComponent(input)
      if (url === '/api/accounts') return Response.json({ accounts: [account('a@gmail.example', 'gmail'), account('b@example.net', 'imap')], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?')) return Response.json({ me: 'a@gmail.example', mine: ['a@gmail.example', 'b@example.net'], threads: [], next: null, total: 0, totals: {} })
      return new Response('{}', { status: 404 })
    }))
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const app = await import('./app')
    render(<app.App />)
    await act(async () => void (await loadFromService()))
    const all = await waitFor(() => {
      const found = within(sidebar()).getAllByRole('button', { name: /^Junk/ })
      expect(found).toHaveLength(3)
      return found
    })
    const said = all.map(b => {
      fireEvent.click(b)
      return document.querySelector('.list-head .quiet-banner')?.textContent?.split(' may ')[0]!.split(' deletes ')[0]
    })
    expect(said).toEqual(['Gmail', 'Gmail', 'Your mail provider'])
  })
})
