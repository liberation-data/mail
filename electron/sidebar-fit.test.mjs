// The sidebar's words whole at every text size Desk offers (#709), measured in Electron's Chromium: Mail's page with
// the made-up mail, built here and loaded from its files, at the sidebar's narrowest, its first width and its widest.
// Nothing leaves the computer (any request but the page's own files is cancelled). On Linux on an Xvfb screen of its
// own (xvfb-run.mjs), in a window never shown; skipped on a Mac.
//   SIDEBAR_SHOTS=<folder>: the window at 100, 125 and 150%, light and dark, at the sidebar's first width and its narrowest.
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { build } from 'vite'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { TEXT_SCALES } from '@liberation-data/desk'
import { XVFB_RUN } from './xvfb-run.mjs'

const require = createRequire(import.meta.url)
const ROOT = fileURLToPath(new URL('..', import.meta.url))

/** The sidebar's Split in mailWindow.tsx: its narrowest, its first width, and wider than its most (30% of the window). */
const WIDTHS = { narrowest: 160, first: 210, widest: 10000 }

/** A screen that holds the window whole at twice the pixels, for the shots: a smaller one would narrow it. */
const SCREEN = '-screen 0 3200x2000x24'

const FIXTURE = `
const { app, BrowserWindow, session } = require('electron');
const fs = require('fs');
const path = require('path');
const url = require('url');
const done = r => { fs.writeFileSync(process.env.FIT_RESULT, JSON.stringify(r)); app.exit(0); };
app.setPath('userData', process.env.FIT_USER_DATA);
if (process.env.SIDEBAR_SHOTS) app.commandLine.appendSwitch('force-device-scale-factor', '2');
app.whenReady().then(async () => {
  const own = url.pathToFileURL(process.env.FIT_DIST).href + '/';
  session.defaultSession.webRequest.onBeforeRequest((d, cb) => cb({ cancel: !(d.url.startsWith(own) || /^(data|blob):/.test(d.url)) }));
  // The Electron app's own smallest window (main.cjs), and a usual one.
  const win = new BrowserWindow({ show: false, width: 1280, height: 800 });
  setTimeout(() => done({ error: 'timed out' }), 150000);
  const js = s => win.webContents.executeJavaScript(s);
  // A text size, look and sidebar width as Mail opens with them, as the person left them: Desk reads them as it mounts.
  const open = async (scale, width, scheme) => {
    await js("localStorage.setItem('desk.mail.split.mail.sidebar', '" + width + "');"
      + (scale === 1 ? "localStorage.removeItem('desk.textScale');" : "localStorage.setItem('desk.textScale', '" + scale + "');")
      + "localStorage.setItem('desk.scheme', '" + scheme + "')");
    await win.webContents.reload();
    await new Promise(r => win.webContents.once('did-finish-load', r));
    await js(process.env.FIT_MEASURE);
    await js('measure.ready()');
  };
  try {
    await win.loadFile(path.join(process.env.FIT_DIST, 'index.html'));
    const out = [];
    for (const [name, width] of Object.entries(JSON.parse(process.env.FIT_WIDTHS)))
      for (const scale of JSON.parse(process.env.FIT_SCALES)) {
        await open(scale, width, 'light');
        out.push({ name, scale, ...(await js('measure()')) });
      }
    // And as the person changes it with the window open, a step at a time (Ctrl+= and Ctrl+-), up and back down.
    await open(1, JSON.parse(process.env.FIT_WIDTHS).first, 'light');
    const scales = JSON.parse(process.env.FIT_SCALES);
    for (const [key, steps] of [['=', scales.length - 1 - scales.indexOf(1)], ['-', scales.length - 1]])
      for (let i = 0; i < steps; i++) {
        for (const type of ['keyDown', 'keyUp']) win.webContents.sendInputEvent({ type, keyCode: key, modifiers: ['control'] });
        await new Promise(r => setTimeout(r, 300));
        const m = await js('measure()');
        out.push({ name: 'stepped', scale: m.textScale, ...m });
      }
    if (process.env.SIDEBAR_SHOTS) for (const scheme of ['light', 'dark']) for (const name of ['first', 'narrowest']) for (const scale of [1, 1.25, 1.5]) {
      await open(scale, JSON.parse(process.env.FIT_WIDTHS)[name], scheme);
      fs.writeFileSync(path.join(process.env.SIDEBAR_SHOTS, 'sidebar-' + name + '-' + Math.round(scale * 100) + '-' + scheme + '.png'), (await win.webContents.capturePage()).toPNG());
    }
    done(out);
  } catch (e) { done({ error: String(e) }); }
});
`

/**
 * In the page: every box in the sidebar drawn with words in it, how wide its words are and how wide it is, and
 * whether its words stay inside the sidebar; with the text size and the sidebar's width as drawn.
 */
const MEASURE = `
window.measure = () => {
  const side = document.querySelector('.mail-side');
  const edge = side.getBoundingClientRect();
  const boxes = [...side.querySelectorAll('*')].filter(e => !(e instanceof SVGElement) && e.getClientRects().length > 0
    && [...e.childNodes].some(n => n.nodeType === Node.TEXT_NODE && n.textContent.trim()));
  return {
    textScale: Number(getComputedStyle(document.documentElement).getPropertyValue('--desk-text-scale') || 1),
    width: edge.width,
    fold: document.querySelector('.mail-side-head').dataset.fold ?? null,
    boxes: boxes.map(e => {
      const words = document.createRange();
      words.selectNodeContents(e);
      const at = words.getBoundingClientRect();
      const style = getComputedStyle(e);
      return { text: e.textContent.trim(), className: String(e.className), scrollWidth: e.scrollWidth, clientWidth: e.clientWidth,
        // The words' own width, unrounded, and the room inside the box's padding for them.
        words: at.width, room: e.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight),
        inside: at.left >= edge.left - 0.5 && at.right <= edge.right + 0.5 };
    }),
  };
};
// Drawn: the sidebar is there, its fonts are in, and Mail has settled (the fold's own measures happen as it draws).
window.measure.ready = async () => {
  for (let i = 0; i < 200 && !document.querySelector('.mail-side-head'); i++) await new Promise(r => setTimeout(r, 50));
  await document.fonts.ready;
  await new Promise(r => setTimeout(r, 300));
};
0;
`

