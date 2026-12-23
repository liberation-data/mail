/*
 * Quitting, in order, and restarting into a new version through the same steps (#20): the Outbox's question, the page's
 * drafts saved, the Mail service stopped, and only then out. A restart installs at the very end, so nothing waiting is
 * lost, and nothing is cut off as it is sent. Apart from main.cjs, which needs Electron, so a test can drive it
 * (quit.test.mjs).
 */
'use strict';

/** How long an installer has to take over once Mail has stopped. */
const INSTALL_MS = 30_000;

/**
 * How long the service has to stop (it is killed after 5 s, service.cjs stopChild), and then Mail's windows to close. The
 * window is hidden by then and opening Mail again does nothing, so Mail goes whether or not they have.
 */
const GONE_MS = 10_000;

/** How long a Mac has to take a window out of full screen: its own animation, under a second. */
const FULL_SCREEN_MS = 2000;

/**
 * mayLeave()     false to stay: messages wait in the Outbox, or a draft is too large to save, and the person cancelled
 *                (outbox-guard.cjs)
 * leaving()      quitting has begun
 * stayed()       it was called off, with everything still running
 * saveDrafts()   a promise: the page's drafts are saved, or a few seconds have passed
 * hide()         nothing more is asked: no window left to press Send or write in while the service stops
 * stopService()  a promise: what the app started has exited
 * stopped()      nothing is left but to go
 * quit()         app.quit(), which comes back to beforeQuit
 * exit()         app.exit(): something held up quit(), with everything stopped
 * notInstalled() the installer didn't take over: Mail has stopped, so it must go, or start again
 */
function createQuit({ mayLeave, leaving = () => {}, stayed = () => {}, saveDrafts, hide = () => {}, stopService, stopped = () => {}, quit, exit = () => {}, notInstalled = () => {}, logError = () => {}, timers = { setTimeout }, installMs = INSTALL_MS, goneMs = GONE_MS }) {
  let state = 'running'; // 'leaving', then 'stopped'
  let install = null;
  let stays = 0;

  const stay = () => {
    state = 'running';
    install = null;
    stays += 1;
    stayed();
  };
  const tried = async (what, step) => {
    try {
      await step();
    } catch (error) {
      logError(`Quitting, ${what}:`, error);
    }
  };

  async function leave() {
    await tried('saving the drafts', saveDrafts);
    // One sent, or found too large to save, while they were being saved: asked about, with the service still there to send it.
    if (!mayLeave()) return stay();
    await tried('hiding the window', hide);
    await tried('stopping the service', () => Promise.race([stopService(), new Promise((_, reject) => timers.setTimeout(() => reject(new Error('It has not exited')), goneMs))]));
    state = 'stopped';
    stopped();
    if (!install) {
      timers.setTimeout(exit, goneMs);
      return quit();
    }
    timers.setTimeout(notInstalled, installMs);
    try {
      install();
    } catch (error) {
      logError('The update could not be installed:', error);
      notInstalled();
    }
  }

  return {
    /** app.on('before-quit'). */
    beforeQuit(event) {
      if (state === 'stopped') return;
      event.preventDefault();
      if (state === 'leaving') return;
      // Asked before anything stops, so Cancel leaves Mail as it was.
      if (!mayLeave()) return stay();
      state = 'leaving';
      leaving();
      void leave();
    },
    /** Quits as any quit does, and once Mail has stopped runs `last` in place of going. Cancelled, it is forgotten. */
    quitThen(last) {
      if (state !== 'running') return;
      install = last;
      quit();
    },
    /** How often quitting was called off: a restart asked for before that is too (restartToUpdate). */
    get stays() {
      return stays;
    },
    /** Quitting for an update. */
    get installing() {
      return install !== null;
    },
    /** The service has stopped, and there is no way back: the window closes without asking. */
    get stopped() {
      return state === 'stopped';
    },
  };
}

/**
 * Restart to update. Asked of the Outbox first; then the update is made ready while Mail still runs (`stage`), so one
 * that can't be installed leaves Mail as it was; then Mail quits, and `install` runs last. A quit cancelled while it is
 * made ready (minutes, on a Mac) calls off the restart too. Gives 'stayed', 'failed' or 'leaving'.
 */
async function restartToUpdate({ mayLeave, stay, stage, quitting, install, logError = () => {} }) {
  if (!mayLeave()) return 'stayed';
  const { stays } = quitting;
  try {
    await stage();
  } catch (error) {
    logError('The update could not be made ready:', error);
    // The person agreed to lose messages for a restart that isn't coming: asked again at the next quit.
    stay();
    return 'failed';
  }
  if (quitting.stays !== stays) return 'stayed';
  quitting.quitThen(install);
  return quitting.installing ? 'leaving' : 'stayed';
}

/**
 * Takes a Mac's window out of full screen, before it is hidden: hidden in it, it leaves a black screen until Mail has
 * gone (electron/electron#39572). Resolves once it is out, or closed, or a moment has passed; elsewhere at once.
 */
function outOfFullScreen(win, { platform = process.platform, timers = { setTimeout, clearTimeout }, ms = FULL_SCREEN_MS } = {}) {
  if (platform !== 'darwin' || !win || win.isDestroyed() || !win.isFullScreen()) return Promise.resolve();
  return new Promise(resolve => {
    const timer = timers.setTimeout(resolve, ms);
    for (const out of ['leave-full-screen', 'closed']) {
      win.once(out, () => {
        timers.clearTimeout(timer);
        resolve();
      });
    }
    win.setFullScreen(false);
  });
}

/**
 * What Mail prints may have nobody left to read it: the terminal it was started from has closed. Printing then fails, and
 * as an uncaught exception that is logged, so printed, and fails again, without end: Mail could not quit, and its log
 * grew without end (#202). The log file has every line all the same.
 */
function printsToNobody(streams = [process.stdout, process.stderr]) {
  for (const stream of streams) stream.on('error', () => {});
}

module.exports = { GONE_MS, INSTALL_MS, createQuit, outOfFullScreen, printsToNobody, restartToUpdate };
