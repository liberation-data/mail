import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, relative } from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import updating from './updates.cjs'
const { DAY_MS, FILES, FIRST_MS, HOUR_MS, INSTALLER_MS, LATEST, MARKER, createChoices, createUpdates, howToGet, installedAs, installedByPackage, newer, parseVersion, readRelease, repositorySetUp } = updating

const ALL = Object.values(FILES).flatMap(of => Object.values(of))
const release = (version, more = {}) => ({ tag_name: `v${version}`, draft: false, prerelease: false, assets: ALL.map(name => ({ name })), ...more })
const hostile = ['0.2.0; rm -rf ~', '0.2.0 && x', '$(x)', '`x`', '0.2.0\n', '\n0.2.0', '0.2.0\nsudo x', '0.2', '0.2.0.1', '0.2.0-beta', '0.2.0+1', '../../0.2.0', '0.2.0/..', 'https://example.org/0.2.0', '٠.٢.٠', '00.2.0', '1e3.0.0', '123456.0.0', '', 'v', 'vv0.2.0', null, undefined, 2, ['0.2.0'], { toString: () => '0.2.0' }]

/** The installed-by-package marker, as the .rpm (dnf) and the .deb (apt) carry it. */
const marker = (manager, prefix = '/opt/Liberation Mail', pkg = 'liberation-mail') => `manager=${manager}\npackage=${pkg}\nprefix=${prefix}\nsetup=https://packages.liberation-data.com\n`

describe('versions', () => {
  it('are three plain numbers, a v before them or not, and nothing else', () => {
    expect(parseVersion('v0.2.0')).toBe('0.2.0')
    expect(parseVersion('10.20.30')).toBe('10.20.30')
    for (const text of hostile) expect(parseVersion(text), String(text)).toBeNull()
  })

  it.each([['0.1.2', '0.1.1', true], ['0.1.10', '0.1.9', true], ['0.2.0', '0.1.99', true], ['1.0.0', '0.99.99', true], ['0.1.1', '0.1.1', false], ['0.1.1', '0.1.2', false], ['0.9.9', '1.0.0', false], ['nonsense', '0.1.0', false], ['0.2.0', 'nonsense', false]])('%s after %s: %s', (a, b, is) => {
    expect(newer(a, b)).toBe(is)
  })
})

describe('how Mail was installed', () => {
  const linux = ({ type, files = {}, there = [], ...more } = {}) =>
    installedAs({ platform: 'linux', arch: 'x64', env: {}, execPath: '/opt/Liberation Mail/liberation-mail', resourcesPath: '/opt/Liberation Mail/resources', read: f => ({ '/opt/Liberation Mail/resources/package-type': type, ...files })[f] ?? null, exists: f => there.includes(f), ...more })

  it('is what the package says, and what installs packages here', () => {
    expect(linux({ type: 'rpm', there: ['/usr/bin/dnf'] })).toEqual({ kind: 'rpm', arch: 'x64', tool: 'dnf', packaged: false })
    expect(linux({ type: 'deb\n', there: ['/usr/bin/apt'] })).toEqual({ kind: 'deb', arch: 'x64', tool: 'apt', packaged: false })
    expect(linux({ type: 'rpm', there: ['/usr/bin/zypper'] }).tool).toBe('zypper')
    expect(linux({ type: 'rpm' }).tool).toBeNull()
  })

  it('goes by the system’s own where there are two, and by neither where the system is an image', () => {
    const both = ['/usr/bin/dnf', '/usr/bin/zypper']
    expect(linux({ type: 'rpm', there: both, files: { '/etc/os-release': 'NAME="openSUSE"\nID_LIKE="opensuse suse"\n' } }).tool).toBe('zypper')
    expect(linux({ type: 'rpm', there: both, files: { '/etc/os-release': 'ID=fedora\n' } }).tool).toBe('dnf')
    expect(linux({ type: 'rpm', there: ['/usr/bin/dnf', '/run/ostree-booted'] }).tool).toBeNull()
  })

  it('is an AppImage only when Mail itself runs from one', () => {
    const env = { APPIMAGE: '/home/ada/Mail.AppImage', APPDIR: '/tmp/.mount_MailXyz' }
    expect(linux({ env, execPath: '/tmp/.mount_MailXyz/liberation-mail', type: 'rpm' }).kind).toBe('appimage')
    // Started from a terminal that is an AppImage.
    expect(linux({ env, type: 'rpm', there: ['/usr/bin/dnf'] }).kind).toBe('rpm')
  })

  it('is told by the system on a Mac and Windows, and unknown for an unpacked folder', () => {
    expect(installedAs({ platform: 'darwin', arch: 'arm64' }).kind).toBe('mac')
    expect(installedAs({ platform: 'win32', arch: 'x64' }).kind).toBe('win')
    expect(linux().kind).toBe('other')
  })
})

