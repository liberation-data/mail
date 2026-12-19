import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { ToastProvider } from '@liberation-data/desk/react'
import { createDrafts, memoryBackend } from './drafts'
import type { Draft } from './drafts'
import { DRAFTS_EMPTY, SavedDrafts } from './draftsView'

const draft = (over: Partial<Draft>): Draft => ({
  id: 'd-0000000000000001',
  rev: 1,
  account: 'me@example.com',
  kind: 'new',
  route: 'new',
  threadId: null,
  inReplyTo: null,
  to: '',
  cc: '',
  bcc: '',
  subject: '',
  html: '',
  attachments: [],
  sendId: null,
  open: false,
  modifiedAt: Date.parse('2026-12-18T09:30:00Z'),
  ...over,
})

async function place(list: Draft[], account: string | null = null) {
  const mem = memoryBackend()
  for (const d of list) mem.kept.set(d.id, d)
  const drafts = createDrafts({ backend: mem })
  await drafts.load()
  const html = renderToStaticMarkup(
    <ToastProvider>
      <SavedDrafts account={account} onOpen={() => {}} drafts={drafts} />
    </ToastProvider>,
  )
  return { html, text: html.replace(/<[^>]+>/g, ' ').replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/\s+/g, ' ').trim() }
}

describe('Drafts: those kept on this computer', () => {
  it('lists the drafts not open, each with who it goes to, its subject and its words, and a way to delete it', async () => {
    const { text, html } = await place([
      draft({ id: 'a-0000000000000001', to: 'Tess Calder <tess@example.org>', subject: 'Saturday', html: '<p>See you at 10:15</p>' }),
      draft({ id: 'b-0000000000000001', open: true, subject: 'Still in its window' }),
      draft({ id: 'c-0000000000000001' }),
    ])
    expect(text).toContain('On this computer')
    expect(text).toContain('Tess Calder <tess@example.org>')
    expect(text).toContain('Saturday — See you at 10:15')
    expect(text).not.toContain('Still in its window')
    // A draft with nothing in a field says so, rather than a blank.
    expect(text).toContain('No recipients')
    expect(text).toContain('No subject')
    expect(html.match(/aria-label="Delete draft"/g)).toHaveLength(2)
  })

  it('shows one account’s drafts in its own Drafts', async () => {
    const { text } = await place([draft({ id: 'a-0000000000000001', subject: 'Mine' }), draft({ id: 'b-0000000000000001', subject: 'Work', account: 'work@example.com' })], 'work@example.com')
    expect(text).toContain('Work')
    expect(text).not.toContain('Mine')
  })

  it('draws nothing with none, leaving the list below its empty state, which says what goes here', async () => {
    expect((await place([draft({ open: true })])).html).toBe('')
    expect(DRAFTS_EMPTY).toMatch(/kept here until you send it/)
  })
})
