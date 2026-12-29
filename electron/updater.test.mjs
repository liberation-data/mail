import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { EventEmitter } from 'node:events'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { createServer, request } from 'node:http'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { load } from 'js-yaml'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { problems } from './check-update-files.mjs'
import updating from './updater.cjs'
const { createInstaller } = updating

const require = createRequire(import.meta.url)
const { NsisUpdater } = require('electron-updater/out/NsisUpdater.js')
const { HttpExecutor } = require('builder-util-runtime')
const sha512 = bytes => createHash('sha512').update(bytes).digest('base64')

/** A release's files, on this computer. The real electron-updater of the pinned version reads them, over Node's http. */
describe('downloading a version on Windows', () => {
  let dir, server, url, files, asked, updater, installer
  const exe = Buffer.from('a new Mail')
  const list = (more = {}, version = '0.2.0') => `version: ${version}\nfiles:\n  - url: ${more.url ?? 'liberation-mail-win-x64.exe'}\n    sha512: ${more.sha512 ?? sha512(exe)}\n    size: ${exe.length}\npath: liberation-mail-win-x64.exe\nsha512: ${sha512(exe)}\n`

  beforeEach(async () => {
    dir = mkdtempSync(join(tmpdir(), 'mail-updater-'))
    files = { '/v0.2.0/latest.yml': list(), '/v0.2.0/liberation-mail-win-x64.exe': exe }
    asked = []
    server = createServer((req, res) => {
      const path = new URL(req.url, 'http://x').pathname
      asked.push({ path, headers: req.headers })
      res.writeHead(files[path] ? 200 : 404).end(files[path])
    })
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
    url = `http://127.0.0.1:${server.address().port}/v0.2.0`
    writeFileSync(join(dir, 'app-update.yml'), 'provider: github\nowner: x\nrepo: y\nupdaterCacheDirName: mail-updater\n')
    const app = { version: '0.1.1', name: 'mail', isPackaged: true, userDataPath: dir, baseCachePath: dir, appUpdateConfigPath: join(dir, 'app-update.yml'), whenReady: async () => {}, quit() {}, relaunch() {}, onQuit: () => { throw new Error('installs at an ordinary quit') } }
    updater = new NsisUpdater(null, app)
    updater._testOnlyOptions = { platform: 'win32' }
    updater.httpExecutor = new (class extends HttpExecutor {
      createRequest(options, callback) {
        return request(options, callback)
      }
      async download(from, to, options) {
        const bytes = files[new URL(from).pathname]
        asked.push({ path: new URL(from).pathname, headers: options.headers })
        if (sha512(bytes) !== options.sha512) throw new Error('sha512 checksum mismatch')
        writeFileSync(to, bytes)
      }
    })()
    installer = createInstaller({ updater, platform: 'win32' })
  })
  afterEach(async () => {
    await new Promise(resolve => server.close(resolve))
    rmSync(dir, { recursive: true, force: true })
  })

  it('fetches the release’s list and its installer, and installs nothing', async () => {
    updater.doInstall = () => { throw new Error('installed') }
    await installer.download('0.2.0', url)
    expect(asked.map(a => a.path)).toEqual(['/v0.2.0/latest.yml', expect.stringContaining('.exe')])
    expect(readFileSync(updater.installerPath)).toEqual(exe)
    await installer.stage()
  })

  it('says nothing about this computer: no id is made, kept or sent', async () => {
    await installer.download('0.2.0', url)
    for (const { headers } of asked) {
      expect(Object.keys(headers).map(h => h.toLowerCase())).not.toContain('x-user-staging-id')
      expect(headers['User-Agent'] ?? headers['user-agent']).toBe('Liberation-Mail')
    }
    expect(existsSync(join(dir, '.updaterId'))).toBe(false)
  })

  it('refuses a list for another version, or naming a file that isn’t the release’s, and a file that isn’t what the list says', async () => {
    files['/v0.2.0/latest.yml'] = list({}, '0.3.0')
    await expect(installer.download('0.2.0', url)).rejects.toThrow('0.3.0')
    for (const elsewhere of ['https://example.org/liberation-mail.exe', '../v9/liberation-mail.exe', 'other.exe']) {
      files['/v0.2.0/latest.yml'] = list({ url: elsewhere })
      await expect(installer.download('0.2.0', url)).rejects.toThrow('isn’t the release’s')
    }
    files['/v0.2.0/latest.yml'] = list()
    files['/v0.2.0/liberation-mail-win-x64.exe'] = Buffer.from('something else')
    await expect(installer.download('0.2.0', url)).rejects.toThrow('checksum')
    delete files['/v0.2.0/latest.yml']
    await expect(installer.download('0.2.0', url)).rejects.toThrow()
  })

  it('can’t be installed once its file is gone, as when a virus scanner took it', async () => {
    await expect(installer.stage()).rejects.toThrow('gone')
    await installer.download('0.2.0', url)
    await installer.stage()
    rmSync(updater.installerPath)
    await expect(installer.stage()).rejects.toThrow('gone')
  })

  it('downloads one version at a time, so a later one is never the earlier one’s file', async () => {
    const later = Buffer.from('a newer Mail')
    files['/v0.3.0/latest.yml'] = list({ sha512: sha512(later) }, '0.3.0')
    files['/v0.3.0/liberation-mail-win-x64.exe'] = later
    await Promise.all([installer.download('0.2.0', url), installer.download('0.3.0', url.replace('v0.2.0', 'v0.3.0'))])
    expect(readFileSync(updater.installerPath)).toEqual(later)
  })

  it('hands over with the installer’s window, and Mail opening after', () => {
    let args = null
    updater.quitAndInstall = (...a) => (args = a)
    installer.install()
    expect(args).toEqual([false, true])
  })
})

