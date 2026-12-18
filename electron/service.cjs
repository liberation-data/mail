// service.cjs: how the desktop app finds, starts, watches and stops the Mail service (service/, a JVM). Apart from
// main.cjs, which needs Electron, so plain node tests can drive it (service.test.mjs).
//
// The pieces that are the same in Drivine Studio and Fornax4j Studio (answers, waitForServer) are copied from their
// server-start.cjs: a candidate for a shared package of the house's Electron shells.
'use strict';

const fs = require('fs');
const net = require('net');
const os = require('os');
const path = require('path');
const { execFile } = require('child_process');

const MAIN_CLASS = 'org.liberationdata.mail.MainKt';
const WATCH_CLASS = 'MailParentWatch';
const DEFAULT_PORT = 5198;

/** The database and the OAuth token, as the service finds them (service/src/main/kotlin/.../Main.kt). */
function paths(env = process.env, home = os.homedir()) {
  return {
    db: env.MAIL_DB ? path.resolve(env.MAIL_DB) : path.join(home, '.local', 'share', 'mail', 'mail.db'),
    token: env.MAIL_TOKEN ? path.resolve(env.MAIL_TOKEN) : path.join(home, '.config', 'mail', 'token.json'),
  };
}

/**
 * The sign-in state a sync error says, or null when it says nothing about signing in: the service's lastError
 * (GET /api/sync/status) or a line of its log. A refused refresh (invalid_grant: revoked, or expired as a testing
 * project's tokens are after 7 days) and Gmail's 401 mean signing in again.
 */
function signInFromError(text) {
  if (typeof text !== 'string' || !text) return null;
  if (/Refreshing the OAuth token failed|invalid_grant|No OAuth token|HTTP 401\b/.test(text)) {
    return { state: 'expired', reason: 'Gmail no longer accepts this computer’s sign-in, so new mail isn’t coming in. The mail already here is shown.' };
  }
  return null;
}


/** A port nothing listens on just now, on 127.0.0.1: one the system gave out and took back. */
function freePort() {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.unref();
    server.on('error', reject);
    server.listen(0, '127.0.0.1', () => {
      const { port } = server.address();
      server.close(() => resolve(port));
    });
  });
}

/**
 * The Mail service's status at url (http://127.0.0.1:<port>), or null when nothing answers there within timeoutMs,
 * or what answers is not a Mail service. Bounded, since a process that holds the port but never answers would
 * otherwise keep the app waiting for ever. light asks for the status without its counts (?light=1): the sync's state,
 * lastError and lastSyncAt, read at once however large the mailbox; a service from before light=1 counts anyway.
 */
// Ten seconds: the full status counts every account's mail, which can take a while in a large mailbox.
async function serviceStatus(url, timeoutMs = 10000, { light = false } = {}) {
  try {
    const res = await fetch(`${url}/api/sync/status${light ? '?light=1' : ''}`, { signal: AbortSignal.timeout(timeoutMs), headers: { accept: 'application/json' } });
    if (!res.ok) return null;
    const json = await res.json();
    return json && typeof json === 'object' && 'running' in json && 'stored' in json ? json : null;
  } catch {
    return null;
  }
}

/**
 * Whether what answers at url is a Mail service that is up, within timeoutMs: /api/ready counts nothing, so a large
 * mailbox on a busy machine can't make the app give up on a service that is running (the status's counts once took
 * longer than its 10 s).
 */
async function serviceReady(url, timeoutMs = 2000) {
  try {
    const res = await fetch(`${url}/api/ready`, { signal: AbortSignal.timeout(timeoutMs), headers: { accept: 'application/json' } });
    if (!res.ok) return null;
    const json = await res.json();
    return json && typeof json === 'object' && json.service === 'mail' && json.ready === true ? json : null;
  } catch {
    return null;
  }
}

/**
 * What a Mail service at url says it is: its ready check, at once, else (a service from before /api/ready) its
 * status. So one whose status counts slowly is still known, and so is an older one left running across an upgrade.
 * A ready one's light status is asked too, briefly: its lastError tells a sign-in that has expired; a slow one just
 * adds none.
 */
async function serviceAnswers(url) {
  const ready = await serviceReady(url);
  if (!ready) return serviceStatus(url, 10000, { light: true });
  return { ...(await serviceStatus(url, 1500, { light: true })), ...ready };
}

/**
 * Resolves once the service at url answers, rather than after a guess at how long a JVM takes.
 * stopped() answers why the service has stopped, or null while it runs: one that has exited never answers, so the
 * wait fails then rather than at the timeout. (Drivine Studio's and Fornax4j Studio's waitForServer, for a service.)
 */
