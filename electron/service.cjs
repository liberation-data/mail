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
const { classArchive } = require('./class-archive.cjs');
const { withoutAddresses } = require('./log-names.cjs');

/** The service JVM's memory flags (jvmOptions), shared with the terminal launcher. */
const MEMORY_FLAGS = require('../package.json').mailService.jvm.memory;

const MAIN_CLASS = 'org.liberationdata.mail.MainKt';
const WATCH_CLASS = 'MailParentWatch';
const DEFAULT_PORT = 5198;
/** What the service exits with when another one has the store (Main.kt, #642). */
const STORE_IN_USE = 75;
/** The oldest Java the service runs on (service/build.gradle.kts jvmTarget), and what to do without it. */
// fornax-api, the service's client of Fornax4j, is built for Java 22.
const MIN_JAVA = 22;
const NEEDS_JAVA = `Mail needs Java ${MIN_JAVA} or later. Install it, then try again; or set JAVA_HOME or MAIL_JAVA, then quit and open Mail again.`;

/** The home folder of this user's account, as the system has it, whatever HOME says: what Java takes by itself. Null where the account has none. */
function accountHome(userInfo = os.userInfo) {
  try {
    return userInfo().homedir || null;
  } catch {
    return null;
  }
}

/** The home folder Mail works in, the service too (serviceCommand): HOME's where it is set to a full path (on Windows, USERPROFILE's), else the account's. */
function homeFolder(home = os.homedir(), account = accountHome()) {
  return path.resolve(path.isAbsolute(home) ? home : (account ?? home));
}

/** The file or folder a path leads to, its links followed and spelled as the disk has it (so letter case and Windows' short names don't matter); null when there is none. */
function realOf(file) {
  try {
    return fs.realpathSync.native(file);
  } catch {
    return null;
  }
}

/** Whether the home folder is the account's own, by another path too (Fedora Silverblue's /home is a link to /var/home). */
function sameHome(home, account) {
  if (!account) return false;
  return home === path.resolve(account) || (realOf(home) ?? home) === realOf(account);
}

/** The database and the OAuth token, as the service finds them (service/src/main/kotlin/.../Main.kt). */
function paths(env = process.env, home = homeFolder()) {
  return {
    db: env.MAIL_DB ? path.resolve(env.MAIL_DB) : path.join(home, '.local', 'share', 'mail', 'mail.db'),
    token: env.MAIL_TOKEN ? path.resolve(env.MAIL_TOKEN) : path.join(home, '.config', 'mail', 'token.json'),
  };
}

/**
 * The database in the account's own home folder, when Mail works in another (HOME) with no account in its store: before
 * #642 the service took the account's home whatever HOME said, so a person's mail may be there. Null when there is none,
 * when it is the same one by another path, or when MAIL_DB chose.
 */
function mailElsewhere(accounts, { env = process.env, home = homeFolder(), account = accountHome() } = {}) {
  if (env.MAIL_DB || !account || !Array.isArray(accounts) || accounts.length) return null;
  const { db } = paths({}, account);
  const there = realOf(db);
  return there && there !== realOf(paths({}, home).db) ? { db, home } : null;
}

/** What Mail says of a mailElsewhere, so nobody takes their mail for gone. */
function elsewhereNotice({ db, home }) {
  return {
    type: 'info',
    message: 'Mail has another mailbox on this computer',
    detail: `Mail was started with ${home} as its home folder, where no account is signed in yet. There is also mail in ${db}.\n\nTo open that mail, quit Mail and start it with MAIL_DB set to ${db}.`,
    buttons: ['Continue'],
    defaultId: 0,
  };
}

/**
 * The app's sign-in state, by the service's accounts (GET /api/accounts): the service decides what ends a sign-in, so
 * nothing here reads an error's words. `expired` with any account it says is `refused` (Google withdrew its sign-in, or
 * its server turned the password down), named in `refused` (`shown`: as the person is shown it, when another has its address, #840); one `send-refused` still gets mail, so it is signed in.
 */
