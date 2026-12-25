// The zone Mail sets at its start where TZ is a bare offset (#589), and that Mail's window then keeps the computer's own
// time: in Electron itself, as Node reads these otherwise. On Linux on an Xvfb screen of its own (xvfb-run.mjs), so no
// window reaches the person's; skipped elsewhere.
import { spawnSync } from 'node:child_process'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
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

describe.runIf(canRun)('Mail’s window and what it starts, on a computer set to a bare offset', () => {
  it.each([['GMT+10', -600], ['AEST-10', 600], ['<-03>3', -180], ['IST-5:30', 330]])('%s is %i minutes ahead of UTC', (tz, ahead) => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-zone-'))
    try {
      writeFileSync(join(dir, 'main.cjs'), FIXTURE)
      const { WAYLAND_DISPLAY: _, ...env } = process.env
      const r = spawnSync(process.execPath, [XVFB_RUN, require('electron'), '--no-sandbox', '--ozone-platform=x11', join(dir, 'main.cjs')], {
        env: { ...env, TZ: tz, ZONE_CJS: require.resolve('./zone.cjs'), ZONE_USER_DATA: join(dir, 'user-data'), ZONE_RESULT: join(dir, 'result.json') },
        timeout: 60_000,
        encoding: 'utf8',
      })
      expect(r.status, r.stderr).toBe(0)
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
