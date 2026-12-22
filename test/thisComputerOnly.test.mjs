import http from 'node:http'
import https from 'node:https'
import net from 'node:net'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'

/* That the guard is in place (thisComputerOnly.mjs). Were it not, nothing here would reach anyone either: .invalid is no one's (RFC 2606). */

const failed = client => new Promise((resolve, reject) => client.once('error', resolve).once('connect', () => reject(new Error('connected'))))
const REFUSED = /tests don't leave this computer/

describe('a test', () => {
  let server
  beforeAll(() => new Promise(r => (server = http.createServer((_, res) => res.end('here')).listen(0, '127.0.0.1', r))))
  afterAll(() => server.close())

  it('reaches no other computer, whatever it connects with', async () => {
    expect((await fetch('https://mail.invalid/').catch(e => e.cause)).message).toMatch(REFUSED)
    expect((await failed(http.get('http://mail.invalid/'))).message).toMatch(REFUSED)
    expect((await failed(https.get('https://mail.invalid/'))).message).toMatch(REFUSED)
    expect((await failed(net.connect(993, 'mail.invalid'))).message).toMatch(REFUSED)
    // Kept for documentation (RFC 5737).
    expect((await failed(net.connect({ port: 443, host: '192.0.2.1' }))).message).toMatch(REFUSED)
    expect((await failed(new net.Socket().connect('443', '192.0.2.1'))).message).toMatch(REFUSED)
  })

  it('is refused as it would be offline: what waits on the connection is told, and the socket can be used again', async () => {
    const req = http.request('http://write.invalid/', { method: 'POST' })
    const told = new Promise(r => req.write('x', r))
    expect((await failed(req)).message).toMatch(REFUSED)
    expect(await told).toBeInstanceOf(Error)
    const socket = net.connect(993, 'first.invalid')
    const closed = new Promise(r => socket.once('close', r))
    await failed(socket)
    await closed
    expect((await failed(socket.connect(993, 'again.invalid'))).message).toMatch(/^again\.invalid/)
    const { port } = server.address()
    const other = net.connect(993, 'left.invalid')
    other.destroy()
    other.connect(port, '127.0.0.1')
    await new Promise((resolve, reject) => other.once('connect', resolve).once('error', reject))
    other.destroy()
  })

  it('reaches this one', async () => {
    const { port } = server.address()
    expect(await (await fetch(`http://127.0.0.1:${port}/`)).text()).toBe('here')
    const socket = net.connect(port, '127.0.0.1')
    await new Promise((resolve, reject) => socket.once('connect', resolve).once('error', reject))
    socket.destroy()
  })

  it.each([
    ['a port alone', port => [port]],
    ['a port as text', port => [String(port)]],
    ['localhost', port => [port, 'localhost']],
    ['::1', port => [port, '::1']],
    ['0.0.0.0', port => [port, '0.0.0.0']],
    ['::', port => [port, '::']],
    ['a socket file', () => [join(tmpdir(), 'mail-no-such.sock')]],
  ])('is not refused %s', async (_, args) => {
    // Whether anything listens there is the system's to say: only the guard's own refusal is wrong.
    const socket = new net.Socket()
    const outcome = new Promise(r => socket.once('connect', () => r('connected')).once('error', e => r(e.message)))
    socket.connect(...args(server.address().port))
    expect(await outcome).not.toMatch(REFUSED)
    socket.destroy()
  })
})
