/*
 * A window whose page dies after it has shown (#167): Chromium's process for it crashed, was killed, or ran out of
 * memory (render-process-gone), and left alone the window stays blank until Mail is quit. The page is loaded again in
 * the same window, by itself. One that keeps dying isn't loaded for ever: the third time in five minutes the person is
 * asked (pageQuestion). Opening Mail again loads it at once, whatever was decided before (recover). Apart from main.cjs,
 * which needs Electron, so a test can drive it (page-life.test.mjs).
 *
 * A page that only stops answering for a while (unresponsive) is left alone: it usually comes back by itself, and
 * loading it again would lose what was typed and not saved yet.
 */
'use strict';

/** The page dying this often within DEATHS_WITHIN_MS isn't loaded again unasked. */
const DEATHS = 3;
const DEATHS_WITHIN_MS = 5 * 60000;
/** How long after a load fails the person is asked: a page that died as it loaded says so (gone) only a moment after. */
const FAILED_AFTER_MS = 1000;

/**
 * The question once the page keeps dying: dialog.showMessageBox options. `unsent`: how many messages waited in its
 * Outbox: kept as drafts, or by the page (outbox.ts).
 */
function pageQuestion({ unsent = 0, log }) {
  const kept = unsent === 0 ? '' : unsent === 1
    ? ' A message you had sent may not have gone. It’s kept, and comes back when Mail does.'
    : ` ${unsent} messages you had sent may not have gone. They’re kept, and come back when Mail does.`;
  return {
    type: 'warning',
    message: 'Mail’s window stopped working',
    detail: `Mail tried to bring it back and couldn’t. Your mail and drafts are kept on this computer.${kept}\n\nTry again. If it stops again, the log says why. The log is at ${log}.`,
    buttons: ['Try again', 'Show log', 'Quit'],
    defaultId: 0,
    cancelId: 2,
    noLink: true,
  };
}

/**
 * Follows one window's page. `load()` loads it (a promise, rejected when it couldn't be); `giveUp(signal)` is told when
 * it isn't loaded again unasked, its signal aborted once it is loaded after all; `leaving()` is true while the window
 * closes or Mail quits, when a page that goes is no death. `defer` runs a step once Electron's event is over: a page
 * isn't loaded from inside the event that says it died. `failedAfterMs`: FAILED_AFTER_MS.
 */
function createPageLife({ load, giveUp, leaving = () => false, log = () => {}, logError = () => {}, now = () => Date.now(), defer = setImmediate, failedAfterMs = FAILED_AFTER_MS }) {
  /** up: the page is there. loading: it died, and is being loaded again. dead: it died, and nothing is loading it. */
  let state = 'up';
  /** When it died, the latest DEATHS_WITHIN_MS only. Try again doesn't clear them: one more death then asks at once. */
  let deaths = [];
  /** Counted up at each death and each load, so a late step of one before does nothing. */
  let step = 0;
  let asking = null;
  let waiting = [];

  const stopped = () => {
    state = 'dead';
    asking = new AbortController();
    giveUp(asking.signal);
  };
  const start = why => {
    state = 'loading';
    asking?.abort();
    asking = null;
    const mine = ++step;
    log(`Loading the page again (${why})`);
    Promise.resolve().then(load).catch(error => {
      // A page that died as it loaded says so itself (gone), a moment after its load failed.
      setTimeout(() => {
        if (step !== mine || state !== 'loading' || leaving()) return;
        logError('The page could not be loaded again:', error);
        stopped();
      }, failedAfterMs);
    });
  };
  return {
    /** The page died: `reason` and `exitCode` as Electron gives them (render-process-gone), for the log. */
    gone({ reason = 'unknown', exitCode } = {}) {
      const mine = ++step;
      state = 'dead';
      asking?.abort();
      asking = null;
      if (leaving()) return;
      deaths = [...deaths.filter(at => now() - at < DEATHS_WITHIN_MS), now()];
      const often = deaths.length;
      logError(`The page stopped: ${reason}${exitCode === undefined ? '' : `, exit code ${exitCode}`}${often > 1 ? ` (${often} times in ${DEATHS_WITHIN_MS / 60000} minutes)` : ''}`);
      defer(() => {
        if (step !== mine || leaving()) return;
        if (often < DEATHS) return start('by itself');
        log('Not loading the page again by itself: asking');
        stopped();
      });
    },
    /** The page is there and hears what it is told. */
    up() {
      if (state !== 'loading') return;
      state = 'up';
      log('The page is back');
      const told = waiting;
      waiting = [];
      for (const tell of told) tell();
    },
    /** Loads a dead page again, as the person asks for it (Try again, Mail opened again). False when the page is up. */
    recover(why = 'Mail opened again') {
      if (state === 'dead' && !leaving()) start(why);
      return state !== 'up';
    },
    /** Runs `tell` now, or once a page that died is back. */
    whenUp(tell) {
      if (state === 'up') tell();
      else waiting.push(tell);
    },
    /** Whether there is a page to ask anything of: not while it is dead, nor until it is back. */
    get isUp() {
      return state === 'up';
    },
  };
}

module.exports = { DEATHS, DEATHS_WITHIN_MS, createPageLife, pageQuestion };
