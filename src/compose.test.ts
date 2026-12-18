import { describe, expect, it } from 'vitest'
import { TextSelection } from 'prosemirror-state'
import { editorState, fromPlainText, insertQuotation, toHTML, toPlainText } from '@liberation-data/desk/editor'
import { answeredMessage, answerRoute, appendOriginal, replySubject, replyRecipients, composeRoute, fromAccount, newMessageRoute, quotedOriginal, startingBody } from './compose'
import { addPeople } from './data'
import type { Thread } from './data'

const date = () => 'Mon 15 Dec 2026, 9:00 am'
const thread = {
  id: 't1',
  subject: 'Saturday',
  messages: [
    { id: 'm1', from: 'tess', to: ['me'], at: '2026-12-15T09:00:00Z', body: 'Are you in?\n> earlier line' },
  ],
} as unknown as Thread

describe('quotedOriginal', () => {
  it('quotes the last message under an attribution line for a reply, deepening its quotes', () => {
    expect(quotedOriginal('reply', thread, date)).toBe(
      'On Mon 15 Dec 2026, 9:00 am, Tess Calder wrote:\n> Are you in?\n>> earlier line',
    )
  })

  it('quotes the same for reply all', () => {
    expect(quotedOriginal('replyAll', thread, date)).toBe(quotedOriginal('reply', thread, date))
  })

  it('puts the headers inside the quote for a forward', () => {
    const text = quotedOriginal('forward', thread, date)
    expect(text.startsWith('Begin forwarded message:\n\n> From: Tess Calder <tess@harbourside.example>\n> Subject: Saturday\n')).toBe(true)
    expect(text).toContain('> To: ')
    expect(text.endsWith('>\n> Are you in?\n>> earlier line')).toBe(true)
  })

  it('uses the name the message gives when it has one', () => {
    const named = { ...thread, messages: [{ ...thread.messages[0]!, fromName: 'Someone Else' }] } as Thread
    expect(quotedOriginal('reply', named, date)).toMatch(/^On .*, Someone Else wrote:/)
  })

  it('is empty while the body is still loading, so a snippet never passes for the whole message', () => {
    const snippet = { ...thread, messages: [{ ...thread.messages[0]!, loaded: false }] } as Thread
    expect(quotedOriginal('reply', snippet, date)).toBe('')
    expect(quotedOriginal('forward', snippet, date)).toBe('')
    const loaded = { ...thread, messages: [{ ...thread.messages[0]!, loaded: true }] } as Thread
    expect(quotedOriginal('reply', loaded, date)).toBe(quotedOriginal('reply', thread, date))
  })

  it('is empty for a new message or without a thread', () => {
    expect(quotedOriginal('new', thread, date)).toBe('')
    expect(quotedOriginal('reply', null, date)).toBe('')
  })
})

describe('startingBody', () => {
  it('starts with an empty line for the caret above the quote', () => {
    const { html } = startingBody('', 'On Monday, Tess wrote:\n> Hi')
    expect(html).toBe('<p><br></p><p>On Monday, Tess wrote:</p><blockquote><p>Hi</p></blockquote>')
  })

  it('puts what has been written above the quote', () => {
    expect(startingBody('Yes!', '> Hi').html).toBe('<p>Yes!</p><blockquote><p>Hi</p></blockquote>')
  })

  it('is one empty line for a new message', () => {
    expect(startingBody('', '').html).toBe('<p><br></p>')
  })
})

describe('appendOriginal', () => {
  it('adds the quote below what was typed while the body loaded, keeping it', () => {
    const state = editorState(fromPlainText('Yes!'))
    const next = state.apply(appendOriginal(state, 'On Monday, Tess wrote:\n> Hi'))
    expect(toHTML(next.doc)).toBe('<p>Yes!</p><p>On Monday, Tess wrote:</p><blockquote><p>Hi</p></blockquote>')
  })

  it('gives what startingBody would have, when nothing was typed', () => {
    const state = editorState(fromPlainText(''))
    const next = state.apply(appendOriginal(state, '> Hi'))
    expect(toHTML(next.doc)).toBe(startingBody('', '> Hi').html)
  })
})

describe('Edit ▸ Paste as quotation (the editor answers it: app.tsx binds it to mod+shift+v)', () => {
  it('puts the clipboard text in as a quote where the caret is, its own quotes one level deeper', () => {
    const state = editorState(fromPlainText('Agreed:'))
    const at = state.apply(state.tr.setSelection(TextSelection.atEnd(state.doc)))
    let next = at
    insertQuotation('Bring lights.\n> Is it dark at 6?\n- pump\n- snacks')(at, tr => (next = at.apply(tr)))
    expect(toHTML(next.doc)).toBe(
      '<p>Agreed:</p><blockquote><p>Bring lights.</p><blockquote><p>Is it dark at 6?</p></blockquote>' +
        '<ul><li><p>pump</p></li><li><p>snacks</p></li></ul></blockquote>',
    )
    // And it goes out as plain text the way any reader parses it back.
    expect(toPlainText(next.doc)).toContain('> Bring lights.\n>\n>> Is it dark at 6?')
  })

  it('does nothing with an empty clipboard', () => {
    const state = editorState(fromPlainText('Agreed:'))
    expect(insertQuotation('  \n')(state)).toBe(false)
  })
})

