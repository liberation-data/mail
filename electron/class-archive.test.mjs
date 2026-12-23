import { spawnSync } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, utimesSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { delimiter, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import archive from './class-archive.cjs'
import svc from './service.cjs'

const { archiveFlags, archiveName } = archive
const scratch = () => mkdtempSync(join(tmpdir(), 'mail-classes-'))

/** A staged service with two jars and a runtime of Java [release], in a folder of its own. */
function staged(release = '25.0.3') {
  const root = scratch()
  const dir = join(root, 'service')
  mkdirSync(join(dir, 'lib'), { recursive: true })
  mkdirSync(join(dir, 'jre', 'bin'), { recursive: true })
  const java = join(dir, 'jre', 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
  writeFileSync(java, '')
  writeFileSync(join(dir, 'jre', 'release'), `JAVA_VERSION="${release}"\n`)
  writeFileSync(join(dir, 'classpath.txt'), 'a.jar\nb.jar\n')
  const classpath = [join(dir, 'lib', 'a.jar'), join(dir, 'lib', 'b.jar'), join(dir, 'parent-watch.jar')]
  for (const jar of classpath) {
    writeFileSync(jar, 'jar')
    utimesSync(jar, 1_700_000_000, 1_700_000_000)
  }
  return { root, java, classpath, options: ['-Xmx2g'] }
}
const fileOf = flags => flags.find(f => f.startsWith('-XX:SharedArchiveFile=')).slice('-XX:SharedArchiveFile='.length)

describe('the service’s class archive (#471)', () => {
  it('is named after what it is made from: another runtime, flag, jar size, date or order is another archive', () => {
    const app = staged()
    const name = archiveName(app)
    expect(name).toMatch(/^service-[0-9a-f]{16}\.jsa$/)
    const others = [
      archiveName({ ...app, java: staged('25.0.4').java }),
      archiveName({ ...app, options: ['-Xmx4g'] }),
      archiveName({ ...app, classpath: app.classpath.toReversed() }),
    ]
    utimesSync(app.classpath[0], 1_700_000_001, 1_700_000_001)
    others.push(archiveName(app))
    writeFileSync(app.classpath[0], 'jar!')
    utimesSync(app.classpath[0], 1_700_000_000, 1_700_000_000)
    others.push(archiveName(app))
    expect(new Set([name, ...others]).size).toBe(6)
  })

  it('is the same wherever the app is, as an AppImage is somewhere else at each start', () => {
    expect(archiveName(staged())).toBe(archiveName(staged()))
  })

  it('is kept in the folder given, made for it, and an update’s takes the place of the last', () => {
    const app = staged()
    const dir = join(scratch(), 'user data', 'service-classes')
    const first = fileOf(archiveFlags({ dir, ...app }))
    expect(first).toBe(join(dir, archiveName(app)))
    if (process.platform !== 'win32') expect(statSync(dir).mode & 0o777).toBe(0o700)
    writeFileSync(first, 'classes')
    writeFileSync(join(dir, 'something-else.jsa'), '')
    archiveFlags({ dir, ...app })
    expect(existsSync(first)).toBe(true)
    const second = fileOf(archiveFlags({ dir, ...app, options: ['-Xmx4g'] }))
    expect(second).not.toBe(first)
    expect(readdirSync(dir)).toEqual(['something-else.jsa'])
  })

  it('gives no flags, and says why, when it can’t be kept: the service starts without one', () => {
    const app = staged()
    const errors = []
    const logError = (...said) => errors.push(said.join(' '))
    const file = join(scratch(), 'a file')
    writeFileSync(file, '')
    expect(archiveFlags({ dir: join(file, 'classes'), ...app, logError })).toEqual([])
    rmSync(app.classpath[1])
    expect(archiveFlags({ dir: scratch(), ...app, logError })).toEqual([])
    expect(errors).toHaveLength(2)
    // The path separator would name two archives, and the JVM would not start.
    expect(archiveFlags({ dir: join(scratch(), `a${delimiter}b`), ...staged(), logError })).toEqual([])
  })

  it('is for the app’s own runtime, from 25: not MAIL_JAVA’s, an older one, or when no folder is given', () => {
    const args = (root, env = {}, archiveDir = scratch()) =>
      svc.serviceCommand({ env, roots: [root], port: 6000, parentPid: 42, archiveDir, version: java => (java.includes('jre') ? null : 25) ?? svc.javaVersion(java) }).args
    const archived = list => list.some(a => a.startsWith('-XX:SharedArchiveFile='))
    const { root } = staged()
    expect(archived(args(root))).toBe(true)
    expect(args(root).indexOf('-XX:+AutoCreateSharedArchive')).toBeLessThan(args(root).indexOf('-cp'))
    expect(archived(args(root, { MAIL_JAVA: '/opt/jdk/bin/java' }))).toBe(false)
    expect(archived(args(staged('21.0.5').root))).toBe(false)
    expect(archived(args(root, {}, null))).toBe(false)
  })

  // With the service staged (npm run service:build; every release builds and tests it on each platform).
  const service = fileURLToPath(new URL('./service', import.meta.url))
  const java = join(service, 'jre', 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
  // Beside the JVM's library: jre/bin/server on Windows, else jre/lib/server.
  const base = join(service, 'jre', process.platform === 'win32' ? 'bin' : 'lib', 'server', 'classes_coh.jsa')
  it.skipIf(!existsSync(base))(
    'the staged runtime writes it as it stops, uses it next, and passes over a damaged one',
    () => {
      const dir = scratch()
      const options = svc.jvmOptions({ env: {}, version: 25 })
      const classpath = [join(service, 'parent-watch.jar')]
      const flags = archiveFlags({ dir, java, classpath, options })
      const file = fileOf(flags)
      // MailParentWatch, told of a process that has gone, says so and stops: classes of the app's own, and an exit.
      const run = (...more) =>
        spawnSync(java, [...flags, ...options, '--enable-native-access=ALL-UNNAMED', ...more, '-cp', classpath[0], 'MailParentWatch'], { encoding: 'utf8', env: { ...process.env, MAIL_PARENT_PID: '999999999' } })
      const first = run()
      expect(first.stderr).toContain('has gone already')
      expect(first.stdout).toBe('')
      expect(existsSync(file)).toBe(true)
      const mapped = () => run('-Xlog:class+load').stdout.split('\n').find(l => / MailParentWatch /.test(l))
      expect(mapped()).toContain('shared objects file (top)')
      const damaged = readFileSync(file)
      damaged.fill(0, damaged.length >> 1)
      chmodSync(file, 0o600)
      writeFileSync(file, damaged)
      expect(mapped()).not.toContain('shared objects file')
      expect(run().status).toBe(first.status)
    },
    60_000,
  )
})
