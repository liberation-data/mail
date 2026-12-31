import { describe, expect, it } from 'vitest'
import { enteredOf, entriesOf, entryParts, fieldOf, listed, notAddress, notAddressWords, open, readField, recipients, sameAddress, whyNot } from './addresses'
import { addressText, automated, fieldShown, isTyped, shownAs, suggested } from './people'
import { brandsOf, nameClaim, withoutEnd, wordOf } from './senderCheck'

/*
 * Every function that reads typed or pasted address text, and the names drawn on its tokens, runs at each render or
 * keystroke (#671): none may take time that grows as the square of what was typed. A regex tried at each place of a long
 * run and failing there (`[x]+$`, `\([^)]*\)` with no `)`) is the usual cause; reviews found four, so this table tries
 * them all on the text that sets such patterns off, and the next one fails here.
 */
describe('address text is read in time that grows as its length, not its square (#671)', () => {
  const N = 100_000
  const many = (s: string) => s.repeat(Math.ceil(N / s.length))
  const texts: readonly (readonly [string, string])[] = [
    ...['(', ')', '"', '<', '>', '@', '\\', ':', ',', ';', '.', ' ', '!', '\n'].map(c => [`${N} ${JSON.stringify(c)}`, c.repeat(N)] as const),
    ['mixed brackets and quotes', many('("<\\>)')],
    ['open quote, then signs', `"${many('(<,;:@\\')}`],
    ['comments never closed', many('a@b.c (')],
    ['many ( after an address', `a@example.org ${'('.repeat(N)}`],
    ['escapes in quotes', `"${many('\\"')}`],
    ['a group’s colons after a long entry', `${'a'.repeat(N)}@${':'.repeat(N)}`],
    ['dots before a letter', `a@b${'.'.repeat(N)}x`],
    ['signs inside a word', `a${'!'.repeat(N)}b`],
    ['spaces and commas before a letter', `a${many(' ,;')}x`],
    ['a long address', `${'a'.repeat(N)}@${'b.'.repeat(N / 2)}c`],
    ['a long name', `"${'Ada '.repeat(N / 4)}" <ada@example.org>`],
    ['20,000 people pasted', Array.from({ length: 20_000 }, (_, i) => `Person ${i} <p${i}@example.org>`).join(', ')],
    ['20,000 lines pasted', Array.from({ length: 20_000 }, (_, i) => `p${i}@example.org`).join('\n')],
  ]
  const known = brandsOf(['harbourbank.example'])
  const reads: Readonly<Record<string, (text: string) => unknown>> = {
    readField,
    entriesOf,
    enteredOf,
    open,
    notAddress,
    whyNot,
    recipients: t => recipients(t, t, t),
    entryParts,
    'a token drawn': t => entriesOf(t).map(e => {
      const { name, email } = entryParts(e)
      return (name && email && shownAs(name, email)) || email
    }),
    fieldOf: t => fieldOf(entriesOf(t), t),
    listed: t => listed([t, t, t]),
    notAddressWords: t => notAddressWords([t, t]),
    sameAddress,
    addressText: t => addressText({ name: t, email: 'ada@example.org' }),
    fieldShown,
    suggested: t => suggested(t, 'ada@example.org', known),
    shownAs: t => shownAs(t, 'ada@example.org'),
    nameClaim: t => nameClaim(t, 'ada@example.org', known),
    isTyped: t => isTyped({ name: t, email: 'ada@example.org' }, t),
    automated,
  }

  it('each function, on each text', () => {
    const slow: string[] = []
    for (const [fn, read] of Object.entries(reads)) {
      for (const [text, value] of texts) {
        const from = performance.now()
        read(value)
        const took = performance.now() - from
        // Far more than a linear read takes on a busy computer (the slowest, 20,000 people pasted, took 330 ms on one at a
        // load of 50), so a slow CI runner passes; a square one takes 10 s or more on these texts.
        if (took > 2000) slow.push(`${fn} on ${text}: ${Math.round(took)} ms`)
      }
    }
    expect(slow).toEqual([])
  })
})

/*
 * The patterns made linear (#671 review pass 5), kept only here: the code that took their place must give what they gave,
 * on many made-up texts of the characters that steer them.
 */
describe('text is trimmed as the slower patterns trimmed it (#671)', () => {
  let seed = 671
  // Math.imul keeps the product exact: a plain `*` passes 2 ** 53 and the sequence repeats after some 10,000 draws.
  const next = () => (seed = (Math.imul(seed, 1103515245) + 12345) & 0x7fffffff) / 2 ** 31
  const made = (pieces: readonly string[], n: number) =>
    Array.from({ length: n }, () => Array.from({ length: Math.floor(next() * 14) }, () => pieces[Math.floor(next() * pieces.length)]).join(''))

  it('a field as a message’s line shows it', () => {
    for (const text of made([' ', ',', ';', '\n', '\t', '\u00a0', '\ufeff', '\u2028', '\u3000', '\u200b', '\u180e', '，', '；', 'a', '@', '.', '"'], 30_000)) {
      expect([text, fieldShown(text)]).toEqual([text, text.trim().replace(/[\s,;]+$/, '')])
    }
  })

  it('an address named in a name, without its full stops at the end', () => {
    for (const text of made(['.', 'a', '@', '..', ' ', '．', '。', '\u200b', '\u0307'], 20_000)) {
      expect([text, withoutEnd(text, c => c === '.')]).toEqual([text, text.replace(/[.]+$/, '')])
    }
  })

  it('a word of a name, without what isn’t a letter or digit at either end', () => {
    // Letters and signs outside the first plane (two UTF-16 units each), and halves of them alone; letters and digits of
    // other scripts and of every kind (Nl, No); marks, zero-width and bidi controls, fullwidth signs.
    const pieces = ['a', '1', '!', '.', '-', '/', 'é', '\u0301', '𝐀', '😀', '𝟏', '\ud835', '\udc00', '\ud83d', '\udbff', '\udfff', 'ž', '٣', '・',
      'а', 'ا', '中', 'ア', '한', 'Ⅻ', '²', '１', 'ｐ', '．', '\u200b', '\u200d', '\u200f', '\u202e', '\u2066', '\ufe0f', '\u0903', '']
    for (const word of made(pieces, 40_000)) {
      expect([word, wordOf(word)]).toEqual([word, word.replace(/^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$/gu, '')])
    }
  })
})
