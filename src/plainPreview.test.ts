import { describe, expect, it } from 'vitest'
import type { Message } from './data'
import { plainPreview } from './plainPreview'
import { search } from './search'
import { snippet } from './ui'

describe('a preview is plain words (#154)', () => {
  it.each([
    ['The *quick* fox', 'The quick fox'],
    ['The _quick_ fox', 'The quick fox'],
    ['The *quick brown *fox jumped over the *lazy dogs*.', 'The quick brown fox jumped over the lazy dogs.'],
    ['*Note:* lunch is at "*one*" (*not two*)', 'Note: lunch is at "one" (not two)'],
    ['*_both_* and _*both*_', 'both and both'],
    ['_*Agenda*_, *snake_case_name* and *Überraschung!*', 'Agenda, snake_case_name and Überraschung!'],
    ['*🎉 Party 🎉* at ours', '🎉 Party 🎉 at ours'],
    ['*$50 off* today', '$50 off today'],
    ['*Stay at a 5* hotel*', 'Stay at a 5* hotel'],
    ['A 5* hotel *with a pool*', 'A 5* hotel with a pool'],
  ])('takes off the marks: %s', (text, plain) => {
    expect(plainPreview(text)).toBe(plain)
    expect(plainPreview(text, true)).toBe(plain)
  })

  it.each([
    '2 * 3 * 4', '2*3*4', '2 *3* 4', 'a*b*c',
    '*nix', '*nix and *bsd', 'Runs on *nix, and well',
    'snake_case_name', 'file_name_2.pdf', '__init__', '*.pdf and *.doc',
    '***', '*** Sale ***', '* a list item * another',
    'a footnote price*', 'price* and size*', 'price* is low. *Terms apply',
    '5* hotel and 4* hotel',
    '**** 1234', 'card *1234 and *5678', 'ending *1234', 'Sign here: _____',
    'ada_b_@example.org', '_ada_@example.org', 'https://example.org/_a_/*b*', 'see https://example.org/(*a*) now', 'www.example.org/(_a_)',
    'a "*" or a (*)', 'f(*args, **more)',
  ])('leaves a star or line that is content: %s', text => {
    expect(plainPreview(text)).toBe(text)
    expect(plainPreview(text, true)).toBe(text)
  })

  it('takes off a mark whose other end was cut off, but not one alone in a whole text', () => {
    expect(plainPreview('We saw the *quick brow', true)).toBe('We saw the quick brow')
    expect(plainPreview('We saw the _quick brow', true)).toBe('We saw the quick brow')
    expect(plainPreview('We saw the *quick brown', false)).toBe('We saw the *quick brown')
  })

  const message = (body: string, loaded?: boolean): Message =>
    ({ id: 'm', from: 'ada', to: ['me'], at: '2026-12-20T09:00:00Z', body, ...(loaded === undefined ? {} : { loaded }) })
  const long = 'We went to the park and saw the ducks again. '

  it('in a row and a folded message, before the body has come and after', () => {
    expect(snippet(message('The *quick brown *fox jumped over the *lazy dogs*.', false))).toBe('The quick brown fox jumped over the lazy dogs.')
    expect(snippet(message('*Hi Ada,*\n\nLunch is at _one_.', true))).toBe('Lunch is at one.')
    // A stored snippet as long as they get was cut; a short one is all there is.
    expect(snippet(message(`The *quick fox. ${long.repeat(4)}`, false))).toMatch(/^The quick fox\./)
    expect(snippet(message('The *quick fox.', false))).toBe('The *quick fox.')
    // Bold that goes on past what is read of a long body.
    expect(snippet(message(`The *quick fox. ${long.repeat(40)}*`, true))).toMatch(/^The quick fox\./)
  })

  it('in the passage of a search', () => {
    const thread = { id: 't', subject: 'Ducks', mailbox: 'inbox' as const, unread: false, flagged: false, messages: [message('We saw the *quick brown *fox at the pond.')] }
    expect(search([thread], { topic: ['pond'] })[0]?.passage?.text).toBe('We saw the quick brown fox at the pond.')
  })
})
