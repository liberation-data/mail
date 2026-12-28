#!/usr/bin/env node
// That every file and folder in a packaged app (or the staged service) can be written by its owner (#715). Squirrel.Mac
// takes the quarantine attribute off every file of a downloaded update, and one it can't write (jlink's legal/ files are
// read-only) fails it with EACCES: the update is given up and the old version opens again. release.yml runs this on the
// staged service before anything signs it, and on each leg's packaged app before its files are uploaded.
//   node electron/check-writable.mjs <folder>...
import { lstatSync, readdirSync, realpathSync } from 'node:fs'
import { join, relative } from 'node:path'

/** The paths under `folder`, relative to it, that its owner can't write; none when all can be. Links aren't followed. */
export function readOnly(folder) {
  const found = []
  const walk = dir => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const at = join(dir, entry.name)
      if (entry.isSymbolicLink()) continue
      if ((lstatSync(at).mode & 0o200) === 0) found.push(relative(folder, at))
      if (entry.isDirectory()) walk(at)
    }
  }
  walk(folder)
  return found.sort()
}

// Through a link to the checkout too (as staged-from.mjs): a check that quietly did nothing would pass the build.
if (process.argv[1] && import.meta.filename === realpathSync(process.argv[1])) {
  const folders = process.argv.slice(2)
  if (!folders.length) {
    console.error('Usage: node electron/check-writable.mjs <folder>...')
    process.exit(2)
  }
  let bad = 0
  for (const folder of folders) {
    const found = readOnly(folder)
    bad += found.length
    const these = found.length === 1 ? 'this file' : `these ${found.length} files`
    if (found.length) console.error(`::error::In ${folder}, its owner can't write ${these}, so a Mac update would fail (chmod -R u+w where they are made):`)
    for (const path of found) console.error(`  ${path}`)
    if (!found.length) console.log(`Every file in ${folder} can be written by its owner.`)
  }
  process.exit(bad ? 1 : 0)
}
