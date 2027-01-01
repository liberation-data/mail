import { spawn } from 'node:child_process'
import { existsSync, mkdtempSync, mkdirSync, openSync, closeSync, readFileSync, statSync, symlinkSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { delimiter, join } from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import svc from './service.cjs'

const { MICROSOFT_CLIENT_FILE, OAUTH_CLIENT_FILE, exitedBeforeAnswer, findRunning, freePort, holders, installDistJars, javaVersion, jvmOptions, mailCommand, outputTail, paths, refusedIn, serviceCommand, serviceReady, serviceStatus, signInFromAccounts, signInPage, signInQuestion, stopChild, stopRequest, waitForService } = svc

const scratch = () => mkdtempSync(join(tmpdir(), 'mail-electron-'))

let server = null
afterEach(async () => {
  server?.closeAllConnections()
  if (server) await new Promise(resolve => server.close(resolve))
  server = null
})
const listen = handler =>
  new Promise(resolve => {
    server = createServer(handler)
    server.listen(0, '127.0.0.1', () => resolve(`http://127.0.0.1:${server.address().port}`))
  })
const STATUS = { account: null, running: false, stored: null, lastError: null }
const asked = []
const mailService = (status = STATUS) => (req, res) => {
  asked.push(req.url)
  if (req.url.split('?')[0] === '/api/sync/status') {
    res.setHeader('content-type', 'application/json')
    res.end(JSON.stringify(status))
  } else if (req.url === '/api/ready') {
    res.setHeader('content-type', 'application/json')
    res.end(JSON.stringify({ service: 'mail', ready: true }))
  } else {
    res.statusCode = 404
    res.end()
  }
}

describe('paths', () => {
  it('are the service’s defaults, or MAIL_DB and MAIL_TOKEN', () => {
    expect(paths({}, '/home/me')).toEqual({ db: '/home/me/.local/share/mail/mail.db', token: '/home/me/.config/mail/token.json' })
    expect(paths({ MAIL_DB: '/x/m.db', MAIL_TOKEN: '/y/t.json' }, '/home/me')).toEqual({ db: '/x/m.db', token: '/y/t.json' })
  })
})

describe('the home folder (#642)', () => {
  const info = homedir => () => ({ homedir })

  it('is HOME’s, or the account’s own where HOME is no full path', () => {
    expect(svc.homeFolder('/tmp/other', '/home/me')).toBe('/tmp/other')
    expect(svc.homeFolder('', '/home/me')).toBe('/home/me')
    expect(svc.homeFolder('here', '/home/me')).toBe('/home/me')
    expect(svc.homeFolder('/home/me/', '/home/me')).toBe('/home/me')
    expect(svc.accountHome(info('/home/me'))).toBe('/home/me')
    expect(svc.accountHome(() => { throw new Error('no such user') })).toBeNull()
  })

  it('finds mail left in the account’s own, and says how to open it', () => {
    const dir = scratch()
    const [home, account] = [join(dir, 'other'), join(dir, 'me')]
    const at = { env: {}, home, account }
    expect(svc.mailElsewhere([], at)).toBeNull()
    const { db } = paths({}, account)
    mkdirSync(join(db, '..'), { recursive: true })
    writeFileSync(db, '')
    expect(svc.mailElsewhere([], at)).toEqual({ db, home })
    // The new store, made by the service at its first start, has no account yet: still said.
    mkdirSync(join(paths({}, home).db, '..'), { recursive: true })
    writeFileSync(paths({}, home).db, '')
    expect(svc.mailElsewhere([], at)).toEqual({ db, home })
    expect(svc.mailElsewhere([{ email: 'ada@example.org', state: 'signed-in' }], at)).toBeNull()
    expect(svc.mailElsewhere([], { ...at, env: { MAIL_DB: '/x/mail.db' } })).toBeNull()
    expect(svc.mailElsewhere([], { ...at, home: account })).toBeNull()
    const link = join(dir, 'link')
    symlinkSync(account, link)
    expect(svc.mailElsewhere([], { ...at, home: link })).toBeNull()
    expect(svc.mailElsewhere(undefined, at)).toBeNull()
    expect(svc.elsewhereNotice({ db: '/home/me/.local/share/mail/mail.db', home: '/tmp/other' }).detail)
      .toBe('Mail was started with /tmp/other as its home folder, where no account is signed in yet. There is also mail in /home/me/.local/share/mail/mail.db.\n\nTo open that mail, quit Mail and start it with MAIL_DB set to /home/me/.local/share/mail/mail.db.')
  })
})

const refusedAda = { email: 'ada@example.org', provider: 'gmail', state: 'refused' }

describe('signInFromAccounts', () => {
  it('is signed in with any account that gets mail, one refused for sending only too', () => {
    expect(signInFromAccounts([{ email: 'a@example.org', state: 'send-refused' }])).toEqual({ state: 'signed-in', reason: null, refused: [] })
    expect(signInFromAccounts([{ email: 'a@example.org', state: 'signed-in' }, { email: 'b@example.org', state: 'signed-out' }]).state).toBe('signed-in')
  })

  it('is expired with an account the service says is refused, whatever the others are, and names it', () => {
    const { state, refused } = signInFromAccounts([{ email: 'b@example.org', state: 'signed-in' }, refusedAda])
    expect(state).toBe('expired')
    expect(refused).toEqual([{ email: 'ada@example.org', provider: 'gmail' }])
  })

  it('says which of two accounts at one address is refused (#840)', () => {
    const ada = { email: 'ada@example.org', state: 'refused' }
    const { refused } = signInFromAccounts([{ ...ada, state: 'signed-in' }, { ...ada, provider: 'microsoft' }, { email: 'b@example.org', state: 'refused' }])
    expect(refused).toEqual([{ email: 'ada@example.org', provider: 'microsoft', shown: 'ada@example.org (Outlook)' }, { email: 'b@example.org', provider: 'gmail' }])
    expect(signInQuestion(refused.slice(0, 1)).message).toBe('Sign in to ada@example.org (Outlook) again')
    const both = signInFromAccounts([ada, { ...ada, provider: 'imap', service: 'zoho' }]).refused
    expect(signInQuestion(both).detail).toContain('for ada@example.org (Gmail) and ada@example.org (Zoho Mail), as')
  })

  it('is signed out with none, or only signed-out ones', () => {
    for (const none of [[], undefined, [{ email: 'a@example.org', state: 'signed-out' }]]) expect(signInFromAccounts(none).state).toBe('signed-out')
  })
})

describe('signInPage', () => {
  it('opens only the provider’s own sign-in page, over HTTPS', () => {
    expect(signInPage('https://accounts.google.com/o/oauth2/v2/auth?x=1', 'google')).toBe('https://accounts.google.com/o/oauth2/v2/auth?x=1')
    expect(signInPage('https://login.microsoftonline.com/common/oauth2/v2.0/authorize?x=1', 'microsoft')).toBe('https://login.microsoftonline.com/common/oauth2/v2.0/authorize?x=1')
    // Another provider's page, a look-alike, plain HTTP, or nothing a URL: not opened.
    expect(signInPage('https://login.microsoftonline.com/common/oauth2/v2.0/authorize', 'google')).toBeNull()
    expect(signInPage('https://accounts.google.com/o/oauth2/v2/auth', 'microsoft')).toBeNull()
    expect(signInPage('https://login.microsoftonline.com.example.org/authorize', 'microsoft')).toBeNull()
    expect(signInPage('http://login.microsoftonline.com/common/oauth2/v2.0/authorize', 'microsoft')).toBeNull()
    expect(signInPage('not a url', 'microsoft')).toBeNull()
    expect(signInPage(undefined, 'google')).toBeNull()
  })
})

describe('refusedIn', () => {
  it('reads the accounts’ states, never an error’s words', () => {
    const lastError = 'IllegalStateException: Refreshing the OAuth token failed: HTTP 503'
    expect(refusedIn({ lastError, accounts: [{ account: 'Ada@example.org', state: 'signed-in', lastError }, { account: null, state: null }] })).toEqual([])
    expect(refusedIn({ accounts: [{ account: 'Ada@example.org', state: 'refused' }, { account: 'b@example.org', state: 'send-refused' }] })).toEqual(['ada@example.org'])
  })

  it('is null from a service from before it said them', () => {
    expect(refusedIn({ lastError: 'invalid_grant', accounts: [{ account: 'ada@example.org', lastError: 'invalid_grant' }] })).toBeNull()
    expect(refusedIn({ lastError: null })).toBeNull()
  })
})

describe('signInQuestion', () => {
  it('names the account and whose server turned it away, and leads to Settings', () => {
    expect(signInQuestion([refusedAda])).toEqual({
      type: 'info',
      message: 'Sign in to ada@example.org again',
      detail: 'Gmail no longer accepts Mail’s sign-in, so no new mail comes in. The mail already on this computer is still shown.\n\nChoose Sign in again under this account in Settings › Accounts.',
      buttons: ['Open Settings', 'Not now'],
      defaultId: 0,
      cancelId: 1,
    })
    expect(signInQuestion([{ ...refusedAda, provider: 'imap' }]).detail).toMatch(/^Its server turned down Mail’s password, so no new mail comes in\./)
    expect(signInQuestion([{ ...refusedAda, provider: 'microsoft' }]).detail).toMatch(/^Microsoft no longer accepts Mail’s sign-in, so no new mail comes in\./)
  })

  it('says one from GNOME is signed in to again there', () => {
    const { refused } = signInFromAccounts([{ email: 'bo@example.net', state: 'refused', provider: 'imap', gnome: true }])
    expect(signInQuestion(refused).detail).toBe('Its server turned down the password GNOME has, so no new mail comes in. The mail already on this computer is still shown.\n\nSign in to it again in GNOME’s Settings, under Online Accounts.')
    expect(signInQuestion([refusedAda, ...refused]).detail).toMatch(/Settings › Accounts says under each account how to sign in again\.$/)
  })

  it('asks once for several', () => {
    const { message, detail } = signInQuestion([refusedAda, { email: 'b@example.org', provider: 'imap' }])
    expect(message).toBe('Sign in to 2 accounts again')
    expect(detail).toBe('No new mail comes in for ada@example.org and b@example.org, as their servers no longer accept Mail’s sign-in. The mail already on this computer is still shown.\n\nChoose Sign in again under each account in Settings › Accounts.')
  })
})

describe('mailCommand', () => {
  it('reads serve and its port from the service’s command lines, as the app, installDist or a terminal start it', () => {
    expect(mailCommand(['java', '-cp', 'x', 'org.liberationdata.mail.MainKt', 'serve', '--port', '5300'])).toEqual({ command: 'serve', port: 5300 })
    expect(mailCommand(['java', '-cp', 'x', 'MailParentWatch', 'serve', '--port', '5301', '--no-sync'])).toEqual({ command: 'serve', port: 5301 })
    expect(mailCommand(['java', 'org.liberationdata.mail.MainKt'])).toEqual({ command: 'serve', port: 5198 })
    expect(mailCommand(['/bin/sh', '/home/me/mail/service/build/install/mail-service/bin/mail-service', 'sync'])).toEqual({ command: 'sync', port: null })
    expect(mailCommand(['sqlite3', 'mail.db'])).toBeNull()
    expect(mailCommand(null)).toBeNull()
  })
})

describe('installDistJars', () => {
  it('are the launcher’s CLASSPATH, in order', () => {
    const script = '#!/bin/sh\nCLASSPATH=$APP_HOME/lib/mail-service.jar:$APP_HOME/lib/drivine4j-12.0.0.jar\nexec java\n'
    expect(installDistJars(script)).toEqual(['mail-service.jar', 'drivine4j-12.0.0.jar'])
  })
})

describe('serviceCommand', () => {
  it('runs the staged service under MailParentWatch with the app’s own Java, told the app’s pid, on 127.0.0.1:port', () => {
    const root = scratch()
    mkdirSync(join(root, 'service', 'lib'), { recursive: true })
    mkdirSync(join(root, 'service', 'jre', 'bin'), { recursive: true })
    writeFileSync(join(root, 'service', 'classpath.txt'), 'mail-service.jar\ndrivine4j.jar\n')
    writeFileSync(join(root, 'service', 'jre', 'bin', 'java'), '')
    const { command, args, env } = serviceCommand({ env: { MAIL_DB: '/x.db' }, roots: [root], port: 6000, parentPid: 42 })
    expect(command).toBe(join(root, 'service', 'jre', 'bin', 'java'))
    const cp = args[args.indexOf('-cp') + 1].split(delimiter)
    expect(cp).toEqual([join(root, 'service', 'lib', 'mail-service.jar'), join(root, 'service', 'lib', 'drivine4j.jar'), join(root, 'service', 'parent-watch.jar')])
    expect(args.slice(args.indexOf('-cp') + 2)).toEqual(['MailParentWatch', 'serve', '--port', '6000'])
    expect(env).toMatchObject({ MAIL_DB: '/x.db', MAIL_PARENT_PID: '42' })
    expect(env.MAIL_SERVICE_SECRET).toBeUndefined()
    // The run's secret goes to the service it starts, for its sends.
    expect(serviceCommand({ env: {}, roots: [root], port: 6000, parentPid: 42, secret: 'abc' }).env.MAIL_SERVICE_SECRET).toBe('abc')
  })

  it('passes the installer’s own OAuth client to the service when the staged service has one (#40)', () => {
    const root = scratch()
    mkdirSync(join(root, 'service', 'lib'), { recursive: true })
    writeFileSync(join(root, 'service', 'classpath.txt'), 'mail-service.jar\n')
    const bundled = env => serviceCommand({ env, roots: [root], port: 6000, parentPid: 42, version: () => 25 }).env
    // None staged (a dry run without the secret, or a build from source): nothing passed.
    expect(bundled({}).MAIL_BUNDLED_OAUTH_CLIENT).toBeUndefined()
    // The variable is the app's own: one from the app's environment never reaches the service.
    expect(bundled({ MAIL_BUNDLED_OAUTH_CLIENT: '/elsewhere.json' }).MAIL_BUNDLED_OAUTH_CLIENT).toBeUndefined()
    writeFileSync(join(root, 'service', OAUTH_CLIENT_FILE), '{"installed":{"client_id":"made-up.apps.googleusercontent.com","client_secret":"made-up"}}')
    expect(bundled({}).MAIL_BUNDLED_OAUTH_CLIENT).toBe(join(root, 'service', 'oauth-client.json'))
    expect(bundled({ MAIL_BUNDLED_OAUTH_CLIENT: '/elsewhere.json' }).MAIL_BUNDLED_OAUTH_CLIENT).toBe(join(root, 'service', 'oauth-client.json'))
    // A person's own client (MAIL_OAUTH_CLIENT) still goes to the service, which tries it first.
    expect(bundled({ MAIL_OAUTH_CLIENT: '/mine.json' })).toMatchObject({ MAIL_OAUTH_CLIENT: '/mine.json', MAIL_BUNDLED_OAUTH_CLIENT: join(root, 'service', 'oauth-client.json') })
  })

  it('passes the installer’s Microsoft client the same way, and none from outside (#217)', () => {
    const root = scratch()
    mkdirSync(join(root, 'service', 'lib'), { recursive: true })
    writeFileSync(join(root, 'service', 'classpath.txt'), 'mail-service.jar\n')
    const bundled = env => serviceCommand({ env, roots: [root], port: 6000, parentPid: 42, version: () => 25 }).env
    expect(bundled({}).MAIL_BUNDLED_MICROSOFT_CLIENT).toBeUndefined()
    expect(bundled({ MAIL_BUNDLED_MICROSOFT_CLIENT: '/elsewhere.json' }).MAIL_BUNDLED_MICROSOFT_CLIENT).toBeUndefined()
    writeFileSync(join(root, 'service', MICROSOFT_CLIENT_FILE), '{"client_id":"00000000-0000-0000-0000-000000000000"}')
    expect(bundled({}).MAIL_BUNDLED_MICROSOFT_CLIENT).toBe(join(root, 'service', 'microsoft-client.json'))
    expect(bundled({ MAIL_MICROSOFT_CLIENT: '/mine.json' })).toMatchObject({ MAIL_MICROSOFT_CLIENT: '/mine.json', MAIL_BUNDLED_MICROSOFT_CLIENT: join(root, 'service', 'microsoft-client.json') })
  })

  it('keeps an installed app’s sign-ins in the keyring: MAIL_SECRETS=file only from source or in an end-to-end run', () => {
    const root = scratch()
    mkdirSync(join(root, 'service', 'lib'), { recursive: true })
    writeFileSync(join(root, 'service', 'classpath.txt'), 'mail-service.jar\n')
    const secrets = (env, packaged) => serviceCommand({ env, roots: [root], port: 6000, parentPid: 42, packaged, version: () => 25 }).env.MAIL_SECRETS
    expect(secrets({ MAIL_SECRETS: 'file' }, true)).toBeUndefined()
    expect(secrets({ MAIL_SECRETS: 'file', MAIL_E2E: '/tmp/r.json' }, true)).toBe('file')
    expect(secrets({ MAIL_SECRETS: 'file' }, false)).toBe('file')
  })

  it('runs the service from source with MailParentWatch as a source file, --no-sync when asked, and MAIL_JAVA first', () => {
    const root = scratch()
    const dist = join(root, 'service', 'build', 'install', 'mail-service')
    mkdirSync(join(dist, 'bin'), { recursive: true })
    mkdirSync(join(root, 'electron'))
    writeFileSync(join(dist, 'bin', 'mail-service'), 'CLASSPATH=$APP_HOME/lib/a.jar:$APP_HOME/lib/b.jar\n')
    writeFileSync(join(root, 'electron', 'MailParentWatch.java'), '')
    const { command, args } = serviceCommand({ env: { MAIL_JAVA: '/opt/jdk/bin/java', JAVA_HOME: '/jdk' }, roots: [root], port: 6001, parentPid: 7, sync: false })
    expect(command).toBe('/opt/jdk/bin/java')
    expect(args[args.indexOf('-cp') + 1]).toBe([join(dist, 'lib', 'a.jar'), join(dist, 'lib', 'b.jar')].join(delimiter))
    expect(args.slice(-5)).toEqual([join(root, 'electron', 'MailParentWatch.java'), 'serve', '--port', '6001', '--no-sync'])
  })

  // A staged service whose runtime's release file says Java [release].
  const staged = release => {
    const root = scratch()
    mkdirSync(join(root, 'service', 'lib'), { recursive: true })
    mkdirSync(join(root, 'service', 'jre', 'bin'), { recursive: true })
    writeFileSync(join(root, 'service', 'classpath.txt'), 'mail-service.jar\n')
    writeFileSync(join(root, 'service', 'jre', 'bin', 'java'), '')
    if (release) writeFileSync(join(root, 'service', 'jre', 'release'), `IMPLEMENTOR="Eclipse Adoptium"\nJAVA_VERSION="${release}"\n`)
    return root
  }
  const jvmArgs = args => args.slice(0, args.indexOf('-cp'))

  it('bounds the JVM’s memory and gives unused heap back: -Xmx, G1 with a periodic collection, compact headers on 25', () => {
    const { args } = serviceCommand({ env: {}, roots: [staged('25.0.3')], port: 6000, parentPid: 42, platform: 'darwin', home: '/home/me', account: '/home/me' })
    expect(jvmArgs(args)).toEqual([
      '-XX:+UseG1GC', '-Xms64m', '-Xmx2g', '-XX:G1PeriodicGCInterval=60000', '-XX:MaxHeapFreeRatio=30', '-XX:MinHeapFreeRatio=10',
      '-XX:+UseCompactObjectHeaders', '--enable-native-access=ALL-UNNAMED', '-Djava.awt.headless=true',
    ])
  })

  it('has the JVM give freed native memory back on Linux, where glibc keeps it, and not elsewhere (#485)', () => {
    const on = platform => jvmArgs(serviceCommand({ env: {}, roots: [staged('25')], port: 6000, parentPid: 42, platform }).args)
    expect(on('linux')).toContain('-XX:TrimNativeHeapInterval=60000')
    for (const platform of ['darwin', 'win32']) expect(on(platform).join(' ')).not.toContain('TrimNativeHeap')
  })

  it('leaves compact object headers and the native trim out on a runtime before 25, or one whose version it can’t read', () => {
    for (const release of ['24.0.2', null]) {
      const { args } = serviceCommand({ env: {}, roots: [staged(release)], port: 6000, parentPid: 42, platform: 'linux' })
      expect(args.join(' ')).not.toContain('TrimNativeHeap')
      expect(args).toContain('-Xmx2g')
      expect(args).not.toContain('-XX:+UseCompactObjectHeaders')
    }
  })

  it('tells the service the app’s home folder only where it isn’t the account’s own, before MAIL_JAVA_OPTS (#642)', () => {
    const args = (home, account) => serviceCommand({ env: { MAIL_JAVA_OPTS: '-Dx=1' }, roots: [staged('25')], port: 6000, parentPid: 42, home, account }).args
    expect(args('/home/me', '/home/me').some(a => a.startsWith('-Duser.home'))).toBe(false)
    const other = args('/tmp/an other', '/home/me')
    expect(other).toContain('-Duser.home=/tmp/an other')
    // Where Fornax4j, a Java program too, says where its server is.
    expect(other).toContain('-Dmail.account.home=/home/me')
    expect(other.indexOf('-Duser.home=/tmp/an other')).toBeLessThan(other.indexOf('-Dx=1'))
    expect(args('/home/me', null)).toContain('-Duser.home=/home/me')
    // The account's own by another path: nothing changes.
    const [dir, link] = [scratch(), join(scratch(), 'link')]
    symlinkSync(dir, link)
    expect(args(link, dir).some(a => a.startsWith('-Duser.home'))).toBe(false)
    expect(args(dir, `${dir}/`).some(a => a.startsWith('-Duser.home'))).toBe(false)
  })

  it('adds MAIL_JAVA_OPTS after its own flags, so they win; a collector named there replaces G1', () => {
    const { args } = serviceCommand({ env: { MAIL_JAVA_OPTS: ' -Xmx4g  -XX:-UseCompactObjectHeaders ' }, roots: [staged('25')], port: 6000, parentPid: 42, platform: 'linux' })
    const jvm = jvmArgs(args)
    expect(jvm.slice(jvm.indexOf('-XX:TrimNativeHeapInterval=60000') + 1, jvm.indexOf('--enable-native-access=ALL-UNNAMED'))).toEqual(['-Xmx4g', '-XX:-UseCompactObjectHeaders'])
    expect(jvm.indexOf('-Xmx4g')).toBeGreaterThan(jvm.indexOf('-Xmx2g'))
    expect(jvm).toContain('-XX:+UseG1GC')
    const zgc = jvmOptions({ env: { MAIL_JAVA_OPTS: '-XX:+UseZGC' }, version: 25 })
    expect(zgc).not.toContain('-XX:+UseG1GC')
    expect(zgc.at(-1)).toBe('-XX:+UseZGC')
  })

  it('writes the JVM’s crash report to the crash folder it is given, before MAIL_JAVA_OPTS, and nowhere set without one (#297)', () => {
    const { args } = serviceCommand({ env: { MAIL_JAVA_OPTS: '-XX:ErrorFile=/elsewhere/%p.log' }, roots: [staged('25')], port: 6000, parentPid: 42, crashDir: '/logs' })
    const jvm = jvmArgs(args)
    expect(jvm[0]).toBe(`-XX:ErrorFile=${join('/logs', 'hs_err_pid%p.log')}`)
    expect(jvm.at(-3)).toBe('-XX:ErrorFile=/elsewhere/%p.log')
    expect(jvmArgs(serviceCommand({ env: {}, roots: [staged('25')], port: 6000, parentPid: 42 }).args).some(a => a.startsWith('-XX:ErrorFile'))).toBe(false)
    // A % of the folder's own isn't taken for the pid's.
    expect(jvmArgs(serviceCommand({ env: {}, roots: [staged('25')], port: 6000, parentPid: 42, crashDir: '/100%p' }).args)[0]).toBe(`-XX:ErrorFile=${join('/100%%p', 'hs_err_pid%p.log')}`)
  })

  // The terminal launcher (service/build.gradle.kts, from package.json's mailService.jvm.memory) gets the same flags.
  const launcher = new URL('../service/build/install/mail-service/bin/mail-service', import.meta.url)
  // Only a launcher built since the list and the Gradle script last changed says anything: an older one is stale.
  const fresh = existsSync(launcher) && ['../package.json', '../service/build.gradle.kts']
    .every(f => statSync(new URL(f, import.meta.url)).mtimeMs <= statSync(launcher).mtimeMs)
  it.skipIf(!fresh)('gives the terminal launcher (installDist’s bin/mail-service) the same memory flags', () => {
    const opts = /^DEFAULT_JVM_OPTS='(.*)'$/m.exec(readFileSync(launcher, 'utf8'))[1].match(/"[^"]*"/g).map(s => s.slice(1, -1))
    const memory = jvmOptions({ env: {}, version: 21 }).filter(flag => flag !== '-XX:+UseG1GC')
    expect(opts.slice(0, memory.length)).toEqual(memory)
  })

  it('sets MALLOC_ARENA_MAX=2 on Linux unless it is set already, and not elsewhere', () => {
    const root = staged('25')
    expect(serviceCommand({ env: {}, roots: [root], port: 6000, parentPid: 42, platform: 'linux' }).env.MALLOC_ARENA_MAX).toBe('2')
    expect(serviceCommand({ env: { MALLOC_ARENA_MAX: '4' }, roots: [root], port: 6000, parentPid: 42, platform: 'linux' }).env.MALLOC_ARENA_MAX).toBe('4')
    expect(serviceCommand({ env: {}, roots: [root], port: 6000, parentPid: 42, platform: 'darwin' }).env.MALLOC_ARENA_MAX).toBeUndefined()
  })

  it('says what to do when Java is too old, rather than start it; one whose version it can’t read is tried', () => {
    const command = version => () => serviceCommand({ env: { MAIL_JAVA: '/old/bin/java' }, roots: [staged('25')], port: 6000, parentPid: 42, version: () => version })
    expect(command(17)).toThrow('/old/bin/java is Java 17. Mail needs Java 22 or later. Install it, then try again; or set JAVA_HOME or MAIL_JAVA, then quit and open Mail again.')
    expect(command(21)).toThrow('/old/bin/java is Java 21. Mail needs Java 22 or later.')
    expect(command(22)).not.toThrow()
    expect(command(null)).not.toThrow()
  })

  it('says how to build the service when there is none', () => {
    expect(() => serviceCommand({ env: {}, roots: [scratch()], port: 1, parentPid: 1 })).toThrow(/service:build/)
  })
})

describe('javaVersion', () => {
  it('is the feature version in the release file of the runtime java is in, a bare java looked for on PATH', () => {
    const jdk = scratch()
    mkdirSync(join(jdk, 'bin'))
    writeFileSync(join(jdk, 'bin', 'java'), '')
    writeFileSync(join(jdk, 'release'), 'JAVA_VERSION="25.0.3"\n')
    expect(javaVersion(join(jdk, 'bin', 'java'))).toBe(25)
    expect(javaVersion('java', { env: { PATH: [join(scratch(), 'bin'), join(jdk, 'bin')].join(delimiter) } })).toBe(25)
    expect(javaVersion('java', { env: { PATH: '' } })).toBeNull()
    const bare = scratch()
    mkdirSync(join(bare, 'bin'))
    writeFileSync(join(bare, 'bin', 'java'), '')
    // The first java on PATH is the one that runs: one with no release file is not known, whatever comes after it.
    expect(javaVersion('java', { env: { PATH: [join(bare, 'bin'), join(jdk, 'bin')].join(delimiter) } })).toBeNull()
  })
  it('reads the feature version of any JAVA_VERSION, and gives null for a release file it can’t read', () => {
    const at = release => javaVersion('/jdk/bin/java', { realpath: p => p, readFile: () => { if (release instanceof Error) throw release; return release } })
    expect(at('JAVA_VERSION="21"\n')).toBe(21)
    expect(at('JAVA_VERSION="26-ea"\n')).toBe(26)
    expect(at('JAVA_VERSION="1.8.0_402"\n')).toBe(1)
    expect(at('IMPLEMENTOR="x"\n')).toBeNull()
    expect(at(Object.assign(new Error('EACCES'), { code: 'EACCES' }))).toBeNull()
  })
})

describe('freePort', () => {
  it('is a port something can listen on', async () => {
    const port = await freePort()
    expect(port).toBeGreaterThan(0)
    const s = createServer()
    await new Promise((resolve, reject) => s.listen(port, '127.0.0.1', resolve).on('error', reject))
    await new Promise(resolve => s.close(resolve))
  })
})

describe('serviceStatus and waitForService', () => {
  it('waits on the ready check, not the status: a status that counts slowly does not hold the start up', async () => {
    const slow = (req, res) => {
      if (req.url.startsWith('/api/sync/status')) return void setTimeout(() => res.end(JSON.stringify(STATUS)), 3000)
      mailService()(req, res)
    }
    const started = Date.now()
    expect(await waitForService(await listen(slow), { timeoutMs: 2000, intervalMs: 10 })).toMatchObject({ ready: true })
    expect(Date.now() - started).toBeLessThan(1000)
  })

  it('knows a Mail service by its ready check, and nothing else that answers', async () => {
    expect(await serviceReady(await listen(mailService()))).toMatchObject({ service: 'mail' })
    await new Promise(resolve => { server.close(resolve) })
    server = null
    expect(await serviceReady(await listen((_, res) => res.end('{"ready":true}')))).toBeNull()
  })

  it('know a Mail service by its status, and nothing else that answers', async () => {
    expect(await serviceStatus(await listen(mailService()))).toMatchObject({ running: false })
    await new Promise(resolve => { server.close(resolve) })
    server = null
    expect(await serviceStatus(await listen((_, res) => res.end('<html>')))).toBeNull()
  })

  it('asks for the light status, without counts, when told: what the sign-in check reads', async () => {
    asked.length = 0
    const url = await listen(mailService({ ...STATUS, lastSyncAt: '2026-12-18T00:00:00Z' }))
    expect(await serviceStatus(url, 1000, { light: true })).toMatchObject({ running: false, lastSyncAt: '2026-12-18T00:00:00Z' })
    expect(await serviceStatus(url)).toMatchObject({ running: false })
    expect(asked).toEqual(['/api/sync/status?light=1', '/api/sync/status'])
  })

  it('is null, not a wait for ever, when something holds the port and never answers', async () => {
    const url = await listen(() => {})
    const started = Date.now()
    expect(await serviceStatus(url, 100)).toBeNull()
    expect(Date.now() - started).toBeLessThan(1000)
  })

  it('waits for the service, and fails at once when it has stopped', async () => {
    expect(await waitForService(await listen(mailService()), { timeoutMs: 1000, intervalMs: 10 })).toMatchObject({ service: 'mail' })
    const port = await freePort()
    await expect(waitForService(`http://127.0.0.1:${port}`, { timeoutMs: 100, intervalMs: 10 })).rejects.toThrow(/did not answer/)
    const started = Date.now()
    await expect(waitForService(`http://127.0.0.1:${port}`, { timeoutMs: 5000, stopped: () => 'it exited' })).rejects.toThrow('it exited')
    expect(Date.now() - started).toBeLessThan(1000)
  })
})

describe.runIf(process.platform === 'linux')('holders', () => {
  it('finds this process holding a file open, and nobody for a file nobody has open or that isn’t there', async () => {
    const dir = scratch()
    const file = join(dir, 'mail.db')
    writeFileSync(file, '')
    expect(await holders(file)).not.toContain(process.pid)
    const fd = openSync(file, 'r')
    try {
      expect(await holders(file)).toContain(process.pid)
    } finally {
      closeSync(fd)
    }
    expect(await holders(join(dir, 'missing.db'))).toEqual([])
  })
})

describe('outputTail and exitedBeforeAnswer', () => {
  it('keeps the last 40 lines, each at most 500 characters', () => {
    const tail = outputTail()
    for (let i = 1; i <= 45; i++) tail.add(`line ${i}`)
    tail.add('x'.repeat(600))
    const lines = tail.text().split('\n')
    expect(lines).toHaveLength(40)
    expect(lines[0]).toBe('line 7')
    expect(lines.at(-1)).toBe(`${'x'.repeat(500)}…`)
  })

  it('hides email addresses: the error is shown, and may be pasted into a public bug report', () => {
    const tail = outputTail()
    tail.add('12:00:01 Moved the sign-in for jasper.b+mail@example.co.uk from C:\\Users\\j\\.config\\mail\\token.json into the keyring')
    tail.add('java.lang.IllegalStateException: no account Someone@Mail.Example.com')
    expect(tail.text()).toBe('12:00:01 Moved the sign-in for (an address) from C:\\Users\\j\\.config\\mail\\token.json into the keyring\njava.lang.IllegalStateException: no account (an address)')
  })

  it('hides the home folder, as it is often the user’s name', () => {
    const tail = outputTail({ home: 'C:\\Users\\Jane Doe' })
    tail.add('java.io.IOException: Couldn\'t close C:\\Users\\Jane Doe\\.local\\share\\mail to inherited permissions')
    expect(tail.text()).toBe('java.io.IOException: Couldn\'t close ~\\.local\\share\\mail to inherited permissions')
  })

  it('hides the home folder on Windows in any case and either slash, but not a folder it is only the start of', () => {
    const tail = outputTail({ home: 'C:\\Users\\Jane Doe (x)', platform: 'win32' })
    tail.add('at c:\\users\\jane doe (x)\\mail.db and C:/Users/Jane Doe (x)/bodies and C:\\Users\\Jane Doe (x)')
    tail.add('C:\\Users\\Jane Doe (x)2\\mail.db')
    expect(tail.text()).toBe('at ~\\mail.db and ~/bodies and ~\nC:\\Users\\Jane Doe (x)2\\mail.db')
    const linux = outputTail({ home: '/home/jo', platform: 'linux' })
    linux.add('/home/joe/mail.db /home/jo/mail.db /HOME/JO/mail.db')
    expect(linux.text()).toBe('/home/joe/mail.db ~/mail.db /HOME/JO/mail.db')
  })

  it('hides the home folder with doubled separators, as a Java string or a joined path prints it, and a space as %20', () => {
    const tail = outputTail({ home: 'C:\\Users\\Jane Doe', platform: 'win32' })
    tail.add('path "C:\\\\Users\\\\Jane Doe\\\\mail.db" or C:\\Users//Jane Doe\\x or file:///C:/Users/Jane%20Doe/bodies or C:\\Users\\Jane%20Does')
    expect(tail.text()).toBe('path "~\\\\mail.db" or ~\\x or file:///~/bodies or C:\\Users\\Jane%20Does')
    const linux = outputTail({ home: '/home/jo smith', platform: 'linux' })
    linux.add('//home//jo smith/a file:///home/jo%20smith/b /home/jo smithy/c')
    expect(linux.text()).toBe('~/a file:~/b /home/jo smithy/c')
  })

  it('says why the service stopped before it answered, with what it last said, or without when it said nothing', () => {
    expect(exitedBeforeAnswer({ code: 1, signal: null, port: 6000, output: 'Exception in thread "main" java.lang.UnsupportedOperationException' }))
      .toBe('The Mail service exited (code 1) before it answered on port 6000. It said:\nException in thread "main" java.lang.UnsupportedOperationException')
    expect(exitedBeforeAnswer({ code: null, signal: 'SIGKILL', port: 6000, output: '' })).toBe('The Mail service exited (SIGKILL) before it answered on port 6000')
  })

  it('says only that another Mail runs on this mail, when the service was refused the store', () => {
    expect(exitedBeforeAnswer({ code: svc.STORE_IN_USE, signal: null, port: 6000, output: 'Another Mail service is already running on this mail.' }))
      .toBe('Another Mail is already running on this mail. Quit it, then try again.')
    const main = readFileSync(new URL('../service/src/main/kotlin/org/liberationdata/mail/Main.kt', import.meta.url), 'utf8')
    expect(main).toContain(`private const val STORE_IN_USE = ${svc.STORE_IN_USE}\n`)
  })

  it('says first what to do when another program holds the database', () => {
    const output = 'Exception in thread "main" org.sqlite.SQLiteException: [SQLITE_BUSY] The database file is locked (database is locked)'
    expect(exitedBeforeAnswer({ code: 1, signal: null, port: 6000, output }))
      .toBe(`Another program is using Mail’s database. Close it, then try again.\nThe Mail service exited (code 1) before it answered on port 6000. It said:\n${output}`)
  })

  it('puts a service’s last output in the error the wait fails with, as main.cjs wires them', async () => {
    const port = await freePort()
    const child = spawn(process.execPath, ['-e', 'console.log("Starting"); console.error("Exception in thread \\"main\\" java.lang.UnsupportedOperationException\\n\\tat java.base/java.nio.file.Files.setPosixFilePermissions(Unknown Source)"); process.exit(1)'], { stdio: ['ignore', 'pipe', 'pipe'] })
    const tail = outputTail()
    for (const stream of [child.stdout, child.stderr]) {
      stream.setEncoding('utf8')
      stream.on('data', chunk => chunk.split(/\r?\n/).filter(Boolean).forEach(tail.add))
    }
    let ended = null
    let closed = false
    child.on('exit', (code, signal) => (ended = { code, signal }))
    child.on('close', () => (closed = true))
    const stopped = () => (ended && closed ? exitedBeforeAnswer({ ...ended, port, output: tail.text() }) : null)
    const error = await waitForService(`http://127.0.0.1:${port}`, { timeoutMs: 10000, intervalMs: 10, stopped }).catch(e => e)
    expect(error.message).toMatch(/^The Mail service exited \(code 1\) before it answered on port \d+\. It said:\n/)
    expect(error.message).toContain('Starting')
    expect(error.message).toContain('at java.base/java.nio.file.Files.setPosixFilePermissions')
  })
})

describe('findRunning', () => {
  const lines = { 10: ['sqlite3', 'mail.db'], 11: ['java', 'org.liberationdata.mail.MainKt', 'sync'] }

  it('reuses a serve that answers on the database', async () => {
    const url = await listen(mailService({ ...STATUS, lastError: null }))
    const port = Number(new URL(url).port)
    const found = await findRunning('/x/mail.db', {
      find: async () => [10, 12],
      argsOf: async pid => (pid === 12 ? ['java', 'org.liberationdata.mail.MainKt', 'serve', '--port', String(port)] : lines[pid]),
    })
    expect(found.reuse).toMatchObject({ pid: 12, url })
  })

  it('reuses a serve whose status counts slowly, by its ready check; and an older serve with no ready check, by its status', async () => {
    const slow = (req, res) => {
      if (req.url.startsWith('/api/sync/status')) return // counts for longer than any ask waits
      mailService()(req, res)
    }
    const serve = port => async () => ['java', 'org.liberationdata.mail.MainKt', 'serve', '--port', String(port)]
    let url = await listen(slow)
    const started = Date.now()
    expect((await findRunning('/x/mail.db', { find: async () => [12], argsOf: serve(new URL(url).port) })).reuse).toMatchObject({ pid: 12, url })
    expect(Date.now() - started).toBeLessThan(3000)
    server.closeAllConnections()
    await new Promise(resolve => { server.close(resolve) })
    const older = (req, res) => (req.url === '/api/ready' ? ((res.statusCode = 404), res.end()) : mailService()(req, res))
    url = await listen(older)
    expect((await findRunning('/x/mail.db', { find: async () => [12], argsOf: serve(new URL(url).port) })).reuse).toMatchObject({ pid: 12, url, status: { running: false } })
  })

  it('refuses a process that is not Mail, whether it answers /api/ready with 404 or with another shape', async () => {
    for (const handler of [(_, res) => ((res.statusCode = 404), res.end()), (req, res) => res.end('{"ready":true,"running":true}')]) {
      const url = await listen(handler)
      const serve = async () => ['java', 'org.liberationdata.mail.MainKt', 'serve', '--port', String(new URL(url).port)]
      expect(await findRunning('/x/mail.db', { find: async () => [12], argsOf: serve })).toEqual({ busy: { pid: 12, command: 'serve' } })
      server.closeAllConnections()
      await new Promise(resolve => { server.close(resolve) })
      server = null
    }
  })

  it('says busy for a sync (or a serve that doesn’t answer), so the app’s own service doesn’t sync too', async () => {
    const port = await freePort()
    expect(await findRunning('/x/mail.db', { find: async () => [10, 11], argsOf: async pid => lines[pid] })).toEqual({ busy: { pid: 11, command: 'sync' } })
    expect(await findRunning('/x/mail.db', { find: async () => [13], argsOf: async () => ['java', 'org.liberationdata.mail.MainKt', 'serve', '--port', String(port)] }))
      .toEqual({ busy: { pid: 13, command: 'serve' } })
  })

  it('is nothing when only other programs, or this one, have the file', async () => {
    expect(await findRunning('/x/mail.db', { find: async () => [10, process.pid], argsOf: async pid => lines[pid] ?? ['java', 'org.liberationdata.mail.MainKt'] })).toEqual({})
  })
})

describe('stopChild', () => {
  const child = (script, stdin = 'ignore') => {
    const c = spawn(process.execPath, ['-e', script], { stdio: [stdin, 'pipe', 'inherit'] })
    return new Promise(resolve => c.stdout.once('data', () => resolve(c)))
  }

  it('stops a process with SIGTERM', async () => {
    const c = await child("process.stdout.write('up'); setInterval(() => {}, 1000)")
    await stopChild(c, { graceMs: 2000 })
    expect(c.signalCode).toBe('SIGTERM')
  })

  it('kills one that ignores SIGTERM once the grace is up', async () => {
    const c = await child("process.on('SIGTERM', () => {}); process.stdout.write('up'); setInterval(() => {}, 1000)")
    await stopChild(c, { graceMs: 200 })
    expect(c.signalCode).toBe('SIGKILL')
  })

  it('is done at once for no process, or one that has exited', async () => {
    await stopChild(null)
    const c = await child("process.stdout.write('up')")
    await new Promise(resolve => c.once('exit', resolve))
    await stopChild(c)
  })

  // Windows, where SIGTERM ends a process outright (#483).
  it('lets one it can ask stop by itself, with no signal', async () => {
    const c = await child("process.stdin.once('data', () => process.exit(7)); process.stdout.write('up')", 'pipe')
    await stopChild(c, { graceMs: 5000, ask: async () => c.stdin.write('stop') })
    expect([c.exitCode, c.signalCode]).toEqual([7, null])
  })

  it('ends one that can’t be asked, and one that was asked and stays', async () => {
    const deaf = await child("process.stdout.write('up'); setInterval(() => {}, 1000)")
    await stopChild(deaf, { graceMs: 30000, ask: () => Promise.reject(new Error('refused')) })
    expect(deaf.signalCode).toBe('SIGTERM')
    const stays = await child("process.stdout.write('up'); setInterval(() => {}, 1000)")
    await stopChild(stays, { graceMs: 200, ask: async () => {} })
    expect(stays.signalCode).toBe('SIGKILL')
  })
})

describe('stopRequest', () => {
  it('asks the service on Windows, with this run’s secret', async () => {
    const got = []
    const logged = []
    let status = 202
    const url = await listen((req, res) => {
      got.push([req.method, req.url, req.headers['x-mail-secret']])
      res.statusCode = status
      res.end('{}')
    })
    const ask = stopRequest({ platform: 'win32', url, secret: 's3', log: (...said) => logged.push(said.join(' ')) })
    await ask()
    expect(logged).toEqual([])
    expect(got).toEqual([['POST', '/api/stop', 's3']])
    status = 403
    await expect(ask()).rejects.toThrow('403')
    expect(logged).toEqual(['The Mail service did not take the request to stop: it answered 403'])
  })

  it('is nothing elsewhere, where SIGTERM does it, or with no service answering yet', () => {
    expect(stopRequest({ platform: 'linux', url: 'http://127.0.0.1:1', secret: 's' })).toBeNull()
    expect(stopRequest({ platform: 'darwin', url: 'http://127.0.0.1:1', secret: 's' })).toBeNull()
    expect(stopRequest({ platform: 'win32', url: null, secret: 's' })).toBeNull()
  })
})
