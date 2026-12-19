// @vitest-environment happy-dom
import { cleanup, render } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { MessageList } from './list'
import type { Thread } from './data'
import { DAY_CHECK } from './ui'

/* Dates in a window left open: real mail goes by the clock, so they change with the day though nothing else is drawn. */

const thread = (id: string, at: Date): Thread => ({
  id, subject: 'Hi', mailbox: 'inbox', unread: false, flagged: false,
  messages: [{ id: `${id}:1`, from: 'tess', to: ['me'], at: at.toISOString(), body: 'Hello' }],
})
const actions = vi.fn(() => ({ leading: { label: 'Flag', run: () => {} }, trailing: { label: 'Trash', run: () => {} } }) as never)
const list = () =>
  render(
    <MessageList
      threads={[thread('a', new Date(2026, 11, 19, 19, 12)), thread('b', new Date(2026, 11, 18, 9, 0))]}
      selected={null} onSelect={() => {}} actions={actions} label="Inbox" onDelete={() => {}} empty={null}
    />,
  )
const dates = () => [...document.querySelectorAll('.row-when')].map(e => e.textContent)

beforeEach(() => {
  vi.stubEnv('VITE_MAIL_SOURCE', 'service')
  vi.useFakeTimers()
  vi.setSystemTime(new Date(2026, 11, 19, 23, 50))
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllEnvs()
})

it('a list left open overnight has its dates drawn again at midnight, its rows not, with one timer, gone with the list', async () => {
  const { unmount } = list()
  expect(dates()).toEqual([expect.stringMatching(/^7:12\s?pm$/i), 'Yesterday'])
  expect(vi.getTimerCount()).toBe(1)
  const drawn = actions.mock.calls.length
  await vi.advanceTimersByTimeAsync(10 * 60_000)
  expect(dates()).toEqual(['Yesterday', 'Friday'])
  await vi.advanceTimersByTimeAsync(24 * 3_600_000)
  expect(dates()).toEqual(['Saturday', 'Friday'])
  expect(actions.mock.calls.length).toBe(drawn)
  unmount()
  expect(vi.getTimerCount()).toBe(0)
})

it('after a sleep, or the clock set, they are right again within a minute: the timer stood still meanwhile', async () => {
  list()
  vi.setSystemTime(new Date(2026, 11, 20, 8, 0))
  await vi.advanceTimersByTimeAsync(DAY_CHECK)
  expect(dates()).toEqual(['Yesterday', 'Friday'])
})
