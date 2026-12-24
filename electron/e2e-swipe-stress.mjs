#!/usr/bin/env node
// Swipes recorded on a real Magic Mouse (#397, part of #220) played into the real Mail window, off screen (an Xvfb screen
// of its own, xvfb-run.mjs, through e2e-page-dies.mjs's launch), over a long inbox of made-up threads from a stand-in
// service (e2e-swipe-service.mjs): nothing is sent anywhere. Each recording's wheel steps go in through DevTools
// (Input.dispatchMouseEvent, mouseWheel) at their real timing, over the row where the real one was, with the page's CPU
// slowed 1, 2, 4 and 6 times (Emulation.setCPUThrottlingRate), so that a row leaving makes a real stall: Chromium itself
// then delays, bunches or drops the steps that come meanwhile. What the swipe did is read from its own log
// (MAIL_SWIPE_LOG=1), and what was sent to Trash from the service; each commit is judged against the recording's strokes
// (src/swipeStrokes.ts): a second commit by one stroke, or a row moved by a stroke after its commit, is a carry-over; a
// stroke the person committed that commits nothing here is a dead swipe.
//
//   npm run swipe:stress                       (Linux; needs npm run build:electron)
//   MAIL_SWIPE_STRESS_RATES=1,4                the CPU slowdowns to play at (1,2,4,6)
//   MAIL_SWIPE_STRESS_RECORDINGS=capture-28    only these (every recording with a commit)
//   MAIL_SWIPE_STRESS_OUT=<file>               the table as JSON there too
//
// Steps only down (none across) are left out: sent through DevTools, which gives a wheel event no phase, they latched
// Chromium's wheel to a vertical gesture and the steps across after them reached the page as nothing, which a real
// mouse's do not. The list is kept from scrolling (overflow hidden), so what is under the pointer stays where the
// recording had it. Rows by where they were, as `pos % ROWS_SHOWN`, so the pointer stays over the window's rows; gaps
// longer than IDLE_MS are cut to it.
import { spawn } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join } from 'node:path'
import { launch, until } from './e2e-page-dies.mjs'
import { e2eFolder } from './test-temp.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const root = join(import.meta.dirname, '..')
const { KNOWN_CARRY, label, unknownCarryOvers } = await import('../src/swipeStrokes.ts')

const RECORDINGS = {
  'capture-1': 'src/fixtures/swipe-capture-1.jsonl',
  'capture-2': 'src/fixtures/swipe-capture-2.jsonl',
  'reported-3': 'src/fixtures/swipe-capture-3.jsonl',
  // Known to carry over now and then (#514: steps DevTools drops restart the push's stroke): played and reported as
  // KNOWN, but that stroke's carry-overs don't fail the run (KNOWN_CARRY); any other does.
  'capture-55': 'src/fixtures/swipe-capture-55.jsonl',
  ...Object.fromEntries(['5', '6a', '6b', '7', '24', '28', '32'].map(n => [`capture-${n}`, `src/fixtures/swipe-stress/capture-${n}.jsonl`])),
}
const RATES = (process.env.MAIL_SWIPE_STRESS_RATES ?? '1,2,4,6').split(',').map(Number)
const ONLY = process.env.MAIL_SWIPE_STRESS_RECORDINGS?.split(',')
const ROWS_SHOWN = 8
const IDLE_MS = 2600

/** The steps to play: those across, gaps cut, each to a row on screen. */
function playable(rec) {
  const out = []
  let t = 0
  let prev = null
  for (const s of rec.steps.filter(s => s.dx !== 0)) {
    if (prev) t += Math.min(IDLE_MS, s.t - prev.t)
    out.push({ ...s, t, pos: (s.pos ?? 0) % ROWS_SHOWN })
    prev = s
  }
  return out
}

