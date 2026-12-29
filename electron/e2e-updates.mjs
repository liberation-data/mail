#!/usr/bin/env node
// Restart to update (#20) in the real app, on Linux on an Xvfb screen of its own (xvfb-run.mjs), so never on the
// person's screen: a made-up GitHub and updater (MAIL_TEST_UPDATES), which only write down when they are asked to
// install, and made-up mail from a stand-in service (e2e-service.mjs). Nothing is downloaded, installed or sent anywhere.
//
//   1. nothing is asked of GitHub by itself as Mail starts; asked by hand, the version is announced once downloaded;
//   2. with a message being sent and a draft open, Restart to update asks first: Cancel installs nothing, and Mail, the
//      message and the draft are as they were;
//   3. a draft grown too large to save just before quitting (#454) is asked about once the drafts were to be saved: Cancel
//      leaves Mail as it was;
//   4. once the message has gone, it saves the draft's last words and quits, and only then installs; sent once;
//   5. the version it quit to install kept before it installs; started again still older, as Windows here, Mail says
//      nothing while the installer may be at work (#716), then once that it couldn't update (#715), and the next start
//      says nothing.
//
//   node electron/e2e-updates.mjs          (Linux only; needs npm run build:electron; npm run electron:test runs it too)
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import { e2eFolder } from './test-temp.mjs'
import { launch, until } from './e2e-page-dies.mjs'
import { runDirectly } from './run-directly.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')

