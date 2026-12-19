#!/usr/bin/env node
// The desktop app end to end, with its windows never on the person's screen: on Linux under xvfb-run (X11, never the
// Wayland session it was started from), and refused without it; elsewhere in the background (MAIL_TEST_WINDOWS).
// Never the real mailbox: a database, token and OAuth client path in a temp folder, so no account is signed in and
// nothing goes to Gmail.
//
//   1. the app starts its own service, the page loads in service mode and reaches it through mail-app://mail/api, the
//      window is titled by the page, and quitting leaves no JVM;
//   2. with a Mail service already serving that database, the app uses it, and leaves it running at quit.
//
//   npm run electron:test                 (needs npm run build:electron and npm run service:build first)
//   MAIL_E2E_SHOTS=<dir>                  also keeps a picture of each run's window there
//   MAIL_E2E_APP=<executable>             a packaged app instead (release/linux-unpacked/liberation-mail, …/MacOS/Liberation
//                                         Mail, win-unpacked/Liberation Mail.exe): its own service and runtime, run 1 only
//   MAIL_E2E_VERSION=<x.y.z>              and the version it must say it is (a release build's tag)
//   MAIL_E2E_TIMEOUT_MS=<ms>              how long a run may take before it is killed, with all it started (120000)
//   MAIL_E2E_DIR=<dir>                    where each run's temp folder (its store) is made, rather than the OS's temp
//                                         folder: on Windows one outside the profile (the runner's temp, D:\a\_temp), whose
//                                         access list the service must replace with the running user's alone (OwnerOnly.kt)
import { spawn, spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import assert from 'node:assert/strict'

const require = createRequire(import.meta.url)
const svc = require('./service.cjs')
const root = join(import.meta.dirname, '..')
const packaged = process.env.MAIL_E2E_APP || null
const electron = packaged ?? require('electron')

if (packaged && !existsSync(packaged)) throw new Error(`No packaged app at ${packaged}`)
if (!packaged && !existsSync(join(root, 'electron', 'ui', 'index.html'))) throw new Error('No electron/ui: run npm run build:electron first')
const linux = process.platform === 'linux'
if (linux && spawnSync('which', ['xvfb-run']).status !== 0) {
  throw new Error('xvfb-run is needed, so the app’s window never opens on the screen (dnf install xorg-x11-server-Xvfb)')
}

const windows = process.platform === 'win32'
const base = process.env.MAIL_E2E_DIR || tmpdir()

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
  const env = {
    ...process.env,
    MAIL_DB: join(dir, 'mail.db'),
    MAIL_TOKEN: join(dir, 'token.json'),
    MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'),
    MAIL_SECRETS: 'file',
    MAIL_E2E: result,
    ...(process.env.MAIL_E2E_SHOTS ? { MAIL_E2E_SHOT: join(process.env.MAIL_E2E_SHOTS, `electron-${name}.png`) } : {}),
    MAIL_TEST_WINDOWS: 'background',
    ...extraEnv,
  }
  delete env.ELECTRON_DEV
  let command = electron
  // A packaged app is its own folder; an unpacked Linux one has no setuid chrome-sandbox (an installed package sets it
  // up), so it runs without Chromium's sandbox, as Fornax4j Studio's packaged check does.
  const appArgs = packaged ? (linux ? ['--no-sandbox'] : []) : [root]
  let args = appArgs
  if (linux) {
    delete env.WAYLAND_DISPLAY
    env.ELECTRON_OZONE_PLATFORM_HINT = 'x11'
    command = 'xvfb-run'
    args = ['-a', '-s', '-screen 0 1600x1000x24', electron, ...appArgs, '--ozone-platform=x11']
  }
  // A process group of its own (off Windows), so a run that hangs is killed whole: xvfb-run, Xvfb, Electron, its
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
  return json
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
  if (process.env.MAIL_E2E_VERSION) assert.equal(r.version, process.env.MAIL_E2E_VERSION, 'the app says the version it was built as')
  checkSpellcheck(r.spellcheck)
  const deadline = Date.now() + 10000
  while (alive(r.servicePid) && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 200))
  assert.equal(alive(r.servicePid), false, `the service (pid ${r.servicePid}) stopped when the app quit`)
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
    env: { ...process.env, MAIL_DB: join(dir, 'mail.db'), MAIL_TOKEN: join(dir, 'token.json'), MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_SECRETS: 'file' } })
  const service = spawn(command, args, { env, stdio: 'ignore' })
  try {
    await svc.waitForService(`http://127.0.0.1:${port}`, { stopped: () => (service.exitCode !== null ? 'the service exited' : null) })
    const r = await runApp(dir, 'reused-service')
    assert.equal(r.owned, false, 'the app used the service already on the database')
    assert.equal(r.service.port, port)
    assert.equal(r.service.reused, true)
    assert.equal(r.status, 200)
    assert.equal(service.exitCode, null, 'and left it running at quit')
    assert.ok(await svc.serviceStatus(`http://127.0.0.1:${port}`), 'it still answers')
    console.log(`ok - reused service: the app used port ${port} and left it running`)
  } finally {
    await svc.stopChild(service)
  }
}

await owned()
// The packaged run checks the app's own service and runtime; reusing one started in a terminal is the same code.
if (!packaged) await reused()
