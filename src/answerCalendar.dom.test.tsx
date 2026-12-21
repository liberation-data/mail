// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { act, cleanup, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/*
 * An answer, yes or maybe, gone (#289), on real mail's path against a made-up service: the app's toasts hand its event
 * to the calendar app once, however its effects run (StrictMode), and say so only when it couldn't go.
 */

const CALENDAR = 'imap:ada@example.org:i:0123456789abcdef0123456789abcdef'

describe('an answer gone, its event to the calendar app', () => {
  const native = globalThis as { mailNative?: unknown }
  let asked: string[]
  let refused: string | null
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    asked = []
    refused = null
    native.mailNative = { addToCalendar: async (e: string) => (asked.push(e), refused ? { ok: false, error: refused } : { ok: true }) }
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      if (input === '/api/send') {
        const { invite } = JSON.parse(init!.body as string) as { invite: { answer: string } }
        return Response.json({ id: 'sent1', ...(invite.answer === 'declined' ? {} : { calendar: CALENDAR }) })
      }
      return Response.json({}, { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    delete native.mailNative
  })

  const answering = async (answer: 'accepted' | 'declined', sendId: string) => {
    vi.resetModules()
    const { ToastProvider } = await import('@liberation-data/desk/react')
    const { OutboxToasts } = await import('./outboxView')
    const { outbox, UNDO_SECONDS } = await import('./outbox')
    render(<StrictMode><ToastProvider><OutboxToasts /></ToastProvider></StrictMode>)
    act(() => outbox.add({ message: { to: 'tess@example.org', subject: 'Accepted: Planning', text: '', html: '', sendId, invite: { message: 'imap:ada@example.org:m:1', answer } }, route: '', toShown: 'Tess', event: CALENDAR }))
    await act(async () => void (await vi.advanceTimersByTimeAsync(UNDO_SECONDS * 1000)))
    await act(async () => void (await vi.advanceTimersByTimeAsync(0)))
  }

  it('a yes hands it over once, and nothing is said when it went', async () => {
    await answering('accepted', 'send-0000000000000001')
    expect(asked).toEqual([CALENDAR])
    expect(screen.queryByText(/Your answer was sent\./)).toBeNull()
  })

  it('one that couldn’t go says why, after saying the answer went', async () => {
    refused = 'No calendar app on this computer opens events.'
    await answering('accepted', 'send-0000000000000002')
    expect(asked).toEqual([CALENDAR])
    expect(screen.getByText('Your answer was sent. No calendar app on this computer opens events.')).toBeTruthy()
  })

  it('a no hands nothing over', async () => {
    await answering('declined', 'send-0000000000000003')
    expect(asked).toEqual([])
  })
})
