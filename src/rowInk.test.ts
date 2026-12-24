import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { contrast, deskCap, deskDarkToken, deskToken, hex, holdLightness, mailAccent, mailCss } from './contrastTesting'

/* #303: the selected row's text is ink, never muted, and holds 4.5:1 on the focused fill (HIG §2 Colour). */

const css = mailCss
const list = readFileSync(new URL('./list.tsx', import.meta.url), 'utf8')

describe('the selected row', () => {
  it('has a focused fill, Desk’s accent fill, dark enough for white words', () => {
    // Desk's rule for the fill: the accent with its OKLCH lightness held at most this (desk#391).
    expect(contrast(holdLightness(mailAccent(), deskCap('desk-accent-filled')), [255, 255, 255])).toBeGreaterThanOrEqual(4.5)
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

describe('a row’s flag', () => {
  const colour = (name: string) => hex(new RegExp(`--${name}: (#[0-9a-f]{6});`).exec(css)![1]!)

  it('stands out 3:1 or more on the row, in light and in dark (HIG §2 Colour, #384)', () => {
    expect(css).toMatch(/\n\.flag-mark \{\s*color: var\(--mail-flag-mark\);/)
    expect(contrast(colour('mail-flag-mark'), deskToken('surface'))).toBeGreaterThanOrEqual(3)
    // Dark, the system's or chosen, has the flag's own colour.
    const own = '--mail-flag-mark: var\\(--mail-flag\\);'
    expect(css).toMatch(new RegExp(`@media \\(prefers-color-scheme: dark\\) \\{\\s*:root:not\\(\\[data-theme="light"\\]\\) \\{\\s*${own}`))
    expect(css).toMatch(new RegExp(`\\n:root\\[data-theme="dark"\\] \\{\\s*${own}`))
    expect(contrast(colour('mail-flag'), deskDarkToken('surface'))).toBeGreaterThanOrEqual(3)
  })

  it('is drawn in the row’s ink on the selection', () => {
    expect(css).toMatch(/\n\.row\[aria-selected="true"\] :is\(\.flag-mark, \.link\) \{\s*color: inherit;/)
  })
})

describe('a row’s snippet', () => {
  it('shows two lines, and one only under Quiet’s reason line, so a Quiet row keeps the others’ height (#339)', () => {
    expect(css).toMatch(/\n\.row-snippet \{[^}]*-webkit-line-clamp: 2;/)
    expect(css).toMatch(/\n\.reason \+ \.row-snippet \{\s*-webkit-line-clamp: 1;/)
  })
})

it('a row that leaves has no other laid out again: pictures in a layer laid out by itself, rows with a transform at rest (#501)', () => {
  expect(css).toMatch(/\n\.list-leaving \{[^}]*contain: layout size style;/)
  expect(css).toMatch(/\n\.row \{[^}]*transform: translateY\(0\);/)
  expect(css).toMatch(/\n\.list-section-heading \{[^}]*transform: translateY\(0\);/)
})
