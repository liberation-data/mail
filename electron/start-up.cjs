// start-up.cjs: the order Mail starts in, as a person sees it (#51, #57). A splash comes first (start.html: Mail's
// artwork, its name, what is happening, the version), a small frameless window of its own, shown once it has painted;
// then the Mail service, which can take seconds on a large mailbox; then Mail's window, made hidden with Mail's page
// loading in it, shown once that has painted, and only then the splash faded out and closed. A start that fails says
// so in the splash, with the log's path, and can be tried again there (#56); a dialog only when there is no splash to
// say it in. Apart from main.cjs,
// which needs Electron, so a test can drive it (start-up.test.mjs).
'use strict';

const { ORIGIN } = require('./app-protocol.cjs');

/** The splash's page, in the built UI beside index.html (vite.config.ts). */
const SPLASH_PAGE = 'start.html';

/** The splash as a person sees it, in CSS pixels. */
const SPLASH_SIZE = { width: 640, height: 400 };

/**
 * Around the splash on Linux, where it draws its own rounded corners and shadow: a transparent window, this much
 * bigger on each side than the splash, for the shadow to fall in (Mutter draws none for a window with an alpha
 * channel). The page reads it from its address (splashUrl), so the two agree.
 */
const LINUX_EDGE = 24;

/** How long the splash fades out for once Mail's window shows; none when asked for less motion. */
const SPLASH_FADE_MS = 150;

/** How long the splash says Mail is starting, at least, once Try again is pressed: less reads as a flash. */
const TRY_AGAIN_MS = 600;

/**
 * The Linux desktops whose X11 session always draws windows through a compositor (KDE's and Deepin's unless switched
 * off), as XDG_CURRENT_DESKTOP names them. Elsewhere on X11 it is the person's own choice, or there is none.
 */
const COMPOSITED = new Set(['gnome', 'gnome-classic', 'unity', 'kde', 'x-cinnamon', 'cinnamon', 'budgie', 'pantheon', 'deepin']);

/**
 * Whether a window can be see-through in this Linux session: always on Wayland, and on X11 where a compositor is known to
 * run. With none, the clear edge around the splash would be black (#61). Told from the session's name, as neither
 * Electron nor its page says; one it doesn't know has an opaque splash, which looks right with a compositor too.
 */
const seeThrough = env => {
  if (env.WAYLAND_DISPLAY) return true;
  const names = (env.XDG_CURRENT_DESKTOP ?? '').toLowerCase().split(':');
  // GNOME Flashback names GNOME too (GNOME-Flashback:GNOME), but its window manager is Metacity, whose compositor can be off, or i3.
  return !names.includes('gnome-flashback') && names.some(name => COMPOSITED.has(name));
};

/** The splash's edge on a platform, for splashUrl: none where the window is not see-through. */
const splashEdge = (platform, env = process.env) => (platform === 'linux' && seeThrough(env) ? LINUX_EDGE : 0);

/**
 * The splash's window on a platform. A Mac rounds a frameless window's corners and shadows it itself, and Windows 11
 * does as well (Windows 10 draws it square, with its shadow); on Linux the window is transparent and the page draws
 * the corners and the shadow (start.tsx, mail.css), or, where it can't be see-through, opaque and no bigger than its
 * art: square, unless a compositor runs after all and the window manager takes _GTK_FRAME_EXTENTS, when Electron rounds
 * and shadows it (hasShadow). It has no taskbar entry on Windows; on Linux it keeps one, as
 * GNOME counts only windows with one as the app's (Shell's window tracker): without it the launch's feedback would end
 * with nothing to show for it, and the dock would offer to launch Mail again. A Mac's dock icon is the app's anyway.
 * Not resizable, not maximizable, never full screen: it is the size of its art.
 */
function splashOptions(platform, env = process.env) {
  const edge = splashEdge(platform, env);
  return {
    width: SPLASH_SIZE.width + 2 * edge,
    height: SPLASH_SIZE.height + 2 * edge,
    useContentSize: true,
    center: true,
    frame: false,
    resizable: false,
    minimizable: false,
    maximizable: false,
    fullscreenable: false,
    show: false,
    title: 'Liberation Mail',
    skipTaskbar: platform === 'win32',
    ...(edge ? { transparent: true, backgroundColor: '#00000000', hasShadow: false } : { hasShadow: true }),
  };
}

/**
 * Where the splash goes on a Mac, given its size and the screen's work area (less the menu bar and the Dock), which
 * Mail's window then fills: its middle. A Mac's own centring (center: true) puts a window well above it. Elsewhere
 * nothing: center is the middle there.
 */
