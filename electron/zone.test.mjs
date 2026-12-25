// The zone Mail sets at its start where TZ is a bare offset (#589), and that Mail's window then keeps the computer's own
// time: in Electron itself, as Node reads these otherwise. On Linux on an Xvfb screen of its own (xvfb-run.mjs), so no
// window reaches the person's; skipped elsewhere.
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, describe, expect, it } from 'vitest'
import { XVFB_RUN } from './xvfb-run.mjs'

const require = createRequire(import.meta.url)
const { zoneFor } = require('./zone.cjs')

describe('zoneFor', () => {
  it.each([
    ['GMT+10', 'Etc/GMT+10'], ['GMT10', 'Etc/GMT+10'], ['AEST-10', 'Etc/GMT-10'], [':AEST-10', 'Etc/GMT-10'], ['<-03>3', 'Etc/GMT+3'], ['<+1030>-10:30', undefined],
    ['EST+05:00:00', 'Etc/GMT+5'], ['XXX-14', 'Etc/GMT-14'], ['XXX-15', undefined], ['XXX12', 'Etc/GMT+12'], ['XXX13', undefined],
    ['UTC0', 'UTC'], ['GMT-0', 'UTC'], ['IST-5:30', 'Asia/Kolkata'], ['<+0545>-5:45', 'Asia/Kathmandu'], ['XXX9:30', 'Pacific/Marquesas'], ['IST5:30', undefined], ['XXX-5:30:20', undefined],
    // Zones already, or nothing to go by.
    [undefined, undefined], ['', undefined], ['UTC', undefined], ['Australia/Sydney', undefined], [':Europe/Oslo', undefined], ['Etc/GMT+10', undefined], ['EST5EDT', undefined],
    ['AEST-10AEDT,M10.1.0,M4.1.0/3', undefined], ['/etc/localtime', undefined], [':/etc/localtime', undefined],
  ])('%s: %s', (tz, zone) => expect(zoneFor(tz)).toBe(zone))

  it('gives a zone at that offset all year, for every quarter of an hour it has one for', () => {
    const year = new Date().getUTCFullYear()
    const given = []
    for (let ahead = -15 * 60; ahead <= 15 * 60; ahead += 15) {
      const [h, m] = [Math.floor(Math.abs(ahead) / 60), Math.abs(ahead) % 60]
      const zone = zoneFor(`XXX${ahead > 0 ? '-' : ''}${h}:${String(m).padStart(2, '0')}`)
      if (!zone) continue
      given.push(zone)
      const wall = (time, timeZone) => new Date(time).toLocaleString('sv', { timeZone })
      for (let month = 0; month < 12; month++) {
        const time = Date.UTC(year, month, 15)
        expect(wall(time, zone), zone).toBe(wall(time + ahead * 60_000, 'UTC'))
      }
    }
    expect(given).toHaveLength(27 + 8) // whole hours from twelve behind to fourteen ahead, and the places
  })
})

const FIXTURE = `
const zone = require(process.env.ZONE_CJS).zoneFor(process.env.TZ);
if (zone) process.env.TZ = zone;
const { app, BrowserWindow } = require('electron');
app.setPath('userData', process.env.ZONE_USER_DATA);
app.whenReady().then(async () => {
  const win = new BrowserWindow({ show: false });
  await win.loadURL('data:text/html,zone');
  const ahead = await win.webContents.executeJavaScript('[6, 11].map(m => -new Date(2026, m, 22, 8).getTimezoneOffset())');
  const child = require('child_process').execFileSync(process.execPath, ['-p', '0 - new Date(2026, 6, 22, 8).getTimezoneOffset()'], { env: { ...process.env, ELECTRON_RUN_AS_NODE: '1' } });
  require('fs').writeFileSync(process.env.ZONE_RESULT, JSON.stringify({ ahead, child: Number(child) }));
  app.exit(0);
}).catch(e => { console.error(e); app.exit(1); });
`

const canRun = process.platform === 'linux' && spawnSync('which', ['Xvfb']).status === 0
// Each run's own process group, killed on every way out, as in frame-fit.test.mjs: no Xvfb or Electron is left behind.
const groups = new Set()
const sweep = () => {
  for (const pid of groups) {
    try { process.kill(-pid, 'SIGKILL') } catch { /* already gone */ }
  }
  groups.clear()
}
process.on('exit', sweep) // vitest ending the worker, whatever the test was doing
afterAll(sweep)

const run = (args, env) =>
  new Promise((resolve, reject) => {
    const child = spawn(process.execPath, args, { env, stdio: ['ignore', 'ignore', 'pipe'], detached: true })
    let stderr = ''
    child.stderr.on('data', chunk => (stderr += chunk))
    groups.add(child.pid)
    const timer = setTimeout(sweep, 60_000)
    child.on('error', reject)
    child.on('exit', code => {
      clearTimeout(timer)
      sweep()
      resolve({ code, stderr: stderr.slice(-4000) })
    })
  })

describe.runIf(canRun)('Mail’s window and what it starts, on a computer set to a bare offset', () => {
  it.each([['GMT+10', -600], ['AEST-10', 600], ['<-03>3', -180], ['IST-5:30', 330]])('%s is %i minutes ahead of UTC', async (tz, ahead) => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-zone-'))
    try {
      writeFileSync(join(dir, 'main.cjs'), FIXTURE)
      const { WAYLAND_DISPLAY: _, ELECTRON_RUN_AS_NODE: __, ...env } = process.env
      const r = await run([XVFB_RUN, require('electron'), '--no-sandbox', '--ozone-platform=x11', join(dir, 'main.cjs')], {
        ...env, TZ: tz, ZONE_CJS: require.resolve('./zone.cjs'), ZONE_USER_DATA: join(dir, 'user-data'), ZONE_RESULT: join(dir, 'result.json'),
      })
      expect(existsSync(join(dir, 'result.json')), `Electron exited (${r.code}) with no result:\n${r.stderr}`).toBe(true)
      expect(JSON.parse(readFileSync(join(dir, 'result.json'), 'utf8'))).toEqual({ ahead: [ahead, ahead], child: ahead })
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  }, 90_000)
})

it('main.cjs sets it before anything else', () => {
  const main = readFileSync(new URL('./main.cjs', import.meta.url), 'utf8')
  expect(main.indexOf('process.env.TZ = ')).toBeGreaterThan(0)
  expect(main.indexOf('process.env.TZ = ')).toBeLessThan(main.indexOf("require('electron')"))
})
