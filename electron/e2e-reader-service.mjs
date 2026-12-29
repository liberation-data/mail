// A stand-in for the Mail service, for e2e-reader-stress.mjs (#520): an inbox of made-up newsletters, each a heavy HTML
// message (nested tables, 80 pictures, some large), over the same HTTP, and nothing sent anywhere. Each newsletter's
// pictures come slowly, as a mail server's and the web's do: the ones it carries (`cid:`, served as the real service
// serves them, /api/attachments/<id>/content) and the ones from the web (`data-remote-src`, as the real service leaves
// them for Load images), from this same stand-in on 127.0.0.1, so a picture "from the web" never leaves the computer.
// Started as `mail-service serve --port <port>` with the database open, so the app finds it as it finds a service
// started in a terminal (service.cjs findRunning), as e2e-swipe-service.mjs is.
//
//   MAIL_READER_THREADS   how many newsletters (12)
//   MAIL_READER_DELAY_MS  the longest a picture waits before it comes (2500): each waits its own share of it
import { createServer } from 'node:http'
import { openSync } from 'node:fs'
import { deflateSync } from 'node:zlib'

const ME = 'ada@example.org'
const COUNT = Number(process.env.MAIL_READER_THREADS ?? 12)
const DELAY = Number(process.env.MAIL_READER_DELAY_MS ?? 2500)
const PORT = Number(process.argv.at(-1))
openSync(process.env.MAIL_DB, 'a')

/** A PNG of [w]×[h] noise: no two pixels alike, so it compresses little and costs its size to decode. */
function png(w, h, seed) {
  const crc = buf => {
    let c = ~0
    for (const b of buf) {
      c ^= b
      for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (0xedb88320 & -(c & 1))
    }
    return ~c >>> 0
  }
  const chunk = (type, data) => {
    const len = Buffer.alloc(4)
    len.writeUInt32BE(data.length)
    const td = Buffer.concat([Buffer.from(type), data])
    const c = Buffer.alloc(4)
    c.writeUInt32BE(crc(td))
    return Buffer.concat([len, td, c])
  }
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(w, 0)
  ihdr.writeUInt32BE(h, 4)
  ihdr[8] = 8
  ihdr[9] = 2 // RGB
  const raw = Buffer.alloc((w * 3 + 1) * h)
  let x = seed * 2654435761 >>> 0
  for (let i = 0; i < raw.length; i++) {
    if (i % (w * 3 + 1) === 0) continue // filter byte: none
    x ^= x << 13; x ^= x >>> 17; x ^= x << 5
    raw[i] = x & 0xff
  }
  return Buffer.concat([Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]), chunk('IHDR', ihdr), chunk('IDAT', deflateSync(raw, { level: 1 })), chunk('IEND', Buffer.alloc(0))])
}

/** Picture [i] of a newsletter: every tenth large (1600×1000), the rest 600×300. Made once. */
const PICTURES = 80
const CARRIED = 8
const made = new Map()
const picture = i => {
  const key = i % 10 === 0 ? 'large' : `small${i % 4}`
  if (!made.has(key)) made.set(key, i % 10 === 0 ? png(1600, 1000, 7) : png(600, 300, (i % 4) + 1))
  return made.get(key)
}
/** When picture [i] comes, after it is asked for: spread over DELAY, so they keep arriving while the message is read. */
const delayOf = i => Math.round(((i * 37) % PICTURES) / PICTURES * DELAY)

/** Newsletter [n]'s HTML as the real service gives it: its own pictures served here, the web's left for Load images. */
function newsletter(n) {
  const cells = Array.from({ length: PICTURES }, (_, i) => {
    const size = i % 10 === 0 ? 'width="560" height="350"' : 'width="270" height="135"'
    const src = i < CARRIED ? `src="/api/attachments/n${n}-p${i}/content"` : `data-remote-src="http://127.0.0.1:${PORT}/remote/n${n}/p${i}.png"`
    const pic = `<img ${src} ${size} alt="Picture ${i + 1}" style="display:block;border:0;outline:none;width:100%;max-width:${i % 10 === 0 ? 560 : 270}px;height:auto">`
    const words = `<p style="margin:8px 0 0;font:14px/20px Helvetica,Arial,sans-serif;color:#333333">Item ${i + 1} of made-up newsletter ${n}: ${'words about nothing in particular, '.repeat(6)}</p>`
    return i % 10 === 0
      ? `<tr><td colspan="2" style="padding:12px"><table role="presentation" width="100%" cellpadding="0" cellspacing="0"><tr><td>${pic}${words}</td></tr></table></td></tr>`
      : `<td width="50%" valign="top" style="padding:12px"><table role="presentation" width="100%" cellpadding="0" cellspacing="0"><tr><td>${pic}${words}<a href="https://example.com/${n}/${i}" style="color:#0a63d1">Read more</a></td></tr></table></td>`
  })
  // Cells two to a row, the large ones a row of their own.
  const rows = []
  let open = []
  for (const c of cells) {
    if (c.startsWith('<tr>')) {
      if (open.length) rows.push(`<tr>${open.join('')}</tr>`), (open = [])
      rows.push(c)
    } else if (open.push(c) === 2) rows.push(`<tr>${open.join('')}</tr>`), (open = [])
  }
  if (open.length) rows.push(`<tr>${open.join('')}</tr>`)
  const style = `<style>.wrap{background:#f4f4f4} .inner{background:#fff} @media (max-width:600px){.inner{width:100%!important}} td a{text-decoration:none}</style>`
  return `${style}<table role="presentation" class="wrap" width="100%" cellpadding="0" cellspacing="0" border="0"><tr><td align="center"><table role="presentation" class="inner" width="600" cellpadding="0" cellspacing="0" border="0" style="width:600px"><tr><td style="padding:24px;font:bold 24px Helvetica,Arial,sans-serif">Made-up newsletter ${n}</td></tr>${rows.join('')}<tr><td style="padding:24px;font:12px Helvetica,Arial,sans-serif;color:#999">You get this made-up mail because nobody signed up.</td></tr></table></td></tr></table>`
}