function signInFromAccounts(accounts) {
  const list = Array.isArray(accounts) ? accounts : [];
  const refused = list.filter(a => a?.state === 'refused').map(({ email, provider = 'gmail', service, gnome }) => ({
    email, provider, ...(gnome && { gnome }),
    ...(list.filter(a => a?.email === email).length > 1 && { shown: `${email} (${provider === 'imap' ? ({ zoho: 'Zoho Mail', icloud: 'iCloud Mail' }[service] ?? 'IMAP') : provider === 'microsoft' ? 'Outlook' : 'Gmail'})` }),
  }));
  if (refused.length) return { state: 'expired', reason: 'No new mail comes in for an account until it is signed in to again.', refused };
  if (list.some(a => a && a.state !== 'signed-out')) return { state: 'signed-in', reason: null, refused };
  return { state: 'signed-out', reason: 'Mail isn’t signed in to any account.', refused };
}

/** The addresses of the accounts a status (GET /api/sync/status) says are refused; null from a service from before it said. */
function refusedIn(status) {
  const each = Array.isArray(status?.accounts) ? status.accounts : [];
  if (!each.some(a => typeof a?.state === 'string')) return null;
  return each.filter(a => a?.state === 'refused').map(a => String(a.account).toLowerCase());
}

/** The dialog for accounts to sign in to again (signInFromAccounts' `refused`): Open Settings leads to Sign in again there. One of GNOME's is signed in to again in GNOME's Settings (#308). */
function signInQuestion(refused) {
  const one = refused.length === 1 ? refused[0] : null;
  const names = new Intl.ListFormat('en', { type: 'conjunction' }).format(refused.map(a => a.shown ?? a.email));
  const why = !one
    ? `No new mail comes in for ${names}, as their servers no longer accept Mail’s sign-in.`
    : `${one.gnome ? 'Its server turned down the password GNOME has' : one.provider === 'imap' ? 'Its server turned down Mail’s password' : one.provider === 'microsoft' ? 'Microsoft no longer accepts Mail’s sign-in' : 'Gmail no longer accepts Mail’s sign-in'}, so no new mail comes in.`;
  const how = one?.gnome
    ? 'Sign in to it again in GNOME’s Settings, under Online Accounts.'
    : refused.some(a => a.gnome)
      ? 'Settings › Accounts says under each account how to sign in again.'
      : `Choose Sign in again under ${one ? 'this' : 'each'} account in Settings › Accounts.`;
  return {
    type: 'info',
    message: one ? `Sign in to ${one.shown ?? one.email} again` : `Sign in to ${refused.length} accounts again`,
    detail: `${why} The mail already on this computer is still shown.\n\n${how}`,
    buttons: ['Open Settings', 'Not now'],
    defaultId: 0,
    cancelId: 1,
  };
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
 * otherwise keep the app waiting for ever. light asks for the status without its counts (?light=1): each account's
 * state, lastError and lastSyncAt, read at once however large the mailbox; a service from before light=1 counts anyway.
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
 */
async function serviceAnswers(url) {
  return (await serviceReady(url)) ?? serviceStatus(url, 10000, { light: true });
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
 * The last `max` lines a process printed (stdout and stderr together, in the order they came), each cut to `width`
 * characters: what the error says when the service stops before it answers (exitedBeforeAnswer), so the reason (a
 * Java exception, say) is in the message itself and not only in the log. The service prints no secrets: it logs where
 * a token is kept and HTTP statuses, never a token or a password. Its log lines carry no address (LogNames.kt); one the
 * process prints by itself is "(an address)" here, since this error is shown, and may be pasted into a public bug report.
 * So is the home folder in a path, "~", as it is often the user's name (C:\Users\Jane Doe).
 */
function outputTail({ max = 40, width = 500, home = homeFolder(), platform = process.platform } = {}) {
  const lines = [];
  // The home folder as itself, not the start of another (/home/jo in /home/joe); with one separator or more between its
  // parts (C:\\Users\\jo in a Java string, //home/jo), and a space as itself or %20 (a file: URL); on Windows in any
  // case and either slash.
  const windows = platform === 'win32';
  const literal = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&').replace(/ /g, '(?: |%20)');
  const separators = windows ? /[\\/]+/ : /\/+/;
  const homePattern = home && new RegExp(
    home.split(separators).map(literal).join(windows ? '[\\\\/]+' : '/+') + '(?![\\p{L}\\p{N}_-])',
    windows ? 'giu' : 'gu');
  return {
    add(line) {
      const hidden = withoutAddresses(homePattern ? line.replace(homePattern, '~') : line, '(an address)');
      lines.push(hidden.length > width ? `${hidden.slice(0, width)}…` : hidden);
      if (lines.length > max) lines.shift();
    },
    text: () => lines.join('\n'),
  };
}

/**
 * Why the service is no use: it exited (code, or the signal that stopped it) before it answered, and what it last said;
 * first, what to do when another program holds the database (SQLite's SQLITE_BUSY). Another Mail service on the same mail
 * is no fault of this one's: only that is said.
 */
function exitedBeforeAnswer({ code, signal, port, output = '' }) {
  if (code === STORE_IN_USE) return 'Another Mail is already running on this mail. Quit it, then try again.';
  const held = /SQLITE_BUSY|database is locked/.test(output) ? 'Another program is using Mail’s database. Close it, then try again.\n' : '';
  const why = `${held}The Mail service exited (${signal ?? `code ${code}`}) before it answered on port ${port}`;
  return output ? `${why}. It said:\n${output}` : why;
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
 *                                     starts with --no-sync, the API alone, so only one of them syncs; beside a serve
 *                                     that doesn't answer it is refused the store if that one stays (STORE_IN_USE)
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
 * Mail's Google desktop OAuth client, as the release workflow writes it into the staged service (#40) and electron-builder
 * packs it: resources/service/oauth-client.json. Not in the repository, nor in a build from source unless put there.
 */
const OAUTH_CLIENT_FILE = 'oauth-client.json';

/**
 * Mail's Microsoft client ({"client_id": …}, its Application (client) ID; a public client, nothing secret), packed as
 * resources/service/microsoft-client.json when a build carries one. None: Microsoft accounts can't be added (#217).
 */
const MICROSOFT_CLIENT_FILE = 'microsoft-client.json';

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
      const client = path.join(dir, OAUTH_CLIENT_FILE);
      const microsoft = path.join(dir, MICROSOFT_CLIENT_FILE);
      return {
        classpath: [...jars.map(jar => path.join(lib, jar)), path.join(dir, 'parent-watch.jar')],
        java: exists(jre) ? jre : null,
        watch: { kind: 'class' },
        oauthClient: exists(client) ? client : null,
        microsoftClient: exists(microsoft) ? microsoft : null,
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
 * The Java runtime's feature version (25 for 25.0.3), from the `release` file of the runtime java is in (a bare
 * `java` looked for on PATH); null when it can't be read.
 */
function javaVersion(java, { env = process.env, readFile = fs.readFileSync, realpath = fs.realpathSync } = {}) {
  const candidates = java.includes(path.sep) ? [java] : (env.PATH || '').split(path.delimiter).filter(Boolean).map(dir => path.join(dir, java));
  for (const candidate of candidates) {
    let home;
    try {
      home = path.dirname(path.dirname(realpath(candidate)));
    } catch {
      continue; // No java here.
    }
    try {
      const m = /^JAVA_VERSION="(\d+)/m.exec(readFile(path.join(home, 'release'), 'utf8'));
      return m ? Number(m[1]) : null;
    } catch {
      return null; // The java that runs, with no release file.
    }
  }
  return null;
}

/**
 * The service JVM's memory flags, measured on a made-up 120,000-message store (docs/DESKTOP.md, "The service's
 * memory"). Left alone, a JVM on a 128 GB machine may grow its heap to 32 GB and gives none back: there, the service
 * stayed at about 1 GB once a window had used it. With these it takes what it needs and is back near 300 MB within
 * two minutes of going idle.
 *
 *   -Xms64m -Xmx2g                  a ceiling, not a target: building the store's 120,000 messages and their bodies
 *                                   (what a sync writes) never kept more than 45 MB live, and the window's requests
 *                                   took the heap to 334 MB at most. A small first heap, as G1 shrinks no lower.
 *   -XX:+UseG1GC                    G1, which when idle for 60 s collects and gives unused heap back to the system,
 *   -XX:G1PeriodicGCInterval=60000  in one step; ZGC (with ZUncommit and SoftMaxHeapSize) gave as much back, but over
 *                                   five minutes and from a higher peak
 *   -XX:MaxHeapFreeRatio=30         keeping at most 30% of the heap free after a collection (G1's default: 70%)
 *   -XX:MinHeapFreeRatio=10
 *   -XX:+UseCompactObjectHeaders    8-byte object headers rather than 12: a product flag from Java 25 (JEP 519),
 *                                   so given only to a runtime known to be 25 or later
 *   -XX:TrimNativeHeapInterval=60000
 *                                   on Linux: once a minute, what the JVM and SQLite have freed goes back to the
 *                                   system (malloc_trim), which glibc's malloc otherwise keeps: 115 to 165 MB of it at
 *                                   rest (#485). Java before 21.0.3, and 22.0.0, don't start with it (a product
 *                                   flag from 21.0.3 and 22.0.1), so given as the headers are. Without glibc (musl) the
 *                                   JVM warns and goes on without
 *
 * MAIL_JAVA_OPTS adds flags after these (split on spaces), and so overrides them: -Xmx4g, -XX:-UseCompactObjectHeaders.
 * One that chooses a collector (-XX:+UseZGC) replaces G1 rather than clash with it.
 *
 * All but the collector, compact headers and the trim are package.json's mailService.jvm.memory, which the terminal launcher
 * (service/build.gradle.kts, applicationDefaultJvmArgs) is given too: one list for both.
 */
function jvmOptions({ env = process.env, version = null, platform = process.platform } = {}) {
  const extra = (env.MAIL_JAVA_OPTS || '').split(/\s+/).filter(Boolean);
  const collector = extra.some(flag => /^-XX:\+Use\w+GC$/.test(flag));
  return [
    ...(collector ? [] : ['-XX:+UseG1GC']),
    ...MEMORY_FLAGS,
    ...(version !== null && version >= 25 ? ['-XX:+UseCompactObjectHeaders'] : []),
    ...(version !== null && version >= 25 && platform === 'linux' ? ['-XX:TrimNativeHeapInterval=60000'] : []),
    ...extra,
  ];
}

/**
 * The command that starts the service: `serve` on 127.0.0.1:port, under MailParentWatch, which is told this app's pid and
 * stops the service once the app has gone, even if it was killed rather than quit (as Fornax4j Studio's backend is
 * told FORNAX_STUDIO_PARENT_PID). sync false starts it with --no-sync: the API alone, over what is stored.
 *
 *   MAIL_JAVA        the java to run it with (22 or later); else the app's own (electron/service/jre), else
 *                    $JAVA_HOME/bin/java, else java on the PATH
 *   MAIL_JAVA_OPTS   JVM flags after the memory flags (jvmOptions), overriding them
 *
 * The installer's own OAuth client (OAUTH_CLIENT_FILE), when the staged service has one, is passed as
 * MAIL_BUNDLED_OAUTH_CLIENT: the service tries it after MAIL_OAUTH_CLIENT and ~/.config/mail/client_secret.json
 * (oauthClientFiles in GoogleSignIn.kt), so a person's own client still wins. One in the app's own environment is
 * never passed on. Its Microsoft client (MICROSOFT_CLIENT_FILE) is passed the same way, as MAIL_BUNDLED_MICROSOFT_CLIENT,
 * after MAIL_MICROSOFT_CLIENT and ~/.config/mail/microsoft-client.json (microsoftClientFiles in MicrosoftSignIn.kt).
 *
 * The rest of the environment passes on: MAIL_DB, MAIL_TOKEN, MAIL_GMAIL_UNITS, MAIL_GMAIL_CONCURRENCY. On Linux
 * MALLOC_ARENA_MAX=2, unless set already: glibc's malloc otherwise keeps an arena of up to 64 MB per thread that
 * mallocs (SQLite's, the JVM's own), most of it never given back.
 *
 * crashDir, when given, is where the JVM (and the one making its class archive) writes its crash report
 * (hs_err_pid<pid>.log, -XX:ErrorFile) if it dies in native code (a SIGBUS in SQLite, #297): the app's own logs folder,
 * never the working directory (a checkout, where it would sit beside the code) nor the shared temp folder. It names the
 * account in a thread's name, so the folder is the owner's alone. MAIL_JAVA_OPTS, after it, can set another.
 *
 * archiveDir, when given, is where the archive of the service's classes is kept, which the JVM starts faster with
 * (class-archive.cjs): with the app's own runtime only. `makeArchive` is what is needed to make it when there is none.
 *
 * home is the app's own home folder: where it isn't the account's ([account], sameHome), which Java takes whatever HOME says, the service
 * is told it, so both look for the mail in one place (#642). Only then: Java on Windows reads its command line in the
 * system's code page, which may not have every letter of a home folder's name. MAIL_JAVA_OPTS, after it, can set another.
 * With it goes the account's own, where GNOME keeps its contacts' photos (GnomeContacts.kt). (Fornax4j's client, fornax-api,
 * asks the OS for the account's home itself.) A person's own OAuth client may be there too (oauthClientFiles).
 *
 * packaged true (an installed app) drops MAIL_SECRETS=file unless MAIL_E2E is set too: an installed app keeps its
 * sign-ins in the system keyring, and a variable left in the environment never moves them into a file. The tests'
 * own runs (e2e.mjs, which sets both) and a service started from source keep it.
 */
function serviceCommand({ env = process.env, roots, port, parentPid, sync = true, secret = null, packaged = false, crashDir = null, archiveDir = null, logError, exists = fs.existsSync, readFile = fs.readFileSync, platform = process.platform, version = javaVersion, home = homeFolder(), account = accountHome() }) {
  const files = serviceFiles({ roots, exists, readFile });
  if (!files) {
    throw new Error('The Mail service is not built. Run `npm run service:build` (or `cd service && ./gradlew installDist`).');
  }
  const java = env.MAIL_JAVA || files.java || (env.JAVA_HOME ? path.join(env.JAVA_HOME, 'bin', 'java') : 'java');
  const found = version(java, { env, readFile });
  if (found !== null && found < MIN_JAVA) throw new Error(`${java} is Java ${found}. ${NEEDS_JAVA}`);
  const jvm = [
    ...(crashDir ? [`-XX:ErrorFile=${path.join(crashDir.replaceAll('%', '%%'), 'hs_err_pid%p.log')}`] : []), // The JVM reads %p as the pid, %% as %.
    ...(sameHome(home, account) ? [] : [`-Duser.home=${home}`, ...(account ? [`-Dmail.account.home=${account}`] : [])]),
    ...jvmOptions({ env, version: found, platform }),
    '--enable-native-access=ALL-UNNAMED',
    '-Djava.awt.headless=true',
  ];
  const archive = archiveDir && java === files.java ? classArchive({ dir: archiveDir, java, classpath: files.classpath, options: jvm, env, logError }) : null;
  const main = files.watch.kind === 'source' ? [files.watch.file] : [WATCH_CLASS];
  return {
    command: java,
    makeArchive: archive?.make ?? null,
    args: [
      ...(archive?.flags ?? []),
      ...jvm,
      '-cp', files.classpath.join(path.delimiter),
      ...main,
      'serve', '--port', String(port), ...(sync ? [] : ['--no-sync']),
    ],
    // The secret this run's sends carry (app-protocol.cjs adds it): the service sends nothing without it.
    env: {
      ...(platform === 'linux' ? { MALLOC_ARENA_MAX: '2' } : {}),
      ...withoutOuterClient(keyringOnly(env, packaged)),
      MAIL_PARENT_PID: String(parentPid),
      ...(files.oauthClient ? { MAIL_BUNDLED_OAUTH_CLIENT: files.oauthClient } : {}),
      ...(files.microsoftClient ? { MAIL_BUNDLED_MICROSOFT_CLIENT: files.microsoftClient } : {}),
      ...(secret ? { MAIL_SERVICE_SECRET: secret } : {}),
    },
  };
}

/** env without MAIL_SECRETS=file, for an installed app outside an end-to-end run (serviceCommand). */
function keyringOnly(env, packaged) {
  if (!packaged || env.MAIL_E2E || env.MAIL_SECRETS !== 'file') return env;
  const { MAIL_SECRETS: _, ...rest } = env;
  return rest;
}

/** env without the MAIL_BUNDLED_ clients: those are the app's own (serviceCommand), never passed on from outside. */
function withoutOuterClient(env) {
  const { MAIL_BUNDLED_OAUTH_CLIENT: _, MAIL_BUNDLED_MICROSOFT_CLIENT: __, ...rest } = env;
  return rest;
}

/** Where each provider's sign-in page may be: only such a page is opened in the browser. */
const SIGN_IN_HOSTS = { google: 'accounts.google.com', microsoft: 'login.microsoftonline.com' };

/** [href], the page the service gave for a sign-in to [provider], when it is that provider's over HTTPS; else null. */
function signInPage(href, provider) {
  try {
    const url = new URL(href);
    return url.protocol === 'https:' && url.hostname === SIGN_IN_HOSTS[provider] ? url.toString() : null;
  } catch {
    return null;
  }
}

/**
 * How the Mail service at url is asked to stop where there is no SIGTERM (stopChild's ask): POST /api/stop with this
 * run's secret, which only a service this app started takes. Windows only, where Node's kill ends a process outright,
 * the JVM's shutdown and the drafts it takes to their accounts with it (#483); null elsewhere, or with no url.
 */
function stopRequest({ platform = process.platform, url, secret, timeoutMs = 5000, log = () => {} }) {
  if (platform !== 'win32' || !url) return null;
  return async () => {
    try {
      const res = await fetch(`${url}/api/stop`, { method: 'POST', headers: { 'x-mail-secret': secret }, signal: AbortSignal.timeout(timeoutMs) });
      if (!res.ok) throw new Error(`it answered ${res.status}`);
    } catch (error) {
      log('The Mail service did not take the request to stop:', error.message);
      throw error;
    }
  };
}

/**
 * Stops a child process: SIGTERM (or ask(), where given: stopRequest; SIGTERM all the same when that fails), then
 * SIGKILL if it is still there after graceMs. Resolves once it has exited (at once when it already had). The JVM's own
 * shutdown runs on SIGTERM; SQLite needs nothing more, as a transaction cut short is rolled back.
 */
function stopChild(child, { graceMs = 5000, ask = null } = {}) {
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
    const terminate = () => {
      try {
        child.kill('SIGTERM');
      } catch {
        clearTimeout(timer);
        resolve();
      }
    };
    if (ask) ask().catch(terminate);
    else terminate();
  });
}

module.exports = {
  DEFAULT_PORT,
  MAIN_CLASS,
  NEEDS_JAVA,
  MICROSOFT_CLIENT_FILE,
  OAUTH_CLIENT_FILE,
  WATCH_CLASS,
  commandLine,
  exitedBeforeAnswer,
  findRunning,
  freePort,
  holders,
  installDistJars,
  javaVersion,
  jvmOptions,
  mailCommand,
  outputTail,
  paths,
  refusedIn,
  serviceCommand,
  accountHome,
  elsewhereNotice,
  homeFolder,
  mailElsewhere,
  serviceFiles,
  STORE_IN_USE,
  serviceReady,
  serviceStatus,
  signInFromAccounts,
  signInPage,
  signInQuestion,
  stopChild,
  stopRequest,
  waitForService,
};
