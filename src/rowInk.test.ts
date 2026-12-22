import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'

/* #303: the selected row's text is ink, never muted, and holds 4.5:1 on the focused fill (HIG §2 Colour). */

const css = readFileSync(new URL('./mail.css', import.meta.url), 'utf8')

/** White's contrast on a colour, from its sRGB bytes. */
const onWhite = (rgb: readonly number[]) => {
  const [r, g, b] = rgb.map(v => (v / 255 <= 0.04045 ? v / 255 / 12.92 : ((v / 255 + 0.055) / 1.055) ** 2.4))
  return 1.05 / (0.2126 * r! + 0.7152 * g! + 0.0722 * b! + 0.05)
}

describe('the selected row', () => {
  it('has a focused fill dark enough for white words', () => {
    const accent = /--desk-accent: #([0-9a-f]{6});/.exec(css)![1]!
    const share = Number(/--mail-selected-focus: color-mix\(in srgb, var\(--desk-accent\) (\d+)%, black\);/.exec(css)![1]) / 100
    expect(onWhite([0, 2, 4].map(i => parseInt(accent.slice(i, i + 2), 16) * share))).toBeGreaterThanOrEqual(4.5)
  })

  it('shares that fill with the other blues that carry white words, so none sits beside it a shade off', () => {
    expect(css).toMatch(/\.swipe-actions\[data-tone="neutral"\] \{\s*background: var\(--mail-selected-focus\);/)
    expect(css).toMatch(/\.people-list \.desk-popup-option\[data-active\] \{\s*background: var\(--mail-selected-focus\);/)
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