describe('installed by a package manager', () => {
  let dir, app
  beforeEach(() => {
    dir = realpathSync(mkdtempSync(join(tmpdir(), 'mail-marker-')))
    app = join(dir, 'opt', 'Liberation Mail')
    mkdirSync(app, { recursive: true })
  })
  afterEach(() => rmSync(dir, { recursive: true, force: true }))
  const mark = text => (writeFileSync(join(dir, 'installed-by-package'), text), join(dir, 'installed-by-package'))
  const asks = (file, execPath = join(app, 'liberation-mail'), platform = 'linux') => installedByPackage({ platform, execPath, file })

  it('is the marker’s manager when it names Mail and the folder Mail runs from', () => {
    expect(asks(mark(marker('dnf', app)))).toBe('dnf')
    expect(asks(mark(marker('apt', app)))).toBe('apt')
    // A folder inside the prefix is Mail's too.
    mkdirSync(join(app, 'resources'))
    expect(asks(mark(marker('dnf', app)), join(app, 'resources', 'liberation-mail'))).toBe('dnf')
  })

  it('compares real paths, both ways', () => {
    symlinkSync(app, join(dir, 'linked'))
    expect(asks(mark(marker('dnf', join(dir, 'linked'))))).toBe('dnf')
    expect(asks(mark(marker('apt', app)), join(dir, 'linked', 'liberation-mail'))).toBe('apt')
  })

  it('isn’t when the prefix is another folder: a build, an unpacked copy, a second copy', () => {
    const other = join(dir, 'home', 'Liberation Mail')
    mkdirSync(other, { recursive: true })
    expect(asks(mark(marker('dnf', app)), join(other, 'liberation-mail'))).toBeNull()
    // Only the folder itself and what is inside it: not one whose name starts the same.
    mkdirSync(`${app} 2`)
    expect(asks(mark(marker('dnf', app)), join(`${app} 2`, 'liberation-mail'))).toBeNull()
    // A prefix that isn't there.
    expect(asks(mark(marker('dnf', join(dir, 'gone'))))).toBeNull()
  })

  it('isn’t for a relative prefix, even one that leads from the folder Mail was started in to its own', () => {
    expect(asks(mark(marker('dnf', relative(process.cwd(), app))))).toBeNull()
  })

  it('reads CRLF lines, and a prefix with a space', () => {
    expect(asks(mark(marker('apt', app).replaceAll('\n', '\r\n')))).toBe('apt')
  })

  it('isn’t without the marker, with another package, manager or none, with no prefix, or off Linux', () => {
    expect(asks(join(dir, 'none'))).toBeNull()
    expect(asks(mark(marker('dnf', app, 'fornax-studio')))).toBeNull()
    expect(asks(mark(marker('zypper', app)))).toBeNull()
    expect(asks(mark(`package=liberation-mail\nprefix=${app}\n`))).toBeNull()
    expect(asks(mark('manager=dnf\npackage=liberation-mail\n'))).toBeNull()
    expect(asks(mark(`# manager=dnf\npackage=liberation-mail\nprefix=${app}\n`))).toBeNull()
    expect(asks(mark(marker('dnf', app)), join(app, 'liberation-mail'), 'darwin')).toBeNull()
  })

  it('reads the marker at its place in the package', () => {
    expect(MARKER).toBe('/usr/share/liberation-mail/installed-by-package')
    for (const [ext, manager] of [['rpm', 'dnf'], ['deb', 'apt']]) {
      expect(readFileSync(new URL(`./build/linux/installed-by-package.${ext}`, import.meta.url), 'utf8')).toBe(marker(manager))
    }
    const builder = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8')).build
    expect(builder.rpm.fpm).toContain(`electron/build/linux/installed-by-package.rpm=${MARKER}`)
    expect(builder.deb.fpm).toContain(`electron/build/linux/installed-by-package.deb=${MARKER}`)
    // Where electron-builder installs the app: the marker's prefix.
    expect(`/opt/${builder.productName}`).toBe('/opt/Liberation Mail')
  })

  // installedAs, with the marker's real-path check stood in for.
  const linux = ({ text, type = 'rpm', there = [], files = {} }) =>
    installedAs({ platform: 'linux', arch: 'x64', env: {}, execPath: '/opt/Liberation Mail/liberation-mail', resourcesPath: '/opt/Liberation Mail/resources', read: f => ({ [MARKER]: text, '/opt/Liberation Mail/resources/package-type': type, ...files })[f] ?? null, exists: f => there.includes(f), realpath: f => f })

  it('makes the copy packaged, with the marker’s manager, where that manager is here', () => {
    expect(linux({ text: marker('dnf'), there: ['/usr/bin/dnf'] })).toEqual({ kind: 'rpm', arch: 'x64', tool: 'dnf', packaged: true })
    expect(linux({ text: marker('apt'), type: 'deb', there: ['/usr/bin/apt'] })).toEqual({ kind: 'deb', arch: 'x64', tool: 'apt', packaged: true })
  })

  it('isn’t packaged when Mail runs from an AppImage, the package being on the computer too', () => {
    const env = { APPIMAGE: '/home/ada/Mail.AppImage', APPDIR: '/tmp/.mount_MailXyz' }
    const got = installedAs({ platform: 'linux', arch: 'x64', env, execPath: '/tmp/.mount_MailXyz/liberation-mail', resourcesPath: '/tmp/.mount_MailXyz/resources', read: f => ({ [MARKER]: marker('dnf') })[f] ?? null, exists: () => true, realpath: f => f })
    expect(got).toEqual({ kind: 'appimage', arch: 'x64', tool: null, packaged: false })
  })

  it('leaves it to the package type otherwise: another prefix, no such manager, an image, openSUSE', () => {
    expect(linux({ text: marker('dnf', '/home/ada/Liberation Mail'), there: ['/usr/bin/dnf'] })).toEqual({ kind: 'rpm', arch: 'x64', tool: 'dnf', packaged: false })
    expect(linux({ text: marker('dnf'), there: ['/usr/bin/zypper'] })).toEqual({ kind: 'rpm', arch: 'x64', tool: 'zypper', packaged: false })
    expect(linux({ text: marker('dnf'), there: ['/usr/bin/dnf', '/run/ostree-booted'] })).toEqual({ kind: 'rpm', arch: 'x64', tool: null, packaged: false })
    expect(linux({ text: marker('dnf'), there: ['/usr/bin/dnf', '/usr/bin/zypper'], files: { '/etc/os-release': 'ID="opensuse-tumbleweed"\nID_LIKE="opensuse suse"\n' } })).toEqual({ kind: 'rpm', arch: 'x64', tool: 'zypper', packaged: false })
  })
})

