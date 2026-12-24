// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { canPerform, createDesk } from '@liberation-data/desk'
import { DeskShell } from '@liberation-data/desk/react'
import { useLayoutEffect } from 'react'
import type { ComponentProps } from 'react'
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { Commands } from './ui'
import { THREADS } from './data'
import type { Thread } from './data'
import type * as ReaderModule from './reader'
import { Reader } from './reader'
import { replaceThreads } from './store'

/*
 * Issue #520: a click on a row is drawn in the list first, and the reader changes after, so the row shows chosen at once
 * though the message it opens takes a while to draw. The frame of the one it leaves is hidden once the click is drawn:
 * left on show until the next was drawn, a newsletter still loading its pictures held that up; hidden in the click's own
 * frame, it made that frame later.
 */

/** The reader's message frames on show. */
const shownFrames = () => [...document.querySelectorAll<HTMLElement>('.reader iframe')].filter(f => f.style.display !== 'none').length
/** Each time the reader is drawn on the page: the conversation it shows, the row the list shows chosen then, and its frames on show. */
const commits: [string | undefined, string | undefined, number][] = []
vi.mock('./reader', async original => {
  const reader = await original<typeof ReaderModule>()
  return {
    ...reader,
    Reader: (props: ComponentProps<typeof ReaderModule.Reader>) => {
      useLayoutEffect(() => {
        commits.push([props.thread?.id, document.querySelector('[role=option][aria-selected=true]')?.id, shownFrames()])
      })
      return <reader.Reader {...props} />
    },
  }
})

/** A conversation of one message, in HTML: a newsletter, say. */
const thread = (id: string, i: number): Thread => ({
  id, subject: `Subject ${id}`, mailbox: 'inbox', unread: false, flagged: false,
  messages: [{ id: `${id}:1`, from: 'tess', to: ['me'], at: new Date(Date.UTC(2026, 11, 14) - i * 60_000).toISOString(), body: `About ${id}.`, html: `<p>About ${id}.</p>` }],
})

afterEach(() => {
  cleanup()
  replaceThreads(THREADS)
})
// A frame's page left out: happy-dom's would be parsed and fitted (reader.tsx), which it can't do as Chromium does; what
// is drawn here is whether the frame is there.
const had = Object.getOwnPropertyDescriptor(HTMLIFrameElement.prototype, 'contentDocument')!
beforeAll(() => {
  Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', { configurable: true, get: () => null })
})
afterAll(() => {
  Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', had)
})

describe('choosing a row', () => {
  it('draws the row chosen before the reader shows its conversation', () => {
    replaceThreads(['t0', 't1', 't2'].map(thread))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t0')!)
    commits.length = 0
    fireEvent.click(document.getElementById('row-t1')!)
    // The list's change on the page with the reader still on t0; then the reader on t1, which opens its message in a
    // frame of its own, t0's gone.
    expect(commits[0]).toEqual(['t0', 'row-t1', 1])
    expect(commits.at(-1)?.slice(0, 2)).toEqual(['t1', 'row-t1'])
    expect(screen.getByRole('heading', { level: 1 }).textContent).toBe('Subject t1')
    expect(document.querySelectorAll('.reader iframe')).toHaveLength(1)
    expect(shownFrames()).toBe(1)
  })

  it('hides the frame of the conversation it leaves once the click is drawn, until the next is shown', () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame'] })
    try {
      const reader = (leaving: boolean) => (
        <DeskShell desk={createDesk()}><Reader thread={thread('t0', 0)} leaving={leaving} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>
      )
      const { rerender } = render(reader(false))
      expect(shownFrames()).toBe(1)
      rerender(reader(true))
      // Still on show in the frame that draws the click...
      act(() => void vi.advanceTimersToNextFrame())
      expect(shownFrames()).toBe(1)
      // ...and hidden after it, so its pictures lay it out no more.
      act(() => void vi.advanceTimersByTime(1))
      expect(shownFrames()).toBe(0)
      expect(document.querySelectorAll('.reader iframe')).toHaveLength(1)
      // Chosen again before the next was drawn: on show again.
      rerender(reader(false))
      expect(shownFrames()).toBe(1)
    } finally {
      vi.useRealTimers()
    }
  })
  it('fits the frame again when it comes back, as what came while it was hidden was not fitted', () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame'] })
    try {
      const reader = (leaving: boolean) => (
        <DeskShell desk={createDesk()}><Reader thread={thread('t0', 0)} leaving={leaving} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>
      )
      const { rerender } = render(reader(false))
      rerender(reader(true))
      act(() => void vi.advanceTimersToNextFrame())
      act(() => void vi.advanceTimersByTime(1))
      expect(shownFrames()).toBe(0)
      // Its pictures came while it was hidden: its page is 900 px tall now.
      const tall = { URL: 'about:blank', body: { scrollHeight: 900, getBoundingClientRect: () => ({ height: 900 }) }, documentElement: { getBoundingClientRect: () => ({ height: 900 }) } }
      Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', { configurable: true, get: () => tall })
      try {
        rerender(reader(false))
        expect(document.querySelector<HTMLElement>('.reader iframe')!.style.blockSize).toBe('900px')
      } finally {
        Object.defineProperty(HTMLIFrameElement.prototype, 'contentDocument', { configurable: true, get: () => null })
      }
    } finally {
      vi.useRealTimers()
    }
  })

  it('moves no message it still shows once another is chosen, and Reply answers the conversation it shows', () => {
    const two: Thread = { ...thread('t0', 0), messages: [thread('t0', 1).messages[0]!, { ...thread('t0', 0).messages[0]!, id: 't0:2' }] }
    const replied = vi.fn()
    const split = vi.fn()
    const d = createDesk()
    const reader = (leaving: boolean) => (
      <DeskShell desk={d}><Reader thread={two} leaving={leaving} onReply={replied} onSplit={split} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>
    )
    const { rerender } = render(reader(false))
    const from = document.querySelector('.reader')!
    expect(canPerform(d, Commands.splitOff, { from })).toBe(true)
    rerender(reader(true))
    // The list shows another chosen; the Message menu moves none of what the reader still shows...
    expect(canPerform(d, Commands.splitOff, { from })).toBe(false)
    // ...but Reply, a button beside it that looks as it always does, answers it, not the one the reader hasn't drawn.
    fireEvent.click(screen.getByRole('button', { name: 'Reply' }))
    expect(replied).toHaveBeenLastCalledWith('reply', two)
    rerender(reader(false))
    fireEvent.click(screen.getByRole('button', { name: 'Forward' }))
    expect(replied).toHaveBeenLastCalledWith('forward', two)
  })
})
