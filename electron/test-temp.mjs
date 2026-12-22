// A temp folder for each test run, removed when the run ends (#305): vitest's (vite.config.ts globalSetup, below) and
// the end-to-end scripts' (e2e.mjs, e2e-page-dies.mjs, e2e-updates.mjs). service/build.gradle.kts does the same for
// the service's tests, in Kotlin, and the two must stay alike: either may clear the other's.
//
// Every run's folder is in one per-user folder of the system's temp folder, <tmp>/liberation-mail-tests-<user>/, named
// <kind>-<pid>-<start>-<random>: the run's process id, and a hash of when that process started (Linux: field 22 of
// /proc/<pid>/stat; macOS: `ps -o lstart=`, in C and UTC; Windows: only whether it is running). The folder and its name
// are made in one step, so a folder is never there without its owner. A run that is killed can't remove its own, so
// each run, as it starts, removes those whose process has gone, or is another process now holding the same id (another
// start). A run that is still going is never touched, however long it has run, in this checkout or another. Anything
// else in the parent folder is left as it is, and the parent itself is removed by the last run to end in it.
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { chmodSync, lstatSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, readlinkSync, rmdirSync, rmSync } from 'node:fs'
import { tmpdir, userInfo } from 'node:os'
import { dirname, join, resolve } from 'node:path'

/** A run's folder: <kind>-<pid>-<start>-<random>. */
const RUN = /^[a-z0-9]+-(\d+)-([0-9a-f]{8})-/
/** Said of a process whose start can't be read (no ps): its folders are kept. */
const UNKNOWN = Symbol('unknown')

/**
 * The folder every run's folder is in: <tmp>/liberation-mail-tests-<user>, and -ns<id> after it in a Linux pid
 * namespace other than the first (a container's, whose pids aren't the host's, so neither may judge the other's runs),
 * and -time<id> in a time namespace other than the first (whose start times are shifted by its boot time's offset).
 */
export function parentFolder(base = tmpdir()) {
  return join(resolve(base), `liberation-mail-tests-${userInfo().username.replace(/[^A-Za-z0-9._-]/g, '_')}${namespace()}`)
}

function namespace() {
  if (process.platform !== 'linux') return ''
  // The kernel's first namespaces' (PROC_PID_INIT_INO, PROC_TIME_INIT_INO): none where it has none (an older kernel's time).
  const other = (kind, first, mark) => {
    try {
      const ns = readlinkSync(`/proc/self/ns/${kind}`).replace(/\D/g, '')
      return ns === first ? '' : `${mark}${ns}`
    } catch {
      return ''
    }
  }
  return other('pid', '4026531836', '-ns') + other('time', '4026531834', '-time')
}

/** When process `pid` started, as text the Kotlin copy reads the same; null once it has gone. */
export function startOf(pid) {
  if (process.platform === 'linux') {
    // A pid namespace's process may see another's /proc (`unshare --pid` without --mount-proc), where its pids are other
    // processes': not read at all, so nothing is judged and this run refuses to start.
    if (!procIsOurs()) return UNKNOWN
    try {
      const stat = readFileSync(`/proc/${pid}/stat`, 'utf8')
      // After the command's name, in parentheses, which may hold spaces: field 3 on, so field 22 is the 20th.
      return stat.slice(stat.lastIndexOf(')') + 2).split(' ')[19] ?? UNKNOWN
    } catch (error) {
      return error.code === 'ENOENT' || error.code === 'ESRCH' ? null : UNKNOWN
    }
  }
  if (process.platform === 'win32') {
    try {
      process.kill(pid, 0)
      return 'running'
    } catch (error) {
      return error.code === 'ESRCH' ? null : 'running'
    }
  }
  const ps = spawnSync('ps', ['-o', 'lstart=', '-p', String(pid)], { encoding: 'utf8', env: { ...process.env, LC_ALL: 'C', TZ: 'UTC' } })
  if (ps.error) return UNKNOWN
  const out = ps.stdout.trim()
  return out || (ps.status === 1 ? null : UNKNOWN)
}

let ours
function procIsOurs() {
  if (ours === undefined) {
    try {
      ours = readlinkSync('/proc/self') === String(process.pid)
    } catch {
      ours = false
    }
  }
  return ours
}

