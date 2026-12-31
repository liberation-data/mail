// The sidebar's words whole at every text size Desk offers (#709), measured in Electron's Chromium: Mail's page with
// the made-up mail, built here and loaded from its files, at the sidebar's narrowest, its first width and its widest.
// With scroll bars that always show and take their own room, as GNOME's with overlay scrolling off and Windows' (#710):
// as the made-up mail has it, and with made-up accounts enough that the sidebar scrolls.
// Nothing leaves the computer (any request but the page's own files is cancelled). On Linux on an Xvfb screen of its
// own (xvfb-run.mjs), in a window never shown; skipped on a Mac.
//   SIDEBAR_SHOTS=<folder>: the window at 100, 125 and 150%, light and dark, at the sidebar's first width and its narrowest,
//   with the made-up accounts.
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

/**
 * The sidebar's Split in mailWindow.tsx: its narrowest, its first width, and wider than its most (30% of the window).
 * Its narrowest is 160 with scroll bars that take no room, and wider by a bar's width with those that do (#710).
 */
const WIDTHS = { narrowest: 160, first: 210, widest: 10000 }

/** A screen that holds the window whole at twice the pixels, for the shots: a smaller one would narrow it. */
const SCREEN = '-screen 0 3200x2000x24'

/**
 * Made-up accounts, enough for the sidebar to scroll at every text size: each has its mailboxes under its name. Two
 * at Gmail are told apart by their addresses ("Gmail · ada.lovelace"), a long name among them.
 */
const ACCOUNTS = ['ada.lovelace@gmail.com', 'ada@googlemail.com', 'ada@northwind.example', 'grace@harbourside.example']
  .map((email, i) => ({ id: `a${i}`, email, name: null, state: 'signed-in', provider: 'imap' }))

const FIXTURE = `
const { app, BrowserWindow, session } = require('electron');
const fs = require('fs');
const path = require('path');
const url = require('url');
// Scroll bars that always show, whatever the machine's own setting: Mail's own switch (overlay-scrollbars.cjs) isn't run.
app.commandLine.appendSwitch('disable-features', 'OverlayScrollbar');
const done = r => { fs.writeFileSync(process.env.FIT_RESULT, JSON.stringify(r)); app.exit(0); };
app.setPath('userData', process.env.FIT_USER_DATA);
if (process.env.SIDEBAR_SHOTS) app.commandLine.appendSwitch('force-device-scale-factor', '2');
app.whenReady().then(async () => {
  const own = url.pathToFileURL(process.env.FIT_DIST).href + '/';
  session.defaultSession.webRequest.onBeforeRequest((d, cb) => cb({ cancel: !(d.url.startsWith(own) || /^(data|blob):/.test(d.url)) }));
  // The Electron app's own smallest window (main.cjs), and a usual one.
  const win = new BrowserWindow({ show: false, width: 1280, height: 800 });
  setTimeout(() => done({ error: 'timed out' }), 300000);
  const js = s => win.webContents.executeJavaScript(s);
  // The font a heading's words are drawn in, as Chromium found it here: its CSS names only the fonts it asks for.
  const cdp = win.webContents.debugger;
  cdp.attach('1.3');
  const drawnFont = async () => {
    const { root } = await cdp.sendCommand('DOM.getDocument');
    const { nodeId } = await cdp.sendCommand('DOM.querySelector', { nodeId: root.nodeId, selector: '.mail-side .desk-sidebar-heading' });
    await cdp.sendCommand('DOM.enable');
    await cdp.sendCommand('CSS.enable');
    const { fonts } = await cdp.sendCommand('CSS.getPlatformFontsForNode', { nodeId });
    return fonts.map(f => f.familyName + (f.postScriptName ? ' (' + f.postScriptName + ')' : '')).join(', ');
  };
  // A text size, look and sidebar width as Mail opens with them, as the person left them: Desk reads them as it mounts.
  const open = async (scale, width, scheme, accounts) => {
    await js("localStorage.setItem('desk.mail.split.mail.sidebar', '" + width + "');"
      + (accounts ? "localStorage.setItem('sidebar-fit.accounts', " + JSON.stringify(process.env.FIT_ACCOUNTS) + ");" : "localStorage.removeItem('sidebar-fit.accounts');")
      + (scale === 1 ? "localStorage.removeItem('desk.textScale');" : "localStorage.setItem('desk.textScale', '" + scale + "');")
      + "localStorage.setItem('desk.scheme', '" + scheme + "')");
    await win.webContents.reload();
    await new Promise(r => win.webContents.once('did-finish-load', r));
    await js(process.env.FIT_MEASURE);
    await js('measure.ready()');
  };
  try {
    await win.loadFile(path.join(process.env.FIT_DIST, 'index.html'));
    await js(process.env.FIT_MEASURE);
    await js('measure.ready()');
    // The sidebar's narrowest here, as Mail has it: its scroll bar's room added to it.
    const widths = { ...JSON.parse(process.env.FIT_WIDTHS) };
    widths.narrowest += await js('measure.bar()');
    const out = [];
    for (const accounts of [false, true])
      for (const [name, width] of Object.entries(widths))
        for (const scale of JSON.parse(process.env.FIT_SCALES)) {
          await open(scale, width, 'light', accounts);
          out.push({ name, scale, accounts, ...(await js('measure()')), drawn: await drawnFont() });
        }
    // And as the person changes it with the window open, a step at a time (Ctrl+= and Ctrl+-), up and back down.
    await open(1, widths.first, 'light', true);
    const scales = JSON.parse(process.env.FIT_SCALES);
    for (const [key, steps] of [['=', scales.length - 1 - scales.indexOf(1)], ['-', scales.length - 1]])
      for (let i = 0; i < steps; i++) {
        for (const type of ['keyDown', 'keyUp']) win.webContents.sendInputEvent({ type, keyCode: key, modifiers: ['control'] });
        await new Promise(r => setTimeout(r, 300));
        const m = await js('measure()');
        out.push({ name: 'stepped', scale: m.textScale, accounts: true, ...m });
      }
    // A check on the check: headings made to break their words wherever a line ends (word-break: break-all), words that
    // would fit a line by themselves among them, as CSS that broke them would.
    await open(Math.max(...scales), widths.narrowest, 'light', true);
    await js("document.head.insertAdjacentHTML('beforeend', '<style>.mail-side .desk-sidebar-heading { word-break: break-all }</style>')");
    out.push({ name: 'break-all', scale: Math.max(...scales), accounts: true, ...(await js('measure()')) });
    if (process.env.SIDEBAR_SHOTS) for (const scheme of ['light', 'dark']) for (const name of ['first', 'narrowest']) for (const scale of [1, 1.25, 1.5]) {
      await open(scale, widths[name], scheme, true);
      fs.writeFileSync(path.join(process.env.SIDEBAR_SHOTS, 'sidebar-' + name + '-' + Math.round(scale * 100) + '-' + scheme + '.png'), (await win.webContents.capturePage()).toPNG());
    }
    done(out);
  } catch (e) { done({ error: String(e) }); }
});
`

