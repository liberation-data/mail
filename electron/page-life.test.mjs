import { describe, expect, it, vi } from 'vitest'
import { DEATHS, DEATHS_WITHIN_MS, createPageLife, pageQuestion } from './page-life.cjs'

const tick = () => new Promise(resolve => setTimeout(resolve))

/** A page's life with a clock of the test's, its loads counted, and what it logged. */
function life(over = {}) {
  const t = { now: 0, leaving: false, said: [], signals: [] }
  t.load = vi.fn(async () => {})
  t.giveUp = vi.fn(signal => void t.signals.push(signal))
  t.page = createPageLife({ load: t.load, giveUp: t.giveUp, leaving: () => t.leaving, now: () => t.now, log: (...a) => t.said.push(a.join(' ')), logError: (...a) => t.said.push(`ERROR ${a.join(' ')}`), ...over })
  /** Dies, is loaded again, and is back. */
  t.diesAndReturns = async () => {
    t.page.gone({ reason: 'crashed', exitCode: 5 })
    await tick()
    t.page.up()
  }
  return t
}

describe('a page that dies after it has shown', () => {
  it('is loaded again by itself, after the event that says so, and the log says it died, why, and that it is back', async () => {
    const t = life()
    expect(t.page.isUp).toBe(true)
    t.page.gone({ reason: 'killed', exitCode: 9 })
    expect(t.load).not.toHaveBeenCalled()
    expect(t.page.isUp).toBe(false)
    await tick()
    expect(t.load).toHaveBeenCalledOnce()
    expect(t.page.isUp).toBe(false)
    t.page.up()
    expect(t.page.isUp).toBe(true)
    expect(t.giveUp).not.toHaveBeenCalled()
    expect(t.said).toEqual(['ERROR The page stopped: killed, exit code 9', 'Loading the page again (by itself)', 'The page is back'])
  })

  it('whatever the reason: a clean exit with nothing closing leaves a blank window too', async () => {
    for (const reason of ['clean-exit', 'abnormal-exit', 'killed', 'crashed', 'oom', 'launch-failed', 'integrity-failure', 'memory-eviction']) {
      const t = life()
      t.page.gone({ reason })
      await tick()
      expect(t.load, reason).toHaveBeenCalledOnce()
    }
  })

  it('is no death while the window closes or Mail quits, also when that begins just after', async () => {
    const t = life()
    t.leaving = true
    t.page.gone({ reason: 'clean-exit', exitCode: 0 })
    await tick()
    expect(t.load).not.toHaveBeenCalled()
    expect(t.said).toEqual([])
    const later = life()
    later.page.gone({ reason: 'crashed' })
    later.leaving = true
    await tick()
    expect(later.load).not.toHaveBeenCalled()
    expect(later.page.recover()).toBe(true)
    expect(later.load).not.toHaveBeenCalled()
  })

  it('asks at the third death in five minutes instead of loading for ever', async () => {
    const t = life()
    for (let i = 1; i < DEATHS; i++) await t.diesAndReturns()
    expect(t.load).toHaveBeenCalledTimes(DEATHS - 1)
    t.page.gone({ reason: 'crashed', exitCode: 5 })
    await tick()
    expect(t.load).toHaveBeenCalledTimes(DEATHS - 1)
    expect(t.giveUp).toHaveBeenCalledOnce()
    expect(t.said.at(-2)).toBe('ERROR The page stopped: crashed, exit code 5 (3 times in 5 minutes)')
  })

  it('counts a page that dies as it loads, before it is back', async () => {
    const t = life({ load: vi.fn(() => Promise.reject(new Error('ERR_FAILED'))) })
    for (let i = 0; i < DEATHS; i++) {
      t.page.gone({ reason: 'launch-failed' })
      // Its load failing just before it says that it died isn't a second trouble.
      await Promise.resolve()
    }
    await tick()
    expect(t.giveUp).toHaveBeenCalledOnce()
  })

  it('waits to ask about a load that failed: one whose page died says so a moment later, and is loaded again', async () => {
    const load = vi.fn(() => Promise.reject(new Error('ERR_FAILED')))
    const t = life({ load })
    t.page.gone({ reason: 'crashed' })
    await tick()
    await new Promise(resolve => setTimeout(resolve, 50))
    expect(t.giveUp).not.toHaveBeenCalled()
    t.page.gone({ reason: 'crashed' })
    await tick()
    expect(load).toHaveBeenCalledTimes(2)
    expect(t.giveUp).not.toHaveBeenCalled()
  })

  it('forgets deaths long ago', async () => {
    const t = life()
    for (let i = 0; i < DEATHS * 2; i++) {
      await t.diesAndReturns()
      t.now += DEATHS_WITHIN_MS / (DEATHS - 1)
    }
    expect(t.giveUp).not.toHaveBeenCalled()
    expect(t.load).toHaveBeenCalledTimes(DEATHS * 2)
  })

  it('Try again loads it once more, and the next death asks at once', async () => {
    const t = life()
    for (let i = 0; i < DEATHS; i++) await t.diesAndReturns()
    expect(t.page.recover('Try again')).toBe(true)
    await tick()
    expect(t.load).toHaveBeenCalledTimes(DEATHS)
    t.page.up()
    await t.diesAndReturns()
    expect(t.load).toHaveBeenCalledTimes(DEATHS)
    expect(t.giveUp).toHaveBeenCalledTimes(2)
  })

  it('asks when the page could not be loaded at all', async () => {
    const t = life({ load: vi.fn(() => Promise.reject(new Error('ERR_CONNECTION_REFUSED'))) , failedAfterMs: 0 })
    t.page.gone({ reason: 'crashed' })
    await tick()
    await tick()
    expect(t.giveUp).toHaveBeenCalledOnce()
    expect(t.said.at(-1)).toContain('ERR_CONNECTION_REFUSED')
  })
})

