// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ComponentType } from 'react'
import { App, desk } from './app'

/* A part of a message that throws as it is drawn costs itself, not the window (#582). */

const failing = vi.hoisted(() => new Set<'invite' | 'body' | 'head' | 'row'>())
/** [kept], throwing while [part] is failing. */
const orThrow = vi.hoisted(() => <P extends object>(part: 'invite' | 'body' | 'head' | 'row', Kept: ComponentType<P>) => (p: P) => {
  if (failing.has(part)) throw new RangeError('made up')
  return <Kept {...p} />
})
vi.mock('./inviteBanner', async real => {
  const kept = await real<typeof import('./inviteBanner')>()
  return { ...kept, MessageInvite: orThrow('invite', kept.MessageInvite) }
})
vi.mock('./plainView', async real => {
  const kept = await real<typeof import('./plainView')>()
  return { ...kept, PlainBody: orThrow('body', kept.PlainBody) }
})
vi.mock('./senderCard', async real => {
  const kept = await real<typeof import('./senderCard')>()
  return { ...kept, SenderName: orThrow('head', kept.SenderName) }
})

vi.mock('./swipe', async real => {
  const kept = await real<typeof import('./swipe')>()
  return { ...kept, SwipeRow: orThrow('row', kept.SwipeRow) }
})

const row = (name: RegExp) => screen.getAllByRole('option').find(r => name.test(r.textContent ?? ''))!
const reader = () => document.querySelector<HTMLElement>('.reader')!
const words = () => screen.queryAllByRole('alert').map(a => a.querySelector('span')!.textContent)

describe('a part of a message that can’t be drawn', () => {
  beforeEach(async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    render(<App />)
    act(() => desk.focus('mail'))
    await waitFor(() => expect(row(/Q1 roadmap/)).toBeTruthy())
  })
  afterEach(() => {
    failing.clear()
    cleanup()
    vi.restoreAllMocks()
  })

  it('its invitation: the message is still there, and Try again draws it once it can be', () => {
    failing.add('invite')
    fireEvent.click(row(/Q1 roadmap/))
    expect(words()).toEqual(['Mail can’t show the invitation in this message.'])
    expect(within(reader()).getByText(/has accepted this invitation/)).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }))
    expect(words()).toHaveLength(1)
    failing.clear()
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }))
    expect(words()).toEqual([])
    expect(within(reader()).getByText('Answer to your invitation')).toBeTruthy()
  })

  it('its text: who it is from, its banner and Reply are still there', () => {
    failing.add('body')
    fireEvent.click(row(/Q1 roadmap/))
    expect(words()).toEqual(['Mail can’t show this message.'])
    expect(within(reader()).getByText('Answer to your invitation')).toBeTruthy()
    expect(within(reader()).getByRole('button', { name: 'Reply' })).toBeTruthy()
  })

  it('its row in the list: the others are there, and it is chosen and opened as they are', async () => {
    const rows = screen.getAllByRole('option').length
    cleanup()
    failing.add('row')
    render(<App />)
    await waitFor(() => expect(screen.getAllByRole('option')).toHaveLength(rows))
    const second = screen.getAllByRole('option')[1]!
    expect(second.textContent).toBe('Mail can’t show this message.')
    fireEvent.click(second)
    expect(screen.getAllByRole('option')[1]!.getAttribute('aria-selected')).toBe('true')
    expect(reader()).toBeTruthy()
  })

  it('all of it: the list goes on working, and another conversation is shown', () => {
    failing.add('head')
    fireEvent.click(row(/Q1 roadmap/))
    expect(words()).toEqual(['Mail can’t show this conversation.'])
    failing.clear()
    fireEvent.click(row(/Your bike is ready|Photos from the falls/))
    expect(words()).toEqual([])
    expect(reader()).toBeTruthy()
  })
})