/**
 * In the page: every box in the sidebar drawn with words in it, how wide its words are and how wide it is, and
 * whether its words stay inside the sidebar, off its scroll bar; each word of its headings, how wide it is by itself
 * and whether it is broken across lines, and how wide their line is; with the text size, the sidebar's width, its
 * scroll bar's and whether it scrolls, as drawn.
 */
const MEASURE = `
window.measure = () => {
  const side = document.querySelector('.mail-side');
  const edge = side.getBoundingClientRect();
  const nav = side.querySelector('.desk-sidebar');
  const list = nav.getBoundingClientRect();
  // Where the mailboxes' room ends: the scroll bar's edge, which takes its own room.
  const listEnd = list.left + nav.clientLeft + nav.clientWidth;
  // Words in an inline element (Desk's, for their direction) are in the box round it: an inline one has no width to crop them by.
  const boxOf = e => (getComputedStyle(e).display === 'inline' && side.contains(e.parentElement) ? boxOf(e.parentElement) : e);
  const boxes = [...new Set([...side.querySelectorAll('*')].filter(e => !(e instanceof SVGElement) && e.getClientRects().length > 0
    && [...e.childNodes].some(n => n.nodeType === Node.TEXT_NODE && n.textContent.trim())).map(boxOf))];
  return {
    textScale: Number(getComputedStyle(document.documentElement).getPropertyValue('--desk-text-scale') || 1),
    width: edge.width,
    fold: document.querySelector('.mail-side-head').dataset.fold ?? null,
    min: Number(document.querySelector('.desk-split-edge[aria-label="Resize mailboxes"]').getAttribute('aria-valuemin')),
    bar: nav.offsetWidth - nav.clientWidth - nav.clientLeft - parseFloat(getComputedStyle(nav).borderRightWidth),
    scrolls: nav.scrollHeight > nav.clientHeight,
    // An account's heading folds (#734): its words are in its fold button's label, beside the count and the chevron.
    headings: [...nav.querySelectorAll('.desk-sidebar-heading')].map(heading => heading.querySelector('.desk-sidebar-fold-label') ?? heading).map(h => {
      // In an element of their own, which gives them their direction.
      const text = document.createTreeWalker(h, NodeFilter.SHOW_TEXT).nextNode();
      const style = getComputedStyle(h);
      // The line's own width: the heading's (or the label's), inside its padding, unrounded as the words' are.
      const line = h.getBoundingClientRect().width - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
      // Each word drawn whole, on one line, in the heading's own type: as wide as it is by itself.
      const whole = document.createElement('span');
      whole.style.cssText = 'position:absolute;visibility:hidden;white-space:nowrap';
      h.append(whole);
      const words = [...text.textContent.matchAll(/\\S+/g)].map(w => {
        const r = document.createRange();
        r.setStart(text, w.index);
        r.setEnd(text, w.index + w[0].length);
        whole.textContent = w[0];
        return { word: w[0], width: whole.getBoundingClientRect().width,
          broken: new Set([...r.getClientRects()].map(x => Math.round(x.top))).size > 1 };
      });
      whole.remove();
      return { text: text.textContent, transform: style.textTransform, font: style.fontFamily, line, words };
    }),
    boxes: boxes.map(e => {
      const words = document.createRange();
      words.selectNodeContents(e);
      const at = words.getBoundingClientRect();
      const style = getComputedStyle(e);
      return { text: e.textContent.trim(), className: String(e.className), scrollWidth: e.scrollWidth, clientWidth: e.clientWidth,
        // The words' own width, unrounded, and the room inside the box's padding for them.
        words: at.width, room: e.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight),
        inside: at.left >= edge.left - 0.5 && at.right <= (nav.contains(e) ? listEnd : edge.right) + 0.5 };
    }),
  };
};
// How wide a scroll bar of the sidebar's is here, whether it scrolls now or not.
window.measure.bar = () => {
  const box = document.createElement('div');
  box.className = 'desk-sidebar';
  box.style.cssText = 'position:absolute;width:100px;height:100px;overflow:scroll';
  document.body.append(box);
  const width = box.offsetWidth - box.clientWidth;
  box.remove();
  return width;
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
  // With the made-up accounts (ACCOUNTS) where the window was opened asking for them, as the service would list them.
  const accounts = {
    name: 'sidebar-fit-accounts',
    transform: (code, id) => id.endsWith('/src/accounts.ts')
      ? `${code}\n{ const a = globalThis.localStorage?.getItem('sidebar-fit.accounts'); if (a) set({ accounts: JSON.parse(a), signIn: null }) }\n`
      : undefined,
  }
  await build({ root: ROOT, configFile: join(ROOT, 'vite.config.ts'), base: './', logLevel: 'silent', plugins: [accounts], build: { outDir, emptyOutDir: true } })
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
    FIT_SCALES: JSON.stringify(TEXT_SCALES), FIT_WIDTHS: JSON.stringify(WIDTHS), FIT_ACCOUNTS: JSON.stringify(ACCOUNTS), ELECTRON_ENABLE_LOGGING: '0',
  }
  delete env.ELECTRON_RUN_AS_NODE
  const electron = require('electron')
  const [command, args] = linux ? [process.execPath, [XVFB_RUN, '-s', SCREEN, electron, '--ozone-platform=x11', join(dir, 'main.cjs')]] : [electron, [join(dir, 'main.cjs')]]
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { env, stdio: ['ignore', 'ignore', 'pipe'], detached: true })
    let stderr = ''
    child.stderr.on('data', chunk => (stderr += chunk))
    groups.add(child.pid)
    const timer = setTimeout(sweep, 320000)
    child.on('error', reject)
    child.on('exit', code => {
      clearTimeout(timer)
      sweep()
      if (!existsSync(result)) return reject(new Error(`Electron exited (${code}) with no result:\n${stderr.slice(-4000)}`))
      resolve(JSON.parse(readFileSync(result, 'utf8')))
    })
  })
}

/**
 * A heading's words broken across lines that it had room for: a word may break only when it is wider than the whole
 * line by itself (an address in a narrow sidebar at a large text size, overflow-wrap: anywhere); one that fits a line
 * goes onto the next whole. Each with its width and the line's, and the font it was drawn in.
 */
function wronglyBroken(m) {
  return m.headings.flatMap(h => h.words.filter(w => w.broken && w.width <= h.line)
    .map(w => `“${h.text}” at ${m.width} px, ${m.scale * 100}%: ${w.word} (${w.width.toFixed(1)} px) in a ${h.line.toFixed(1)} px line, ${m.drawn ?? h.font}`))
}

describe.skipIf(!canRun)('the sidebar’s words at every text size (#709), under scroll bars that take room (#710)', () => {
  // The check's own control (headings made to break anywhere) is kept apart from what Mail draws.
  let measured, control
  beforeAll(async () => {
    measured = await run()
    if (measured.error) return
    control = measured.find(m => m.name === 'break-all')
    measured = measured.filter(m => m !== control)
  }, 350000)

  it('measured the sidebar at its narrowest, first and widest, at every text size from 90% to 150%, opened at it and stepped to it', () => {
    expect(measured.error).toBeUndefined()
    expect(TEXT_SCALES).toEqual(expect.arrayContaining([0.9, 1, 1.25, 1.5]))
    const opened = measured.filter(m => m.name !== 'stepped')
    expect(opened).toHaveLength(2 * TEXT_SCALES.length * Object.keys(WIDTHS).length)
    // Stepped from 100% to the largest and back to the smallest, each size on the way.
    const up = TEXT_SCALES.slice(TEXT_SCALES.indexOf(1) + 1)
    expect(measured.filter(m => m.name === 'stepped').map(m => m.textScale)).toEqual([...up, ...TEXT_SCALES.slice(0, -1).reverse()])
    for (const m of opened) {
      expect(m.textScale, `${m.name} at ${m.scale}`).toBe(m.scale)
      // Its New message, Invite, mailboxes and section headings.
      expect(m.boxes.map(b => b.text), `${m.name} at ${m.scale}`).toEqual(expect.arrayContaining(['Inbox', 'Mailboxes', 'Sorted for you']))
    }
    // The bar's room is the sidebar's: its narrowest that much wider (#710).
    const bar = measured.find(m => m.accounts).bar
    for (const m of opened) expect(m.min, `${m.name} at ${m.scale}`).toBe(WIDTHS.narrowest + bar)
    for (const accounts of [false, true]) {
      expect(opened.filter(m => m.accounts === accounts && m.name === 'narrowest').map(m => m.width)).toEqual(TEXT_SCALES.map(() => WIDTHS.narrowest + bar))
      expect(opened.filter(m => m.accounts === accounts && m.name === 'first').map(m => m.width)).toEqual(TEXT_SCALES.map(() => WIDTHS.first))
    }
  })

  it('measured it with a scroll bar that takes room, the made-up accounts making it scroll', () => {
    for (const m of measured.filter(m => m.accounts)) {
      const at = `${m.name} at ${m.scale}`
      expect(m.scrolls, at).toBe(true)
      expect(m.bar, at).toBeGreaterThan(0)
      expect(m.headings.map(h => h.text), at).toEqual(['Mailboxes', 'Gmail · ada.lovelace', 'Gmail · ada', 'Northwind', 'Harbourside', 'Sorted for you'])
    }
  })

  it('shows an account’s name as it is written, not in capitals', () => {
    const accounts = ['Gmail · ada.lovelace', 'Gmail · ada', 'Northwind', 'Harbourside']
    for (const m of measured.filter(m => m.accounts)) {
      for (const h of m.headings.filter(h => accounts.includes(h.text))) expect(h.transform, `${h.text}, ${m.name} at ${m.scale}`).toBe('none')
    }
  })

  it('breaks a heading’s word across lines only where it is wider than the line by itself', () => {
    const broken = measured.flatMap(wronglyBroken)
    expect(broken).toEqual([])
  })

  it('would see a word broken that fits a line by itself (headings made to break anywhere)', () => {
    expect(control.headings.flatMap(h => h.words).filter(w => w.broken)).not.toEqual([])
    expect(wronglyBroken(control)).not.toEqual([])
  })

  it('crops no words: each box is as wide as its words, and they stay in the sidebar', () => {
    // A box cut with an ellipsis is narrower than what it scrolls, and words cut off without one are wider than the room
    // (by more than a pixel: a flex box's width and its words' are laid out to fractions apart).
    const cropped = measured.flatMap(m => m.boxes.filter(b => b.scrollWidth > b.clientWidth || b.words > b.room + 1 || !b.inside)
      .map(b => `“${b.text}” (${b.className}) at ${m.width} px, ${m.scale * 100}%, ${m.fold ?? 'unfolded'}${m.accounts ? `, scrolling (bar ${m.bar})` : ''}: ${b.words.toFixed(1)} in ${b.room}${b.inside ? '' : ', out of the sidebar or under its bar'}`))
    expect(cropped).toEqual([])
  })

  it('names New message and Invite in words where they fit: at the first width up to 100%', () => {
    for (const m of measured.filter(m => ['first', 'stepped'].includes(m.name) && m.textScale <= 1)) {
      expect(m.boxes.map(b => b.text), `${m.scale}`).toEqual(expect.arrayContaining(['New message', 'Invite']))
    }
  })
})
