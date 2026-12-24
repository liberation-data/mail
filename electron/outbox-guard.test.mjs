import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { describe, expect, it, vi } from 'vitest'
import guard from './outbox-guard.cjs'
const { createOutboxGuard, keptUnsaid, outboxQuestion } = guard

describe('leaving with messages in the Outbox', () => {
  it('goes ahead when nothing waits, without asking', () => {
    const ask = vi.fn()
    expect(createOutboxGuard(ask).mayLeave({ how: 'quit' })).toBe(true)
    expect(ask).not.toHaveBeenCalled()
  })

  it('asks while something waits, with Cancel the default, and stays on Cancel', () => {
    const ask = vi.fn(() => 0)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(2)
    expect(g.mayLeave(leaving)).toBe(false)
    expect(ask).toHaveBeenCalledWith(outboxQuestion(2, 'quit'))
    const q = outboxQuestion(2, 'quit')
    expect(q.buttons[q.defaultId]).toBe('Cancel')
    expect(q.cancelId).toBe(q.defaultId)
  })

  it('promises no wait of seconds: a message may be held for the keyring, or have failed', () => {
    expect(outboxQuestion(1, 'quit').detail).toBe("If you quit Mail now, it won't be sent. Open the Outbox to see what it waits for.")
    expect(outboxQuestion(2, 'close').detail).toBe("If you close Mail now, they won't be sent. Open the Outbox to see what they wait for.")
  })

  it('leaves on Quit anyway, and asks only once on the way out', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(1)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(g.mayLeave({ ...leaving, how: 'close' })).toBe(true)
    expect(ask).toHaveBeenCalledTimes(1)
  })

  it('takes no answer given for one leaving for another', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    g.report(1)
    g.mayLeave({ how: 'quit' })
    g.mayLeave({ how: 'quit' })
    expect(ask).toHaveBeenCalledTimes(2)
  })

  it('asks about one sent while the question was open, and not of one that went (#539)', () => {
    let meanwhile = () => g.report(2)
    const ask = vi.fn(() => (meanwhile?.(), (meanwhile = null), 1))
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(1)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(ask.mock.calls).toEqual([[outboxQuestion(1, 'quit')], [outboxQuestion(2, 'quit')]])
    meanwhile = () => g.report(0)
    g.report(3)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(ask).toHaveBeenCalledTimes(3)
  })

  it('asks again once the Outbox has emptied and filled since', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'close' }
    g.report(1)
    g.mayLeave(leaving)
    g.report(0)
    g.report(1)
    g.mayLeave(leaving)
    expect(ask).toHaveBeenCalledTimes(2)
  })

  it('asks again about one sent after the person chose to leave the others, not as those go', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(2)
    g.mayLeave(leaving)
    g.report(1)
    g.mayLeave(leaving)
    expect(ask).toHaveBeenCalledTimes(1)
    g.report(2)
    g.mayLeave(leaving)
    expect(ask).toHaveBeenCalledTimes(2)
  })

  it('says while messages wait, so the page is not reloaded under them', () => {
    const g = createOutboxGuard(() => 0)
    expect(g.waiting()).toBe(false)
    g.report(1)
    expect(g.waiting()).toBe(true)
    g.report(0)
    expect(g.waiting()).toBe(false)
  })

  it("ignores a count that isn't a whole number", () => {
    const ask = vi.fn(() => 0)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    for (const bad of [-1, 1.5, '3', null, 1e9]) {
      g.report(bad)
      g.report(0, bad)
    }
    expect(g.mayLeave(leaving)).toBe(true)
  })

  it('asks about a draft too large to save, which nothing keeps, and both in one question (#454)', () => {
    const ask = vi.fn(() => 0)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(0, 1)
    expect(g.waiting()).toBe(true)
    expect(g.mayLeave(leaving)).toBe(false)
    expect(ask).toHaveBeenLastCalledWith(outboxQuestion(0, 'quit', 1))
    g.report(2, 1)
    expect(g.mayLeave({ ...leaving, how: 'close' })).toBe(false)
    expect(ask).toHaveBeenLastCalledWith(outboxQuestion(2, 'close', 1))
    g.report(0, 0)
    expect(g.waiting()).toBe(false)
    expect(g.mayLeave(leaving)).toBe(true)
  })

  it('asks again about a draft found too large as the drafts are saved, not about one agreed to', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(1, 0)
    expect(g.mayLeave(leaving)).toBe(true)
    g.report(1, 1)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(ask).toHaveBeenCalledTimes(2)
    // The message goes meanwhile: the draft was agreed to.
    g.report(0, 1)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(ask).toHaveBeenCalledTimes(2)
  })

  it('forgets drafts too large with their page', () => {
    for (const end of ['gone', 'reset']) {
      const ask = vi.fn(() => 0)
      const g = createOutboxGuard(ask)
      const leaving = { how: 'quit' }
      g.report(0, 1)
      g[end]()
      expect(g.mayLeave(leaving)).toBe(true)
      expect(g.lost).toBe(0)
      expect(ask).not.toHaveBeenCalled()
    }
  })

  it('says what is lost of drafts too large, one or several, alone or with messages', () => {
    expect(outboxQuestion(0, 'quit', 1)).toMatchObject({
      message: 'A draft is too large to save.',
      detail: "If you quit Mail now, what wasn't saved of it will be lost. Shorten it, or attach the long part as a file.",
      buttons: ['Cancel', 'Quit anyway'],
      defaultId: 0,
    })
    expect(outboxQuestion(0, 'close', 2)).toMatchObject({
      message: '2 drafts are too large to save.',
      detail: "If you close Mail now, what wasn't saved of them will be lost. Shorten them, or attach the long part as a file.",
    })
    expect(outboxQuestion(1, 'quit', 1)).toMatchObject({
      message: 'A message is still in the Outbox, and a draft is too large to save.',
      detail: "If you quit Mail now, the message won't be sent, and what wasn't saved of the draft will be lost. Open the Outbox to see what it waits for.",
    })
    expect(outboxQuestion(3, 'quit', 2).message).toBe('3 messages are still in the Outbox, and 2 drafts are too large to save.')
  })

  it('says close or quit, and one or several', () => {
    expect(outboxQuestion(1, 'close')).toMatchObject({ message: 'A message is still in the Outbox.', buttons: ['Cancel', 'Close anyway'] })
    expect(outboxQuestion(3, 'quit').message).toBe('3 messages are still in the Outbox.')
    expect(outboxQuestion(3, 'quit').detail).toContain("they won't be sent")
  })

  it('never asks once the page has died, and says how many messages waited there, across deaths, once', () => {
    const ask = vi.fn(() => 0)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(2)
    expect(g.gone()).toEqual({ kept: 2, notKept: 0 })
    expect(g.mayLeave(leaving)).toBe(true)
    expect(g.mayLeave({ ...leaving, how: 'close' })).toBe(true)
    expect(ask).not.toHaveBeenCalled()
    expect(g.waiting()).toBe(false)
    g.report(1)
    g.gone()
    expect(g.lost).toBe(3)
    expect(g.takeLost()).toBe(3)
    expect(g.takeLost()).toBe(0)
  })

  it('says it again when the page that was told dies too, which takes the notice with it', () => {
    const g = createOutboxGuard(() => 0)
    g.report(1)
    g.gone()
    expect(g.takeLost()).toBe(1)
    g.report(0)
    expect(g.gone()).toEqual({ kept: 0, notKept: 0 })
    expect(g.lost).toBe(1)
    expect(g.takeLost()).toBe(1)
    // Sent again since: what waits now is all that is said.
    g.report(1)
    g.gone()
    expect(g.lost).toBe(1)
    g.takeLost()
    g.report(1)
    g.report(0)
    g.gone()
    expect(g.lost).toBe(0)
  })

  it('never says it again for a message dealt with since: gone meanwhile, discarded, or its window closed', () => {
    const g = createOutboxGuard(() => 0)
    g.report(2)
    g.gone()
    g.takeLost()
    g.stillOpen(1)
    g.gone()
    expect(g.lost).toBe(1)
    g.takeLost()
    g.stillOpen(5)
    g.stillOpen('none')
    g.gone()
    expect(g.lost).toBe(1)
    g.takeLost()
    g.stillOpen(0)
    g.gone()
    expect(g.lost).toBe(0)
  })

  it('keeps what a dead page held for the next window (a Mac: closed while dead, opened again from the dock)', () => {
    const g = createOutboxGuard(() => 0)
    g.report(1)
    g.gone()
    g.reset()
    expect(g.waiting()).toBe(false)
    expect(g.takeLost()).toBe(1)
    // Told, then closed as any window: not said again.
    g.reset()
    g.gone()
    expect(g.lost).toBe(0)
  })

  it('asks again for what the page loaded again puts in its Outbox, whatever was answered before', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(1)
    g.mayLeave(leaving)
    g.gone()
    g.report(1)
    g.mayLeave(leaving)
    expect(ask).toHaveBeenCalledTimes(2)
  })
})

