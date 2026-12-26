import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { spawnSync } from 'node:child_process'
import { tmpdir } from 'node:os'
import { delimiter, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'

const RUN = fileURLToPath(new URL('./build/linux/AppRun', import.meta.url))

// The AppImage's launcher (#639) over a made-up Mail, on a system whose `unshare` is refused and whose zenity only takes notes.
describe.skipIf(process.platform !== 'linux')('the AppImage’s launcher', () => {
  let dir
  const script = (name, body) => writeFileSync(join(dir, name), `#!/bin/sh\n${body}\n`, { mode: 0o755 })
  beforeEach(() => {
    dir = mkdtempSync(join(tmpdir(), 'mail apprun-'))
    script('unshare', 'exit 1')
    script('zenity', `printf '%s\\n' "$@" > "${dir}/shown"`)
  })
  afterEach(() => rmSync(dir, { recursive: true, force: true }))
  const run = (mail, args = [], env = {}) => {
    script('liberation-mail', mail)
    return spawnSync(RUN, args, { encoding: 'utf8', env: { ...process.env, APPDIR: dir, PATH: `${dir}${delimiter}${process.env.PATH}`, ...env } })
  }
  const shown = () => {
    try {
      return readFileSync(join(dir, 'shown'), 'utf8')
    } catch {
      return null
    }
  }

  it('hands Mail what it was given, but never word to go without its sandbox', () => {
    const got = run('printf "<%s>" "$@"; echo "[$ELECTRON_DISABLE_SANDBOX]"', ['--no-sandbox', 'mailto:ada@example.org?subject=a b', '', '-no-sandbox', '--no-sandbox=1', '--hidden'], { ELECTRON_DISABLE_SANDBOX: '1' })
    expect(got.stdout).toBe('<mailto:ada@example.org?subject=a b><><--hidden>[]\n')
    expect(got.status).toBe(0)
  })

  it('has Mail find what the AppImage carries, before the system’s own', () => {
    const got = run('echo "$LD_LIBRARY_PATH"; echo "$XDG_DATA_DIRS"', [], { LD_LIBRARY_PATH: '/its/own', XDG_DATA_DIRS: '/some/share' })
    expect(got.stdout).toBe(`${dir}/usr/lib:/its/own\n${dir}/usr/share:/some/share\n`)
  })

  it('says why, and what to install, when Chromium stopped Mail for want of its sandbox', () => {
    const got = run('kill -TRAP $$')
    expect(got.status).toBe(1)
    expect(got.stderr).toContain('Mail can\'t start from its AppImage here.')
    expect(shown()).toMatch(/^--error\n--title=Liberation Mail\n--text=Mail can't start from its AppImage here\.\n/)
    expect(shown()).toContain('Install the .deb or the .rpm instead:\nhttps://github.com/liberation-data/mail/releases/latest')
  })

  it('says nothing of it when Mail quits, or fails in another way', () => {
    for (const status of [0, 1, 139, 143]) {
      expect(run(`exit ${status}`).status).toBe(status)
      expect(shown()).toBeNull()
    }
  })
})