function splashPosition(platform, { width, height }, area) {
  if (platform !== 'darwin') return {};
  return { x: Math.round(area.x + (area.width - width) / 2), y: Math.round(area.y + (area.height - height) / 2) };
}

/** Mail's window while first run shows (src/firstLook.tsx), in CSS pixels: as narrow as Mail's window goes, and as high as what it asks. */
const FIRST_RUN_SIZE = { width: 760, height: 992 };

/** A window of a size in the middle of the screen's work area, and no higher than that part of it (first run's never looks full). */
function centred(size, area, part = 1) {
  const width = Math.min(size.width, area.width);
  const height = Math.min(size.height, Math.round(area.height * part));
  return { x: Math.round(area.x + (area.width - width) / 2), y: Math.round(area.y + (area.height - height) / 2), width, height };
}

/**
 * Mail's window as first run goes by (#507). told(true), from the page before it first paints: it shows small, in the
 * middle of the screen, not maximized. told(false), as the person goes on to the mail: it fills the screen, as it does at
 * any other start, with its usual size (usual) to go back to; but for Wayland, which keeps the small one to go back to,
 * until the next start. One already shown is never made small.
 */
function firstRunWindow(win, { area, usual, shown, background = false }) {
  let small = false;
  return {
    get small() {
      return small;
    },
    told(first) {
      if (first === small || win.isDestroyed()) return;
      if (first) {
        if (shown()) return;
        small = true;
        win.setBounds(centred(FIRST_RUN_SIZE, area(), 0.9));
        return;
      }
      small = false;
      if (win.isMaximized() || win.isFullScreen()) return;
      win.setBounds(centred(usual, area()));
      // Not shown yet, handOver fills the screen with it, as at any start.
      if (shown() && !background) win.maximize();
    },
  };
}

/**
 * The splash's address: starting, or, given an error, the start that failed and where the log is. With an edge (Linux:
 * splashOptions), the page draws the splash that far inside the window, with its own corners and shadow.
 */
function splashUrl(failure = null, { edge = 0 } = {}) {
  const url = new URL(`${ORIGIN}/${SPLASH_PAGE}`);
  if (edge) url.searchParams.set('edge', String(edge));
  if (failure) {
    url.searchParams.set('error', String(failure.error ?? 'Mail could not start'));
    if (failure.log) url.searchParams.set('log', failure.log);
  }
  return url.toString();
}

/**
 * Shows a window made with show: false once its first page has painted, so it never flashes empty: in the background
 * for a test (MAIL_TEST_WINDOWS=background), which keeps it off the person's screen and their focus; else in front,
 * maximized unless told not to (the splash). Says when, for the log.
 */
function showWhenPainted(win, { background = false, maximize = true, shown = () => {} } = {}) {
  win.once('ready-to-show', () => {
    if (win.isDestroyed()) return;
    reveal(win, { background, maximize });
    shown();
  });
}

/** Shows a window: in the background for a test, else in front, maximized unless told not to (showWhenPainted). */
function reveal(win, { background, maximize }) {
  if (background) win.showInactive();
  else {
    if (maximize) win.maximize();
    win.show();
  }
}

/**
 * The splash, watched: closed by the person (Ctrl+Q, Alt+F4, Quit after a failed start) it quits Mail, on a Mac too,
 * which stops a service still starting (main.cjs before-quit); closed by close(), once Mail's window has shown, it
 * doesn't. close() fades it out first (fade(), main.cjs: the window's opacity, or on Linux the page's), and closes it
 * whether or not that worked.
 */
function watchSplash(win, { quit, fade = async () => {}, logError = () => {} }) {
  let handedOver = false;
  win.once('closed', () => {
    if (!handedOver) quit();
  });
  return {
    win,
    get handedOver() {
      return handedOver;
    },
    async close() {
      if (handedOver) return;
      handedOver = true;
      try {
        if (!win.isDestroyed()) await fade(win);
      } catch (error) {
        logError('Could not fade the splash out:', error);
      }
      if (!win.isDestroyed()) win.close();
    },
  };
}

/**
 * How long Mail's window waits, hidden, for its page's first paint before it shows anyway (handOver): a page that never
 * paints still ends the splash.
 */
const PAINT_WAIT_MS = 10000;

/**
 * Mail's window, made with show: false and Mail's page loading in it: shown once that has painted (maximized), then the
 * splash closed (closeSplash), so there is never an empty main window, nor a moment with neither. Not painted within
 * waitMs, it shows anyway (late is told); its page stopped before then (render-process-gone), stopped(details) is told
 * instead, to say so in the splash, and it stays hidden. Gives { shown }: whether it has shown, which stays so once
 * minimized or hidden (Cmd+H), when isVisible() is false again (main.cjs tellSignIn). Not maximized while maximize()
 * says no (first run).
 */
