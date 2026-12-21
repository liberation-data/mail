// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { playSound, SOUND_GAP, sounds } from './sounds'

/* Never a real sound: Audio is a stand-in that keeps what it was asked to play. */

describe('the sounds for new and sent mail', () => {
  let played: string[]
  let play: () => Promise<void>
  let start = Date.parse('2030-01-01T09:00:00Z')

  beforeEach(() => {
    vi.useFakeTimers()
    // Each test well after the last, so its first sound isn't within a gap.
    vi.setSystemTime((start += 3_600_000))
    played = []
    play = () => Promise.resolve()
    vi.stubGlobal('Audio', class {
      constructor(private readonly src: string) {}
      play() {
        played.push(this.src)
        return play()
      }
    })
    sounds.setMuted(false)
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.useRealTimers()
  })

  it('each has a file of its own, never a data: URL the app’s policy would refuse', () => {
    playSound('newMail')
    playSound('sent')
    expect(played.map(p => p.split('/').at(-1)?.split('?')[0])).toEqual(['new-mail.mp3', 'sent.mp3'])
    expect(played.some(p => p.startsWith('data:'))).toBe(false)
  })

  it('sent mail’s plays at half its file’s level, new mail’s at all of it', () => {
    const levels: number[] = []
    vi.stubGlobal('Audio', class {
      volume = 1
      async play() {
        levels.push(this.volume)
      }
    })
    playSound('newMail')
    playSound('sent')
    expect(levels).toEqual([1, 0.22])
  })

  it('a burst is one sound, and later mail has its own', () => {
    playSound('newMail')
    vi.advanceTimersByTime(SOUND_GAP.newMail - 1)
    playSound('newMail')
    expect(played).toHaveLength(1)
    vi.advanceTimersByTime(1)
    playSound('newMail')
    expect(played).toHaveLength(2)
  })

  it('off in Settings, nothing plays; on again, the next does', () => {
    sounds.setMuted(true)
    playSound('newMail')
    playSound('sent')
    expect(played).toEqual([])
    sounds.setMuted(false)
    playSound('newMail')
    expect(played).toHaveLength(1)
  })

  it('no audio device, or no audio at all, is silent: nothing thrown, nothing left rejected', async () => {
    const unhandled = vi.fn()
    process.on('unhandledRejection', unhandled)
    play = () => Promise.reject(new DOMException('no device', 'NotSupportedError'))
    expect(() => playSound('newMail')).not.toThrow()
    vi.stubGlobal('Audio', undefined)
    expect(() => playSound('sent')).not.toThrow()
    vi.useRealTimers()
    await new Promise(r => setTimeout(r, 10))
    expect(unhandled).not.toHaveBeenCalled()
    process.off('unhandledRejection', unhandled)
  })

  describe('with the system’s Do Not Disturb, which the desktop app tells (#87)', () => {
    /** Lets the app's answer reach the sound. */
    const answered = () => vi.advanceTimersByTimeAsync(0)

    it('on, new mail is silent and a sent message is not', async () => {
      const doNotDisturb = vi.fn(async () => true)
      vi.stubGlobal('mailNative', { doNotDisturb })
      playSound('newMail')
      await answered()
      expect(played).toEqual([])
      playSound('sent')
      expect(played).toHaveLength(1)
      expect(doNotDisturb).toHaveBeenCalledOnce()
    })

    it('a sound held back isn’t played later, and holds up no other', async () => {
      let on = true
      vi.stubGlobal('mailNative', { doNotDisturb: async () => on })
      playSound('newMail')
      await answered()
      on = false
      await vi.advanceTimersByTimeAsync(100)
      expect(played).toEqual([])
      playSound('newMail')
      await answered()
      expect(played).toHaveLength(1)
    })

    it('off, a burst is still one sound, though all of it came before the answer', async () => {
      vi.stubGlobal('mailNative', { doNotDisturb: async () => false })
      playSound('newMail')
      playSound('newMail')
      await answered()
      expect(played).toHaveLength(1)
    })

    it('turned off in Settings before the answer, nothing plays', async () => {
      vi.stubGlobal('mailNative', { doNotDisturb: async () => false })
      playSound('newMail')
      sounds.setMuted(true)
      await answered()
      expect(played).toEqual([])
    })

    it('not told, new mail has its sound', async () => {
      vi.stubGlobal('mailNative', { doNotDisturb: () => Promise.reject(new Error('no handler')) })
      playSound('newMail')
      await answered()
      expect(played).toHaveLength(1)
    })
  })
})
