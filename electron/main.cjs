// main.cjs: Mail's desktop app. It starts the Mail service (service/, a JVM on 127.0.0.1) on a free port, or uses the
// one already running on the same database, and opens a window on the built UI (electron/ui), whose /api/* it passes
// on to the service (app-protocol.cjs). A splash comes first, a small window of its own, and Mail's window follows once
// the service answers and its page has painted (start-up.cjs, #51, #57). In development (ELECTRON_DEV=1) the window loads a Vite dev server instead,
// started here and pointed at the same service. The service is stopped when the app quits, and stops by itself if the
// app is killed (MailParentWatch.java).
//
// The house pattern, from Drivine Studio (main.cjs, native-menus.cjs: single instance, log file, menus, keys off a Mac,
// guarded window) and Fornax4j Studio (main.cjs, server-start.cjs: a JVM backend told the app's pid, waited for,
// SIGTERM at quit; build-jre.sh: a jlinked runtime).
// First of all, before a time is read or the window made: a TZ that is a bare offset, by a zone's name (zone.cjs, #589).
const ownZone = process.platform === 'win32' ? undefined : require('./zone.cjs').zoneFor(process.env.TZ);
if (ownZone) process.env.TZ = ownZone;
const { app, BrowserWindow, Menu, dialog, ipcMain, protocol, screen, session, shell, systemPreferences } = require('electron');
// Before the app is ready, as Chromium reads its features then: on Linux, scroll bars over the content (#205).
require('./overlay-scrollbars.cjs').switchOn(app.commandLine);
const { createOutboxGuard, keptUnsaid, outboxLines } = require('./outbox-guard.cjs');
const { composeWindows, createDraftFlush, quitLine } = require('./draft-flush.cjs');
const { slowWindow } = require('./slow-window.cjs');
const { withoutAddresses } = require('./log-names.cjs');
const { createOpener, keptNote, OPENING_MS } = require('./open-file.cjs');
const { createClearer } = require('./signed-out.cjs');
const { createPageLife, pageQuestion } = require('./page-life.cjs');
const { createQuit, outOfFullScreen, printsToNobody, quitOnSignals } = require('./quit.cjs');
const { connectUpdates } = require('./updates-app.cjs');
const { doNotDisturb } = require('./do-not-disturb.cjs');
const { createPageCopies } = require('./page-copies.cjs');
const { spawn } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { ORIGIN, PRIVILEGES, SCHEME, appHandler, guardWindow, ownPage } = require('./app-protocol.cjs');
const { menuTemplate, offMacKey, opensChooser, pageItems, rebuildsBar, runKey, showsSublabels, windowTitle, zoomLevel } = require('./native-menus.cjs');
const svc = require('./service.cjs');
const classArchive = require('./class-archive.cjs');
const { SPLASH_FADE_MS, SPLASH_PAGE, TRY_AGAIN_MS, askGoneOn, bringForward, fadeSteps, firstRunWindow, goneQuestion, handOver, oneStart, pageStep, reopenAt, showWhenPainted, shownPage, splashEdge, splashOptions, splashPosition, splashUrl, startUp, toBeSeen, watchSplash, windowBar } = require('./start-up.cjs');
const spellcheck = require('./spellcheck.cjs');

const isDev = process.env.ELECTRON_DEV === '1';
// Made up each run, known only to this process and the service it starts: a send must carry it (app-protocol.cjs).
const SECRET = require('node:crypto').randomBytes(32).toString('hex');
const E2E = process.env.MAIL_E2E || null;
const SWIPE_LOG = process.env.MAIL_SWIPE_LOG === '1';
const ROOT = path.join(__dirname, '..');
const ICON = path.join(__dirname, 'build', 'icon.png');

// The scheme the built UI is served on: before the app is ready, as Electron requires.
protocol.registerSchemesAsPrivileged([{ scheme: SCHEME, privileges: PRIVILEGES }]);

// Before the app is ready, so the menu, the dock and the window carry it. The settings folder is fixed (liberation-mail),
// never "Mail": on a Mac ~/Library/Application Support/Mail is Apple Mail's, and on Linux ~/.config/mail is the
// service's sign-in.
app.setName('Liberation Mail');
// An end-to-end run keeps its profile beside its result: never the person's, and never blocked by their running Mail
// (Electron's one-copy lock belongs to the profile).
app.setPath('userData', process.env.MAIL_E2E ? path.join(path.dirname(process.env.MAIL_E2E), 'user-data') : path.join(app.getPath('appData'), 'liberation-mail'));

// A log file, since a packaged app has no terminal to write to; only its owner can read it.
const logPath = path.join(os.tmpdir(), `liberation-mail-${os.userInfo().username}.log`);
const logStream = fs.createWriteStream(logPath, { flags: 'a', mode: 0o600 });
printsToNobody();
const write = (level, args) => {
  const line = withoutAddresses(args.map(a => (a instanceof Error ? a.stack ?? a.message : String(a))).join(' '));
  if (logStream.writable) logStream.write(`[${new Date().toISOString()}] ${level === 'error' ? 'ERROR: ' : ''}${line}\n`);
  (level === 'error' ? console.error : console.log)(line);
};
const log = (...args) => write('info', args);
const logError = (...args) => write('error', args);
const slow = slowWindow({ log });

log('==================== Mail starting ====================');
log('App path:', app.getAppPath(), isDev ? '(dev)' : '');

// A second launch brings this one forward: two apps would mean two services on one database.
if (!app.requestSingleInstanceLock()) {
  log('Already running; leaving it to that instance');
  app.exit(0);
}
// A window is there from the first moment, the splash while the service starts (start-up.cjs); on a Mac, with Mail's
// window closed, a second launch reopens it as the dock does (reopen).
// Not while Mail quits: its window, hidden, has no service behind it, and an installer may be what opens Mail.
app.on('second-instance', () => !quit.underway && bringForward({ page: mainWindow, shown: mainShown(), splash: splash?.win }, reopen, recoverPage));

// Spellcheck's dictionaries are the app's own, put where Chromium looks before it first does: it never downloads one
// (spellcheck.cjs).
let dictionaries = { from: null, copied: [], languages: [] };
try {
  dictionaries = spellcheck.prepare({ packaged: app.isPackaged, resourcesPath: process.resourcesPath, userData: app.getPath('userData') });
  if (dictionaries.from) log('Spellcheck dictionaries:', dictionaries.languages.join(' ') || 'none', dictionaries.copied.length ? `(copied ${dictionaries.copied.join(' ')})` : '');
} catch (error) {
  // Still never downloaded (useBundled below): a dictionary not copied just goes unused.
  logError('Could not copy the spellcheck dictionaries:', error);
  dictionaries = { ...dictionaries, from: spellcheck.usesHunspell() ? spellcheck.bundledDir({ packaged: app.isPackaged, resourcesPath: process.resourcesPath }) : null };
}
let spelling = null;

process.on('uncaughtException', error => logError('Uncaught exception:', error));
process.on('unhandledRejection', error => logError('Unhandled rejection:', error));

