import { describe, expect, it } from 'vitest'
import { contrast, deskCap, deskToken, holdLightness, mailAccent, mailCss } from './contrastTesting'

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
    const link = holdLightness(mailAccent(), deskCap('desk-link'))
    for (const ground of [deskToken('surface'), deskToken('band'), deskToken('recess')]) {
      expect(contrast(link, ground)).toBeGreaterThanOrEqual(4.5)
    }
  })
})
