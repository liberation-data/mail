#!/usr/bin/env node
// The desktop app end to end, with its windows never on the person's screen: on Linux on an Xvfb screen of its own
// (xvfb-run.mjs: X11, never the Wayland session it was started from), and refused without Xvfb; elsewhere in the
// background (MAIL_TEST_WINDOWS).
// Never the real mailbox: a database, token and OAuth client path in a temp folder, so no account is signed in and
// nothing goes to Gmail.
//
//   1. the app starts its own service, its splash showing before the service answers (#51, #57) and Mail's window only
//      after, the splash then closed; the page loads in service mode and reaches it through mail-app://mail/api, the
//      window is titled by the page, and quitting leaves no JVM;
//   2. with a Mail service already serving that database, the app uses it, and leaves it running at quit;
//   3. with Mail's own OAuth client bundled (#40, release.yml writes service/oauth-client.json), the service it starts
//      signs in with that one, when no MAIL_OAUTH_CLIENT is set and the home folder has no client of the person's own
//      (a temp one: the JVM's user.home). Skipped, saying so, when none was bundled (a branch's dry run, a build from
//      source); MAIL_OAUTH_CLIENT_BUNDLED=true (release.yml, when it bundled one) makes it a failure instead. Nothing
//      signs in, and the client is never printed: the service logs only which file it uses;
//   4. a start that fails says so in the splash, and Try again (#56) starts Mail there: again without Java, then with it,
//      one service and one window however often it is pressed. On Linux, from source, driven over DevTools, as a run
//      with MAIL_E2E shows no failure;
//   5. Mail's page dies, for real, and is loaded again (#167), on Linux from source: e2e-page-dies.mjs;
//   5b. what the page keeps on the disk, and signing out leaving nothing of the account in localStorage's files (#814):
//      e2e-page-storage.mjs;
//   6. Restart to update (#20), with a made-up updater, a message being sent and a draft open: e2e-updates.mjs;
//   7. how much memory Mail's own processes use, idle and after a session, within its budget (#180): e2e-memory.mjs.
//
//   npm run electron:test                 (needs npm run build:electron and npm run service:build first)
//   MAIL_E2E_SHOTS=<dir>                  also keeps a picture of each run's window there, and of its splash
//   MAIL_E2E_APP=<executable>             a packaged app instead (release/linux-unpacked/liberation-mail, …/MacOS/Liberation
//                                         Mail, win-unpacked/Liberation Mail.exe): its own service and runtime, run 1 only
//   MAIL_E2E_VERSION=<x.y.z>              and the version it must say it is (a release build's tag)
//   MAIL_E2E_TIMEOUT_MS=<ms>              how long a run may take before it is killed, with all it started (120000)
//   MAIL_E2E_DIR=<dir>                    where each run's temp folder (its store) is made, and left, rather than a folder
//                                         of this script's own in the OS's temp folder, removed as it exits (test-temp.mjs,
//                                         #305), which the app and services take as their temp folder too: on Windows one outside the profile (the runner's temp, D:\a\_temp), whose
//                                         access list the service must replace with the running user's alone (OwnerOnly.kt)
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, realpathSync, statSync, symlinkSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir, userInfo } from 'node:os'
import { dirname, join } from 'node:path'
import assert from 'node:assert/strict'
import { chromium } from '../test/thisComputerOnly.cjs'
import { pageDies } from './e2e-page-dies.mjs'
import { pageStorage } from './e2e-page-storage.mjs'
import { e2eFolder } from './test-temp.mjs'
import { XVFB_RUN } from './xvfb-run.mjs'
import { restartsToUpdate } from './e2e-updates.mjs'
import { memory } from './e2e-memory.mjs'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const root = join(import.meta.dirname, '..')
const packaged = process.env.MAIL_E2E_APP || null
const electron = packaged ?? require('electron')