/** The service the window reads: its URL, the process when this app started it, and whether it syncs. */
const service = { url: null, child: null, pid: null, owned: false, sync: false };
let signIn = { state: 'unknown', reason: null, refused: [] };
let devServer = null;
let page = `${ORIGIN}/`;
let mainWindow = null;
/** Mail's window has shown (handOver): its own, as isVisible() is false again once it is minimized or hidden. */
let mainHandOver = null;
/** How first run sizes it (start-up.cjs firstRunWindow). */
let mainFirstRun = null;
/** Mail's window has shown, minimized or hidden since too (start-up.cjs shownPage): not while hidden, painting. */
const mainShown = () => !!shownPage(mainWindow, mainHandOver?.shown);
/** Mail's page: whether it is there, or died and is loaded again (page-life.cjs); made with its window. */
let pageLife = null;
/** Mail opened again (a second launch, the dock): a page that died is loaded again. */
const recoverPage = () => void (mainShown() && pageLife?.recover());
/** The splash (start-up.cjs watchSplash), while Mail starts or says it couldn't; null once closed. */
let splash = null;
/** The start that failed as the splash says it ({ error, log }), with Try again (showFailure), until it is tried again (openAgain). */
let failureShown = null;
/** The service this app is starting, until it answers: the splash can close (and Mail quit) meanwhile (#51). */
let starting = null;
/** The service answers and Mail's page is known: a window opens on it (activate). */
let started = false;
/** The service stopped while the window was closed (a Mac): asked about when it reopens (reopen). */
let stoppedUnseen = null;
/**
 * When the splash first showed, when the service answered and when Mail's window first showed, in ms from launch:
 * logged, and for e2e.mjs (#51, #57).
 */
const timings = { splashShown: null, serviceAnswered: null, windowShown: null };

// The preload's mailNative.packaged, for the windows: which version they say (src/version.ts, #845).
const PACKAGED_ARG = app.isPackaged ? ['--mail-packaged'] : [];

/** Where the service's files are: the app's resources when packaged, else this checkout (staged, then installDist). */
const roots = () => (app.isPackaged ? [process.resourcesPath] : [__dirname, ROOT]);

/** The app's logs folder, made owner-only, for the service JVM's crash report (svc.serviceCommand); null if it can't be made. */
function crashDir() {
  try {
    const dir = app.getPath('logs');
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    fs.chmodSync(dir, 0o700); // One there already keeps its own mode otherwise.
    return dir;
  } catch (error) {
    logError('No logs folder for the service\'s crash report:', error.message);
    return null;
  }
}

/**
 * The service's output, a line at a time, in the log and in tail (svc.outputTail, for the error if it stops before it
 * answers).
 */
function listen(child, source, tail = null) {
  const line = text => {
    if (!text.trim()) return;
    log(`[${source}]`, text);
    tail?.add(text);
  };
  for (const stream of [child.stdout, child.stderr]) {
    let rest = '';
    stream.setEncoding('utf8');
    stream.on('data', chunk => {
      const lines = (rest + chunk).split(/\r?\n/);
      rest = lines.pop();
      lines.forEach(line);
    });
    stream.on('end', () => line(rest));
  }
}

function setSignIn(next) {
  if (JSON.stringify(next) === JSON.stringify(signIn)) return;
  signIn = next;
  log('Sign-in:', next.state, next.reason ?? '');
  for (const win of BrowserWindow.getAllWindows()) win.webContents.send('mail:sign-in', signIn);
  tellSignIn();
}

/**
 * Says once for an account, in a dialog that doesn't hold the app up, when its provider stopped taking its sign-in: the
 * window shows the mail already stored, so without this a person would just see no new mail. Open Settings shows the
 * account's own Sign in again. (With no account signed in, the window itself asks to sign in.)
 */
let told = new Set();
/** The person's mail in their account's own home folder, when Mail works in another without an account (svc.mailElsewhere); said once a run. */
let elsewhere = null;
let toldElsewhere = false;
function tellSignIn() {
  // Not on Mail's window while hidden, painting (handOver tells once it shows): a dialog there may never be seen. Once
  // it has shown, minimized or hidden too: the dialog is there when it comes back.
  // Nor over a question about quitting: once that is answered (askOutbox). Nor on a Mac's window that is closing: on the next.
  if (!mainShown() || E2E || quit.leaving || quit.asking) return;
  if (elsewhere && !toldElsewhere) {
    toldElsewhere = true;
    void dialog.showMessageBox(mainWindow, svc.elsewhereNotice(elsewhere));
    return;
  }
  const untold = signIn.refused.filter(a => !told.has(a.email));
  // One signed in to again since is told again if that sign-in ends too.
  told = new Set(signIn.refused.map(a => a.email));
  if (!untold.length) return;
  const win = mainWindow;
  void dialog.showMessageBox(win, svc.signInQuestion(untold)).then(({ response }) => {
    if (response !== 0 || win.isDestroyed() || quit.underway) return;
    // Minimized or behind others when the dialog came: Settings is in it, once its page is there.
    bringForward({ page: win, shown: true }, () => {}, recoverPage);
    pageLife.whenUp(() => !win.isDestroyed() && win.webContents.send('mail:open-accounts'));
  });
}

/** The service's accounts as last read; null until they are. */
let accountsRead = null;
/** Signed in or out, as the service's accounts say (svc.signInFromAccounts). */
async function readAccounts() {
  if (!service.url) return;
  try {
    const res = await fetch(`${service.url}/api/accounts`, { signal: AbortSignal.timeout(5000) });
    const { accounts } = await res.json();
    accountsRead = accounts;
    const found = svc.mailElsewhere(accounts);
    if (found && !elsewhere) log(`No account in ${svc.paths().db} yet, and there is mail in ${found.db}, the account's own home folder: MAIL_DB opens that`);
    elsewhere = found;
    setSignIn(svc.signInFromAccounts(accounts));
  } catch (error) {
    log('Could not read the accounts:', error.message);
  }
}

/**
 * A sign-in from the page: the service starts it and gives the provider's page, which opens in the person's own
 * browser (Google and Microsoft ask desktop apps to sign in there, not in a window of their own). Only that provider's
 * sign-in page is opened (svc.signInPage). With [contacts], an account's id: Google is asked to let Mail read that
 * account's contacts too; with [email] instead, to sign in to that address. [microsoft]: Microsoft's sign-in, with [again] the address of an account Mail has.
 */
async function startSignIn(contacts, microsoft = null, email = null) {
  if (!service.url) return { error: 'The Mail service is starting. Try again in a moment.' };
  const body = microsoft ? (microsoft.again ? { again: microsoft.again } : null) : contacts ? { contacts } : email ? { email } : null;
  try {
    const res = await fetch(`${service.url}/api/accounts/${microsoft ? 'microsoft' : 'sign-in'}`, {
      method: 'POST',
      headers: { 'x-mail-secret': SECRET, ...(body ? { 'content-type': 'application/json' } : {}) },
      ...(body ? { body: JSON.stringify(body) } : {}),
      signal: AbortSignal.timeout(10000),
    });
    const answer = await res.json();
    if (!res.ok) return { error: answer?.error ?? `The Mail service said no (HTTP ${res.status}).` };
    const page = svc.signInPage(answer.url, microsoft ? 'microsoft' : 'google');
    if (!page) return { error: `The sign-in page isn’t ${microsoft ? 'Microsoft’s' : 'Google’s'}, so Mail didn’t open it.` };
    await shell.openExternal(page);
    return { ok: true };
  } catch (error) {
    log('Could not start the sign-in:', error.message);
    return { error: 'Mail couldn’t start the sign-in. Try again in a moment.' };
  }
}

/**
 * The Mail service: the one already serving this database (left running at quit: it isn't this app's), else one
 * started here on a free port, under MailParentWatch so it stops with the app. It syncs each account signed in (none
 * until the window signs in); it starts with --no-sync, the API alone, while another Mail command (a sync in a
 * terminal) writes the database, so only one of them syncs.
 */
