import { describe, expect, it } from 'vitest'
import { createDesk } from '@liberation-data/desk'
import { flushAnswer, tellComposeWindows } from './draftLog'

describe('what the desktop app logs of drafts (#489)', () => {
  it('tells how many Compose windows are open, at once and as each opens or closes, minimized ones too', () => {
    const desk = createDesk()
    desk.open('mail')
    const told: number[] = []
    const stop = tellComposeWindows(desk, n => told.push(n))
    expect(told).toEqual([0])
    const first = desk.openInstance('compose', { route: 'new' })
    const second = desk.openInstance('compose', { route: 'reply:t1' })
    desk.minimize(second)
    // Other windows, and a Compose window's route changing, say nothing.
    desk.openInstance('invite', { route: 'invite' })
    desk.setRoute(first, 'draft:d-1')
    desk.close(first)
    expect(told).toEqual([0, 1, 2, 1])
    stop()
    desk.close(second)
    expect(told).toEqual([0, 1, 2, 1])
  })

  it('counts as saved the drafts open in Compose the service took, and leaves out of the kept ones those too large', () => {
    const items = [
      { id: 'd-1', open: true },
      { id: 'd-2', open: true },
      { id: 'd-3', open: true },
      { id: 'd-4', open: false },
    ]
    expect(flushAnswer(items, [], () => false)).toEqual({ unsaved: [], saved: 3 })
    expect(flushAnswer(items, ['d-2', 'd-3', 'd-4'], id => id === 'd-3')).toEqual({ unsaved: ['d-2', 'd-4'], saved: 1 })
    // Saved once, and erased since as its account was signed out of: not waiting to be saved, nor saved (#866).
    expect(flushAnswer(items, [], id => id === 'd-3')).toEqual({ unsaved: [], saved: 2 })
  })
})