function handOver(win, { closeSplash, background = false, maximize = () => true, shown = () => {}, late = () => {}, stopped = () => {}, waitMs = PAINT_WAIT_MS }) {
  let settled = false;
  let didShow = false;
  const settle = () => {
    if (settled) return false;
    settled = true;
    clearTimeout(timer);
    return true;
  };
  const show = () => {
    if (win.isDestroyed() || !settle()) return;
    reveal(win, { background, maximize: maximize() });
    didShow = true;
    shown();
    void closeSplash();
  };
  const timer = setTimeout(() => {
    if (settled || win.isDestroyed()) return;
    late();
    show();
  }, waitMs);
  timer.unref?.();
  win.once('ready-to-show', show);
  win.once('closed', settle);
  win.webContents.once('render-process-gone', (_event, details) => {
    if (settle()) stopped(details);
  });
  return {
    get shown() {
      return didShow;
    },
  };
}

/** The steps of a fade from opaque to clear over ms, about one a frame (60 Hz), for a window's setOpacity. */
function fadeSteps(ms = SPLASH_FADE_MS) {
  const count = Math.max(1, Math.round(ms / 16));
  return Array.from({ length: count }, (_, i) => Number((1 - (i + 1) / count).toFixed(3)));
}

/**
 * Starts Mail in that order. openSplash() makes the splash and loads its page, and is not waited on past that: start()
 * (the service, and anything else the page needs) begins at once. showPage() opens Mail's window once start() is done;
 * showFailure(error) puts a failed start in the splash, and failed(error) is told if there is no splash or that throws
 * too; neither when quitting() (the splash closed while the service started, which stops it). A failure is said no sooner
 * than minMs after the start, so one that fails at once, tried again, still shows that it was. Each step's own error is
 * logged. True when Mail's page is shown.
 */
async function startUp({ openSplash, start, showPage, showFailure, failed, logError = () => {}, quitting = () => false, minMs = 0 }) {
  const from = Date.now();
  let opened = false;
  try {
    opened = openSplash() !== false;
  } catch (error) {
    logError('Could not open the splash:', error);
  }
  try {
    await start();
  } catch (error) {
    if (quitting()) return false;
    logError('Failed to start:', error);
    const left = from + minMs - Date.now();
    if (left > 0) await new Promise(resolve => setTimeout(resolve, left));
    if (quitting()) return false;
    try {
      if (opened && (await showFailure(error)) !== false) return false;
    } catch (shown) {
      logError('Could not show the failure in the splash:', shown);
    }
    failed(error);
    return false;
  }
  await showPage();
  return true;
}

/**
 * Mail's starts (run, startUp's), never two at once: two would be two services on one database. begin() while one is
 * going is that one. again() (Try again after a failed start, or Start again once the service stopped) waits for one
 * still going, then starts afresh; asked twice, it starts once.
 */
function oneStart(run) {
  let going = null;
  const begin = (...args) => (going ??= run(...args).finally(() => (going = null)));
  const again = async (...args) => {
    await going?.catch(() => {});
    return begin(...args);
  };
  return { begin, again };
}

/**
 * What the dock (activate, on a Mac, where the app runs on with its window closed) or a second launch opens, or null
 * for nothing: only with no window open; Mail's window ('page') once started, else the splash ('splash'). A service
 * that stopped while the window was closed (stopped) reopens on the splash too, which then asks to start it again, as
 * Mail's window would have (main.cjs serviceGone); with no splash built, on Mail's page.
 */
function reopenAt({ windows, started, stopped = false, splash }) {
  if (windows > 0) return null;
  if (stopped) return splash ? 'splash' : 'page';
  if (started) return 'page';
  return splash ? 'splash' : null;
}

/**
 * Where a service that stopped while Mail runs is asked about (main.cjs serviceGone), given Mail's window (page),
 * whether it has shown (handOver's shown, still so once minimized or hidden) and the splash, either null or closed:
 * null with neither, to ask when one reopens. Mail's window once shown is asked on, and reloaded after; still hidden,
 * painting, it is dropped (drop) and the splash asked on instead, Mail's window then following it as at launch
 * (onSplash), as a dialog on a hidden window may never be seen. The dialog's parent is the window asked on if the person
 * can see it now (isVisible), else none (parent null), so it is seen either way.
 */
