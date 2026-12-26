import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { spawn, spawnSync } from 'node:child_process'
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
  const env = () => ({ ...process.env, APPDIR: dir, PATH: `${dir}${delimiter}${process.env.PATH}` })
  const run = (mail, args = [], more = {}) => {
    script('liberation-mail', mail)
    return spawnSync(RUN, args, { encoding: 'utf8', env: { ...env(), ...more } })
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

  it('leaves those out however Chromium would read them, and nothing that only looks like them', () => {
    const left = ['-no-sandbox=1', ' --no-sandbox', '--no-sandbox ', '\t-no-sandbox\n', '--disable-seccomp-filter-sandbox', '-disable-seccomp-filter-sandbox=1']
    const kept = ['--no-sandbox-x', 'no-sandbox', 'mailto:a@example.org?body= --no-sandbox', ' a  b ', '*']
    expect(run('printf "<%s>" "$@"', [...left, ...kept, ...left]).stdout).toBe(kept.map(a => `<${a}>`).join(''))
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

  it('says nothing of it when the sandbox was to be had, or Mail had long been running', () => {
    // A system that allows user namespaces, whatever this one does.
    script('cat', 'case $1 in */apparmor_restrict_unprivileged_userns) echo 0 ;; *) echo 1 ;; esac')
    script('unshare', 'exit 0')
    expect(run('kill -TRAP $$').status).toBe(133)
    expect(shown()).toBeNull()
    script('unshare', 'exit 1')
    script('date', `echo >> "${dir}/asked"; echo $(($(wc -l < "${dir}/asked") * 20))`)
    expect(run('kill -TRAP $$').status).toBe(133)
    expect(shown()).toBeNull()
  })

  it.each(['SIGTERM', 'SIGHUP'])('passes on being asked to end (%s), and waits for Mail to have quit', async signal => {
    script('liberation-mail', `trap 'sleep 0.3; echo saved; exit 0' TERM\n: > "${dir}/up"\nwhile :; do sleep 0.1; done`)
    const launcher = spawn(RUN, [], { env: env(), stdio: ['ignore', 'pipe', 'inherit'] })
    let out = ''
    launcher.stdout.on('data', data => { out += data })
    const closed = new Promise(resolve => launcher.on('close', resolve))
    const exited = new Promise(resolve => launcher.on('exit', resolve))
    await expect.poll(() => existsSync(join(dir, 'up')), { timeout: 4000 }).toBe(true)
    launcher.kill(signal)
    const status = await exited
    await closed
    expect(status).toBe(0)
    expect(out).toBe('saved\n')
    expect(shown()).toBeNull()
  })

  it('waits for Mail after a Ctrl+C, which Mail hears itself', async () => {
    script('liberation-mail', `: > "${dir}/up"\nwhile [ ! -e "${dir}/go" ]; do sleep 0.1; done\nexit 7`)
    const launcher = spawn(RUN, [], { env: env(), stdio: 'ignore' })
    const exited = new Promise(resolve => launcher.on('exit', (status, signal) => resolve(status ?? signal)))
    await expect.poll(() => existsSync(join(dir, 'up')), { timeout: 4000 }).toBe(true)
    launcher.kill('SIGINT')
    setTimeout(() => writeFileSync(join(dir, 'go'), ''), 300)
    expect(await exited).toBe(7)
  })
})
