// Avatar initials inside their circle at every text size Desk offers (#705), measured in Electron's Chromium: a page of
// every Avatar size the app draws, with Mail's and Desk's own stylesheets, loaded from a file. Nothing leaves the
// computer (any request but the page's own file is cancelled). On Linux on an Xvfb screen of its own (xvfb-run.mjs),
// in a window never shown; skipped on a Mac.
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { createElement } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { afterAll, beforeAll, describe, expect, it } from 'vitest'
import { TEXT_SCALES } from '@liberation-data/desk'
import { deskCss, mailCss } from '../src/contrastTesting.ts'
import { addPeople } from '../src/data.ts'
import { Avatar, avatarText, SMALLEST_TEXT } from '../src/ui.tsx'
import { XVFB_RUN } from './xvfb-run.mjs'

const require = createRequire(import.meta.url)

/** Every size an Avatar is drawn at (avatarText.test.tsx holds this list to the source). */
const SIZES = [16, 24, 34, 36, 40, 64]

/** The widest initials in Latin (W and M), one alone, a Han name's one, and an Arabic pair, joined. */
const PEOPLE = [
  { id: 'wm@example.com', name: 'Wendy Moore', initials: 'WM' },
  { id: 'mw@example.com', name: 'Mia Wu', initials: 'MW' },
  { id: 'w@example.com', name: 'Walter', initials: 'W' },
  { id: 'wang@example.com', name: '王芳', initials: '王' },
  { id: 'ma@example.com', name: 'محمد علي', initials: 'مع' },
]

const FIXTURE = `
const { app, BrowserWindow, session } = require('electron');
const fs = require('fs');
const done = r => { fs.writeFileSync(process.env.FIT_RESULT, JSON.stringify(r)); app.exit(0); };
app.setPath('userData', process.env.FIT_USER_DATA);
if (process.env.AVATAR_SHOTS) app.commandLine.appendSwitch('force-device-scale-factor', '2');
app.whenReady().then(async () => {
  session.defaultSession.webRequest.onBeforeRequest((d, cb) => cb({ cancel: d.url !== require('url').pathToFileURL(process.env.FIT_PAGE).href }));
  const win = new BrowserWindow({ show: false, width: 440, height: 330 });
  setTimeout(() => done({ error: 'timed out' }), 30000);
  try {
    await win.loadFile(process.env.FIT_PAGE);
    const measured = await win.webContents.executeJavaScript('measure(' + process.env.FIT_SCALES + ')');
    // AVATAR_SHOTS=<folder>: the page at 100, 125 and 150%, for review.
    if (process.env.AVATAR_SHOTS) for (const scale of [1, 1.25, 1.5]) {
      await win.webContents.executeJavaScript("document.documentElement.style.setProperty('--desk-text-scale', '" + scale + "')");
      await new Promise(r => setTimeout(r, 200));
      fs.writeFileSync(require('path').join(process.env.AVATAR_SHOTS, 'avatars-' + Math.round(scale * 100) + '.png'), (await win.webContents.capturePage()).toPNG());
    }
    done(measured);
  } catch (e) { done({ error: String(e) }); }
});
`