describe('the package repository', () => {
  const set = (tool, files, list = null) => repositorySetUp(tool, { folder: (_, ending) => Object.entries(files).filter(([name]) => ending.test(name)).map(([, text]) => text), read: () => list })
  const repo = '# https://packages.liberation-data.com\n[liberation-data]\nname=Liberation Data\nbaseurl=https://packages.liberation-data.com/rpm\nenabled=1\n'
  const sources = 'Types: deb\nURIs: https://packages.liberation-data.com/deb\nSuites: stable\nComponents: main\n'

  it('is set up when a file of dnf’s or apt’s has its address', () => {
    expect(set('dnf', { 'a.repo': '[fedora]\nbaseurl=https://example.org/\n', 'b.repo': repo })).toBe(true)
    expect(set('apt', { 'b.sources': sources })).toBe(true)
    expect(set('apt', { 'b.list': 'deb [signed-by=/k.asc] https://packages.liberation-data.com/deb stable main\n' })).toBe(true)
    expect(set('apt', {}, 'deb https://packages.liberation-data.com/deb stable main\n')).toBe(true)
  })

  it('isn’t when the file is off, a comment, another address, or missing', () => {
    expect(set('dnf', { 'b.repo': repo.replace('enabled=1', 'enabled=0') })).toBe(false)
    expect(set('dnf', { 'b.repo': repo.replace('enabled=1', 'enabled = 0') + '[other]\nbaseurl=https://example.org\nenabled=1\n' })).toBe(false)
    expect(set('dnf', { 'b.repo': repo.replace('baseurl', '#baseurl') })).toBe(false)
    expect(set('dnf', { 'b.repo': repo.replace('.com/rpm', '.com.example.org/rpm') })).toBe(false)
    expect(set('apt', { 'b.sources': `Enabled: no\n${sources}` })).toBe(false)
    expect(set('apt', { 'b.list': '# deb https://packages.liberation-data.com/deb stable main\n' })).toBe(false)
    expect(set('dnf', {})).toBe(false)
    expect(set(null, { 'b.repo': repo })).toBe(false)
    // zypper's copies are never packaged, so its files aren't read.
    expect(set('zypper', { 'b.repo': repo })).toBe(false)
  })
})

