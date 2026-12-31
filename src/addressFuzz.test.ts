import { describe, expect, it } from 'vitest'
import spec from '../service/src/test/resources/address-fuzz.json'
import expected from '../service/src/test/resources/address-fuzz-expected.json'
import { isAddress, readField } from './addresses'

/*
 * The standing differential check of a To, Cc or Bcc field (#776), Compose's half: the fields address-fuzz.json makes,
 * by the service's generator step for step (AddressFuzz.kt), each read as the service reads it to send, by the hash
 * address-fuzz-expected.json has of what the service read. The service's AddressFuzzTest holds it to the same file.
 */

/** mulberry32: the same 32 bits a call as the service's, from the same seed. */
function random(seed: number) {
  let a = seed | 0
  const next = (): number => {
    a = (a + 0x6d2b79f5) | 0
    let t = Math.imul(a ^ (a >>> 15), 1 | a)
    t = ((t + Math.imul(t ^ (t >>> 7), 61 | t)) | 0) ^ t
    return (t ^ (t >>> 14)) >>> 0
  }
  const below = (n: number): number => next() % n
  const pick = <T>(list: readonly T[]): T => list[below(list.length)]!
  return { below, pick }
}

/** AddressFuzz.inputs: a quarter of them pieces strung together, the rest entries as they are written, then pieces put in anywhere. */
function inputs(): string[] {
  const r = random(spec.seed)
  const address = (): string => {
    let local = ''
    for (let i = 0, n = 1 + r.below(3); i < n; i++) local += r.pick(spec.local)
    const labels: string[] = []
    for (let i = 0, n = 1 + r.below(2); i < n; i++) labels.push(r.pick(spec.domain))
    return `${local}@${labels.join('.')}.${r.pick(spec.tld)}`
  }
  const entry = (): string => {
    const a = address()
    let e: string
    switch (r.below(6)) {
      case 0:
        e = a
        break
      case 1:
        e = `${r.pick(spec.names)} <${a}>`
        break
      case 2:
        e = `<${a}>`
        break
      case 3:
        e = `${a} (${r.pick(spec.names)})`
        break
      case 4: {
        const scheme = r.pick(spec.schemes)
        e = scheme + a + (r.below(2) === 0 ? '' : r.pick(spec.queries))
        break
      }
      default:
        e = `"${r.pick(spec.names)}" <${a}>`
    }
    const w = r.pick(spec.wrappers)
    return w[0]! + e + w[1]!
  }
  const out: string[] = []
  for (let i = 0; i < spec.count; i++) {
    if (r.below(4) === 0) {
      let s = ''
      for (let k = 0, n = 1 + r.below(12); k < n; k++) s += r.pick(spec.tricky)
      out.push(s)
    } else {
      let field = ''
      for (let j = 0, n = 1 + r.below(3); j < n; j++) {
        if (j > 0) field += r.pick(spec.separators)
        field += entry()
      }
      for (let k = 0, n = r.below(4); k < n; k++) {
        const at = r.below(field.length + 1)
        field = field.slice(0, at) + r.pick(spec.tricky) + field.slice(at)
      }
      out.push(field)
    }
  }
  return out
}

const counted = (s: string): string => `${s.length}:${s}`

/** AddressFuzz.outcome: who it goes to, or the first entry that isn't an address; and whether it is one address as written. */
function outcome(field: string): string {
  const { emails, bad } = readField(field)
  const read = bad.length > 0 ? `bad${counted(bad[0]!)}` : `ok${emails.map(counted).join('')}`
  return `${read}|${isAddress(field) ? 'w' : '-'}`
}

/** FNV-1a, 32 bits, over [s]'s UTF-16 code units, as eight hex digits: the service's too. */
function hash(s: string): string {
  let h = 0x811c9dc5
  for (let i = 0; i < s.length; i++) h = Math.imul(h ^ s.charCodeAt(i), 0x01000193)
  return (h >>> 0).toString(16).padStart(8, '0')
}

