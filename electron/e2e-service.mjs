// A stand-in for the Mail service, for e2e-page-dies.mjs: made-up mail in memory, over the same HTTP, and nothing sent
// anywhere. It keeps drafts as the real one does (by revision, none for a message that went) and sends each send id once,
// holding the answer as long as the test says. Started as `mail-service serve --port <port>` with the database open, so
// the app finds it as it finds a service started in a terminal (service.cjs findRunning), and leaves it running.
//
// MAIL_TEST_LETTERS=<n>: so many more messages in the Inbox, each an HTML letter of some 12 KB, for e2e-memory.mjs.
// MAIL_TEST_SECOND_ACCOUNT=<address>: a second account, which can be signed out of, for e2e-page-storage.mjs.
//
//   GET  /test          what it was asked: { sends, drafts }
//   POST /test          { hold }: sends are held from now on (true), or let go (false); { holdSaves }: drafts' saves
import { createServer } from 'node:http'
import { openSync } from 'node:fs'

const ME = 'ada@example.org'
openSync(process.env.MAIL_DB, 'a')

const drafts = new Map()
const gone = new Set()
/** Every request to send, as it came. */
const sends = []
/** What went, by send id: once each. */
const went = new Map()
let hold = false
let waiting = []
let holdSaves = false
let saving = []

const thread = (n, name, subject) => {
  const id = `gmail:${ME}:t:${n}`
  const from = { email: `${name.toLowerCase()}@example.com`, name }
  const at = new Date(Date.UTC(2026, 0, 10 - n, 9)).toISOString()
  const to = [{ email: ME, name: 'Ada' }]
  return {
    id, subject, mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ME, conversation: id,
    latest: { id: `gmail:${ME}:m:${n}`, from, to, at, snippet: 'Made-up mail' },
    messages: [{ id: `gmail:${ME}:m:${n}`, from, to, cc: [], at, snippet: 'Made-up mail', subject, hasAttachments: false, attachments: [], messageId: `<${n}@example.com>` }],
  }
}
const LETTERS = Number(process.env.MAIL_TEST_LETTERS ?? 0)
const THREADS = [thread(1, 'Tess', 'The walk on Saturday'), thread(2, 'Kai', 'Keys for the shed'), thread(3, 'Sam', 'Minutes of the meeting'),
  ...Array.from({ length: LETTERS }, (_, i) => thread(i + 4, `Writer${i % 40}`, `Letter ${i + 1}`))]
const letter = id => {
  const { subject } = THREADS.find(t => t.id === id)
  const part = n => `<tr><td style="padding:12px;background:#f4f1ea"><h2 style="font:600 18px Georgia">Part ${n}</h2><p style="line-height:1.5">${'Some made-up words about the garden and the weather. '.repeat(10)}</p></td></tr>`
  return `<h1>${subject}</h1><table width="100%">${Array.from({ length: 18 }, (_, n) => part(n + 1)).join('')}</table>`
}

const signedIn = [ME, ...(process.env.MAIL_TEST_SECOND_ACCOUNT ? [process.env.MAIL_TEST_SECOND_ACCOUNT] : [])]
const accounts = () => ({ accounts: signedIn.map(email => ({ id: `gmail:${email}`, email, name: email === ME ? 'Ada' : null, state: 'signed-in', provider: 'gmail' })), canSignIn: true, signIn: null })
const page = place => ({ me: ME, mine: [ME], threads: place === 'inbox' ? THREADS : [], next: null, total: place === 'inbox' ? THREADS.length : 0 })

async function send(message) {
  sends.push(message)
  if (message.to.startsWith('refused@')) return [400, { error: 'Nothing was sent: the address was turned down.' }]
  if (went.has(message.sendId)) return [200, { id: went.get(message.sendId), already: true }]
  const id = `gmail:${ME}:m:sent-${went.size + 1}`
  went.set(message.sendId, id)
  if (hold) await new Promise(resolve => waiting.push(resolve))
  if (message.draft) {
    drafts.delete(message.draft)
    gone.add(message.draft)
  }
  return [200, { id }]
}

