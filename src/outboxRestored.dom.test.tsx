// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { StrictMode } from 'react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { ToastProvider } from '@liberation-data/desk/react'

/* What is said of a message kept from before Mail stopped (#512): until it is read, with Send again. */

const kept = (sendId: string, more: object, account: string | null = 'alex@example.com') =>
  localStorage.setItem(`mail.outbox:${sendId}`, JSON.stringify({ message: { to: 'kai@example.org', subject: 'Planning', text: '', html: '', sendId, event: { summary: 'Planning' }, ...(account ? { account } : {}) }, route: 'invite', toShown: 'Kai Lund', tries: 0, ...more }))

beforeEach(() => {
  vi.resetModules()
  vi.stubEnv('VITE_MAIL_SOURCE', 'service')
  vi.stubGlobal('fetch', vi.fn(() => new Promise(() => {})))
})
afterEach(() => {
  cleanup()
  localStorage.clear()
  vi.useRealTimers()
  vi.unstubAllEnvs()
  vi.unstubAllGlobals()
})

it('stays until it is read, and Send again there sends it', async () => {
  vi.useFakeTimers()
  kept('kept-000000000001', {})
  const { OutboxToasts } = await import('./outboxView')
  const { outbox } = await import('./outbox')
  render(<StrictMode><ToastProvider><OutboxToasts /></ToastProvider></StrictMode>)
  const words = 'Not sent to Kai Lund. Mail stopped before it went. Send again to send it.'
  expect(screen.getAllByText(words)).toHaveLength(1)
  await vi.advanceTimersByTimeAsync(3_600_000)
  expect(screen.getByText(words)).toBeTruthy()
  expect(outbox.items[0]!.state.k).toBe('failed')
  fireEvent.click(screen.getByRole('button', { name: 'Send again' }))
  await vi.advanceTimersByTimeAsync(1_000)
  expect(outbox.items[0]!.state.k).toBe('sending')
  expect(screen.queryByText(words)).toBeNull()
})

it('a new invitation naming no account offers Edit, not Send again, as it would go from whichever account is first', async () => {
  vi.useFakeTimers()
  kept('kept-000000000002', {}, null)
  const { OutboxToasts, OutboxList } = await import('./outboxView')
  const { outbox } = await import('./outbox')
  render(<StrictMode><ToastProvider><OutboxToasts /><OutboxList /></ToastProvider></StrictMode>)
  expect(screen.getByText('Not sent to Kai Lund. Mail can’t tell which account it goes from. Choose Edit to send it from there.')).toBeTruthy()
  expect(screen.queryByRole('button', { name: 'Send again' })).toBeNull()
  expect(screen.getAllByRole('button', { name: 'Edit' }).length).toBeGreaterThan(0)
  await vi.advanceTimersByTimeAsync(3_600_000)
  expect(outbox.items[0]!.state.k).toBe('failed')
})