describe('quitting from outside, with messages in the Outbox (#494)', () => {
  const outside = (answer, ...report) => {
    const ask = vi.fn(() => answer)
    const g = createOutboxGuard(ask)
    const leaving = { how: 'quit' }
    g.report(...report)
    leaving.outside = true
    return { ask, g, leaving }
  }

  it('asks nothing while each is a draft, and tells how many it leaves', () => {
    const { ask, g, leaving } = outside(0, 2)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(g.mayLeave({ ...leaving, how: 'close' })).toBe(true)
    expect(ask).not.toHaveBeenCalled()
    expect(g.leftUnasked(leaving)).toEqual({ count: 2, toSay: 2 })
  })

  it('asks about a draft too large to save, and about a message kept nowhere', () => {
    for (const report of [[0, 1], [2, 1], [2, 0, 1]]) {
      const { ask, g, leaving } = outside(1, ...report)
      expect(g.mayLeave(leaving)).toBe(true)
      expect(ask).toHaveBeenCalledTimes(1)
      expect(g.leftUnasked(leaving)).toEqual({ count: 0, toSay: 0 })
    }
  })

  it('called off, the next quit is the person’s, and asks', () => {
    const { ask, g, leaving } = outside(0, 1, 1)
    expect(g.mayLeave(leaving)).toBe(false)
    g.report(1)
    const next = { how: 'quit', outside: false }
    expect(g.mayLeave(next)).toBe(false)
    expect(ask).toHaveBeenCalledTimes(2)
    expect(g.leftUnasked(next)).toEqual({ count: 0, toSay: 0 })
  })

  it('counts those of a page that died first, and those left before that no page has said yet', () => {
    const g = createOutboxGuard(() => 0)
    const leaving = { how: 'quit', outside: true }
    g.report(1)
    g.gone()
    expect(g.mayLeave(leaving)).toBe(true)
    expect(g.leftUnasked(leaving)).toEqual({ count: 1, toSay: 1 })
    // Not one kept nowhere: it went with the page.
    const mixed = createOutboxGuard(() => 0)
    mixed.report(2, 0, 1)
    expect(mixed.gone()).toEqual({ kept: 1, notKept: 1 })
    expect(mixed.leftUnasked(leaving)).toEqual({ count: 1, toSay: 1 })
    const again = createOutboxGuard(() => 0, { before: 2 })
    again.report(1)
    expect(again.leftUnasked(leaving)).toEqual({ count: 3, toSay: 3 })
  })

  it('counts one the page keeps itself once, before its page dies, after, and back in the next, and never says it is open again (#512)', () => {
    const g = createOutboxGuard(() => 0)
    const leaving = { how: 'quit', outside: true }
    g.report(2, 0, 0, 1)
    expect(g.mayLeave(leaving)).toBe(true)
    expect(g.leftUnasked(leaving)).toEqual({ count: 2, toSay: 1 })
    expect(g.gone()).toEqual({ kept: 2, notKept: 0 })
    expect(g.lost).toBe(2)
    expect(g.leftUnasked(leaving)).toEqual({ count: 2, toSay: 1 })
    g.report(1, 0, 0, 1)
    expect(g.leftUnasked(leaving)).toEqual({ count: 2, toSay: 1 })
    expect(g.takeLost()).toBe(1)
    expect(g.leftUnasked(leaving)).toEqual({ count: 1, toSay: 0 })
  })

  it('one back in the Outbox doesn’t take the word of those told and still open (#512)', () => {
    const g = createOutboxGuard(() => 0, { before: 1 })
    expect(g.takeLost()).toBe(1)
    g.report(1, 0, 0, 1)
    g.report(1, 1, 0, 1)
    g.gone()
    expect(g.takeLost()).toBe(1)
    // One sent from the page does.
    g.report(2, 0, 0, 1)
    g.report(1, 0, 0, 1)
    g.gone()
    expect(g.takeLost()).toBe(0)
  })

  it('leaves nothing to say after a quit that asked', () => {
    const g = createOutboxGuard(() => 1)
    const leaving = { how: 'quit' }
    g.report(2)
    g.mayLeave(leaving)
    expect(g.leftUnasked(leaving)).toEqual({ count: 0, toSay: 0 })
  })

  it('says at the next start how many were left, once', () => {
    const g = createOutboxGuard(() => 0, { before: 2 })
    expect(g.takeLost()).toBe(2)
    expect(g.takeLost()).toBe(0)
  })

  it('keeps the number in a file between, and nothing once it is said', () => {
    const dir = mkdtempSync(join(tmpdir(), 'kept-'))
    try {
      const file = join(dir, 'kept-messages')
      const unsaid = keptUnsaid(file)
      expect(unsaid.get()).toBe(0)
      unsaid.set(3)
      expect(readFileSync(file, 'utf8')).toBe('3')
      expect(keptUnsaid(file).get()).toBe(3)
      unsaid.set(0)
      expect(unsaid.get()).toBe(0)
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  })

  it('takes a file it can’t read or write for none, and says that it couldn’t', () => {
    const logError = vi.fn()
    const unsaid = keptUnsaid('/x', { fs: { readFileSync: () => 'two', writeFileSync: () => { throw new Error('full') } }, logError })
    expect(unsaid.get()).toBe(0)
    unsaid.set(1)
    expect(logError).toHaveBeenCalledTimes(1)
  })
})