async function startService() {
  const { db } = svc.paths();
  const found = await svc.findRunning(db);
  if (found.reuse) {
    Object.assign(service, { url: found.reuse.url, pid: found.reuse.pid, owned: false });
    log('Using the Mail service already running on', db, 'at', found.reuse.url, `(pid ${found.reuse.pid})`);
    await readAccounts();
    return;
  }
  // Each signed-in account syncs; with none, the service waits for a sign-in.
  const sync = !found.busy;
  if (found.busy) log(`Another Mail command (${found.busy.command}, pid ${found.busy.pid}) is writing ${db}: starting the service without its sync`);
  const fixed = Number(process.env.MAIL_SERVICE_PORT) || null;
  let lastError = null;
  for (let attempt = 1; attempt <= (fixed ? 1 : 2); attempt++) {
    const port = fixed ?? (await svc.freePort());
    // Quit while it started (the window closed), the port's wait included: no other JVM.
    if (quit.underway) throw new Error('Mail quit while its service started');
    const { command, args, env, makeArchive } = svc.serviceCommand({ roots: roots(), port, parentPid: process.pid, sync, secret: SECRET, packaged: app.isPackaged, crashDir: crashDir(), archiveDir: path.join(app.getPath('userData'), 'service-classes'), logError });
    log('Starting the Mail service:', command, args.join(' '));
    const child = spawn(command, args, { env, stdio: ['ignore', 'pipe', 'pipe'] });
    // Until it answers, quitting stops it too (before-quit).
    starting = child;
    const tail = svc.outputTail();
    listen(child, 'service', tail);
    let exited = null;
    let ended = null; // { code, signal } once it has exited; its last output may still be on its way until 'close'
    let drained = false;
    child.on('error', error => {
      exited = `The Mail service could not start (${command}): ${error.message}. ${svc.NEEDS_JAVA}`;
    });
    child.on('exit', (code, signal) => {
      ended = { code, signal };
      setTimeout(() => (drained = true), 1000).unref(); // In case its output never closes.
      (quit.underway ? log : logError)('The Mail service exited:', signal ?? `code ${code}`);
      if (service.child === child) serviceGone(code, signal);
    });
    child.on('close', () => (drained = true));
    const stopped = () => exited ?? (ended && drained ? svc.exitedBeforeAnswer({ ...ended, port, output: tail.text() }) : null);
    const url = `http://127.0.0.1:${port}`;
    try {
      await svc.waitForService(url, { stopped });
      Object.assign(service, { url, child, pid: child.pid, owned: true, sync });
      log('The Mail service answers at', url, sync ? '(syncing)' : '(--no-sync)');
      if (makeArchive) makeArchiveLater(makeArchive, child);
      await readAccounts();
      return;
    } catch (error) {
      lastError = error;
      (quit.underway ? log : logError)(error.message);
      await svc.stopChild(child);
      // It has waited for the other one already.
      if (ended?.code === svc.STORE_IN_USE) break;
    } finally {
      if (starting === child) starting = null;
    }
  }
  throw lastError;
}

/** The JVM making the service's class archive (makeArchive in class-archive.cjs), stopped at quit; the next start tries again. */
let archiving = null;

/** Makes the class archive of the service [child] runs once its start is well over, if it still runs then (#471). */
function makeArchiveLater(make, child) {
  setTimeout(async () => {
    await archiving?.done; // One for a service that stopped meanwhile writes the same files.
    if (!quit.underway && service.child === child) archiving = classArchive.makeArchive(make, { log, logError });
  }, classArchive.MAKE_AFTER_MS).unref();
}

/**
 * The service this app started has stopped while the app runs: say so, and offer to start it again; asked once more,
 * with the reason (error), when that fails.
 */
async function serviceGone(code, signal, error = null) {
  Object.assign(service, { url: null, child: null, pid: null });
  // Asked about if quitting is then called off, or its question answered (quit.cjs).
  const askLater = (why = error) => quit.onceAnswered(() => void serviceGone(code, signal, why));
  if (askLater()) return;
  // Mail's window closed (a Mac, where the app runs on): asked when it reopens, on the splash (reopen). Still hidden,
  // painting on a service now gone: dropped, and asked on the splash, which Mail's window follows as at launch.
  const where = askGoneOn({ page: mainWindow, shown: mainShown(), splash: splash?.win });
  if (!where) {
    stoppedUnseen = { code, signal };
    return;
  }
  if (where.drop) {
    if (mainWindow === where.drop) mainWindow = null;
    where.drop.destroy();
  }
  const options = goneQuestion({ code, signal, error, log: logPath });
  const { response } = await (where.parent ? dialog.showMessageBox(where.parent, options) : dialog.showMessageBox(options));
  if (response !== 0) {
    app.quit();
    // Quit stopped by the Outbox's own question (Cancel): the service is still gone, so ask again. Or called off later, by
    // a message sent as the drafts were saved.
    return askLater() ? undefined : serviceGone(code, signal, error);
  }
  // On the splash: Mail's window follows it, or the failure is said in it, as at launch.
  if (where.onSplash) return void starts.again(openAgain, TRY_AGAIN_MS);
  try {
    await startService();
    // Closed meanwhile and reopened on the splash (a Mac's dock): Mail's window follows it, as at launch.
    if (!mainWindow && splash) return await showPage();
    // The page's requests already go to the new service (app-protocol.cjs reads its address each time): the reload
    // only refreshes what it shows, so it waits out an Outbox that would be lost with the page. One that died is loaded.
    if (!pageLife?.recover('the service started again') && !outboxGuard.waiting()) mainWindow?.webContents.reload();
  } catch (failure) {
    // Quit meanwhile (the window closed, off a Mac): no failure, but asked about again if that is called off (quit.cjs).
    return askLater(failure) ? undefined : serviceGone(code, signal, failure);
  }
}

/**
 * The sign-in as the service says it, every 30 s: Gmail can stop taking a token at any time (revoked, or a testing
 * project's 7 days up). The page hears of it at once (GET /api/events) and says so (mail:accounts-changed); this is for
 * when there is no page, on a Mac with the window closed, or it missed that.
 */
function watchSignIn() {
  const timer = setInterval(async () => {
    if (!service.url) return;
    // The light status: without the counts, which take a while in a large mailbox, and without asking the keyring.
    const refused = svc.refusedIn(await svc.serviceStatus(service.url, 10000, { light: true }));
    // Unknown: they couldn't be read at the start (readAccounts), so neither they nor mail elsewhere has been told.
    if (signIn.state === 'unknown' || (refused && refused.join() !== signIn.refused.map(a => a.email.toLowerCase()).join())) await readAccounts();
  }, 30000);
  timer.unref();
}

