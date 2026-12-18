import { describe, expect, it } from 'vitest'
import { avatarInitials, initialsOf } from './ui'

describe('initials', () => {
  it('take the first character of up to two capitalised words, digits and other scripts included', () => {
    expect(initialsOf('Rose Mary')).toBe('RM')
    expect(initialsOf('Akar Accounting Services')).toBe('AA')
    expect(initialsOf('2Apply')).toBe('2')
    expect(initialsOf('Émile Zola')).toBe('ÉZ')
    expect(initialsOf('Ada (Work)')).toBe('AW')
    expect(initialsOf('Netflix')).toBe('N')
    expect(initialsOf('Ольга Петрова')).toBe('ОП')
    expect(initialsOf('Αλέξης Παππάς')).toBe('ΑΠ')
  })

  it('fall back to the name’s first letter when no word is capitalised', () => {
    expect(initialsOf('hello there')).toBe('H')
    expect(initialsOf('王芳')).toBe('王')
    expect(initialsOf('"quoted"')).toBe('Q')
    expect(initialsOf('')).toBe('')
  })

  it('count digits wherever they lead a word', () => {
    expect(initialsOf('7-Eleven')).toBe('7')
    expect(initialsOf('Team 42')).toBe('T4')
    expect(initialsOf('42')).toBe('4')
    expect(initialsOf('٣ Arabic-Indic')).toBe('٣A')
  })

  it('take letters of scripts without capitals as initials, and one for Han, kana and Hangul names', () => {
    expect(initialsOf('محمد علي')).toBe('مع')
    expect(initialsOf('דנה כהן')).toBe('דכ')
    expect(initialsOf('สมชาย ใจดี')).toBe('สใ')
    expect(initialsOf('山田 太郎')).toBe('山')
    expect(initialsOf('김 철수')).toBe('김')
    expect(initialsOf('やまだ')).toBe('や')
    // Lowercase Latin beside a caseless script: the caseless word counts as marked.
    expect(initialsOf('dr 王芳')).toBe('王')
  })

  it('keep a letter and its accents together', () => {
    // "é" written as e and a combining accent, and a Devanagari letter with its vowel sign.
    expect(initialsOf('e\u0301mile zola')).toBe('E\u0301')
    expect(initialsOf('प्रिया शर्मा')[0]).toBe('प')
  })

  it('pass over emoji and symbols, so a name of nothing else has none', () => {
    expect(initialsOf('🎉 Party Planners')).toBe('PP')
    expect(initialsOf('★ Stars')).toBe('S')
    expect(initialsOf('🎉🎉')).toBe('')
    expect(initialsOf('— ★ —')).toBe('')
  })

  it('come from the address when the name gives none', () => {
    expect(avatarInitials('🎉', 'events@example.com')).toBe('E')
    expect(avatarInitials('Ada Lindqvist', 'x@example.com')).toBe('AL')
    expect(avatarInitials('🎉', '2fa@example.com')).toBe('2')
    expect(avatarInitials('', '')).toBe('')
  })
})