async function answer(method, path, query, body) {
  if (path === '/api/ready') return [200, { service: 'mail', ready: true }]
  if (path === '/api/sync/status') return [200, { running: true, stored: THREADS.length, accounts: [] }]
  if (path === '/api/accounts') return [200, accounts()]
  // Signing out of the second account: what it would lose is nothing, and it goes.
  if (/^\/api\/accounts\/[^/]+\/drafts$/.test(path)) return [200, { notCopied: 0 }]
  if (path.startsWith('/api/accounts/') && method === 'DELETE') {
    const email = decodeURIComponent(path.slice('/api/accounts/'.length)).replace(/^gmail:/, '')
    if (email === ME || !signedIn.includes(email)) return [404, { error: 'No such account here' }]
    signedIn.splice(signedIn.indexOf(email), 1)
    return [200, { revoked: true }]
  }
  if (path === '/api/preferences') return [200, { ownRepliesRead: false, downloadAttachments: 'opened', pictureLookups: false }]
  if (path === '/api/threads') return [200, page(query.get('place'))]
  if (path.endsWith('/bodies')) {
    const id = decodeURIComponent(path.split('/').at(-2))
    return [200, { messages: LETTERS ? [{ id: id.replace(':t:', ':m:'), text: null, html: letter(id), remoteImages: false, fetched: true }] : [] }]
  }
  if (path === '/api/search') {
    const found = THREADS.filter(t => t.subject.toLowerCase().includes(query.get('q').toLowerCase())).slice(0, Number(query.get('limit')))
    return [200, { hits: found.map(t => ({ thread: t, score: 1, messageId: t.latest.id, passage: null, from: t.latest.from, at: t.latest.at })), next: null }]
  }
  if (path === '/api/drafts') return [200, { drafts: [...drafts.values()] }]
  // Asked before a draft is sent: no other device sent it, and none here was made elsewhere.
  if (/^\/api\/drafts\/[^/]+\/sent$/.test(path)) return [200, { sent: false, message: null }]
  if (path.startsWith('/api/drafts/')) {
    const id = decodeURIComponent(path.slice('/api/drafts/'.length))
    if (method === 'DELETE') return [drafts.delete(id) ? 200 : 404, {}]
    // Anything else asked of one is newer than this stand-in: said so, rather than kept as a draft (#503).
    if (method !== 'PUT' || id.includes('/')) return [404, { error: `The made-up service has no ${method} ${path}` }]
    if (gone.has(id)) return [409, { error: 'Its message was sent.' }]
    if (holdSaves) await new Promise(resolve => saving.push(resolve))
    const kept = drafts.get(id)
    if (!kept || body.rev > kept.rev) drafts.set(id, { ...body, modifiedAt: Date.now() })
    return [200, drafts.get(id)]
  }
  if (path === '/api/send') return send(body)
  if (path === '/test') {
    if (method === 'POST') {
      if ('hold' in body) hold = body.hold
      if (!hold) waiting.splice(0).forEach(go => go())
      if ('holdSaves' in body) holdSaves = body.holdSaves
      if (!holdSaves) saving.splice(0).forEach(go => go())
    }
    return [200, { sends, drafts: [...drafts.values()] }]
  }
  return [404, { error: 'Not in the made-up service' }]
}

createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1')
  if (url.pathname === '/api/events') {
    res.writeHead(200, { 'content-type': 'text/event-stream' })
    return res.write(': here\n\n')
  }
  let text = ''
  for await (const chunk of req) text += chunk
  const [status, json] = await answer(req.method, url.pathname, url.searchParams, text ? JSON.parse(text) : null)
  res.writeHead(status, { 'content-type': 'application/json' }).end(JSON.stringify(json))
}).listen(Number(process.argv.at(-1)), '127.0.0.1')
