import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

/* #303: the selected row's text is ink, never muted, and holds 4.5:1 on the focused fill (HIG §2 Colour). */

const css = readFileSync(new URL('./mail.css', import.meta.url), 'utf8')
const list = readFileSync(new URL('./list.tsx', import.meta.url), 'utf8')

/** sRGB byte to linear light, and back. */
const lin = (v: number) => (v / 255 <= 0.04045 ? v / 255 / 12.92 : ((v / 255 + 0.055) / 1.055) ** 2.4)
const unlin = (c: number) => Math.round(255 * Math.min(1, Math.max(0, c <= 0.0031308 ? 12.92 * c : 1.055 * c ** (1 / 2.4) - 0.055)))

/** White's contrast on a colour, from its sRGB bytes. */
const onWhite = (rgb: readonly number[]) => {
  const [r, g, b] = rgb.map(lin)
  return 1.05 / (0.2126 * r! + 0.7152 * g! + 0.0722 * b! + 0.05)
}

/** `oklch(from <rgb> min(l, max) c h)`, as a browser works it out: through OKLab, keeping the hue and chroma. */
const holdLightness = (rgb: readonly number[], max: number) => {
  const [r, g, b] = rgb.map(lin) as [number, number, number]
  const [l, m, s] = [
    0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b,
    0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b,
    0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b,
  ].map(Math.cbrt) as [number, number, number]
  const L = Math.min(0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s, max)
  const A = 1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s
  const B = 0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s
  const [l2, m2, s2] = [L + 0.3963377774 * A + 0.2158037573 * B, L - 0.1055613458 * A - 0.0638541728 * B, L - 0.0894841775 * A - 1.291485548 * B].map(
    x => x ** 3,
  ) as [number, number, number]
  return [
    4.0767416621 * l2 - 3.3077115913 * m2 + 0.2309699292 * s2,
    -1.2684380046 * l2 + 2.6097574011 * m2 - 0.3413193965 * s2,
    -0.0041960863 * l2 - 0.7034186147 * m2 + 1.707614701 * s2,
  ].map(unlin)
}

describe('the selected row', () => {
  it('has a focused fill, Desk’s accent fill, dark enough for white words', () => {
    // Desk's rule for the fill: the accent with its OKLCH lightness held at most this (desk#391).
    const desk = readFileSync(new URL('../node_modules/@liberation-data/desk/dist/desk.css', import.meta.url), 'utf8')
    const max = Number(/--desk-accent-filled: var\(--desk-accent-fill, oklch\(from var\(--desk-accent\) min\(l, ([\d.]+)\) c h\)\)/.exec(desk)![1])
    const accent = /--desk-accent: #([0-9a-f]{6});/.exec(css)![1]!
    expect(onWhite(holdLightness([0, 2, 4].map(i => parseInt(accent.slice(i, i + 2), 16)), max))).toBeGreaterThanOrEqual(4.5)
    expect(css).toMatch(/\n\.list:focus-visible \.row\[aria-selected="true"\] \.swipe-content \{[^}]*background: var\(--desk-accent-filled\);/)
    // The variable is defined only inside .desk-accent-filled, which the list carries.
    expect(list).toMatch(/className="list desk-accent-filled"/)
  })

  it('shares that fill with the other blues that carry white words, so none sits beside it a shade off', () => {
    expect(css).toMatch(/\.swipe-actions\[data-tone="neutral"\] \{\s*background: var\(--desk-accent-filled\);/)
    // A chosen person is Desk's own popup option, on the same fill already: Mail paints none over it.
    expect(css).not.toMatch(/\.people-list \.desk-popup-option\[data-active\] \{[^}]*background/)
  })

  it('rings a focused link in its ink, as the link is, not in the accent the fill swallows', () => {
    expect(css).toMatch(/\n\.row\[aria-selected="true"\] \.link:focus-visible \{\s*outline-color: currentColor;/)
  })

  it('reads ink for muted, focused or not', () => {
    expect(css).toMatch(/\n\.row\[aria-selected="true"\] \.swipe-content \{[^}]*--desk-muted: var\(--desk-ink\);/)
    expect(css).toMatch(/\n\.list:focus-visible \.row\[aria-selected="true"\] \.swipe-content \{[^}]*--desk-muted: var\(--desk-on-accent\);/)
  })
})

describe('a row’s snippet', () => {
  it('shows two lines, and one only under Quiet’s reason line, so a Quiet row keeps the others’ height (#339)', () => {
    expect(css).toMatch(/\n\.row-snippet \{[^}]*-webkit-line-clamp: 2;/)
    expect(css).toMatch(/\n\.reason \+ \.row-snippet \{\s*-webkit-line-clamp: 1;/)
  })
})