/** What came of one play: each commit by stroke, carry-overs and dead strokes, from the swipe's log and the steps sent. */
function judge(rec, sent, lines, timeOrigin) {
  const records = lines.map(l => JSON.parse(l.slice(l.indexOf('swipe-log {') + 'swipe-log '.length)))
  // A step as the page got it, by the time it was made (the latest step sent by then: Chromium bunches them so).
  const strokeAt = t => {
    const at = timeOrigin + t
    let s = -1
    for (const e of sent) if (e.at <= at + 2) s = e.stroke
    return s
  }
  const commits = []
  const carryOvers = []
  let stroke = -1
  let committed = null
  for (const r of records) {
    if (r.k === 'wheel') {
      stroke = strokeAt(r.t)
      if (committed && stroke === committed.stroke && r.did === 'moves' && r.row !== committed.row && !carryOvers.some(c => c.kind === 'moved' && c.row === r.row && c.stroke === stroke))
        carryOvers.push({ stroke, kind: 'moved', row: r.row, x: r.x })
      if (committed && stroke !== committed.stroke) committed = null
    }
    if (r.k === 'commit' && !r.ignored) {
      if (commits.some(c => c.stroke === stroke)) carryOvers.push({ stroke, kind: 'commit', row: r.row })
      commits.push({ stroke, row: r.row })
      committed = { stroke, row: r.row }
    }
  }
  const made = new Set(commits.map(c => c.stroke))
  return { commits, carryOvers, dead: [...rec.intended].filter(s => !made.has(s)), extra: [...made].filter(s => !rec.intended.has(s)) }
}

