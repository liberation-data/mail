import { describe, expect, it } from 'vitest'
import { initialsOf } from './ui'

describe('initials', () => {
  it('take the first character of up to two capitalised words, digits and other scripts included', () => {
    expect(initialsOf('Rose Mary')).toBe('RM')
    expect(initialsOf('Akar Accounting Services')).toBe('AA')
    expect(initialsOf('2Apply')).toBe('2')
    expect(initialsOf('Émile Zola')).toBe('ÉZ')
    expect(initialsOf('Ada (Work)')).toBe('AW')
    expect(initialsOf('Netflix')).toBe('N')
  })

  it('fall back to the name’s first letter when no word is capitalised', () => {
    expect(initialsOf('hello there')).toBe('H')
    expect(initialsOf('王芳')).toBe('王')
    expect(initialsOf('"quoted"')).toBe('Q')
    expect(initialsOf('')).toBe('')
  })
})