const hash = start => createHash('sha256').update(start).digest('hex').slice(0, 8)

/** Whether the run that made folder `name` has gone: its process has, or its id is another process's now. */
export function gone(name) {
  const [, pid, start] = RUN.exec(name) ?? []
  if (!pid) return false
  const now = startOf(Number(pid))
  return now === null || (now !== UNKNOWN && hash(now) !== start)
}

/** Removes a folder and all in it, a folder closed to its owner too (a test may chmod 000 one). Never follows a link. */
export function removeFolder(dir) {
  try {
    rmSync(dir, { recursive: true, force: true })
  } catch {
    const open = d => {
      let stat
      try {
        stat = lstatSync(d)
      } catch {
        return
      }
      if (!stat.isDirectory()) return
      try {
        chmodSync(d, 0o700)
        for (const name of readdirSync(d)) open(join(d, name))
      } catch {
        // What is left, the next run tries again.
      }
    }
    open(dir)
    try {
      rmSync(dir, { recursive: true, force: true })
    } catch {
      // As above.
    }
  }
}

/** The parent folder, made if it isn't there: refused unless a folder of this user's (not a link someone else left). */
function ownParent(parent) {
  mkdirSync(parent, { recursive: true, mode: 0o700 })
  const stat = lstatSync(parent)
  if (!stat.isDirectory() || (process.getuid && stat.uid !== process.getuid())) {
    throw new Error(`${parent} isn't a folder of this user's: remove it, or set TMPDIR to another temp folder`)
  }
}

/** Removes the folders of runs that have gone. */
export function clearGone(parent = parentFolder()) {
  let names
  try {
    names = readdirSync(parent)
  } catch {
    return
  }
  for (const name of names) if (gone(name)) removeFolder(join(parent, name))
}

/** Clears runs gone, then makes this run's folder, `kind` naming what runs (vitest, e2e). */
export function makeRunFolder(kind, parent = parentFolder()) {
  // Unnamed, a run still going would look gone to a run that can tell.
  const start = startOf(process.pid)
  if (typeof start !== 'string') throw new Error("can't tell when this process started, so can't name its temp folder")
  let cleared = false
  for (;;) {
    try {
      ownParent(parent)
      // Once checked, so nothing is cleared through a link or in someone else's folder.
      if (!cleared) clearGone(parent)
      cleared = true
      return mkdtempSync(join(parent, `${kind}-${process.pid}-${hash(start)}-`))
    } catch (error) {
      // The parent removed by a run that ended just now, as the last in it (removeRunFolder): made again.
      if (error.code !== 'ENOENT') throw error
    }
  }
}

/** Removes a run's folder, and the parent folder too when no other run's is in it, so nothing is left behind. */
export function removeRunFolder(dir) {
  removeFolder(dir)
  try {
    rmdirSync(dirname(dir))
  } catch {
    // Another run's folder is in it (or something else): left.
  }
}

/** Points this process's temp folder, and its children's, at `dir`. */
export function useAsTemp(dir) {
  process.env.TMPDIR = dir
  if (process.platform === 'win32') process.env.TMP = process.env.TEMP = dir
}

let e2e = null

/**
 * Where an end-to-end script makes its folders: MAIL_E2E_DIR when set (the caller's, left to it), otherwise this run's
 * own, made once, the temp folder of the app and services it starts too, and removed as the script exits, failed or not.
 */
export function e2eFolder() {
  if (process.env.MAIL_E2E_DIR) return process.env.MAIL_E2E_DIR
  if (!e2e) {
    e2e = makeRunFolder('e2e')
    useAsTemp(e2e)
    process.on('exit', () => removeRunFolder(e2e))
  }
  return e2e
}

// vitest's globalSetup (vite.config.ts): one folder for the run, which every test's tmpdir() and every process a test
// starts use, made before the workers start, and removed after the last test, or as vitest exits.
let run = null

export function setup() {
  run = makeRunFolder('vitest')
  useAsTemp(run)
  process.on('exit', () => removeRunFolder(run))
}

export function teardown() {
  if (run) removeRunFolder(run)
}
