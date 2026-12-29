#!/usr/bin/env node
// The desktop app when its page dies (#167, page-life.cjs), for real: webContents.forcefullyCrashRenderer(), on Linux
// on an Xvfb screen of its own (xvfb-run.mjs), so never on the person's screen. Made-up mail, from a stand-in service
// (e2e-service.mjs): nothing is sent anywhere. Driven through Node's inspector in the app's main process, as the page is what dies.
//
//   1. a draft being written, a message in its Undo wait, one the service has and hasn't answered, and one it hasn't kept
//      yet: the page dies, the window shows Mail's list again by itself, the four are open in Compose, and nothing was
//      sent again;
//   2. a message that wasn't sent: the page dies, and it is open again;
//   3. the third death in five minutes asks instead; Mail opened again takes the question back and loads the page; the
//      next asks at once: Show log asks again, Try again loads it, and closing the window then quits at once;
//   4. started again, Mail has them all, as after any restart; Quit in the question quits at once;
//   5. stopped from outside with a message waiting (#494): it asks nothing, and the next start says that it is open again;
//      and so when the page is stopped first;
//   6. an invitation waiting (#512), which is no draft: the page dies, then Mail is stopped; each time it is back in the
//      Outbox, not sent, and it goes once, when asked.
//
//   node electron/e2e-page-dies.mjs        (Linux only; needs npm run build:electron; npm run electron:test runs it too)
//   MAIL_E2E_SHOTS=<dir>                   keeps pictures there
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import '../test/thisComputerOnly.cjs'
import { e2eFolder } from './test-temp.mjs'
import { XVFB_RUN } from './xvfb-run.mjs'
import { runDirectly } from './run-directly.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const root = join(import.meta.dirname, '..')
const shots = process.env.MAIL_E2E_SHOTS