async function waitForService(url, { timeoutMs = 60000, intervalMs = 250, stopped = () => null, status = serviceReady } = {}) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const reason = stopped();
    if (reason) throw new Error(reason);
    const answer = await status(url, Math.max(1, Math.min(2000, deadline - Date.now())));
    if (answer) return answer;
    await new Promise(resolve => setTimeout(resolve, intervalMs));
  }
  throw new Error(`The Mail service did not answer at ${url} within ${timeoutMs / 1000}s`);
}

/**
 * The pids of this user's processes that have file open, on Linux from /proc (a process another user runs can't be
 * read, and can't be writing this user's mail either); on a Mac with lsof; elsewhere none.
 */
async function holders(file, { platform = process.platform, proc = '/proc', run = execFileText } = {}) {
  let target;
  try {
    target = fs.realpathSync(file);
  } catch {
    return []; // No file: nobody has it open.
  }
  if (platform === 'linux') {
    const found = [];
    let pids = [];
    try {
      pids = fs.readdirSync(proc).filter(name => /^\d+$/.test(name));
    } catch {
      return [];
    }
    for (const pid of pids) {
      let fds;
      try {
        fds = fs.readdirSync(path.join(proc, pid, 'fd'));
      } catch {
        continue; // Gone, or another user's.
      }
      for (const fd of fds) {
        let link;
        try {
          link = fs.readlinkSync(path.join(proc, pid, 'fd', fd));
        } catch {
          continue;
        }
        if (link === target) {
          found.push(Number(pid));
          break;
        }
      }
    }
    return found;
  }
  if (platform === 'darwin') {
    try {
      return (await run('lsof', ['-t', '--', target])).split(/\s+/).filter(Boolean).map(Number);
    } catch {
      return []; // lsof exits 1 when nobody has it open.
    }
  }
  return [];
}

function execFileText(command, args) {
  return new Promise((resolve, reject) => execFile(command, args, { timeout: 5000 }, (error, stdout) => (error ? reject(error) : resolve(stdout))));
}

/** A process's command line as its arguments, or null: /proc on Linux, ps elsewhere. */
async function commandLine(pid, { platform = process.platform, proc = '/proc', run = execFileText } = {}) {
  if (platform === 'linux') {
    try {
      return fs.readFileSync(path.join(proc, String(pid), 'cmdline'), 'utf8').split('\0').filter(Boolean);
    } catch {
      return null;
    }
  }
  try {
    // ps gives it as one line: split at spaces, which is enough to find serve and --port.
    return (await run('ps', ['-o', 'command=', '-p', String(pid)])).trim().split(/\s+/);
  } catch {
    return null;
  }
}

/**
 * What a Mail service command line runs: its command (serve, sync, status) and, for serve, its port. Null for a
 * process that is not the Mail service: the service's main class, the installDist launcher, or the app's MailParentWatch.
 */
function mailCommand(args) {
  if (!Array.isArray(args)) return null;
  const at = args.findIndex(a => a === MAIN_CLASS || a === WATCH_CLASS || /(^|[\\/])(mail-service|MailParentWatch\.java)$/.test(a));
  if (at < 0) return null;
  const rest = args.slice(at + 1);
  const command = rest.find(a => !a.startsWith('-')) ?? 'serve';
  const p = rest.indexOf('--port');
  const port = p >= 0 ? Number(rest[p + 1]) : DEFAULT_PORT;
  return { command, port: command === 'serve' && Number.isInteger(port) && port > 0 ? port : null };
}

/**
 * Whether a Mail service already has this database open, so the app uses it rather than start a second writer on
 * the same SQLite file:
 *
 *   { reuse: { pid, url, status } }   a serve that answers (status: its ready check's answer, or an older serve's
 *                                     status): the app shows its mail, and leaves it running at quit
 *   { busy: { pid, command } }        another Mail command (a sync in a terminal) is writing it: the app's own service
 *                                     starts with --no-sync, the API alone, so only one of them syncs
 *   {}                                nobody: the app starts its own
 *
 * A process holding the file that is not the Mail service (a sqlite3 shell, Drivine Studio) is left out: it may read.
 */
async function findRunning(dbFile, { find = holders, argsOf = commandLine, status = serviceAnswers, self = process.pid } = {}) {
  let busy = null;
  for (const pid of await find(dbFile)) {
    if (pid === self) continue;
    const mail = mailCommand(await argsOf(pid));
    if (!mail) continue;
    if (mail.command === 'serve' && mail.port) {
      const url = `http://127.0.0.1:${mail.port}`;
      const answer = await status(url);
      if (answer) return { reuse: { pid, url, status: answer } };
    }
    busy ??= { pid, command: mail.command };
  }
  return busy ? { busy } : {};
}

/**
 * Where the service's files are, first found of: the app's own (electron/service, staged by electron/build-service.sh,
 * and packed as resources/service), then service/'s installDist for a run from source. `roots` are the resources
 * folder when packaged, then the app's folder.
 */
