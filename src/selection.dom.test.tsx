// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, waitFor } from '@testing-library/react'
import { afterEach, describe, expect, it } from 'vitest'
import { App } from './app'
import { mergeThreads, threadById } from './store'

/* Issue #52: what the window does with its selection as the list changes, in the app's own window. */

const rows = () => [...document.querySelectorAll<HTMLElement>('[role="option"][data-thread]')]
const selected = () => rows().filter(r => r.getAttribute('aria-selected') === 'true').map(r => r.dataset.thread)
const settle = () => act(() => new Promise(r => setTimeout(r, 20)))

describe('the selection, after a Flag that leaves the conversation in its list', () => {
  afterEach(cleanup)

  it('a conversation another device takes away later leaves nothing selected', async () => {
    render(<App />)
    await waitFor(() => expect(rows().length).toBeGreaterThan(3))
    const id = rows()[1]!.dataset.thread!
    const below = rows()[2]!.dataset.thread!
    fireEvent.click(rows()[1]!)
    await settle()
    expect(selected()).toEqual([id])
    const was = threadById(id)!.flagged
    fireEvent.keyDown(document.activeElement ?? document.body, { key: 'l', code: 'KeyL', ctrlKey: true, shiftKey: true })
    await settle()
    expect(threadById(id)!.flagged).toBe(!was)
    expect(selected()).toEqual([id])
    act(() => void mergeThreads([], [id]))
    await settle()
    expect(rows().map(r => r.dataset.thread)).toContain(below)
    expect(selected()).toEqual([])
  })
})
