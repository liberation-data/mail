// A stand-in for the Mail service, for e2e-swipe-stress.mjs (#397): a long inbox of made-up threads in memory, over the
// same HTTP, and nothing sent anywhere. Each change of threads (a swipe's Trash) is kept, as it came, and a thread sent to
// Trash leaves the inbox. Started as `mail-service serve --port <port>` with the database open, so the app finds it as it
// finds a service started in a terminal (service.cjs findRunning), as e2e-service.mjs is.
//
//   GET  /test          what it was asked: { changes: [{ at, threads, change }] }
//   POST /test          { reset: true }: the inbox full again, the changes forgotten
import { createServer } from 'node:http'
import { openSync } from 'node:fs'

const ME = 'ada@example.org'
const COUNT = Number(process.env.MAIL_SWIPE_THREADS ?? 80)
openSync(process.env.MAIL_DB, 'a')

const thread = n => {
  const id = `gmail:${ME}:t:${n}`
  const from = { email: `sender${n}@example.com`, name: `Sender ${n}` }
  const at = new Date(Date.UTC(2026, 0, 1, 9) - n * 3600_000).toISOString()
  const to = [{ email: ME, name: 'Ada' }]
  const subject = `Made-up thread ${n}`
  return {
    id, subject, mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ME, conversation: id,
    latest: { id: `gmail:${ME}:m:${n}`, from, to, at, snippet: 'Made-up mail' },
    messages: [{ id: `gmail:${ME}:m:${n}`, from, to, cc: [], at, snippet: 'Made-up mail', subject, hasAttachments: false, attachments: [], messageId: `<${n}@example.com>` }],
  }
}
let inbox = []
let changes = []
const reset = () => {
  inbox = Array.from({ length: COUNT }, (_, i) => thread(i + 1))
  changes = []
}
reset()

const accounts = () => ({ accounts: [{ id: `gmail:${ME}`, email: ME, name: 'Ada', state: 'signed-in', provider: 'gmail' }], canSignIn: true, signIn: null })
const page = place => ({ me: ME, mine: [ME], threads: place === 'inbox' ? inbox : [], next: null, total: place === 'inbox' ? inbox.length : 0 })

function answer(method, path, query, body) {
  if (path === '/api/ready') return [200, { service: 'mail', ready: true }]
  if (path === '/api/sync/status') return [200, { running: true, stored: inbox.length, accounts: [] }]
  if (path === '/api/accounts') return [200, accounts()]
  if (path === '/api/preferences') return [200, { ownRepliesRead: false, downloadAttachments: 'opened', pictureLookups: false }]
  if (path === '/api/threads') {
    const ids = query.get('ids')?.split(',')
    if (ids) return [200, { ...page('inbox'), threads: inbox.filter(t => ids.includes(t.id)) }]
    return [200, page(query.get('place'))]
  }
  if (path.endsWith('/bodies')) return [200, { messages: [] }]
  if (path === '/api/drafts') return [200, { drafts: [] }]
  if (path === '/api/threads/change' && method === 'POST') {
    const { threads, ...change } = body
    changes.push({ at: Date.now(), threads, change })
    if (JSON.stringify(change).includes('trash')) inbox = inbox.filter(t => !threads.includes(t.id))
    return [200, { failed: [] }]
  }
  if (path === '/test') {
    if (method === 'POST' && body?.reset) reset()
    return [200, { changes }]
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
  const [status, json] = answer(req.method, url.pathname, url.searchParams, text ? JSON.parse(text) : null)
  res.writeHead(status, { 'content-type': 'application/json' }).end(JSON.stringify(json))
}).listen(Number(process.argv.at(-1)), '127.0.0.1')
