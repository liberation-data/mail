#!/usr/bin/env node
// A command on a screen of its own, never the person's (#311): `node electron/xvfb-run.mjs [-s 'Xvfb args'] command
// args…`, for the tests and end-to-end scripts that start Electron on Linux, in place of `xvfb-run -a`. Fedora's
// xvfb-run picks the first display with no lock file in /tmp (two runs at once can pick the same one, the second's Xvfb
// then failing) and starts the command after a fixed three seconds, its Xvfb up by then or not: on a busy machine
// Electron found no screen ("Missing X server or $DISPLAY"). Here Xvfb picks a free display itself and says which
// (-displayfd) only once it takes connections, and the command starts then. Its own MIT cookie, in a temp folder
// removed at the end, as xvfb-run's; no TCP. The session's Wayland display is never passed on (WAYLAND_DISPLAY),
// and the command's own output goes where this one's does. Exits as the command did, Xvfb stopped first.
import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { constants, tmpdir } from 'node:os'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { runDirectly } from './run-directly.mjs'

/** This script, to spawn with node: spawn(process.execPath, [XVFB_RUN, ...]). */
export const XVFB_RUN = fileURLToPath(import.meta.url)

/** How long Xvfb may take to take connections: far longer than it does, even on a loaded machine. */
const READY_MS = 60_000

/**
 * An Xauthority file of one entry that any display and address match (FamilyWild, no display number): Xvfb reads its
 * cookie at start (-auth), the command finds it by XAUTHORITY, both before the display number is known.
 */
export function authorityFile(cookie) {
  const field = b => {
    const n = Buffer.alloc(2)
    n.writeUInt16BE(b.length)
    return [n, b]
  }
  const family = Buffer.alloc(2)
  family.writeUInt16BE(0xffff)
  return Buffer.concat([family, ...field(Buffer.alloc(0)), ...field(Buffer.alloc(0)), ...field(Buffer.from('MIT-MAGIC-COOKIE-1')), ...field(cookie)])
}

/**
 * Starts Xvfb with these arguments; resolves its display number once it takes connections. Through setpriv
 * (util-linux), so Xvfb is stopped as this script goes however it goes: killed (SIGKILL, a test's timeout) included.
 */
function startXvfb(args, auth) {
  const xvfb = spawn('setpriv', ['--pdeathsig', 'TERM', '--', 'Xvfb', '-displayfd', '3', '-nolisten', 'tcp', '-auth', auth, ...args], { stdio: ['ignore', 'ignore', 'pipe', 'pipe'] })
  let said = ''
  let errors = ''
  xvfb.stderr.on('data', d => (errors += d))
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`Xvfb took no connections in ${READY_MS / 1000} s:\n${errors.slice(-2000)}`)), READY_MS)
    xvfb.stdio[3].on('data', d => {
      said += d
      const line = /^(\d+)\n/.exec(said)
      if (line) {
        clearTimeout(timer)
        resolve(Number(line[1]))
      }
    })
    xvfb.on('error', e => (clearTimeout(timer), reject(e)))
    xvfb.on('exit', code => (clearTimeout(timer), reject(new Error(`Xvfb ended (${code}) before it took connections:\n${errors.slice(-2000)}`))))
  })
  return { xvfb, ready }
}

async function main(argv) {
  const serverArgs = []
  while (argv[0] === '-s') {
    serverArgs.push(...argv[1].split(/\s+/).filter(Boolean))
    argv = argv.slice(2)
  }
  if (argv.length === 0) {
    console.error("Usage: node electron/xvfb-run.mjs [-s 'Xvfb args'] command args…")
    return 2
  }
  const dir = mkdtempSync(join(tmpdir(), 'mail-xvfb-'))
  const auth = join(dir, 'Xauthority')
  writeFileSync(auth, authorityFile(randomBytes(16)), { mode: 0o600 })
  const { xvfb, ready } = startXvfb(serverArgs, auth)
  const xvfbGone = new Promise(resolve => (xvfb.exitCode !== null ? resolve() : xvfb.once('exit', resolve)))
  let child
  const stop = signal => {
    if (child) child.kill(signal)
    else xvfb.kill('SIGTERM')
  }
  for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP']) process.on(signal, () => stop(signal))
  try {
    const display = await ready
    const env = { ...process.env, DISPLAY: `:${display}`, XAUTHORITY: auth }
    delete env.WAYLAND_DISPLAY
    child = spawn(argv[0], argv.slice(1), { env, stdio: 'inherit' })
    const [code, signal] = await new Promise((resolve, reject) => {
      child.on('error', reject)
      child.on('exit', (c, s) => resolve([c, s]))
    })
    return code ?? 128 + (constants.signals[signal] ?? 0)
  } catch (e) {
    console.error(e.message)
    return 1
  } finally {
    xvfb.kill('SIGTERM')
    await xvfbGone
    rmSync(dir, { recursive: true, force: true })
  }
}

if (runDirectly(import.meta)) process.exitCode = await main(process.argv.slice(2))
