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

net.Socket.prototype.connect = function (...args) {
  // As Node takes them: (options), (port, host), or (path), or what it has already made of those, a list in a list.
  const [first, second] = Array.isArray(args[0]) ? args[0] : args
  const { host, path } = first && typeof first === 'object' ? first : typeof first === 'number' || /^\d+$/.test(first) ? { host: typeof second === 'string' ? second : undefined } : { path: first }
  if (!path && host && !HERE.test(host)) {
    // As a connection that fails does: after this returns, by an error event. Till then it is connecting: tls and
    // fetch go on setting it up, and what is written waits.
    this.connecting = true
    process.nextTick(() => this.destroy(Object.assign(new Error(`${host}: tests don't leave this computer (#323)`), { code: 'ENOTFOUND' })))
    return this
  }
  return connect.apply(this, args)
}
