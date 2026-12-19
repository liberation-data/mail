// Whether the system's Do Not Disturb is on, asked of stand-ins for gsettings and busctl in a folder of their own, the
// only one on PATH: never of this computer's desktop.
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { LIMIT_MS, doNotDisturb } from './do-not-disturb.cjs'

describe.skipIf(process.platform === 'win32')('the system’s Do Not Disturb', { timeout: 60_000 }, () => {
  let dir
  beforeEach(() => (dir = mkdtempSync(join(tmpdir(), 'mail-dnd-'))))
  afterEach(() => rmSync(dir, { recursive: true, force: true }))

  /** A stand-in that keeps what it was asked, then does `then`. */
  const tool = (name, then) => writeFileSync(join(dir, name), `#!/bin/sh\necho "$@" > '${dir}/asked'\n${then}\n`, { mode: 0o755 })
  const asked = () => readFileSync(join(dir, 'asked'), 'utf8').trim()
  /** The limit is far past the app's own, so a busy machine's slow start isn't taken for no answer. */
  const ask = (desktop, platform = 'linux', limit = 10_000) => doNotDisturb({ platform, env: { PATH: dir, XDG_CURRENT_DESKTOP: desktop }, limit })

  it('GNOME: on when it shows no banners, also as Ubuntu names it', async () => {
    tool('gsettings', 'echo false')
    expect(await ask('GNOME')).toBe(true)
    expect(asked()).toBe('get org.gnome.desktop.notifications show-banners')
    expect(await ask('ubuntu:GNOME')).toBe(true)
    tool('gsettings', 'echo true')
    expect(await ask('GNOME')).toBe(false)
  })

  it('KDE: on when its notifications are inhibited', async () => {
    tool('busctl', 'echo "b true"')
    expect(await ask('KDE')).toBe(true)
    expect(asked()).toBe('--user --auto-start=no get-property org.freedesktop.Notifications /org/freedesktop/Notifications org.freedesktop.Notifications Inhibited')
    tool('busctl', 'echo "b false"')
    expect(await ask('KDE')).toBe(false)
  })

  it('not known is off: no tool, one that fails, or an answer of another kind', async () => {
    expect(await ask('GNOME')).toBe(false)
    expect(await ask('KDE')).toBe(false)
    tool('gsettings', 'echo false; exit 1')
    expect(await ask('GNOME')).toBe(false)
    tool('gsettings', 'echo "No such schema"')
    expect(await ask('GNOME')).toBe(false)
  })

  it('one too slow is stopped, and off', async () => {
    tool('gsettings', 'exec /bin/sleep 5')
    const from = Date.now()
    expect(await ask('GNOME', 'linux', LIMIT_MS)).toBe(false)
    expect(Date.now() - from).toBeGreaterThanOrEqual(LIMIT_MS - 20)
    expect(Date.now() - from).toBeLessThan(4000)
  })

  it('another desktop, none named, a Mac or Windows: off, with nothing run', async () => {
    tool('gsettings', 'echo false')
    tool('busctl', 'echo "b true"')
    for (const desktop of ['X-Cinnamon', 'XFCE', '', undefined]) expect(await ask(desktop)).toBe(false)
    expect(await ask('GNOME', 'darwin')).toBe(false)
    expect(await ask('GNOME', 'win32')).toBe(false)
    expect(asked).toThrow()
  })
})
