// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { THREADS } from './data'
import type { Thread } from './data'
import type { Invite } from './invites'
import { outbox } from './outbox'
import { reachesNothingBehind } from './sheetTesting'
import { allThreads, replaceThreads } from './store'

/*
 * A sheet over the mail: Ctrl+Backspace on its buttons trashed the message behind it (#770). Compose's sheets are pressed
 * the same where each is asked (compose, bccService and tooLargeDraft's tests), and the smart mailbox's in its own.
 * Settings, which the sign-in and Sign out questions are over, has no commands of its own; its rule sheet (Quiet) is pressed
 * in quietRules' tests.
 */

const state = (threads: readonly Thread[]) => threads.map(t => [t.id, t.mailbox, t.flagged, t.unread, t.quiet])
const DAY = 86_400_000
const invite = {
  method: 'request', summary: 'Planning', organised: 'e1', sequence: 0, start: '2099-12-22T08:00:00Z', end: '2099-12-22T09:00:00Z',
  planned: { summary: 'Planning', date: '2099-12-22', start: '08:00', end: '09:00', guests: 'Tess <tess@example.org>', repeat: { every: 'weekly' } },
  dates: [0, 7, 14].map(d => ({ day: new Date(Date.UTC(2099, 11, 22) + d * DAY).toISOString().slice(0, 10), date: `x${d}`, start: new Date(Date.UTC(2099, 11, 22, 8) + d * DAY).toISOString(), end: new Date(Date.UTC(2099, 11, 22, 9) + d * DAY).toISOString() })),
} as unknown as Invite

describe('a sheet over the mail', () => {
  afterEach(() => {
    cleanup()
    replaceThreads(THREADS)
  })

  it('an invitation’s Change… and Cancel event…: their keys leave the message shown alone, and the sheet open', async () => {
    const t = (id: string, more: object = {}): Thread => ({ id, subject: id, mailbox: 'inbox', unread: false, flagged: false, messages: [{ id: `${id}:1`, from: 'me', to: ['tess'], at: '2026-12-14T02:00:00.000Z', body: 'Hello.', ...more }] })
    replaceThreads([t('a', { invite }), t('b')])
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-a')!)
    for (const name of ['Change…', 'Cancel event…']) {
      fireEvent.click(await screen.findByRole('button', { name }))
      const sheet = await screen.findByRole('dialog', { name: /which dates/ })
      await reachesNothingBehind(sheet, () => [state(allThreads()), outbox.items.length, desk.getState().stack])
      fireEvent.keyDown(document.activeElement!, { key: 'Escape' })
      await waitFor(() => expect(sheet.isConnected).toBe(false))
    }
    // The same keys, with no sheet, do reach it: this test can see them.
    act(() => screen.getByRole('listbox').focus())
    fireEvent.keyDown(document.activeElement!, { key: 'Backspace', code: 'Backspace', ctrlKey: true })
    expect(allThreads().find(x => x.id === 'a')!.mailbox).toBe('trash')
  })
})

describe('with the service', () => {
  let app: typeof import('./app')
  let store: typeof import('./store')

  beforeEach(async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('fetch', async (input: string) => {
      if (String(input).startsWith('/api/models/install')) return Response.json({ state: 'offered', offer: { version: '0.5.0', downloadBytes: 1, diskBytes: 1, folder: '/home/ada/.local/share/fornax' }, phase: null, done: null, total: null, refusal: null, model: null })
      if (String(input).startsWith('/api/models')) return Response.json({ state: 'not-running', stuck: 'not-installed', version: null, checked: 0, roles: [] })
      return new Response('{}', { status: 503 })
    })
    vi.resetModules()
    app = await import('./app')
    store = await import('./store')
    store.replaceThreads([{ id: 'q', subject: 'q', mailbox: 'inbox', unread: false, flagged: false, messages: [{ id: 'q:1', from: 'news@shop.example', to: ['me'], at: '2026-12-14T02:00:00.000Z', body: 'Hello.' }] }])
    render(<app.App />)
    act(() => app.desk.focus('mail'))
  })
  afterEach(() => {
    cleanup()
    vi.useRealTimers()
    vi.unstubAllEnvs()
    vi.unstubAllGlobals()
    vi.resetModules()
  })

  it('the offer to install Fornax4j: its keys leave the message shown alone', async () => {
    const row = await waitFor(() => document.getElementById('row-q')!)
    fireEvent.click(row)
    const { OFFER_AFTER_MS } = await import('./fornaxOffer')
    await act(() => vi.advanceTimersByTimeAsync(OFFER_AFTER_MS + 20_000))
    const sheet = await screen.findByRole('dialog', { name: 'Install Fornax4j?' })
    await reachesNothingBehind(sheet, () => [state(store.allThreads()), app.desk.getState().stack])
  })
})
