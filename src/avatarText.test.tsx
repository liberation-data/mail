import { readdirSync, readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { addPeople } from './data'
import { Avatar, avatarText, personTint, SMALLEST_TEXT } from './ui'
import { atLightnessChroma, contrast, deskCss, deskDarkToken, deskToken, deskTokenTint, hsl, mailCss } from './contrastTesting'

addPeople([{ id: 'rose@example.com', name: 'Rose Mary', email: 'rose@example.com', hue: 60 }])

/** Every size an Avatar is drawn at in the app: each `<Avatar … size={n}>` in src, and the default for one without. */
const sizesInUse = () => {
  const dir = new URL('.', import.meta.url)
  const sources = readdirSync(dir).filter(f => /\.tsx$/.test(f) && !/\.test\.tsx$/.test(f))
  const uses = sources.flatMap(f => [...readFileSync(new URL(f, dir), 'utf8').matchAll(/<Avatar\b[\s\S]*?\/>/g)].map(m => m[0]))
  const sizes = uses.map(use => {
    const size = /\bsize=\{(\d+)\}/.exec(use)
    expect(size || !/\bsize=/.test(use), `an Avatar's size is a number written out: ${use}`).toBeTruthy()
    return size ? Number(size[1]) : 32
  })
  return [...new Set(sizes)].sort((a, b) => a - b)
}

/** The px of one of Desk's type tokens at the default text size, as Desk defines it. */
const tokenPx = (token: string) => Number(new RegExp(`${token}: calc\\((\\d+)px \\* var\\(--desk-text-scale\\)\\)`).exec(deskCss)![1])

describe('avatar initials (#697)', () => {
  it('take the largest size on the type scale at most 0.4 of the circle, never under 12', () => {
    expect([16, 24, 29, 30, 32, 34, 36, 40, 45, 64, 80].map(s => [s, avatarText(s).px])).toEqual([
      [16, 12], [24, 12], [29, 12], [30, 12], [32, 12], [34, 13], [36, 14], [40, 16], [45, 18], [64, 24], [80, 30],
    ])
  })

  it('carry both initials and the first alone, for mail.css to pick between (#705); one initial once', () => {
    const html = (size: number) => renderToStaticMarkup(<Avatar id="rose@example.com" size={size} />)
    for (const size of [16, 24, 34, 64]) {
      expect(html(size)).toContain('<span class="avatar-initials" data-letters="2">RM</span><span class="avatar-initials" data-letters="1">R</span>')
      expect(html(size)).toContain(`--avatar-text:var(${avatarText(size).token})`)
    }
    addPeople([{ id: 'wang@example.com', name: '王芳', email: 'wang@example.com', hue: 10 }])
    expect(renderToStaticMarkup(<Avatar id="wang@example.com" size={34} />)).toContain('<span class="avatar-initials">王</span></span>')
  })

  it('show the first alone where two at the smallest text would take more than 0.4 of the circle (#705)', () => {
    // A query in em against the circle's own font size, the smallest text's: 30 px at 100%, 45 at 150%.
    expect(mailCss).toMatch(/\.avatar \{[^}]*container: avatar \/ inline-size;[^}]*font-size: var\(--desk-text-caption\);/)
    expect(mailCss).toMatch(/@container avatar \(width < 2\.5em\) \{\s*\.avatar-initials\[data-letters="2"\] \{ display: none; \}/)
    expect(mailCss).toContain('font-size: min(var(--avatar-text), 40cqi);')
    expect(mailCss).toContain('font-size: min(var(--avatar-text), 75cqi);')
  })

  it('are sized by Desk’s own tokens, whose sizes are the ones assumed', () => {
    for (const s of [16, 24, 34, 36, 40, 64]) expect(tokenPx(avatarText(s).token)).toBe(avatarText(s).px)
  })

  it('are 12 px or more at every size the app draws an Avatar at', () => {
    const sizes = sizesInUse()
    // The sizes electron/avatar-fit.test.mjs measures (#705): a new one goes there too.
    expect(sizes).toEqual([16, 24, 34, 36, 40, 64])
    for (const size of sizes) {
      const html = renderToStaticMarkup(<Avatar id="rose@example.com" size={size} />)
      const token = /--avatar-text:var\((--desk-text-[a-z]+)\)/.exec(html)?.[1]
      expect(token, `size ${size}: ${html}`).toBeDefined()
      expect(tokenPx(token!), `size ${size}`).toBeGreaterThanOrEqual(SMALLEST_TEXT)
      expect(html).toContain('aria-hidden="true"')
    }
  })

  it('are white on a circle of 4.5:1 or more for every hue, at both ends of its gradient (light and dark alike)', () => {
    const [, s, l] = /--avatar-hue: hsl\(var\(--hue\) (\d+)% (\d+)%\)/.exec(mailCss)!.map(Number)
    const stops = [...mailCss.matchAll(/oklch\(from var\(--avatar-hue\) ([\d.]+) ([\d.]+) h\)/g)].map(m => [Number(m[1]), Number(m[2])] as const)
    expect(stops).toHaveLength(2)
    let worst = Infinity
    for (let hue = 0; hue < 360; hue++) for (const [L, C] of stops) worst = Math.min(worst, contrast([255, 255, 255], atLightnessChroma(hsl(hue, s!, l!), L, C)))
    expect(worst).toBeGreaterThanOrEqual(4.5)
  })

  it('keep their circle in forced colours, in the colour of the text around them, a selection\'s too', () => {
    // A selected row or suggestion opts out of the palette (forced-color-adjust: none), which would keep the gradient
    // under HighlightText (black on its dark end: under 3:1); the palette's own text colour, inherited, reads on either ground.
    expect(mailCss).toMatch(/@media \(forced-colors: active\) \{\s*\.avatar \{ background: none; color: inherit; outline: 1px solid currentColor; outline-offset: -1px; \}/)
  })
})

describe("a person's colour on their token (#704)", () => {
  it('is the colour their circle is made from', () => {
    expect(mailCss).toContain(personTint('rose@example.com').replace('hsl(60 ', '--avatar-hue: hsl(var(--hue) '))
  })

  it.each(['light', 'dark'] as const)('leaves its name and × at 4.5:1 or more for every hue, in %s', scheme => {
    const token = scheme === 'light' ? deskToken : deskDarkToken
    const [, s, l] = /^hsl\(\d+ (\d+)% (\d+)%\)$/.exec(personTint('rose@example.com'))!.map(Number)
    for (const ink of ['ink', 'muted']) {
      let worst = Infinity
      for (let hue = 0; hue < 360; hue++) worst = Math.min(worst, contrast(token(ink), deskTokenTint(hsl(hue, s!, l!), scheme)))
      expect(worst, ink).toBeGreaterThanOrEqual(4.5)
    }
  })
})
