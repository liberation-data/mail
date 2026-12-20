#!/usr/bin/env node
// The desktop app when its page dies (#167, page-life.cjs), for real: webContents.forcefullyCrashRenderer(), on Linux
// under xvfb-run, so never on the person's screen. Made-up mail, from a stand-in service (e2e-service.mjs): nothing is
// sent anywhere. Driven through Node's inspector in the app's main process, as the page is what dies.
//
//   1. a draft being written, a message in its Undo wait and one the service has and hasn't answered: the page dies, the
//      window shows Mail's list again by itself, the three are open in Compose, and nothing was sent again;
//   2. a message that wasn't sent: the page dies, and it is open again;
//   3. the third death in five minutes asks instead; Mail opened again takes the question back and loads the page; the
//      next asks at once: Show log asks again, Try again loads it, and closing the window then quits at once;
//   4. started again, Mail has them all, as after any restart; Quit in the question quits at once.
//
//   node electron/e2e-page-dies.mjs        (needs npm run build:electron; npm run electron:test runs it too)
//   MAIL_E2E_SHOTS=<dir>                   keeps pictures there
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import assert from 'node:assert/strict'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const root = join(import.meta.dirname, '..')
const shots = process.env.MAIL_E2E_SHOTS

const pause = ms => new Promise(resolve => setTimeout(resolve, ms))
async function until(answer, what, ms = 20000) {
  const deadline = Date.now() + ms
  while (Date.now() < deadline) {
    const got = await answer()
    if (got) return got
    await pause(50)
  }
  throw new Error(`Not in time: ${what}`)
}

/** Runs code in the app's main process, with Electron's `require`. */
async function inspector(url) {
  const ws = new WebSocket(url)
  await new Promise((resolve, reject) => ((ws.onopen = resolve), (ws.onerror = reject)))
  let next = 0
  const answers = new Map()
  ws.onmessage = e => {
    const { id, result } = JSON.parse(e.data)
    answers.get(id)?.(result)
    answers.delete(id)
  }
  ws.onclose = () => answers.forEach(answer => answer({ result: {} }))
  const run = async code => {
    const id = ++next
    const { result, exceptionDetails } = await new Promise(resolve => {
      answers.set(id, resolve)
      ws.send(JSON.stringify({ id, method: 'Runtime.evaluate', params: { expression: code, includeCommandLineAPI: true, awaitPromise: true, returnByValue: true } }))
    })
    if (exceptionDetails) throw new Error(`${exceptionDetails.exception?.description ?? exceptionDetails.text}\n  in ${code}`)
    return result.value
  }
  // Node waits for an inspector to go before it exits.
  run.close = () => ws.close()
  return run
}