const pause = ms => new Promise(resolve => setTimeout(resolve, ms))
export async function until(answer, what, ms = 20000) {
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

export async function launch(dir, more = {}) {
  const env = {
    ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_TOKEN: join(dir, 'token.json'), MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_MICROSOFT_CLIENT: join(dir, 'microsoft-client.json'), MAIL_SECRETS: 'file',
    XDG_CONFIG_HOME: join(dir, 'config'), TMPDIR: dir, GDK_BACKEND: 'x11', ...more,
  }
  for (const key of ['MAIL_E2E', 'ELECTRON_DEV', 'WAYLAND_DISPLAY']) delete env[key]
  // A profile of its own, set before the app's own code runs: its one-copy lock is there, so it never meets the person's
  // running Mail. XDG_CONFIG_HOME alone does that on Linux only.
  const profile = join(dir, 'profile.cjs')
  writeFileSync(profile, `require('electron').app.setPath('appData', ${JSON.stringify(join(dir, 'config'))})\n`)
  const app = spawn(process.execPath, [XVFB_RUN, '-s', '-screen 0 1600x1000x24', require('electron'), '-r', profile, '--inspect=0', '--no-sandbox', '--ozone-platform=x11', '--password-store=basic', '--mute-audio', root], { env, stdio: ['ignore', 'pipe', 'pipe'], detached: true })
  const it = { app, output: '', kill: () => { try { process.kill(-app.pid, 'SIGKILL') } catch { /* gone already */ } } }
  for (const stream of [app.stdout, app.stderr]) stream.on('data', d => (it.output += d))
  // Detached, so a signal to this script doesn't reach it: killed as this process exits, if still running then.
  process.on('exit', it.kill)
  app.on('exit', () => process.off('exit', it.kill))
  it.exited = new Promise(resolve => app.on('exit', resolve))
  it.said = text => it.output.split(text).length - 1
  /** How long it takes to quit from now, its process gone too. */
  it.quits = async () => {
    const at = Date.now()
    await until(() => it.said('Mail quit'), 'Mail quitting')
    const took = Date.now() - at
    await it.ended()
    return took
  }
  /** Its process gone. */
  it.ended = async () => {
    it.main.close()
    await Promise.race([it.exited, pause(10000)])
    assert.notEqual(app.exitCode, null, 'the app is gone')
  }
  try {
    it.main = await inspector(await until(() => /Debugger listening on (ws:\S+)/.exec(it.output)?.[1], 'the inspector'))
    await until(() => it.output.includes('Window shown'), 'Mail’s window')
    assert.equal(await it.main(`require('electron').app.getPath('userData')`), join(dir, 'config', 'liberation-mail'), 'a profile of its own')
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
  // The first look at what Mail does by default (src/firstLook.tsx), once in each profile: Continue goes on to the mail.
  // The window is small for it (#507), and fills the screen then.
  const go = `[...document.querySelectorAll('.first-look button')].find(b => b.textContent === 'Continue')`
  try {
    if ((await until(() => it.page(`${go} ? 'look' : document.querySelector('.mail-side') && 'mail'`), 'the first look, or the mail')) === 'look') {
      assert.equal(await it.main(`win.getBounds().width`), 760, 'a small window for the first look')
      await it.page(`${go}.click()`)
      await until(() => it.main(`win.getBounds().width > 1000`), 'the window filling the screen')
    }
  } catch (error) {
    it.kill()
    throw new Error(`${error.message}\n${it.output}`, { cause: error })
  }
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
  // On an Xvfb screen of its own, so never on the person's screen; and closing the window quits here, as it doesn't on a Mac.
  if (process.platform !== 'linux') throw new Error('e2e-page-dies.mjs runs on Linux only')
  if (spawnSync('which', ['Xvfb']).status !== 0) throw new Error('Xvfb is needed, so no window opens on the screen')
  const dir = mkdtempSync(join(e2eFolder(), 'mail-e2e-'))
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
    // And one sent while the service is slow to keep it: what was typed last has reached only the page.
    await test({ holdSaves: true })
    await mail.write('uma@example.org', 'Not kept yet', 'Its first words')
    await pause(1300)
    await mail.main(`win.webContents.insertText(', and its last.')`)
    await mail.send('Not kept yet')
    await until(async () => (await mail.composing()).length === 1, 'in the Outbox')
    assert.ok(!(await test()).drafts.some(d => d.subject === 'Not kept yet'), 'the service hasn’t kept it')
    await mail.shot('1-before')
    let at = Date.now()
    await mail.die()
    await test({ holdSaves: false })
    await until(() => mail.said('The page is back') === 1, 'the page back')
    await mail.lists()
    console.log(`ok - page dies: its list was back ${Date.now() - at} ms after it was killed, by itself`)
    await mail.composes('Handed over', 'In its Undo wait', 'Not kept yet', 'Still writing')
    await mail.text('3 messages you had sent may not have gone, so they’re open again.')
    assert.ok(await mail.page(`document.body.textContent.includes('The first words, saved.')`), 'with the draft’s words')
    assert.ok(await mail.page(`document.body.textContent.includes('Its first words, and its last.')`), 'and all the words of the one not kept yet')
    // Longer than the Undo wait: what waited isn't sent by itself, and what was handed over isn't sent again.
    await pause(11000)
    await mail.shot('2-back')
    assert.deepEqual(await sent(), ['Handed over'], 'nothing sent unasked')
    await test({ hold: false })
    await until(async () => !(await test()).drafts.some(d => d.subject === 'Handed over'), 'the one handed over, gone')
    await mail.send('Handed over')
    await mail.send('In its Undo wait')
    await mail.send('Not kept yet')
    await until(async () => (await sent()).length === 4, 'all asked for again', 15000)
    await mail.text('An earlier try had sent this message, so it wasn\'t sent again.')
    const { sends } = await test()
    assert.equal(sends.slice(1).filter(s => s.sendId === sends[0].sendId).length, 1, 'under the same send id')
    assert.ok(sends.slice(1).every(s => s.retry), 'each a retry, which the service looks for first')
    await until(async () => (await test()).drafts.length === 1, 'all gone, the draft left')
    console.log('ok - page dies: one in its Undo wait, one the service had and one it hadn’t kept yet, open again, nothing sent unasked, each sent once')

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
    assert.match(question.detail, /A message you had sent may not have gone. It’s kept/, 'the one told of before the page died again')
    assert.equal(question.answered, undefined, 'it waits for an answer')
    assert.equal(mail.said('The page is back'), 2, 'and the page isn’t loaded by itself')
    await mail.screen('3-asked')
    await mail.main(`void require('electron').app.emit('second-instance')`)
    await until(() => mail.said('The page is back') === 3, 'the page back as Mail is opened again')
    await until(() => mail.main('asked[0].answered !== undefined'), 'the question gone')
    await mail.lists()
    await mail.composes('Still writing', 'Turned down')
    await mail.text('A message you had sent may not have gone, so it’s open again.')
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
    assert.equal((await sent()).length, 5, 'and nothing more was sent')

    // 5. Stopped from outside with a message waiting (#494): nothing asked, and the next start says that it is open again.
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Turned down')
    await mail.write('kai@example.org', 'Stopped before it went', 'Kept.')
    await mail.send('Stopped before it went')
    await mail.composes('Still writing', 'Turned down')
    mail.app.kill('SIGTERM')
    await mail.quits()
    assert.equal(mail.said('Quitting: 1 waiting message kept'), 1, 'the log says how many')
    assert.equal((await sent()).length, 5, 'it wasn’t sent')
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Stopped before it went', 'Turned down')
    await mail.text('Mail stopped and opened again. A message you had sent may not have gone, so it’s open again.')
    // Again, its page stopped first, as when a whole session is.
    await mail.send('Stopped before it went')
    await mail.composes('Still writing', 'Turned down')
    await mail.main(`{ win.webContents.once('render-process-gone', () => process.kill(process.pid, 'SIGTERM')); win.webContents.forcefullyCrashRenderer() }`)
    await mail.quits()
    assert.equal(mail.said('Quitting: 1 waiting message kept'), 1, 'the log says how many')
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Stopped before it went', 'Turned down')
    await mail.text('Mail stopped and opened again. A message you had sent may not have gone, so it’s open again.')
    mail.app.kill('SIGTERM')
    await mail.quits()
    assert.equal(mail.said('waiting message'), 0, 'none waits now')
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Stopped before it went', 'Turned down')
    await pause(1500)
    assert.ok(!(await mail.page(`document.body.textContent.includes('Mail stopped and opened again')`)), 'and it is said once')
    const quitAsking = `{ const { app, dialog } = require('electron'); const { showMessageBox } = dialog; globalThis.quitAsked = []; dialog.showMessageBox = (...args) => (quitAsked.push(args.at(-1).message), showMessageBox.apply(dialog, args)); void app.quit() }`
    // With Quit's own question on the screen, and nobody there to answer (#541): Mail goes on under it, hears the SIGTERM,
    // and closes it.
    await mail.send('Stopped before it went')
    await mail.composes('Still writing', 'Turned down')
    await mail.main(quitAsking)
    await until(() => mail.main('quitAsked.length === 1'), 'the question')
    assert.equal(await mail.main('quitAsked[0]'), 'A message is still in the Outbox.')
    await pause(1000)
    assert.equal(await mail.page('1 + 1'), 2, 'the page goes on under it')
    assert.equal(await mail.main('win.isEnabled()'), false, 'and nobody can write or send in it meanwhile')
    assert.equal(mail.said('Mail quit'), 0, 'nobody answered')
    mail.app.kill('SIGTERM')
    await mail.quits()
    assert.equal(mail.said('Quitting: 1 waiting message kept'), 1, 'the log says how many')
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Stopped before it went', 'Turned down')
    // Its page dying under the question: nothing is left to ask, and Mail quits.
    await mail.send('Stopped before it went')
    await mail.composes('Still writing', 'Turned down')
    await mail.main(quitAsking)
    await until(() => mail.main('quitAsked.length === 1'), 'the question')
    await pause(500)
    await mail.die()
    await mail.quits()
    assert.equal(mail.said('Loading the page again'), 0, 'no page loaded for a window about to go')
    mail = await launch(dir)
    await mail.lists()
    await mail.composes('Still writing', 'Stopped before it went', 'Turned down')
    await mail.main(`require('electron').dialog.showMessageBox = async () => ({ response: 1 }); void require('electron').app.quit()`)
    await mail.quits()
    console.log('ok - page dies: stopped by a SIGTERM with a message waiting, it asked nothing, or closed the question already asked, and the message is open again at the next start')

    // 6. An invitation, which is no draft.
    const before = (await sent()).length
    mail = await launch(dir)
    await mail.lists()
    // Those open again take the keyboard as they come: all there first, or what is typed below goes to one of them.
    await mail.composes('Still writing', 'Stopped before it went', 'Turned down')
    await mail.page(`[...document.querySelectorAll('button')].find(b => /invit/i.test(b.getAttribute('aria-label') ?? b.textContent)).click()`)
    await until(() => mail.page(`Boolean(document.querySelector('form.new-invite'))`), 'the invitation’s window')
    for (const [what, value] of [['What', 'Planning'], ['Guests', 'kai@example.org']]) {
      await mail.page(`[...document.querySelectorAll('form.new-invite input')].find(i => i.labels?.[0]?.textContent.includes('${what}')).focus()`)
      await mail.main(`win.webContents.insertText(${JSON.stringify(value)})`)
    }
    await mail.page(`document.querySelector('form.new-invite').requestSubmit()`)
    await until(() => mail.page(`!document.querySelector('form.new-invite')`), 'in the Outbox')
    await mail.die()
    await until(() => mail.said('The page is back') === 1, 'the page back')
    await mail.lists()
    await mail.text('Not sent to kai@example.org. Mail stopped before it went. Send again to send it.')
    assert.equal(mail.said('kept nowhere else'), 0, 'it was kept')
    mail.app.kill('SIGTERM')
    await mail.quits()
    assert.equal(mail.said('Quitting: 1 waiting message kept'), 1, 'nothing asked')
    mail = await launch(dir)
    await mail.lists()
    await mail.text('Not sent to kai@example.org. Mail stopped before it went. Send again to send it.')
    await pause(11000)
    assert.equal((await sent()).length, before, 'not sent unasked')
    await mail.page(`[...document.querySelectorAll('.mail-side button, .mail-side a')].find(b => b.textContent.includes('Outbox')).click()`)
    await until(() => mail.page(`Boolean(document.querySelector('.outbox-row'))`), 'the Outbox’s list')
    await mail.shot('6-invitation')
    // Open to edit as Mail is stopped: in the Outbox again all the same.
    await mail.page(`[...document.querySelectorAll('.outbox-row button')].find(b => b.textContent.includes('Edit')).click()`)
    await until(() => mail.page(`Boolean(document.querySelector('form.new-invite'))`), 'its window')
    await pause(1000)
    mail.app.kill('SIGTERM')
    await mail.quits()
    mail = await launch(dir)
    await mail.lists()
    await mail.text('Not sent to kai@example.org. Mail stopped before it went. Send again to send it.')
    await mail.page(`[...document.querySelectorAll('.mail-side button, .mail-side a')].find(b => b.textContent.includes('Outbox')).click()`)
    await until(() => mail.page(`Boolean(document.querySelector('.outbox-row'))`), 'the Outbox’s list')
    await mail.page(`[...document.querySelectorAll('.outbox-row button')].find(b => b.textContent.includes('Send again')).click()`)
    await until(async () => (await sent()).length === before + 1, 'sent when asked', 15000)
    await until(() => mail.page(`!document.querySelector('.outbox-row')`), 'the Outbox empty')
    assert.equal(await mail.page(`Object.keys(localStorage).filter(k => k.startsWith('mail.outbox:')).length`), 0, 'and kept no more')
    mail.app.kill('SIGTERM')
    await mail.quits()
    console.log('ok - page dies: an invitation waiting is back in the Outbox after the page died and after a SIGTERM, open to edit or not, and goes once, when asked')
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output ?? ''}`, { cause: error })
  } finally {
    if (mail && mail.app.exitCode === null) mail.kill()
    service.kill()
  }
}

if (runDirectly(import.meta)) {
  if (!existsSync(join(root, 'electron', 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  await pageDies()
}
