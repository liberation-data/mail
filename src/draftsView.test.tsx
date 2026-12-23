import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { ToastProvider } from '@liberation-data/desk/react'
import { createDrafts, memoryBackend } from './drafts'
import type { Draft } from './drafts'
import { deleteDraft, DRAFTS_EMPTY, SavedDrafts } from './draftsView'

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

describe('Drafts: those written here', () => {
  it('lists the drafts not open, each with who it goes to, its subject and its words, and a way to delete it', async () => {
    const { text, html } = await place([
      draft({ id: 'a-0000000000000001', to: 'Tess Calder <tess@example.org>', subject: 'Saturday', html: '<p>See you at 10:15</p>' }),
      draft({ id: 'b-0000000000000001', open: true, subject: 'Still in its window' }),
      draft({ id: 'c-0000000000000001' }),
    ])
    expect(text).toContain('Written here')
    expect(text).toContain('Tess Calder <tess@example.org>')
    expect(text).toContain('Saturday — See you at 10:15')
    expect(text).not.toContain('Still in its window')
    // A draft with nothing in a field says so, rather than a blank.
    expect(text).toContain('No recipients')
    expect(text).toContain('No subject')
    expect(html.match(/aria-label="Delete draft"/g)).toHaveLength(2)
  })

  it('a draft to Cc alone shows who it goes to there, not No recipients (#248)', async () => {
    const { text } = await place([draft({ id: 'a-0000000000000001', cc: 'Sam Reed <sam@example.org>', subject: 'Hi' })])
    expect(text).toContain('Sam Reed <sam@example.org>')
    expect(text).not.toContain('No recipients')
  })

  it('says why one is on this computer only, and describes its button by it (#157)', async () => {
    const { text, html } = await place([
      draft({ id: 'a-0000000000000001', subject: 'Plans', keptHere: 'Kept on this computer only: too large for Gmail’s Drafts' }),
      draft({ id: 'b-0000000000000001', subject: 'Lunch' }),
    ])
    expect(text.match(/Kept on this computer only: too large for Gmail’s Drafts/g)).toHaveLength(1)
    const described = [...html.matchAll(/aria-label="Open draft" aria-describedby="([^"]+)"/g)].map(m => m[1]!.split(' '))
    expect(described.map(d => d.length).sort()).toEqual([2, 3])
    for (const id of described.flat()) expect(html).toContain(`id="${id}"`)
  })

  it('says one may have been sent from another device, and describes its button by it (#179)', async () => {
    const { text, html } = await place([draft({ id: 'a-0000000000000001', subject: 'Plans', maybeSent: true }), draft({ id: 'b-0000000000000001', subject: 'Lunch', maybeSent: false })])
    expect(text.match(/May have been sent from another device/g)).toHaveLength(1)
    const described = [...html.matchAll(/aria-label="Open draft" aria-describedby="([^"]+)"/g)].map(m => m[1]!.split(' '))
    expect(described.map(d => d.length).sort()).toEqual([2, 3])
    for (const id of described.flat()) expect(html).toContain(`id="${id}"`)
  })

  it('names a row’s button in the app’s words, never the draft’s, which describe it instead (HIG §6)', async () => {
    const { html } = await place([draft({ id: 'a-0000000000000001', to: 'Tess Calder <tess@example.org>', subject: 'Saturday' })])
    const open = html.match(/<button[^>]*class="draft-open"[^>]*>/)![0]
    expect(open).toContain('aria-label="Open draft"')
    const ids = open.match(/aria-describedby="([^"]+)"/)![1]!.split(' ')
    expect(ids).toHaveLength(2)
    for (const id of ids) expect(html).toContain(`id="${id}"`)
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

describe('Delete draft, with Undo', () => {
  it('deletes it, and Undo keeps it again in Drafts, above the revision the deletion named', async () => {
    const mem = memoryBackend()
    const drafts = createDrafts({ backend: mem })
    drafts.change('d-0000000000000001', () => draft({ subject: 'Saturday', open: true }))
    await drafts.flush('d-0000000000000001')
    let undo: (() => void) | undefined
    let said = ''
    const toast = { show: (t: { message: string; action?: { onSelect: () => void } }) => void ((said = t.message), (undo = t.action?.onSelect)), dismiss: () => {} } as unknown as Parameters<typeof deleteDraft>[1]
    deleteDraft(drafts.get('d-0000000000000001')!, toast, drafts)
    expect(said).toBe('Draft deleted.')
    await Promise.resolve()
    expect(drafts.items).toEqual([])
    undo!()
    await drafts.flush('d-0000000000000001')
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 2, subject: 'Saturday', open: false })
    expect(drafts.get('d-0000000000000001')).toMatchObject({ rev: 2, open: false })
  })

  it('says so when Undo can’t keep it again (sent meanwhile, on another device), but not for one deleted again', async () => {
    for (const again of [false, true]) {
      const mem = memoryBackend()
      let refuse = false
      const drafts = createDrafts({ backend: { ...mem, save: async d => (refuse ? null : mem.save(d)) } })
      drafts.change('d-0000000000000001', () => draft({ subject: 'Saturday' }))
      await drafts.flush('d-0000000000000001')
      refuse = true
      const said: string[] = []
      let undo: (() => void) | undefined
      const toast = { show: (t: { message: string; action?: { onSelect: () => void } }) => void (said.push(t.message), (undo = t.action?.onSelect)), dismiss: () => {} } as unknown as Parameters<typeof deleteDraft>[1]
      deleteDraft(drafts.get('d-0000000000000001')!, toast, drafts)
      undo!()
      if (again) deleteDraft(drafts.get('d-0000000000000001')!, toast, drafts)
      await new Promise(done => setTimeout(done))
      expect(drafts.items).toEqual([])
      expect(said.slice(1)).toEqual([again ? 'Draft deleted.' : 'This draft can’t be brought back. It was already sent, or its account isn’t signed in.'])
    }
  })

  it('says the verb pressed: Compose’s Discard says discarded', () => {
    const drafts = createDrafts({ backend: memoryBackend() })
    let said = ''
    const toast = { show: (t: { message: string }) => void (said = t.message) } as unknown as Parameters<typeof deleteDraft>[1]
    deleteDraft(draft({ subject: 'Saturday' }), toast, drafts, 'Draft discarded.')
    expect(said).toBe('Draft discarded.')
  })
})
