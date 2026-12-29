// Fetches the spellcheck dictionaries the desktop app ships (electron/dictionaries, electron/spellcheck.cjs) from
// Chromium's hunspell_dictionaries at one pinned commit, with each one's README (its copyright and licence) and the
// licence texts they name, and writes SHA256SUMS. Run by hand, only to add a language or follow Electron to new file
// versions (the names Electron's Chromium asks for: electron/spellcheck.test.mjs fails when they differ):
//   node scripts/dictionaries.mjs
// The app never fetches a dictionary: this script is the only thing that does, and its files are committed.
import { createHash } from 'node:crypto'
import { mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { runDirectly } from '../electron/run-directly.mjs'

export const REPO = 'https://chromium.googlesource.com/chromium/deps/hunspell_dictionaries'
// "Add Googlebook to English dictionaries" (2026-07-22): the en-*-10-2 and *-3-0 files Electron 45's Chromium asks for.
export const COMMIT = 'cee14e319bb7603a1157bb4d1e216be64ee82b77'
const OUT = join(import.meta.dirname, '..', 'electron', 'dictionaries')

// Only dictionaries under permissive or file-level copyleft licences (BSD-like, MPL, LGPL), which an Apache-2.0 app
// may ship as they are; none that is GPL only (es-ES, it-IT, pt-BR, pt-PT, da-DK). Chromium's own added words
// (.dic_delta) are under GPL 2.0/LGPL 2.1/MPL 1.1, taken here as LGPL or MPL (COPYING).
export const DICTIONARIES = [
  { file: 'en-US-10-2.bdic', readme: 'README_en_US.txt' },
  { file: 'en-GB-10-2.bdic', readme: 'README_en_GB.txt' },
  { file: 'en-AU-10-2.bdic', readme: 'README_en_AU.txt' },
  { file: 'en-CA-10-2.bdic', readme: 'README_en_CA.txt' },
  { file: 'de-DE-3-0.bdic', readme: 'README_de_DE_neu.txt' },
  { file: 'fr-FR-3-0.bdic', readme: 'README_fr_FR.txt' },
  { file: 'nl-NL-3-0.bdic', readme: 'README_nl_NL.txt' },
  { file: 'sv-SE-3-0.bdic', readme: 'README_sv_SE.txt' },
  { file: 'pl-PL-3-0.bdic', readme: 'README_pl_PL.txt' },
  { file: 'ru-RU-3-0.bdic', readme: 'README_ru_RU.txt' },
]
const LICENCES = ['README.chromium', 'COPYING', 'COPYING.LGPL', 'COPYING.LESSER', 'COPYING.MPL']
// fr-FR is MPL 2.0, whose text Chromium's repo doesn't carry.
const MPL2 = { name: 'MPL-2.0.txt', url: 'https://www.mozilla.org/media/MPL/2.0/index.txt' }

// Shipped beside the files: where their source is, as the LGPL and MPL ask of anyone who passes the .bdic form on.
const SOURCE = `These .bdic files are Chromium's, unmodified, built by Chromium from the Hunspell .dic, .aff and .dic_delta
files beside them in its hunspell_dictionaries repository, at this commit:

  ${REPO}/+/${COMMIT}

Each one's README_*.txt holds its copyright notice and licence; the licence texts are in this folder.
`

async function get(url) {
  const res = await fetch(url)
  if (!res.ok) throw new Error(`${url}: HTTP ${res.status}`)
  return Buffer.from(await res.arrayBuffer())
}
// Gitiles gives a file's bytes base64'd with ?format=TEXT.
const fromRepo = async name => Buffer.from((await get(`${REPO}/+/${COMMIT}/${name}?format=TEXT`)).toString('ascii'), 'base64')

if (runDirectly(import.meta)) {
  rmSync(OUT, { recursive: true, force: true })
  mkdirSync(OUT, { recursive: true })
  const names = [...DICTIONARIES.flatMap(d => [d.file, d.readme]), ...LICENCES]
  for (const name of names) writeFileSync(join(OUT, name), await fromRepo(name))
  writeFileSync(join(OUT, MPL2.name), await get(MPL2.url))
  writeFileSync(join(OUT, 'SOURCE'), SOURCE)
  const sums = readdirSync(OUT).sort().map(name => `${createHash('sha256').update(readFileSync(join(OUT, name))).digest('hex')}  ${name}`)
  writeFileSync(join(OUT, 'SHA256SUMS'), sums.join('\n') + '\n')
  console.log(`${names.length + 1} files from ${REPO} at ${COMMIT} in ${OUT}`)
}
