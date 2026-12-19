// start-up.cjs: the order Mail starts in, as a person sees it (#51). The window comes first, on the start page
// (start.html: Desk's chrome and "Starting Mail"), shown once it has painted; then the Mail service, which can take
// seconds on a large mailbox; then Mail's page, in the same window. A start that fails says so in that window, with
// the log's path; a dialog only when there is no window to say it in. Apart from main.cjs, which needs Electron, so a
// test can drive it (start-up.test.mjs).
'use strict';

const { ORIGIN } = require('./app-protocol.cjs');

/** The start page, in the built UI beside index.html (vite.config.ts). */
const START_PAGE = 'start.html';

/** The start page's address: starting, or, given an error, the start that failed and where the log is. */
function startPageUrl(failure = null) {
  const url = new URL(`${ORIGIN}/${START_PAGE}`);
  if (failure) {
    url.searchParams.set('error', String(failure.error ?? 'Mail could not start'));
    if (failure.log) url.searchParams.set('log', failure.log);
  }
  return url.toString();
}

/**
 * Shows a window made with show: false once its first page has painted, so it never flashes empty: in the background
 * for a test (MAIL_TEST_WINDOWS=background), which keeps it off the person's screen and their focus; else maximized,
 * in front. Says when, for the log.
 */
function showWhenPainted(win, { background = false, shown = () => {} } = {}) {
  win.once('ready-to-show', () => {
    if (win.isDestroyed()) return;
    if (background) win.showInactive();
    else {
      win.maximize();
      win.show();
    }
    shown();
  });
}

/**
 * Starts Mail in that order. openWindow() makes the window and loads the start page into it, and is not waited on past
 * that: start() (the service, and anything else the page needs) begins at once. showPage() loads Mail's page once
 * start() is done; showFailure(error) puts a failed start in the window, and failed(error) is told if there is no
 * window or that throws too; neither when quitting() (the window closed while the service started, which stops it).
 * Each step's own error is logged. True when Mail's page is shown.
 */
async function startUp({ openWindow, start, showPage, showFailure, failed, logError = () => {}, quitting = () => false }) {
  let opened = false;
  try {
    opened = openWindow() !== false;
  } catch (error) {
    logError('Could not open the window:', error);
  }
  try {
    await start();
  } catch (error) {
    if (quitting()) return false;
    logError('Failed to start:', error);
    try {
      if (opened && (await showFailure(error)) !== false) return false;
    } catch (shown) {
      logError('Could not show the failure in the window:', shown);
    }
    failed(error);
    return false;
  }
  await showPage();
  return true;
}

/**
 * Where the dock (activate, on a Mac, where the app runs on with its window closed) or a second launch opens a window,
 * or null for none: only with no window open; Mail's page once started, else the start page, which Mail's page then
 * follows in. A service that stopped while the window was closed (stopped) reopens on the start page too, which then
 * asks to start it again, as Mail's page would have (main.cjs serviceGone); with no start page built, on Mail's page.
 */
function reopenAt({ windows, started, stopped = false, startPage, page }) {
  if (windows > 0) return null;
  if (stopped) return startPage ? startPageUrl() : page;
  if (started) return page;
  return startPage ? startPageUrl() : null;
}

/**
 * A second launch (second-instance): the window this app has, brought forward; with none (a Mac, its window closed),
 * reopened as the dock would (reopen, which goes by reopenAt).
 */
function bringForward(win, reopen) {
  if (!win || win.isDestroyed()) return reopen();
  if (win.isMinimized()) win.restore();
  win.focus();
}

module.exports = { START_PAGE, bringForward, reopenAt, showWhenPainted, startPageUrl, startUp };
