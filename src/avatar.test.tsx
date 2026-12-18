import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { addPeople } from './data'
import { Avatar, setPictureLookups } from './ui'

addPeople([
  { id: 'news@example.com', name: 'Example News', email: 'news@example.com', hue: 200 },
  { id: 'party@example.org', name: '🎉🎉', email: 'party@example.org', hue: 40 },
  { id: 'x@example.org', name: '★', email: '@example.org', hue: 40 },
])

describe('avatars', () => {
  it('show the initials, with the picture over them in the same circle, hidden until it has loaded', () => {
    const html = renderToStaticMarkup(<Avatar id="news@example.com" size={34} picture={`/api/pictures/${'a'.repeat(64)}`} />)
    expect(html).toContain('width:34px;height:34px')
    expect(html).toContain('>EN<img')
    expect(html).toMatch(/<img[^>]*class="avatar-picture"[^>]*src="\/api\/pictures\/a{64}"/)
    expect(html).not.toContain('data-loaded')
    expect(html).toContain('alt=""')
  })

  it('draw no picture once lookups are turned off, even one a thread loaded before names, so none is asked for', () => {
    const picture = `/api/pictures/${'b'.repeat(64)}`
    setPictureLookups(false)
    try {
      const html = renderToStaticMarkup(<Avatar id="news@example.com" size={34} picture={picture} />)
      expect(html).not.toContain('<img')
      expect(html).toContain('>EN</span>')
    } finally {
      setPictureLookups(true)
    }
    expect(renderToStaticMarkup(<Avatar id="news@example.com" picture={picture} />)).toContain('<img')
  })

  it('show the initials alone without a picture', () => {
    expect(renderToStaticMarkup(<Avatar id="news@example.com" />)).not.toContain('<img')
  })

  it('fall back to the address, then to a person drawn, when the name gives no initials', () => {
    expect(renderToStaticMarkup(<Avatar id="party@example.org" />)).toContain('>P</span>')
    expect(renderToStaticMarkup(<Avatar id="x@example.org" />)).toContain('<svg')
  })
})
