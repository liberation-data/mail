// Whether Mail's scroll bars float over the content (#205), asked of a stand-in for gsettings in a folder of its own,
// the only one on PATH: never of this computer's desktop.
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { overlayScrollbars, switchOn } from './overlay-scrollbars.cjs'

describe.skipIf(process.platform === 'win32')('scroll bars over the content', { timeout: 60_000 }, () => {
  let dir
  beforeEach(() => (dir = mkdtempSync(join(tmpdir(), 'mail-overlay-'))))
  afterEach(() => rmSync(dir, { recursive: true, force: true }))

  const tool = then => writeFileSync(join(dir, 'gsettings'), `#!/bin/sh\necho "$@" > '${dir}/asked'\n${then}\n`, { mode: 0o755 })
  const asked = () => readFileSync(join(dir, 'asked'), 'utf8').trim()
  /** The limit is far past the app's own, so a busy machine's slow start isn't taken for no answer. */
  const ask = (platform = 'linux', limit = 10_000) => overlayScrollbars({ platform, env: { PATH: dir }, limit })

  it('on Linux by default, and while GNOME asks for them', () => {
    tool('echo true')
    expect(ask()).toBe(true)
    expect(asked()).toBe('get org.gnome.desktop.interface overlay-scrolling')
  })

  it('not when GNOME says its scroll bars always show', () => {
    tool('echo false')
    expect(ask()).toBe(false)
  })

  it('on when there is no gsettings, no such key, or no answer in time', () => {
    expect(ask()).toBe(true)
    tool('echo "No such key" >&2; exit 1')
    expect(ask()).toBe(true)
    // One process, as gsettings is, so the limit's kill ends the answer.
    // By its path: PATH holds only the stand-in.
    tool('exec /bin/sleep 30')
    const from = Date.now()
    expect(ask('linux', 200)).toBe(true)
    // At least the limit, so the answer came from the timeout, not from a sleep that failed to start.
    expect(Date.now() - from).toBeGreaterThanOrEqual(190)
    expect(Date.now() - from).toBeLessThan(20_000)
  })

  it('never on a Mac or Windows, which have their own', () => {
    tool('echo true')
    expect(ask('darwin')).toBe(false)
    expect(ask('win32')).toBe(false)
  })

  it('added to the features Mail was started with, not in their place', () => {
    const commandLine = given => {
      const switches = { 'enable-features': given }
      return { switches, getSwitchValue: n => switches[n] ?? '', appendSwitch: (n, v) => (switches[n] = v) }
    }
    tool('echo true')
    const bare = commandLine(undefined)
    switchOn(bare, { platform: 'linux', env: { PATH: dir }, limit: 10_000 })
    expect(bare.switches['enable-features']).toBe('OverlayScrollbar:mode/overlay')
    const started = commandLine('WaylandWindowDecorations')
    switchOn(started, { platform: 'linux', env: { PATH: dir }, limit: 10_000 })
    expect(started.switches['enable-features']).toBe('WaylandWindowDecorations,OverlayScrollbar:mode/overlay')
    tool('echo false')
    const kept = commandLine('WaylandWindowDecorations')
    switchOn(kept, { platform: 'linux', env: { PATH: dir }, limit: 10_000 })
    expect(kept.switches['enable-features']).toBe('WaylandWindowDecorations')
  })
})