describe('what to do about a version', () => {
  const at = 'https://github.com/liberation-data/mail/releases/download/v0.2.0'
  it.each([
    ['rpm, dnf', { kind: 'rpm', arch: 'x64', tool: 'dnf' }, false, `sudo dnf install ${at}/liberation-mail-linux-x86_64.rpm`],
    ['rpm on arm64', { kind: 'rpm', arch: 'arm64', tool: 'dnf' }, false, `sudo dnf install ${at}/liberation-mail-linux-aarch64.rpm`],
    ['rpm, dnf, the repository', { kind: 'rpm', arch: 'x64', tool: 'dnf' }, true, 'sudo dnf upgrade --refresh liberation-mail'],
    ['rpm, zypper', { kind: 'rpm', arch: 'x64', tool: 'zypper' }, false, `sudo zypper install --allow-unsigned-rpm ${at}/liberation-mail-linux-x86_64.rpm`],
    ['deb', { kind: 'deb', arch: 'x64', tool: 'apt' }, false, `wget -O /tmp/liberation-mail.deb ${at}/liberation-mail-linux-amd64.deb && sudo apt install /tmp/liberation-mail.deb`],
    ['deb on arm64', { kind: 'deb', arch: 'arm64', tool: 'apt' }, false, `wget -O /tmp/liberation-mail.deb ${at}/liberation-mail-linux-arm64.deb && sudo apt install /tmp/liberation-mail.deb`],
    ['deb, the repository', { kind: 'deb', arch: 'x64', tool: 'apt' }, true, 'sudo apt update && sudo apt install --only-upgrade liberation-mail'],
  ])('%s: its command', (_, installed, inRepository, command) => {
    expect(howToGet('0.2.0', installed, { files: ALL, inRepository })).toMatchObject({ how: 'command', command })
  })

  it('a link, with no command, for an AppImage, a system without dnf or zypper, and a folder', () => {
    expect(howToGet('0.2.0', { kind: 'appimage', arch: 'x64', tool: null }, { files: ALL })).toMatchObject({ how: 'download', command: null, download: `${at}/liberation-mail-linux-x86_64.AppImage` })
    expect(howToGet('0.2.0', { kind: 'rpm', arch: 'x64', tool: null }, { files: ALL })).toMatchObject({ how: 'download', command: null, download: `${at}/liberation-mail-linux-x86_64.rpm` })
    expect(howToGet('0.2.0', { kind: 'other', arch: 'x64', tool: null }, { files: ALL }).download).toBe('https://github.com/liberation-data/mail/releases/tag/v0.2.0')
  })

  it('a restart on a Mac and Windows, and the release’s page when it lacks this computer’s file', () => {
    for (const [kind, arch] of [['mac', 'arm64'], ['win', 'x64']]) {
      expect(howToGet('0.2.0', { kind, arch, tool: null }, { files: ALL }).how).toBe('restart')
      expect(howToGet('0.2.0', { kind, arch, tool: null }, { files: [] })).toMatchObject({ how: 'download', download: 'https://github.com/liberation-data/mail/releases/tag/v0.2.0' })
    }
  })

  it('refuses anything but a plain version', () => {
    for (const text of [...hostile, 'v0.2.0']) expect(() => howToGet(text, { kind: 'rpm', arch: 'x64', tool: 'dnf' }, { files: ALL })).toThrow()
  })

  it('names the files package.json has electron-builder make', () => {
    const { build } = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8'))
    for (const name of [...Object.values(FILES.rpm), ...Object.values(FILES.deb), ...Object.values(FILES.appimage)]) {
      const [, arch, ext] = /-linux-(\w+)\.(\w+)$/.exec(name)
      expect(build.linux.artifactName.replace('${arch}', arch).replace('${ext}', ext)).toBe(name)
    }
  })
})

describe('GitHub’s answer', () => {
  it('is a release when it is published and its tag a version', () => {
    expect(readRelease(release('0.2.0'))).toEqual({ version: '0.2.0', files: ALL })
    expect(readRelease(release('0.2.0', { assets: [{ name: 'a', state: 'uploaded' }, { name: 'b', state: 'starter' }, null] })).files).toEqual(['a'])
    for (const no of [null, 'x', {}, release('0.2.0', { draft: true }), release('0.2.0', { prerelease: true }), release('0.2.0', { draft: undefined }), ...hostile.map(tag_name => release('0', { tag_name }))]) expect(readRelease(no)).toBeNull()
  })
})

