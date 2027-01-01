import { describe, expect, it } from 'vitest'
import { TextSelection } from 'prosemirror-state'
import type { EditorState, Transaction } from 'prosemirror-state'
import { undo, undoDepth } from 'prosemirror-history'
import { Fragment } from 'prosemirror-model'
import { editorState, fromPlainText, insertQuotation, toHTML, toPlainText } from '@liberation-data/desk/editor'
import { answeredMessage, answerRoute, appendOriginal, forwardRoute, ownWords, quotedRoute, quoteStart, speaksOfFiles, streamDraft, replySubject, replyRecipients, composeRoute, fromAccount, newMessageRoute, quotedOriginal, startingBody, withoutText, answersFrom, fromChoices } from './compose'
import { addPeople } from './data'
import type { Message, Thread } from './data'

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

  it('is empty for a forward whose text its server no longer gives, but not for a message that has none', () => {
    const only = (body: string) => ({ ...thread, messages: [{ ...thread.messages[0]!, body, bodyless: true }] }) as Thread
    expect(quotedOriginal('forward', only('Are you'), date)).toBe('')
    expect(quotedOriginal('forward', only(''), date)).toContain('> Subject: Saturday')
    expect(quotedOriginal('reply', only('Are you'), date)).toContain('> Are you')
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
    insertQuotation('Bring lights.\n> Is it dark at 6?\n- pump\n- snacks')(at, (tr: Transaction) => (next = at.apply(tr)))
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

  it('an answer begun in Junk says so, whatever else its route comes to say (#850)', () => {
    for (const account of [null, 'me@x.example']) {
      for (const mode of ['reply', 'replyAll', 'forward'] as const) {
        const route = answerRoute(mode, 'gmail:me@x.example:t1', account, true)
        const junk = { mode, threadId: 'gmail:me@x.example:t1', account, junk: true }
        expect(composeRoute(route)).toEqual(junk)
        const named = forwardRoute(route, { id: 'm1' })
        expect(composeRoute(withoutText(named))).toEqual({ ...junk, message: 'm1', without: true })
        if (mode !== 'forward') expect(quotedRoute(named)).toBe(route)
      }
    }
  })

  it('a reply names the message it is still to quote, and once it has it is as it was first opened (#140)', () => {
    for (const mode of ['reply', 'replyAll'] as const) for (const account of ['me@x.example', null]) {
      const first = answerRoute(mode, 'gmail:me@x.example:t1', account)
      expect(composeRoute(withoutText(first))).toEqual({ mode, threadId: 'gmail:me@x.example:t1', account, without: true })
      const kept = withoutText(forwardRoute(first, { id: 'm1', messageId: '<a:b$&+@mail.example>' }))
      expect(composeRoute(kept)).toEqual({ mode, threadId: 'gmail:me@x.example:t1', account, message: '<a:b$&+@mail.example>', without: true })
      expect(quotedRoute(kept)).toBe(first)
      expect(quotedRoute(first)).toBe(first)
    }
  })

  it('a forward names its message, whatever its Message-ID holds, and round-trips', () => {
    const route = forwardRoute(answerRoute('forward', 'gmail:me@x.example:t1', 'me@x.example'), { id: 'm1', messageId: '<a:b$&@mail.example>' })
    expect(composeRoute(route)).toEqual({ mode: 'forward', threadId: 'gmail:me@x.example:t1', account: 'me@x.example', message: '<a:b$&@mail.example>' })
    expect(forwardRoute(route, { id: 'm1', messageId: '<a:b$&@mail.example>' })).toBe(route)
    // One whose text isn't in its draft says so, until it names its message again.
    expect(composeRoute(withoutText(route))).toEqual({ ...composeRoute(route), without: true })
    expect(forwardRoute(withoutText(route), { id: 'm1', messageId: '<a:b$&@mail.example>' })).toBe(route)
    expect(withoutText(withoutText(route))).toBe(withoutText(route))
    expect(composeRoute(withoutText('forward@me@x.example:gmail:t1'))).toEqual({ mode: 'forward', threadId: 'gmail:t1', account: 'me@x.example', without: true })
    expect(composeRoute(forwardRoute('forward:t1', { id: 'gmail:m1' }))).toEqual({ mode: 'forward', threadId: 't1', account: null, message: 'gmail:m1' })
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
  // `to` is everyone it went to, To and Cc together, as the store has it; `cc` says which were Cc.
  const msg = (from: string, to: string[], cc: string[] = [], replyTo?: string[]) =>
    ({ id: from + to.join() + cc.join(), from, to: [...to, ...cc], ...(cc.length ? { cc } : {}), ...(replyTo ? { replyTo } : {}), at: '2026-12-15T09:00:00Z', body: '' })
  const of = (...messages: ReturnType<typeof msg>[]) => ({ ...thread, messages }) as unknown as Thread
  const TESS = 'tess@harbourside.example'
  const PRIYA = 'priya@northwind.example'
  const NOAH = 'noah@northwind.example'
  const LENA = 'lena.vos@example.net'

  it('replies to the sender of the newest message', () => {
    expect(replyRecipients('reply', of(msg('tess', ['me'])))).toEqual({ to: TESS, cc: '' })
  })

  it("replies to the other person when the newest message is your own, even one that went only to you", () => {
    expect(replyRecipients('reply', of(msg('tess', ['me']), msg('me', ['me'])))).toEqual({ to: TESS, cc: '' })
  })

  it('adds everyone the answered message went to for Reply all, never you, each once', () => {
    expect(replyRecipients('replyAll', of(msg('tess', ['me', 'priya', 'tess'])))).toEqual({ to: `${TESS}, ${PRIYA}`, cc: '' })
  })

  it('keeps the Cc people in Cc for Reply all: To has the sender and the To people (#272)', () => {
    expect(replyRecipients('replyAll', of(msg('tess', ['me', 'priya'], ['noah', 'lena'])))).toEqual({ to: `${TESS}, ${PRIYA}`, cc: `${NOAH}, ${LENA}` })
  })

  it('leaves you out of Cc when you were Cc, and out of To when you were in To (#272)', () => {
    expect(replyRecipients('replyAll', of(msg('tess', ['priya'], ['me', 'noah'])))).toEqual({ to: `${TESS}, ${PRIYA}`, cc: NOAH })
    expect(replyRecipients('replyAll', of(msg('tess', ['me'], ['noah'])))).toEqual({ to: TESS, cc: NOAH })
  })

  it('sends Reply and Reply all to the Reply-To in place of the sender, as RFC 5322 says (#272)', () => {
    const listed = of(msg('tess', ['me', 'priya'], ['noah'], ['lena']))
    expect(replyRecipients('replyAll', listed)).toEqual({ to: `${LENA}, ${PRIYA}`, cc: NOAH })
    expect(replyRecipients('reply', listed)).toEqual({ to: LENA, cc: '' })
    // Several Reply-To addresses all get it; yours among them doesn't.
    expect(replyRecipients('reply', of(msg('tess', ['me'], [], ['lena', 'me', 'noah'])))).toEqual({ to: `${LENA}, ${NOAH}`, cc: '' })
    // A Reply-To of yours alone goes to the sender, for Reply and for Reply all.
    expect(replyRecipients('reply', of(msg('tess', ['priya'], [], ['me'])))).toEqual({ to: TESS, cc: '' })
    expect(replyRecipients('replyAll', of(msg('tess', ['priya'], [], ['me'])))).toEqual({ to: `${TESS}, ${PRIYA}`, cc: '' })
  })

  it('puts no one in both: someone in To and Cc, or the sender Cc\'d too, stays in To (#272)', () => {
    expect(replyRecipients('replyAll', of(msg('tess', ['priya', 'noah'], ['tess', 'lena'])))).toEqual({ to: `${TESS}, ${PRIYA}, ${NOAH}`, cc: LENA })
    // Real mail's header says who was in To: one in both its To and its Cc is in To. Its people's ids are their addresses.
    addPeople([TESS, PRIYA, LENA].map(email => ({ id: email, name: email, email, hue: 0 })))
    const both = { ...msg(TESS, [PRIYA], [PRIYA, LENA]), to: [PRIYA, LENA], header: { to: [{ email: 'Priya@Northwind.example' }], cc: [{ email: PRIYA }, { email: LENA }] } }
    expect(replyRecipients('replyAll', of(both))).toEqual({ to: `${TESS}, ${PRIYA}`, cc: LENA })
    // Two of your own addresses (an alias) are both you: neither is anywhere.
    expect(replyRecipients('replyAll', of(msg('tess', ['me', 'priya'], ['me'])))).toEqual({ to: `${TESS}, ${PRIYA}`, cc: '' })
  })

  it('goes to whoever your newest message went to in a thread of your own', () => {
    expect(replyRecipients('reply', of(msg('me', ['tess'])))).toEqual({ to: TESS, cc: '' })
  })

  it('replies all to your own sent message with its To in To and its Cc in Cc; plain Reply as before, all in To (#272)', () => {
    const own = of(msg('me', ['tess', 'priya'], ['noah']))
    expect(replyRecipients('replyAll', own)).toEqual({ to: `${TESS}, ${PRIYA}`, cc: NOAH })
    expect(replyRecipients('reply', own)).toEqual({ to: `${TESS}, ${PRIYA}, ${NOAH}`, cc: '' })
  })

  it('leaves To and Cc empty for a forward, a new message, or no thread', () => {
    const none = { to: '', cc: '' }
    expect(replyRecipients('forward', of(msg('tess', ['me'], ['noah'])))).toEqual(none)
    expect(replyRecipients('new', of(msg('tess', ['me'])))).toEqual(none)
    expect(replyRecipients('reply', null)).toEqual(none)
    expect(replyRecipients('replyAll', null)).toEqual(none)
  })

  // Every case, Reply and Reply all, as Apple Mail answers it: [what, thread, Reply, Reply all] (To, Cc). One in both
  // To and Cc needs real mail's header to say so: above.
  const cases: [string, ReturnType<typeof msg>[], [string, string], [string, string]][] = [
    ['you in To', [msg('tess', ['me', 'priya'], ['noah'])], [TESS, ''], [`${TESS}, ${PRIYA}`, NOAH]],
    ['you in Cc', [msg('tess', ['priya'], ['me', 'noah'])], [TESS, ''], [`${TESS}, ${PRIYA}`, NOAH]],
    ['you in both', [msg('tess', ['me', 'priya'], ['me'])], [TESS, ''], [`${TESS}, ${PRIYA}`, '']],
    ['you in neither (Bcc)', [msg('tess', ['priya'], ['noah'])], [TESS, ''], [`${TESS}, ${PRIYA}`, NOAH]],
    ['someone twice in To', [msg('tess', ['priya', 'me', 'priya'])], [TESS, ''], [`${TESS}, ${PRIYA}`, '']],
    ['the sender Cc\'d to themselves', [msg('tess', ['me'], ['tess'])], [TESS, ''], [TESS, '']],
    ['Reply-To someone else', [msg('tess', ['me', 'priya'], ['noah'], ['lena'])], [LENA, ''], [`${LENA}, ${PRIYA}`, NOAH]],
    ['Reply-To only you', [msg('tess', ['me', 'priya'], ['noah'], ['me'])], [TESS, ''], [`${TESS}, ${PRIYA}`, NOAH]],
    ['Reply-To you and another', [msg('tess', ['me'], [], ['me', 'lena'])], [LENA, ''], [LENA, '']],
    ['Reply-To the sender', [msg('tess', ['me'], ['noah'], ['tess'])], [TESS, ''], [TESS, NOAH]],
    ['Reply-To someone in Cc', [msg('tess', ['me'], ['noah'], ['noah'])], [NOAH, ''], [NOAH, '']],
    ['Reply-To someone in To', [msg('tess', ['me', 'priya'], [], ['priya'])], [PRIYA, ''], [PRIYA, '']],
    ['Reply-To twice', [msg('tess', ['me'], [], ['lena', 'lena'])], [LENA, ''], [LENA, '']],
    ['your later reply adding people', [msg('tess', ['me']), msg('me', ['tess', 'priya'], ['noah'])], [TESS, ''], [`${TESS}, ${PRIYA}`, NOAH]],
    ['your later reply to a Reply-To', [msg('tess', ['me'], [], ['lena']), msg('me', ['lena'], ['noah'])], [LENA, ''], [LENA, NOAH]],
    ['your later reply moving one from Cc to To', [msg('tess', ['me'], ['priya']), msg('me', ['tess', 'priya'])], [TESS, ''], [`${TESS}, ${PRIYA}`, '']],
    ['a thread of your own', [msg('me', ['tess'], ['noah'])], [`${TESS}, ${NOAH}`, ''], [TESS, NOAH]],
    ['a thread of your own, to you only', [msg('me', ['me'])], ['', ''], ['', '']],
  ]
  it.each(cases)('%s', (_, messages, [replyTo, replyCc], [allTo, allCc]) => {
    expect(replyRecipients('reply', of(...messages))).toEqual({ to: replyTo, cc: replyCc })
    expect(replyRecipients('replyAll', of(...messages))).toEqual({ to: allTo, cc: allCc })
  })
})

describe('replyRecipients on real mail', () => {
  const msg = (from: string, to: string[], cc: string[] = []) => ({ id: from + to.join(), from, to: [...to, ...cc], ...(cc.length ? { cc } : {}), at: '2026-12-15T09:00:00Z', body: '' })
  const of = (...messages: ReturnType<typeof msg>[]) => ({ ...thread, messages }) as unknown as Thread
  addPeople([{ id: 'unknown', name: 'Unknown sender', email: '', hue: 0 }])

  it('leaves To empty when the newest message from someone else has no address, rather than answering an older one', () => {
    expect(replyRecipients('reply', of(msg('tess', ['me']), msg('unknown', ['me'])))).toEqual({ to: '', cc: '' })
  })

  it('leaves To empty in a thread of your own messages that named no one', () => {
    expect(replyRecipients('reply', of(msg('me', ['me']), msg('me', ['me'])))).toEqual({ to: '', cc: '' })
    expect(replyRecipients('replyAll', of(msg('me', ['me'])))).toEqual({ to: '', cc: '' })
  })

  it('keeps, for Reply all, the people your own later message added, in To or Cc as it had them', () => {
    expect(replyRecipients('replyAll', of(msg('tess', ['me']), msg('me', ['tess', 'priya'])))).toEqual({
      to: 'tess@harbourside.example, priya@northwind.example', cc: '',
    })
    expect(replyRecipients('replyAll', of(msg('tess', ['me'], ['priya']), msg('me', ['tess', 'priya'], ['noah'])))).toEqual({
      to: 'tess@harbourside.example, priya@northwind.example', cc: 'noah@northwind.example',
    })
    expect(replyRecipients('reply', of(msg('tess', ['me']), msg('me', ['tess', 'priya'])))).toEqual({ to: 'tess@harbourside.example', cc: '' })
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

describe('From’s addresses (#275)', () => {
  const ada = { email: 'ada@x.org', provider: 'gmail' as const, aliases: ['ada.l@x.net', 'shop@x.net'], sendsAs: ['boss@x.org'] }
  const bob = { email: 'bob@y.org', provider: 'imap' as const, aliases: ['b@y.org'] }
  const mo = { email: 'mo@z.org', provider: 'microsoft' as const, aliases: ['m@z.org'] }
  it('are each account’s own and its aliases, then someone else’s after them all; a Microsoft account’s aliases aren’t offered', () => {
    expect(fromChoices([ada, bob, mo], null).map(c => `${c.account} ${c.address}${c.theirs ? ' theirs' : ''}`)).toEqual([
      'ada@x.org ada@x.org', 'ada@x.org ada.l@x.net', 'ada@x.org shop@x.net', 'bob@y.org bob@y.org', 'bob@y.org b@y.org', 'mo@z.org mo@z.org', 'ada@x.org boss@x.org theirs',
    ])
    expect(fromChoices([ada, bob], 'bob@y.org').map(c => c.address)).toEqual(['bob@y.org', 'b@y.org'])
    // Someone else's to Gmail, but another account of the person's, though it can't send now.
    const boss = { email: 'boss@x.org', provider: 'gmail' as const }
    expect(fromChoices([ada], null, [ada, boss]).at(-1)).toEqual({ account: 'ada@x.org', address: 'boss@x.org', theirs: false })
    // A service from before gives neither.
    expect(fromChoices([{ email: 'old@x.org' }], null)).toEqual([{ account: 'old@x.org', address: 'old@x.org', theirs: false }])
  })
  it('of two accounts at one address are each its own, by what each is called (#840)', () => {
    const imap = { email: 'ada@x.org', handle: 'ada@x.org/imap', provider: 'imap' as const }
    expect(fromChoices([ada, imap], null).filter(c => c.address === 'ada@x.org').map(c => c.account)).toEqual(['ada@x.org', 'ada@x.org/imap'])
    expect(fromChoices([ada, imap], 'ada@x.org/imap')).toEqual([{ account: 'ada@x.org/imap', address: 'ada@x.org', theirs: false }])
  })
  it('a reply starts from the first the message was sent to, To before Cc, and never from someone else’s', () => {
    const choices = fromChoices([ada], 'ada@x.org')
    const sentTo = (to: string[], cc: string[] = []) => ({ header: { to: to.map(email => ({ email })), cc: cc.map(email => ({ email })) } }) as unknown as Message
    expect(answersFrom(sentTo(['tess@x.com', 'Shop@x.net', 'ada.l@x.net']), choices)).toBe('shop@x.net')
    expect(answersFrom(sentTo(['ada@x.org'], ['shop@x.net']), choices)).toBe('ada@x.org')
    expect(answersFrom(sentTo(['tess@x.com'], ['ada.l@x.net']), choices)).toBe('ada.l@x.net')
    expect(answersFrom(sentTo(['boss@x.org']), choices)).toBeNull()
    expect(answersFrom(undefined, choices)).toBeNull()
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

describe('Draft a Reply (streamDraft) writes only its own draft (#5)', () => {
  const quoted = 'On Monday, Tess wrote:\n> Are you in?'
  /** An editor's state, written to as its view is; it starts as Compose's does, an empty line above the quote. */
  const editor = (above: boolean = true) => {
    const empty = fromPlainText('')
    let state: EditorState = editorState(empty.type.create(null, (above ? empty.content : Fragment.empty).append(fromPlainText(quoted).content)))
    return {
      get state() {
        return state
      },
      dispatch: (tr: Transaction) => void (state = state.apply(tr)),
      updateState: (next: EditorState) => void (state = next),
    }
  }
  const type = (t: { state: EditorState; dispatch(tr: Transaction): void }, at: number, text: string) =>
    t.dispatch(t.state.tr.insertText(text, at))
  const draft = (t: Parameters<typeof streamDraft>[0], text: string, steps = 4) => {
    const writing = streamDraft(t)
    for (let i = 1; i < steps; i++) writing.show(text.slice(0, Math.ceil((text.length * i) / steps)))
    writing.finish(text)
  }
  const html = (t: { state: EditorState }) => toHTML(t.state.doc)
  const undoOnce = (t: { state: EditorState; dispatch(tr: Transaction): void }) => undo(t.state, tr => t.dispatch(tr))

  it('starts from what Compose starts with', () => {
    expect(toHTML(editor().state.doc)).toBe(startingBody('', quoted).html)
  })

  it('fills the empty line above the quote, leaving the quote', () => {
    const t = editor()
    draft(t, 'Hi Tess,\n\nYes.')
    expect(html(t)).toBe('<p>Hi Tess,</p><p>Yes.</p><p>On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>')
  })

  it('keeps what was typed above the quote, putting the draft after it', () => {
    const t = editor()
    type(t, 1, 'Quick one:')
    draft(t, 'Yes.')
    expect(html(t)).toBe('<p>Quick one:</p><p>Yes.</p><p>On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>')
  })

  it('keeps edits made inside the quote', () => {
    const t = editor()
    // Inside the quote's paragraph: past the "wrote:" line, into the blockquote and its paragraph.
    const inQuote = quoteStart(t.state.doc) + t.state.doc.child(1).nodeSize + 2
    type(t, inQuote, 'really, ')
    const before = toPlainText(t.state.doc)
    expect(before).toContain('really, ')
    draft(t, 'Yes.')
    expect(toPlainText(t.state.doc)).toBe('Yes.\n\n' + before.trimStart())
  })

  it('on Draft Again replaces only the earlier draft (edits to it too), keeping typed text before and after it', () => {
    const t = editor()
    type(t, 1, 'Quick one:')
    draft(t, 'First draft.')
    // Edit the draft, and type a line of one's own between it and the quote.
    type(t, t.state.doc.child(0).nodeSize + 1, 'Edited ')
    const afterDraft = t.state.doc.child(0).nodeSize + t.state.doc.child(1).nodeSize
    t.dispatch(t.state.tr.insert(afterDraft, fromPlainText('PS: bring lights.').content))
    draft(t, 'Second draft.')
    expect(html(t)).toBe(
      '<p>Quick one:</p><p>Second draft.</p><p>PS: bring lights.</p><p>On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>',
    )
  })

  it('takes the whole draft back with one Undo, leaving what was there before', () => {
    const t = editor()
    type(t, 1, 'Quick one:')
    const typed = html(t)
    draft(t, 'Hi Tess,\n\nYes, count me in.', 12)
    expect(html(t)).not.toBe(typed)
    expect(undoOnce(t)).toBe(true)
    expect(html(t)).toBe(typed)
  })

  it('on Draft Again, one Undo brings the earlier draft back', () => {
    const t = editor()
    draft(t, 'First draft.')
    const first = html(t)
    draft(t, 'Second draft.')
    undoOnce(t)
    expect(html(t)).toBe(first)
  })

  it('adds one undo step for the whole draft, however many chunks stream in', () => {
    const t = editor()
    type(t, 1, 'Hi')
    const depth = undoDepth(t.state)
    const writing = streamDraft(t)
    for (let i = 1; i <= 40; i++) {
      writing.show('word '.repeat(i))
      expect(undoDepth(t.state)).toBe(depth)
    }
    writing.finish('word '.repeat(41))
    expect(undoDepth(t.state)).toBe(depth + 1)
    // What is typed next is a step of its own.
    type(t, 1, '!')
    expect(undoDepth(t.state)).toBe(depth + 2)
  })

  it('stops when the person types inside the draft while it streams, keeping what is there', () => {
    const t = editor()
    const writing = streamDraft(t)
    expect(writing.show('Hi Tess,\n\nYes')).toBe(true)
    // Into the draft's first line, after "Hi".
    type(t, 3, ' there')
    const taken = html(t)
    expect(taken).toBe('<p>Hi there Tess,</p><p>Yes</p><p>On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>')
    expect(writing.show('Hi Tess,\n\nYes, count')).toBe(false)
    expect(writing.finish('Hi Tess,\n\nYes, count me in.')).toBe(false)
    expect(html(t)).toBe(taken)
  })

  it('stops when the person deletes the whole draft while it streams', () => {
    const t = editor()
    const writing = streamDraft(t)
    writing.show('Hi Tess,\n\nYes')
    const quoteAt = quoteStart(t.state.doc)
    t.dispatch(t.state.tr.delete(0, quoteAt))
    const left = html(t)
    expect(writing.finish('Hi Tess,\n\nYes, count me in.')).toBe(false)
    expect(html(t)).toBe(left)
  })

  it('keeps typing outside the draft while it streams, and Undo takes back the draft first, then the typing', () => {
    const t = editor()
    type(t, 1, 'Quick one:')
    const typed = html(t)
    const writing = streamDraft(t)
    expect(writing.show('Hi Tess,\n\nYes')).toBe(true)
    // Into the quote, while the draft streams.
    const inQuote = quoteStart(t.state.doc) + t.state.doc.child(t.state.doc.childCount - 2).nodeSize + 2
    type(t, inQuote, 'really, ')
    expect(writing.show('Hi Tess,\n\nYes, count')).toBe(true)
    expect(writing.finish('Hi Tess,\n\nYes, count me in.')).toBe(true)
    expect(html(t)).toBe('<p>Quick one:</p><p>Hi Tess,</p><p>Yes, count me in.</p><p>On Monday, Tess wrote:</p><blockquote><p>really, Are you in?</p></blockquote>')
    undoOnce(t)
    expect(html(t)).toBe('<p>Quick one:</p><p>On Monday, Tess wrote:</p><blockquote><p>really, Are you in?</p></blockquote>')
    undoOnce(t)
    expect(html(t)).toBe(typed)
  })

  it('does not stop for typing right before or right after the draft', () => {
    const t = editor()
    type(t, 1, 'Quick one:')
    const writing = streamDraft(t)
    expect(writing.show('Hi Tess,\n\nYes')).toBe(true)
    // The end of the line above the draft, and the start of the line below it (the quote's).
    type(t, t.state.doc.child(0).nodeSize - 1, ' ok')
    expect(writing.show('Hi Tess,\n\nYes, count')).toBe(true)
    const below = t.state.doc.child(0).nodeSize + t.state.doc.child(1).nodeSize + t.state.doc.child(2).nodeSize + 1
    type(t, below, '(re) ')
    expect(writing.finish('Hi Tess,\n\nYes, count me in.')).toBe(true)
    expect(html(t)).toBe('<p>Quick one: ok</p><p>Hi Tess,</p><p>Yes, count me in.</p><p>(re) On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>')
  })

  it('keeps a quote that arrives while the draft streams below it', () => {
    const empty = fromPlainText('')
    let state: EditorState = editorState(empty)
    const t = { get state() { return state }, dispatch: (tr: Transaction) => void (state = state.apply(tr)), updateState: (s: EditorState) => void (state = s) }
    const writing = streamDraft(t)
    writing.show('Hi')
    t.dispatch(appendOriginal(t.state, quoted))
    expect(writing.finish('Hi Tess.')).toBe(true)
    expect(html(t)).toBe('<p>Hi Tess.</p><p>On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>')
  })

  it('writes the draft before a quote with no line above it', () => {
    const t = editor(false)
    draft(t, 'Yes.')
    expect(html(t)).toBe('<p>Yes.</p><p>On Monday, Tess wrote:</p><blockquote><p>Are you in?</p></blockquote>')
  })
  it('writes a draft of blank lines and HTML-like text as text, not markup', () => {
    const t = editor()
    draft(t, 'Hi <b>Tess</b> & co,\n\n\n\n<script>x</script>')
    expect(html(t)).toContain('&lt;b&gt;Tess&lt;/b&gt; &amp; co,')
    expect(html(t)).toContain('&lt;script&gt;')
    expect(html(t)).not.toContain('<script>')
    expect(html(t)).toContain('<blockquote><p>Are you in?</p></blockquote>')
  })

  it('writes a draft of no text, and one Undo brings back the empty line', () => {
    const t = editor()
    const start = html(t)
    draft(t, '')
    expect(html(t)).toContain('<blockquote><p>Are you in?</p></blockquote>')
    undoOnce(t)
    expect(html(t)).toBe(start)
  })

  it('drafts into a reply with no quote (Reply All / Forward before the original loads)', () => {
    const empty = fromPlainText('')
    let state: EditorState = editorState(empty)
    const t = { get state() { return state }, dispatch: (tr: Transaction) => void (state = state.apply(tr)), updateState: (s: EditorState) => void (state = s) }
    type(t, 1, 'Typed')
    draft(t, 'Yes.')
    expect(html(t)).toBe('<p>Typed</p><p>Yes.</p>')
    draft(t, 'No.')
    expect(html(t)).toBe('<p>Typed</p><p>No.</p>')
  })
})

describe('whether a message says something is attached', () => {
  const words = (text: string) => ownWords(fromPlainText(text))

  it('reads the person’s own words, wherever they are among the quotes, not the quotes, whose they are, or a signature', () => {
    expect(words('Hi\n> attached\nSee below\n\nOn Mon, Tess Attachment wrote:\n> The form is attached.')).toBe('Hi\nSee below')
    expect(words('Hi\n\nBegin forwarded message:\n\n> The form is attached.')).not.toMatch(/forwarded|attached/)
    expect(words('Hi\n\n-- \nAttached Homes Ltd')).not.toContain('Attached')
    // A line of one's own that leads in to a quote stays.
    expect(words('I attach the form, as you asked:\n> Send the form')).toContain('attach')
    expect(words('- the plan, attached')).toContain('attached')
  })

  it.each(['The lease is attached.', 'ATTACHED: the plan', 'See the attachments', 'I attach it', 'Please find enclosed', 'I’m attaching both', 'attached\nplan', 'attached to this email', 'Attached to this message is the plan', 'See the plan.pdf attached', 'It’s attached.See you', 'attached: plan.pdf'])('%s: yes', text => expect(speaksOfFiles(text)).toBe(true))
  it.each(['', 'See you Saturday', 'A military attaché', 'unattached', 'attachées', 'reattached', 'attach_file', 'disclosed', 'I’m attached to the old house', 'Is the shed attached to it?', 'Look at attachment.pdf', 'It’s in lease-attached.docx', 'https://example.org/docs/attachment/3'])('%s: no', text => expect(speaksOfFiles(text)).toBe(false))
  it('a long run without a space is looked through at once', () => {
    const from = performance.now()
    expect(speaksOfFiles(`${'不'.repeat(40_000)} attached`)).toBe(true)
    expect(performance.now() - from).toBeLessThan(1000)
  })
})
