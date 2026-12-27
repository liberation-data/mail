// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { canPerform, createDesk, perform } from '@liberation-data/desk'
import { DeskShell } from '@liberation-data/desk/react'
import { useLayoutEffect } from 'react'
import type { ComponentProps } from 'react'
import { afterAll, afterEach, beforeAll, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import { Commands } from './ui'
import { newMessageRoute } from './compose'
import { THREADS } from './data'
import type { Thread } from './data'
import type * as ReaderModule from './reader'
import { Reader } from './reader'
import { replaceThreads, setFlagged, threadById } from './store'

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
/** Each time the reader is drawn: whether the conversation it shows is flagged. */
const flags: (boolean | undefined)[] = []
/** Each time the reader is drawn: the conversation it shows, and its sender cards' buttons then. */
const cards: [string | undefined, ComponentProps<typeof ReaderModule.Reader>['actions']][] = []
vi.mock('./reader', async original => {
  const reader = await original<typeof ReaderModule>()
  return {
    ...reader,
    Reader: (props: ComponentProps<typeof ReaderModule.Reader>) => {
      useLayoutEffect(() => {
        commits.push([props.thread?.id, document.querySelector('[role=option][aria-selected=true]')?.id, shownFrames()])
        flags.push(props.thread?.flagged)
        cards.push([props.thread?.id, props.actions])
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

  it('draws a change to the conversation it shows at once, in one render, not a deferred one after', () => {
    replaceThreads(['t0', 't1'].map(thread))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t1')!)
    flags.length = 0
    act(() => void setFlagged(['t1'], true))
    // Only the choice of conversation waits for the list; the same one flagged is drawn flagged the first time, and once.
    expect(flags).toEqual([true])
  })

  it('keeps the conversation it showed, archived, until the next is drawn: never empty between', () => {
    replaceThreads(['t0', 't1', 't2'].map(thread))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t1')!)
    commits.length = 0
    act(() => void perform(desk, Commands.archive))
    // The list moves on to the next row first, the reader still on the one archived; then the reader on the next.
    expect(commits[0]?.slice(0, 2)).toEqual(['t1', 'row-t2'])
    expect(commits.map(([t]) => t)).not.toContain(undefined)
    expect(commits.at(-1)?.slice(0, 2)).toEqual(['t2', 'row-t2'])
  })

  it("writes a sender card's new message from the account of the mail the reader shows, as Reply answers it", () => {
    replaceThreads([{ ...thread('t0', 0), account: 'a@one.test' }, { ...thread('t1', 1), account: 'b@two.test' }])
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t0')!)
    cards.length = 0
    fireEvent.click(document.getElementById('row-t1')!)
    // Drawn on t0 still, with t1 chosen in the list: its card writes from t0's account, not the list's choice.
    const [shown, actions] = cards[0]!
    expect(shown).toBe('t0')
    act(() => actions?.onNewMessage('z@three.test'))
    expect(Object.values(desk.getState().routes ?? {})).toContain(newMessageRoute('a@one.test', 'z@three.test'))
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

describe('arrowing quickly down a mailbox', () => {
  /** The reader has drawn [id], the row chosen, however long that takes; and then what would come after it has had its time. */
  const caughtUp = async (id: string) => {
    await vi.waitFor(() => expect(commits.at(-1)?.slice(0, 2)).toEqual([id, `row-${id}`]), 10_000)
    await new Promise(r => setTimeout(r, 50))
  }
  /** Keys pressed faster than the reader draws, until it shows [then]: each drawn in the list at once, as the page does, not flushed whole as act does. */
  const fast = async (keys: string[], then: string) => {
    const list = screen.getByRole('listbox')
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
    try {
      // Each its own task, as a key is, so what React draws at once is drawn between them.
      for (const key of keys) {
        list.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
        await Promise.resolve()
      }
      await caughtUp(then)
    } finally {
      vi.unstubAllGlobals()
    }
  }

  it('Delete pressed before the reader catches up moves the row shown chosen to the Trash, and the reader goes on to the next', async () => {
    replaceThreads(['t0', 't1', 't2', 't3'].map(thread))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t0')!)
    commits.length = 0
    await fast(['ArrowDown', 'ArrowDown', 'Delete'], 't3')
    // The row shown chosen when Delete was pressed is the one moved; the reader never showed it, nor anything deleted after.
    expect(threadById('t2')?.mailbox).toBe('trash')
    expect(['t0', 't1', 't3'].map(id => threadById(id)?.mailbox)).toEqual(['inbox', 'inbox', 'inbox'])
    expect(commits.at(-1)?.slice(0, 2)).toEqual(['t3', 'row-t3'])
  })

  it('marks read only what the reader shows: rows passed over before it drew them stay unread', async () => {
    replaceThreads(['t0', 't1', 't2', 't3'].map((id, i) => ({ ...thread(id, i), unread: true })))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t0')!)
    commits.length = 0
    await fast(['ArrowDown', 'ArrowDown'], 't2')
    const drawn = new Set(commits.map(([t]) => t))
    expect(drawn.has('t1')).toBe(false)
    expect(threadById('t1')?.unread).toBe(true)
    await vi.waitFor(() => expect(threadById('t2')?.unread).toBe(false))
  })

  it('leaves unread a row marked unread before the reader drew it: the read waiting for the reader does not undo it', async () => {
    replaceThreads(['t0', 't1'].map(thread))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t0')!)
    commits.length = 0
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
    try {
      screen.getByRole('listbox').dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true, cancelable: true }))
      await Promise.resolve()
      // The list shows t1 chosen, the reader still t0: Mark as unread, from the Message menu, for the row chosen.
      expect(commits.at(-1)?.slice(0, 2)).toEqual(['t0', 'row-t1'])
      perform(desk, Commands.toggleRead)
      await caughtUp('t1')
    } finally {
      vi.unstubAllGlobals()
    }
    expect(commits.at(-1)?.slice(0, 2)).toEqual(['t1', 'row-t1'])
    expect(threadById('t1')?.unread).toBe(true)
  })

  it('Mark as read or unread on an unread row chosen before the reader drew it leaves it unread, as choosing read it', async () => {
    replaceThreads(['t0', 't1'].map((id, i) => ({ ...thread(id, i), unread: true })))
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(document.getElementById('row-t0')!)
    commits.length = 0
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
    try {
      screen.getByRole('listbox').dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true, cancelable: true }))
      await Promise.resolve()
      expect(commits.at(-1)?.slice(0, 2)).toEqual(['t0', 'row-t1'])
      // Arrowing onto a row and pressing Shift-Command-M at once keeps it unread: choosing it read it, and the toggle
      // undid that, before the reader followed the list (#520) as after.
      perform(desk, Commands.toggleRead)
      await caughtUp('t1')
    } finally {
      vi.unstubAllGlobals()
    }
    expect(commits.at(-1)?.slice(0, 2)).toEqual(['t1', 'row-t1'])
    expect(threadById('t1')?.unread).toBe(true)
  })
})