async function launch(dir) {
  const env = {
    ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_TOKEN: join(dir, 'token.json'), MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_SECRETS: 'file',
    XDG_CONFIG_HOME: join(dir, 'config'), TMPDIR: dir, GDK_BACKEND: 'x11',
  }
  for (const key of ['MAIL_E2E', 'ELECTRON_DEV', 'WAYLAND_DISPLAY']) delete env[key]
  const app = spawn('xvfb-run', ['-a', '-s', '-screen 0 1600x1000x24', require('electron'), '--inspect=0', '--no-sandbox', '--ozone-platform=x11', '--password-store=basic', '--mute-audio', root], { env, stdio: ['ignore', 'pipe', 'pipe'], detached: true })
  const it = { app, output: '', kill: () => { try { process.kill(-app.pid, 'SIGKILL') } catch { /* gone already */ } } }
  for (const stream of [app.stdout, app.stderr]) stream.on('data', d => (it.output += d))
  it.exited = new Promise(resolve => app.on('exit', resolve))
  it.said = text => it.output.split(text).length - 1
  /** How long it takes to quit from now, its process gone too. */
  it.quits = async () => {
    const at = Date.now()
    await until(() => it.said('Mail quit'), 'Mail quitting')
    const took = Date.now() - at
    it.main.close()
    await Promise.race([it.exited, pause(10000)])
    assert.notEqual(app.exitCode, null, 'the app is gone')
    return took
  }
  try {
    it.main = await inspector(await until(() => /Debugger listening on (ws:\S+)/.exec(it.output)?.[1], 'the inspector'))
    await until(() => it.output.includes('Window shown'), 'Mail’s window')
    await it.main(`{
      const { BrowserWindow, dialog, shell } = require('electron');
      globalThis.win = BrowserWindow.getAllWindows().find(w => !w.webContents.getURL().includes('/start.html'));
      globalThis.asked = [];          // each question: its options, and its answer once it has one
      globalThis.answer = null;       // how a question is answered: null leaves it to the real dialog
      globalThis.logs = 0;
      const real = dialog.showMessageBox.bind(dialog);
      dialog.showMessageBox = (...args) => {
        const one = { ...args.at(-1), signal: undefined, real: !answer };
        asked.push(one);
        return (answer ? answer() : real(...args)).then(a => ((one.answered = a.response), a));
      };
      // The log's folder would open in a file manager on the person's own desktop.
      shell.showItemInFolder = () => void logs++;
    }`)
  } catch (error) {
    it.kill()
    throw new Error(`${error.message}\n${it.output}`, { cause: error })
  }
  /** In the page; null while there is none. */
  it.page = code => it.main(`win.webContents.isCrashed() ? null : Promise.race([win.webContents.executeJavaScript(${JSON.stringify(code)}, true), new Promise(r => setTimeout(r, 2000, null))])`)
  it.lists = () => until(() => it.page(`document.body.textContent.includes('The walk on Saturday')`), 'Mail’s list')
  /** The messages open in Compose, by subject. */
  it.composing = () => it.page(`[...document.querySelectorAll('form.compose')].map(f => [...f.querySelectorAll('input')].find(i => i.labels?.[0]?.textContent.includes('Subject'))?.value).sort()`)
  it.composes = (...subjects) => until(async () => JSON.stringify(await it.composing()) === JSON.stringify(subjects.sort()), `in Compose: ${subjects.join(', ')}`).catch(async e => { throw new Error(`${e.message}; there are: ${await it.composing()}`) })
  it.shot = async name => shots && writeFileSync(join(shots, `page-dies-${name}.png`), Buffer.from(await it.main(`win.webContents.capturePage().then(i => i.toPNG().toString('base64'))`), 'base64'))
  /** The whole screen, with what isn't the page's: a dialog. */
  it.screen = async name => {
    if (!shots) return
    const [DISPLAY, XAUTHORITY] = await it.main('[process.env.DISPLAY, process.env.XAUTHORITY]')
    spawnSync('import', ['-window', 'root', join(shots, `page-dies-${name}.png`)], { env: { ...process.env, DISPLAY, XAUTHORITY } })
  }
  it.die = () => it.main('void win.webContents.forcefullyCrashRenderer()')
  it.write = async (to, subject, text) => {
    const before = (await it.composing()).length
    await it.page(`[...document.querySelectorAll('button')].find(b => /^New message/.test(b.getAttribute('aria-label') ?? b.textContent)).click()`)
    await until(async () => (await it.composing()).length === before + 1, 'a Compose window')
    for (const [what, value] of [['To', to], ['Subject', subject]]) {
      await it.page(`{ const f = [...document.querySelectorAll('form.compose')].at(-1); [...f.querySelectorAll('input')].find(i => i.labels?.[0]?.textContent.includes('${what}')).focus() }`)
      await it.main(`win.webContents.insertText(${JSON.stringify(value)})`)
    }
    await it.page(`[...document.querySelectorAll('form.compose')].at(-1).querySelector('[contenteditable]').focus()`)
    await it.main(`win.webContents.insertText(${JSON.stringify(text)})`)
  }
  it.send = subject => it.page(`{ const f = [...document.querySelectorAll('form.compose')].find(f => [...f.querySelectorAll('input')].some(i => i.value === ${JSON.stringify(subject)})); f.requestSubmit() }`)
  it.text = words => until(() => it.page(`document.body.textContent.includes(${JSON.stringify(words)})`), `“${words}”`)
  return it
}