function serviceFiles({ roots, exists = fs.existsSync, readFile = fs.readFileSync }) {
  for (const root of roots) {
    const dir = path.join(root, 'service');
    const lib = path.join(dir, 'lib');
    const list = path.join(dir, 'classpath.txt');
    if (exists(lib) && exists(list)) {
      const jars = readFile(list, 'utf8').split(/\r?\n/).map(s => s.trim()).filter(Boolean);
      const jre = path.join(dir, 'jre', 'bin', process.platform === 'win32' ? 'java.exe' : 'java');
      return {
        classpath: [...jars.map(jar => path.join(lib, jar)), path.join(dir, 'parent-watch.jar')],
        java: exists(jre) ? jre : null,
        watch: { kind: 'class' },
      };
    }
  }
  for (const root of roots) {
    const dist = path.join(root, 'service', 'build', 'install', 'mail-service');
    const script = path.join(dist, 'bin', 'mail-service');
    const source = path.join(root, 'electron', 'MailParentWatch.java');
    if (exists(script) && exists(source)) {
      // From source: the service's jars in installDist's order, and MailParentWatch run as a source file, which a JDK
      // compiles as it starts: nothing to build but the service.
      const jars = installDistJars(readFile(script, 'utf8'));
      return { classpath: jars.map(jar => path.join(dist, 'lib', jar)), java: null, watch: { kind: 'source', file: source } };
    }
  }
  return null;
}

/** The jars in the classpath of a Gradle installDist launcher (bin/<name>), in its order: CLASSPATH=$APP_HOME/lib/a.jar:… */
function installDistJars(script) {
  const line = /^CLASSPATH=(.*)$/m.exec(script);
  if (!line) throw new Error('No CLASSPATH in the Mail service launcher');
  return line[1].split(':').map(entry => entry.replace(/^\$APP_HOME\/lib\//, '')).filter(jar => jar.endsWith('.jar') && !jar.includes('/'));
}

/**
 * The command that starts the service: `serve` on 127.0.0.1:port, under MailParentWatch, which is told this app's pid and
 * stops the service once the app has gone, even if it was killed rather than quit (as Fornax4j Studio's backend is
 * told FORNAX_STUDIO_PARENT_PID). sync false starts it with --no-sync: the API alone, over what is stored.
 *
 *   MAIL_JAVA   the java to run it with (21 or later); else the app's own (electron/service/jre), else $JAVA_HOME/bin/java,
 *               else java on the PATH
 *
 * The rest of the environment passes on: MAIL_DB, MAIL_TOKEN, MAIL_GMAIL_UNITS, MAIL_GMAIL_CONCURRENCY.
 */
function serviceCommand({ env = process.env, roots, port, parentPid, sync = true, secret = null, exists = fs.existsSync, readFile = fs.readFileSync }) {
  const files = serviceFiles({ roots, exists, readFile });
  if (!files) {
    throw new Error('The Mail service is not built. Run `npm run service:build` (or `cd service && ./gradlew installDist`).');
  }
  const java = env.MAIL_JAVA || files.java || (env.JAVA_HOME ? path.join(env.JAVA_HOME, 'bin', 'java') : 'java');
  const main = files.watch.kind === 'source' ? [files.watch.file] : [WATCH_CLASS];
  return {
    command: java,
    args: [
      '--enable-native-access=ALL-UNNAMED',
      '-Djava.awt.headless=true',
      '-cp', files.classpath.join(path.delimiter),
      ...main,
      'serve', '--port', String(port), ...(sync ? [] : ['--no-sync']),
    ],
    // The secret this run's sends carry (app-protocol.cjs adds it): the service sends nothing without it.
    env: { ...env, MAIL_PARENT_PID: String(parentPid), ...(secret ? { MAIL_SERVICE_SECRET: secret } : {}) },
  };
}

/**
 * Stops a child process: SIGTERM, then SIGKILL if it is still there after graceMs. Resolves once it has exited (at
 * once when it already had). The JVM's own shutdown runs on SIGTERM; SQLite needs nothing more, as a transaction cut
 * short is rolled back.
 */
function stopChild(child, { graceMs = 5000 } = {}) {
  return new Promise(resolve => {
    if (!child || child.exitCode !== null || child.signalCode !== null) return resolve();
    const timer = setTimeout(() => {
      try {
        child.kill('SIGKILL');
      } catch {
        // Gone already.
      }
    }, graceMs);
    child.once('exit', () => {
      clearTimeout(timer);
      resolve();
    });
    try {
      child.kill('SIGTERM');
    } catch {
      clearTimeout(timer);
      resolve();
    }
  });
}

module.exports = {
  DEFAULT_PORT,
  MAIN_CLASS,
  WATCH_CLASS,
  commandLine,
  findRunning,
  freePort,
  holders,
  installDistJars,
  mailCommand,
  paths,
  serviceCommand,
  serviceFiles,
  serviceReady,
  serviceStatus,
  signInFromError,
  stopChild,
  waitForService,
};
