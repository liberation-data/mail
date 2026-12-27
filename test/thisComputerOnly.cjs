const Module = require('node:module')
const net = require('node:net')
const path = require('node:path')

/*
 * No test connects to another computer (#323): not Google, Microsoft or a mail server, even with made-up data. Loaded
 * before every test file (vite.config.ts) and by the end-to-end runs, so no test has anything to remember. Everything
 * Node connects with goes through a net.Socket: fetch, http, https and tls, and a browser page's fetch in happy-dom.
 *
 * Nor does a program a test starts (#325): it is told by its environment, which it has from the test. Node, and
 * Electron run from source, load this file (NODE_OPTIONS); Java, so Mail's service, finds no name that isn't in
 * hosts.txt (JAVA_TOOL_OPTIONS). An installed Electron app takes no NODE_OPTIONS: it is started with [chromium].
 */

// 0.0.0.0 and :: are this computer too, to connect to: what a server listening on every address gives as its own.
const HERE = /^(localhost|127(\.\d{1,3}){3}|::1|::ffff:127(\.\d{1,3}){3}|0\.0\.0\.0|::)$/i
const connect = net.Socket.prototype.connect
// The real one, kept from a test's fake timers: a refused connection fails with the clock stopped, as a real one does.
const later = setImmediate

function connectHere(...args) {
  // As Node takes them: (options), (port, host) or (path), then what to call; or what it has already made of those, a list in a list.
  const given = Array.isArray(args[0]) ? args[0] : args
  const [first, second] = given
  const options = first && typeof first === 'object' ? first : typeof first === 'number' || /^\d+$/.test(first) ? { port: first, host: typeof second === 'string' ? second : undefined } : { path: first }
  const { host, path } = options
  if (path || !host || HERE.test(host)) return connect.apply(this, args)
  // Node's own connection, to a name whose lookup fails: so everything after is as it is offline. A number isn't looked up, so a name takes its place.
  const lookup = (_name, _options, done) => later(done, Object.assign(new Error(`${host}: tests don't leave this computer (#323)`), { code: 'ENOTFOUND' }))
  return connect.call(this, { ...options, host: 'refused.invalid', lookup }, given.findLast(a => typeof a === 'function'))
}

/** Chromium's own switch, for what Electron's pages and net.fetch connect to: names and numbers. */
const RULES = 'MAP * ~NOTFOUND, EXCLUDE localhost, EXCLUDE 127.0.0.1, EXCLUDE [::1]'
const chromium = `--host-resolver-rules=${RULES}`

/** Electron can't be asked for before its app starts, so its switch is set as the app first asks for it. */
function guardElectron() {
  const load = Module._load
  Module._load = function (request, ...rest) {
    const loaded = load.call(this, request, ...rest)
    if (request === 'electron' && loaded.app) {
      Module._load = load
      loaded.app.commandLine.appendSwitch('host-resolver-rules', RULES)
    }
    return loaded
  }
}

/** [options] with [option] at its end, once; quoted, as a folder's name may have a space. */
const adding = (options, option) => options?.includes(option) ? options : [options, option].filter(Boolean).join(' ')

if (net.Socket.prototype.connect.name !== 'connectHere') {
  net.Socket.prototype.connect = connectHere
  if (process.versions.electron && process.type === 'browser') guardElectron()
  // Forward slashes on Windows too: within quotes Node takes a backslash for an escape.
  process.env.NODE_OPTIONS = adding(process.env.NODE_OPTIONS, `--require="${__filename.replaceAll('\\', '/')}"`)
  process.env.JAVA_TOOL_OPTIONS = adding(process.env.JAVA_TOOL_OPTIONS, `-Dmail.test=true "-Djdk.net.hosts.file=${path.join(__dirname, 'hosts.txt')}"`)
  // Nor does a service a test starts join the real Fornax4j (#402): under mail.test it looks for none unless
  // FORNAX_DATA_DIR names a data directory (ServerDiscovery.kt), so one the person's own shell sets, the real shared
  // server's perhaps, never reaches it; nor the variables that point fornax-api at a real install. As build.gradle.kts
  // keeps them from the service's own tests.
  for (const name of ['FORNAX_DATA_DIR', 'FORNAX_SERVER_COMMAND', 'FORNAX_HOME', 'FORNAX_BIN_DIR']) delete process.env[name]
}

module.exports = { chromium }
