/*
 * Text as names are looked through, in an address field (people.ts) and by "from" in search (search.ts): no case, no
 * accents, each word typed starting a word. The service folds text the same way (ContactBook.kt, Folded).
 */

/** Letters Unicode doesn't take apart. */
const LETTERS: Readonly<Record<string, string>> = { ß: 'ss', æ: 'ae', œ: 'oe', ø: 'o', ł: 'l', đ: 'd', ð: 'd', þ: 'th', ı: 'i', ς: 'σ' }

/** [s] with no case or accents, and for each of its UTF-16 units the place in [s] it came from. */
export function folded(s: string): { text: string; from: number[] } {
  let text = ''
  const from: number[] = []
  let i = 0
  for (const c of s) {
    const plain = c.normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase().normalize('NFD').replace(/\p{M}/gu, '')
    for (const p of plain) {
      const as = LETTERS[p] ?? p
      text += as
      for (let k = 0; k < as.length; k++) from.push(i)
    }
    i += c.length
  }
  return { text, from }
}

const isWord = (c: string | undefined) => c !== undefined && /[\p{L}\p{N}]/u.test(c)

/** What was typed, as words to look for: each with a letter or digit in it. */
export const wordsOf = (typed: string) => folded(typed.slice(0, 200)).text.split(/\s+/).filter(w => /[\p{L}\p{N}]/u.test(w)).slice(0, 8)

/** Where [word] starts a word of [text], before [end]; -1: nowhere. */
export function startOf(text: string, word: string, end = text.length): number {
  for (let i = text.indexOf(word); i >= 0 && i < end; i = text.indexOf(word, i + 1)) if (i === 0 || !isWord(text[i - 1]) || !isWord(word[0])) return i
  return -1
}