/** [s] with what isn't printable ASCII as \u escapes, as AddressFuzz.shown: a mismatch shows every code unit. */
const shown = (s: string): string =>
  `"${[...Array(s.length).keys()].map(i => { const c = s.charCodeAt(i); return c >= 0x20 && c <= 0x7e && c !== 0x22 && c !== 0x5c ? s[i] : `\\u${c.toString(16).padStart(4, '0')}` }).join('')}"`

/** AddressFuzz.codePointField: every code point, as a lone UTF-16 code unit where it is a surrogate, at an address's start and inside it. */
const codePointField = (c: number): string => {
  const s = String.fromCodePoint(c)
  return `${s}a${s}@example.org`
}
const BLOCK = 0x1000
const block = (from: number): number[] => Array.from({ length: BLOCK }, (_, i) => from + i)
const ranges = (cs: readonly number[]): string => {
  const out: string[] = []
  for (let i = 0; i < cs.length; ) {
    let j = i
    while (j + 1 < cs.length && cs[j + 1] === cs[j]! + 1) j++
    out.push(i === j ? cs[i]!.toString(16) : `${cs[i]!.toString(16)}-${cs[j]!.toString(16)}`)
    i = j + 1
  }
  return out.join(',')
}

describe('the standing differential check: Compose reads each field made as the service does (#776)', () => {
  const made = inputs()

  it('makes the same fields the service makes', () => {
    expect(made.length).toBe(spec.count)
    expect(hash(made.map(counted).join('')), 'the fields made differ from those the expectations were written for').toBe(expected.inputs)
    expect(expected.cases.length).toBe(made.length)
  })

  it('reads each as the service does', () => {
    const wrong = made.flatMap((field, i) => (hash(outcome(field)) === expected.cases[i] ? [] : [i]))
    const i = wrong[0]
    const first = i === undefined ? '' : `the first, #${i}: ${shown(made[i]!)} reads ${shown(outcome(made[i]!))}, not the one hashed ${expected.cases[i]}`
    expect(wrong.length, `${wrong.length} of ${made.length} fields read otherwise than the service reads them; ${first}`).toBe(0)
  })

  // What the service's Unicode hasn't assigned (AddressFuzzTest holds the list to its JVM's), which it refuses whatever this one reads.
  const not = new Uint8Array(0x110000)
  for (const r of expected.unassigned) {
    const [from, to = from] = r.split('-').map(h => parseInt(h, 16))
    not.fill(1, from, to! + 1)
  }

  it("runs on a Unicode no older than the service's: what this one hasn't assigned, the service hasn't either", () => {
    // Else Compose refuses letters the service sends to, and the code point check below fails with no word of why.
    const cn = /^\p{Cn}$/u
    const older: number[] = []
    for (let c = 0; c < 0x110000; c++) if (not[c] === 0 && (c < 0xd800 || c > 0xdfff) && cn.test(String.fromCodePoint(c))) older.push(c)
    expect(older.length, `Unicode ${process.versions.unicode} here hasn't assigned ${ranges(older).slice(0, 200)}, which the service's has: Node is older than the service's JDK`).toBe(0)
  })

  it("reads each code point, at an address's start and inside it, as the service does: Unicode's classes alike on both sides", () => {
    // Left out: the service's unassigned code points. A newer Unicode here may read them as letters; the service refuses them.
    const assigned = (c: number): boolean => not[c] === 0
    const hashes = Array.from({ length: 0x110000 / BLOCK }, (_, b) => hash(block(b * BLOCK).filter(assigned).map(c => outcome(codePointField(c))).join('')))
    expect(hashes.length).toBe(expected.codePoints.length)
    const b = hashes.findIndex((h, i) => h !== expected.codePoints[i])
    const from = b * BLOCK
    const said = b < 0 ? '' : `U+${from.toString(16)} to U+${(from + BLOCK - 1).toString(16)} read otherwise than the service reads them; read as an address there: ${ranges(block(from).filter(c => outcome(codePointField(c)).startsWith('ok')))}`
    expect(b, said).toBe(-1)
  })
})
