// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { scrollBarWidth } from './scrollBar'

/* happy-dom lays nothing out: the bar's width is given (electron/sidebar-fit.test.mjs measures a real one, #710). */
describe('scrollBarWidth', () => {
  afterEach(() => vi.restoreAllMocks())

  const bar = (width: number) => {
    vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockReturnValue(100)
    vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(100 - width)
  }

  it('is a bar’s room where it takes some, as Windows’ and GNOME’s with overlay scrolling off do', () => {
    bar(15)
    expect(scrollBarWidth('desk-sidebar')).toBe(15)
  })

  it('is 0 where bars are drawn over the content, as a Mac’s are', () => {
    bar(0)
    expect(scrollBarWidth()).toBe(0)
  })

  it('measures in a box with the class asked for, out of sight, and leaves nothing behind', () => {
    let seen: HTMLElement | null = null
    vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockImplementation(function (this: HTMLElement) {
      seen = this
      return 100
    })
    scrollBarWidth('desk-sidebar')
    expect(seen!.className).toBe('desk-sidebar')
    expect(seen!.style.overflow).toBe('scroll')
    expect(seen!.style.visibility).toBe('hidden')
    expect(document.body.children).toHaveLength(0)
  })
})

describe('the sidebar’s headings (mail.css)', () => {
  // Capitals are for short labels only (HIG §2 Type): an account's name is shown as written (#710).
  it('are as they are written, without the tracking capitals take, over Desk’s capitals', () => {
    const css = readFileSync('src/mail.css', 'utf8').replace(/\/\*[^]*?\*\//g, '')
    const rules = [...css.matchAll(/([^{}]+)\{([^}]*)\}/g)].filter(([, selectors]) => selectors!.trim() === '.mail-side .desk-sidebar-heading')
    expect(rules).toHaveLength(1)
    const body = rules[0]![2]!
    expect(body).toMatch(/text-transform:\s*none;/)
    expect(body).toMatch(/letter-spacing:\s*normal;/)
    // Desk's title weight: its own 700 is for figures.
    expect(body).toMatch(/font-weight:\s*600;/)
    const desk = readFileSync('node_modules/@liberation-data/desk/dist/css/controls.css', 'utf8')
    // What it undoes is still Desk's: were Desk's to change, this would be looked at again.
    expect(/\n\.desk-sidebar-heading \{([^}]*)\}/.exec(desk)![1]).toMatch(/text-transform:\s*uppercase;/)
  })
})