/** In development: Vite's dev server on a free port, in service mode, its /api proxy pointed at the service. */
async function startDevServer() {
  if (process.env.MAIL_DEV_URL) return process.env.MAIL_DEV_URL;
  const port = await svc.freePort();
  const vite = path.join(ROOT, 'node_modules', 'vite', 'bin', 'vite.js');
  log('Starting Vite on port', port);
  devServer = spawn(process.execPath, [vite, '--port', String(port), '--strictPort'], {
    cwd: ROOT,
    env: { ...process.env, ELECTRON_RUN_AS_NODE: '1', VITE_MAIL_SOURCE: 'service', MAIL_SERVICE_URL: service.url, MAIL_SERVICE_SECRET: SECRET },
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  listen(devServer, 'vite');
  let exited = null;
  devServer.on('exit', code => {
    exited = `Vite exited with code ${code}`;
  });
  const url = `http://localhost:${port}/`;
  const deadline = Date.now() + 30000;
  while (Date.now() < deadline) {
    if (exited) throw new Error(exited);
    try {
      await fetch(url, { signal: AbortSignal.timeout(1000) });
      return url;
    } catch {
      await new Promise(resolve => setTimeout(resolve, 200));
    }
  }
  // Not left running beside the one Try again starts.
  devServer.kill('SIGTERM');
  throw new Error(`Vite did not answer at ${url}`);
}

/**
 * Tests keep their windows off the person's screen: on an Xvfb screen of their own on Linux (xvfb-run.mjs), in the
 * background elsewhere.
 */
const background = process.env.MAIL_TEST_WINDOWS === 'background';

/**
 * The splash (#57): a small frameless window of its own, on url (starting, or a failed start), shown once it has painted
 * and centred, draggable by its art. On Linux transparent, where the session can, with the page drawing its corners and shadow (splashOptions);
 * the window class is the app's (package.json desktopName), so GNOME's launch feedback ends when it maps. Closing it
 * quits (watchSplash), unless Mail's window has shown.
 */
function createSplash(url = splashUrl(null, { edge: splashEdge(process.platform) })) {
  const options = splashOptions(process.platform);
  const win = new BrowserWindow({
    ...options,
    ...splashPosition(process.platform, options, screen.getPrimaryDisplay().workArea),
    icon: ICON,
    webPreferences: { contextIsolation: true, sandbox: true, preload: path.join(__dirname, 'preload.cjs'), additionalArguments: PACKAGED_ARG },
  });
  const watched = watchSplash(win, { quit: () => app.quit(), fade: fadeSplash, logError });
  splash = watched;
  win.on('closed', () => {
    if (splash === watched) splash = null;
  });
  guardWindow(win.webContents, () => page, link => shell.openExternal(link));
  // Off a Mac, Ctrl+Q quits from the splash too (on a Mac the app menu's Quit does), and nothing else it has a key for.
  if (process.platform !== 'darwin') {
    win.webContents.on('before-input-event', (event, input) => {
      if (offMacKey(input) !== 'quit') return;
      event.preventDefault();
      app.quit();
    });
  }
  win.webContents.on('did-fail-load', (_e, code, desc, failedUrl) => logError('did-fail-load (splash):', JSON.stringify({ code, desc, url: failedUrl })));
  // Its page died: loaded again as it was, as a dead one is a clear window on Linux, with no Try again nor Quit. If it
  // keeps dying, a failed start is said in a dialog; a start under way goes on, and Mail's window follows it.
  const life = createPageLife({
    load: () => win.loadURL(splashUrl(failureShown, { edge: splashEdge(process.platform) })),
    giveUp: () => failureShown && failed(new Error(failureShown.error)),
    leaving: () => quit.underway || win.isDestroyed() || watched.handedOver,
    log: (...args) => log('Splash:', ...args),
    logError: (...args) => logError('Splash:', ...args),
  });
  win.webContents.on('render-process-gone', (_e, details) => life.gone(details));
  showWhenPainted(win, {
    background,
    maximize: false,
    shown: () => {
      timings.splashShown ??= Math.round(performance.now());
      log(`Splash shown, ${timings.splashShown} ms after launch`);
    },
  });
  log('Loading', url);
  win.loadURL(url).catch(() => {});
  return watched;
}

/**
 * The splash fading out, about 150 ms, once Mail's window has shown; none when asked for less motion. On Linux the page
 * fades itself where its window is transparent (start.tsx, mailSplashLeave), and just closes where it isn't, as nothing
 * there can fade; elsewhere the window's opacity steps down.
 */
async function fadeSplash(win) {
  if (process.platform === 'linux') {
    if (!splashEdge(process.platform)) return;
    // A second at most: a page that never answers still has its window closed.
    const fade = win.webContents.executeJavaScript('window.mailSplashLeave ? window.mailSplashLeave() : null');
    await Promise.race([fade, new Promise(resolve => setTimeout(resolve, 1000).unref())]);
    return;
  }
  if (systemPreferences.getAnimationSettings?.().prefersReducedMotion) return;
  const steps = fadeSteps(SPLASH_FADE_MS);
  for (const opacity of steps) {
    if (win.isDestroyed()) return;
    win.setOpacity(opacity);
    await new Promise(resolve => setTimeout(resolve, SPLASH_FADE_MS / steps.length));
  }
}

/** Mail's window when it doesn't fill the screen. */
const USUAL_SIZE = { width: 1280, height: 820 };

/**
 * Mail's window, on url: made hidden, with the page loading in it, shown once it has painted, maximized (at first run,
 * small: firstRunWindow); then the splash, if there is one, fades out and closes (handOver). Never an empty frame first.
 */
function createWindow(url) {
  const win = new BrowserWindow({
    // Shown once the page has painted (handOver): never an empty frame first.
    show: false,
    // The page names the window for what it shows (Desk's useDocumentTitle); until it has, the app's name.
    title: 'Liberation Mail',
    icon: ICON,
    ...USUAL_SIZE,
    minWidth: 760,
    minHeight: 480,
    ...windowBar(process.platform),
    webPreferences: {
      contextIsolation: true,
      sandbox: true,
      preload: path.join(__dirname, 'preload.cjs'),
      // The preload's mailNative.swipeLog: the page records its swipes (MAIL_SWIPE_LOG, below).
      additionalArguments: [...PACKAGED_ARG, ...(SWIPE_LOG ? ['--mail-swipe-log'] : [])],
      // The sounds for new and sent mail (src/sounds.ts) play with no click in the window first.
      autoplayPolicy: 'no-user-gesture-required',
    },
  });
  mainWindow = win;
  mainHandOver = null;
  mainFirstRun = firstRunWindow(win, { area: () => screen.getDisplayMatching(win.getBounds()).workArea, usual: USUAL_SIZE, shown: mainShown, background });
  outboxGuard.reset();
  const life = createPageLife({
    load: () => win.loadURL(page),
    giveUp: signal => void askAboutPage(win, life, signal).catch(error => logError('Could not ask about the page:', error)),
    leaving: () => quit.windowGoing || win.isDestroyed(),
    log,
    logError,
  });
  pageLife = life;
  // Its Outbox lives in its page: closing it with messages waiting, or a draft too large to save, asks first. Then its drafts are saved (a few
  // seconds at most) before the page goes. Off a Mac Mail goes with its window, so that is a quit (quit.cjs).
  // Whether the page answered as the window closed: if not, its Compose windows stay counted as not answered (#489).
  let closeAnswered = true;
  win.on('close', event => quit.beforeClose(event, {
    last: process.platform !== 'darwin',
    saveDrafts: async () => {
      const flushed = await draftFlush.flush(life.isUp ? win.webContents : null);
      logFlush('Closing', flushed);
      closeAnswered = flushed.answered;
    },
    close: () => win.isDestroyed() || win.close(),
  }));
  // The window's state, for the controls the page draws: told on each change.
  const tell = () => !win.isDestroyed() && !win.webContents.isCrashed() && win.webContents.send('mail:window-state', windowState(win));
  for (const change of ['focus', 'blur', 'maximize', 'unmaximize', 'enter-full-screen', 'leave-full-screen']) win.on(change, tell);
  win.on('closed', () => {
    if (mainWindow !== win) return;
    mainWindow = null;
    // Its Outbox went with it, as agreed: nothing to ask about at a later quit (a Mac). Its Compose windows too, their
    // drafts saved as it closed; unless its page didn't answer then, so a later quit says so (draft-flush.cjs).
    outboxGuard.reset();
    quit.closed();
    composing.closed(closeAnswered);
  });

  // A link out of Mail, or a new window, opens in the browser: the window stays on Mail's own page (in development
  // Vite's, known only once it has started: read as it is now).
  guardWindow(win.webContents, () => page, link => shell.openExternal(link));

  // Off a Mac the page draws Desk's menu bar: the keys the native bar's roles answered are answered here.
  if (process.platform !== 'darwin') {
    win.webContents.on('before-input-event', (event, input) => {
      const action = offMacKey(input);
      if (!action) return;
      event.preventDefault();
      runKey(win, action, () => app.quit());
    });
  }
  // The page's title names the app as a browser tab needs; the window names only what it shows (HIG).
  win.on('page-title-updated', (event, title) => {
    event.preventDefault();
    win.setTitle(windowTitle(title, app.getName()));
  });
  win.webContents.on('did-fail-load', (_e, code, desc, url) => logError('did-fail-load:', JSON.stringify({ code, desc, url })));
  win.webContents.on('render-process-gone', (_e, details) => {
    // Before it showed: said in the splash (handOver, below).
    if (!mainShown()) return logError('The page stopped:', JSON.stringify(details));
    // What it held is gone with it: its Outbox (its messages are kept), a flush it was asked for, and a Mac's menus, which would
    // reach no one; the page loaded again publishes its own.
    const waited = outboxGuard.gone(); // { kept, notKept }
    quit.emptied();
    draftFlush.gone();
    if (drawn.win === win) {
      drawn = { win: null, bar: null, inTextField: false };
      setMenu();
    }
    life.gone(details);
    if (waited.kept && !quit.underway) log(`Its Outbox held ${waited.kept} message(s), kept`);
    if (waited.notKept) logError(`Its Outbox held ${waited.notKept} message(s) kept nowhere else, which may not have been sent`);
  });
  win.webContents.on('did-finish-load', () => tellSignIn());

  // MAIL_SWIPE_LOG=1: the page records each wheel step a row gets, and what the swipe made of it (src/swipe.tsx), as
  // `swipe-log {json}` lines, which land in the app's log and on its stdout, to replay as a test (#220).
  if (SWIPE_LOG) {
    log('swipe-log on');
    win.webContents.on('console-message', (event, _level, legacy) => {
      const message = String(event?.message ?? legacy ?? '');
      if (message.startsWith('swipe-log ')) log(message);
    });
  }

  mainHandOver = handOver(win, {
    background,
    maximize: () => !mainFirstRun.small,
    closeSplash: () => splash?.close(),
    shown: () => {
      timings.windowShown ??= Math.round(performance.now());
      log(`Window shown, ${timings.windowShown} ms after launch`);
      tellSignIn();
    },
    late: () => logError("Mail's page had not painted; showing its window anyway"),
    // Mail's page stopped before it showed: said in the splash, as a failed start is; with none, a dialog.
    stopped: details => {
      if (quit.underway) return;
      const error = new Error(`Mail's page stopped before it showed (${details?.reason ?? 'unknown'}).`);
      void showFailure(error).catch(() => false).then(said => said || failed(error));
    },
  });
  log('Loading', url);
  // Its failure is did-fail-load's, logged above.
  win.loadURL(url).catch(() => {});
  if (process.env.ELECTRON_DEVTOOLS === '1') win.webContents.openDevTools({ mode: 'detach' });
  return win;
}

/**
 * Mail's page keeps dying (page-life.cjs): the person is asked, on Mail's window if it can be seen, else on none, so the
 * question is. Show log asks again after. Loaded again meanwhile (Mail opened again: signal), the question goes, and
 * what a dialog closed that way answers means nothing.
 */
async function askAboutPage(win, life, signal) {
  // A question about quitting closes as the page dies (quit.cjs emptied), and Mail goes.
  await new Promise(setImmediate);
  for (;;) {
    if (signal.aborted || quit.underway || win.isDestroyed()) return;
    const options = { ...pageQuestion({ unsent: outboxGuard.lost, log: logPath }), signal };
    const { response } = await (win.isVisible() ? dialog.showMessageBox(win, options) : dialog.showMessageBox(options));
    if (signal.aborted || quit.underway || win.isDestroyed()) return;
    if (response === 0) return void life.recover('Try again');
    if (response !== 1) return app.quit();
    shell.showItemInFolder(logPath);
  }
}

/**
 * A failed start in the splash: the error, the log's path, Show log, Quit (closing it quits, on a Mac too) and Try again
 * (openAgain). False with no splash to say it in, or in an end-to-end run, which has no one to read it: its result says
 * it instead.
 */
async function showFailure(error) {
  const win = splash?.win;
  if (E2E || !win || win.isDestroyed()) return false;
  log('Showing the failed start in the splash');
  failureShown = { error: error?.message ?? String(error), log: logPath };
  await splashSay(win, failureShown);
  if (!win.isDestroyed() && !win.isVisible()) win.show();
  return true;
}

/**
 * The splash for another start (#56): the one open, back to starting if it says a failure. Mail's window whose page
 * stopped before it showed goes, so a new one is made. False with no splash.
 */
function openAgain() {
  const win = splash?.win;
  if (!win || win.isDestroyed()) return false;
  if (mainWindow && !mainShown()) {
    const dead = mainWindow;
    mainWindow = null;
    dead.destroy();
  }
  if (!failureShown) return true;
  failureShown = null;
  log('Starting Mail again');
  splashSay(win, null).catch(error => logError('Could not say in the splash that Mail is starting:', error));
  return true;
}

/**
 * The splash saying a failure, or with null that Mail is starting: in its page as it is (start.tsx, mailSplashSay), as
 * loading the page again shows a clear window for a frame or two. Loaded again only when the page doesn't answer.
 */
async function splashSay(win, failure) {
  await settled(win);
  if (win.isDestroyed()) return;
  const said = win.webContents.isCrashed() ? false : await Promise.race([
    win.webContents.executeJavaScript(`window.mailSplashSay ? window.mailSplashSay(${JSON.stringify(failure)}) : false`).catch(() => false),
    new Promise(resolve => setTimeout(resolve, 1000, false).unref()),
  ]);
  if (!said && !win.isDestroyed()) await win.loadURL(splashUrl(failure, { edge: splashEdge(process.platform) }));
}

/** Until what the window is loading has loaded: a load cut short by the next fails with ERR_ABORTED. */
function settled(win) {
  return win.webContents.isLoading() ? new Promise(resolve => win.webContents.once('did-stop-loading', resolve)) : Promise.resolve();
}

/**
 * Mail's window, made hidden on Mail's page and shown once it has painted, the splash closing after it (createWindow).
 * Not when the splash was closed meanwhile (Mail is quitting), nor over a window already open (pageStep), nor once the
 * service has stopped since it answered (the splash asks, serviceGone). Then, for e2e.mjs, what it shows.
 */
async function showPage() {
  if (quit.underway) return;
  const step = pageStep({ page: mainWindow, shown: mainShown(), answering: !!service.url });
  // The service stopped since it answered: the splash asks (serviceGone); with none to ask on, Mail's window asks.
  if (!step) return void (stoppedUnseen && reopen());
  if (step === 'painting') return;
  if (step === 'focus') {
    mainWindow.focus();
    return void splash?.close();
  }
  const win = createWindow(page);
  if (E2E) void runE2E(win);
}

/*
 * The app's menu bar: on a Mac, the page's menus (Desk's MenuHost, preload.cjs) among the app's own. Off a Mac none: the
 * page draws Desk's menu bar, with its app menu (About Liberation Mail, Settings… Ctrl+,), as in a browser tab.
 */
const sublabels = showsSublabels(process.platform, process.getSystemVersion?.() ?? '');
function setMenu(win = null, menus = [], inTextField = false) {
  const choose = id => {
    if (!win || win.isDestroyed()) return;
    // The call, with nothing in it, says that the person has just done something in the page (opensChooser).
    if (opensChooser(id)) win.webContents.executeJavaScript('void 0', true).catch(() => {});
    win.webContents.send('mail:menu', id);
  };
  const items = list => pageItems(list, choose, { sublabels });
  const template = menuTemplate({ platform: process.platform, name: app.getName(), menus, items, showLog: () => shell.showItemInFolder(logPath), inTextField });
  Menu.setApplicationMenu(template ? Menu.buildFromTemplate(template) : null);
}

const fromPage = event => ownPage(event.senderFrame?.url, page);
/** The splash's own page: always the app's (mail-app://mail), also in development, once `page` is Vite's address. */
const fromSplash = event => event.sender === splash?.win.webContents && ownPage(event.senderFrame?.url, ORIGIN);
/** Mail's page, or the splash's: its Quit and Show log are asked for too. */
const fromPageOrSplash = event => fromPage(event) || fromSplash(event);

// Drafts not yet saved: closing the window or quitting asks the page to save them first, and waits (draft-flush.cjs).
const draftFlush = createDraftFlush();
ipcMain.on('mail:drafts-flushed', (event, id, unsaved, saved) => {
  if (fromPage(event)) draftFlush.done(id, unsaved, saved);
});
// How many Compose windows the page has open, in the log as it changes, so quitting's line can say what had no answer.
const composing = composeWindows({ log });
ipcMain.on('mail:compose-windows', (event, count) => fromPage(event) && composing.told(count));
// The page was slow to answer a click or a key, or the service a request of its (slow-window.cjs).
ipcMain.on('mail:slow-window', (event, what, waited, worked, drawn) => fromPage(event) && slow.told(what, waited, worked, drawn));
/** What a flush left unsaved, in the log by draft id only. */
const logFlush = (when, { answered, unsaved }) => {
  if (!answered) log(`${when}: the page did not confirm its drafts were saved`);
  else if (unsaved.length) log(`${when}: the Mail service didn't take ${unsaved.length} draft(s), kept by the app until it does:`, unsaved.join(' '));
};
/** New versions (updates-app.cjs), once the app is ready. */
let updates = null;
const tellUpdates = state => mainWindow && !mainWindow.webContents.isCrashed() && mainWindow.webContents.send('mail:updates', state);

// Messages still in the page's Outbox, or drafts too large to save: closing the window or quitting asks first
// (outbox-guard.cjs).
const unsaid = keptUnsaid(path.join(app.getPath('userData'), 'kept-messages'), { logError });
// Not showMessageBoxSync: nothing else in Mail runs while that is open, so a SIGTERM would wait for as long as nobody answers (#541).
async function askOutbox(options, signal) {
  if (mainWindow) toBeSeen(mainWindow, app);
  const { response } = await (mainWindow ? dialog.showMessageBox(mainWindow, { ...options, signal }) : dialog.showMessageBox({ ...options, signal }));
  setImmediate(tellSignIn); // What it kept back.
  return response;
}
const outboxGuard = createOutboxGuard(askOutbox, { before: unsaid.get() });
// The Outbox's life in the log (#664): the page's lines, and its count whenever that changes.
const outboxLog = outboxLines({ log });
ipcMain.on('mail:outbox-log', (event, line) => fromPage(event) && outboxLog.told(line));
ipcMain.on('mail:outbox', (event, count, drafts, unkept, noDraft) => {
  if (!fromPage(event)) return;
  outboxGuard.report(count, drafts, unkept, noDraft);
  outboxLog.counted(count);
  quit.recheck();
  // Said as the page starts, once it hears what it is told: one that died is back (page-life.cjs).
  if (event.sender === mainWindow?.webContents) pageLife?.up();
});
// The page loaded again after one that died, or after a quit from outside: how many messages waited in that one's Outbox, told once.
ipcMain.handle('mail:lost-outbox', event => {
  // Not to a page about to go, which nobody will read it in: what a quit from outside left is said by the next start.
  if (!fromPage(event) || quit.underway) return 0;
  unsaid.set(0);
  return outboxGuard.takeLost();
});
ipcMain.on('mail:lost-still-open', (event, count) => fromPage(event) && outboxGuard.stillOpen(count));

let drawn = { win: null, bar: null, inTextField: false };
// inTextField: focus is in a text field, which then keeps its keys (native-menus.cjs); the preload says when it changes.
ipcMain.on('mail:menus', (event, menus, inTextField) => {
  const win = BrowserWindow.fromWebContents(event.sender);
  if (process.platform !== 'darwin' || !win || !fromPage(event) || !Array.isArray(menus)) return;
  const next = { win, bar: JSON.stringify(menus), inTextField: inTextField === true };
  if (rebuildsBar(drawn, next)) setMenu(win, menus, next.inTextField);
  drawn = next;
});
/** What the page's window controls show: the HostWindowState Desk's menu bar reads. */
function windowState(win) {
  return { focused: win.isFocused(), zoomed: win.isMaximized(), fullScreen: win.isFullScreen() };
}

// The app menu's Quit, where the page draws it (off a Mac): as Ctrl+Q, so messages waiting and drafts are seen to first.
ipcMain.on('mail:quit', event => {
  if (fromPage(event)) app.quit();
});
// The page's own controls for its window (desk issue): only from Mail's page or the splash's, only on the window it is in.
ipcMain.on('mail:window', (event, act) => {
  const win = BrowserWindow.fromWebContents(event.sender);
  if (!win || !fromPageOrSplash(event)) return;
  if (act === 'minimize') win.minimize();
  else if (act === 'zoom') win.isMaximized() ? win.unmaximize() : win.maximize();
  else if (act === 'close') win.close();
});
// View's Zoom in, Zoom out and Actual size, in the page's own menu on every platform.
ipcMain.on('mail:zoom', (event, what) => {
  if (fromPage(event)) event.sender.setZoomLevel(zoomLevel(event.sender.getZoomLevel(), what));
});
// Whether first run shows, which the window is small for. Asked with an answer awaited, so it is known before the page paints.
ipcMain.on('mail:first-run', (event, first) => {
  event.returnValue = null;
  if (fromPage(event) && BrowserWindow.fromWebContents(event.sender) === mainWindow) mainFirstRun?.told(first === true);
});
ipcMain.on('mail:window-state', event => {
  const win = BrowserWindow.fromWebContents(event.sender);
  event.returnValue = win && fromPageOrSplash(event) ? windowState(win) : null;
});

ipcMain.handle('mail:sign-in', event => (fromPage(event) ? signIn : null));
ipcMain.handle('mail:start-sign-in', async (event, contacts, email) => {
  if (!fromPage(event)) return null;
  const result = await startSignIn(typeof contacts === 'string' ? contacts : null, null, typeof email === 'string' ? email : null);
  if (result.error) log('Sign-in:', result.error);
  return result;
});
ipcMain.handle('mail:start-microsoft-sign-in', async (event, again) => {
  if (!fromPage(event)) return null;
  const result = await startSignIn(null, { again: typeof again === 'string' ? again : null });
  if (result.error) log('Sign-in:', result.error);
  return result;
});
// The page says the accounts changed (a sign-in finished or stopped working, or a sign-out): the app's sign-in state follows.
ipcMain.on('mail:accounts-changed', event => {
  if (fromPage(event)) void readAccounts();
});
// The page's copies of drafts the service hasn't taken, of Discards it hasn't answered and of the Outbox's messages that
// are no draft, in files of the app's rather than the page's localStorage, so signing out can delete them (#814,
// page-copies.cjs). Read whole once as the page starts; then each change, in the order the page makes them.
const pageCopies = createPageCopies(path.join(app.getPath('userData'), 'page-copies'), { logError });
ipcMain.on('mail:page-copies', event => {
  event.returnValue = fromPage(event) ? pageCopies.list() : [];
});
// Answered: true once kept, else what is kept of that copy instead (the one before, or none), which the preload then
// holds, and the page can say of a message that isn't (preload.cjs onUnkept).
ipcMain.handle('mail:page-copy-put', (event, kind, id, account, value) => {
  if (!fromPage(event)) return false;
  return pageCopies.put(kind, id, account, value) || { value: pageCopies.get(kind, id) };
});
ipcMain.on('mail:page-copy-remove', (event, kind, id) => fromPage(event) && pageCopies.remove(kind, id));
// Copies the page kept in its localStorage before: answered once each is in a file, so the page removes them only then.
ipcMain.on('mail:page-copies-adopt', (event, copies) => {
  event.returnValue = fromPage(event) && pageCopies.adopt(copies);
});
// The page's whole localStorage cleared, for the page to write again what it keeps (src/pageStorage.ts): Chromium then
// writes its database anew, without the values removed from it (StoragePartitionImpl::ClearData with no origin and all
// time runs LocalStorageImpl::CleanUpStorage, which rewrites the LevelDB). Cleared for one origin, they would stay.
// The page waits for the answer (sendSync), so nothing of it reads the storage cleared, or writes to it, before it has
// written it again. 10 s at most, so a clear that never ends can't hold the page up for good; one done later is told
// to the page then ('mail:page-storage-cleared'), which writes back what it kept, as it would have. One at a time: one
// asked for while another is under way is answered false at once, so the page that asked last (with what it read last)
// hears of the one that ends, and none ends after a later one was written back.
let clearingPageStorage = false;
ipcMain.on('mail:clear-page-storage', event => {
  if (!fromPage(event) || clearingPageStorage) {
    if (clearingPageStorage) logError('The page’s storage is being cleared already');
    event.returnValue = false;
    return;
  }
  clearingPageStorage = true;
  let answered = false;
  const page = event.sender;
  const answer = value => {
    if (answered) return;
    answered = true;
    event.returnValue = value;
  };
  const late = setTimeout(() => {
    logError('The page’s storage was not cleared in 10 s');
    answer(false);
  }, 10000);
  session.defaultSession.clearStorageData({ storages: ['localstorage'] }).then(
    () => {
      if (!answered) return answer(true);
      logError('The page’s storage was cleared after 10 s');
      if (!page.isDestroyed()) page.send('mail:page-storage-cleared');
    },
    error => {
      logError('The page’s storage could not be cleared:', error);
      answer(false);
    },
  ).finally(() => {
    clearTimeout(late);
    clearingPageStorage = false;
  });
});
// A sign-in the page saw complete (Google's, Microsoft's, IMAP's, GNOME's): the account's id and address, whose copies
// are kept again. With a time, an account the service lists as signed in to then: kept again only when that is later
// than its sign-out (#844), as the list may have been asked for before it (src/accounts.ts signedInTo, heardOf).
ipcMain.on('mail:signed-in', (event, addresses, at) => fromPage(event) && pageCopies.signedIn(addresses, at ?? null));
// The accounts asked to be signed out of that no page said were, for a page loaded since (signed-out.cjs).
ipcMain.on('mail:signing-out', event => {
  event.returnValue = fromPage(event) ? clearer.unanswered() : [];
});
// An account was signed out of: signing out erases the account's data from disk, not only from Mail's view. Its copies'
// files go (page-copies.cjs), its files opened from Mail, and what Chromium keeps: its cache, which keeps the pictures of
// mail shown with its pictures loaded, with the cookies those set (signed-out.cjs, #819; Mail's own page keeps none). The
// page then has its localStorage cleared and written again ('mail:clear-page-storage').
ipcMain.on('mail:signed-out', (event, account, copies, at) => {
  if (!fromPage(event)) return;
  // The copies kept under its id, and under its address when no other account has that (the page tells): none kept
  // under them again until a sign-in to it completes ('mail:signed-in'), or Mail starts again.
  for (const c of Array.isArray(copies) ? copies : []) if (typeof c === 'string') pageCopies.eraseAccount(c, at ?? null);
  // The account's id as the service has it: the note of sign-outs under way and the opened files name it so.
  if (typeof account !== 'string') return;
  void clearer.clear(account).catch(error => logError('Clearing the cache after a sign-out:', error));
  try {
    keptFiles.add(opener.forgetAccount(account));
    // Said now, not at the next start.
    event.sender.send('mail:files-kept');
  } catch (error) {
    logError('Clearing opened files:', error);
  }
});
ipcMain.handle('mail:service', event => {
  if (!fromPage(event)) return null;
  return { port: service.url ? Number(new URL(service.url).port) : null, reused: !service.owned && !!service.url, syncing: service.owned ? service.sync : null };
});
ipcMain.on('mail:show-log', event => {
  if (fromPageOrSplash(event)) shell.showItemInFolder(logPath);
});
// The splash's Try again (#56): only while it says a failure, so a second press does nothing.
ipcMain.on('mail:try-again', event => {
  if (fromSplash(event) && failureShown && !quit.underway) void starts.again(openAgain, TRY_AGAIN_MS);
});
const clearer = createClearer({ note: path.join(app.getPath('userData'), 'signing-out'), session: () => session.defaultSession, logError });
// Quick Look's Open: the file fetched from the service by the app, kept owner-only, opened in the system's app for it.
const opener = createOpener({ service: () => service.url, openPath: p => shell.openPath(p), log, keepIn: () => app.getPath('downloads'), mailFiles: () => ['files', 'outgoing'].map(d => path.join(path.dirname(svc.paths().db), d)) });
// Files opened that way and changed all the same: kept, and said once, as Mail starts or an account is signed out of (the page's sayKeptFiles).
const keptFiles = keptNote(path.join(app.getPath('userData'), 'kept-files'), { logError });
ipcMain.handle('mail:kept-files', event => (fromPage(event) && !quit.underway ? keptFiles.take() : []));
ipcMain.handle('mail:open-file', async (event, id, name) => {
  if (!fromPage(event)) return null;
  try {
    return await opener.open(id, name);
  } catch (error) {
    logError('Open:', error);
    return { error: 'Mail couldn’t open the file. Save it, then open it from your files.' };
  }
});

// Add to calendar: an invitation sent from Mail (#238), or one answered yes or maybe (#289), its PUBLISH copy opened
// with the system's calendar app.
ipcMain.handle('mail:add-to-calendar', async (event, id) => {
  if (!fromPage(event)) return null;
  try {
    return await opener.openCalendar(id);
  } catch (error) {
    logError('Add to calendar:', error);
    return { error: 'Mail couldn’t hand the event to your calendar app.' };
  }
});

// New mail's sound is about to play (src/sounds.ts): a yes or no, whatever the page sends (do-not-disturb.cjs).
ipcMain.handle('mail:do-not-disturb', event => fromPage(event) && doNotDisturb());

/**
 * For electron/e2e.mjs: once the page has loaded and asked the service for its threads, what the app shows, as JSON
 * in MAIL_E2E, and a picture in MAIL_E2E_SHOT; then quit, as a person would.
 */
async function runE2E(win) {
  const result = { ok: false };
  try {
    // Until Mail's page has loaded: did-stop-loading, which comes after did-finish-load (that one may have been already).
    await new Promise(resolve => (win.webContents.isLoading() ? win.webContents.once('did-stop-loading', resolve) : resolve()));
    // When the splash showed, when the service answered and when Mail's window showed, in ms from launch (#51, #57).
    result.timings = timings;
    await new Promise(resolve => setTimeout(resolve, Number(process.env.MAIL_E2E_SETTLE_MS || 3000)));
    // Mail's window shown and the splash gone by now: one window, Mail's.
    result.windows = BrowserWindow.getAllWindows().length;
    result.splashOpen = !!splash;
    const fromPageResult = await win.webContents.executeJavaScript(`(async () => {
      // The light status, as the app asks for it: the counts aren't shown anywhere.
      const res = await fetch('/api/sync/status?light=1');
      return { status: res.status, body: await res.json(), title: document.title, native: typeof window.mailNative, saysPackaged: window.mailNative?.packaged,
        signIn: await window.mailNative?.signIn(), service: await window.mailNative?.service(),
        menubar: !!document.querySelector('[role="menubar"]') };
    })()`);
    Object.assign(result, fromPageResult, { spellcheck: { languages: session.defaultSession.getSpellCheckerLanguages(), bundled: dictionaries.languages, ...spelling }, version: app.getVersion(), packaged: app.isPackaged, windowTitle: win.getTitle(), servicePid: service.pid, owned: service.owned, page, ok: true });
    if (process.env.MAIL_E2E_SHOT) fs.writeFileSync(process.env.MAIL_E2E_SHOT, (await win.webContents.capturePage()).toPNG());
  } catch (error) {
    result.error = String(error?.stack ?? error);
  }
  fs.writeFileSync(E2E, JSON.stringify(result, null, 2));
  app.quit();
}

/** A start that failed, said once the window can't: a dialog, or for e2e.mjs its result. Then Mail quits. */
function failed(error) {
  if (E2E) fs.writeFileSync(E2E, JSON.stringify({ ok: false, error: String(error?.message ?? error) }));
  else dialog.showErrorBox('Mail could not start', `${error?.message ?? error}\n\nThe log is at ${logPath}.`);
  app.quit();
}

/**
 * What Mail's window needs: the service, unless the one this app started still runs (a start can fail after it
 * answered), and the page. Run again by Try again.
 */
async function start() {
  if (!service.child) await startService();
  timings.serviceAnswered ??= Math.round(performance.now());
  log(`The service answered ${Math.round(performance.now())} ms after launch`);
  // The page is known from before: only the service had stopped, or the page itself.
  if (started) return;
  if (isDev) page = await startDevServer();
  else {
    const index = path.join(__dirname, 'ui', 'index.html');
    if (!fs.existsSync(index)) throw new Error(`Mail's page is not built: run npm run build:electron (no ${index})`);
  }
  watchSignIn();
  // What earlier runs' Open left in the temp folder.
  try {
    keptFiles.add(opener.clean({ signedOut: clearer.signedOut(accountsRead) }));
  } catch (error) {
    logError('Clearing opened files:', error);
  }
  // What a sign-out left that Mail stopped in the middle of.
  clearer.clearLeft().catch(error => logError('Clearing the cache after a sign-out:', error));
  started = true;
}

const starts = oneStart((openSplash, minMs = 0) => startUp({ openSplash, start, showPage, showFailure, failed, logError, quitting: () => quit.underway, minMs }));

app.whenReady().then(async () => {
  // First, before any window: the download URL is the bundled folder, never Google's.
  spelling = spellcheck.useBundled(session.defaultSession, { from: dictionaries.from, log });
  // Before the splash, which is served as Mail's page is; /api/* answers 503 until the service does.
  const ui = path.join(__dirname, 'ui');
  protocol.handle(SCHEME, appHandler({ root: ui, service: () => service.url, secret: SECRET, answered: slow.answered, signingOut: clearer.noted }));
  if (process.platform === 'darwin' && !app.isPackaged && fs.existsSync(ICON)) app.dock.setIcon(ICON);
  setMenu();
  updates = connectUpdates({ fromPage, send: tellUpdates, quitting: quit, log });
  // Once ready, so after Electron's own handlers, which these replace (quit.cjs).
  quitOnSignals({ quitting: quit, log });
  // The splash at once (#51, #57), until Mail's window has shown. With no UI built (development before its first
  // build) nothing shows until Mail's window, and a failure is a dialog.
  await starts.begin(() => {
    if (!fs.existsSync(path.join(ui, SPLASH_PAGE))) return false;
    const { win } = createSplash();
    // For e2e.mjs: a picture of the splash once it has painted (MAIL_E2E_SPLASH_SHOT).
    if (E2E && process.env.MAIL_E2E_SPLASH_SHOT) {
      win.once('show', () => setTimeout(() => {
        if (!win.isDestroyed()) win.webContents.capturePage().then(image => fs.writeFileSync(process.env.MAIL_E2E_SPLASH_SHOT, image.toPNG()), error => logError('Splash picture:', error));
      }, 300));
    }
    return true;
  });
});

app.on('window-all-closed', () => {
  if (process.platform !== 'darwin') app.quit();
});

/**
 * The dock (activate) or a second launch, on a Mac with Mail's window closed: it comes back, on Mail's page. Closed when
 * the service then stopped, the splash shows instead, and asks to start it again as Mail's window would have
 * (serviceGone); Mail's window follows it, as at launch. (Closing the splash itself quits: watchSplash.)
 */
function reopen() {
  if (quit.underway || !app.isReady()) return;
  // The dock, with Mail's window there and its page dead (page-life.cjs).
  recoverPage();
  const hasSplash = fs.existsSync(path.join(__dirname, 'ui', SPLASH_PAGE));
  const what = reopenAt({ windows: BrowserWindow.getAllWindows().length, started: started && !!service.url, stopped: !!stoppedUnseen, splash: hasSplash });
  if (!what) return;
  const win = what === 'splash' ? createSplash().win : createWindow(page);
  // Asked once it shows: closed before that, the next reopen asks instead.
  if (stoppedUnseen) {
    win.once('show', () => {
      const gone = stoppedUnseen;
      stoppedUnseen = null;
      if (gone) void serviceGone(gone.code, gone.signal);
    });
  }
}
app.on('activate', reopen);

/*
 * Quitting (quit.cjs) stops what this app started, and waits for the service to have exited (SIGTERM, or asked on
 * Windows, then SIGKILL after 5 s: stopChild), so no JVM is left on the database. A service this app found running is
 * left as it was. Restart to update goes the same way, and installs once all of it has stopped.
 */
const quit = createQuit({
  outbox: outboxGuard,
  leaving: () => log('Quitting'),
  stayed: was => {
    if (was.phase === 'leaving') log('Not quitting after all');
    updates?.stayed();
  },
  // The page's drafts saved first, while the service is still there to keep them. Only a page that has shown has any
  // (shownPage): quitting doesn't wait up to FLUSH_TIMEOUT_MS on one still hidden, painting.
  // Nor on one that died, until it is back.
  saveDrafts: async () => {
    // While it can still be written in, so first.
    await outOfFullScreen(mainWindow);
    const flushing = pageLife?.isUp ? shownPage(mainWindow, mainHandOver?.shown) : null;
    const flushed = await draftFlush.flush(flushing?.webContents);
    // Counts only, so a restart from outside can tell from the log that no draft was lost (#489).
    log(quitLine(flushed, composing.open));
    if (flushing) logFlush('Quitting', flushed);
  },
  hide: () => mainWindow?.hide(),
  stopService: leaving => {
    const { count: left, toSay } = outboxGuard.leftUnasked(leaving);
    // Asked about or not: what the page last said its Outbox held (#664).
    log(`Quitting: Outbox: ${outboxLog.waiting} waiting`);
    if (left) {
      log(`Quitting: ${left} waiting ${left === 1 ? 'message' : 'messages'} kept`);
      unsaid.set(toSay);
    }
    devServer?.kill('SIGTERM');
    archiving?.stop();
    const running = service.owned ? service.child : null;
    const child = running ?? starting;
    if (child) log('Stopping the Mail service', `(pid ${child.pid})`);
    // The archive's JVM too: on Windows an installer can't replace a java.exe that runs.
    return Promise.all([svc.stopChild(child, { ask: running && svc.stopRequest({ url: service.url, secret: SECRET, log }) }), archiving?.done]);
  },
  stopped: () => {
    opener.forget({ settled: OPENING_MS });
    keptFiles.add(opener.keepChanged());
    log(quit.installing ? 'Mail stopped, to be updated' : 'Mail quit');
    if (!quit.installing) logStream.end();
  },
  quit: () => app.quit(),
  exit: () => app.exit(0),
  // All is saved and stopped. A Mac puts the new version in place as Mail goes; elsewhere Mail opens again as it was.
  notInstalled: () => {
    if (process.platform !== 'darwin') app.relaunch();
    app.exit(0);
  },
  logError,
});
app.on('before-quit', event => quit.beforeQuit(event));

// Last resort, as the process goes: nothing this app started outlives it.
process.on('exit', () => {
  archiving?.stop();
  for (const child of [service.owned ? service.child : null, starting, devServer]) {
    if (child && child.exitCode === null && child.signalCode === null) child.kill('SIGKILL');
  }
});
