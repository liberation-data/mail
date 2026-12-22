import net from 'node:net'

/*
 * No test connects to another computer (#323): not Google, Microsoft or a mail server, even with made-up data. Run
 * before every test file (vite.config.ts), so no test has anything to remember. Everything Node connects with goes
 * through a net.Socket: fetch, http, https and tls, and a browser page's fetch in happy-dom. What a test starts as a
 * program of its own (Electron, the service) isn't covered.
 */
// 0.0.0.0 and :: are this computer too, to connect to: what a server listening on every address gives as its own.
const HERE = /^(localhost|127(\.\d{1,3}){3}|::1|::ffff:127(\.\d{1,3}){3}|0\.0\.0\.0|::)$/i
const connect = net.Socket.prototype.connect
// The real one, kept from a test's fake timers: a refused connection fails with the clock stopped, as a real one does.
const later = setImmediate

net.Socket.prototype.connect = function (...args) {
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
