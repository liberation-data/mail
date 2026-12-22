// @vitest-environment happy-dom
import { cleanup, fireEvent, render } from '@testing-library/react'
import { createDesk } from '@liberation-data/desk'
import { DeskShell } from '@liberation-data/desk/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { addPeople } from './data'
import type { Thread } from './data'
import { MessageList } from './list'
import { Reader } from './reader'
import { toThreads } from './source'
import type { ThreadJson } from './source'

/* What real mail calls those it went to, in the reader and the list (#104). */

vi.mock('./mailHtml', async real => ({ ...(await real<typeof import('./mailHtml')>()), whenParsed: () => () => {} }))

const you = { email: 'ines@example.net', name: 'Ines Duarte' }
const kim = { email: 'Kim@example.org', name: 'Kim Park' }
const page = (m: object, mailbox = 'sent'): Thread => {
  const message = { id: 'm1', from: you, to: [], cc: [], at: '2026-12-15T09:00:00Z', snippet: 'Hi', subject: 'Plans', hasAttachments: false, attachments: [], ...m }
  const thread = { id: 't1', subject: 'Plans', mailbox, quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, latest: message, messages: [message] } as unknown as ThreadJson
  const { threads, people } = toThreads([{ me: you.email, threads: [thread], next: null }])
  addPeople(people)
  return threads[0]!
}
const to = (t: Thread) => {
  const { container } = render(<DeskShell desk={createDesk()}><Reader thread={t} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
  if (!container.querySelector('.message-to')) fireEvent.click(container.querySelector('.message-toggle')!)
  return container.querySelector('.message-to')!.textContent
}
const row = (t: Thread) => {
  const none = { label: '', icon: null, tone: 'flag' as const, removes: false, run: () => {} }
  render(<MessageList threads={[t]} selected={null} onSelect={() => {}} actions={() => ({ leading: none, trailing: none })} label="Sent" onDelete={() => {}} onOpen={() => {}} empty={null} />)
  return document.querySelector('.row-from')!.textContent
}

afterEach(cleanup)

describe('those a message went to', () => {
  it('are called what it calls them, and by the name last seen for them when it gives none; you are Me', () => {
    const t = page({ to: [{ ...kim, given: 'Kimmy' }, { ...you, given: 'Ines at work' }], cc: [{ email: 'lee@example.org', name: 'Lee Moss' }] })
    expect(to(t)).toBe('To: Kimmy, Me · Cc: Lee Moss')
    expect(row(t)).toBe('To Kimmy')
    cleanup()
    expect(row(page({ to: [kim] }))).toBe('To Kim Park')
    cleanup()
    // Your own message in the Trash is listed by who it went to.
    expect(row(page({ to: [{ ...kim, given: 'Kimmy' }] }, 'trash'))).toBe('Kimmy')
  })

  it('are undisclosed when it names nobody (Bcc only), not you', () => {
    const t = page({})
    expect(to(t)).toBe('Undisclosed recipients')
    expect(row(t)).toBe('To undisclosed recipients')
    cleanup()
    expect(to(page({ from: kim }, 'inbox'))).toBe('Undisclosed recipients')
    cleanup()
    const cc = page({ cc: [kim] })
    expect(to(cc)).toBe('Cc: Kim Park')
    expect(row(cc)).toBe('To Kim Park')
  })

  it('are none yet for a draft to no one', () => {
    const t = page({ draft: true }, 'drafts')
    expect(to(t)).toBe('No recipients')
    expect(row(t)).toBe('No recipients')
  })
})
