#!/usr/bin/env node
// The list a Mac or Windows copy of Mail updates from (latest-mac.yml, latest.yml) against the files beside it, as they
// are released (release.yml): its version, and each file it names with its size, SHA-512 and blockmap. A Mac's names the
// zip alone: the dmg is signed after the list is made.
//   node electron/check-update-files.mjs <folder> <version>
import { createHash } from 'node:crypto'
import { existsSync, readFileSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { load } from 'js-yaml'
import { runDirectly } from './run-directly.mjs'

/** What is wrong with the lists in a folder; nothing when all is well. */
export function problems(folder, version) {
  const lists = { 'latest-mac.yml': /\.zip$/, 'latest.yml': /\.exe$/ }
  if (!version) return ['no version was given to check the lists against']
  // A wrong path (the leg's output folder misnamed) would otherwise check nothing (#717).
  if (!existsSync(folder)) return [`${folder} isn't there, so nothing was checked`]
  if (!statSync(folder).isDirectory()) return [`${folder} isn't a folder, so nothing was checked`]
  const there = Object.keys(lists).filter(name => existsSync(join(folder, name)))
  if (!there.length) return [`no ${Object.keys(lists).join(' or ')} in ${folder}, so nothing was checked`]
  return there.flatMap(name => {
    const list = load(readFileSync(join(folder, name), 'utf8'))
    const said = why => `${name}: ${why}`
    const files = Array.isArray(list?.files) ? list.files : []
    return [
      ...(list?.version === version ? [] : [said(`is for ${list?.version}, not ${version}`)]),
      ...(files.length === 1 ? [] : [said(`names ${files.length} files, not one`)]),
      ...files.flatMap(({ url, sha512, size }) => {
        if (!/^liberation-mail-[\w.-]+$/.test(url) || !lists[name].test(url)) return [said(`names ${url}`)]
        if (!existsSync(join(folder, url))) return [said(`${url} isn't there`)]
        const bytes = readFileSync(join(folder, url))
        return [
          ...(bytes.length === size ? [] : [said(`${url} is ${bytes.length} bytes, not ${size}`)]),
          ...(createHash('sha512').update(bytes).digest('base64') === sha512 ? [] : [said(`${url} has another SHA-512`)]),
          ...(existsSync(join(folder, `${url}.blockmap`)) ? [] : [said(`${url} has no blockmap`)]),
        ]
      }),
    ]
  })
}

if (runDirectly(import.meta)) {
  const [folder, version] = process.argv.slice(2)
  // No version (an unset $VERSION) would pass a list that names none.
  if (!folder || !version) {
    console.error('Usage: node electron/check-update-files.mjs <folder> <version>')
    process.exit(2)
  }
  const wrong = problems(folder, version)
  for (const why of wrong) console.error(`::error::${why}`)
  if (wrong.length) process.exit(1)
  console.log(`The update list in ${folder} is for ${version}, and its file is as it is released`)
}
