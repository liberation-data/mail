#!/usr/bin/env node
// How much memory Mail's own processes use (#180), measured as every app on Desk is (@liberation-data/desk/memory: the
// PSS of Electron's main process, renderers, GPU process and utilities, from /proc), in the real app on Linux on an Xvfb
// screen of its own (xvfb-run.mjs), so never on the person's screen. Made-up mail from a stand-in service
// (e2e-service.mjs), so the JVM isn't in it: docs/DESKTOP.md, "The service's memory".
//
//   1. idle: Mail started, its list of 200 messages shown, and left alone;
//   2. after a session: 30 letters read, two searches, a message written and closed, and left alone.
//
//   node electron/e2e-memory.mjs          (Linux only; needs npm run build:electron; npm run electron:test runs it too)
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, writeFileSync } from 'node:fs'
import { readFile, readdir } from 'node:fs/promises'
import { createRequire } from 'node:module'
import { join } from 'node:path'
import { settledAppMemory } from '@liberation-data/desk/memory'
import { e2eFolder } from './test-temp.mjs'
import { launch, until } from './e2e-page-dies.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))

/** How long Mail is left alone before it is measured: what it does after its list shows, and Chromium's own tidying, over. */
const SETTLE_MS = 15_000

export async function memory() {
  if (process.platform !== 'linux') throw new Error('e2e-memory.mjs runs on Linux only')
  if (spawnSync('which', ['Xvfb']).status !== 0) throw new Error('Xvfb is needed, so no window opens on the screen')
  const dir = mkdtempSync(join(e2eFolder(), 'mail-e2e-'))
  const port = await svc.freePort()
  const command = join(dir, 'mail-service')
  writeFileSync(command, `import(${JSON.stringify(join(import.meta.dirname, 'e2e-service.mjs'))})\n`)
  const service = spawn(process.execPath, [command, 'serve', '--port', String(port)], { env: { ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_TEST_LETTERS: '197' }, stdio: ['ignore', 'inherit', 'inherit'] })
  let mail = null
  try {
    await svc.waitForService(`http://127.0.0.1:${port}`)
    mail = await launch(dir)
    await mail.lists()
    // Electron's own, not xvfb-run.mjs's, which started it.
    const pid = await mail.main('process.pid')
    const metrics = () => mail.main(`require('electron').app.getAppMetrics().map(({ pid, type }) => ({ pid, type }))`)
    const measure = async phase => {
      await sleep(SETTLE_MS)
      const m = await settledAppMemory(pid, { readFile, readdir }, { sleep, metrics })
      const each = m.processes.map(p => `${p.kind} ${(p.pssKiB / 1024).toFixed(1)}`).join(', ')
      console.log(`ok - memory, ${phase}: ${m.totalMiB.toFixed(1)} MiB PSS (${each})`)
      return m
    }
    await measure('idle')

    const type = async words => {
      await mail.page(`{ const s = document.querySelector('input[type="search"]'); s.focus(); s.select() }`)
      await mail.main(words ? `win.webContents.insertText(${JSON.stringify(words)})` : `win.webContents.delete()`)
    }
    const rows = '[...document.querySelectorAll(".list-pane [role=option]")]'
    const read = async subject => {
      await until(() => mail.page(`{ const r = ${rows}.find(r => r.querySelector('.row-subject')?.textContent === ${JSON.stringify(subject)}); r?.scrollIntoView(); r?.click(); Boolean(r) }`), `“${subject}” in the list`)
      await until(() => mail.page(`document.querySelector('.reader iframe')?.contentDocument?.querySelector('h1')?.textContent === ${JSON.stringify(subject)}`), `“${subject}” shown`)
    }
    for (let i = 1; i <= 30; i++) await read(`Letter ${i}`)
    for (const n of [150, 175]) {
      await type(`Letter ${n}`)
      await until(() => mail.page(`${rows}.length === 1`), 'one found')
      await read(`Letter ${n}`)
    }
    await type('')
    await mail.lists()
    await mail.write('tess@example.org', 'Written', 'Some words. '.repeat(50))
    await mail.page(`[...document.querySelectorAll('form.compose')].at(-1).closest('[role="dialog"], .desk-window').querySelector('button[aria-label^="Close"]').click()`)
    await until(async () => (await mail.composing()).length === 0, 'Compose closed')
    await measure('after a session')
    await mail.main(`void require('electron').app.quit()`)
    await mail.ended()
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output ?? ''}`, { cause: error })
  } finally {
    if (mail && mail.app.exitCode === null) mail.kill()
    service.kill()
  }
}

if (process.argv[1] === import.meta.filename) {
  if (!existsSync(join(import.meta.dirname, 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  await memory()
}
