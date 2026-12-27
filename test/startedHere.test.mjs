// That a program a test starts can't connect to another computer either (#325): it has the guard from the test's own
// environment (thisComputerOnly.cjs). Were it not there, nothing here would reach anyone: .invalid is no one's
// (RFC 2606), nor is 192.0.2.1 (RFC 5737).
import { spawn, spawnSync } from 'node:child_process'
import http from 'node:http'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { XVFB_RUN } from '../electron/xvfb-run.mjs'

const require = createRequire(import.meta.url)
const REFUSED = "mail.invalid: tests don't leave this computer (#323)"
const linux = process.platform === 'linux'

const dir = mkdtempSync(join(tmpdir(), 'mail started here-'))
let here
const server = http.createServer((_, res) => res.end('here'))
beforeAll(() => new Promise(r => server.listen(0, '127.0.0.1', () => { here = `http://127.0.0.1:${server.address().port}/`; r() })))
// Each run's own process group, so no Xvfb is left behind (frame-fit.test.mjs).
const groups = new Set()
const sweep = () => {
  for (const pid of groups) {
    try { process.kill(-pid, 'SIGKILL') } catch { /* already gone */ }
  }
  groups.clear()
}
process.on('exit', sweep)
afterAll(() => {
  sweep()
  server.close()
  rmSync(dir, { recursive: true, force: true })
})

/** What [command] prints, run with this test's own environment. */
const said = (command, args, env = process.env) => new Promise((resolve, reject) => {
  const child = spawn(command, args, { env, stdio: ['ignore', 'pipe', 'pipe'], detached: linux })
  if (linux) groups.add(child.pid)
  let out = ''
  let errors = ''
  child.stdout.on('data', d => (out += d))
  child.stderr.on('data', d => (errors += d))
  const timer = setTimeout(() => (linux ? sweep() : child.kill()), 60000)
  child.on('error', reject)
  child.on('close', code => {
    clearTimeout(timer)
    if (code === 0) resolve(out)
    else reject(new Error(`${command} exited (${code}):\n${errors.slice(-4000)}`))
  })
})

// Asks each address, and says what came of it.
const ASK = 'const ask = async (get, urls) => { const all = []; for (const url of urls) all.push(await get(url).then(r => r.text(), e => (e.cause ?? e).message)); return all }'

describe('a program a test starts', () => {
  it('reaches this computer alone: Node', async () => {
    const script = `${ASK}; ask(fetch, ${JSON.stringify([here, 'http://mail.invalid/', 'http://192.0.2.1/'])}).then(r => console.log(JSON.stringify(r)))`
    expect(JSON.parse(await said(process.execPath, ['-e', script]))).toEqual(['here', REFUSED, REFUSED.replace('mail.invalid', '192.0.2.1')])
  })

  it('passes on no variable that would send a service it starts to the real Fornax4j (#402)', async () => {
    const names = ['FORNAX_DATA_DIR', 'FORNAX_SERVER_COMMAND', 'FORNAX_HOME', 'FORNAX_BIN_DIR']
    // As a person's own shell may have them: the real shared server's data directory, say.
    const env = { ...process.env, ...Object.fromEntries(names.map(name => [name, join(dir, name)])) }
    const script = `console.log(JSON.stringify(${JSON.stringify(names)}.map(name => process.env[name] ?? null)))`
    expect(JSON.parse(await said(process.execPath, ['-e', script], env))).toEqual(names.map(() => null))
    expect(names.map(name => process.env[name] ?? null)).toEqual(names.map(() => null))
  })

  it.skipIf(spawnSync('javac', ['-version']).status !== 0)('reaches this computer alone: Java', async () => {
    const source = join(dir, 'Ask.java')
    writeFileSync(source, `public class Ask {
      public static void main(String[] urls) {
        for (String url : urls) {
          try (var in = java.net.URI.create(url).toURL().openStream()) { System.out.println(new String(in.readAllBytes())); }
          catch (Exception e) { System.out.println(e); }
        }
        // As the resolver says it the first time a name is asked for, with what it looked in: a client says only that the host is unknown.
        try { System.out.println(java.net.InetAddress.getByName("why.invalid")); } catch (Exception e) { System.out.println(e.getMessage()); }
      }
    }`)
    const [first, local, other, why] = (await said('java', [source, here, here.replace('127.0.0.1', 'localhost'), 'http://mail.invalid/'])).trim().split(/\r?\n/)
    expect([first, local]).toEqual(['here', 'here'])
    expect(other).toMatch(/UnknownHostException/)
    expect(why).toMatch(/why\.invalid in hosts file .*hosts\.txt/)
  }, 60000)

  // On a Mac no window opens either, but Electron shows in the Dock (frame-fit.test.mjs).
  it.skipIf(process.platform === 'darwin' || (linux && spawnSync('which', ['Xvfb']).status !== 0))('reaches this computer alone: Electron, its pages and its own Node', async () => {
    const main = join(dir, 'main.cjs')
    const result = join(dir, 'result.json')
    writeFileSync(main, `const { app, net } = require('electron'); ${ASK}
      app.setPath('userData', ${JSON.stringify(join(dir, 'user-data'))})
      app.whenReady().then(async () => {
        const urls = ${JSON.stringify([here, 'http://mail.invalid/', 'http://192.0.2.1/'])}
        require('fs').writeFileSync(${JSON.stringify(result)}, JSON.stringify({ pages: await ask(u => net.fetch(u), urls), node: await ask(fetch, urls) }))
        app.exit(0)
      })`)
    const env = { ...process.env, ELECTRON_ENABLE_LOGGING: '0' }
    delete env.ELECTRON_RUN_AS_NODE
    const electron = require('electron')
    // Xvfb's display, never the session's: xvfb-run.mjs passes no WAYLAND_DISPLAY on.
    await said(...(linux ? [process.execPath, [XVFB_RUN, electron, '--ozone-platform=x11', main]] : [electron, [main]]), env)
    expect(JSON.parse(readFileSync(result, 'utf8'))).toEqual({
      pages: ['here', 'net::ERR_NAME_NOT_RESOLVED', 'net::ERR_NAME_NOT_RESOLVED'],
      node: ['here', REFUSED, REFUSED.replace('mail.invalid', '192.0.2.1')],
    })
  }, 90000)
})