describe('following new versions', () => {
  let dir, file
  beforeEach(() => ((dir = mkdtempSync(join(tmpdir(), 'mail-updates-'))), (file = join(dir, 'updates.json'))))
  afterEach(() => rmSync(dir, { recursive: true, force: true }))

  function following({ answer = release('0.2.0'), installed = { kind: 'rpm', arch: 'x64', tool: 'dnf' }, installer = null, setUp = () => false, version = '0.1.1', at: time = 1_000_000_000_000 } = {}) {
    const clock = { now: time, timers: [] }
    const at = { clock, asked: [], answer, told: [], log: [] }
    const add = (fn, ms, every) => (clock.timers.push({ fn, at: clock.now + ms, every }), { unref() {} })
    at.choices = createChoices(file)
    at.updates = createUpdates({
      version, installed, installer, setUp, choices: at.choices, now: () => clock.now, changed: s => at.told.push(s), log: (...a) => at.log.push(a.join(' ')),
      get: async url => {
        at.asked.push(url)
        if (at.answer instanceof Error) throw at.answer
        return Buffer.from(JSON.stringify(at.answer))
      },
      timers: { setTimeout: (fn, ms) => add(fn, ms), setInterval: (fn, ms) => add(fn, ms, ms), clearTimeout() {}, clearInterval() {} },
    })
    at.pass = async ms => {
      const end = clock.now + ms
      for (;;) {
        const next = clock.timers.filter(t => t.at <= end).sort((a, b) => a.at - b.at)[0]
        if (!next) break
        clock.now = next.at
        if (next.every) next.at += next.every
        else clock.timers.splice(clock.timers.indexOf(next), 1)
        next.fn()
        await new Promise(resolve => setTimeout(resolve))
      }
      clock.now = end
    }
    return at
  }

  it('asks a while after the start, then once a day', async () => {
    const at = following()
    at.updates.start()
    await at.pass(FIRST_MS - 1)
    expect(at.asked).toEqual([])
    await at.pass(1)
    expect(at.asked).toEqual([LATEST])
    await at.pass(DAY_MS - HOUR_MS)
    expect(at.asked).toHaveLength(1)
    await at.pass(HOUR_MS)
    expect(at.asked).toHaveLength(2)
    expect(at.updates.state()).toMatchObject({ announce: true, update: { version: '0.2.0', how: 'command' } })
  })

  it('never asks by itself when that is turned off, and the choice stays', async () => {
    let at = following()
    at.updates.setAutomatic(false)
    at = following()
    expect(at.updates.state().automatic).toBe(false)
    at.updates.start()
    await at.pass(3 * DAY_MS)
    expect(at.asked).toEqual([])
    await at.updates.check({ byHand: true })
    expect(at.asked).toHaveLength(1)
  })

  it('once put away, isn’t announced again, after a restart either, until there is a later one', async () => {
    let at = following()
    await at.updates.check()
    at.updates.putAway()
    expect(at.updates.state()).toMatchObject({ announce: false, update: { version: '0.2.0' } })
    at = following()
    await at.updates.check()
    expect(at.updates.state().announce).toBe(false)
    at.answer = release('0.2.1')
    await at.updates.check()
    expect(at.updates.state()).toMatchObject({ announce: true, update: { version: '0.2.1' } })
  })

  it('says nothing of a failure nobody asked about, and says one that was asked for', async () => {
    const at = following({ answer: new Error('offline') })
    await at.updates.check()
    expect(at.updates.state()).toMatchObject({ error: null, announce: false, update: null })
    await at.updates.check({ byHand: true })
    expect(at.updates.state()).toMatchObject({ error: 'unreachable', checkedAt: null })
    at.answer = release('0.1.1')
    await at.updates.check({ byHand: true })
    expect(at.updates.state()).toMatchObject({ error: null, update: null, announce: false, checkedAt: at.clock.now })
  })

  it('tries again an hour after a failure, as when the computer woke before it was online', async () => {
    const at = following({ answer: new Error('offline') })
    at.updates.start()
    await at.pass(FIRST_MS)
    at.answer = release('0.2.0')
    await at.pass(HOUR_MS)
    expect(at.asked).toHaveLength(2)
    expect(at.updates.state().announce).toBe(true)
    await at.pass(DAY_MS - HOUR_MS)
    expect(at.asked).toHaveLength(2)
  })

  it('offers nothing older, the same, or not a version', async () => {
    for (const tag of ['0.1.1', '0.1.0', '0.2.0; x']) {
      const at = following({ answer: release(tag) })
      await at.updates.check()
      expect(at.updates.state().update).toBeNull()
    }
  })

  it('asks GitHub alone, and gives a copy that isn’t packaged GitHub’s command even where the repository is set up', async () => {
    const gh = 'https://github.com/liberation-data/mail/releases/download/v0.2.0'
    for (const [installed, command] of [
      [{ kind: 'rpm', arch: 'x64', tool: 'dnf', packaged: false }, `sudo dnf install ${gh}/liberation-mail-linux-x86_64.rpm`],
      [{ kind: 'rpm', arch: 'x64', tool: 'zypper', packaged: false }, `sudo zypper install --allow-unsigned-rpm ${gh}/liberation-mail-linux-x86_64.rpm`],
      [{ kind: 'deb', arch: 'x64', tool: 'apt', packaged: false }, `wget -O /tmp/liberation-mail.deb ${gh}/liberation-mail-linux-amd64.deb && sudo apt install /tmp/liberation-mail.deb`],
    ]) {
      const at = following({ installed, setUp: () => true })
      await at.updates.check()
      expect(at.updates.state().update.command).toBe(command)
      expect(at.asked).toEqual([LATEST])
    }
  })

  it('gives a copy unpacked elsewhere, beside the installed package and the repository, GitHub’s command', async () => {
    const elsewhere = '/home/ada/mail'
    const installed = installedAs({ platform: 'linux', arch: 'x64', env: {}, execPath: `${elsewhere}/liberation-mail`, resourcesPath: `${elsewhere}/resources`, read: f => ({ [MARKER]: marker('dnf'), [`${elsewhere}/resources/package-type`]: 'rpm' })[f] ?? null, exists: f => f === '/usr/bin/dnf', realpath: f => f })
    expect(installed).toMatchObject({ tool: 'dnf', packaged: false })
    const at = following({ installed, setUp: () => true })
    await at.updates.check()
    expect(at.updates.state().update.command).toMatch(/^sudo dnf install https:/)
  })

  describe('a packaged copy', () => {
    const dnf = { kind: 'rpm', arch: 'x64', tool: 'dnf', packaged: true }
    const apt = { kind: 'deb', arch: 'x64', tool: 'apt', packaged: true }

    it('gives its manager’s upgrade where the repository is set up, asking GitHub alone', async () => {
      for (const [installed, command] of [[dnf, 'sudo dnf upgrade --refresh liberation-mail'], [apt, 'sudo apt update && sudo apt install --only-upgrade liberation-mail']]) {
        const at = following({ installed, setUp: tool => tool === installed.tool })
        await at.updates.check()
        expect(at.updates.state().update).toMatchObject({ version: '0.2.0', how: 'command', command })
        expect(at.asked).toEqual([LATEST])
      }
    })

    it('gets today’s GitHub command where the repository isn’t set up, still asking GitHub alone', async () => {
      const gh = 'https://github.com/liberation-data/mail/releases/download/v0.2.0'
      for (const [installed, command] of [[dnf, `sudo dnf install ${gh}/liberation-mail-linux-x86_64.rpm`], [apt, `wget -O /tmp/liberation-mail.deb ${gh}/liberation-mail-linux-amd64.deb && sudo apt install /tmp/liberation-mail.deb`]]) {
        const at = following({ installed })
        await at.updates.check()
        expect(at.updates.state().update.command).toBe(command)
        expect(at.asked).toEqual([LATEST])
      }
    })

    it('gets today’s command on arm64, which the repository doesn’t carry', async () => {
      const gh = 'https://github.com/liberation-data/mail/releases/download/v0.2.0'
      for (const [installed, command] of [[dnf, `sudo dnf install ${gh}/liberation-mail-linux-aarch64.rpm`], [apt, `wget -O /tmp/liberation-mail.deb ${gh}/liberation-mail-linux-arm64.deb && sudo apt install /tmp/liberation-mail.deb`]]) {
        const at = following({ installed: { ...installed, arch: 'arm64' }, setUp: () => true })
        await at.updates.check()
        expect(at.updates.state().update.command).toBe(command)
      }
    })

    it('never downloads or replaces itself, even given an updater', async () => {
      const installer = { download: () => { throw new Error('downloaded') }, forget() {} }
      const at = following({ installed: dnf, installer, setUp: () => true })
      await at.updates.check()
      expect(at.updates.state().update).toMatchObject({ how: 'command', stage: null })
      expect(at.updates.ready).toBe(false)
    })

    it('an unpackaged copy where the repository isn’t set up gets today’s command', async () => {
      const at = following({ installed: { ...dnf, packaged: false } })
      await at.updates.check()
      expect(at.asked).toEqual([LATEST])
      expect(at.updates.state().update.command).toMatch(/^sudo dnf install https:/)
    })
  })

  describe('on a Mac and Windows', () => {
    const win = { kind: 'win', arch: 'x64', tool: null }
    const made = () => {
      const it = { got: [] }
      it.download = (version, folder, percent) => (it.got.push([version, folder]), (it.percent = percent), new Promise((resolve, reject) => ((it.done = resolve), (it.fail = reject))))
      return it
    }
    const tick = () => new Promise(resolve => setTimeout(resolve))

    it('downloads it, announces it once it is there, and not twice', async () => {
      const installer = made()
      const at = following({ installed: win, installer })
      await at.updates.check()
      expect(installer.got).toEqual([['0.2.0', 'https://github.com/liberation-data/mail/releases/download/v0.2.0']])
      installer.percent(41.7)
      expect(at.updates.state()).toMatchObject({ announce: false, update: { how: 'restart', stage: 'downloading', percent: 41 } })
      await at.updates.check()
      installer.done()
      await tick()
      expect(at.updates.state()).toMatchObject({ announce: true, update: { stage: 'ready' } })
      expect(at.updates.ready).toBe(true)
      await at.updates.check()
      expect(installer.got).toHaveLength(1)
      at.answer = release('0.2.1')
      await at.updates.check()
      expect(installer.got).toHaveLength(2)
    })

    it('says nothing in the window of a download that failed, and tries again at the next check', async () => {
      const installer = made()
      const at = following({ installed: win, installer })
      await at.updates.check()
      installer.fail(new Error('cut off'))
      await tick()
      expect(at.updates.state()).toMatchObject({ announce: false, update: { stage: 'failed' } })
      expect(at.updates.ready).toBe(false)
      await at.updates.check()
      expect(installer.got).toHaveLength(2)
    })

    it('links to the release when the updater can’t run', async () => {
      const at = following({ installed: win })
      await at.updates.check()
      expect(at.updates.state()).toMatchObject({ announce: true, update: { how: 'download', download: 'https://github.com/liberation-data/mail/releases/tag/v0.2.0' } })
    })

    it('a restart called off can be chosen again', async () => {
      const installer = made()
      const at = following({ installed: win, installer })
      await at.updates.check()
      installer.done()
      await tick()
      at.updates.restarting()
      expect(at.updates.ready).toBe(false)
      at.updates.restarting('ready')
      expect(at.updates.ready).toBe(true)
      // One that couldn't be installed isn't offered again by a quit cancelled later.
      at.updates.restarting()
      at.updates.restarting('stuck')
      at.updates.restarting('ready')
      expect(at.updates.state().update.stage).toBe('stuck')
    })

    describe('a restart that didn’t update Mail (#715)', () => {
      const mac = { kind: 'mac', arch: 'arm64', tool: null }
      const kept = () => JSON.parse(readFileSync(file, 'utf8'))
      const page = 'https://github.com/liberation-data/mail/releases/tag/v0.2.0'

      // Once Windows' installer has had its time.
      const later = 1_000_000_000_000 + INSTALLER_MS

      it('keeps the version it quits to install, and no other', () => {
        const at = following({ installed: mac, installer: made() })
        at.updates.installing('0.2.0')
        expect(kept()).toMatchObject({ installing: '0.2.0', installingAt: at.clock.now })
        at.updates.installing('0.2.0; x')
        expect(kept().installing).toBe('0.2.0')
      })

      it('started on that version or a later one, says nothing, and forgets it', () => {
        for (const [installing, version] of [['0.2.0', '0.2.0'], ['0.2.0', '0.2.1']]) {
          following().updates.installing(installing)
          const at = following({ installed: mac, installer: made(), version })
          expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false })
          expect(kept().installing).toBeNull()
        }
      })

      it('started still older, says so once, with its release page, and links to it rather than restarting', async () => {
        for (const installed of [mac, win]) {
          following().updates.installing('0.2.0')
          const installer = made()
          let at = following({ installed, installer, at: later })
          expect(at.updates.state()).toMatchObject({ notUpdated: { version: '0.2.0', page }, announce: true, update: null })
          expect(at.log.join('\n')).toContain('Mail quit to install version 0.2.0, but this is still 0.1.1')
          // Forgotten as it is read: the next start says nothing.
          expect(kept().installing).toBeNull()
          await at.updates.check()
          expect(installer.got).toEqual([])
          expect(at.updates.state().update).toMatchObject({ version: '0.2.0', how: 'download', download: page })
          expect(at.updates.ready).toBe(false)
          // A later version is still offered by a restart.
          at.answer = release('0.2.1')
          await at.updates.check()
          expect(at.updates.state().update).toMatchObject({ version: '0.2.1', how: 'restart', stage: 'downloading' })
          at = following({ installed, installer: made() })
          expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false })
        }
      })

      it('put away, puts that version away, and announces a later one', async () => {
        following().updates.installing('0.2.0')
        const installer = made()
        const at = following({ installed: mac, installer })
        // As the notice is first seen: before the first look, a minute after the start.
        at.updates.putAway()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false, update: null })
        expect(kept().putAway).toBe('0.2.0')
        await at.updates.check()
        expect(at.updates.state()).toMatchObject({ announce: false, update: { version: '0.2.0' } })
        // Still linked to, not downloaded for a restart, for the rest of this run.
        await at.updates.check({ byHand: true })
        expect(at.updates.state().update).toMatchObject({ version: '0.2.0', how: 'download' })
        expect(at.updates.ready).toBe(false)
        at.answer = release('0.2.1')
        await at.updates.check()
        installer.done()
        await tick()
        expect(at.updates.state()).toMatchObject({ announce: true, update: { version: '0.2.1', stage: 'ready' } })
      })

      it('gives way to a newer version once that can be had, and not before', async () => {
        following().updates.installing('0.2.0')
        const installer = made()
        const at = following({ installed: mac, installer, answer: release('0.2.1') })
        await at.updates.check()
        expect(at.updates.state()).toMatchObject({ notUpdated: { version: '0.2.0' }, announce: true, update: { version: '0.2.1', stage: 'downloading' } })
        installer.done()
        await tick()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: true, update: { version: '0.2.1', stage: 'ready' } })
        // Told to the page so, not only when asked.
        expect(at.told.at(-1)).toMatchObject({ notUpdated: null, update: { version: '0.2.1', stage: 'ready' } })
        // Put away, it is the newer one that is.
        at.updates.putAway()
        expect(kept().putAway).toBe('0.2.1')
      })

      it('says nothing more of a version withdrawn since, and offers the latest, if newer than this Mail', async () => {
        following().updates.installing('0.2.0')
        let installer = made()
        let at = following({ installed: mac, installer, answer: release('0.1.2') })
        await at.updates.check()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false, update: { version: '0.1.2', how: 'restart', stage: 'downloading' } })
        installer.done()
        await tick()
        expect(at.updates.state()).toMatchObject({ announce: true, update: { version: '0.1.2', stage: 'ready' } })
        following().updates.installing('0.2.0')
        at = following({ installed: mac, installer: made(), answer: release('0.1.1') })
        await at.updates.check()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false, update: null })
      })

      it('on Windows, opened while the installer may be at work, says so only if it is still the old one after that', async () => {
        following().updates.installing('0.2.0')
        const installer = made()
        const at = following({ installed: win, installer, at: 1_000_000_000_000 + 20_000 })
        at.updates.start()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false })
        expect(kept().installing).toBe('0.2.0')
        // The first look finds the same version: neither announced nor downloaded again meanwhile.
        await at.pass(INSTALLER_MS - 20_001)
        expect(at.asked).toHaveLength(1)
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false, update: { version: '0.2.0', how: 'download' } })
        expect(installer.got).toEqual([])
        await at.pass(1)
        expect(at.told.at(-1)).toMatchObject({ notUpdated: { version: '0.2.0', page }, announce: true })
        expect(kept()).toMatchObject({ installing: null, installingAt: null })
      })

      it('on Windows, says nothing of a version withdrawn in that time', async () => {
        following().updates.installing('0.2.0')
        const at = following({ installed: win, installer: made(), answer: release('0.1.1'), at: 1_000_000_000_000 + 20_000 })
        at.updates.start()
        await at.pass(INSTALLER_MS)
        expect(at.asked).toHaveLength(1)
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false, update: null })
        expect(kept()).toMatchObject({ installing: null, installingAt: null })
      })

      it('on Windows, a newer version put away in that time isn’t announced again', async () => {
        following().updates.installing('0.2.0')
        const installer = made()
        const at = following({ installed: win, installer, answer: release('0.2.1'), at: 1_000_000_000_000 + 20_000 })
        at.updates.start()
        await at.pass(FIRST_MS)
        installer.done()
        await tick()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: true, update: { version: '0.2.1', stage: 'ready' } })
        at.updates.putAway()
        await at.pass(INSTALLER_MS)
        // Nor is the older one that failed said in its place: put away, that would forget that the newer one was.
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false, update: { version: '0.2.1' } })
        expect(kept()).toMatchObject({ putAway: '0.2.1', installing: null })
      })

      it('on Windows, quitting in that time to install a newer version keeps that one for the next start', async () => {
        following().updates.installing('0.2.0')
        const at = following({ installed: win, installer: made(), at: 1_000_000_000_000 + 20_000 })
        at.updates.start()
        at.updates.installing('0.2.1')
        await at.pass(INSTALLER_MS)
        expect(at.updates.state().notUpdated).toBeNull()
        expect(kept()).toMatchObject({ installing: '0.2.1', installingAt: 1_000_000_000_000 + 20_000 })
      })

      it('on Windows, quit again in that time, leaves it to the next start', () => {
        following().updates.installing('0.2.0')
        following({ installed: win, installer: made(), at: 1_000_000_000_000 + 20_000 }).updates.stop()
        // The new version.
        const next = following({ installed: win, installer: made(), version: '0.2.0', at: 1_000_000_000_000 + 60_000 })
        expect(next.updates.state()).toMatchObject({ notUpdated: null, announce: false })
        expect(kept()).toMatchObject({ installing: null, installingAt: null })
      })

      it('on Windows, says so at once where the time isn’t kept or is still to come', () => {
        for (const installingAt of [undefined, 'soon', 1_000_000_000_000 + 1]) {
          writeFileSync(file, JSON.stringify({ installing: '0.2.0', installingAt }))
          expect(following({ installed: win, installer: made() }).updates.state().notUpdated, String(installingAt)).toMatchObject({ version: '0.2.0' })
        }
      })

      it('is the same on Linux, which never quits to install', () => {
        const at = following()
        expect(at.updates.state()).toMatchObject({ notUpdated: null, announce: false })
        expect(existsSync(file)).toBe(false)
      })
    })
  })

  it('reads only its two choices and the version being installed from its file, and starts as usual from a broken one', () => {
    writeFileSync(file, JSON.stringify({ automatic: false, putAway: '0.2.0; x', installing: '$(x)', other: 1 }))
    expect([createChoices(file).automatic, createChoices(file).putAway, createChoices(file).installing]).toEqual([false, null, null])
    writeFileSync(file, '{')
    expect(createChoices(file).automatic).toBe(true)
    writeFileSync(file, 'null')
    expect(createChoices(file).automatic).toBe(true)
  })
})
