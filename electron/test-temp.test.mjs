// A temp folder per test run, removed as the run ends or is stopped, a killed run's by a run a day later (#305): test-temp.mjs.
import { spawn } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, realpathSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { basename, dirname, isAbsolute, join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { MAX_AGE, RUN, makeRunFolder, old, parentFolder, removeFolder } from './test-temp.mjs'

const hours = h => Math.floor(Date.now() / 1000) - h * 60 * 60

/**
 * A run in a process of its own, its folder in `parent`: ends (`end`), fails (`fail`) or waits to be stopped (`wait`, or
 * `own`: answering SIGTERM itself, as vitest does, with a listener added before removeAtExit's and its own exit code).
 */
function runIn(parent, how) {
  const child = spawn(process.execPath, ['--input-type=module', '-e', `
    import { makeRunFolder, removeAtExit } from ${JSON.stringify(new URL('./test-temp.mjs', import.meta.url).href)}
    const dir = makeRunFolder('e2e', process.argv[1])
    if (process.argv[2] === 'own') process.once('SIGTERM', () => { process.exitCode = 7; setTimeout(() => process.exit(), 50) })
    removeAtExit(dir)
    console.log(dir)
    if (process.argv[2] === 'fail') throw new Error('a test failed')
    if (process.argv[2] === 'wait' || process.argv[2] === 'own') setInterval(() => {}, 1000)`, parent, how], { stdio: ['ignore', 'pipe', 'pipe'] })
  let out = ''
  child.stdout.on('data', d => (out += d))
  const folder = new Promise(resolve => child.stdout.on('data', () => out.includes('\n') && resolve(out.trim())))
  const exited = new Promise(resolve => child.on('exit', (code, signal) => resolve({ code, signal })))
  return { child, folder, exited }
}

describe('a test run’s temp folder', () => {
  it('is this run’s, in the tests’ parent folder: every tmpdir() in a test, and every process a test starts', () => {
    const run = realpathSync(tmpdir())
    expect(dirname(run)).toBe(realpathSync(parentFolder(dirname(dirname(run)))))
    expect(basename(run)).toMatch(/^vitest-\d+-[A-Za-z0-9]{6}$/)
    expect(old(basename(run))).toBe(false)
    expect(realpathSync(process.env.TMPDIR)).toBe(run)
  })

  it('is named for when it was made', () => {
    const parent = join(mkdtempSync(join(tmpdir(), 'named-')), 'parent')
    const before = Math.floor(Date.now() / 1000)
    const made = Number(/^vitest-(\d+)-/.exec(basename(makeRunFolder('vitest', parent)))[1])
    expect(made).toBeGreaterThanOrEqual(before)
    expect(made).toBeLessThanOrEqual(Math.floor(Date.now() / 1000))
  })

  it('is removed as its run ends, passed or failed, and when it is stopped with SIGTERM or SIGINT', async () => {
    const parent = join(mkdtempSync(join(tmpdir(), 'ends-')), 'parent')
    // Windows has no signals to catch: a kill there is a SIGKILL's.
    // And a process that answers the signal itself (vitest's, added first) exits as it says, not as removeAtExit would.
    const signals = process.platform === 'win32' ? [] : [['wait', 'SIGTERM', 143], ['wait', 'SIGINT', 130], ['own', 'SIGTERM', 7]]
    for (const [how, signal, code] of [['end', null, 0], ['fail', null, 1], ...signals]) {
      const run = runIn(parent, how)
      const folder = await run.folder
      if (signal) {
        expect(existsSync(folder)).toBe(true)
        run.child.kill(signal)
      }
      expect(await run.exited, `${how} ${signal}`).toEqual({ code, signal: null })
      expect(existsSync(folder), `${how} ${signal}`).toBe(false)
    }
    // And the parent with it, as the last run in it.
    expect(existsSync(parent)).toBe(false)
  })

  it.runIf(process.platform !== 'win32')('is left by a run killed outright, till a run starts a day after it was made', async () => {
    const parent = join(mkdtempSync(join(tmpdir(), 'killed-')), 'parent')
    const run = runIn(parent, 'wait')
    const folder = await run.folder
    run.child.kill('SIGKILL')
    await run.exited
    expect(existsSync(folder)).toBe(true)
    makeRunFolder('vitest', parent)
    expect(existsSync(folder)).toBe(true)
  })

  it.runIf(process.platform !== 'win32')('clears runs made more than a day ago, nothing newer, nor anything else', () => {
    const parent = join(mkdtempSync(join(tmpdir(), 'runs-')), 'parent')
    mkdirSync(parent)
    const killed = join(parent, `gradle-${hours(25)}-abc123`)
    const newer = join(parent, `vitest-${hours(23)}-def456`)
    const others = ['not-a-run', `e2e-${hours(25)}`, `e2e-${hours(25)}-abc`, `E2E-${hours(25)}-abc123`, `e2e-x${hours(25)}-abc123`]
    for (const d of [killed, newer, ...others.map(o => join(parent, o))]) mkdirSync(join(d, 'inside'), { recursive: true })
    // A folder in the killed run's, closed to its owner, one it can read only, and a link out of it: the link's target kept.
    const outside = mkdtempSync(join(tmpdir(), 'outside-'))
    writeFileSync(join(outside, 'keep.txt'), 'x')
    symlinkSync(outside, join(killed, 'link'))
    mkdirSync(join(killed, 'ro'))
    writeFileSync(join(killed, 'ro', 'f'), 'x')
    chmodSync(join(killed, 'ro'), 0o500)
    chmodSync(join(killed, 'inside'), 0o000)

    const mine = makeRunFolder('vitest', parent)
    expect(readdirSync(parent).sort()).toEqual([basename(newer), basename(mine), ...others].sort())
    expect(existsSync(join(outside, 'keep.txt'))).toBe(true)
  })

  it.runIf(process.platform !== 'win32')('takes away, not through, a link or a file named as a killed run’s', () => {
    const parent = join(mkdtempSync(join(tmpdir(), 'named-link-')), 'parent')
    mkdirSync(parent)
    const outside = mkdtempSync(join(tmpdir(), 'outside-'))
    writeFileSync(join(outside, 'keep.txt'), 'x')
    symlinkSync(outside, join(parent, `gradle-${hours(25)}-abc123`))
    writeFileSync(join(parent, `vitest-${hours(25)}-abc123`), 'x')
    const mine = makeRunFolder('vitest', parent)
    expect(readdirSync(parent)).toEqual([basename(mine)])
    expect(existsSync(join(outside, 'keep.txt'))).toBe(true)
  })

  it('takes a run for old only past a day', () => {
    const now = Date.now()
    const at = seconds => `gradle-${Math.floor(now / 1000) - seconds}-abc123`
    expect(old(at(MAX_AGE), now)).toBe(false)
    expect(old(at(MAX_AGE + 1), now)).toBe(true)
    // A clock set back: kept.
    expect(old(at(-MAX_AGE), now)).toBe(false)
  })

  it.runIf(process.platform !== 'win32')('touches nothing through a parent folder that is a link, or not this user’s', () => {
    const base = mkdtempSync(join(tmpdir(), 'linked-'))
    // Someone's link where the parent goes, to a folder of this user's that holds what looks like a killed run's.
    const target = mkdtempSync(join(tmpdir(), 'target-'))
    const lookalike = join(target, `gradle-${hours(25)}-abc123`)
    mkdirSync(lookalike)
    symlinkSync(target, parentFolder(base))
    expect(() => makeRunFolder('vitest', parentFolder(base))).toThrow(/isn't a folder of this user's/)
    expect(existsSync(lookalike)).toBe(true)
  })

  it.runIf(process.platform !== 'win32')('refuses, rather than trying for ever, a temp folder that is a link to nothing', () => {
    const base = join(mkdtempSync(join(tmpdir(), 'dangling-')), 'tmp')
    symlinkSync(join(dirname(base), 'gone'), base)
    expect(() => makeRunFolder('vitest', parentFolder(base))).toThrow(/ENOENT/)
  })

  it('is the end-to-end scripts’ own, their temp folder and removed as they exit, but never MAIL_E2E_DIR', async () => {
    const script = `import { e2eFolder } from ${JSON.stringify(new URL('./test-temp.mjs', import.meta.url).href)}
      console.log(JSON.stringify([e2eFolder(), e2eFolder(), process.env.TMPDIR]))`
    const runScript = env =>
      new Promise((resolve, reject) => {
        const child = spawn(process.execPath, ['--input-type=module', '-e', script], { env, stdio: ['ignore', 'pipe', 'inherit'] })
        let out = ''
        child.stdout.on('data', d => (out += d))
        child.on('error', reject)
        child.on('exit', code => (code === 0 ? resolve(JSON.parse(out)) : reject(new Error(`exit ${code}`))))
      })
    const base = mkdtempSync(join(tmpdir(), 'e2e-'))
    const env = { ...process.env, TMPDIR: base, TMP: base, TEMP: base }
    delete env.MAIL_E2E_DIR
    const [own, again, temp] = await runScript(env)
    expect(dirname(own)).toBe(parentFolder(base))
    expect(basename(own)).toMatch(RUN)
    expect([again, temp]).toEqual([own, own])
    expect(existsSync(own)).toBe(false)
    // The caller's folder: used as it is, and left, with what is in it.
    const given = mkdtempSync(join(tmpdir(), 'given-'))
    writeFileSync(join(given, 'keep.txt'), 'x')
    expect(await runScript({ ...env, MAIL_E2E_DIR: given })).toEqual([given, given, base])
    expect(existsSync(join(given, 'keep.txt'))).toBe(true)
  })

  it('is in an absolute folder, whatever TMPDIR says', () => {
    expect(isAbsolute(parentFolder('relative'))).toBe(true)
  })

  it('removes a folder with a folder closed to its owner in it', () => {
    const dir = mkdtempSync(join(tmpdir(), 'closed-'))
    mkdirSync(join(dir, 'a', 'b'), { recursive: true })
    writeFileSync(join(dir, 'a', 'b', 'f'), 'x')
    chmodSync(join(dir, 'a'), 0o000)
    // And one it can read but not write (build.gradle.kts TestTemp.remove opens it the same).
    mkdirSync(join(dir, 'ro'))
    writeFileSync(join(dir, 'ro', 'f'), 'x')
    chmodSync(join(dir, 'ro'), 0o500)
    removeFolder(dir)
    expect(existsSync(dir)).toBe(false)
  })
})