function askGoneOn({ page, shown = false, splash }) {
  const open = win => (win && !win.isDestroyed() ? win : null);
  page = open(page);
  splash = open(splash);
  const parent = win => (win.isVisible() ? win : null);
  if (page && (shown || !splash)) return { parent: parent(page), drop: null, onSplash: false };
  if (splash) return { parent: parent(splash), drop: page, onSplash: true };
  return null;
}

/**
 * The question asked when the service stopped while Mail runs (main.cjs serviceGone): dialog.showMessageBox options.
 * With an error, starting it again failed: its reason, which may say to try again, without the service's output
 * (svc.exitedBeforeAnswer), up to 40 lines that could push the buttons off the screen and are in the log.
 */
function goneQuestion({ code, signal, error = null, log }) {
  return {
    type: 'warning',
    message: error ? 'Mail could not start its service' : 'The Mail service stopped',
    detail: error
      ? `${error.message.split(' It said:\n')[0]}\n\nThe log is at ${log}.`
      : `It exited (${signal ?? `code ${code}`}) while Mail was open. The log is at ${log}.`,
    buttons: ['Start again', 'Quit'],
    defaultId: 0,
    cancelId: 1,
  };
}

/**
 * What showPage (main.cjs) does once the service has answered: null when it has stopped since (answering false), as the
 * splash asks about that (askGoneOn) and opens Mail's window after; 'painting' with Mail's window not yet shown (shown:
 * handOver's), which handOver shows and then closes the splash; 'focus' once it has, minimized or hidden too, the splash
 * closed; else 'create' it.
 */
function pageStep({ page, shown = false, answering }) {
  if (!answering) return null;
  if (page && !page.isDestroyed()) return shown ? 'focus' : 'painting';
  return 'create';
}

/**
 * Mail's window if it has shown (shown: handOver's), minimized or hidden since too, else null: still hidden, painting,
 * behind the splash, or closed. What a dialog, a second launch, and quitting's draft flush are aimed at (main.cjs): a
 * page never shown has had no Compose window, so it has no draft to save, only copies it may be saving from its own
 * storage, which stay there until the service has them (src/drafts.ts). isVisible() is only whether it can be seen now.
 */
function shownPage(page, shown) {
  return shown && page && !page.isDestroyed() ? page : null;
}

/**
 * A second launch (second-instance): Mail's window once it has shown (shown: handOver's), restored if minimized, else
 * the splash (Mail's window still hidden, painting, is never shown early); with neither (a Mac, its window closed),
 * reopened as the dock would (reopen, by reopenAt). A page that died in Mail's window is loaded again (recover,
 * page-life.cjs): a blank window brought forward is no use.
 */
function bringForward({ page, shown = false, splash }, reopen, recover = () => {}) {
  const main = shownPage(page, shown);
  const win = main ?? (splash && !splash.isDestroyed() ? splash : null);
  if (!win) return reopen();
  if (win.isMinimized()) win.restore();
  win.focus();
  if (win === main) recover();
}

/**
 * Before a question is asked on Mail's window: restored if minimized, shown if hidden (a Mac's app too, Cmd+H). There a
 * question is part of its window, so on one not seen nobody would see it, and Quit from the dock would seem to do nothing.
 */
function toBeSeen(win, app) {
  if (win.isMinimized()) win.restore();
  if (win.isVisible()) return;
  app.show?.(); // A Mac's only.
  win.show();
}

/**
 * Who draws the top of Mail's window on a platform. On Linux no title bar of the system's: the page's menu bar is the
 * frame, dragging the window and drawing its controls through mailNative.window, and the system keeps the shadow,
 * corners and resizing edges. A Mac draws its own controls over the page's first row, which keeps clear of them and
 * drags the window (Desk's `frame`), as Apple Mail's does; they are placed for a row of that height (mail.css), and
 * the menus are in the system's menu bar. Windows keeps its own title bar for now.
 */
function windowBar(platform) {
  if (platform === 'linux') return { titleBarStyle: 'hidden' };
  if (platform === 'darwin') return { titleBarStyle: 'hiddenInset', trafficLightPosition: { x: 16, y: 15 } };
  return {};
}

module.exports = {
  LINUX_EDGE,
  PAINT_WAIT_MS,
  SPLASH_FADE_MS,
  SPLASH_PAGE,
  SPLASH_SIZE,
  TRY_AGAIN_MS,
  askGoneOn,
  bringForward,
  fadeSteps,
  firstRunWindow,
  goneQuestion,
  handOver,
  oneStart,
  pageStep,
  reopenAt,
  showWhenPainted,
  shownPage,
  splashEdge,
  splashOptions,
  splashPosition,
  splashUrl,
  startUp,
  toBeSeen,
  watchSplash,
  windowBar,
};
