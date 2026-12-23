import { describe, expect, it } from 'vitest'
import { contrast, deskCss, deskDarkToken, deskFocusRing, deskToken, mailCss } from './contrastTesting'

/* #306: light reads in layers, on Desk's roles (desk#391): the mailboxes and the space behind the message cards on the
   recessed ground, the buttons and the titles on the header band, the cards and the list white in front. Desk makes the
   band and the recess see-through in dark, so each sits over what Mail drew there before, which dark keeps. */

const css = mailCss
const rule = (selector: string) => {
  const at = css.indexOf(`\n${selector} {`)
  expect(at, selector).toBeGreaterThan(-1)
  return css.slice(at, css.indexOf('}', at))
}

describe('light’s layers', () => {
  it('puts the mailboxes on the recess, over dark’s own sidebar tone', () => {
    expect(rule('.mail-side')).toMatch(/background: linear-gradient\(var\(--desk-recess\) 0 0\), var\(--mail-side\);/)
  })

  it('puts the reading pane on the recess, its buttons and title on the band, over dark’s page', () => {
    expect(rule('.reader,\n.reader-empty')).toMatch(/background: linear-gradient\(var\(--desk-recess\) 0 0\), var\(--desk-page, var\(--desk-surface\)\);/)
    expect(rule('.reader-tools')).toMatch(/background: linear-gradient\(var\(--desk-band\) 0 0\), color-mix\(/)
    expect(rule('.reader-head')).toMatch(/background: var\(--desk-band\);/)
    expect(rule('.list-head')).toMatch(/background: var\(--desk-band\);/)
  })

  it('puts Media’s bar on the band too, as the list’s and the reader’s it stands in for, over dark’s own', () => {
    expect(rule('.gallery-head')).toMatch(/background: linear-gradient\(var\(--desk-band\) 0 0\), color-mix\(/)
  })

  it('draws a message as a white card raised off the recess', () => {
    const card = rule('.message')
    expect(card).toMatch(/background: var\(--desk-surface\);/)
    expect(card).toMatch(/border: 1px solid var\(--desk-rule\);/)
    expect(card).toMatch(/box-shadow: var\(--desk-shadow-raised\);/)
  })

  it('keeps the title’s room inside the band, not as a margin that would show the recess above it', () => {
    expect(rule('.reader-head h1')).toMatch(/margin: 0 0 /)
  })
})

describe('links on light’s layers', () => {
  it('are Desk’s link colour, never the raw accent', () => {
    expect(rule('.link')).toMatch(/color: var\(--desk-link\);/)
  })

  it('read at 4.5:1 or more on the white list, the band and the recess', () => {
    // Desk 0.85.0: --desk-word-ink is set only on GNOME's menu bar (its ink there); in a window the link is the ring's colour.
    expect(deskCss).toMatch(/--desk-link: var\(--desk-word-ink, var\(--desk-link-ink, var\(--desk-focus-ring\)\)\);/)
    expect(mailCss).not.toMatch(/--desk-(link|word)-ink:/)
    const link = deskFocusRing('light')
    for (const ground of [deskToken('surface'), deskToken('band'), deskToken('recess')]) {
      expect(contrast(link, ground)).toBeGreaterThanOrEqual(4.5)
    }
  })
})

describe('marks in the accent', () => {
  // Desk 0.85.0 (#446): an app's own mark paints --desk-accent-mark, which holds 3:1 on every opaque ground for any accent.
  it('are Desk’s accent mark: the unread dot, the summary’s, a quote’s and an invitation’s edge, the drop outline, the answer given', () => {
    expect(css).toMatch(/--mail-unread: var\(--desk-accent-mark\);/)
    for (const selector of ['.summary p', '.mail-quote', '.attached-drop', '.invite', ".invite-buttons [aria-pressed='true']"]) {
      const body = rule(selector)
      expect(body, selector).toMatch(/border[a-z-]*: [^;]*var\(--desk-accent-mark\);/)
      expect(body, selector).not.toMatch(/border[a-z-]*: [^;]*var\(--desk-accent\)/)
    }
  })

  it('are Desk’s accent mark for an icon in the accent too: the welcome’s and an invitation’s (icons hold 3:1, HIG §2)', () => {
    expect(css).toMatch(/\n\.welcome > svg \{ color: var\(--desk-accent-mark\); \}/)
    expect(rule('.invite-icon')).toMatch(/color: var\(--desk-accent-mark\);/)
  })
})

describe('focus rings on light’s layers', () => {
  const rings = [
    '.search:focus-within',
    '.link:focus-visible',
    '.message-toggle:focus-visible',
    '.sender-name:focus-visible',
    '.tile:hover .tile-picture,\n.tile:focus-visible .tile-picture',
    'button.attached-open:focus-visible',
    '.icon-button:focus-visible',
  ]

  it('are Desk’s focus ring, never the raw accent', () => {
    for (const ring of rings) expect(rule(ring), ring).toMatch(/outline: \d+px solid var\(--desk-focus-ring\);/)
    expect(css).toMatch(/\.draft-open:focus-visible \{ outline: 2px solid var\(--desk-focus-ring\);/)
    expect(css).not.toMatch(/outline[^;]*var\(--desk-accent\)/)
  })

  it('keep the selected row’s link ring in the row’s ink', () => {
    expect(rule('.row[aria-selected="true"] .link:focus-visible')).toMatch(/outline-color: currentColor;/)
  })

  it('read at 3:1 or more on the white list, the band and the recess, and on dark’s surface', () => {
    // The derivation the helper follows, so a change in Desk shows here.
    expect(deskCss).toMatch(
      /--desk-focus-ring: color-mix\(in oklab, oklch\(from var\(--desk-accent\) min\(l, var\(--desk-link-cap\)\) c h\), white var\(--desk-link-white\)\);/,
    )
    const light = deskFocusRing('light')
    for (const ground of [deskToken('surface'), deskToken('band'), deskToken('recess')]) {
      expect(contrast(light, ground)).toBeGreaterThanOrEqual(3)
    }
    expect(contrast(deskFocusRing('dark'), deskDarkToken('surface'))).toBeGreaterThanOrEqual(3)
  })
})