describe('composeRoute', () => {
  it('reads the mode, and anything unknown is a new message', () => {
    expect(composeRoute('reply:t1')).toEqual({ mode: 'reply', threadId: 't1', account: null })
    expect(composeRoute('replyAll:t1')).toEqual({ mode: 'replyAll', threadId: 't1', account: null })
    expect(composeRoute('forward:t1')).toEqual({ mode: 'forward', threadId: 't1', account: null })
    expect(composeRoute('new')).toEqual({ mode: 'new', threadId: null, account: null })
    expect(composeRoute('')).toEqual({ mode: 'new', threadId: null, account: null })
    expect(composeRoute('bogus:t1')).toEqual({ mode: 'new', threadId: null, account: null })
  })

  it("keeps a real thread id whole, colons and all", () => {
    expect(composeRoute('reply:gmail:acct:18c0ffee')).toEqual({ mode: 'reply', threadId: 'gmail:acct:18c0ffee', account: null })
  })

  it('a new message names the account it starts from, and round-trips', () => {
    expect(composeRoute(newMessageRoute('ada@example.org'))).toEqual({ mode: 'new', threadId: null, account: 'ada@example.org' })
    expect(newMessageRoute(null)).toBe('new')
    expect(composeRoute(newMessageRoute(null)).account).toBeNull()
    // An address is kept whole, a plus or a colon in it too: only the first colon is the route's.
    expect(composeRoute(newMessageRoute('ada+news@example.org')).account).toBe('ada+news@example.org')
    expect(composeRoute(newMessageRoute('"a:b"@example.org')).account).toBe('"a:b"@example.org')
  })

  it('a new message to someone (the sender card): their address in To, from the account named', () => {
    expect(composeRoute(newMessageRoute('me@example.com', 'ada+news@example.org'))).toEqual({ mode: 'new', threadId: null, account: 'me@example.com', to: 'ada+news@example.org' })
    expect(composeRoute(newMessageRoute(null, '"a:b"@example.org'))).toEqual({ mode: 'new', threadId: null, account: null, to: '"a:b"@example.org' })
    expect(composeRoute(newMessageRoute('"x:y"@example.com', 'tess@harbourside.example')).account).toBe('"x:y"@example.com')
    // A broken encoding is a new message with no one in To.
    expect(composeRoute('new=%E0%A4%A:me@example.com')).toEqual({ mode: 'new', threadId: null, account: 'me@example.com' })
  })
})

describe('replyRecipients', () => {
  const msg = (from: string, to: string[]) => ({ id: from + to.join(), from, to, at: '2026-12-15T09:00:00Z', body: '' })
  const of = (...messages: ReturnType<typeof msg>[]) => ({ ...thread, messages }) as unknown as Thread

  it('replies to the sender of the newest message', () => {
    expect(replyRecipients('reply', of(msg('tess', ['me'])))).toBe('tess@harbourside.example')
  })

  it("replies to the other person when the newest message is your own, even one that went only to you", () => {
    expect(replyRecipients('reply', of(msg('tess', ['me']), msg('me', ['me'])))).toBe('tess@harbourside.example')
  })

  it('adds everyone the answered message went to for Reply all, never you, each once', () => {
    const to = replyRecipients('replyAll', of(msg('tess', ['me', 'priya', 'tess'])))
    expect(to.split(', ')).toEqual(['tess@harbourside.example', expect.stringContaining('@')])
    expect(to).not.toContain('alex@')
  })

  it('goes to whoever your newest message went to in a thread of your own', () => {
    expect(replyRecipients('reply', of(msg('me', ['tess'])))).toBe('tess@harbourside.example')
  })

  it('leaves To empty for a forward, a new message, or no thread', () => {
    expect(replyRecipients('forward', of(msg('tess', ['me'])))).toBe('')
    expect(replyRecipients('new', of(msg('tess', ['me'])))).toBe('')
    expect(replyRecipients('reply', null)).toBe('')
  })
})

describe('replyRecipients on real mail', () => {
  const msg = (from: string, to: string[]) => ({ id: from + to.join(), from, to, at: '2026-12-15T09:00:00Z', body: '' })
  const of = (...messages: ReturnType<typeof msg>[]) => ({ ...thread, messages }) as unknown as Thread
  addPeople([{ id: 'unknown', name: 'Unknown sender', email: '', hue: 0 }])

  it('leaves To empty when the newest message from someone else has no address, rather than answering an older one', () => {
    expect(replyRecipients('reply', of(msg('tess', ['me']), msg('unknown', ['me'])))).toBe('')
  })

  it('leaves To empty in a thread of your own messages that named no one', () => {
    expect(replyRecipients('reply', of(msg('me', ['me']), msg('me', ['me'])))).toBe('')
    expect(replyRecipients('replyAll', of(msg('me', ['me'])))).toBe('')
  })

  it('keeps, for Reply all, the people your own later message added', () => {
    expect(replyRecipients('replyAll', of(msg('tess', ['me']), msg('me', ['tess', 'priya'])))).toBe(
      'tess@harbourside.example, priya@northwind.example',
    )
    expect(replyRecipients('reply', of(msg('tess', ['me']), msg('me', ['tess', 'priya'])))).toBe('tess@harbourside.example')
  })
})

