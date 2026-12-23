import { describe, expect, it } from 'vitest'
import { askingFirst, guardClose } from './closeGuard'

describe('windows that ask before they close (#445)', () => {
  const closing = () => {
    const closed: string[] = []
    return { closed, close: askingFirst(id => void closed.push(id)) }
  }

  it('closes one with no guard, or whose guard says it may; not one whose guard asks', () => {
    const { closed, close } = closing()
    const off = guardClose('compose', () => false)
    close('compose')
    close('mail')
    expect(closed).toEqual(['mail'])
    off()
    close('compose')
    expect(closed).toEqual(['mail', 'compose'])
  })

  it('a guard taken away late leaves the one a window opened again under that id gave', () => {
    const { closed, close } = closing()
    const first = guardClose('compose#2', () => true)
    guardClose('compose#2', () => false)
    first()
    close('compose#2')
    expect(closed).toEqual([])
  })

  it('a guard that throws never keeps its window open', () => {
    const { closed, close } = closing()
    const off = guardClose('compose', () => {
      throw new Error('broken')
    })
    expect(() => close('compose')).not.toThrow()
    expect(closed).toEqual(['compose'])
    off()
  })
})
