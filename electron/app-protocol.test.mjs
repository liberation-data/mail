import { createServer } from 'node:http'
import { mkdtempSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { EventEmitter } from 'node:events'
import { describe, expect, it, vi } from 'vitest'
import { ORIGIN, appHandler, assetPath, contentSecurityPolicy, guardWindow, ownPage, patience } from './app-protocol.cjs'

const ui = () => {
  const root = mkdtempSync(join(tmpdir(), 'mail-ui-'))
  mkdirSync(join(root, 'assets'))
  writeFileSync(join(root, 'index.html'), '<!doctype html><title>Mail</title>')
  writeFileSync(join(root, 'assets', 'app.js'), 'console.log(1)')
  writeFileSync(join(root, 'assets', 'sent.mp3'), 'ID3')
  writeFileSync(join(root, 'favicon.svg'), '<svg/>')
  return root
}

describe('assetPath', () => {
  const root = ui()

  it('is the file asked for, and the page for the root or a route', () => {
    expect(assetPath(root, '/')).toBe(join(root, 'index.html'))
    expect(assetPath(root, '/assets/app.js')).toBe(join(root, 'assets', 'app.js'))
    expect(assetPath(root, '/inbox')).toBe(join(root, 'index.html'))
  })

  it('is nothing for a missing file, or one outside the UI, however it is spelled', () => {
    expect(assetPath(root, '/assets/missing.js')).toBeNull()
    for (const p of ['/../package.json', '/%2e%2e/package.json', '/assets/../../x.js', '/%00', '/%E0%A4%A']) {
      const found = assetPath(root, p)
      expect(found === null || found.startsWith(root)).toBe(true)
    }
    // Dot segments are taken out before the path is joined to root: /../../etc/passwd is root's own etc/passwd.
    expect(assetPath(root, '/%2e%2e/%2e%2e/etc/passwd')).toBe(join(root, 'index.html'))
    expect(assetPath(root, '/%2e%2e/%2e%2e/etc/passwd.txt')).toBeNull()
  })
})

describe('appHandler', () => {
  it('tells how long the service took to answer, or to fail, and nothing of the page’s own files (#665)', async () => {
    const answered = vi.fn()
    let fetcher = async () => new Response('[]')
    const handler = appHandler({ root: ui(), service: () => 'http://127.0.0.1:1', fetcher: (...a) => fetcher(...a), answered })
    await handler(new Request(`${ORIGIN}/api/threads?place=inbox`))
    await handler(new Request(`${ORIGIN}/index.html`))
    fetcher = async () => { throw new TypeError('fetch failed') }
    expect((await handler(new Request(`${ORIGIN}/api/threads/change`, { method: 'POST', body: '{}' }))).status).toBe(502)
    expect(answered.mock.calls).toEqual([['GET', '/api/threads', expect.any(Number), true], ['POST', '/api/threads/change', expect.any(Number), false]])
  })

  const root = ui()

  it('serves the page with its type and a policy that keeps it to its own files', async () => {
    const handle = appHandler({ root, service: () => null })
    const res = await handle(new Request(`${ORIGIN}/`))
    expect(res.status).toBe(200)
    expect(res.headers.get('content-type')).toMatch(/text\/html/)
    expect(res.headers.get('content-security-policy')).toContain("default-src 'self'")
    expect(await res.text()).toContain('<title>Mail</title>')
    expect((await handle(new Request(`${ORIGIN}/assets/app.js`))).headers.get('content-type')).toMatch(/javascript/)
    expect((await handle(new Request(`${ORIGIN}/assets/sent.mp3`))).headers.get('content-type')).toBe('audio/mpeg')
    expect((await handle(new Request(`${ORIGIN}/nope.js`))).status).toBe(404)
    expect((await handle(new Request('mail-app://elsewhere/'))).status).toBe(404)
  })

  it('passes /api/* on to the service, path and query, with only the type of answer asked for', async () => {
    const fetcher = vi.fn(async () => new Response('{"threads":[]}', { status: 200, headers: { 'content-type': 'application/json', 'set-cookie': 'x=1' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', fetcher })
    const res = await handle(new Request(`${ORIGIN}/api/threads?place=inbox&limit=5`, { headers: { cookie: 'secret=1', accept: 'application/json' } }))
    expect(fetcher).toHaveBeenCalledTimes(1)
    const [url, init] = fetcher.mock.calls[0]
    expect(url).toBe('http://127.0.0.1:6123/api/threads?place=inbox&limit=5')
    expect(init.headers).toEqual({ accept: 'application/json' })
    expect(res.status).toBe(200)
    expect(res.headers.get('set-cookie')).toBeNull()
    expect(await res.json()).toEqual({ threads: [] })
  })

  it('slow answers hold up no other (#658): a grid of pictures still to come, and something asked for beside them', async () => {
    const waiting = []
    const server = createServer((req, res) => void (req.url.includes('/thumb') ? waiting.push(res) : res.end('{}')))
    await new Promise(done => server.listen(0, '127.0.0.1', done))
    try {
      const handle = appHandler({ root, service: () => `http://127.0.0.1:${server.address().port}` })
      const tiles = Array.from({ length: 20 }, (_, n) => handle(new Request(`${ORIGIN}/api/attachments/f${n}/thumb?make=1`)))
      await vi.waitFor(() => expect(waiting).toHaveLength(20))
      expect((await handle(new Request(`${ORIGIN}/api/threads`))).status).toBe(200)
      expect(waiting.some(res => res.writableEnded)).toBe(false)
      for (const res of waiting) res.end('x')
      for (const tile of await Promise.all(tiles)) expect(await tile.text()).toBe('x')
    } finally {
      server.closeAllConnections()
      server.close()
    }
  })

  it('passes on what the service says of a file: its name, and how it may be shown', async () => {
    const said = { 'content-type': 'text/plain; charset=utf-8', 'content-disposition': 'inline; filename="notes.txt"', 'content-security-policy': "sandbox; default-src 'none'", 'x-content-type-options': 'nosniff' }
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', fetcher: async () => new Response('Hi', { headers: { ...said, 'set-cookie': 'x=1' } }) })
    const res = await handle(new Request(`${ORIGIN}/api/attachments/a1/content`))
    expect(Object.fromEntries(res.headers)).toEqual(said)
  })

  it('never cuts the events stream off, as it does a slow answer: what came while it was away would have no sound', async () => {
    const fetcher = vi.fn(async () => new Response('', { status: 200 }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', fetcher })
    await handle(new Request(`${ORIGIN}/api/events`))
    await handle(new Request(`${ORIGIN}/api/threads?place=inbox`))
    expect(fetcher.mock.calls.map(([, init]) => init.signal instanceof AbortSignal)).toEqual([false, true])
  })

  it('lets the page remove what the keyring kept of an account signed out of (#843)', async () => {
    const fetcher = vi.fn(async () => new Response('{"left":[]}', { status: 200, headers: { 'content-type': 'application/json' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    expect((await handle(new Request(`${ORIGIN}/api/keyring/remove`, { method: 'POST' }))).status).toBe(200)
    expect(fetcher.mock.calls[0][0]).toBe('http://127.0.0.1:6123/api/keyring/remove')
    expect(fetcher.mock.calls[0][1].headers['x-mail-secret']).toBe('the-secret')
  })

  it('sends with this run’s secret, which the page never gives or sees, and makes no other change', async () => {
    const fetcher = vi.fn(async () => new Response('{"id":"sent1"}', { status: 200, headers: { 'content-type': 'application/json' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    const body = JSON.stringify({ to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>' })
    const res = await handle(new Request(`${ORIGIN}/api/send`, { method: 'POST', body, headers: { 'content-type': 'application/json', 'x-mail-secret': 'from-the-page' } }))
    expect(res.status).toBe(200)
    const [url, init] = fetcher.mock.calls[0]
    expect(url).toBe('http://127.0.0.1:6123/api/send')
    expect(init.method).toBe('POST')
    expect(init.headers).toEqual({ accept: 'application/json', 'content-type': 'application/json', 'x-mail-secret': 'the-secret' })
    expect(new TextDecoder().decode(init.body)).toBe(body)
    // Reads never carry it.
    await handle(new Request(`${ORIGIN}/api/threads`))
    expect(fetcher.mock.calls[1][1].headers).toEqual({ accept: 'application/json' })
    // Get new mail: the same way, with nothing in it.
    expect((await handle(new Request(`${ORIGIN}/api/sync`, { method: 'POST' }))).status).toBe(200)
    expect(fetcher.mock.calls[2][0]).toBe('http://127.0.0.1:6123/api/sync')
    expect(fetcher.mock.calls[2][1].headers['x-mail-secret']).toBe('the-secret')
    // Unlock, for the keyring: the same.
    expect((await handle(new Request(`${ORIGIN}/api/keyring/unlock`, { method: 'POST' }))).status).toBe(200)
    expect(fetcher.mock.calls[3][1].headers['x-mail-secret']).toBe('the-secret')
    // Check again in Settings › On-device AI, which may start Fornax4j: the same.
    expect((await handle(new Request(`${ORIGIN}/api/models/check`, { method: 'POST' }))).status).toBe(200)
    expect(fetcher.mock.calls[4][0]).toBe('http://127.0.0.1:6123/api/models/check')
    expect(fetcher.mock.calls[4][1].headers['x-mail-secret']).toBe('the-secret')
    // Downloading a model, and stopping that (#687): the same.
    for (const [n, method] of [[5, 'POST'], [6, 'DELETE']]) {
      expect((await handle(new Request(`${ORIGIN}/api/models/download/summary`, { method }))).status).toBe(200)
      expect(fetcher.mock.calls[n][0]).toBe('http://127.0.0.1:6123/api/models/download/summary')
      expect(fetcher.mock.calls[n][1].headers['x-mail-secret']).toBe('the-secret')
    }
    // Installing Fornax4j, and cancelling that (#31): the same.
    for (const [n, method] of [[7, 'POST'], [8, 'DELETE']]) {
      expect((await handle(new Request(`${ORIGIN}/api/models/install`, { method }))).status).toBe(200)
      expect(fetcher.mock.calls[n][0]).toBe('http://127.0.0.1:6123/api/models/install')
      expect(fetcher.mock.calls[n][1].headers['x-mail-secret']).toBe('the-secret')
    }
    // Restarting Fornax4j to use the one installed, once the person said yes (#752): the same.
    expect((await handle(new Request(`${ORIGIN}/api/models/restart`, { method: 'POST' }))).status).toBe(200)
    expect(fetcher.mock.calls[9][0]).toBe('http://127.0.0.1:6123/api/models/restart')
    expect(fetcher.mock.calls[9][1].headers['x-mail-secret']).toBe('the-secret')
    // Any other write is refused here, before the service.
    for (const [path, method] of [['/api/models/install', 'PUT'], ['/api/threads', 'POST'], ['/api/stop', 'POST'], ['/api/send', 'PUT'], ['/api/send', 'DELETE'], ['/index.html', 'POST'], ['/api/models/download/summary', 'PUT'], ['/api/models/download/a/b', 'POST'], ['/api/models/restart', 'DELETE']]) {
      expect((await handle(new Request(`${ORIGIN}${path}`, { method, body: method === 'DELETE' ? null : '{}' }))).status).toBe(405)
    }
    expect(fetcher).toHaveBeenCalledTimes(10)
  })

  it('passes a file to attach on as it comes, with the secret, and only to the service’s own address for it', async () => {
    const seen = []
    const fetcher = vi.fn(async (url, init) => {
      seen.push(init.body ? await new Response(init.body).text() : null)
      return new Response('{"id":"f1"}', { status: 200, headers: { 'content-type': 'application/json' } })
    })
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    const body = new Blob(['made-up ', 'bytes'])
    expect((await handle(new Request(`${ORIGIN}/api/outgoing?name=plan%20%26.pdf`, { method: 'POST', body }))).status).toBe(200)
    const [url, init] = fetcher.mock.calls[0]
    expect(url).toBe('http://127.0.0.1:6123/api/outgoing?name=plan%20%26.pdf')
    expect(init.headers['x-mail-secret']).toBe('the-secret')
    expect(init.body).toBeInstanceOf(ReadableStream)
    expect(init.duplex).toBe('half')
    // Made from a received file: nothing in it.
    expect((await handle(new Request(`${ORIGIN}/api/outgoing?attachment=a1`, { method: 'POST' }))).status).toBe(200)
    expect(fetcher.mock.calls[1][1].duplex).toBeUndefined()
    expect(seen).toEqual(['made-up bytes', null])
    for (const [path, method] of [['/api/outgoing', 'PUT'], ['/api/outgoing/f1', 'DELETE'], ['/api/outgoing/f1/content', 'POST']]) {
      expect((await handle(new Request(`${ORIGIN}${path}`, { method, body: method === 'DELETE' ? null : 'x' }))).status).toBe(405)
    }
    expect(fetcher).toHaveBeenCalledTimes(2)
  })

  it('waits as long for a message with files as the service may take, and as before for any other', () => {
    const asked = body => patience('POST', '/api/send', new TextEncoder().encode(body))
    expect(asked('{"attachments":["f1"]}')).toBe(5 * 60000)
    expect(asked('{"attachments":[]}')).toBe(60000)
    expect(asked('{}')).toBe(60000)
    expect(asked('not JSON')).toBe(60000)
    expect(patience('POST', '/api/outgoing')).toBe(5 * 60000)
    // A tile's picture waits for the downloads of those before it (#658).
    expect(patience('GET', '/api/attachments/f%3A1/thumb')).toBe(5 * 60000)
    // Signing out deletes all of the account's mail (#678); renaming it doesn't.
    expect(patience('DELETE', '/api/accounts/gmail%3Aa')).toBe(5 * 60000)
    expect(patience('PUT', '/api/accounts/gmail%3Aa')).toBe(60000)
    // The keyring may ask the person first (#843).
    expect(patience('POST', '/api/keyring/remove')).toBe(5 * 60000)
    expect(patience('GET', '/api/threads')).toBe(60000)
    // A model that isn't loaded yet is loaded before it reads the person's words (#428).
    expect(patience('POST', '/api/quiet-rules/suggest')).toBe(5 * 60000)
    expect(patience('POST', '/api/quiet-rules/change')).toBe(60000)
  })

  it('lets through every write the page makes (#656)', async () => {
    // Each place in src/ that names a writing method, with the path beside it, and each call of a helper that posts.
    // Where the path isn't said there, it is named here, one for each such place in the file, in order: null for a
    // helper itself, whose calls are each found by their own path (a new helper's calls are to be looked for below too).
    const elsewhere = {
      'conversationSummary.tsx': ['/api/threads/x/summary'],
      'drafts.ts': ['/api/drafts/x', '/api/drafts/x'],
      'models.ts': ['/api/models/download/x', '/api/models/download/x'], // the download, and stopping it
      'revisedList.ts': [null], // revisedList, which puts its list whole
      'sendFiles.ts': [null], // post
      'source.ts': [null], // postJson
    }
    const PATH = '(accountPath\\(\\w+\\)|\'[^\'\\n]+\'|`[^`\\n]+`)\\s*'
    const src = new URL('../src/', import.meta.url)
    const writes = []
    const unread = {}
    for (const name of readdirSync(src, { recursive: true }).filter(f => /\.[jt]sx?$/.test(f) && !/\.test\.[jt]sx?$/.test(f))) {
      const file = name.replaceAll('\\', '/')
      const text = readFileSync(new URL(file, src), 'utf8')
      expect(text, `${file}: a write this test can't read`).not.toMatch(/sendBeacon|XMLHttpRequest/)
      const found = (at, method, said) => {
        const path = said?.replace(/['`]/g, '').replace(/^(\$\{)?accountPath\(\w+\)\}?/, '/api/accounts/x').replace(/\$\{[^}]*\}/g, 'x')
        if (path?.startsWith('/api/')) writes.push([method, path])
        else (unread[file] ??= []).push([method, `${file}:${text.slice(0, at).split('\n').length}`])
      }
      for (const m of text.matchAll(/(['"`])(POST|PUT|PATCH|DELETE)\1/g)) {
        const before = text.slice(0, m.index)
        const after = text.slice(m.index + m[0].length)
        // A type that lists methods, or a look at which one it is: not a write.
        if (/\|\s*$/.test(before) || /^\s*\|(?!\|)/.test(after) || /[!=]==\s*$/.test(before)) continue
        const said = /\bwrite\(\s*\w+,\s*$/.test(before)
          ? new RegExp(`^,\\s*${PATH}[,)]`).exec(after)
          : new RegExp(`\\(\\s*${PATH},\\s*\\{\\s*method:\\s*$`).exec(before)
        found(m.index, m[2], said?.[1])
      }
      for (const m of text.matchAll(/\b(?:postJson\(\s*\w+,|post\()\s*/g)) {
        found(m.index, 'POST', new RegExp(`^${PATH}[,)]`).exec(text.slice(m.index + m[0].length))?.[1])
      }
      for (const m of text.matchAll(/\brevisedList<\w+>\(\s*/g)) {
        // Its own definition is not a call.
        if (/function $/.test(text.slice(0, m.index))) continue
        found(m.index, 'PUT', new RegExp(`^${PATH}[,)]`).exec(text.slice(m.index + m[0].length))?.[1])
      }
    }
    for (const file of new Set([...Object.keys(unread), ...Object.keys(elsewhere)])) {
      const places = unread[file] ?? []
      expect(places.length, `writes whose path is to be named here: ${places.map(([, at]) => at).join(', ') || file}`).toBe(elsewhere[file]?.length ?? 0)
      places.forEach(([method], i) => elsewhere[file][i] && writes.push([method, elsewhere[file][i]]))
    }
    // Among them, one whose fetch isn't called fetcher.
    expect(writes).toContainEqual(['PUT', '/api/contacts/computer'])
    expect(writes).toContainEqual(['PUT', '/api/smart-mailboxes'])
    expect(writes).toContainEqual(['PUT', '/api/quiet-rules'])
    expect(writes).toContainEqual(['POST', '/api/conversations/split'])
    expect(writes).toContainEqual(['POST', '/api/conversations/rejoin'])
    expect(writes).toContainEqual(['DELETE', '/api/accounts/x'])
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher: async () => new Response('{}') })
    const refused = []
    for (const [method, path] of writes) {
      const { status } = await handle(new Request(`${ORIGIN}${path}`, { method, body: '{}' }))
      if (status !== 200) refused.push(`${method} ${path}`)
    }
    expect(refused).toEqual([])
  })

  it('changes threads with the secret (POST /api/threads/change), and nothing by another path like it', async () => {
    const fetcher = vi.fn(async () => new Response('{"failed":[]}', { status: 200, headers: { 'content-type': 'application/json' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    const body = JSON.stringify({ threads: ['gmail:a@example.org:t:1'], unread: false })
    expect((await handle(new Request(`${ORIGIN}/api/threads/change`, { method: 'POST', body, headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    const [url, init] = fetcher.mock.calls[0]
    expect(`${init.method} ${url}`).toBe('POST http://127.0.0.1:6123/api/threads/change')
    expect(init.headers['x-mail-secret']).toBe('the-secret')
    expect((await handle(new Request(`${ORIGIN}/api/preferences`, { method: 'PUT', body: '{"ownRepliesRead":false}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect(fetcher.mock.calls[1][1].headers['x-mail-secret']).toBe('the-secret')
    expect((await handle(new Request(`${ORIGIN}/api/contacts/computer`, { method: 'PUT', body: '{"on":false}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect(fetcher.mock.calls[2][1].headers['x-mail-secret']).toBe('the-secret')
    expect((await handle(new Request(`${ORIGIN}/api/quiet-rules`, { method: 'PUT', body: '{"rev":0,"rules":[]}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect(fetcher.mock.calls[3][1].headers['x-mail-secret']).toBe('the-secret')
    expect((await handle(new Request(`${ORIGIN}/api/quiet-rules/change`, { method: 'POST', body: '{"rules":[]}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect((await handle(new Request(`${ORIGIN}/api/quiet-rules/suggest`, { method: 'POST', body: '{"threads":["t"],"said":"x"}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect(fetcher.mock.calls[4][1].headers['x-mail-secret']).toBe('the-secret')
    expect(fetcher.mock.calls[5][1].headers['x-mail-secret']).toBe('the-secret')
    for (const [path, method] of [['/api/quiet-rules', 'POST'], ['/api/quiet-rules/change', 'PUT'], ['/api/quiet-rules/change/x', 'POST'], ['/api/quiet-rules/x', 'PUT'], ['/api/contacts/computer', 'POST'], ['/api/contacts', 'PUT'], ['/api/threads/change', 'PUT'], ['/api/threads/change/x', 'POST'], ['/api/threads/x', 'POST'], ['/api/conversations/split', 'PUT'], ['/api/conversations/split/x', 'POST'], ['/api/conversations/rejoin', 'DELETE'], ['/api/conversations/rejoin/x', 'POST'], ['/api/preferences', 'POST'], ['/api/preferences', 'DELETE'], ['/api/smart-mailboxes', 'POST'], ['/api/smart-mailboxes/x', 'PUT']]) {
      expect((await handle(new Request(`${ORIGIN}${path}`, { method, body: method === 'DELETE' ? null : '{}' }))).status).toBe(405)
    }
    expect(fetcher).toHaveBeenCalledTimes(6)
  })

  it('asks for a conversation’s summary with the secret (#12), and changes nothing else of a thread by its id', async () => {
    const fetcher = vi.fn(async () => new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    const path = `/api/threads/${encodeURIComponent('gmail:ada@example.org:t:1')}/summary`
    expect((await handle(new Request(`${ORIGIN}${path}?account=ada%40example.org`, { method: 'POST', body: '{"again":true}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    const [url, init] = fetcher.mock.calls[0]
    expect(`${init.method} ${url}`).toBe(`POST http://127.0.0.1:6123${path}?account=ada%40example.org`)
    expect(init.headers['x-mail-secret']).toBe('the-secret')
    for (const [p, method] of [[path, 'PUT'], [path, 'DELETE'], [`${path}/x`, 'POST'], ['/api/threads/summary', 'POST']]) {
      expect((await handle(new Request(`${ORIGIN}${p}`, { method, body: method === 'DELETE' ? null : '{}' }))).status).toBe(405)
    }
    expect(fetcher).toHaveBeenCalledTimes(1)
  })

  it('names or signs out of an account with the secret; a sign-in starts only in the app, never from the page', async () => {
    const fetcher = vi.fn(async () => new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    const id = encodeURIComponent('gmail:ada@example.org')
    expect((await handle(new Request(`${ORIGIN}/api/accounts/${id}`, { method: 'PUT', body: '{"name":"Ada"}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect((await handle(new Request(`${ORIGIN}/api/accounts/${id}`, { method: 'DELETE' }))).status).toBe(200)
    // An IMAP account is added from the page: its address and app password go to the service, with the secret.
    expect((await handle(new Request(`${ORIGIN}/api/accounts/imap`, { method: 'POST', body: '{"email":"ada@example.org"}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    // One of GNOME's, by its id there.
    expect((await handle(new Request(`${ORIGIN}/api/accounts/gnome`, { method: 'POST', body: '{"id":"account_1"}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    // Asked before signing out: its drafts copied to its own Drafts (#66).
    expect((await handle(new Request(`${ORIGIN}/api/accounts/${id}/drafts`, { method: 'POST' }))).status).toBe(200)
    // And the copies missing from its Sent made (#571).
    expect((await handle(new Request(`${ORIGIN}/api/accounts/${id}/copies`, { method: 'POST' }))).status).toBe(200)
    for (const [, init] of fetcher.mock.calls) expect(init.headers['x-mail-secret']).toBe('the-secret')
    expect(fetcher.mock.calls.map(([url, init]) => `${init.method} ${url}`)).toEqual([
      `PUT http://127.0.0.1:6123/api/accounts/${id}`,
      `DELETE http://127.0.0.1:6123/api/accounts/${id}`,
      'POST http://127.0.0.1:6123/api/accounts/imap',
      'POST http://127.0.0.1:6123/api/accounts/gnome',
      `POST http://127.0.0.1:6123/api/accounts/${id}/drafts`,
      `POST http://127.0.0.1:6123/api/accounts/${id}/copies`,
    ])
    for (const [path, method] of [['/api/accounts/sign-in', 'POST'], [`/api/accounts/${id}/x`, 'PUT'], ['/api/accounts', 'DELETE'], [`/api/accounts/${id}`, 'POST'], ['/api/accounts/imap/x', 'POST'], ['/api/accounts/gnome/x', 'POST'], [`/api/accounts/${id}/drafts`, 'DELETE'], [`/api/accounts/${id}/drafts`, 'PUT'], [`/api/accounts/${id}/drafts/x`, 'POST'], [`/api/accounts/${id}/copies`, 'PUT'], [`/api/accounts/${id}/copies/x`, 'POST']]) {
      expect((await handle(new Request(`${ORIGIN}${path}`, { method, body: method === 'DELETE' ? null : '{}' }))).status).toBe(405)
    }
    expect(fetcher).toHaveBeenCalledTimes(6)
  })

  it('saves and deletes a draft with the secret, and makes no other change to drafts', async () => {
    const fetcher = vi.fn(async () => new Response('{}', { status: 200, headers: { 'content-type': 'application/json' } }))
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:6123', secret: 'the-secret', fetcher })
    const id = '7f1c2d9e-0a4b-4c55-9d1e-3b2a1f0e9c8d'
    expect((await handle(new Request(`${ORIGIN}/api/drafts/${id}`, { method: 'PUT', body: '{}', headers: { 'content-type': 'application/json' } }))).status).toBe(200)
    expect((await handle(new Request(`${ORIGIN}/api/drafts/${id}`, { method: 'DELETE' }))).status).toBe(200)
    // Listing them is a read: no secret goes with it.
    expect((await handle(new Request(`${ORIGIN}/api/drafts`))).status).toBe(200)
    expect(fetcher.mock.calls.map(([url, init]) => [`${init.method} ${url}`, init.headers['x-mail-secret']])).toEqual([
      [`PUT http://127.0.0.1:6123/api/drafts/${id}`, 'the-secret'],
      [`DELETE http://127.0.0.1:6123/api/drafts/${id}`, 'the-secret'],
      ['GET http://127.0.0.1:6123/api/drafts', undefined],
    ])
    for (const [path, method] of [['/api/drafts', 'DELETE'], ['/api/drafts', 'POST'], [`/api/drafts/${id}/x`, 'PUT'], [`/api/drafts/${id}`, 'POST']]) {
      expect((await handle(new Request(`${ORIGIN}${path}`, { method, body: method === 'DELETE' ? null : '{}' }))).status).toBe(405)
    }
    expect(fetcher).toHaveBeenCalledTimes(3)
  })

  it('says a send whose answer was lost may have gone, so it is not simply sent again', async () => {
    const handle = appHandler({ root, service: () => 'http://127.0.0.1:1', secret: 'the-secret', fetcher: async () => { throw new DOMException('timed out', 'TimeoutError') } })
    const res = await handle(new Request(`${ORIGIN}/api/send`, { method: 'POST', body: '{}', headers: { 'content-type': 'application/json' } }))
    expect(res.status).toBe(502)
    expect(await res.json()).toMatchObject({ uncertain: true })
  })

  it('answers 503 while there is no service, and 502 when it does not answer', async () => {
    expect((await appHandler({ root, service: () => null })(new Request(`${ORIGIN}/api/sync/status`))).status).toBe(503)
    const down = appHandler({ root, service: () => 'http://127.0.0.1:1', fetcher: async () => { throw new TypeError('fetch failed') } })
    expect((await down(new Request(`${ORIGIN}/api/sync/status`))).status).toBe(502)
  })

  it('lets the dev policy run Vite’s hot reload, and the built one not', () => {
    expect(contentSecurityPolicy({ dev: true })).toContain("'unsafe-eval'")
    expect(contentSecurityPolicy()).not.toContain("'unsafe-eval'")
  })
})

describe('ownPage', () => {
  it('is the app’s scheme and host, or the dev server’s origin, and nothing that only starts like them', () => {
    expect(ownPage(`${ORIGIN}/inbox`, `${ORIGIN}/`)).toBe(true)
    expect(ownPage('mail-app://mail.example.com/', `${ORIGIN}/`)).toBe(false)
    expect(ownPage('https://mail/', `${ORIGIN}/`)).toBe(false)
    expect(ownPage('http://localhost:5301/x', 'http://localhost:5301/')).toBe(true)
    expect(ownPage('http://localhost:53010/', 'http://localhost:5301/')).toBe(false)
    expect(ownPage('about:blank', 'about:blank')).toBe(false)
    expect(ownPage(undefined, `${ORIGIN}/`)).toBe(false)
  })
})

describe('guardWindow', () => {
  it('opens web pages and mail addresses outside, and nothing else', () => {
    const contents = new EventEmitter()
    let opener
    contents.setWindowOpenHandler = fn => { opener = fn }
    const open = vi.fn()
    guardWindow(contents, `${ORIGIN}/`, open)
    expect(opener({ url: 'https://example.com/' })).toEqual({ action: 'deny' })
    opener({ url: 'file:///etc/passwd' })
    const stay = { url: `${ORIGIN}/x`, preventDefault: vi.fn() }
    contents.emit('will-navigate', stay)
    const leave = { url: 'mailto:someone@example.com', preventDefault: vi.fn() }
    contents.emit('will-navigate', leave)
    expect(stay.preventDefault).not.toHaveBeenCalled()
    expect(leave.preventDefault).toHaveBeenCalled()
    expect(open.mock.calls).toEqual([['https://example.com/'], ['mailto:someone@example.com']])
  })

  it('keeps the window on the page as it is now, given a function: the splash comes before it is known (#51)', () => {
    const contents = new EventEmitter()
    contents.setWindowOpenHandler = () => {}
    let page = `${ORIGIN}/`
    guardWindow(contents, () => page, vi.fn())
    page = 'http://localhost:5199/'
    const dev = { url: 'http://localhost:5199/inbox', preventDefault: vi.fn() }
    contents.emit('will-navigate', dev)
    expect(dev.preventDefault).not.toHaveBeenCalled()
    const app = { url: `${ORIGIN}/x`, preventDefault: vi.fn() }
    contents.emit('will-navigate', app)
    expect(app.preventDefault).toHaveBeenCalled()
  })
})