describe('Mail opened again', () => {
  it('loads a page given up on, and takes the question back', async () => {
    const t = life()
    for (let i = 0; i < DEATHS; i++) await t.diesAndReturns()
    expect(t.signals[0].aborted).toBe(false)
    expect(t.page.recover()).toBe(true)
    expect(t.signals[0].aborted).toBe(true)
    await tick()
    expect(t.load).toHaveBeenCalledTimes(DEATHS)
    // Pressed again while it loads: once.
    expect(t.page.recover()).toBe(true)
    await tick()
    expect(t.load).toHaveBeenCalledTimes(DEATHS)
  })

  it('leaves a page that is up alone', async () => {
    const t = life()
    expect(t.page.recover()).toBe(false)
    await tick()
    expect(t.load).not.toHaveBeenCalled()
  })
})

describe('what waits for the page', () => {
  it('is told at once while it is up, else once it is back', async () => {
    const t = life()
    const tell = vi.fn()
    t.page.whenUp(tell)
    expect(tell).toHaveBeenCalledOnce()
    t.page.gone({ reason: 'crashed' })
    t.page.whenUp(tell)
    await tick()
    expect(tell).toHaveBeenCalledOnce()
    t.page.up()
    t.page.up()
    expect(tell).toHaveBeenCalledTimes(2)
  })
})

describe('the question once it keeps dying', () => {
  it('says what happened and what to do, Try again the default and Quit on Escape', () => {
    const q = pageQuestion({ log: '/tmp/mail.log' })
    expect(q.buttons).toEqual(['Try again', 'Show log', 'Quit'])
    expect(q.buttons[q.defaultId]).toBe('Try again')
    expect(q.buttons[q.cancelId]).toBe('Quit')
    expect(q.detail).toContain('/tmp/mail.log')
    expect(q.detail).not.toContain('may not have gone')
  })
  it('says that messages waited in the Outbox, and are kept', () => {
    expect(pageQuestion({ unsent: 1, log: 'x' }).detail).toContain('A message you had sent may not have gone. It’s kept')
    expect(pageQuestion({ unsent: 2, log: 'x' }).detail).toContain('2 messages you had sent may not have gone. They’re kept')
  })
})