if (packaged && !existsSync(packaged)) throw new Error(`No packaged app at ${packaged}`)
if (!packaged && !existsSync(join(root, 'electron', 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
const linux = process.platform === 'linux'
if (linux && spawnSync('which', ['Xvfb']).status !== 0) {
  throw new Error('Xvfb is needed, so the app’s window never opens on the screen (dnf install xorg-x11-server-Xvfb)')
}

const windows = process.platform === 'win32'
const base = e2eFolder()

/** On Windows, the user this runs as, as the service finds it (OwnerOnly.runningUser) and Get-Acl names it: DOMAIN\name. */
const runningUser = windows ? `${process.env.USERDOMAIN}\\${process.env.USERNAME}` : null
const same = (a, b) => a.toLowerCase() === b.toLowerCase()

/**
 * On Windows, makes the store folder as Mail run as administrator once would have left it: owned by the Administrators
 * group, and its list theirs and the user's, closed to inheritance, with a file made in it. The service must make it
 * the running user's alone (OwnerOnly.kt), not its owner's, which would shut the user out of their own mail.
 */
function madeAsAdministrator(store) {
  const icacls = (...args) => {
    const r = spawnSync('icacls', [store, ...args], { encoding: 'utf8' })
    assert.equal(r.status, 0, `icacls ${args.join(' ')}: ${r.stdout}${r.stderr}`)
  }
  icacls('/inheritance:r', '/grant:r', '*S-1-5-32-544:(OI)(CI)F', `${runningUser}:(OI)(CI)F`)
  icacls('/setowner', '*S-1-5-32-544')
  writeFileSync(join(store, 'left-by-admin.txt'), 'x')
  console.log(`made ${store} as Mail run as administrator would:\n${spawnSync('icacls', [store], { encoding: 'utf8' }).stdout.trim()}`)
}

/**
 * On Windows, the store folder's access list as the service left it (OwnerOnly.kt), read with icacls (shown in the log)
 * and PowerShell's Get-Acl: one entry, the running user's, full control, passed to what is made in it, set on the
 * folder itself rather than inherited, and the folder closed to inheritance (SE_DACL_PROTECTED) and the user's own. Its
 * bodies/ folder has nobody else either.
 */
function checkOwnerOnly(store) {
  const icacls = spawnSync('icacls', [store], { encoding: 'utf8' })
  console.log(`icacls ${store}:\n${icacls.stdout.trim()}`)
  assert.equal(icacls.status, 0, icacls.stderr)
  const read = path => {
    const script = '$a = Get-Acl -LiteralPath $env:MAIL_E2E_ACL; [pscustomobject]@{ owner = $a.Owner; protected = $a.AreAccessRulesProtected; ' +
      'rules = @($a.Access | ForEach-Object { [pscustomobject]@{ who = $_.IdentityReference.Value; inherited = $_.IsInherited; ' +
      'type = "$($_.AccessControlType)"; rights = "$($_.FileSystemRights)"; flags = "$($_.InheritanceFlags)" } }) } | ConvertTo-Json -Depth 4'
    const ps = spawnSync('powershell.exe', ['-NoProfile', '-NonInteractive', '-Command', script], { env: { ...process.env, MAIL_E2E_ACL: path }, encoding: 'utf8' })
    assert.equal(ps.status, 0, ps.stderr)
    return JSON.parse(ps.stdout)
  }
  const acl = read(store)
  console.log(`Get-Acl ${store}: ${JSON.stringify(acl)}`)
  assert.equal(acl.protected, true, 'the store folder is closed to inheritance')
  assert.ok(same(acl.owner, runningUser), `the store folder is the running user's own (${runningUser}), not ${acl.owner}`)
  assert.equal(acl.rules.length, 1, 'the store folder has one entry')
  assert.ok(same(acl.rules[0].who, runningUser), `the store folder lets the running user (${runningUser}) alone in, not ${acl.rules[0].who}`)
  assert.deepEqual({ ...acl.rules[0], who: runningUser }, { who: runningUser, inherited: false, type: 'Allow', rights: 'FullControl', flags: 'ContainerInherit, ObjectInherit' },
    'full control, set on it, passed to what is made in it')
  assert.doesNotMatch(icacls.stdout, /Administrators/, 'the Administrators group it was made for is gone')
  assert.doesNotMatch(icacls.stdout, /\(I\)|Everyone|Authenticated Users|BUILTIN\\Users/, 'no inherited entry, and nobody else')
  const bodies = read(join(store, 'bodies'))
  assert.deepEqual([...new Set(bodies.rules.map(r => r.who.toLowerCase()))], [runningUser.toLowerCase()], 'what is made in it lets the user alone in too')
  // A file made in it before: Windows passes the folder's new list down only when it is set through SetNamedSecurityInfo.
  const left = spawnSync('icacls', [join(store, 'left-by-admin.txt')], { encoding: 'utf8' })
  console.log(`icacls of a file made in it before (not checked):\n${left.stdout.trim()}`)
}

/** SIGKILLs a run's whole process group (spawned detached); on Windows its process tree. Quiet once it's gone. */
function killTree(child) {
  if (windows) {
    if (child.exitCode === null && child.signalCode === null) spawnSync('taskkill', ['/pid', String(child.pid), '/T', '/F'], { stdio: 'ignore' })
    return
  }
  try {
    process.kill(-child.pid, 'SIGKILL')
  } catch {
    // The group is gone already.
  }
}

const alive = pid => {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

/** Runs the app once, to its own quit, and answers what it reported (main.cjs runE2E). */
async function runApp(dir, name, extraEnv = {}) {
  const result = join(dir, `${name}.json`)
  // The app's log (main.cjs), in case its output doesn't reach this script, or not all of it before the app's exit is
  // told: only what this run adds to it.
  const appLog = join(tmpdir(), `liberation-mail-${userInfo().username}.log`)
  const logFrom = existsSync(appLog) ? statSync(appLog).size : 0
  const env = {
    ...process.env,
    MAIL_DB: join(dir, 'mail.db'),
    MAIL_TOKEN: join(dir, 'token.json'),
    MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_MICROSOFT_CLIENT: join(dir, 'microsoft-client.json'),
    MAIL_SECRETS: 'file',
    MAIL_E2E: result,
    ...(process.env.MAIL_E2E_SHOTS ? { MAIL_E2E_SHOT: join(process.env.MAIL_E2E_SHOTS, `electron-${name}.png`), MAIL_E2E_SPLASH_SHOT: join(process.env.MAIL_E2E_SHOTS, `electron-${name}-splash.png`) } : {}),
    MAIL_TEST_WINDOWS: 'background',
    ...extraEnv,
  }
  delete env.ELECTRON_DEV
  for (const [key, value] of Object.entries(env)) if (value === undefined) delete env[key]
  let command = electron
  // A packaged app is its own folder; an unpacked Linux one has no setuid chrome-sandbox (an installed package sets it
  // up), so it runs without Chromium's sandbox, as Fornax4j Studio's packaged check does.
  const appArgs = packaged ? [chromium, ...(linux ? ['--no-sandbox'] : [])] : [root]
  let args = appArgs
  if (linux) {
    delete env.WAYLAND_DISPLAY
    env.ELECTRON_OZONE_PLATFORM_HINT = 'x11'
    command = process.execPath
    args = [XVFB_RUN, '-s', '-screen 0 1600x1000x24', electron, ...appArgs, '--ozone-platform=x11']
  }
  // A process group of its own (off Windows), so a run that hangs is killed whole: xvfb-run.mjs, Xvfb, Electron, its
  // helpers and the service, none left behind. Windows has no groups: taskkill /T takes the tree.
  const app = spawn(command, args, { env, stdio: ['ignore', 'pipe', 'pipe'], detached: !windows })
  let output = ''
  app.stdout.on('data', d => (output += d))
  app.stderr.on('data', d => (output += d))
  const killAll = () => killTree(app)
  // Ctrl-C or a CI cancel reaches this script, not the app's own group: it takes the app with it.
  const signals = ['SIGINT', 'SIGTERM'].map(signal => {
    const on = () => {
      killAll()
      process.exit(128 + (signal === 'SIGINT' ? 2 : 15))
    }
    process.once(signal, on)
    return [signal, on]
  })
  const code = await new Promise(resolve => {
    const timer = setTimeout(() => {
      output += '\n(e2e.mjs: no exit in time, killed with everything it started)\n'
      killAll()
    }, Number(process.env.MAIL_E2E_TIMEOUT_MS || 120000))
    app.on('exit', c => {
      clearTimeout(timer)
      for (const [signal, on] of signals) process.off(signal, on)
      // Not killed on a clean exit: the test checks the app's quit stops the service by itself.
      resolve(c)
    })
  })
  if (!existsSync(result)) throw new Error(`The app (exit ${code}) wrote no result:\n${output}`)
  const json = JSON.parse(readFileSync(result, 'utf8'))
  if (!json.ok) throw new Error(`The app failed: ${json.error}\n${output}`)
  return { ...json, output, log: existsSync(appLog) ? readFileSync(appLog).subarray(logFrom).toString('utf8') : '' }
}

/**
 * Spellcheck's dictionaries (spellcheck.cjs): off a Mac, the app's own, loaded with nothing downloaded; a language it
 * doesn't ship was asked only of the bundled folder, and failed there. A Mac uses the system's spellchecker and ships none.
 */
function checkSpellcheck(s) {
  if (process.platform === 'darwin') {
    assert.deepEqual(s.bundled, [], 'a Mac ships no dictionaries')
    console.log('ok - spellcheck: the system’s, no dictionaries shipped')
    return
  }
  assert.ok(s.bundled.includes('en-US'), `the app ships its dictionaries: ${s.bundled.join(' ')}`)
  assert.deepEqual(s.failures, s.downloads, 'every language Chromium would download failed on this computer')
  for (const language of s.languages) {
    assert.ok(s.initialized.includes(language) || s.failures.includes(language), `spellcheck settled ${language}: ${JSON.stringify(s)}`)
    assert.ok(!s.initialized.includes(language) || !s.downloads.includes(language), `${language} loaded with no download`)
  }
  if (s.languages.includes('en-US')) assert.ok(s.initialized.includes('en-US'), `en-US loaded from the bundled dictionary: ${JSON.stringify(s)}`)
  console.log(`ok - spellcheck: ${s.languages.join(' ')}; loaded ${s.initialized.join(' ') || 'none'}, none downloaded${s.failures.length ? `, none for ${s.failures.join(' ')}` : ''}`)
}

async function owned() {
  const dir = mkdtempSync(join(base, 'mail-e2e-'))
  if (windows) madeAsAdministrator(dir)
  const r = await runApp(dir, 'own-service')
  assert.equal(r.owned, true, 'the app started its own service')
  assert.equal(r.status, 200, 'the page reached the service through mail-app://mail/api')
  assert.ok(r.page.startsWith('mail-app://mail/'), r.page)
  assert.equal(r.native, 'object', 'the page has window.mailNative')
  assert.equal(r.signIn.state, 'signed-out', 'with no account signed in the app says so, rather than crash')
  assert.equal(r.service.syncing, true, 'and its service syncs each account signed in (none yet)')
  assert.ok(r.title.endsWith(' — Liberation Mail'), `the page names the window and the app, as a browser tab needs: ${r.title}`)
  assert.equal(r.windowTitle, r.title.replace(/ — Liberation Mail$/, ''), 'the window names only the thing shown (HIG)')
  if (process.platform !== 'darwin') assert.ok(r.menubar, 'off a Mac the page draws Desk’s menu bar')
  assert.equal(r.packaged, !!packaged, packaged ? 'the packaged app runs as packaged' : 'the app runs from source')
  assert.equal(r.saysPackaged, !!packaged, 'and its page is told so, to say its version or its commit (#845)')
  if (process.env.MAIL_E2E_VERSION) assert.equal(r.version, process.env.MAIL_E2E_VERSION, 'the app says the version it was built as')
  checkSpellcheck(r.spellcheck)
  // The splash first, while the service starts: seconds of a JVM, against a small window's first paint (#51, #57). Mail's
  // window only after the service answered and its page painted; then the splash is gone, leaving Mail's window alone.
  const { splashShown, serviceAnswered, windowShown } = r.timings ?? {}
  assert.ok([splashShown, serviceAnswered, windowShown].every(Number.isFinite), `the app says when: ${JSON.stringify(r.timings)}`)
  // Two clocks that race on a slow machine: a release's runner has taken 5 s to paint the splash, with nothing wrong (#170).
  // So the packaged run, on every platform's runner, only says it; the run from source (linux-x64) holds it. That the
  // splash is opened before the service is started is start-up.test.mjs's.
  if (splashShown >= serviceAnswered) {
    const late = `the splash showed (${splashShown} ms) only after the service answered (${serviceAnswered} ms)`
    assert.ok(packaged, late)
    console.log(`note - ${late}: a slow machine`)
  }
  assert.ok(windowShown >= serviceAnswered, `Mail's window showed (${windowShown} ms) only once the service had answered (${serviceAnswered} ms)`)
  assert.equal(r.splashOpen, false, 'the splash closed once Mail’s window showed')
  assert.equal(r.windows, 1, 'one window left, Mail’s')
  console.log(`ok - start: the splash showed ${splashShown} ms after launch, the service answered at ${serviceAnswered} ms, Mail's window showed at ${windowShown} ms and the splash closed`)
  const deadline = Date.now() + 10000
  while (alive(r.servicePid) && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 200))
  assert.equal(alive(r.servicePid), false, `the service (pid ${r.servicePid}) stopped when the app quit`)
  // By a shutdown of its own, which takes its drafts to their accounts, not ended outright: asked, as Windows has no SIGTERM (#483).
  if (windows) assert.match(r.output + r.log, /The Mail service exited: code 0\b/, `the service shut itself down:\n${r.output}\n${r.log}`)
  console.log(`ok - ${packaged ? `packaged app ${r.version}` : 'own service'}: started on port ${r.service.port}, window "${r.windowTitle}" (page "${r.title}"), stopped at quit`)
  if (windows) {
    checkOwnerOnly(dir)
    console.log(`ok - the store at ${dir}, made as administrator, is now ${runningUser}'s alone`)
  }
}

async function reused() {
  const dir = mkdtempSync(join(base, 'mail-e2e-'))
  const port = await svc.freePort()
  // A service started in a terminal, as `mail-service serve --no-sync` would be: no MailParentWatch pid, so it outlives
  // whatever started it.
  const { command, args, env } = svc.serviceCommand({ roots: [join(root, 'electron')], port, parentPid: '', sync: false,
    env: { ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_TOKEN: join(dir, 'token.json'), MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_MICROSOFT_CLIENT: join(dir, 'microsoft-client.json'), MAIL_SECRETS: 'file' } })
  const service = spawn(command, args, { env, stdio: 'ignore' })
  try {
    await svc.waitForService(`http://127.0.0.1:${port}`, { stopped: () => (service.exitCode !== null ? 'the service exited' : null) })
    const r = await runApp(dir, 'reused-service')
    assert.equal(r.owned, false, 'the app used the service already on the database')
    assert.equal(r.service.port, port)
    assert.equal(r.service.reused, true)
    assert.equal(r.status, 200)
    assert.equal(service.exitCode, null, 'and left it running at quit')
    assert.ok(await svc.serviceStatus(`http://127.0.0.1:${port}`, 10000, { light: true }), 'it still answers')
    console.log(`ok - reused service: the app used port ${port} and left it running`)
  } finally {
    await svc.stopChild(service)
  }
}

/**
 * Mail's own OAuth client as the app carries it (#40): resources/service/oauth-client.json beside a packaged app's
 * executable (Contents/Resources on a Mac), else the staged electron/service's.
 */
function bundledClientFile() {
  if (!packaged) return join(root, 'electron', 'service', svc.OAUTH_CLIENT_FILE)
  const resources = process.platform === 'darwin' ? join(dirname(packaged), '..', 'Resources') : join(dirname(packaged), 'resources')
  return join(resources, 'service', svc.OAUTH_CLIENT_FILE)
}

async function bundledClient() {
  const file = bundledClientFile()
  const required = process.env.MAIL_OAUTH_CLIENT_BUNDLED === 'true'
  if (!existsSync(file)) {
    assert.ok(!required, `MAIL_OAUTH_CLIENT_BUNDLED says Mail's OAuth client was bundled, but the app has none at ${file}`)
    console.log(`ok - bundled sign-in client: skipped, none bundled (no ${file})`)
    return
  }
  const dir = mkdtempSync(join(base, 'mail-e2e-'))
  // The JVM takes user.home from the system's user account, not $HOME: a temp one keeps a client of the person's own
  // (~/.config/mail/client_secret.json) out of it, and mail.account.home too, which the app gives where HOME is another
  // folder than the account's (#646). MAIL_JAVA_OPTS is split on spaces (service.cjs jvmOptions).
  assert.doesNotMatch(dir, /\s/, `the temp folder for user.home has no spaces: ${dir}`)
  const r = await runApp(dir, 'bundled-client', {
    MAIL_OAUTH_CLIENT: undefined,
    MAIL_JAVA_OPTS: [process.env.MAIL_JAVA_OPTS, `-Duser.home=${dir}`, `-Dmail.account.home=${dir}`].filter(Boolean).join(' '),
  })
  // Lines about the client file only: its path, never what is in it (GoogleSignIn.kt findOAuthClient).
  const about = text => text.split(/\r?\n/).filter(line => /Google client file|OAuth client in/.test(line))
  let said = about(r.output)
  if (!said.length) said = about(r.log)
  const using = said.map(line => / OAuth client in (.+)$/.exec(line.trim())?.[1]).find(Boolean)
  assert.ok(using, `the service says which OAuth client it signs in with: ${JSON.stringify(said)}`)
  assert.equal(realpathSync(using), realpathSync(file), `the service signs in with the bundled client: ${JSON.stringify(said)}`)
  assert.equal(said.length, 1, `and passes over no other: ${JSON.stringify(said)}`)
  assert.equal(r.signIn.state, 'signed-out', 'nothing signed in')
  console.log(`ok - bundled sign-in client: the service signs in with ${file}`)
}

/** Waits for what answers to be true, and gives it. */
async function until(answer, what, ms = 30000) {
  const deadline = Date.now() + ms
  while (Date.now() < deadline) {
    const got = await answer()
    if (got) return got
    await new Promise(resolve => setTimeout(resolve, 50))
  }
  throw new Error(`Not in time: ${what}`)
}

async function triedAgain() {
  const { default: puppeteer } = await import('puppeteer-core')
  const dir = mkdtempSync(join(base, 'mail-e2e-'))
  const db = join(dir, 'mail.db')
  const java = join(dir, 'java') // Not there yet.
  const env = {
    ...process.env, MAIL_DB: db, MAIL_TOKEN: join(dir, 'token.json'), MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_MICROSOFT_CLIENT: join(dir, 'microsoft-client.json'), MAIL_SECRETS: 'file', MAIL_JAVA: java,
    // The profile, which only a MAIL_E2E run keeps apart by itself, and the log.
    XDG_CONFIG_HOME: join(dir, 'config'), TMPDIR: dir,
  }
  for (const key of ['MAIL_E2E', 'ELECTRON_DEV', 'WAYLAND_DISPLAY']) delete env[key]
  const app = spawn(process.execPath, [XVFB_RUN, '-s', '-screen 0 1600x1000x24', electron, '--no-sandbox', '--ozone-platform=x11', '--password-store=basic', '--remote-debugging-port=0', root], { env, stdio: ['ignore', 'pipe', 'pipe'], detached: true })
  let output = ''
  for (const stream of [app.stdout, app.stderr]) stream.on('data', d => (output += d))
  const exited = new Promise(resolve => app.on('exit', resolve))
  const starts = () => output.split('Starting the Mail service:').length - 1
  try {
    const browserWSEndpoint = await until(() => /DevTools listening on (ws:\S+)/.exec(output)?.[1], 'DevTools')
    const browser = await puppeteer.connect({ browserWSEndpoint, defaultViewport: null })
    const splash = await until(async () => (await browser.pages()).find(p => p.url().includes('/start.html')), 'the splash')
    const failure = () => splash.evaluate(() => document.querySelector('[role="alert"]')?.textContent)
    const starting = () => splash.evaluate(() => !document.querySelector('[role="alert"]') && document.body.textContent.includes('Starting Mail'))
    assert.match(await until(failure, 'the failed start'), /Mail needs Java 22 or later/)
    await splash.keyboard.press('Enter')
    await until(starting, 'the splash back to starting')
    assert.match(await until(failure, 'the second failed start'), /Mail needs Java 22 or later/)
    const staged = join(root, 'electron', 'service', 'jre', 'bin', 'java')
    symlinkSync(existsSync(staged) ? staged : realpathSync(spawnSync('which', ['java'], { encoding: 'utf8' }).stdout.trim()), java)
    const before = starts()
    await splash.evaluate(() => {
      const button = [...document.querySelectorAll('button')].find(b => b.textContent === 'Try again')
      for (let i = 0; i < 3; i++) button.click()
    })
    await until(() => output.includes('Window shown'), 'Mail’s window')
    const [page] = await until(async () => {
      const pages = await browser.pages()
      return pages.length === 1 && !pages[0].url().includes('/start.html') ? pages : null
    }, 'the splash closed, Mail’s window alone')
    assert.equal(starts() - before, 1, 'pressed three times, one service started')
    const services = await svc.holders(db)
    assert.equal(services.length, 1, `one service on the database: ${services}`)
    await page.evaluate(() => window.mailNative.quit())
    await exited
    assert.equal(alive(services[0]), false, 'and it stopped at quit')
    console.log('ok - try again: failed twice without Java, then one service and one window, stopped at quit')
  } catch (error) {
    throw new Error(`${error.message}\n${output}`, { cause: error })
  } finally {
    if (app.exitCode === null) killTree(app)
  }
}

await owned()
// The packaged run checks the app's own service and runtime; reusing one started in a terminal is the same code.
if (!packaged) await reused()
await bundledClient()
if (linux && !packaged) {
  await triedAgain()
  await pageDies()
  await pageStorage()
  await restartsToUpdate()
  await memory()
}
