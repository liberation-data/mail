// xvfb-run.mjs (#311): the command starts only once its Xvfb takes connections, however slow Xvfb is to start, on a
// display of its own, with its cookie and without the session's Wayland display; it exits as the command did, and
// leaves no Xvfb and no cookie behind. Linux with Xvfb only.
import { spawn, spawnSync } from 'node:child_process'
import { chmodSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, describe, expect, it } from 'vitest'
import { XVFB_RUN, authorityFile } from './xvfb-run.mjs'

const canRun = process.platform === 'linux' && spawnSync('which', ['Xvfb']).status === 0
const temps = []
afterAll(() => temps.forEach(d => rmSync(d, { recursive: true, force: true })))

// The command: connects to its display's socket as it starts, and says what it found.
const PROBE = `
const net = require('net');
const display = process.env.DISPLAY;
const socket = net.connect('/tmp/.X11-unix/X' + display.slice(1));
const say = connected => {
  require('fs').writeFileSync(process.env.PROBE_RESULT, JSON.stringify({ display, connected, wayland: process.env.WAYLAND_DISPLAY ?? null, auth: process.env.XAUTHORITY, cookie: require('fs').existsSync(process.env.XAUTHORITY) }));
  process.exit(7);
};
socket.on('connect', () => (socket.end(), say(true)));
socket.on('error', () => say(false));
`

function run(env) {
  const dir = mkdtempSync(join(tmpdir(), 'mail-xvfb-run-'))
  temps.push(dir)
  writeFileSync(join(dir, 'probe.cjs'), PROBE)
  const result = join(dir, 'result.json')
  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [XVFB_RUN, process.execPath, join(dir, 'probe.cjs')], { env: { ...process.env, PROBE_RESULT: result, WAYLAND_DISPLAY: 'wayland-0', ...env }, stdio: ['ignore', 'ignore', 'pipe'] })
    let stderr = ''
    child.stderr.on('data', d => (stderr += d))
    child.on('error', reject)
    child.on('exit', code => {
      if (!existsSync(result)) return reject(new Error(`no result (${code}):\n${stderr}`))
      resolve({ code, ...JSON.parse(readFileSync(result, 'utf8')) })
    })
  })
}

describe.skipIf(!canRun)('a command on an Xvfb screen of its own', () => {
  it('starts once its Xvfb takes connections, as it did, and leaves nothing behind', async () => {
    const r = await run()
    expect(r).toMatchObject({ code: 7, connected: true, wayland: null, cookie: true })
    expect(r.display).toMatch(/^:\d+$/)
    expect(existsSync(`/tmp/.X11-unix/X${r.display.slice(1)}`)).toBe(false)
    expect(existsSync(r.auth)).toBe(false)
  }, 60000)

  it('waits for an Xvfb slow to start, as on a busy machine, where xvfb-run went on after 3 s', async () => {
    const bin = mkdtempSync(join(tmpdir(), 'mail-slow-xvfb-'))
    temps.push(bin)
    const real = spawnSync('which', ['Xvfb'], { encoding: 'utf8' }).stdout.trim()
    writeFileSync(join(bin, 'Xvfb'), `#!/bin/sh\nsleep 4\nexec ${real} "$@"\n`)
    chmodSync(join(bin, 'Xvfb'), 0o755)
    const r = await run({ PATH: `${bin}:${process.env.PATH}` })
    expect(r).toMatchObject({ code: 7, connected: true })
  }, 60000)

  it('stops its Xvfb when it is killed itself, as a test that times out kills it', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-xvfb-run-'))
    temps.push(dir)
    const said = join(dir, 'said.json')
    // A command that never ends: says its display and pid, then waits.
    writeFileSync(join(dir, 'stays.cjs'), `require('fs').writeFileSync(${JSON.stringify(said)}, JSON.stringify({ display: process.env.DISPLAY, pid: process.pid })); setInterval(() => {}, 1000)`)
    const wrapper = spawn(process.execPath, [XVFB_RUN, process.execPath, join(dir, 'stays.cjs')], { stdio: 'ignore' })
    const until = async (what, ms = 20000) => {
      for (const end = Date.now() + ms; !what(); await new Promise(r => setTimeout(r, 50))) if (Date.now() > end) throw new Error('timed out')
    }
    await until(() => existsSync(said))
    const { display, pid } = JSON.parse(readFileSync(said, 'utf8'))
    try {
      const socket = `/tmp/.X11-unix/X${display.slice(1)}`
      expect(existsSync(socket)).toBe(true)
      wrapper.kill('SIGKILL')
      await until(() => !existsSync(socket))
    } finally {
      try { process.kill(pid, 'SIGKILL') } catch { /* gone with its screen */ }
    }
  }, 60000)

  it('exits as a shell does for a command a signal ended, whichever signal (a crash too)', async () => {
    const child = spawn(process.execPath, [XVFB_RUN, 'sh', '-c', 'kill -USR2 $$'], { stdio: 'ignore' })
    const code = await new Promise((resolve, reject) => (child.on('error', reject), child.on('exit', resolve)))
    expect(code).toBe(128 + 12)
  }, 60000)

  it('writes a cookie any display matches, for Xvfb and the command alike', () => {
    const cookie = Buffer.alloc(16, 0xab)
    const file = authorityFile(cookie)
    // FamilyWild, no address, no display number, the MIT cookie's name, the cookie.
    expect(file.subarray(0, 6).toString('hex')).toBe('ffff00000000')
    expect(file.subarray(6, 8).readUInt16BE()).toBe(18)
    expect(file.subarray(8, 26).toString()).toBe('MIT-MAGIC-COOKIE-1')
    expect(file.subarray(26, 28).readUInt16BE()).toBe(16)
    expect(file.subarray(28)).toEqual(cookie)
  })
})
