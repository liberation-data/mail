#!/usr/bin/env node
// What the page keeps on the disk, for real (#814): Chromium's localStorage LevelDB files read after each step, on Linux
// on an Xvfb screen of its own (xvfb-run.mjs), so never on the person's screen. Made-up mail and two made-up accounts,
// from a stand-in service (e2e-service.mjs): nothing is sent anywhere.
//
//   1. a draft's copy that Mail before kept in localStorage moves to the app's files (page-copies.cjs) as Mail starts,
//      and its bytes are gone from the LevelDB files;
//   2. a value removed from localStorage stays in those files, as Chromium leaves it until they compact (the issue);
//   3. signing out of an account deletes its copies' folder, and has the page's storage written anew: the removed value,
//      and the account's address, are gone from the files; a preference kept there stays, also after a reload;
//   4. a profile whose files hold only values removed by a Mail before the fix (#870), with no copy left to move: the
//      first start writes the page's storage anew all the same, so no file of it holds them, the preference stays, and
//      a second start doesn't write it anew again.
//
//   node electron/e2e-page-storage.mjs     (Linux only; needs npm run build:electron; npm run electron:test runs it too)
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join } from 'node:path'
import assert from 'node:assert/strict'
import '../test/thisComputerOnly.cjs'
import { e2eFolder } from './test-temp.mjs'
import { launch, until } from './e2e-page-dies.mjs'
import { runDirectly } from './run-directly.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const { folderOf } = require('./page-copies.cjs')

const BOB = 'bob@example.org'
const COPY_MARK = 'e2e-copy-marker-7f3a'
const REMOVED_MARK = 'e2e-removed-marker-91c2'
const DRAFT_ID = 'd-00000000e2e00001'
// Made up, for #870: values a Mail before removed from the page's storage, left in its files.
const OLD_OUTBOX_MARK = 'MARKER-870-outbox-5d1e'
const OLD_WHERE_MARK = 'MARKER-870-where-b07a'
const AGAIN_MARK = 'MARKER-870-again-c3f9'
// Where the page notes that its storage was written anew once (src/pageStorage.ts).
const WRITTEN_ANEW = 'mail.pageStorageWrittenAnew'

/** Whether [text] is in any file under the profile's Local Storage, as Latin-1 or as UTF-16. */
function inLocalStorage(profile, text) {
  const files = dir => (existsSync(dir) ? readdirSync(dir).flatMap(name => {
    const path = join(dir, name)
    return statSync(path).isDirectory() ? files(path) : [path]
  }) : [])
  return files(join(profile, 'Local Storage')).some(path => {
    const bytes = readFileSync(path)
    return bytes.includes(Buffer.from(text, 'latin1')) || bytes.includes(Buffer.from(text, 'utf16le'))
  })
}

/** Whether [text] is in Chromium's localStorage files of the profile, as Latin-1 or as UTF-16 (as it keeps values). */
function inLevelDb(profile, text) {
  const dir = join(profile, 'Local Storage', 'leveldb')
  if (!existsSync(dir)) return false
  return readdirSync(dir).some(name => {
    const bytes = readFileSync(join(dir, name))
    return bytes.includes(Buffer.from(text, 'latin1')) || bytes.includes(Buffer.from(text, 'utf16le'))
  })
}

