// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* The app with its sounds: Audio is a stand-in, so nothing is ever heard. */

const played: string[] = []
beforeEach(() => {
  played.length = 0
  vi.stubGlobal('Audio', class {
    constructor(private readonly src: string) {}
    async play() {
      played.push(this.src)
    }
  })
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.unstubAllGlobals()
})

describe('the app’s sounds', () => {
  it('nothing plays as it opens; a message has its sound as Send is pressed, and none as it goes or is taken back', async () => {
    const { App } = await import('./app')
    const { outbox, UNDO_SECONDS } = await import('./outbox')
    const { SOUND_GAP } = await import('./sounds')
    render(<App />)
    expect(played).toEqual([])
    vi.useFakeTimers()
    const item = (sendId: string) => ({ message: { to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', sendId }, route: 'new', toShown: 'Tess' })
    // Two at once: one sound.
    outbox.add(item('sounds-0000000000001'))
    expect(played).toHaveLength(1)
    expect(played[0]).toContain('sent')
    outbox.add(item('sounds-0000000000002'))
    await vi.advanceTimersByTimeAsync(UNDO_SECONDS * 1000 + SOUND_GAP.sent)
    expect(outbox.items).toEqual([])
    expect(played).toHaveLength(1)
    outbox.add(item('sounds-0000000000003'))
    expect(played).toHaveLength(2)
    await vi.advanceTimersByTimeAsync(SOUND_GAP.sent)
    outbox.takeBack('sounds-0000000000003')
    await vi.advanceTimersByTimeAsync(UNDO_SECONDS * 1000)
    expect(played).toHaveLength(2)
  })

  it('Settings › Sounds has the one switch, on to begin with', async () => {
    const { App } = await import('./app')
    const { sounds } = await import('./sounds')
    render(<App />)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Liberation Mail' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Settings/ }))
    const settings = within(await screen.findByRole('dialog', { name: /Settings/ }).catch(() => document.body))
    fireEvent.click(settings.getByText('Sounds'))
    const toggle = await screen.findByRole('switch', { name: /Play sounds for new and sent mail/ })
    expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('true')
    fireEvent.click(toggle)
    expect(sounds.muted()).toBe(true)
    sounds.setMuted(false)
  })
})
