import { describe, expect, it, vi } from 'vitest'
import type { Draft } from './drafts'
import { sendMessage } from './source'

const message = { to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', inReplyTo: 'gmail:me@example.com:m:1', sendId: '0b5b1a52-6c6e-4c1f-9f0e-2d8b1c3a4e5f' }
const answer = (status: number, body: unknown) => vi.fn(async () => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } }))

describe('sendMessage', () => {
  it('posts the message as JSON to the service and gives the sent id', async () => {
    const fetcher = answer(200, { id: 'sent1' })
    expect(await sendMessage(message, fetcher)).toEqual({ sent: true, id: 'sent1' })
    const [url, init] = fetcher.mock.calls[0] as unknown as [string, RequestInit]
    expect(url).toBe('/api/send')
    expect(init.method).toBe('POST')
    expect(init.headers).toEqual({ 'Content-Type': 'application/json' })
    expect(JSON.parse(init.body as string)).toEqual(message)
  })

  it('an invitation (#238): its meeting goes with it, and the event the service keeps comes back', async () => {
    const event = { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00', zone: 'Australia/Sydney' }
    const fetcher = answer(200, { id: 'sent2', event: 'gmail:me@example.com:o:0123456789abcdef0123456789abcdef' })
    expect(await sendMessage({ to: message.to, subject: message.subject, text: '', html: '', sendId: message.sendId, event }, fetcher)).toEqual({ sent: true, id: 'sent2', event: 'gmail:me@example.com:o:0123456789abcdef0123456789abcdef' })
    expect(JSON.parse((fetcher.mock.calls[0] as unknown as [string, RequestInit])[1].body as string).event).toEqual(event)
  })

  it('an invitation answered yes or maybe (#289): the event for the calendar app comes back', async () => {
    const calendar = 'imap:me@example.com:i:0123456789abcdef0123456789abcdef'
    const invite = { message: 'imap:me@example.com:m:1', answer: 'accepted' as const }
    expect(await sendMessage({ to: '', subject: '', text: '', html: '', sendId: message.sendId, invite }, answer(200, { id: 'sent3', calendar }))).toEqual({ sent: true, id: 'sent3', calendar })
    // None named (Decline, or the provider's own calendar has it): none given.
    expect(await sendMessage({ to: '', subject: '', text: '', html: '', sendId: message.sendId, invite }, answer(200, { id: 'sent3', calendar: 7 }))).toEqual({ sent: true, id: 'sent3' })
  })

  it("gives the service's reason when it isn't sent", async () => {
    expect(await sendMessage(message, answer(400, { error: 'Add someone to send this to, in To or Cc.' }))).toEqual({ sent: false, error: 'Add someone to send this to, in To or Cc.', uncertain: false })
  })

  it("says when Gmail may have sent it, so it isn't simply sent again", async () => {
    const result = await sendMessage(message, answer(502, { error: "Gmail didn't confirm…", uncertain: true }))
    expect(result).toEqual({ sent: false, error: "Gmail didn't confirm…", uncertain: true })
    // Looked for and not found: the person is asked.
    // Found to have gone before it was changed: the draft the change is kept in.
    const draft = { id: 'd2' } as Draft
    expect(await sendMessage(message, answer(200, { id: 'gm1', already: true, draft }))).toEqual({ sent: true, id: 'gm1', already: true, draft })
    const looked = await sendMessage(message, answer(502, { error: "It isn't in Sent…", uncertain: true, looked: true }))
    expect(looked).toEqual({ sent: false, error: "It isn't in Sent…", uncertain: true, looked: true })
  })

  it('treats a lost connection or a server error with no reason as uncertain, and other answers with no reason plainly', async () => {
    const lost = await sendMessage(message, vi.fn(async () => { throw new TypeError('fetch failed') }))
    expect(lost).toMatchObject({ sent: false, uncertain: true })
    // A server error with no reason (a proxy's, say) may have come after the send: uncertain too.
    const odd = await sendMessage(message, vi.fn(async () => new Response('not json', { status: 500 })))
    expect(odd).toMatchObject({ sent: false, uncertain: true })
    const plain = await sendMessage(message, vi.fn(async () => new Response('not json', { status: 404 })))
    expect(plain).toEqual({ sent: false, error: "The Mail service didn't send it (HTTP 404).", uncertain: false })
  })
})
