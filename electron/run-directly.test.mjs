import { execFileSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { runDirectly } from './run-directly.mjs'

/* #717: a script reached through a link once compared paths as typed with its own, links followed, and did nothing. */

const helper = pathToFileURL(join(import.meta.dirname, 'run-directly.mjs')).href
const node = (...args) => execFileSync(process.execPath, args, { encoding: 'utf8', stdio: 'pipe' })
const run = (...args) => {
  try {
    return { code: 0, out: node(...args) }
  } catch (failed) {
    return { code: failed.status, out: `${failed.stdout}${failed.stderr}` }
  }
}

describe.skipIf(process.platform === 'win32')('whether a script was run directly', () => {
  let dir, script
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'mail-run-directly-'))
    mkdirSync(join(dir, 'real'))
    script = join(dir, 'real', 'script.mjs')
    writeFileSync(script, `import { runDirectly } from '${helper}'\nconsole.log(runDirectly(import.meta), runDirectly({ url: import.meta.url }))\n`)
  })
  afterEach(() => rmSync(dir, { recursive: true, force: true }))

  it('is true run directly, by import.meta.filename and by import.meta.url', () => {
    expect(node(script)).toBe('true true\n')
  })

  it('is true through a link to the script', () => {
    symlinkSync(script, join(dir, 'linked.mjs'))
    expect(node(join(dir, 'linked.mjs'))).toBe('true true\n')
    // Here node keeps the link's path as the module's own.
    expect(node('--preserve-symlinks-main', join(dir, 'linked.mjs'))).toBe('true true\n')
  })

  it('is true through a link to its folder', () => {
    symlinkSync(join(dir, 'real'), join(dir, 'linked'))
    expect(node(join(dir, 'linked', 'script.mjs'))).toBe('true true\n')
  })

  it('is false imported by another script', () => {
    writeFileSync(join(dir, 'other.mjs'), `import ${JSON.stringify(pathToFileURL(script).href)}\n`)
    expect(node(join(dir, 'other.mjs'))).toBe('false false\n')
  })

  it('is false when node was started with no script, or one that is not there', () => {
    expect(runDirectly(import.meta, [process.execPath])).toBe(false)
    expect(runDirectly(import.meta, [process.execPath, join(dir, 'gone.mjs')])).toBe(false)
    expect(runDirectly({ url: pathToFileURL(join(dir, 'gone.mjs')).href }, [process.execPath, join(dir, 'gone.mjs')])).toBe(false)
    expect(node('-e', `import(${JSON.stringify(helper)}).then(m => console.log(m.runDirectly({ url: ${JSON.stringify(pathToFileURL(script).href)} })))`)).toBe('false\n')
  })

  it('lets a release check run through a linked checkout do its work', () => {
    symlinkSync(import.meta.dirname, join(dir, 'electron'))
    const check = join(dir, 'electron', 'check-update-files.mjs')
    const { code, out } = run(check, join(dir, 'real'), '0.2.0')
    expect(code).toBe(1)
    expect(out).toContain(`::error::no latest-mac.yml or latest.yml in ${join(dir, 'real')}, so nothing was checked`)
  })
})