describe('on a Mac', () => {
  const mac = () => {
    const updater = Object.assign(new EventEmitter(), { quitAndInstall: () => (updater.installed = true) })
    const native = Object.assign(new EventEmitter(), { checks: 0, checkForUpdates: () => void native.checks++ })
    return { updater, native, installer: createInstaller({ updater, native, platform: 'darwin', stageMs: 30 }) }
  }

  it('is never installed by itself, nor at an ordinary quit', () => {
    expect(mac().updater).toMatchObject({ autoDownload: false, autoInstallOnAppQuit: false })
  })

  it('is unpacked and its signature checked while Mail runs, once', async () => {
    const { native, installer } = mac()
    const staged = Promise.all([installer.stage(), installer.stage()])
    native.emit('update-downloaded')
    await staged
    await installer.stage()
    expect(native.checks).toBe(1)
    expect(native.listenerCount('error') + native.listenerCount('update-downloaded')).toBe(0)
  })

  it('that Squirrel refuses, or never answers about, can’t be installed', async () => {
    const { native, installer } = mac()
    const staged = installer.stage()
    native.emit('error', new Error('Code signature did not pass validation'))
    await expect(staged).rejects.toThrow('signature')
    await expect(installer.stage()).rejects.toThrow('too long')
  })
})

describe('what a release carries', () => {
  const workflow = load(readFileSync(new URL('../.github/workflows/release.yml', import.meta.url), 'utf8'))
  const pkg = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8'))
  const legs = Object.fromEntries(workflow.jobs.build.strategy.matrix.include.map(leg => [leg.name, leg.files.trim().split('\n')]))
  const steps = workflow.jobs.build.steps.map(s => s.name)

  it('is the installers, and on a Mac and Windows what they update from', () => {
    expect(legs).toEqual({
      'linux-x64': ['release/*.rpm', 'release/*.deb', 'release/*.AppImage'],
      'linux-arm64': ['release/*.rpm', 'release/*.deb', 'release/*.AppImage'],
      'mac-arm64': ['release/*.dmg', 'release/*.zip', 'release/*.zip.blockmap', 'release/latest-mac.yml'],
      'win-x64': ['release/*.exe', 'release/*.exe.blockmap', 'release/latest.yml'],
    })
  })

  it('checks the lists after the last signing, before anything is uploaded', () => {
    const at = name => steps.indexOf(name)
    expect(at('Sign, notarize and staple the dmg')).toBeGreaterThan(at('Package'))
    expect(at('Check the update list')).toBeGreaterThan(at('Sign, notarize and staple the dmg'))
    expect(at('Upload the installers')).toBeGreaterThan(at('Check the update list'))
  })

  it('has CI publish nothing: electron-builder never does, and the release is a draft', () => {
    const run = workflow.jobs.build.steps.find(s => s.name === 'Package').run
    expect(run).toContain('--publish never')
    expect(workflow.jobs.release.steps.at(-1).run).toContain('--draft')
    expect(workflow.jobs.release.if).toBe("needs.plan.outputs.release == 'true'")
  })

  it('is tried on a pull request by the very steps of the Linux x64 leg, uploading nothing (#724)', () => {
    const { build, checksums, release, 'dry-run': dry } = workflow.jobs
    expect(workflow.on.pull_request.paths).toEqual(['.github/workflows/release.yml', 'electron/check-writable.mjs', 'electron/build/linux/check-*.sh'])
    // A newer push stops a pull request's run, and never a release's.
    expect(workflow.concurrency['cancel-in-progress']).toBe("${{ github.event_name == 'pull_request' }}")
    expect([build.if, dry.if]).toEqual(["github.event_name != 'pull_request'", "github.event_name == 'pull_request'"])
    expect(dry.strategy.matrix.include).toEqual([build.strategy.matrix.include.find(leg => leg.name === 'linux-x64')])
    expect(dry.steps).toEqual(build.steps)
    // Left to test.yml on a pull request; a release still runs them.
    expect(build.steps.find(s => s.name === 'Test the service').if).toBe("matrix.tests && github.event_name != 'pull_request'")
    expect(dry.env).toEqual(build.env)
    expect(dry.environment).toBeUndefined()
    for (const step of dry.steps.filter(s => s.uses?.startsWith('actions/upload-artifact@'))) expect(step.if).toBe("github.event_name != 'pull_request'")
    // The two that upload besides wait for the build, which a pull request skips.
    expect(checksums.needs).toContain('build')
    expect(release.needs).toContain('checksums')
  })

  it('has a pull request that changes updates run them end to end, and no other (#724)', () => {
    const { steps } = load(readFileSync(new URL('../.github/workflows/test.yml', import.meta.url), 'utf8')).jobs.app
    const look = steps.find(s => s.id === 'changed')
    const pattern = new RegExp(look.run.match(/grep -E '([^']+)'/)[1])
    expect(steps.find(s => s.run === 'node electron/e2e-updates.mjs').if).toBe("steps.changed.outputs.updates == 'true'")
    for (const file of ['electron/updates.cjs', 'electron/updates-app.cjs', 'electron/updater.cjs', 'electron/quit.cjs', 'electron/e2e-updates.mjs', 'electron/check-writable.mjs', 'src/updates.ts', 'src/updatesView.tsx', '.github/workflows/release.yml']) expect(file).toMatch(pattern)
    for (const file of ['electron/main.cjs', 'electron/quit.test.mjs', 'src/app.tsx', 'docs/updates.md', 'service/electron/updates.cjs', '.github/workflows/test.yml']) expect(file).not.toMatch(pattern)
  })

  it('names the zip alone in the Mac’s list, and carries the updater on a Mac and Windows only', () => {
    expect(pkg.build.dmg.writeUpdateInfo).toBe(false)
    // One that only leaves things out makes electron-builder pack the whole checkout.
    for (const of of ['linux', 'mac', 'win']) expect(pkg.build[of].files).toBeUndefined()
    expect(steps).toContain('Check what the app carries')
    expect(pkg.build.publish).toEqual({ provider: 'github', owner: 'liberation-data', repo: 'mail' })
    expect(pkg.dependencies['electron-updater']).toMatch(/^\d+\.\d+\.\d+$/)
    expect(pkg.scripts['build:electron']).toContain('node electron/bundle-updater.mjs')
  })

  it('checks the Linux packages against the package repository before anything is uploaded, on both Linux legs', () => {
    const check = workflow.jobs.build.steps.find(s => s.name === 'Check the Linux packages against the package repository\'s policy')
    expect(check.if).toBe("runner.os == 'Linux'")
    expect(steps.indexOf(check.name)).toBeGreaterThan(steps.indexOf('Package'))
    expect(steps.indexOf(check.name)).toBeLessThan(steps.indexOf('Upload the installers'))
    for (const part of ['usr/share/liberation-mail/installed-by-package', 'dpkg-deb', 'rpm -qlp', 'obsoletes conflicts', 'Provides Conflicts Breaks Replaces', '--provides', '--requires']) expect(check.run).toContain(part)
  })

  it('installs the Linux packages on clean systems before anything is uploaded, and names the libraries electron-builder leaves out (#635)', () => {
    const check = workflow.jobs.build.steps.find(s => s.name === 'Install the Linux packages on clean systems')
    expect(check.if).toBe("runner.os == 'Linux'")
    expect(steps.indexOf(check.name)).toBeGreaterThan(steps.indexOf('Package'))
    expect(steps.indexOf(check.name)).toBeLessThan(steps.indexOf('Upload the installers'))
    expect(check.run).toContain('electron/build/linux/check-libraries.sh')
    expect(existsSync(new URL('./build/linux/check-libraries.sh', import.meta.url))).toBe(true)
    // Added to electron-builder's own list, which `depends` would replace. Each under its names: Debian 13 and Ubuntu 24.04's, and openSUSE's.
    const named = fpm => fpm.flatMap((a, i) => (a === '--depends' ? [fpm[i + 1]] : []))
    expect(named(pkg.build.deb.fpm)).toEqual(['libasound2t64 | libasound2', 'libgbm1'])
    expect(named(pkg.build.rpm.fpm)).toEqual(['(alsa-lib or libasound2)', '(mesa-libgbm or libgbm1)'])
    expect(pkg.build.deb.depends ?? pkg.build.rpm.depends).toBeUndefined()
  })

  it('makes an AppImage that needs no FUSE 2, with our own launcher, and tries it before anything is uploaded (#639)', () => {
    const check = workflow.jobs.build.steps.find(s => s.name === 'Start the AppImage, with and without what its sandbox needs')
    expect(check.if).toBe("runner.os == 'Linux'")
    expect(steps.indexOf(check.name)).toBeGreaterThan(steps.indexOf('Package'))
    expect(steps.indexOf(check.name)).toBeLessThan(steps.indexOf('Upload the installers'))
    expect(check.run).toContain('electron/build/linux/check-appimage.sh')
    expect(pkg.build.toolsets.appimage).toBe('1.0.3')
    expect(pkg.build.linux.extraFiles).toEqual([{ from: 'electron/build/linux/AppRun', to: 'AppRun' }])
    // The packages' own launchers are electron-builder's.
    for (const fpm of [pkg.build.deb.fpm, pkg.build.rpm.fpm]) expect(fpm[fpm.indexOf('--exclude') + 1]).toBe('opt/Liberation Mail/AppRun')
  })

  it('hands a full release’s x86_64 packages to the package repository, when turned on', () => {
    const handing = load(readFileSync(new URL('../.github/workflows/packages.yml', import.meta.url), 'utf8'))
    // js-yaml reads the key `on` as true.
    expect(handing.on ?? handing.true).toEqual({ release: { types: ['released'] }, workflow_dispatch: { inputs: { tag: expect.objectContaining({ required: true }) } } })
    expect(handing.permissions).toEqual({ contents: 'read' })
    const job = handing.jobs.dispatch
    expect(job.if).toBe("vars.PACKAGES_PUBLISH == 'true'")
    expect(job.environment).toBe('release')
    const [release, dispatch] = job.steps.map(s => s.run)
    // The names package.json gives electron-builder, and the package repository's products.toml reads.
    const name = (ext, arch) => pkg.build.linux.artifactName.replace('${arch}', arch).replace('${ext}', ext)
    expect(release).toContain(`for name in ${name('deb', 'amd64')} ${name('rpm', 'x86_64')}; do`)
    expect(release).toContain('.draft == false and .prerelease == false')
    expect(job.steps[1].env.GH_TOKEN).toBe('${{ secrets.PACKAGES_DISPATCH_TOKEN }}')
    expect(dispatch).toContain('{event_type: "publish-packages", client_payload: {repo: $repo, tag: $tag, package: "liberation-mail"}}')
    expect(dispatch).toContain('gh api repos/liberation-data/packages/dispatches --input -')
    expect(pkg.build.rpm.packageName).toBe('liberation-mail')
    expect(pkg.build.deb.packageName).toBe('liberation-mail')
  })

  it('is refused when a list doesn’t fit its files', () => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-lists-'))
    const zip = Buffer.from('the zip')
    const list = (name = 'liberation-mail-mac-arm64.zip', bytes = zip) => `version: 0.2.0\nfiles:\n  - url: ${name}\n    sha512: ${sha512(bytes)}\n    size: ${bytes.length}\n`
    try {
      expect(problems(dir, '0.2.0')).toHaveLength(1)
      writeFileSync(join(dir, 'liberation-mail-mac-arm64.zip'), zip)
      writeFileSync(join(dir, 'liberation-mail-mac-arm64.zip.blockmap'), '')
      writeFileSync(join(dir, 'latest-mac.yml'), list())
      expect(problems(dir, '0.2.0')).toEqual([])
      expect(problems(dir, '0.2.1')[0]).toContain('is for 0.2.0')
      writeFileSync(join(dir, 'latest-mac.yml'), list(undefined, Buffer.from('not it!')))
      expect(problems(dir, '0.2.0')).toEqual(['latest-mac.yml: liberation-mail-mac-arm64.zip has another SHA-512'])
      writeFileSync(join(dir, 'latest-mac.yml'), list('liberation-mail-mac-arm64.dmg'))
      expect(problems(dir, '0.2.0')[0]).toContain('.dmg')
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  })

  it('fails when it checked nothing: no folder, no list, no version (#717)', () => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-lists-'))
    const script = join(import.meta.dirname, 'check-update-files.mjs')
    const run = (...args) => spawnSync(process.execPath, [script, ...args], { encoding: 'utf8' })
    try {
      writeFileSync(join(dir, 'latest-mac.yml'), 'files: []\n')
      expect(problems(join(dir, 'release'), '0.2.0')).toEqual([`${join(dir, 'release')} isn't there, so nothing was checked`])
      expect(problems(join(dir, 'latest-mac.yml'), '0.2.0')).toEqual([`${join(dir, 'latest-mac.yml')} isn't a folder, so nothing was checked`])
      expect(problems(dir, undefined)).toEqual(['no version was given to check the lists against'])
      expect(problems(dir, '0.2.0')).toContain('latest-mac.yml: names 0 files, not one')
      for (const args of [[], [dir], [dir, ''], ['', '0.2.0']]) expect(run(...args).status).toBe(2)
      const missing = run(join(dir, 'release'), '0.2.0')
      expect(missing.status).toBe(1)
      expect(missing.stderr).toContain("isn't there, so nothing was checked")
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  })
})
