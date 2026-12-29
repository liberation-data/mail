import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { addPeople } from './data'
import type { Message, Thread } from './data'
import { pictureOf, picturesOf } from './store'
import { Avatar, picturesInOrder, setPictureLookups } from './ui'
import { senderPictureUrl } from './source'

addPeople([
  { id: 'news@example.com', name: 'Example News', email: 'news@example.com', hue: 200 },
  { id: 'party@example.org', name: '🎉🎉', email: 'party@example.org', hue: 40 },
  { id: 'x@example.org', name: '★', email: '@example.org', hue: 40 },
])

describe('the picture for an address', () => {
  const said = (from: string, day: number, picture?: string): Message => ({ id: `${from}${day}`, from, to: ['me'], at: `2026-12-0${day}T00:00:00.000Z`, body: '', ...(picture ? { picture } : {}) })
  const thread = (...messages: Message[]): Thread => ({ id: messages[0]!.id, subject: 's', mailbox: 'inbox', unread: false, flagged: false, messages })

  it('is its newest message’s, whichever conversation that is in', () => {
    const threads = [thread(said('a', 1, 'old'), said('b', 8, 'b')), thread(said('a', 3, 'new')), thread(said('a', 2, 'middle'))]
    expect([pictureOf(threads, 'a'), pictureOf(threads, 'b'), pictureOf(threads, 'c'), pictureOf([], 'a')]).toEqual(['new', 'b', undefined, undefined])
  })

  it('is none when the newest has none, never an older one’s: the newest may only claim to be from there', () => {
    expect(pictureOf([thread(said('a', 1, 'old'), said('a', 2)), thread(said('b', 3, 'b'))], 'a')).toBeUndefined()
  })

  it('is none when one of the same time has none, in whichever order they come', () => {
    const [proven, claimed] = [said('a', 2, 'a'), { ...said('a', 2), id: 'claimed' }]
    expect([[proven, claimed], [claimed, proven]].flatMap(([x, y]) => [pictureOf([thread(x!, y!)], 'a'), pictureOf([thread(x!), thread(y!)], 'a')])).toEqual([undefined, undefined, undefined, undefined])
  })

  it('is none for you, who are several addresses and stand for no one in mail to undisclosed recipients', () => {
    expect(pictureOf([thread(said('me', 1, 'work'))], 'me')).toBeUndefined()
  })
})

describe('the pictures for an address, photos too (#481)', () => {
  const said = (from: string, day: number, more: Partial<Message> = {}): Message => ({ id: `${from}${day}`, from, to: ['me'], at: `2026-12-0${day}T00:00:00.000Z`, body: '', ...more })
  const thread = (...messages: Message[]): Thread => ({ id: messages[0]!.id, subject: 's', mailbox: 'inbox', unread: false, flagged: false, messages })

  it('are the newest message’s, a photo only where it proved it is from them', () => {
    expect(picturesOf([thread(said('a', 1, { photo: 'old' }), said('a', 2, { photo: 'p', picture: 'l' }))], 'a')).toEqual({ photo: 'p', picture: 'l' })
    // The newest may only claim to be from there: not an older one's photo.
    expect(picturesOf([thread(said('a', 1, { photo: 'p' }), said('a', 2))], 'a')).toEqual({})
    expect(picturesOf([thread(said('me', 1, { photo: 'p' }))], 'me')).toEqual({})
  })
})

describe('avatars', () => {
  const photo = `/api/pictures/${'d'.repeat(64)}`
  const logo = `/api/pictures/${'e'.repeat(64)}`

  it('show a photo from your contacts before a logo, then the initials', () => {
    expect(picturesInOrder({ photo, picture: logo }, true)).toEqual([photo, logo])
    expect(picturesInOrder({ picture: logo }, true)).toEqual([logo])
    expect(picturesInOrder({}, true)).toEqual([])
    const html = renderToStaticMarkup(<Avatar id="news@example.com" photo={photo} picture={logo} />)
    expect(html).toContain(`src="${photo}"`)
    expect(html).not.toContain(logo)
  })

  it('keep the photo with sender pictures not looked up: it comes with your contacts, not from the web', () => {
    setPictureLookups(false)
    try {
      expect(picturesInOrder({ photo, picture: logo }, false)).toEqual([photo])
      expect(renderToStaticMarkup(<Avatar id="news@example.com" photo={photo} picture={logo} />)).toContain(`src="${photo}"`)
    } finally {
      setPictureLookups(true)
    }
  })

  it('show the initials, with the picture over them in the same circle, hidden until it has loaded', () => {
    const html = renderToStaticMarkup(<Avatar id="news@example.com" size={34} picture={`/api/pictures/${'a'.repeat(64)}`} />)
    expect(html).toContain('width:34px;height:34px')
    expect(html).toContain('>EN</span><span class="avatar-initials" data-letters="1">E</span><img')
    expect(html).toMatch(/<img[^>]*class="avatar-picture"[^>]*src="\/api\/pictures\/a{64}"/)
    expect(html).not.toContain('data-loaded')
    expect(html).toContain('alt=""')
  })

  it('draw the icon of a domain apart from a picture or logo', () => {
    const drawn = (picture: string) => renderToStaticMarkup(<Avatar id="news@example.com" picture={picture} />)
    expect(drawn(senderPictureUrl('a'.repeat(64), true))).toContain('data-icon')
    expect(drawn(senderPictureUrl('a'.repeat(64)))).not.toContain('data-icon')
  })

  it('show a photo before a domain\'s icon, the icon drawn as one only when it is shown', () => {
    const icon = senderPictureUrl('c'.repeat(64), true)
    expect(picturesInOrder({ photo, picture: icon }, true)).toEqual([photo, icon])
    expect(picturesInOrder({ photo, picture: icon }, false)).toEqual([photo])
    const html = renderToStaticMarkup(<Avatar id="news@example.com" photo={photo} picture={icon} />)
    expect(html).toContain(`src="${photo}"`)
    expect(html).not.toContain('data-icon')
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
