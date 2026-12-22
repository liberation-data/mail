// A temp folder per test run, a killed run's cleared by the next, a running one's never (#305): test-temp.mjs.
import { spawn, spawnSync } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, realpathSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { basename, dirname, isAbsolute, join } from 'node:path'
import { createHash } from 'node:crypto'
import { describe, expect, it } from 'vitest'
import { clearGone, makeRunFolder, parentFolder, removeFolder, removeRunFolder, startOf } from './test-temp.mjs'

const hash = start => createHash('sha256').update(start).digest('hex').slice(0, 8)
const exited = child => new Promise(resolve => (child.exitCode !== null ? resolve() : child.once('exit', resolve)))

describe('a test run’s temp folder', () => {
  it('is this run’s, in the tests’ parent folder: every tmpdir() in a test, and every process a test starts', () => {
    const run = realpathSync(tmpdir())
    expect(dirname(run)).toBe(realpathSync(parentFolder(dirname(dirname(run)))))
    expect(basename(run)).toMatch(/^vitest-\d+-[0-9a-f]{8}-/)
    expect(realpathSync(process.env.TMPDIR)).toBe(run)
  })

  it.runIf(process.platform !== 'win32')('clears the folders of runs gone, never one still going, nor anything else', async () => {
    const parent = join(mkdtempSync(join(tmpdir(), 'runs-')), 'parent')
    // A run that has gone: a process that started, made its folder and was killed.
    const dead = spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'])
    const deadStart = startOf(dead.pid)
    dead.kill('SIGKILL')
    await exited(dead)
    // One still going, in another checkout, perhaps for hours.
    const live = spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'])
    let liveRun
    try {
      mkdirSync(parent, { recursive: true })
      const deadRun = join(parent, `gradle-${dead.pid}-${hash(deadStart)}-abc123`)
      liveRun = join(parent, `vitest-${live.pid}-${hash(startOf(live.pid))}-def456`)
      // The live one's id, as another process that started at another time would hold it.
      const reused = join(parent, `e2e-${live.pid}-${hash('another start')}-ghi789`)
      const other = join(parent, 'not-a-run')
      for (const d of [deadRun, liveRun, reused, other]) mkdirSync(join(d, 'inside'), { recursive: true })
      // A folder in a killed run's, closed to its owner, and a link out of it: removed, the link's target never.
      const outside = mkdtempSync(join(tmpdir(), 'outside-'))
      writeFileSync(join(outside, 'keep.txt'), 'x')
      symlinkSync(outside, join(deadRun, 'link'))
      chmodSync(join(deadRun, 'inside'), 0o000)

      const mine = makeRunFolder('vitest', parent)
      expect(readdirSync(parent).sort()).toEqual([basename(liveRun), basename(mine), 'not-a-run'].sort())
      expect(existsSync(join(outside, 'keep.txt'))).toBe(true)
      expect(basename(mine)).toMatch(new RegExp(`^vitest-${process.pid}-${hash(startOf(process.pid))}-`))

      // Its own and the live run's are kept by the next run too.
      clearGone(parent)
      expect(readdirSync(parent).sort()).toEqual([basename(liveRun), basename(mine), 'not-a-run'].sort())
    } finally {
      live.kill('SIGKILL')
    }
    await exited(live)
    // Once that run has gone too, the next clears it.
    clearGone(parent)
    expect(existsSync(liveRun)).toBe(false)
  })

  it.runIf(process.platform !== 'win32')('touches nothing through a parent folder that is a link, or not this user’s', async () => {
    const base = mkdtempSync(join(tmpdir(), 'linked-'))
    // Someone's link where the parent goes, to a folder of this user's that holds what looks like a killed run's.
    const target = mkdtempSync(join(tmpdir(), 'target-'))
    const dead = spawn(process.execPath, ['-e', 'setInterval(() => {}, 1000)'])
    const deadStart = startOf(dead.pid)
    dead.kill('SIGKILL')
    await exited(dead)
    const lookalike = join(target, `gradle-${dead.pid}-${hash(deadStart)}-abc123`)
    mkdirSync(lookalike)
    symlinkSync(target, parentFolder(base))
    expect(() => makeRunFolder('vitest', parentFolder(base))).toThrow(/isn't a folder of this user's/)
    expect(existsSync(lookalike)).toBe(true)
  })

  it.runIf(process.platform === 'linux').for([
    ['pid namespace (a container sharing the temp folder)', ['--pid', '--fork', '--mount-proc']],
    // Where every start time reads shifted by the offset, so a run still going looks like another process's.
    ['time namespace, its boot time moved', ['--time', '--boottime', '100000', '--fork']],
  ])('never clears a run in another %s', ([, namespace], ctx) => {
    const unshare = ['--user', '--map-current-user', ...namespace]
    if (spawnSync('unshare', [...unshare, 'true']).status !== 0) ctx.skip()
    const base = mkdtempSync(join(tmpdir(), 'ns-'))
    // This process's run, still going: inside the namespace its pid is no one's, or another process's.
    const host = makeRunFolder('vitest', parentFolder(base))
    const inside = spawnSync('unshare', [...unshare, process.execPath, '--input-type=module', '-e',
      `import { makeRunFolder, parentFolder } from ${JSON.stringify(new URL('./test-temp.mjs', import.meta.url).href)}
       console.log(makeRunFolder('e2e', parentFolder(process.argv[1])))`, base], { encoding: 'utf8' })
    expect(inside.status, inside.stderr).toBe(0)
    expect(existsSync(host)).toBe(true)
    expect(dirname(inside.stdout.trim())).not.toBe(dirname(host))
    removeRunFolder(host)
    removeRunFolder(inside.stdout.trim())
  })

  it.runIf(process.platform === 'linux')('refuses in a pid namespace that sees another’s /proc, whose pids are other processes', ctx => {
    const unshare = ['--user', '--map-current-user', '--pid', '--fork']
    if (spawnSync('unshare', [...unshare, 'true']).status !== 0) ctx.skip()
    const base = mkdtempSync(join(tmpdir(), 'hostproc-'))
    // Its pid 1, read in the host's /proc, is the host's init, there as long as the machine is.
    const inside = spawnSync('unshare', [...unshare, process.execPath, '--input-type=module', '-e',
      `import { makeRunFolder, parentFolder, startOf } from ${JSON.stringify(new URL('./test-temp.mjs', import.meta.url).href)}
       console.log(typeof startOf(process.pid)); makeRunFolder('e2e', parentFolder(process.argv[1]))`, base], { encoding: 'utf8' })
    expect(inside.stdout.trim()).toBe('symbol')
    expect(inside.stderr).toMatch(/can't tell when this process started/)
    expect(inside.status).not.toBe(0)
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