export async function pageDies() {
  const dir = mkdtempSync(join(process.env.MAIL_E2E_DIR || tmpdir(), 'mail-e2e-'))
  const port = await svc.freePort()
  const command = join(dir, 'mail-service')
  writeFileSync(command, `import(${JSON.stringify(join(import.meta.dirname, 'e2e-service.mjs'))})\n`)
  const service = spawn(process.execPath, [command, 'serve', '--port', String(port)], { env: { ...process.env, MAIL_DB: join(dir, 'mail.db') }, stdio: ['ignore', 'inherit', 'inherit'] })
  const url = `http://127.0.0.1:${port}`
  const test = async body => (await fetch(`${url}/test`, body ? { method: 'POST', body: JSON.stringify(body) } : {})).json()
  const kept = subject => until(async () => (await test()).drafts.find(d => d.subject === subject), `the draft “${subject}” kept`)
  const sent = async () => (await test()).sends.map(s => s.subject)
  let mail = null
  try {
    await svc.waitForService(url)
    mail = await launch(dir)
    await mail.lists()

    // 1. One the service has and hasn't answered, one in its Undo wait, and a draft.
    await test({ hold: true })
    await mail.write('tess@example.org', 'Handed over', 'It is with the service.')
    await mail.send('Handed over')
    await until(async () => (await sent()).length === 1, 'handed to the service', 15000)
    await mail.write('kai@example.org', 'In its Undo wait', 'Not gone yet.')
    await mail.send('In its Undo wait')
    await mail.write('sam@example.org', 'Still writing', 'The first words, saved.')
    await until(async () => (await kept('Still writing')).html.includes('saved'), 'the draft saved')
    assert.ok((await kept('In its Undo wait')).sendId, 'the message waiting is kept as a draft, with its send id')
    await mail.shot('1-before')
    let at = Date.now()
    await mail.die()
    await until(() => mail.said('The page is back') === 1, 'the page back')
    await mail.lists()
    console.log(`ok - page dies: its list was back ${Date.now() - at} ms after it was killed, by itself`)
    await mail.composes('Handed over', 'In its Undo wait', 'Still writing')
    await mail.text('2 messages you had sent may not have gone, so they’re open again.')
    assert.ok(await mail.page(`document.body.textContent.includes('The first words, saved.')`), 'with the draft’s words')
    // Longer than the Undo wait: what waited isn't sent by itself, and what was handed over isn't sent again.
    await pause(11000)
    await mail.shot('2-back')
    assert.deepEqual(await sent(), ['Handed over'], 'nothing sent unasked')
    await test({ hold: false })
    await until(async () => !(await test()).drafts.some(d => d.subject === 'Handed over'), 'the one handed over, gone')
    await mail.send('Handed over')
    await mail.send('In its Undo wait')
    await until(async () => (await sent()).length === 3, 'both asked for again', 15000)
    await mail.text('An earlier try had sent this message, so it wasn\'t sent again.')
    const { sends } = await test()
    assert.equal(sends[1].sendId === sends[0].sendId || sends[2].sendId === sends[0].sendId, true, 'under the same send id')
    assert.ok(sends.slice(1).every(s => s.retry), 'each a retry, which the service looks for first')
    await until(async () => (await test()).drafts.length === 1, 'both gone, the draft left')
    console.log('ok - page dies: one in its Undo wait and one the service had, open again, nothing sent unasked, each sent once')

    // 2. One that wasn't sent.
    await mail.write('refused@example.org', 'Turned down', 'It never went.')
    await mail.send('Turned down')
    await mail.text('Nothing was sent: the address was turned down.')
    await mail.die()
    await until(() => mail.said('The page is back') === 2, 'the page back again')
    await mail.lists()
    await mail.composes('Still writing', 'Turned down')
    await mail.text('A message you had sent may not have gone, so it’s open again.')
    console.log('ok - page dies: again, and one that wasn’t sent is open again')

    // 3. The third time: asked, in a dialog of the system's. Mail opened again takes it back.
    await mail.die()
    await until(() => mail.main('asked.length === 1'), 'the question')
    await pause(1500)
    const question = await mail.main('asked[0]')
    assert.deepEqual([question.message, question.buttons], ['Mail’s window stopped working', ['Try again', 'Show log', 'Quit']])
    assert.equal(question.answered, undefined, 'it waits for an answer')
    assert.equal(mail.said('The page is back'), 2, 'and the page isn’t loaded by itself')
    await mail.screen('3-asked')
    await mail.main(`void require('electron').app.emit('second-instance')`)
    await until(() => mail.said('The page is back') === 3, 'the page back as Mail is opened again')
    await until(() => mail.main('asked[0].answered !== undefined'), 'the question gone')
    await mail.lists()
    await mail.composes('Still writing', 'Turned down')
    assert.equal(mail.app.exitCode, null)
    console.log('ok - page dies: the third time asks; opening Mail again loads the page and takes the question back')

    // Asked at once now: Show log asks again, Try again loads it.
    await mail.main(`{ const answers = [1, 0]; answer = async () => answers.length ? { response: answers.shift() } : new Promise(() => {}) }`)
    await mail.die()
    await until(() => mail.said('The page is back') === 4, 'the page back with Try again')
    assert.deepEqual(await mail.main('[asked.length, logs]'), [3, 1], 'asked, the log shown, asked again')
    await mail.lists()
    await mail.composes('Still writing', 'Turned down')
    // Dead with a message waiting: the window closes at once, and says in its question that the message is kept.
    await mail.send('Turned down')
    await until(async () => (await mail.composing()).length === 1, 'in the Outbox again')
    await mail.die()
    await until(() => mail.main('asked.length === 4'), 'the question again')
    assert.match(await mail.main('asked[3].detail'), /A message you had sent may not have gone. It’s kept/)
    await mail.main('void win.close()')
    const closed = await mail.quits()
    assert.ok(closed < 2000, `closing its window quits at once, not after a wait for the page: ${closed} ms`)
    for (const line of ['The page stopped: ', 'Loading the page again (by itself)', '(3 times in 5 minutes)', 'Loading the page again (Mail opened again)', 'Loading the page again (Try again)']) assert.ok(mail.said(line), `the log says “${line}”`)
    for (const words of ['Still writing', 'Turned down', 'refused@', 'It never went']) assert.equal(mail.said(words), 0, `and nothing of the mail (“${words}”)`)
    console.log(`ok - page dies: Show log, Try again, and closing the window while it is dead, which quit in ${closed} ms`)

    // 4. After a restart, and Quit.
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Turned down')
    await mail.main(`answer = async () => ({ response: 2 })`)
    for (let n = 1; n <= 2; n++) {
      await mail.die()
      await until(() => mail.said('The page is back') === n, 'the page back')
    }
    await mail.die()
    await mail.quits()
    console.log('ok - page dies: the messages are there at the next start, and Quit in the question quits')
    assert.equal((await sent()).length, 4, 'and nothing more was sent')
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output ?? ''}`, { cause: error })
  } finally {
    if (mail && mail.app.exitCode === null) mail.kill()
    service.kill()
  }
}

if (process.argv[1] === import.meta.filename) {
  if (spawnSync('which', ['xvfb-run']).status !== 0) throw new Error('xvfb-run is needed, so no window opens on the screen')
  if (!existsSync(join(root, 'electron', 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  await pageDies()
}
