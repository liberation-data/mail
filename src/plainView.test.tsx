import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { PlainBody } from './plainView'
import { memo } from 'react'

const html = (text: string) => renderToStaticMarkup(<PlainBody text={text} />)

describe('a plain-text body drawn', () => {
  it('is text, never HTML: markup in it is escaped', () => {
    const out = html('<script>alert(1)</script>\n\n> <img src=x onerror=alert(1)>\n\nOn Mon, <b>Kai</b> wrote:\n> <iframe>')
    expect(out).not.toMatch(/<(script|img|iframe|b)\b/)
    expect(out).toContain('&lt;script&gt;alert(1)&lt;/script&gt;')
    expect(out).toContain('&lt;img src=x onerror=alert(1)&gt;')
  })

  it('links only to the web and mail, opening outside the app with no referrer', () => {
    const out = html('https://ridgeline.example/agm?a=1&b="2" javascript:alert(1) kai@trailclub.example')
    expect(out).toContain('<a href="https://ridgeline.example/agm?a=1&amp;b=" target="_blank" rel="noopener noreferrer nofollow">')
    expect(out).toContain('href="mailto:kai@trailclub.example"')
    expect(out).not.toContain('href="javascript:')
  })

  it('draws each quote level as a blockquote in the one above, the "wrote:" line with it, the first marked', () => {
    const out = html('Sure.\n\nOn Mon, Sam wrote:\n> Yes.\n>> Thursday?')
    expect(out).toBe(
      '<p>Sure.</p>' +
        '<div class="mail-cited quote-start"><p class="mail-attribution">On Mon, Sam wrote:</p>' +
        '<blockquote class="mail-quote"><p>Yes.</p><blockquote class="mail-quote"><p>Thursday?</p></blockquote></blockquote></div>',
    )
  })

  it('marks a quote with no "wrote:" line as itself where the history starts', () => {
    expect(html('Sure.\n\n> Yes.')).toBe('<p>Sure.</p><blockquote class="mail-quote quote-start"><p>Yes.</p></blockquote>')
  })

  it('draws no line above a quote at the very top, as in a reply written below it', () => {
    expect(html('On Mon, Sam wrote:\n> Yes.\n\nGood.')).toBe(
      '<div class="mail-cited"><p class="mail-attribution">On Mon, Sam wrote:</p><blockquote class="mail-quote"><p>Yes.</p></blockquote></div><p>Good.</p>',
    )
  })

  it('draws lists as lists and the signature apart', () => {
    expect(html('Bring:\n- lights\n- a pump\n\n2) two\n3) three\n-- \nKai')).toBe(
      '<p>Bring:</p><ul><li>lights</li><li>a pump</li></ul><ol start="2"><li>two</li><li>three</li></ol>' +
        '<div class="mail-signature"><p>Kai</p></div>',
    )
  })
  it('is drawn again only when its text changes, as a long body costs a pass over every line and link', () => {
    expect((PlainBody as unknown as { $$typeof: symbol }).$$typeof).toBe(memo(() => null).$$typeof)
  })
})
