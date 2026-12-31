// @vitest-environment happy-dom
import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import { createDesk } from '@liberation-data/desk'
import { DeskShell } from '@liberation-data/desk/react'
import { StrictMode } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { Thread } from './data'
import { Reader } from './reader'

// This test document can't measure a frame's page; what is tested here is the frame itself.
vi.mock('./mailHtml', async real => ({ ...(await real<typeof import('./mailHtml')>()), whenParsed: () => () => {} }))

afterEach(cleanup)

describe('"Pictures described by" below a conversation', () => {
  const show = (caption?: string) => {
    const file = { id: 'f', name: 'IMG_1.jpg', kind: 'photo' as const, size: '2 MB', tags: [], ...(caption ? { caption } : {}) }
    const thread: Thread = {
      id: 't', subject: 'Plans', mailbox: 'inbox', unread: false, flagged: false,
      messages: [{ id: 'm', from: 'ada', to: ['me'], at: '2026-12-01T00:00:00Z', body: 'Hi', attachments: [file] }],
    }
    render(<DeskShell desk={createDesk()}><Reader thread={thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
  }

  it('is said of pictures that have been', () => {
    show('Ferns by a creek')
    expect(screen.queryByText(/Pictures described/)).not.toBeNull()
  })

  it('is not said of real mail’s, which none has described', () => {
    show()
    expect(screen.queryByText(/Pictures described/)).toBeNull()
  })
})

describe('a message drawn from its HTML', () => {
  it('is told it is on light, as it is drawn on white, so its own dark styles never put pale text there (#225)', () => {
    const thread: Thread = {
      id: 't', subject: 'Invitation', mailbox: 'inbox', unread: false, flagged: false,
      messages: [{ id: 'm', from: 'ada', to: ['me'], at: '2026-12-01T00:00:00Z', body: 'When', html: '<p>When</p>', attachments: [] }],
    }
    const shown = render(<DeskShell desk={createDesk()}><Reader thread={thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
    const scheme = document.querySelector<HTMLIFrameElement>('iframe.mail-html')?.style.colorScheme
    shown.unmount()
    expect(scheme).toBe('light')
  })
})

describe('a sentence of the summary leads to its words (#736)', () => {
  const thread = (id: string): Thread => ({
    id, subject: 'The hall', mailbox: 'inbox', unread: false, flagged: false,
    summary: [{ text: 'The hall is booked.', cites: [{ message: '1@x', words: 'have the hall' }] }],
    messages: [
      { id: `${id}1`, messageId: '1@x', from: 'ada', to: ['me'], at: '2026-12-01T00:00:00Z', body: 'We have the hall.' },
      { id: `${id}2`, from: 'ada', to: ['me'], at: '2026-12-02T00:00:00Z', body: 'Lovely.' },
    ],
  })
  const at = (t: Thread) => <DeskShell desk={createDesk()}><Reader thread={t} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>
  const isOpen = (id: string) => document.querySelector(`[data-message="${id}"]`)!.hasAttribute('data-open')
  const marked = () => (highlights.get('mail-cited') as { range: Range } | undefined)?.range.toString()
  const highlights = new Map<string, unknown>()
  const press = () => act(() => screen.getByRole('link', { name: 'The hall is booked.' }).click())

  it('opens their message and marks them, until it is folded or another conversation is shown', async () => {
    highlights.clear()
    vi.stubGlobal('CSS', { ...globalThis.CSS, highlights })
    vi.stubGlobal('Highlight', class { constructor(readonly range: Range) {} })
    const rects = vi.spyOn(Range.prototype, 'getClientRects').mockReturnValue([new DOMRect(0, 0, 50, 20)] as unknown as DOMRectList)
    try {
      const shown = render(at(thread('a')))
      expect(isOpen('a1')).toBe(false)
      press()
      await waitFor(() => expect(marked()).toBe('have the hall'))
      expect(isOpen('a1')).toBe(true)
      expect(screen.getByText(/^Shown in the message from .*2026/).getAttribute('role')).toBe('status')
      const head = document.querySelector<HTMLButtonElement>('[data-message="a1"] .message-toggle')!
      act(() => head.click())
      expect(marked()).toBeUndefined()
      // Opened again by hand, nothing is marked and it doesn't move.
      act(() => head.click())
      expect(isOpen('a1')).toBe(true)
      expect(marked()).toBeUndefined()
      press()
      await waitFor(() => expect(marked()).toBe('have the hall'))
      shown.rerender(at(thread('b')))
      expect(marked()).toBeUndefined()
      expect(isOpen('b1')).toBe(false)
      expect(screen.queryByText(/^Shown in/)).toBeNull()
    } finally {
      rects.mockRestore()
      vi.unstubAllGlobals()
    }
  })
})

describe('a sender’s picture (#34)', () => {
  const message = (id: string, picture?: string) => ({ id, from: 'bank', to: ['me'], at: `2026-12-0${id}T00:00:00Z`, body: 'Hi', ...(picture ? { picture } : {}) })
  const show = (...messages: ReturnType<typeof message>[]) =>
    render(<DeskShell desk={createDesk()}><Reader thread={{ id: 't', subject: 'Statement', mailbox: 'inbox', unread: false, flagged: false, messages }} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
  /** The picture on the card a name opens, in the message's head or under the subject. */
  const onCard = async (within: string) => {
    act(() => document.querySelector<HTMLButtonElement>(`${within} .sender-name`)!.click())
    await waitFor(() => expect(document.querySelector('.sender-card .avatar')).not.toBeNull())
    return document.querySelector('.sender-card .avatar img')?.getAttribute('src')
  }

  it('is on their card too, from the message’s head and from under the subject', async () => {
    show(message('1', '/api/pictures/a'))
    expect(await onCard('.message-from')).toBe('/api/pictures/a')
    cleanup()
    show(message('1', '/api/pictures/a'))
    expect(await onCard('.reader-people')).toBe('/api/pictures/a')
  })

  it('is not on the card of a message without one, nor under the subject once the newest from there has none', async () => {
    show(message('1', '/api/pictures/a'), message('2'))
    expect(await onCard('.message-from')).toBeUndefined()
    cleanup()
    show(message('1', '/api/pictures/a'), message('2'))
    expect(await onCard('.reader-people')).toBeUndefined()
  })

  it('is not on the card of an older message without one, though a newer one from there has it', async () => {
    show(message('1'), message('2', '/api/pictures/a'))
    act(() => document.querySelector<HTMLElement>('[data-message="1"] .message-toggle')!.click())
    expect(await onCard('[data-message="1"]')).toBeUndefined()
  })
})

describe('a meeting invitation (#227)', () => {
  it('shows its banner over the message, and a press of Accept puts one answer in the Outbox, nothing more', async () => {
    const { THREADS } = await import('./data')
    const { outbox, reopen } = await import('./outbox')
    const thread = THREADS.find(t => t.id === 't-agm-invite')!
    render(<DeskShell desk={createDesk()}><Reader thread={thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
    const banner = screen.getByRole('region', { name: 'Ridgeline AGM' })
    expect(banner.textContent).toContain('Organised by Kai Nakamura')
    const accept = screen.getByRole('button', { name: 'Accept' })
    accept.click()
    accept.click()
    const mine = outbox.items.filter(i => i.message.invite?.message === 'm-agm-invite')
    expect(mine).toHaveLength(1)
    expect(mine[0]!.message.invite).toEqual({ message: 'm-agm-invite', answer: 'accepted' })
    expect(await screen.findByText('Sending your answer: Accepted')).not.toBeNull()
    expect(screen.getByRole('button', { name: 'Decline' }).hasAttribute('disabled')).toBe(true)
    // Undo: out of the Outbox, and the answers are offered again.
    reopen(mine[0]!.message.sendId)
    expect(outbox.items.some(i => i.message.invite)).toBe(false)
  })
})

describe('a draft in the reader stored under another id, as one flagged on a Microsoft account is (#372)', () => {
  afterEach(() => {
    vi.unstubAllEnvs()
    vi.unstubAllGlobals()
    vi.resetModules()
  })

  it('stays open, or closed, with its text asked for again', async () => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    let id = 'd~1'
    vi.stubGlobal('fetch', vi.fn(async (url: string) =>
      url.endsWith('/bodies') ? Response.json({ messages: [{ id, text: `All of ${id}`, html: null, remoteImages: false, fetched: true }] }) : new Response(null, { status: 503 })))
    vi.resetModules()
    const [{ Reader }, { mergeThreads, threadById, useThreads }, { DeskShell }, { createDesk }] = await Promise.all([import('./reader'), import('./store'), import('@liberation-data/desk/react'), import('@liberation-data/desk')])
    const come = () => mergeThreads([{
      id: 't', subject: 'Plans', mailbox: 'drafts', unread: false, flagged: false,
      messages: [{ id, from: 'me', to: ['tess'], at: '2026-12-01T00:00:00Z', body: 'First words', loaded: false, draft: true }],
    }])
    const Shown = () => {
      useThreads()
      return <Reader thread={threadById('t')} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} />
    }
    come()
    const { container } = render(<DeskShell desk={createDesk()}><Shown /></DeskShell>)
    await waitFor(() => expect(container.textContent).toContain('All of d~1'))
    id = 'd~2'
    act(come)
    await waitFor(() => expect(container.textContent).toContain('All of d~2'))
    act(() => container.querySelector<HTMLElement>('.message-toggle')!.click())
    id = 'd~3'
    act(come)
    await waitFor(() => expect(threadById('t')!.messages[0]!.loaded).toBe(true))
    expect(container.querySelector('.message-toggle')!.getAttribute('aria-expanded')).toBe('false')
  })

  const draft = (id: string, messageId?: string) => ({ id, from: 'me', to: ['tess'], at: '2026-12-01T00:00:00Z', body: id, draft: true as const, ...(messageId ? { messageId } : {}) })
  it.each([
    ['both changed at once', [draft('a~1'), draft('b~1')], [draft('a~2'), draft('b~2')], ['b~2']],
    ['the other discarded meanwhile', [draft('a~1', '<a>'), draft('b~1', '<b>')], [draft('b~2', '<b>')], ['b~2']],
    ['it discarded, the other changed', [draft('a~1', '<a>'), draft('b~1', '<b>')], [draft('a~2', '<a>')], []],
    ['it sent', [draft('a~1'), draft('b~1')], [draft('a~1'), { ...draft('b'), draft: undefined }], []],
  ])('of two in a conversation, the one open stays so: %s', (_, first, then, open) => {
    const desk = createDesk()
    const of = (messages: readonly object[]) => (
      <StrictMode>
        <DeskShell desk={desk}>
          <Reader thread={{ id: 't', subject: 'Plans', mailbox: 'drafts', unread: false, flagged: false, messages } as Thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} />
        </DeskShell>
      </StrictMode>
    )
    const { container, rerender } = render(of(first))
    const shown = () => [...container.querySelectorAll<HTMLElement>('.message[data-open]')].map(e => e.dataset.message)
    expect(shown()).toEqual(['b~1'])
    rerender(of(then))
    rerender(of(then))
    expect(shown()).toEqual(open)
  })
})