export async function swipeStress() {
  if (process.platform !== 'linux') throw new Error('e2e-swipe-stress.mjs runs on Linux only')
  if (!existsSync(join(root, 'electron', 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  const dir = mkdtempSync(join(e2eFolder(), 'mail-swipe-'))
  const port = await svc.freePort()
  const command = join(dir, 'mail-service')
  writeFileSync(command, `import(${JSON.stringify(join(import.meta.dirname, 'e2e-swipe-service.mjs'))})\n`)
  const service = spawn(process.execPath, [command, 'serve', '--port', String(port)], { env: { ...process.env, MAIL_DB: join(dir, 'mail.db') }, stdio: ['ignore', 'inherit', 'inherit'] })
  const url = `http://127.0.0.1:${port}`
  const test = async body => (await fetch(`${url}/test`, body ? { method: 'POST', body: JSON.stringify(body) } : {})).json()
  const table = {}
  let mail = null
  // Stopped on a signal too, which `finally` doesn't see: exiting kills the app (launch) and the service.
  process.on('exit', () => service.kill())
  for (const [signal, number] of [['SIGINT', 2], ['SIGTERM', 15], ['SIGHUP', 1]]) process.once(signal, () => process.exit(128 + number))
  try {
    await svc.waitForService(url)
    // A fresh app for each play: after a long one slowed down, DevTools' input to the page stopped arriving...
    const start = async () => {
      if (mail && mail.app.exitCode === null) {
        mail.kill()
        await mail.exited
      }
      // ...and a profile of its own: one kept from the last play kept what that play had done to the list (a short path: Chromium's socket in it has a limit).
      const profile = mkdtempSync(join(e2eFolder(), 'p-'))
      const homes = { HOME: profile, XDG_DATA_HOME: join(profile, 'data'), XDG_CACHE_HOME: join(profile, 'cache'), XDG_STATE_HOME: join(profile, 'state') }
      mail = await launch(profile, { ...homes, MAIL_SWIPE_LOG: '1', MAIL_DB: join(dir, 'mail.db') })
      await until(() => mail.page(`document.querySelectorAll('.swipe').length > ${ROWS_SHOWN}`), 'Mail’s list')
      await new Promise(r => setTimeout(r, 1000))
      await mail.main(`{
        win.setContentSize(1200, 980);
        globalThis.swipeLines = [];
        win.webContents.on('console-message', (_e, _level, message) => { const m = typeof message === 'string' ? message : _e.message; if (m && m.includes('swipe-log {')) swipeLines.push(m) });
        try { win.webContents.debugger.attach('1.3') } catch {}
      }`)
    }
    for (const name of Object.keys(RECORDINGS).filter(n => !ONLY || ONLY.includes(n))) {
      const rec = label(readFileSync(join(root, RECORDINGS[name]), 'utf8'))
      const steps = playable(rec)
      for (const rate of RATES)
      // A play whose steps didn't reach the page (DevTools' input lost: seen with two apps running at once) is played again.
      for (let attempt = 1; attempt <= 3; attempt++) {
        await test({ reset: true })
        await start()
        await mail.page(`for (const el of document.querySelectorAll('*')) if (/auto|scroll/.test(getComputedStyle(el).overflowY)) el.style.overflow = 'hidden'`)
        const layout = await mail.page(`(() => { const rows = [...document.querySelectorAll('.swipe')]; const a = rows[0].getBoundingClientRect(), b = rows[1].getBoundingClientRect(); return { x: a.left + a.width / 2, top: a.top, h: b.top - a.top, timeOrigin: performance.timeOrigin } })()`)
        await mail.main(`win.webContents.debugger.sendCommand('Emulation.setCPUThrottlingRate', { rate: ${rate} })`)
        await mail.main(`swipeLines.length = 0`)
        // Played from the app's main process, each step at its time; none waits for the page to take the one before.
        const sent = await mail.main(`(async () => {
          const steps = ${JSON.stringify(steps.map(s => [s.t, s.dx, s.dy ?? 0, s.pos, s.stroke]))};
          const layout = ${JSON.stringify(layout)};
          const sent = [];
          const start = performance.now() + 200;
          for (const [t, dx, dy, pos, stroke] of steps) {
            const wait = start + t - performance.now();
            if (wait > 1) await new Promise(r => setTimeout(r, wait));
            win.webContents.debugger.sendCommand('Input.dispatchMouseEvent', { type: 'mouseWheel', x: layout.x, y: layout.top + pos * layout.h + layout.h / 2, deltaX: dx, deltaY: dy }).catch(() => {});
            sent.push({ at: Date.now(), stroke });
          }
          await new Promise(r => setTimeout(r, 4000));
          return sent;
        })()`)
        await mail.main(`win.webContents.debugger.sendCommand('Emulation.setCPUThrottlingRate', { rate: 1 })`)
        const lines = await mail.main(`swipeLines.slice()`)
        if (process.env.MAIL_SWIPE_STRESS_SHOTS) {
          writeFileSync(join(process.env.MAIL_SWIPE_STRESS_SHOTS, `${name}-${rate}x.png`), Buffer.from(await mail.main(`win.webContents.capturePage().then(i => i.toPNG().toString('base64'))`), 'base64'))
          console.log(`  page: ${JSON.stringify(await mail.page(`({ y: scrollY, scrolled: [...document.querySelectorAll('*')].filter(e => e.scrollTop || e.scrollLeft).map(e => [e.className, e.scrollTop, e.scrollLeft]), rows: document.querySelectorAll('.swipe').length, url: location.hash })`))}`)
        }
        const trashed = (await test()).changes.filter(c => JSON.stringify(c.change).includes('trash')).flatMap(c => c.threads).length
        const o = judge(rec, sent, lines, layout.timeOrigin)
        const wheel = lines.filter(l => l.includes('"k":"wheel"')).length
        const travel = lines.filter(l => l.includes('"k":"wheel"')).reduce((a, l) => a + Math.abs(JSON.parse(l.slice(l.indexOf('{'))).dx), 0)
        const across = steps.reduce((a, s) => a + Math.abs(s.dx), 0)
        if (travel < 0.9 * across && attempt < 3) {
          console.log(`  again - ${name} at ${rate}x CPU: ${travel} of ${across} px across reached the page`)
          continue
        }
        const cell = { rate, sent: sent.length, got: wheel, travel, across, meant: rec.intended.size, commits: o.commits.length, trashed, carryOvers: o.carryOvers, dead: o.dead, extra: o.extra }
        ;(table[name] ??= []).push(cell)
        console.log(`${unknownCarryOvers(name, o.carryOvers).length ? 'CARRY' : o.carryOvers.length ? `KNOWN (${KNOWN_CARRY[name].issue}) CARRY` : 'ok'} - ${name} at ${rate}x CPU: ${o.commits.length} commits (${trashed} to Trash) of ${rec.intended.size} meant, ${o.carryOvers.length} carry-overs ${JSON.stringify(o.carryOvers)}, dead ${JSON.stringify(o.dead)}, extra (a stroke taken further than recorded) ${JSON.stringify(o.extra)}; ${wheel} of ${sent.length} steps reached the page, ${travel} of ${steps.reduce((a, s) => a + Math.abs(s.dx), 0)} px across`)
        break
      }
    }
    if (process.env.MAIL_SWIPE_STRESS_OUT) writeFileSync(process.env.MAIL_SWIPE_STRESS_OUT, JSON.stringify(table, null, 1))
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output.slice(-4000) ?? ''}`, { cause: error })
  } finally {
    if (mail && mail.app.exitCode === null) mail.kill()
    service.kill()
  }
  return table
}

if (process.argv[1] === import.meta.filename) {
  const table = await swipeStress()
  const carried = Object.entries(table).reduce((a, [name, cells]) => a + cells.reduce((b, c) => b + unknownCarryOvers(name, c.carryOvers).length, 0), 0)
  process.exitCode = carried ? 1 : 0
}