const thread = n => {
  const id = `gmail:${ME}:t:${n}`
  const from = { email: `news${n}@example.com`, name: `Newsletter ${n}` }
  const at = new Date(Date.UTC(2026, 0, 1, 9) - n * 3600_000).toISOString()
  const to = [{ email: ME, name: 'Ada' }]
  const subject = `Made-up newsletter ${n}`
  const m = { id: `gmail:${ME}:m:${n}`, from, to, cc: [], at, snippet: 'Made-up news', subject, hasAttachments: false, attachments: [], messageId: `<${n}@example.com>` }
  return { id, subject, mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ME, conversation: id, latest: { id: m.id, from, to, at, snippet: m.snippet }, messages: [m] }
}
const inbox = Array.from({ length: COUNT }, (_, i) => thread(i + 1))
/** Pictures asked for, by path: GET /test. */
let asked = []

const accounts = () => ({ accounts: [{ id: `gmail:${ME}`, email: ME, name: 'Ada', state: 'signed-in', provider: 'gmail' }], canSignIn: true, signIn: null })
const page = place => ({ me: ME, mine: [ME], threads: place === 'inbox' ? inbox : [], next: null, total: place === 'inbox' ? inbox.length : 0 })

function answer(method, path, query) {
  if (path === '/api/ready') return [200, { service: 'mail', ready: true }]
  if (path === '/api/sync/status') return [200, { running: true, stored: inbox.length, accounts: [] }]
  if (path === '/api/accounts') return [200, accounts()]
  if (path === '/api/preferences') return [200, { ownRepliesRead: false, downloadAttachments: 'opened', pictureLookups: false }]
  if (path === '/api/threads') {
    const ids = query.get('ids')?.split(',')
    if (ids) return [200, { ...page('inbox'), threads: inbox.filter(t => ids.includes(t.id)) }]
    return [200, page(query.get('place'))]
  }
  const bodies = /^\/api\/threads\/([^/]+)\/bodies$/.exec(path)
  if (bodies) {
    const t = inbox.find(t => t.id === decodeURIComponent(bodies[1]))
    const n = Number(t?.id.split(':').at(-1))
    return [200, { thread: t?.id, messages: t ? [{ id: t.messages[0].id, text: 'Made-up news', html: newsletter(n), remoteImages: true, fetched: true }] : [] }]
  }
  if (path === '/api/drafts') return [200, { drafts: [] }]
  if (path === '/test') {
    if (method === 'POST') asked = []
    return [200, { asked }]
  }
  return [404, { error: 'Not in the made-up service' }]
}

createServer(async (req, res) => {
  const url = new URL(req.url, 'http://127.0.0.1')
  if (url.pathname === '/api/events') {
    res.writeHead(200, { 'content-type': 'text/event-stream' })
    return res.write(': here\n\n')
  }
  const pic = /^\/(?:api\/attachments\/n\d+-p(\d+)\/content|remote\/n\d+\/p(\d+)\.png)$/.exec(url.pathname)
  if (pic) {
    const i = Number(pic[1] ?? pic[2])
    asked.push({ at: Date.now(), path: url.pathname })
    return setTimeout(() => res.writeHead(200, { 'content-type': 'image/png', 'cache-control': 'no-store' }).end(picture(i)), delayOf(i))
  }
  for await (const _ of req);
  const [status, json] = answer(req.method, url.pathname, url.searchParams)
  res.writeHead(status, { 'content-type': 'application/json' }).end(JSON.stringify(json))
}).listen(PORT, '127.0.0.1')
