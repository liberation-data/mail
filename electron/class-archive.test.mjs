import { spawnSync } from 'node:child_process'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, utimesSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { delimiter, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { describe, expect, it } from 'vitest'
import archive from './class-archive.cjs'
import svc from './service.cjs'

const { archiveName, classArchive, makeArchive } = archive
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

describe('the service’s class archive (#471)', () => {
  it('is named after what it is made from: another runtime, flag, jar size, date or order is another archive', () => {
    const app = staged()
    const name = archiveName(app)
    expect(name).toMatch(/^service-[0-9a-f]{16}$/)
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

  it('has the first start list its classes, and the next use the archive; an update’s takes the place of the last', () => {
    const { root: _, ...app } = staged()
    const dir = join(scratch(), 'user data', 'service-classes')
    const first = classArchive({ dir, ...app })
    const base = join(dir, archiveName(app))
    expect(first).toEqual({ flags: [`-XX:DumpLoadedClassList=${base}.classes`], make: { file: `${base}.jsa`, list: `${base}.classes`, ...app } })
    if (process.platform !== 'win32') expect(statSync(dir).mode & 0o777).toBe(0o700)
    for (const left of ['.jsa', '.classes', '.making.jsa', '.making.classes']) writeFileSync(base + left, '')
    writeFileSync(join(dir, 'something-else.jsa'), '')
    expect(classArchive({ dir, ...app })).toEqual({ flags: [`-XX:SharedArchiveFile=${base}.jsa`, '-XX:+VerifySharedSpaces'], make: null })
    expect(readdirSync(dir).sort()).toEqual([`${archiveName(app)}.jsa`, 'something-else.jsa'].sort())
    expect(classArchive({ dir, ...app, options: ['-Xmx4g'] }).make.file).not.toBe(`${base}.jsa`)
    expect(readdirSync(dir)).toEqual(['something-else.jsa'])
  })

  it('gives no flags, and says why, when it can’t be kept: the service starts without one', () => {
    const app = staged()
    const errors = []
    const logError = (...said) => errors.push(said.join(' '))
    const file = join(scratch(), 'a file')
    writeFileSync(file, '')
    const none = { flags: [], make: null }
    expect(classArchive({ dir: join(file, 'classes'), ...app, logError })).toEqual(none)
    rmSync(app.classpath[1])
    expect(classArchive({ dir: scratch(), ...app, logError })).toEqual(none)
    expect(errors).toHaveLength(2)
    // The path separator would name two archives, and the JVM would not start.
    expect(classArchive({ dir: join(scratch(), `a${delimiter}b`), ...staged(), logError })).toEqual(none)
  })

  it('leaves MAIL_JAVA_OPTS class flags of its own: beside these most stop the JVM starting', () => {
    const app = staged()
    for (const flag of ['-XX:SharedArchiveFile=/mine.jsa', '-XX:ArchiveClassesAtExit=/mine.jsa', '-XX:DumpLoadedClassList=/mine', '-XX:AOTCache=/mine.aot', '-XX:AOTMode=off', '-Xshare:off']) {
      expect(classArchive({ dir: scratch(), ...app, options: [...app.options, flag] }).flags, flag).toEqual([])
    }
    // The JVM reads these itself: with -XX:AOTMode=off in one, it wouldn't start beside an archive.
    for (const name of ['JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS']) {
      expect(classArchive({ dir: scratch(), ...app, env: { [name]: '-Dx=y -XX:AOTMode=off' } }).flags, name).toEqual([])
      expect(classArchive({ dir: scratch(), ...app, env: { [name]: '-Dx=y' } }).flags, name).toHaveLength(1)
    }
  })

  it('is for the app’s own runtime: not MAIL_JAVA’s, nor when no folder is given', () => {
    const { root } = staged()
    const command = (env = {}, archiveDir = scratch()) => svc.serviceCommand({ env, roots: [root], port: 6000, parentPid: 42, archiveDir, version: () => 25 })
    const { args, makeArchive: make } = command()
    expect(args[0]).toBe(`-XX:DumpLoadedClassList=${make.list}`)
    // Made with the service's own flags and class path, all of them: the JVM uses it with no others.
    expect(args.slice(1, args.indexOf('-cp'))).toEqual(make.options)
    expect(args[args.indexOf('-cp') + 1]).toBe(make.classpath.join(delimiter))
    // The JVM that makes it writes a crash report where the service's does, not in the working directory.
    expect(svc.serviceCommand({ env: {}, roots: [root], port: 6000, parentPid: 42, archiveDir: scratch(), crashDir: '/logs', version: () => 25 }).makeArchive.options[0]).toMatch(/^-XX:ErrorFile=.*logs/)
    expect(command({ JAVA_TOOL_OPTIONS: '-XX:AOTMode=off' }).makeArchive).toBeNull()
    for (const { args, makeArchive: make } of [command({ MAIL_JAVA: '/opt/jdk/bin/java' }), command({}, null)]) {
      expect(make).toBeNull()
      expect(args.some(a => /DumpLoadedClassList|SharedArchiveFile/.test(a))).toBe(false)
    }
  })

  // A java that is a script of the test's own.
  const scripted = body => {
    const app = staged()
    writeFileSync(app.java, `#!/bin/sh\n${body}\n`)
    chmodSync(app.java, 0o755)
    const { make } = classArchive({ dir: scratch(), ...app })
    writeFileSync(make.list, 'java/lang/Object id: 0\njava/lang/Str')
    const said = []
    return { make, said, log: { log: (...s) => said.push(s.join(' ')), logError: (...s) => said.push('error: ' + s.join(' ')) } }
  }
  const folder = make => readdirSync(join(make.file, '..')).map(f => f.replace(/^service-[0-9a-f]{16}/, '')).sort()
  const posix = it.skipIf(process.platform === 'win32')

  posix('is made from the whole lines listed so far, under another name until it is whole', async () => {
    const { make, said, log } = scripted('for a; do case $a in -XX:SharedClassListFile=*) l=${a#*=};; -XX:SharedArchiveFile=*) f=${a#*=};; esac; done\ncp "$l" "$f"; ls "$(dirname "$f")" > "$0.saw"')
    expect(await makeArchive(make, log).done).toBe(true)
    expect(readFileSync(make.file, 'utf8')).toBe('java/lang/Object id: 0\n')
    expect(readFileSync(`${make.java}.saw`, 'utf8')).not.toMatch(/[0-9a-f]{16}\.jsa/)
    expect(folder(make)).toEqual(['.classes', '.jsa'])
    expect(said).toEqual([expect.stringMatching(/^The service's class archive made in \d+ ms/)])
  })

  posix('leaves nothing behind when the JVM fails, takes too long or isn’t there, and says so', async () => {
    const failed = scripted('echo no room; exit 1')
    expect(await makeArchive(failed.make, failed.log).done).toBe(false)
    expect(failed.said).toEqual([expect.stringMatching(/^error: .*java ended with 1: no room$/)])
    const slow = scripted('exec sleep 60')
    expect(await makeArchive(slow.make, { ...slow.log, timeoutMs: 50 }).done).toBe(false)
    expect(slow.said).toEqual([expect.stringMatching(/SIGKILL/)])
    const gone = scripted('')
    rmSync(gone.make.java)
    expect(await makeArchive(gone.make, gone.log).done).toBe(false)
    expect(gone.said).toEqual([expect.stringMatching(/ENOENT/)])
    for (const { make } of [failed, slow, gone]) expect(folder(make)).toEqual(['.classes'])
  })

  posix('stops at quit without a word', async () => {
    const { make, said, log } = scripted('exec sleep 60')
    const making = makeArchive(make, log)
    making.stop()
    expect(await making.done).toBe(false)
    expect(said).toEqual([])
    expect(folder(make)).toEqual(['.classes'])
  })

  // With the service staged (npm run service:build; every release builds and tests it on each platform).
  const service = fileURLToPath(new URL('./service', import.meta.url))
  const java = join(service, 'jre', 'bin', process.platform === 'win32' ? 'java.exe' : 'java')
  it.skipIf(!existsSync(java))(
    'the staged runtime makes it, uses it next, and passes over a damaged one',
    async () => {
      const app = { dir: scratch(), java, classpath: [join(service, 'parent-watch.jar')], options: [...svc.jvmOptions({ env: {}, version: 25 }), '--enable-native-access=ALL-UNNAMED'] }
      // MailParentWatch, told of a process that has gone, says so and stops: a class of the app's own.
      const run = (...more) => {
        const { flags, make } = classArchive(app)
        const ran = spawnSync(java, [...flags, ...app.options, ...more, '-cp', app.classpath[0], 'MailParentWatch'], { encoding: 'utf8', env: { ...process.env, MAIL_PARENT_PID: '999999999' } })
        return { ...ran, make }
      }
      const first = run()
      expect(first.stderr).toContain('has gone already')
      const errors = []
      expect(await makeArchive(first.make, { logError: (...said) => errors.push(said.join(' ')) }).done, errors.join()).toBe(true)
      const mapped = () => run('-Xlog:class+load').stdout.split('\n').find(l => / MailParentWatch /.test(l))
      expect(mapped()).toContain('shared objects file')
      const damaged = readFileSync(first.make.file)
      damaged.fill(0, damaged.length >> 1)
      rmSync(first.make.file)
      writeFileSync(first.make.file, damaged)
      expect(mapped()).not.toContain('shared objects file')
      expect(run().status).toBe(first.status)
    },
    120_000,
  )
})
