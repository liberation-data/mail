// @vitest-environment happy-dom
import { cleanup, render, screen } from '@testing-library/react'
import { createDesk } from '@liberation-data/desk'
import { DeskShell } from '@liberation-data/desk/react'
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
      messages: [{ id: 'm', from: 'ada', to: ['me'], at: '2026-12-01T00:00:00Z', body: 'When', html: '<p>When</p>', images: [], attachments: [] }],
    }
    const shown = render(<DeskShell desk={createDesk()}><Reader thread={thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
    const scheme = document.querySelector<HTMLIFrameElement>('iframe.mail-html')?.style.colorScheme
    shown.unmount()
    expect(scheme).toBe('light')
  })
})