const linux = process.platform === 'linux'
const canRun = process.platform !== 'darwin' && (!linux || spawnSync('which', ['Xvfb']).status === 0)
const temps = []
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
  temps.forEach(d => rmSync(d, { recursive: true, force: true }))
})

/** Mail's page with the made-up mail, as `npm run dev` serves it, built to files that load from where they are. */
async function buildPage(dir) {
  const outDir = join(dir, 'page')
  await build({ root: ROOT, configFile: join(ROOT, 'vite.config.ts'), base: './', logLevel: 'silent', build: { outDir, emptyOutDir: true } })
  return outDir
}

async function run() {
  const dir = mkdtempSync(join(tmpdir(), 'mail-sidebar-fit-'))
  temps.push(dir)
  const dist = await buildPage(dir)
  writeFileSync(join(dir, 'main.cjs'), FIXTURE)
  const result = join(dir, 'result.json')
  const env = {
    ...process.env, FIT_DIST: dist, FIT_RESULT: result, FIT_USER_DATA: join(dir, 'user-data'), FIT_MEASURE: MEASURE,
    FIT_SCALES: JSON.stringify(TEXT_SCALES), FIT_WIDTHS: JSON.stringify(WIDTHS), ELECTRON_ENABLE_LOGGING: '0',
  }
  delete env.ELECTRON_RUN_AS_NODE
  const electron = require('electron')
  const [command, args] = linux ? [process.execPath, [XVFB_RUN, '-s', SCREEN, electron, '--ozone-platform=x11', join(dir, 'main.cjs')]] : [electron, [join(dir, 'main.cjs')]]
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { env, stdio: ['ignore', 'ignore', 'pipe'], detached: true })
    let stderr = ''
    child.stderr.on('data', chunk => (stderr += chunk))
    groups.add(child.pid)
    const timer = setTimeout(sweep, 170000)
    child.on('error', reject)
    child.on('exit', code => {
      clearTimeout(timer)
      sweep()
      if (!existsSync(result)) return reject(new Error(`Electron exited (${code}) with no result:\n${stderr.slice(-4000)}`))
      resolve(JSON.parse(readFileSync(result, 'utf8')))
    })
  })
}

describe.skipIf(!canRun)('the sidebar’s words at every text size (#709)', () => {
  let measured
  beforeAll(async () => (measured = await run()), 200000)

  it('measured the sidebar at its narrowest, first and widest, at every text size from 90% to 150%, opened at it and stepped to it', () => {
    expect(measured.error).toBeUndefined()
    expect(TEXT_SCALES).toEqual(expect.arrayContaining([0.9, 1, 1.25, 1.5]))
    const opened = measured.filter(m => m.name !== 'stepped')
    expect(opened).toHaveLength(TEXT_SCALES.length * Object.keys(WIDTHS).length)
    // Stepped from 100% to the largest and back to the smallest, each size on the way.
    const up = TEXT_SCALES.slice(TEXT_SCALES.indexOf(1) + 1)
    expect(measured.filter(m => m.name === 'stepped').map(m => m.textScale)).toEqual([...up, ...TEXT_SCALES.slice(0, -1).reverse()])
    for (const m of opened) {
      expect(m.textScale, `${m.name} at ${m.scale}`).toBe(m.scale)
      // Its New message, Invite, mailboxes and section headings.
      expect(m.boxes.map(b => b.text), `${m.name} at ${m.scale}`).toEqual(expect.arrayContaining(['Inbox', 'Mailboxes', 'Sorted for you']))
    }
    expect(measured.filter(m => m.name === 'narrowest').map(m => m.width)).toEqual(TEXT_SCALES.map(() => WIDTHS.narrowest))
    expect(measured.filter(m => m.name === 'first').map(m => m.width)).toEqual(TEXT_SCALES.map(() => WIDTHS.first))
  })

  it('crops no words: each box is as wide as its words, and they stay in the sidebar', () => {
    // A box cut with an ellipsis is narrower than what it scrolls, and words cut off without one are wider than the room
    // (by more than a pixel: a flex box's width and its words' are laid out to fractions apart).
    const cropped = measured.flatMap(m => m.boxes.filter(b => b.scrollWidth > b.clientWidth || b.words > b.room + 1 || !b.inside)
      .map(b => `“${b.text}” (${b.className}) at ${m.width} px, ${m.scale * 100}%, ${m.fold ?? 'unfolded'}: ${b.words.toFixed(1)} in ${b.room}${b.inside ? '' : ', out of the sidebar'}`))
    expect(cropped).toEqual([])
  })

  it('names New message and Invite in words where they fit: at the first width up to 100%', () => {
    for (const m of measured.filter(m => ['first', 'stepped'].includes(m.name) && m.textScale <= 1)) {
      expect(m.boxes.map(b => b.text), `${m.scale}`).toEqual(expect.arrayContaining(['New message', 'Invite']))
    }
  })
})