describe('answeredMessage', () => {
  it('is the newest message someone else sent, so a draft greets them and not you', () => {
    const t = { ...thread, messages: [thread.messages[0]!, { ...thread.messages[0]!, id: 'm2', from: 'me', to: ['tess'] }] } as unknown as Thread
    expect(answeredMessage(t)?.id).toBe('m1')
    expect(answeredMessage(null)).toBeUndefined()
  })
})

describe('replySubject', () => {
  it('puts Re: or Fwd: before the subject, never twice, and is empty for a new message or no thread', () => {
    expect(replySubject('reply', thread)).toBe('Re: Saturday')
    expect(replySubject('forward', { ...thread, subject: 'Re: Saturday' } as Thread)).toBe('Fwd: Saturday')
    expect(replySubject('replyAll', { ...thread, subject: 'Re: Saturday' } as Thread)).toBe('Re: Saturday')
    expect(replySubject('new', thread)).toBe('')
    expect(replySubject('reply', null)).toBe('')
  })
})

describe('fromAccount', () => {
  const senders = ['a@x.org', 'b@y.org']
  const base = { replying: false, chosen: null, startFrom: null, senders }
  it('a new message starts from the account shown, if still signed in, else the first', () => {
    expect(fromAccount({ ...base, startFrom: 'b@y.org' })).toBe('b@y.org')
    expect(fromAccount({ ...base, startFrom: 'gone@z.org' })).toBe('a@x.org')
    expect(fromAccount({ ...base })).toBe('a@x.org')
    expect(fromAccount({ ...base, senders: [] })).toBeNull()
  })
  it('a choice, or a reply\'s thread, wins over where it started', () => {
    expect(fromAccount({ ...base, startFrom: 'b@y.org', chosen: 'a@x.org' })).toBe('a@x.org')
    expect(fromAccount({ ...base, replying: true, threadAccount: 'a@x.org', chosen: 'b@y.org' })).toBe('a@x.org')
    expect(fromAccount({ ...base, threadAccount: 'a@x.org', startFrom: 'b@y.org' })).toBe('a@x.org')
  })
})

describe('a reply from one account\u2019s own mailbox', () => {
  it('names the account in its route, and reads back a thread id with colons whole', () => {
    expect(answerRoute('reply', 'gmail:a@x.example:t:1', 'a@x.example')).toBe('reply@a@x.example:gmail:a@x.example:t:1')
    expect(composeRoute('reply@a@x.example:gmail:a@x.example:t:1')).toEqual({ mode: 'reply', threadId: 'gmail:a@x.example:t:1', account: 'a@x.example' })
    expect(composeRoute(answerRoute('forward', 'gmail:a@x.example:t:1', null))).toEqual({ mode: 'forward', threadId: 'gmail:a@x.example:t:1', account: null })
    expect(composeRoute('new:a@x.example')).toEqual({ mode: 'new', threadId: null, account: 'a@x.example' })
  })

  it('scopes Reply All and Forward too, and reads a route saved before scopes as the whole conversation', () => {
    expect(composeRoute(answerRoute('replyAll', 'gmail:a@x.example:t:1', 'a@x.example'))).toEqual({ mode: 'replyAll', threadId: 'gmail:a@x.example:t:1', account: 'a@x.example' })
    expect(composeRoute(answerRoute('forward', 'gmail:a@x.example:t:1', 'a@x.example'))).toEqual({ mode: 'forward', threadId: 'gmail:a@x.example:t:1', account: 'a@x.example' })
    // An @ in the thread id is not an account.
    expect(composeRoute('replyAll:gmail:a@x.example:t:1')).toEqual({ mode: 'replyAll', threadId: 'gmail:a@x.example:t:1', account: null })
    expect(composeRoute('reply@:t-1')).toEqual({ mode: 'reply', threadId: 't-1', account: null })
    expect(composeRoute('junk@a@x.example:t-1')).toEqual({ mode: 'new', threadId: null, account: null })
  })
})

import { firstName, standInDraft } from './compose'

describe('the stand-in Draft a Reply', () => {
  it('greets by first name and signs with the account’s', () =>
    expect(standInDraft('Rose Mary Smith', 'Jasper Blues')).toBe('Hi Rose,\n\nThanks for your note. I will get back to you shortly.\n\nJasper'))
  it('says "there" for a sender whose name is an address or a handle', () => {
    expect(standInDraft('workdd@example.com', 'Jasper')).toMatch(/^Hi there,/)
    expect(firstName('12345')).toBeNull()
  })
  it('signs with no name rather than inventing one', () => expect(standInDraft('Rose', null)).toMatch(/shortly\.$/))
})
