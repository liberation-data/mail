#!/usr/bin/env node
// That every file and folder in a packaged app (or the staged service) can be written by its owner (#715). Squirrel.Mac
// takes the quarantine attribute off every file of a downloaded update, and one it can't write (jlink's legal/ files are
// read-only) fails it with EACCES: the update is given up and the old version opens again. release.yml runs this on the
// staged service before anything signs it, and on each leg's packaged app before its files are uploaded.
//   node electron/check-writable.mjs <folder>...
import { existsSync, lstatSync, readdirSync, statSync } from 'node:fs'
import { join, relative } from 'node:path'
import { runDirectly } from './run-directly.mjs'

/**
 * The paths in `folder`, relative to it ('.' the folder itself), that its owner can't write, and how many it looked at
 * inside it. Links aren't followed, but for `folder` being one. On Windows a folder's read-only attribute, which Explorer
 * sets on one it shows in its own way, stops nobody writing in it: only files count there.
 */
export function writable(folder, platform = process.platform) {
  const found = []
  const locked = stat => (stat.mode & 0o200) === 0 && !(platform === 'win32' && stat.isDirectory())
  if (locked(statSync(folder))) found.push('.')
  let checked = 0
  const walk = dir => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const at = join(dir, entry.name)
      if (entry.isSymbolicLink()) continue
      checked++
      if (locked(lstatSync(at))) found.push(relative(folder, at))
      if (entry.isDirectory()) walk(at)
    }
  }
  walk(folder)
  return { checked, readOnly: found.sort() }
}

/** The paths writable() finds; none when all can be written. */
export const readOnly = (folder, platform) => writable(folder, platform).readOnly

// Through a link to the checkout too (run-directly.mjs): a check that quietly did nothing would pass the build.
if (runDirectly(import.meta)) {
  const folders = process.argv.slice(2)
  if (!folders.length) {
    console.error('Usage: node electron/check-writable.mjs <folder>...')
    process.exit(2)
  }
  let bad = 0
  for (const folder of folders) {
    // A wrong path (a leg's output folder misnamed) or an empty one would otherwise pass, having checked nothing.
    const why = !existsSync(folder) ? "isn't there" : !statSync(folder).isDirectory() ? "isn't a folder" : null
    const { checked, readOnly: found } = why ? { checked: 0, readOnly: [] } : writable(folder)
    if (why || !checked) {
      console.error(`::error::${folder} ${why ?? 'is empty'}, so nothing was checked`)
      bad++
      continue
    }
    bad += found.length
    const these = found.length === 1 ? 'this' : `these ${found.length}`
    if (found.length) console.error(`::error::In ${folder}, its owner can't write ${these}, so a Mac update would fail (chmod -R u+w where they are made):`)
    for (const path of found) console.error(`  ${path}`)
    if (!found.length) console.log(`Every one of the ${checked} files and folders in ${folder} can be written by its owner.`)
  }
  process.exit(bad ? 1 : 0)
}
