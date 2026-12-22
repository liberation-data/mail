// A temp folder for each test run, removed when the run ends (#305): vitest's (vite.config.ts globalSetup, below) and
// the end-to-end scripts' (e2e.mjs, e2e-page-dies.mjs, e2e-updates.mjs). service/build.gradle.kts does the same for
// the service's tests, in Kotlin, and the two must stay alike: either may clear the other's.
//
// Every run's folder is in one per-user folder of the system's temp folder, <tmp>/liberation-mail-tests-<user>/, named
// <kind>-<made>-<random>, <made> the time it was made in seconds since 1970. A run removes its own as it ends, passed or
// failed, and on SIGINT or SIGTERM. A run killed outright (SIGKILL) can't, so each run, as it starts, removes the
// folders whose name says they were made more than a day ago (MAX_AGE). No run lasts that long, and nothing else is
// asked, neither the run's process nor the folder's times. A run going on for more than a day would lose its folder.
// Names that don't read so are left as they are, and the parent itself is removed by the last run to end in it.
import { chmodSync, lstatSync, mkdirSync, mkdtempSync, readdirSync, rmdirSync, rmSync } from 'node:fs'
import { tmpdir, userInfo } from 'node:os'
import { dirname, join, resolve } from 'node:path'

/** A run's folder: <kind>-<made>-<random>; the Kotlin copy's is the same text. */
export const RUN = /^[a-z][a-z0-9]*-(\d{1,12})-[A-Za-z0-9]{6}$/
/** How old a run's folder is when a run starting takes it for a killed run's, in seconds: a day. */
export const MAX_AGE = 24 * 60 * 60

/** The folder every run's folder is in: <tmp>/liberation-mail-tests-<user>. */
export function parentFolder(base = tmpdir()) {
  return join(resolve(base), `liberation-mail-tests-${userInfo().username.replace(/[^A-Za-z0-9._-]/g, '_')}`)
}

/** Whether folder `name` is a run's made more than MAX_AGE before `now` (in ms). */
export function old(name, now = Date.now()) {
  const made = RUN.exec(name)?.[1]
  return made !== undefined && Math.floor(now / 1000) - Number(made) > MAX_AGE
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

/** Removes the folders of runs made more than MAX_AGE ago: runs killed before they could remove their own. */
export function clearOld(parent = parentFolder(), now = Date.now()) {
  let names
  try {
    names = readdirSync(parent)
  } catch {
    return
  }
  for (const name of names) if (old(name, now)) removeFolder(join(parent, name))
}

/** Clears old runs' folders, then makes this run's, `kind` naming what runs (vitest, e2e). */
export function makeRunFolder(kind, parent = parentFolder()) {
  let cleared = false
  for (let tries = 1; ; tries++) {
    try {
      ownParent(parent)
      // Once checked, so nothing is cleared through a link or in someone else's folder.
      if (!cleared) clearOld(parent)
      cleared = true
      return mkdtempSync(join(parent, `${kind}-${Math.floor(Date.now() / 1000)}-`))
    } catch (error) {
      // The parent removed by a run that ended just now, as the last in it (removeRunFolder): made again. A few times
      // only, as a temp folder that is a link to nothing answers ENOENT every time.
      if (error.code !== 'ENOENT' || tries === 10) throw error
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

/**
 * Removes `dir` (removeRunFolder) as this process exits, and on SIGINT or SIGTERM: then, unless something else here
 * answers the signal (vitest does, and e2e.mjs while the app runs, each exiting itself), exits as the signal would,
 * 128 + its number. Put first, so it sees the others: one added with once() (vitest's, before globalSetup) is gone by
 * the time a listener after it runs.
 */
export function removeAtExit(dir) {
  process.on('exit', () => removeRunFolder(dir))
  for (const [signal, number] of [['SIGINT', 2], ['SIGTERM', 15]]) {
    const on = () => {
      removeRunFolder(dir)
      if (process.listenerCount(signal) === 1) process.exit(128 + number)
    }
    process.prependListener(signal, on)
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
    removeAtExit(e2e)
  }
  return e2e
}

// vitest's globalSetup (vite.config.ts): one folder for the run, which every test's tmpdir() and every process a test
// starts use, made before the workers start, and removed after the last test, or as vitest exits or is stopped.
let run = null

export function setup() {
  run = makeRunFolder('vitest')
  useAsTemp(run)
  removeAtExit(run)
}

export function teardown() {
  if (run) removeRunFolder(run)
}
