/**
 * Plain text as a preview shows it, in a list's row, a folded message or a search's passage: its words, without the
 * marks plain text writes bold, italics and underline with (`*word*`, `_word_`). Bold ending in a space comes as
 * `*quick brown *fox` (Gmail writes it so). A star or an underscore that may be content (`2 * 3`, `*nix`, `price*`,
 * `file_name`, `**** 1234`, one in an address) stays. `cut` says the text was cut off at its end, so a mark may have
 * lost its other end there.
 */
export function plainPreview(text: string, cut = false): string {
  if (!/[*_]/.test(text)) return text
  const addresses = [...text.matchAll(/\S+/g)].filter(([word]) => /@|:\/\/|www\./i.test(word)).map(m => [m.index, m.index + m[0].length] as const)
  const drop = new Set(['*', '_'].flatMap(sign => paired(text, marksOf(text, sign, addresses), cut)))
  return drop.size ? Array.from({ length: text.length }, (_, i) => (drop.has(i) ? '' : text[i])).join('') : text
}

interface Mark {
  readonly at: number
  /** It begins a word (else it ends one). */
  readonly opens: boolean
}

// What stands on each side of a mark that begins a word, and of one that ends a word (\p{Cs}: half an emoji).
const BEFORE_OPEN = /[\s([{"'“‘«\-–—*_]/
const AFTER_OPEN = /[\p{L}\p{N}\p{Sc}\p{So}\p{Cs}"'“‘«([¿¡#*_]/u
const BEFORE_CLOSE = /[\p{L}\p{M}\p{N}\p{Sc}\p{So}\p{Cs}.,!?;:…%)\]"'”’»*_]/u
const AFTER_CLOSE = /[\s.,!?;:…)\]}"'”’»\-–—*_]/

/** The `sign`s in `text` that can be marks, in order. */
function marksOf(text: string, sign: string, addresses: readonly (readonly [number, number])[]): Mark[] {
  const marks: Mark[] = []
  let address = 0
  for (let at = text.indexOf(sign); at >= 0; at = text.indexOf(sign, at + 1)) {
    while (address < addresses.length && addresses[address]![1] <= at) address++
    if (address < addresses.length && addresses[address]![0] <= at) continue
    const before = text[at - 1] ?? ' '
    const after = text[at + 1] ?? ' '
    // A row of them is a rule, a mask or a blank to fill in; one between numbers multiplies.
    if (before === sign || after === sign) continue
    if (/\d\s?$/.test(text.slice(Math.max(0, at - 2), at)) && /^\s?\d/.test(text.slice(at + 1, at + 3))) continue
    const opens = BEFORE_OPEN.test(before) && AFTER_OPEN.test(after) && !/^(nix|bsd)\b/i.test(text.slice(at + 1, at + 5))
    const closes = BEFORE_CLOSE.test(before) && AFTER_CLOSE.test(after)
    if (opens !== closes) marks.push({ at, opens })
  }
  return marks
}

/** Where the marks are that go: those with both ends, and one whose other end was `cut` off. */
function paired(text: string, marks: readonly Mark[], cut: boolean): number[] {
  const drop = new Set<Mark>()
  const open: Mark[] = []
  for (const [i, mark] of marks.entries()) {
    if (mark.opens) {
      open.push(mark)
      continue
    }
    // `*a 5* hotel*`: the stars of a rating, when another ends the bold.
    if (marks[i + 1]?.opens === false && /\d/.test(text[mark.at - 1] ?? '')) continue
    const opener = open.pop()
    if (opener) drop.add(opener).add(mark)
  }
  // `*quick brown *fox`: the second ends the bold, its space inside. Not after a sentence's end: `*Terms apply. *Or not`.
  const beginsWord = (mark: Mark) => mark.opens && !drop.has(mark) && !/\d/.test(text[mark.at + 1] ?? '')
  marks.forEach((mark, i) => {
    const next = marks[i + 1]
    if (text[mark.at] === '*' && next && beginsWord(mark) && beginsWord(next) && /[\p{L}\p{N}]\s$/u.test(text.slice(next.at - 2, next.at))) drop.add(mark).add(next)
  })
  const left = marks.filter(mark => !drop.has(mark))
  // Not one in brackets: `f(*args`.
  if (cut && left.length === 1 && beginsWord(left[0]!) && /\s/.test(text[left[0]!.at - 1] ?? ' ')) drop.add(left[0]!)
  return [...drop].map(mark => mark.at)
}