export async function restartsToUpdate() {
  if (process.platform !== 'linux') throw new Error('e2e-updates.mjs runs on Linux only')
  if (spawnSync('which', ['Xvfb']).status !== 0) throw new Error('Xvfb is needed, so no window opens on the screen')
  const dir = mkdtempSync(join(e2eFolder(), 'mail-e2e-'))
  const did = join(dir, 'did.txt')
  const standIn = join(dir, 'updates.cjs')
  writeFileSync(standIn, `
    const fs = require('fs');
    const { app } = require('electron');
    const did = what => fs.appendFileSync(${JSON.stringify(did)}, what + '\\n');
    module.exports = {
      installed: { kind: 'win', arch: 'x64', tool: null },
      get: async url => (did('asked ' + url), Buffer.from(JSON.stringify({ tag_name: 'v99.0.0', draft: false, prerelease: false, assets: [{ name: 'latest.yml' }] }))),
      installer: { download: async version => did('downloaded ' + version), stage: async () => did('staged'), install: () => (did('installed ' + JSON.parse(fs.readFileSync(require('path').join(app.getPath('userData'), 'updates.json'), 'utf8')).installing), app.quit()) },
    };
  `)
  const port = await svc.freePort()
  const command = join(dir, 'mail-service')
  writeFileSync(command, `import(${JSON.stringify(join(import.meta.dirname, 'e2e-service.mjs'))})\n`)
  const service = spawn(process.execPath, [command, 'serve', '--port', String(port)], { env: { ...process.env, MAIL_DB: join(dir, 'mail.db') }, stdio: ['ignore', 'inherit', 'inherit'] })
  const url = `http://127.0.0.1:${port}`
  const test = async body => (await fetch(`${url}/test`, body ? { method: 'POST', body: JSON.stringify(body) } : {})).json()
  const done = () => (existsSync(did) ? readFileSync(did, 'utf8').trim().split('\n') : [])
  let mail = null
  try {
    await svc.waitForService(url)
    mail = await launch(dir, { MAIL_TEST_UPDATES: standIn })
    await mail.lists()
    assert.deepEqual(done(), [], 'nothing asked as Mail starts')
    await mail.page('mailNative.updates.check()')
    await mail.text('Version 99.0.0 is ready')
    assert.deepEqual(done(), ['asked https://api.github.com/repos/liberation-data/mail/releases/latest', 'downloaded 99.0.0'])
    console.log('ok - updates: nothing asked at the start; asked by hand, downloaded and announced')

    await test({ hold: true })
    await mail.write('tess@example.org', 'Being sent', 'On its way.')
    await mail.send('Being sent')
    await until(async () => (await test()).sends.length === 1, 'handed to the service', 15000)
    await mail.write('sam@example.org', 'Still writing', 'The first words,')
    await mail.main(`{ globalThis.leaving = []; require('electron').dialog.showMessageBox = async (...args) => (leaving.push(args.at(-1).message), { response: 0 }) }`)
    const restart = () => mail.page(`[...document.querySelectorAll('.update-notice button')].find(b => b.textContent === 'Restart to update').click()`)
    await restart()
    await until(() => mail.main('leaving.length === 1'), 'the question')
    assert.equal(await mail.main('leaving[0]'), 'A message is still in the Outbox.')
    await mail.text('Restart to update')
    assert.ok(!done().some(d => d === 'staged' || d.startsWith('installed')), 'cancelled: nothing made ready or installed')
    await mail.composes('Still writing')
    assert.equal(mail.said('Quitting'), 0, 'and Mail runs on')
    console.log('ok - updates: with a message being sent, Restart to update asks, and Cancel changes nothing')

    // One sent as closing the window saves the drafts: asked about, and after Cancel the next close saves them again.
    await mail.main(`{
      const { ipcMain } = require('electron');
      const page = { sender: win.webContents, senderFrame: win.webContents.mainFrame };
      const { send } = win.webContents;
      globalThis.flushes = 0;
      win.webContents.send = function (what, ...rest) {
        if (what === 'mail:flush-drafts') flushes++;
        return send.call(this, what, ...rest);
      };
      globalThis.closeAsOneIsSent = () => {
        ipcMain.emit('mail:outbox', page, 0);
        win.close();
        ipcMain.emit('mail:outbox', page, 1);
      };
    }`)
    for (const times of [1, 2]) {
      await mail.main('closeAsOneIsSent()')
      await until(() => mail.main(`leaving.length === ${1 + times}`), 'the question as the window closes')
      assert.equal(await mail.main('flushes'), times, 'the drafts saved at each close')
    }
    console.log('ok - updates: a close called off once the drafts were saved has the next one save them again')

    await test({ hold: false })
    await until(async () => !(await test()).drafts.some(d => d.subject === 'Being sent'), 'the message gone')

    const words = async js => mail.page(`{ const p = [...document.querySelectorAll('form.compose')].at(-1).querySelector('[contenteditable] p'); p.textContent = ${js} }`)
    const asked = await mail.main('leaving.length')
    const stayed = mail.said('Not quitting after all')
    await words(`'words '.repeat(1_900_000)`)
    const at = Date.now()
    await mail.main(`void require('electron').app.quit()`)
    await until(() => mail.main(`leaving.length === ${asked + 1}`), 'the question about the draft too large to save')
    const took = Date.now() - at
    assert.equal(await mail.main('leaving.at(-1)'), 'A draft is too large to save.')
    await until(() => mail.said('Not quitting after all') === stayed + 1, 'Mail still there')
    await mail.text('This draft is too large to save')
    await words(`'The first words,'`)
    await until(async () => !(await mail.page(`document.body.textContent.includes('This draft is too large to save')`)), 'saved again once it fits')
    console.log(`ok - updates: a draft just grown too large to save is asked about (${took} ms), and Cancel leaves Mail as it was`)

    await mail.page(`[...document.querySelectorAll('form.compose')].at(-1).querySelector('[contenteditable]').focus()`)
    await mail.main(`win.webContents.insertText(' and the last.')`)
    await restart()
    await until(() => done().some(d => d.startsWith('installed')), 'installed')
    await mail.ended()
    const { sends, drafts } = await test()
    // The version to install was kept before it was handed over.
    assert.deepEqual(done().slice(2), ['staged', 'installed 99.0.0'])
    assert.deepEqual(sends.map(s => s.subject), ['Being sent'], 'sent once')
    assert.match(drafts.find(d => d.subject === 'Still writing').html, /and the last\./, 'the draft’s last words kept')
    const log = mail.output
    assert.ok(log.indexOf('Quitting') < log.indexOf('Mail stopped, to be updated') && log.indexOf('Mail stopped, to be updated') < log.indexOf('Installing the new version'), 'installed last')
    console.log('ok - updates: once it has gone, the draft is saved, Mail quits, and only then is the new version installed')

    // The stand-in installed nothing, so Mail starts again on the version it was: the update failed (#715).
    const failed = 'Mail couldn’t update to 99.0.0. Download it from the release page.'
    const says = () => mail.page(`document.body.textContent.includes(${JSON.stringify(failed)})`)
    mail = await launch(dir, { MAIL_TEST_UPDATES: standIn })
    await mail.lists()
    assert.equal(await says(), false, 'nothing said while the installer may be at work')
    const choices = join(await mail.main(`require('electron').app.getPath('userData')`), 'updates.json')
    mail.kill()
    await mail.exited
    const kept = JSON.parse(readFileSync(choices, 'utf8'))
    assert.equal(kept.installing, '99.0.0', 'still kept')
    writeFileSync(choices, JSON.stringify({ ...kept, installingAt: kept.installingAt - 3 * 60_000 }))
    mail = await launch(dir, { MAIL_TEST_UPDATES: standIn })
    await mail.lists()
    await mail.text(failed)
    mail.kill()
    await mail.exited
    mail = await launch(dir, { MAIL_TEST_UPDATES: standIn })
    await mail.lists()
    assert.equal(await says(), false, 'said once only')
    console.log('ok - updates: started again on the old version, Mail says once, when the installer has had its time, that it couldn’t update')
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output ?? ''}`, { cause: error })
  } finally {
    if (mail && mail.app.exitCode === null) mail.kill()
    service.kill()
  }
}

if (runDirectly(import.meta)) {
  if (!existsSync(join(import.meta.dirname, 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  await restartsToUpdate()
}
