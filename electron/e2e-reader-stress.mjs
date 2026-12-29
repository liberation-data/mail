#!/usr/bin/env node
// Choosing the next message while a heavy one is still loading (#520), measured in the real Mail window, off screen (an
// Xvfb screen of its own, xvfb-run.mjs, through e2e-page-dies.mjs's launch), over made-up newsletters from a stand-in
// service (e2e-reader-service.mjs: 80 pictures each, some large, arriving over 2.5 s): nothing is sent anywhere. With
// the page's CPU slowed (Emulation.setCPUThrottlingRate, 4 times by default), a newsletter's row is clicked, then the
// next row [gap] ms later, as clicks come through DevTools (Input.dispatchMouseEvent), so they wait in Chromium's queue
// as a person's do. Measured from the second click, in the page's own clock, at the animation frames that follow:
//
//   selected   the next row drawn as selected;
//   shown      its message drawn, parsed and fitted (its frame taller than its first 80 px);
//   wait       how long the click waited for the page's main thread (Event Timing's input delay);
//   busy       the long tasks on that thread between the two clicks.
//
// Each [gap] (and `idle`, the first newsletter left to finish first) is played with Load images off and on, the median
// of MAIL_READER_RUNS runs. MAIL_READER_TRACE=1 records a Chromium trace of one run of each and says what ran on the
// page's main thread in between, by self time.
//
//   npm run reader:stress                     (Linux; needs npm run build:electron)
//   MAIL_READER_RATE=4                        the CPU slowdown
//   MAIL_READER_GAPS=100,300,idle             the time between the clicks, in ms
//   MAIL_READER_RUNS=3                        runs of each
//   MAIL_READER_IMAGES=off,on                 Load images off, on, or both
//   MAIL_READER_OUT=<file>                    the results as JSON there too
import { spawn } from 'node:child_process'
import { existsSync, mkdtempSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { join } from 'node:path'
import { launch, until } from './e2e-page-dies.mjs'
import { e2eFolder } from './test-temp.mjs'
import { runDirectly } from './run-directly.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const root = join(import.meta.dirname, '..')

const RATE = Number(process.env.MAIL_READER_RATE ?? 4)
const GAPS = (process.env.MAIL_READER_GAPS ?? '100,300,idle').split(',')
const RUNS = Number(process.env.MAIL_READER_RUNS ?? 3)
const TRACE = process.env.MAIL_READER_TRACE === '1'
const IMAGES = (process.env.MAIL_READER_IMAGES ?? 'off,on').split(',').map(v => v === 'on')
const DELAY = 2500
const ME = 'ada@example.org'
const threadId = n => `gmail:${ME}:t:${n}`
const sleep = ms => new Promise(r => setTimeout(r, ms))
const median = xs => [...xs].sort((a, b) => a - b)[Math.floor(xs.length / 2)]

/** In the page: watches for row [b] drawn selected and its message drawn, at each animation frame, from its click on. */
const WATCH = b => `(() => {
  const id = ${JSON.stringify(threadId(b))}, words = 'Made-up newsletter ${b}<';
  const r = window.__reader = { down: null, selected: null, shown: null, events: [] };
  r.pressed = [];
  document.addEventListener('pointerdown', e => {
    const row = e.target.closest('[data-thread]')?.dataset.thread;
    if (window.__reader !== r) return;
    r.pressed.push(row);
    if (r.pressed.length === 1) r.first = e.timeStamp;
    if (row === id) { r.down = e.timeStamp; console.timeStamp('reader-b-down') }
  }, { capture: true });
  const po = new PerformanceObserver(l => { for (const e of l.getEntries()) r.events.push({ name: e.name, start: e.startTime, wait: e.processingStart - e.startTime, handle: e.processingEnd - e.processingStart, duration: e.duration }) });
  po.observe({ type: 'event', durationThreshold: 16 });
  // The main thread's long tasks: how busy the first message kept it.
  r.long = [];
  const lo = new PerformanceObserver(l => { for (const e of l.getEntries()) r.long.push([e.startTime, e.duration]) });
  lo.observe({ type: 'longtask' });
  // Seen at one animation frame, drawn by the start of the next.
  let selectedSeen = false, shownSeen = false;
  const tick = t => {
    if (selectedSeen && r.selected === null) r.selected = t;
    if (shownSeen && r.shown === null) { r.shown = t; console.timeStamp('reader-b-shown') }
    if (r.down !== null && !selectedSeen && document.querySelector('[data-thread="' + id + '"][aria-selected="true"]')) selectedSeen = true;
    if (r.down !== null && !shownSeen) {
      const f = document.querySelector('.reader iframe.mail-html'), d = f?.contentDocument;
      if (d?.URL === 'about:srcdoc' && d.readyState !== 'loading' && d.body?.innerHTML.includes(words) && f.getBoundingClientRect().height > 200) shownSeen = true;
    }
    if (r.shown === null) requestAnimationFrame(tick); else setTimeout(() => po.disconnect(), 100);
  };
  requestAnimationFrame(tick);
})()`

/** What ran on the page's main thread between [from] and [to] (trace µs), by self time, and its long tasks. */
function profile(trace, pid, from, to) {
  const events = trace.traceEvents ?? trace
  const main = events.find(e => e.ph === 'M' && e.name === 'thread_name' && e.pid === pid && e.args?.name === 'CrRendererMain')?.tid
  const xs = events.filter(e => e.pid === pid && e.tid === main && e.ph === 'X' && e.ts + (e.dur ?? 0) >= from && e.ts <= to).sort((a, b) => a.ts - b.ts || b.dur - a.dur)
  const self = new Map()
  const stack = []
  const tasks = []
  const clip = e => Math.max(0, Math.min(e.ts + e.dur, to) - Math.max(e.ts, from))
  for (const e of xs) {
    while (stack.length && stack.at(-1).ts + stack.at(-1).dur <= e.ts) stack.pop()
    const parent = stack.at(-1)
    if (parent) parent.kids = (parent.kids ?? 0) + clip(e)
    stack.push(e)
    if (!parent && e.dur > 30_000) tasks.push(e)
  }
  const nameOf = e => (e.name === 'FunctionCall' && e.args?.data?.functionName ? `FunctionCall ${e.args.data.functionName}` : e.name === 'EventDispatch' ? `EventDispatch ${e.args?.data?.type}` : e.name)
  for (const e of xs) self.set(nameOf(e), (self.get(nameOf(e)) ?? 0) + clip(e) - (e.kids ?? 0))
  const top = [...self].filter(([, us]) => us > 2000).sort((a, b) => b[1] - a[1]).slice(0, 14).map(([name, us]) => [name, Math.round(us / 1000)])
  const within = (t, e) => e.ts >= t.ts && e.ts < t.ts + t.dur
  const long = tasks.map(t => {
    const inside = new Map()
    for (const e of xs) if (e !== t && within(t, e)) inside.set(nameOf(e), (inside.get(nameOf(e)) ?? 0) + (e.dur - (e.kids ?? 0)))
    return { at: Math.round((t.ts - from) / 1000), ms: Math.round(t.dur / 1000), mostly: [...inside].sort((a, b) => b[1] - a[1]).slice(0, 4).map(([n, us]) => `${n} ${Math.round(us / 1000)}`) }
  })
  return { selfMs: top, longTasks: long }
}

export async function readerStress() {
  if (process.platform !== 'linux') throw new Error('e2e-reader-stress.mjs runs on Linux only')
  if (!existsSync(join(root, 'electron', 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
  const runs = GAPS.length * RUNS + (TRACE ? GAPS.length : 0)
  const dir = mkdtempSync(join(e2eFolder(), 'mail-reader-'))
  const port = await svc.freePort()
  const command = join(dir, 'mail-service')
  writeFileSync(command, `import(${JSON.stringify(join(import.meta.dirname, 'e2e-reader-service.mjs'))})\n`)
  // Two newsletters a run, and one to start on, for each Load images setting: none seen before, so none in a cache.
  const env = { ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_READER_THREADS: String(2 * runs + 2), MAIL_READER_DELAY_MS: String(DELAY) }
  const service = spawn(process.execPath, [command, 'serve', '--port', String(port)], { env, stdio: ['ignore', 'inherit', 'inherit'] })
  process.on('exit', () => service.kill())
  for (const [signal, number] of [['SIGINT', 2], ['SIGTERM', 15], ['SIGHUP', 1]]) process.once(signal, () => process.exit(128 + number))
  const results = []
  let mail = null
  try {
    await svc.waitForService(`http://127.0.0.1:${port}`)
    for (const images of IMAGES) {
      const profileDir = mkdtempSync(join(e2eFolder(), 'p-'))
      const homes = { HOME: profileDir, XDG_DATA_HOME: join(profileDir, 'data'), XDG_CACHE_HOME: join(profileDir, 'cache'), XDG_STATE_HOME: join(profileDir, 'state') }
      mail = await launch(profileDir, { ...homes, MAIL_DB: join(dir, 'mail.db') })
      await until(() => mail.page(`document.querySelectorAll('[data-thread]').length > 4`), 'Mail’s list')
      await mail.page(`localStorage.setItem('mail.loadImages', '${images ? 1 : 0}')`)
      await mail.main(`win.webContents.reload()`)
      await until(() => mail.page(`document.querySelectorAll('[data-thread]').length > 4`), 'Mail’s list again')
      await mail.main(`{ win.setContentSize(1400, 980); try { win.webContents.debugger.attach('1.3') } catch {} }`)
      const pid = await mail.main(`win.webContents.getOSProcessId()`)
      let n = 1
      // Where rows [a] and [b] are, both scrolled into sight first: scrolling to one moves the other.
      const rows = (a, b) => mail.page(`(() => {
        const row = n => document.querySelector('[data-thread="' + n + '"]');
        const [a, b] = [row(${JSON.stringify(threadId(a))}), row(${JSON.stringify(threadId(b))})];
        a.scrollIntoView({ block: 'nearest' }); b.scrollIntoView({ block: 'nearest' });
        const at = e => { const r = e.getBoundingClientRect(); return { x: r.left + 40, y: r.top + r.height / 2 } };
        return { a: at(a), b: at(b) };
      })()`)
      const plays = GAPS.flatMap(gap => [...Array.from({ length: RUNS }, () => ({ gap, trace: false })), ...(TRACE ? [{ gap, trace: true }] : [])])
      for (const { gap, trace } of plays) {
        const a = ++n
        const b = ++n
        // Both rows in sight, at rest, before the CPU is slowed.
        const at = await rows(a, b)
        await mail.page(WATCH(b))
        await sleep(300)
        // Through DevTools' Tracing, its events as JSON (contentTracing's file is Perfetto's own format now).
        if (trace) await mail.main(`(async () => {
          globalThis.traced = []; globalThis.traceDone = null;
          const d = win.webContents.debugger;
          d.removeAllListeners('message');
          d.on('message', (_e, method, params) => { if (method === 'Tracing.dataCollected') traced.push(...params.value); if (method === 'Tracing.tracingComplete') traceDone?.() });
          await d.sendCommand('Tracing.start', { transferMode: 'ReportEvents', traceConfig: { includedCategories: ['devtools.timeline', 'disabled-by-default-devtools.timeline', 'blink.user_timing', 'blink.console', 'v8.execute', 'toplevel'] } });
        })()`)
        await mail.main(`win.webContents.debugger.sendCommand('Emulation.setCPUThrottlingRate', { rate: ${RATE} })`)
        // The second click sent from the main process [gap] ms after the first, without waiting on the page.
        const wait = gap === 'idle' ? DELAY + 3000 : Number(gap)
        await mail.main(`(async () => {
          const send = (type, p) => win.webContents.debugger.sendCommand('Input.dispatchMouseEvent', { type, x: p.x, y: p.y, button: 'left', clickCount: 1 });
          send('mousePressed', ${JSON.stringify(at.a)}); send('mouseReleased', ${JSON.stringify(at.a)});
          await new Promise(r => setTimeout(r, ${wait}));
          send('mousePressed', ${JSON.stringify(at.b)}); send('mouseReleased', ${JSON.stringify(at.b)});
        })()`)
        const r = await until(() => mail.page(`window.__reader?.shown !== null && window.__reader`), `newsletter ${b} shown`, 60000)
        if (JSON.stringify(r.pressed) !== JSON.stringify([threadId(a), threadId(b)])) throw new Error(`Rows pressed: ${r.pressed}, not newsletters ${a} and ${b}`)
        await mail.main(`win.webContents.debugger.sendCommand('Emulation.setCPUThrottlingRate', { rate: 1 })`)
        const events = r.events.filter(e => e.start >= r.down - 1)
        // Drawn selected: the paint after the click's handler (Event Timing), the click's own select being drawn at once
        // (React draws a click's update before the next paint); else the frame after it was seen.
        const clicked = events.find(e => e.name === 'click')
        const selected = clicked ? clicked.start + clicked.duration : r.selected
        const one = { images, gap, b, selected: Math.round(selected - r.down), shown: Math.round(r.shown - r.down), wait: Math.round(events.find(e => e.name === 'pointerdown')?.wait ?? 0), busy: Math.round(r.long.filter(([t]) => t >= r.first && t < r.down).reduce((a, [, d]) => a + d, 0)), events: events.filter(e => /^(pointerdown|pointerup|click)$/.test(e.name)) }
        if (trace) {
          const t = JSON.parse(await mail.main(`(async () => { const done = new Promise(r => (traceDone = r)); await win.webContents.debugger.sendCommand('Tracing.end'); await done; return JSON.stringify(traced) })()`))
          const events = t
          const mark = name => events.find(e => e.pid === pid && e.name === 'TimeStamp' && e.args?.data?.message === name)?.ts
          const down = mark('reader-b-down')
          const shown = mark('reader-b-shown')
          // From the click itself: its handler ran its wait later than the click (Event Timing's input delay).
          const click = one.events.find(e => e.name === 'pointerdown')
          if (down && shown) one.profile = profile(t, pid, down - (click?.wait ?? 0) * 1000, shown)
          console.log(`trace - images ${images ? 'on' : 'off'}, gap ${gap}: ${JSON.stringify(one.profile)}`)
        } else {
          results.push(one)
          console.log(`images ${images ? 'on ' : 'off'} gap ${String(gap).padEnd(4)}: selected ${one.selected} ms, shown ${one.shown} ms, busy before ${one.busy} ms; ${one.events.map(e => `${e.name} wait ${Math.round(e.wait)} handle ${Math.round(e.handle)} paint ${e.duration}`).join(', ')}`)
        }
        // Its pictures all in, and the page at rest, before the next.
        await sleep(DELAY + 1500)
      }
      mail.kill()
      await mail.exited
      mail = null
    }
  } catch (error) {
    throw new Error(`${error.message}\n${mail?.output.slice(-4000) ?? ''}`, { cause: error })
  } finally {
    if (mail && mail.app.exitCode === null) mail.kill()
    service.kill()
  }
  const table = []
  for (const images of IMAGES)
    for (const gap of GAPS) {
      const rs = results.filter(r => r.images === images && r.gap === gap)
      table.push({ images: images ? 'on' : 'off', gap, selected: median(rs.map(r => r.selected)), shown: median(rs.map(r => r.shown)), wait: median(rs.map(r => r.wait)), busy: median(rs.map(r => r.busy)) })
    }
  console.log(`\nAt ${RATE}x CPU, median of ${RUNS} (ms from the click on the next row):`)
  console.table(table)
  if (process.env.MAIL_READER_OUT) writeFileSync(process.env.MAIL_READER_OUT, JSON.stringify({ rate: RATE, table, results }, null, 1))
  return table
}

if (runDirectly(import.meta)) await readerStress()