/** For each text size, each circle: the initials shown, their font size, the text's width and height. */
const MEASURE = `
function measure(scales) {
  const out = [];
  for (const scale of scales) {
    document.documentElement.style.setProperty('--desk-text-scale', String(scale));
    for (const avatar of document.querySelectorAll('.avatar')) {
      const shown = [...avatar.querySelectorAll('.avatar-initials')].filter(e => getComputedStyle(e).display !== 'none');
      const range = document.createRange();
      range.selectNodeContents(shown[0]);
      const box = range.getBoundingClientRect();
      out.push({ scale, size: avatar.clientWidth, person: avatar.dataset.person, shown: shown.map(e => e.textContent),
        font: parseFloat(getComputedStyle(shown[0]).fontSize), width: box.width });
    }
  }
  return out;
}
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

/** The page: Desk's and Mail's stylesheets, and every Avatar size for each person. */
function avatarPage() {
  addPeople(PEOPLE.map(({ id, name }, i) => ({ id, name, email: id, hue: i * 72 })))
  const rows = SIZES.map(size =>
    `<div class="fit-row">${PEOPLE.map(({ id }) => renderToStaticMarkup(createElement(Avatar, { id, size })).replace('<span class="avatar"', `<span data-person="${id}" class="avatar"`)).join('')}</div>`,
  ).join('')
  return `<!doctype html><html lang="en"><head><meta charset="utf-8"><style>${deskCss}</style><style>${mailCss}</style>
    <style>.fit-row { display: flex; gap: 12px; align-items: center; padding: 6px 12px; }</style></head>
    <body>${rows}<script>${MEASURE}</script></body></html>`
}

function run() {
  const dir = mkdtempSync(join(tmpdir(), 'mail-avatar-fit-'))
  temps.push(dir)
  writeFileSync(join(dir, 'page.html'), avatarPage())
  writeFileSync(join(dir, 'main.cjs'), FIXTURE)
  const result = join(dir, 'result.json')
  const env = { ...process.env, FIT_PAGE: join(dir, 'page.html'), FIT_RESULT: result, FIT_USER_DATA: join(dir, 'user-data'), FIT_SCALES: JSON.stringify(TEXT_SCALES), ELECTRON_ENABLE_LOGGING: '0' }
  delete env.ELECTRON_RUN_AS_NODE
  const electron = require('electron')
  const [command, args] = linux ? [process.execPath, [XVFB_RUN, electron, '--ozone-platform=x11', join(dir, 'main.cjs')]] : [electron, [join(dir, 'main.cjs')]]
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { env, stdio: ['ignore', 'ignore', 'pipe'], detached: true })
    let stderr = ''
    child.stderr.on('data', chunk => (stderr += chunk))
    groups.add(child.pid)
    const timer = setTimeout(sweep, 60000)
    child.on('error', reject)
    child.on('exit', code => {
      clearTimeout(timer)
      sweep()
      if (!existsSync(result)) return reject(new Error(`Electron exited (${code}) with no result:\n${stderr.slice(-4000)}`))
      resolve(JSON.parse(readFileSync(result, 'utf8')))
    })
  })
}

describe.skipIf(!canRun)('avatar initials at every text size (#705)', () => {
  let measured
  beforeAll(async () => (measured = await run()), 90000)

  it('measured every size, for everyone, at every text size from 90% to 150%', () => {
    expect(measured.error).toBeUndefined()
    expect(TEXT_SCALES).toEqual(expect.arrayContaining([0.9, 1, 1.25, 1.5]))
    expect(measured).toHaveLength(TEXT_SCALES.length * SIZES.length * PEOPLE.length)
    expect([...new Set(measured.map(m => m.size))]).toEqual(SIZES)
  })

  it('fit inside the circle, across it where the letters sit', () => {
    for (const m of measured) {
      // The circle's width at the letters' top and bottom (capitals reach about 0.7 of the font size, centred).
      const r = m.size / 2
      const across = 2 * Math.sqrt(r * r - (0.35 * m.font) ** 2)
      expect(m.width, `${m.shown} in ${m.size} px at ${m.scale}`).toBeLessThanOrEqual(Math.min(across, m.size))
    }
  })

  it('show two where two at the smallest text take 0.4 of the circle or less, else the first alone', () => {
    for (const m of measured) {
      const { initials } = PEOPLE.find(p => p.id === m.person)
      const two = [...new Intl.Segmenter(undefined, { granularity: 'grapheme' }).segment(initials)].length === 2
      const room = SMALLEST_TEXT * m.scale <= 0.4 * m.size
      expect(m.shown, `${initials} in ${m.size} px at ${m.scale}`).toEqual([two && !room ? [...new Intl.Segmenter().segment(initials)][0].segment : initials])
    }
  })

  it('are never under the smallest text, but in a circle whose 0.75 is less (16 px over 100%)', () => {
    for (const m of measured) {
      const smallest = SMALLEST_TEXT * m.scale
      const floor = Math.min(smallest, 0.75 * m.size)
      expect(m.font, `${m.shown} in ${m.size} px at ${m.scale}`).toBeGreaterThanOrEqual(floor - 0.01)
      if (floor < smallest) expect([m.size, m.scale > 1]).toEqual([16, true])
    }
  })

  it('are as before at 100%: avatarText’s size', () => {
    for (const m of measured.filter(m => m.scale === 1)) expect(m.font, `${m.size} px`).toBeCloseTo(avatarText(m.size).px, 2)
  })
})
