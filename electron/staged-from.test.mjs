import { execFileSync } from 'node:child_process'
import { cpSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, utimesSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeEach, expect, it } from 'vitest'
import { stagedFrom } from './staged-from.mjs'

const LIB = 'service/build/install/mail-service/lib'
const FILES = {
  'electron/build-service.sh': 'script',
  'electron/MailParentWatch.java': 'watch',
  'electron/RuntimeCharsets.java': 'charsets',
  'jdk/release': 'JAVA_VERSION="25"',
  'package.json': JSON.stringify({ version: '1.0.0', mailService: { jre: { modules: ['java.base'] } } }),
  'service/build/install/mail-service/bin/mail-service': 'CLASSPATH=a.jar:b.jar',
  [`${LIB}/a.jar`]: 'a',
  [`${LIB}/b.jar`]: 'b',
}
let here
const put = (name, text) => {
  mkdirSync(dirname(join(here, name)), { recursive: true })
  writeFileSync(join(here, name), text)
}
const from = () => stagedFrom(here, join(here, 'jdk'))
beforeEach(() => {
  here = mkdtempSync(join(tmpdir(), 'mail-staged-'))
  for (const [name, text] of Object.entries(FILES)) put(name, text)
})
afterEach(() => rmSync(here, { recursive: true, force: true }))

it('is the same for the same files, whatever their dates, and for another version of the app alone', () => {
  const was = from()
  for (const name of Object.keys(FILES)) utimesSync(join(here, name), 1, 1)
  put('package.json', FILES['package.json'].replace('1.0.0', '1.0.1'))
  expect(from()).toBe(was)
})

it('is printed as a command, through a link to its folder too', () => {
  // A junction: Windows makes one with no rights of its own.
  symlinkSync(dirname(fileURLToPath(import.meta.url)), join(here, 'link'), 'junction')
  const printed = script => execFileSync(process.execPath, [script, here, join(here, 'jdk')], { encoding: 'utf8' }).trim()
  expect(printed(fileURLToPath(new URL('./staged-from.mjs', import.meta.url)))).toBe(from())
  expect(printed(join(here, 'link', 'staged-from.mjs'))).toBe(from())
})

it('is another when any of them changes, or a jar comes, goes or takes another’s name', () => {
  const seen = [from()]
  for (const name of Object.keys(FILES)) {
    put(name, name === 'package.json' ? FILES[name].replace('java.base', 'java.sql') : `${FILES[name]} changed`)
    seen.push(from())
    put(name, FILES[name])
  }
  put(`${LIB}/c.jar`, 'c')
  seen.push(from())
  rmSync(join(here, LIB, 'c.jar'))
  rmSync(join(here, LIB, 'b.jar'))
  seen.push(from())
  cpSync(join(here, LIB, 'a.jar'), join(here, LIB, 'b.jar'))
  put(`${LIB}/a.jar`, 'b')
  seen.push(from())
  expect(new Set(seen).size).toBe(seen.length)
})
