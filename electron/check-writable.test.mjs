import { execFileSync } from 'node:child_process'
import { chmodSync, mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, onTestFinished } from 'vitest'
import { readOnly } from './check-writable.mjs'

/* #715: a file its owner can't write, in a Mac app, fails Squirrel.Mac's update. */

const script = join(import.meta.dirname, 'check-writable.mjs')
const run = (...args) => {
  try {
    return { code: 0, out: execFileSync(process.execPath, [script, ...args], { encoding: 'utf8', stdio: 'pipe' }) }
  } catch (failed) {
    return { code: failed.status, out: `${failed.stdout}${failed.stderr}` }
  }
}

describe.skipIf(process.platform === 'win32')('the check that every file can be written', () => {
  let dir
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'mail-writable-'))
    mkdirSync(join(dir, 'jre', 'legal', 'java.xml'), { recursive: true })
    writeFileSync(join(dir, 'jre', 'release'), 'x')
    writeFileSync(join(dir, 'jre', 'legal', 'java.xml', 'bcel.md'), 'x')
  })
  afterEach(() => {
    chmodSync(join(dir, 'jre'), 0o755)
    chmodSync(join(dir, 'jre', 'legal', 'java.xml', 'bcel.md'), 0o644)
    chmodSync(join(dir, 'jre', 'legal'), 0o755)
    rmSync(dir, { recursive: true, force: true })
  })

  it('passes a folder whose files can all be written, links not followed', () => {
    const outside = mkdtempSync(join(tmpdir(), 'mail-outside-'))
    onTestFinished(() => rmSync(outside, { recursive: true, force: true }))
    writeFileSync(join(outside, 'read-only'), 'x', { mode: 0o444 })
    symlinkSync(join(outside, 'read-only'), join(dir, 'jre', 'elsewhere'))
    expect(readOnly(dir)).toEqual([])
    expect(run(dir)).toEqual({ code: 0, out: `Every one of the 5 files and folders in ${dir} can be written by its owner.\n` })
  })

  it('fails a folder that is missing, empty or not a folder: a wrong path checks nothing', () => {
    const empty = join(dir, 'empty')
    mkdirSync(empty)
    for (const [folder, why] of [[join(dir, 'release', 'win-unpacked'), "isn't there"], [empty, 'is empty'], [join(dir, 'jre', 'release'), "isn't a folder"]]) {
      const { code, out } = run(dir, folder)
      expect(code).toBe(1)
      expect(out).toContain(`::error::${folder} ${why}`)
    }
  })

  it('names each file and folder that can’t be written, and fails', () => {
    chmodSync(join(dir, 'jre', 'legal', 'java.xml', 'bcel.md'), 0o444)
    expect(readOnly(dir)).toEqual([join('jre', 'legal', 'java.xml', 'bcel.md')])
    const { code, out } = run(dir)
    expect(code).toBe(1)
    expect(out).toContain("can't write this, so a Mac update would fail")
    expect(out).toContain(join('jre', 'legal', 'java.xml', 'bcel.md'))
    chmodSync(join(dir, 'jre', 'legal'), 0o555)
    expect(readOnly(dir)).toEqual([join('jre', 'legal'), join('jre', 'legal', 'java.xml', 'bcel.md')])
  })

  it('checks the folder itself, given as it is or by a link', () => {
    const app = join(dir, 'jre')
    const link = join(dir, 'app')
    symlinkSync(app, link)
    chmodSync(app, 0o555)
    expect(readOnly(app)).toEqual(['.'])
    expect(readOnly(link)).toEqual(['.'])
    expect(run(app).code).toBe(1)
  })

  it('on Windows, passes a folder with the read-only attribute, and not a file with it', () => {
    chmodSync(join(dir, 'jre', 'legal'), 0o555)
    chmodSync(join(dir, 'jre', 'legal', 'java.xml', 'bcel.md'), 0o444)
    expect(readOnly(dir, 'win32')).toEqual([join('jre', 'legal', 'java.xml', 'bcel.md')])
    expect(readOnly(join(dir, 'jre', 'legal'), 'win32')).toEqual([join('java.xml', 'bcel.md')])
  })

  it('still checks when run through a link to it', () => {
    chmodSync(join(dir, 'jre', 'legal', 'java.xml', 'bcel.md'), 0o444)
    const linked = join(dir, 'linked.mjs')
    symlinkSync(script, linked)
    expect(() => execFileSync(process.execPath, [linked, dir], { stdio: 'pipe' })).toThrow()
  })

  it('fails with no folder to check', () => {
    expect(run().code).toBe(2)
  })
})
