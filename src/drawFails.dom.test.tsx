// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ComponentType } from 'react'
import { App, desk } from './app'
import { THREADS } from './data'
import { MessageList } from './list'
import { allThreads, replaceThreads, setFlagged } from './store'

/* A part of a message that throws as it is drawn costs itself, not the window (#582). */

const failing = vi.hoisted(() => new Set<'invite' | 'body' | 'files' | 'head' | 'row' | 'summary'>())
/** [kept], throwing while [part] is failing. */
const orThrow = vi.hoisted(() => <P extends object>(part: 'invite' | 'body' | 'files' | 'head' | 'row' | 'summary', Kept: ComponentType<P>) => (p: P) => {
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
vi.mock('./conversationSummary', async real => {
  const kept = await real<typeof import('./conversationSummary')>()
  return { ...kept, ConversationSummary: orThrow('summary', kept.ConversationSummary) }
})
vi.mock('./senderCard', async real => {
  const kept = await real<typeof import('./senderCard')>()
  return { ...kept, SenderName: orThrow('head', kept.SenderName) }
})
vi.mock('./ui', async real => {
  const kept = await real<typeof import('./ui')>()
  return { ...kept, FileThumb: orThrow('files', kept.FileThumb) }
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

  it('its files: its text is still there', () => {
    failing.add('files')
    fireEvent.click(row(/Photos from the falls/))
    expect(words()).toEqual(['Mail can’t show the files in this message.'])
    expect(within(reader()).getByText(/The walk to the falls was worth every step/)).toBeTruthy()
  })

  it('its summary: its messages are still there, and a change to another conversation doesn’t try it again', () => {
    failing.add('summary')
    fireEvent.click(row(/Q1 roadmap/))
    expect(words()).toEqual(['Mail can’t show this conversation’s summary.'])
    expect(within(reader()).getByText('Answer to your invitation')).toBeTruthy()
    const again = screen.getByRole('button', { name: 'Try again' })
    const other = allThreads().find(t => /Your bike is ready/.test(t.subject))!
    act(() => void setFlagged([other.id], !other.flagged))
    expect(screen.getByRole('button', { name: 'Try again' })).toBe(again)
    failing.clear()
    fireEvent.click(row(/Photos from the falls/))
    expect(words()).toEqual([])
  })

  it('Try again leaves the keyboard on the window, not on the page', () => {
    failing.add('invite')
    fireEvent.click(row(/Q1 roadmap/))
    const again = screen.getByRole('button', { name: 'Try again' })
    again.focus()
    fireEvent.click(again)
    expect((document.activeElement as HTMLElement).dataset.deskWindow).toBe('mail')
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

  it('all of it: a change to another conversation doesn’t try it again, nor take the keyboard off Try again', () => {
    failing.add('head')
    fireEvent.click(row(/Q1 roadmap/))
    const again = screen.getByRole('button', { name: 'Try again' })
    again.focus()
    const other = allThreads().find(t => /Your bike is ready/.test(t.subject))!
    act(() => void setFlagged([other.id], !other.flagged))
    expect(screen.getByRole('button', { name: 'Try again' })).toBe(again)
    expect(document.activeElement).toBe(again)
  })

  it('all of it, a conversation of two threads: flagged, it isn’t tried again; with a message fewer, it is', () => {
    const of = (id: string, at: string) => {
      const t = allThreads().find(t => /Your bike is ready/.test(t.subject))!
      return { ...t, id, subject: 'Two threads', conversation: 'two', messages: [{ ...t.messages[0]!, id: `${id}:1`, at, messageId: `<${id}@example.org>` }] }
    }
    const [one, other] = [of('one', '2026-12-14T02:00:00.000Z'), of('other', '2026-12-14T03:00:00.000Z')]
    try {
      act(() => replaceThreads([one, other]))
      failing.add('head')
      fireEvent.click(row(/Two threads/))
      const again = screen.getByRole('button', { name: 'Try again' })
      act(() => void setFlagged(['one'], !one.flagged))
      expect(screen.getByRole('button', { name: 'Try again' })).toBe(again)
      failing.clear()
      act(() => replaceThreads([one]))
      expect(words()).toEqual([])
    } finally {
      act(() => replaceThreads(THREADS))
    }
  })
})

describe('a row that can’t be drawn', () => {
  const Passage = ({ bad }: { readonly bad: boolean }) => {
    if (bad) throw new RangeError('made up')
    return <p>a passage</p>
  }
  const onOpen = vi.fn()
  const action = { label: 'Flag', icon: null, tone: 'flag' as const, removes: false, run: () => {} }
  const actions = () => ({ leading: action, trailing: action })
  const threads = THREADS.slice(0, 2)
  const list = (name: string, bad: boolean) => (
    <MessageList threads={threads} name={name} label="Search results" selected={null} onSelect={() => {}} onOpen={onOpen} onDelete={() => {}} actions={actions} empty={null} detail={() => <Passage bad={bad} />} />
  )
  beforeEach(() => void vi.spyOn(console, 'error').mockImplementation(() => {}))
  afterEach(() => {
    cleanup()
    vi.restoreAllMocks()
  })

  it('for a search’s passage: drawn in the next list, though its message is the same', () => {
    const { rerender } = render(list('garden', true))
    expect(screen.getAllByText('Mail can’t show this message.')).toHaveLength(2)
    rerender(list('market', false))
    expect(screen.queryAllByText('Mail can’t show this message.')).toHaveLength(0)
    expect(screen.getAllByText('a passage')).toHaveLength(2)
  })

  it('is opened by a double click, as a draft is', () => {
    render(list('garden', true))
    fireEvent.doubleClick(screen.getAllByRole('option')[1]!)
    expect(onOpen).toHaveBeenCalledWith(threads[1])
  })
})
