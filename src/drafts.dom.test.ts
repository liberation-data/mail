// @vitest-environment happy-dom
import { fromHTML, toHTML, toPlainText } from '@liberation-data/desk/editor'
import { describe, expect, it } from 'vitest'
import { composeKeeps } from './drafts'

/* A draft made elsewhere that is taken over loses its styling, never its words (#43): through Compose's own editor. */

const words = (html: string) => toPlainText(fromHTML(html)).split(/\n+/).map(l => l.trim()).filter(Boolean)

describe('what is let go of as a styled draft is taken over', () => {
  it('a heading or a section keeps its words, apart from those around it', () => {
    for (const tag of ['h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'address', 'section', 'article', 'header', 'footer', 'p', 'div']) {
      const html = `One<${tag} style="color: red" align="center">Two</${tag}>Three`
      expect(composeKeeps(html), tag).toBe(true)
      expect(words(html), tag).toEqual(['One', 'Two', 'Three'])
    }
  })

  it('a font, a colour or an underline keeps its words in their line', () => {
    for (const tag of ['span', 'font', 'u', 'small', 'big', 'mark', 'code', 'tt', 'abbr', 'b', 'i']) {
      const html = `<p>One <${tag} style="color: red">two</${tag}> three</p>`
      expect(composeKeeps(html), tag).toBe(true)
      expect(words(html), tag).toEqual(['One two three'])
    }
  })

  it('a rule parts the words, and a style sheet is not among them', () => {
    const html = '<style>p.x { margin: 0cm }</style><div>One<hr>Two</div>'
    expect(composeKeeps(html)).toBe(true)
    expect(words(html)).toEqual(['One', 'Two'])
  })

  it('Apple Mail’s draft is one draft, its words, lines, bold and links kept', () => {
    const html =
      '<div style="overflow-wrap: break-word; -webkit-nbsp-mode: space; line-break: after-white-space;">Hi Tess,<div><br></div>' +
      '<div><font color="#ff2600">Saturday</font> is <b>on</b>: <a href="https://example.org/" target="_blank">the plan</a>.</div><div><br></div><div>Alex</div></div>'
    expect(composeKeeps(html)).toBe(true)
    const kept = toHTML(fromHTML(html))
    expect(words(kept)).toEqual(['Hi Tess,', expect.stringMatching(/^Saturday is on: the plan/), 'Alex'])
    expect(kept).toContain('<strong>on</strong>')
    expect(kept).toContain('href="https://example.org/"')
  })
})