export async function pageStorage() {
  if (process.platform !== 'linux') throw new Error('e2e-page-storage.mjs runs on Linux only')
  if (spawnSync('which', ['Xvfb']).status !== 0) throw new Error('Xvfb is needed, so no window opens on the screen')
  const dir = mkdtempSync(join(e2eFolder(), 'mail-e2e-'))
  const port = await svc.freePort()
  const command = join(dir, 'mail-service')
  writeFileSync(command, `import(${JSON.stringify(join(import.meta.dirname, 'e2e-service.mjs'))})\n`)
  const service = spawn(process.execPath, [command, 'serve', '--port', String(port)], { env: { ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_TEST_SECOND_ACCOUNT: BOB }, stdio: ['ignore', 'inherit', 'inherit'] })
  const url = `http://127.0.0.1:${port}`
  const test = async body => (await fetch(`${url}/test`, body ? { method: 'POST', body: JSON.stringify(body) } : {})).json()
  const profile = join(dir, 'config', 'liberation-mail')
  const copy = join(profile, 'page-copies', folderOf(BOB), `draft-${DRAFT_ID}.json`)
  const flush = () => mail.main(`require('electron').session.defaultSession.flushStorageData()`)
  /** Waits for [text] to be in the files, Chromium asked to write what it has. */
  const written = (text, what) => until(async () => (await flush(), inLevelDb(profile, text)), what)
  let mail = null
  try {
    await svc.waitForService(url)
    mail = await launch(dir)
    await mail.lists()

    // 1. A copy as Mail before kept it, its saves held so it stays one: moved to the app's files as the page starts again.
    await test({ holdSaves: true })
    const draft = { id: DRAFT_ID, rev: 2, account: BOB, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: '', subject: COPY_MARK, html: '<p>Made up</p>', attachments: [], sendId: null, open: false, modifiedAt: 1 }
    await mail.page(`localStorage.setItem('mail.draftCopy:${DRAFT_ID}', ${JSON.stringify(JSON.stringify(draft))}); localStorage.setItem('mail.newestFirst', '0'); true`)
    await written(COPY_MARK, 'the copy in localStorage’s files to begin with')
    await mail.main(`win.webContents.reload()`)
    // The storage written anew as the page starts: nothing of it read it cleared, as the first look would be shown again.
    await until(() => mail.page(`document.querySelector('.first-look') ? 'look' : document.body.textContent.includes('The walk on Saturday') && 'mail'`), 'the first look, or Mail’s list').then(seen => assert.equal(seen, 'mail', 'the first look isn’t shown again'))
    await until(() => existsSync(copy), 'the copy moved to the app’s files')
    assert.ok(readFileSync(copy, 'utf8').includes(COPY_MARK))
    await until(async () => (await flush(), !inLevelDb(profile, COPY_MARK)), 'the copy’s bytes gone from localStorage’s files')

    // 2. Removed from localStorage, a value stays in its files.
    await mail.page(`localStorage.setItem('mail.e2eMarker', '${REMOVED_MARK}'); localStorage.setItem('desk.mail.sidebar.mail.account.${BOB}', 'folded'); true`)
    await written(REMOVED_MARK, 'the value in the files')
    await mail.page(`localStorage.removeItem('mail.e2eMarker'); true`)
    // Written to the disk as Chromium writes (flushStorageData only asks it to, sooner): given a moment.
    await new Promise(resolve => setTimeout(resolve, 1000))
    await flush()
    assert.ok(inLevelDb(profile, REMOVED_MARK), 'a removed value is still in the files (Chromium compacts them later)')

    // 3. Signed out of: its copies' folder goes, and the page's storage is written anew.
    await test({ holdSaves: false })
    await mail.main(`win.webContents.send('mail:open-accounts')`)
    const signOut = `[...document.querySelectorAll('.account')].find(s => s.textContent.includes(${JSON.stringify(BOB)}))?.querySelector('.account-actions button:last-child')`
    await until(() => mail.page(`${signOut}?.textContent === 'Sign out…'`), 'the account’s Sign out…')
    await mail.page(`${signOut}.click(); true`)
    const confirm = `[...document.querySelectorAll('[role="alertdialog"] button')].find(b => b.textContent === 'Sign out')`
    await until(() => mail.page(`!!${confirm}`), 'the question')
    await mail.page(`${confirm}.click(); true`)
    await until(() => !existsSync(join(profile, 'page-copies', folderOf(BOB))), 'its copies’ folder deleted')
    await until(async () => (await flush(), !inLevelDb(profile, REMOVED_MARK)), 'the removed value’s bytes gone')
    assert.ok(!inLevelDb(profile, BOB), 'nothing in the files names the account')
    assert.equal(await mail.page(`localStorage.getItem('mail.newestFirst')`), '0', 'a preference stays')
    await mail.main(`win.webContents.reload()`)
    await mail.lists()
    assert.equal(await mail.page(`localStorage.getItem('mail.newestFirst')`), '0', 'and stays after a reload')

    // 4. As a Mail before the fix left it (#870): values it removed (an Outbox copy, where Mail was left) in the files,
    // no copy left to move, and the page's storage never written anew at a start.
    await mail.page(`localStorage.setItem('mail.outbox:s-870', '${OLD_OUTBOX_MARK}'); localStorage.setItem('mail.whereLeft', JSON.stringify({ place: '${OLD_WHERE_MARK}', threads: [] })); true`)
    await written(OLD_OUTBOX_MARK, 'the Outbox copy in the files')
    await written(OLD_WHERE_MARK, 'where Mail was left in the files')
    await mail.page(`localStorage.removeItem('mail.outbox:s-870'); localStorage.removeItem('mail.whereLeft'); localStorage.removeItem('${WRITTEN_ANEW}'); true`)
    await new Promise(resolve => setTimeout(resolve, 1000))
    await flush()
    await mail.main(`require('electron').app.quit()`)
    await mail.quits()
    for (const mark of [OLD_OUTBOX_MARK, OLD_WHERE_MARK]) assert.ok(inLevelDb(profile, mark), `${mark}, removed, is still in the files`)
    mail = await launch(dir)
    await mail.lists()
    for (const mark of [OLD_OUTBOX_MARK, OLD_WHERE_MARK]) await until(async () => (await flush(), !inLocalStorage(profile, mark)), `${mark}’s bytes gone from every file of the page’s storage`)
    assert.equal(await mail.page(`localStorage.getItem('mail.newestFirst')`), '0', 'the preference stays')
    assert.equal(await mail.page(`localStorage.getItem('mail.firstLook') !== null`), true, 'and the first look is still seen')
    assert.notEqual(await mail.page(`localStorage.getItem('${WRITTEN_ANEW}')`), null, 'noted as written anew')

    // A second start doesn't write it anew again: a value removed now stays in the files, as Chromium leaves it.
    await mail.page(`localStorage.setItem('mail.e2eAgain', '${AGAIN_MARK}'); true`)
    await written(AGAIN_MARK, 'the value in the files')
    await mail.page(`localStorage.removeItem('mail.e2eAgain'); true`)
    await new Promise(resolve => setTimeout(resolve, 1000))
    await flush()
    await mail.main(`require('electron').app.quit()`)
    await mail.quits()
    assert.ok(inLevelDb(profile, AGAIN_MARK), 'removed, it is still in the files')
    mail = await launch(dir)
    await mail.lists()
    await new Promise(resolve => setTimeout(resolve, 2000))
    await flush()
    assert.ok(inLevelDb(profile, AGAIN_MARK), 'the second start didn’t write the page’s storage anew')
    assert.equal(await mail.page(`localStorage.getItem('mail.newestFirst')`), '0', 'the preference stays')
    console.log('Page storage: copies moved to the app’s files, signing out leaves nothing of the account in localStorage’s files, and the first start with the fix writes it anew once')
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output ?? ''}`, { cause: error })
  } finally {
    mail?.kill()
    service.kill()
  }
}

if (runDirectly(import.meta)) {
  if (!existsSync(join(import.meta.dirname, 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  await pageStorage()
}
