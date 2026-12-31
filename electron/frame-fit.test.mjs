// A message's frame fitted in Chromium itself (#45): whenParsed (src/mailHtml.ts) finds the message parsed, and as
// tall as its text, while a picture it carries is still on its way from the mail server, so the frame's load event
// (which waits for every picture) has not come. On Linux on an Xvfb screen of its own (xvfb-run.mjs), so no window
// reaches the person's; skipped on a Mac. The picture is a request the test's own server never answers; nothing
// leaves the computer.
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, describe, expect, it } from 'vitest'
import { parsedIn, SANDBOX, srcdoc, whenParsed } from '../src/mailHtml.ts'
import { XVFB_RUN } from './xvfb-run.mjs'

const require = createRequire(import.meta.url)

const FIXTURE = `
const { app, BrowserWindow } = require('electron');
const fs = require('fs');
const http = require('http');
const port = Number(process.env.FRAME_PORT);
const done = text => { fs.writeFileSync(process.env.FRAME_RESULT, text); app.exit(0); };
const server = http.createServer((req, res) => {
  if (req.url === '/') { res.setHeader('Content-Type', 'text/html'); res.end(fs.readFileSync(process.env.FRAME_PAGE)); }
  // What the page found, sent here: the page never finishes loading, so the app can't ask it (executeJavaScript waits).
  else if (req.url === '/result') { let body = ''; req.on('data', c => (body += c)); req.on('end', () => { res.end(); done(body); }); }
  // The picture the message carries, as the mail server is slow to give it: never.
});
server.listen(port, '127.0.0.1');
app.setPath('userData', process.env.FRAME_USER_DATA);
app.whenReady().then(() => {
  const win = new BrowserWindow({ show: false, width: 800, height: 600 });
  win.loadURL('http://127.0.0.1:' + port + '/').catch(() => {});
  setTimeout(() => done('null'), 15000);
});
`

const linux = process.platform === 'linux'
const canRun = process.platform !== 'darwin' && (!linux || spawnSync('which', ['Xvfb']).status === 0)
const temps = []
// Each run's own process group (xvfb-run.mjs, its Xvfb and Electron): killed on every way out, so no Xvfb is left behind.
const groups = new Set()
const sweep = () => {
  for (const pid of groups) {
    try { process.kill(-pid, 'SIGKILL') } catch { /* already gone */ }
  }
  groups.clear()
}
process.on('exit', sweep) // vitest ending the worker, whatever the test was doing
afterAll(() => {
  sweep()
  temps.forEach(d => rmSync(d, { recursive: true, force: true }))
})

async function run() {
  const dir = mkdtempSync(join(tmpdir(), 'mail-frame-fit-'))
  temps.push(dir)
  const port = await require('./service.cjs').freePort()
  const origin = `http://127.0.0.1:${port}`
  const text = Array.from({ length: 30 }, (_, i) => `<p>Line ${i + 1} of the message.</p>`).join('')
  const message = srcdoc(`${text}<img src="${origin}/api/attachments/a1/content" width="200" height="100">`, { origin, images: false })
  const page = `<!doctype html><body><iframe sandbox="${SANDBOX}" style="width: 600px; height: 80px"></iframe><script>
    const send = r => fetch('/result', { method: 'POST', body: JSON.stringify(r) });
    window.onerror = m => send({ error: String(m) });
    const frame = document.querySelector('iframe');
    let loaded = false;
    frame.addEventListener('load', () => (loaded = true));
    ${parsedIn.toString()}
    ${whenParsed.toString()}
    whenParsed(frame, () => {
      const d = frame.contentDocument;
      send({ loaded, url: d.URL, readyState: d.readyState, height: d.body.getBoundingClientRect().height });
    });
    frame.srcdoc = ${JSON.stringify(message)};
  </script></body>`
  writeFileSync(join(dir, 'page.html'), page)
  writeFileSync(join(dir, 'main.cjs'), FIXTURE)
  const result = join(dir, 'result.json')
  const env = { ...process.env, FRAME_PORT: String(port), FRAME_PAGE: join(dir, 'page.html'), FRAME_RESULT: result, FRAME_USER_DATA: join(dir, 'user-data'), ELECTRON_ENABLE_LOGGING: '0' }
  delete env.ELECTRON_RUN_AS_NODE
  const electron = require('electron')
  // Xvfb's display, never the session's: xvfb-run.mjs passes no WAYLAND_DISPLAY on.
  const [command, args] = linux ? [process.execPath, [XVFB_RUN, electron, '--ozone-platform=x11', join(dir, 'main.cjs')]] : [electron, [join(dir, 'main.cjs')]]
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { env, stdio: ['ignore', 'ignore', 'pipe'], detached: true })
    let stderr = ''
    child.stderr.on('data', chunk => (stderr += chunk))
    groups.add(child.pid)
    const timer = setTimeout(sweep, 60000) // Electron with it, not only xvfb-run.mjs
    child.on('error', reject)
    child.on('exit', code => {
      clearTimeout(timer)
      sweep() // anything left behind goes with its group
      if (!existsSync(result)) return reject(new Error(`Electron exited (${code}) with no result:\n${stderr.slice(-4000)}`))
      resolve(JSON.parse(readFileSync(result, 'utf8')))
    })
  })
}

describe.skipIf(!canRun)('a message frame in Electron, its picture still on its way', () => {
  it('is found parsed, and as tall as its text, before the frame loads', async () => {
    const r = await run()
    expect(r).not.toBeNull()
    expect(r.error).toBeUndefined()
    expect(r.url).toBe('about:srcdoc')
    expect(r.readyState).toBe('interactive')
    expect(r.loaded).toBe(false)
    expect(r.height).toBeGreaterThan(30 * 14) // thirty lines of text, not the frame's first 80 px
  }, 90000)
})
