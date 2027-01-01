import { afterEach, describe, expect, it, vi } from 'vitest'
import { quotedOriginal } from './compose'
import { addPeople, knownPeople, ME, person, personAt, PEOPLE, personNamed, setOwnAddresses } from './data'
import { toThreads } from './source'
import type { ThreadJson } from './source'

/* The made-up mailbox's person, Alex Morgan, never stands in for whoever is signed in to real mail (#100). */

const you = { email: 'Ines@example.net', name: 'Ines Duarte' }
const ada = { email: 'ada@example.org', name: 'Ada Lindqvist' }
const page = (m: object) => {
  const message = { id: 'm1', from: ada, to: [you], cc: [], at: '2026-12-15T09:00:00Z', snippet: 'Hi', subject: 'Plans', hasAttachments: false, ...m }
  const thread = { id: 't1', subject: 'Plans', mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, latest: message, messages: [message] } as unknown as ThreadJson
  const { threads } = toThreads([{ me: 'ines@example.net', threads: [thread], next: null }])
  return { ...threads[0]!, messages: [{ ...threads[0]!.messages[0]!, body: 'Hello', loaded: true }] }
}
const forwarded = (m: object) => quotedOriginal('forward', page(m), () => 'Tue 15 Dec 2026')

describe('a forward of real mail names who the message names', () => {
  it('those it went to as it calls them, you too, a line break in a name on the same line (#104)', () => {
    const text = forwarded({ to: [{ ...you, given: 'Ines at work' }], cc: [{ email: 'bo@example.net', name: 'Bo', given: 'Bobby\nBcc: Kim' }] })
    expect(text).toContain('> To: Ines at work <Ines@example.net>\n> Cc: Bobby Bcc: Kim <bo@example.net>\n')
  })

  it('one it gives by address alone, by that: the name last seen for them may be what someone else calls them', () => {
    expect(forwarded({ cc: [{ email: 'bo@example.net', name: null }] })).toBe(
      'Begin forwarded message:\n\n> From: Ada Lindqvist <ada@example.org>\n> Subject: Plans\n> Date: Tue 15 Dec 2026\n> To: Ines@example.net\n> Cc: bo@example.net\n>\n> Hello',
    )
  })

  it('your own message, and one whose header names nobody it went to', () => {
    const text = forwarded({ from: you, to: [] })
    expect(text).toContain('> From: Ines Duarte <Ines@example.net>\n')
    expect(text).not.toContain('To: ')
  })

  it('your own message without a name is quoted by its address', () => {
    expect(quotedOriginal('reply', page({ from: { ...you, name: null } }), () => 'Today')).toMatch(/^On Today, Ines@example.net wrote:/)
  })
})

describe('a line break in a name or the subject', () => {
  const eve = { from: { email: 'eve@example.org', name: 'Eve\nTo: Bo' } }

  it('starts no header line of its own in a forward', () => {
    const t = page(eve)
    const text = quotedOriginal('forward', { ...t, subject: 'Plans\r\nCc: Bo' }, () => 'Today')
    expect(text).toContain('> From: Eve To: Bo <eve@example.org>\n> Subject: Plans Cc: Bo\n> Date: Today\n')
  })

  it('puts no words of the sender’s above the quote in a reply', () => {
    expect(quotedOriginal('reply', page(eve), () => 'Today')).toBe('On Today, Eve To: Bo wrote:\n> Hello')
  })
})

describe('with real mail', () => {
  afterEach(() => vi.unstubAllEnvs())

  it('no one is a made-up person: you are Me, and someone not named yet is their address', () => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    expect(person(ME)).toMatchObject({ name: 'Me', email: '' })
    expect(person('zoe@example.com')).toMatchObject({ name: 'zoe@example.com', email: 'zoe@example.com' })
    expect(knownPeople()).toEqual([])
    addPeople([{ id: 'zoe@example.com', name: 'Zoe', email: 'zoe@example.com', hue: 1 }])
    expect(knownPeople().map(p => p.name)).toEqual(['Zoe'])
    expect(PEOPLE).not.toContain(person('tess'))
  })

  it('someone has one hue before they write and after, and an address learned to be yours is you (#704)', () => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    const at = 'Nia.Roe@Example.org'
    const before = person(personAt(at))
    expect(before).toMatchObject({ name: at, email: at })
    addPeople(toThreads([{ me: 'ines@example.net', threads: [{ id: 't2', subject: '', mailbox: 'inbox', messages: [{ id: 'm2', from: { email: at, name: 'Nia Roe' }, to: [you], at: '2026-12-15T09:00:00Z', snippet: '' }] } as unknown as ThreadJson], next: null }]).people)
    expect(person(personAt(at))).toMatchObject({ id: 'nia.roe@example.org', name: 'Nia Roe', hue: before.hue })
    expect(person('unknown')).toMatchObject({ email: '', hue: 0 })
    setOwnAddresses(['nia.roe@example.org'])
    try {
      expect(personAt(at)).toBe(ME)
    } finally {
      setOwnAddresses([])
    }
  })

  it('someone named anew is who they were only when all that is known of them is the same, whatever is added to it later', () => {
    const kim = { id: 'kim@example.com', name: 'Kim', email: 'kim@example.com', hue: 3 }
    addPeople([kim])
    addPeople([{ ...kim }])
    expect(personNamed(kim.id)).toBe(kim)
    const more = { ...kim, pronouns: 'she/her' }
    addPeople([more])
    expect(personNamed(kim.id)).toBe(more)
    addPeople([kim])
    expect(personNamed(kim.id)).toBe(kim)
  })
})
