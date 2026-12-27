// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { addressInput, replaceAddresses } from './addressTesting'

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
  vi.restoreAllMocks()
})

describe('the app’s sounds', () => {
  it('nothing plays as it opens; a message has its sound as Send is pressed, and none as it goes or is taken back', async () => {
    const { App, desk } = await import('./app')
    const { outbox, UNDO_SECONDS } = await import('./outbox')
    const { SOUND_GAP } = await import('./sounds')
    render(<App />)
    const pass = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))
    /** A message to [to], with a subject and words, so nothing is asked before it goes. */
    const write = async (to = 'tess@example.org') => {
      let id = ''
      act(() => void (id = desk.openInstance('compose', { route: 'new' })))
      const form = document.querySelector<HTMLElement>(`[data-desk-window="${id}"] form.compose`)!
      replaceAddresses(addressInput(form, 'To'), to)
      fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: 'Saturday' } })
      form.querySelector('.ProseMirror p')!.textContent = 'See you then'
      await pass(50)
      return form
    }
    expect(played).toEqual([])
    vi.useFakeTimers()
    // Refused at once: none.
    fireEvent.submit(await write(''))
    expect(played).toEqual([])
    // Two at once: one sound.
    fireEvent.submit(await write())
    expect(played).toHaveLength(1)
    expect(played[0]).toContain('sent')
    fireEvent.submit(await write())
    await pass(UNDO_SECONDS * 1000 + SOUND_GAP.sent)
    expect(outbox.items).toEqual([])
    expect(played).toHaveLength(1)
    fireEvent.submit(await write())
    expect(played).toHaveLength(2)
    await pass(SOUND_GAP.sent)
    act(() => void outbox.takeBack(outbox.items[0]!.message.sendId))
    await pass(UNDO_SECONDS * 1000)
    expect(played).toHaveLength(2)
  })

  it('with a file still on its way, a message has it at the press, and not again as it goes to the Outbox', async () => {
    const { App, desk } = await import('./app')
    const { outbox } = await import('./outbox')
    const { fileBackend } = await import('./sendFiles')
    const { SOUND_GAP } = await import('./sounds')
    const keep = fileBackend.keep.bind(fileBackend)
    let end = () => {}
    vi.spyOn(fileBackend, 'keep').mockImplementation((...a) => new Promise(ok => (end = () => ok(keep(...a)))))
    render(<App />)
    vi.useFakeTimers()
    await vi.advanceTimersByTimeAsync(SOUND_GAP.sent)
    let id = ''
    act(() => void (id = desk.openInstance('compose', { route: 'new' })))
    const form = document.querySelector<HTMLElement>(`[data-desk-window="${id}"] form.compose`)!
    replaceAddresses(addressInput(form, 'To'), 'tess@example.org')
    fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: 'The lease' } })
    fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: [new File(['x'], 'a.pdf')] } })
    fireEvent.submit(form)
    expect(outbox.items).toHaveLength(0)
    expect(played).toHaveLength(1)
    await act(() => vi.advanceTimersByTimeAsync(SOUND_GAP.sent))
    end()
    await act(() => vi.advanceTimersByTimeAsync(100))
    expect(outbox.items).toHaveLength(1)
    expect(played).toHaveLength(1)
  })

  it('Settings › Sounds has the one switch, on to begin with', async () => {
    const { App } = await import('./app')
    const { sounds } = await import('./sounds')
    render(<App />)
    fireEvent.click(screen.getByRole('menuitem', { name: 'Liberation Mail' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Settings/ }))
    const settings = within(await waitFor(() => document.querySelector<HTMLElement>('[data-desk-window="settings"]') ?? expect.fail('Settings isn’t shown')))
    fireEvent.click(settings.getByText('Sounds'))
    const toggle = await screen.findByRole('switch', { name: /Play sounds for new and sent mail/ })
    expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('true')
    fireEvent.click(toggle)
    expect(sounds.muted()).toBe(true)
    sounds.setMuted(false)
  })
})
