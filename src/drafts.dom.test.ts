// @vitest-environment happy-dom
import { fromHTML, toHTML, toPlainText } from '@liberation-data/desk/editor'
import { describe, expect, it } from 'vitest'
import { composeKeeps, editorLines } from './drafts'

/* A draft made elsewhere that is taken over loses its styling, never its words (#43): through Compose's own editor. */

const words = (html: string) => toPlainText(fromHTML(html)).split(/\n+/).map(l => l.trim()).filter(Boolean)

/** A draft made elsewhere as Compose opens it, and as it is saved and copied to the account. */
const opened = (html: string) => toHTML(fromHTML(editorLines(`<div class="mail-body">${html}</div>`)))

describe('the lines of a draft made elsewhere, opened', () => {
  it('are as it was written, no empty one added, and the same each time it is copied and opened again', () => {
    const lines = '<p>Hi Tess,</p><p><br></p><p>Saturday</p><p>Alex</p>'
    for (const html of [
      // Gmail's, Apple Mail's, Outlook's, and Mail's own.
      '<div dir="ltr"><div>Hi Tess,</div><div><br></div><div>Saturday</div><div>Alex</div></div>',
      '<div dir="ltr">Hi Tess,<br><div><br></div><div>Saturday<br></div><div><div><div>Alex</div></div></div></div>',
      '<div dir="ltr"><div>Hi Tess,</div><br><div>Saturday</div>Alex</div>',
      'Hi Tess,<div><font color="#ff2600"><br></font></div><div><b></b>Saturday<span><br></span></div><div>Alex</div>',
      '<div class="WordSection1">\n<p>Hi Tess,</p>\n<p><br>\n</p>\n<p>Saturday</p>\n<p>Alex</p>\n</div><div id="appendonsend"></div>',
      lines,
    ]) {
      expect(opened(html), html).toBe(lines)
      expect(opened(opened(html)), html).toBe(lines)
    }
    expect(opened('Hi<br><br><br>Tess<br><br><div>Al</div>')).toBe('<p>Hi<br><br><br>Tess<br><br></p><p>Al</p>')
    expect(opened('<ul><li><div><div>One</div></div></li></ul><blockquote><div><div>Said</div></div></blockquote>')).toBe('<ul><li><p>One</p></li></ul><blockquote><p>Said</p></blockquote>')
  })

  it('stay apart where one ends inside a font, or is words drawn as a block', () => {
    for (const tag of ['font', 'big', 'mark', 'tt', 'u', 'span']) expect(words(opened(`<${tag}>Pay 10<br></${tag}><${tag}>20 each</${tag}>`)), tag).toEqual(['Pay 10', '20 each'])
    expect(words(opened('<span style="display: block">10</span><a href="https://example.org/" style="display: block">20</a>30'))).toEqual(['10', '20 <https://example.org/>', '30'])
    for (const tag of ['center', 'main']) expect(words(opened(`10<${tag}>20</${tag}>30`)), tag).toEqual(['10', '20', '30'])
  })

  it('keep their numbers after an empty item with a list in it, and words set back from bold stay so', () => {
    expect(opened('<ol><li><br></li><ol><li>In it</li></ol><li>Two</li></ol>')).toBe('<ol><li><p><br></p><ol><li><p>In it</p></li></ol></li><li><p>Two</p></li></ol>')
    // Apple Mail's.
    expect(opened('<b>Now <span style="font-weight: normal;">or later</span></b>')).toBe('<p><strong>Now </strong>or later</p>')
    expect(opened('<b style="font-weight:normal">Pasted</b>')).toBe('<p>Pasted</p>')
  })
})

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
