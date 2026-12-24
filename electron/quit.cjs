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
 * Leaving is one object from the first question until Mail has gone, and all that is known of it is in it: called off, it
 * is let go, and nothing is left to put back (#201).
 *
 *   phase     'readying' (an update, with Mail still in use), 'asked' (the Outbox's question), 'leaving', 'stopped'
 *             (nothing is left but to go: no way back); 'closing' for a Mac's window, going alone
 *   how       'close': asked for by closing the window, for the question's words; else 'quit'
 *   outside   asked for from outside, with perhaps nobody there to answer
 *   agreedTo  what the person chose to leave behind (outbox-guard.cjs mayLeave); 0 for nothing
 *   saved     the drafts are saved, and nothing is left to ask: its window closes unasked
 *   install   what to do last, in place of going
 *   after     what waits to be asked, should it be called off (onceStayed)
 *
 * mayLeave(leaving, meanwhile) false to stay: messages wait in the Outbox, or a draft is too large to save, and the person
 *                cancelled. meanwhile() notes what was agreed to while the question was open, and is true if another quit settled
 *                it, so nothing more is asked
 * keepsAll()     nothing would be lost by leaving: what waits is there again at the next start
 * leaving()      quitting has begun
 * stayed(was)    it was called off, with everything still running
 * saveDrafts()   a promise: the page's drafts are saved, or a few seconds have passed
 * hide()         nothing more is asked: no window left to press Send or write in while the service stops
 * stopService(leaving) a promise: what the app started has exited
 * stopped()      nothing is left but to go
 * quit()         app.quit(), which comes back to beforeQuit
 * exit()         app.exit(): something held up quit(), with everything stopped
 * notInstalled() the installer didn't take over: Mail has stopped, so it must go, or start again
 */
function createQuit({ mayLeave, keepsAll, leaving: begun = () => {}, stayed = () => {}, saveDrafts, hide = () => {}, stopService, stopped = () => {}, quit, exit = () => {}, notInstalled = () => {}, logError = () => {}, timers = { setTimeout }, installMs = INSTALL_MS, goneMs = GONE_MS }) {
  // Without it, a SIGTERM would be lost at a Cancel, and nothing would say so (#539).
  if (typeof keepsAll !== 'function') throw new Error('createQuit needs keepsAll');
  /** Mail leaving; null while it isn't. */
  let mail = null;
  /** A Mac's window closing, with Mail going on; until it has closed. */
  let closing = null;

  const leave = phase => ({ phase, how: 'quit', outside: false, agreedTo: 0, saved: false, install: null, after: null });
  const underway = () => mail?.phase === 'leaving' || mail?.phase === 'stopped';

  /**
   * mayLeave. What was agreed to for Mail or its window holds for the other, while both are leaving.
   * Cancel installs nothing, even if Mail goes all the same: asked for from outside (a SIGTERM), before the question or while
   * it was open, it does unless something would be lost (#539).
   */
  const may = leaving => {
    const share = () => (leaving.agreedTo = Math.max(leaving.agreedTo, mail?.agreedTo ?? 0, closing?.agreedTo ?? 0));
    share();
    const [was, window, quitting] = [mail, closing, underway()];
    // A Mac's window's question is settled by a quit or another close, not by a restart: Mail is still in use while its update is made ready.
    const meanwhile = () => {
      share();
      return underway() !== quitting || (leaving.phase === 'closing' ? closing !== window : mail !== was);
    };
    if (mayLeave(leaving, meanwhile)) return true;
    leaving.install = null;
    return leaving.outside && keepsAll();
  };

  const stay = leaving => {
    mail = null;
    stayed(leaving);
    leaving.after?.();
  };
  const tried = async (what, step) => {
    try {
      await step();
    } catch (error) {
      logError(`Quitting, ${what}:`, error);
    }
  };
  async function go(leaving) {
    await tried('saving the drafts', saveDrafts);
    // One sent, or found too large to save, while they were being saved: asked about, with the service still there to send it.
    if (!may(leaving)) return stay(leaving);
    // Not before the answer: a close while the question is open would go through.
    leaving.saved = true;
    await tried('hiding the window', hide);
    await tried('stopping the service', () => Promise.race([stopService(leaving), new Promise((_, reject) => timers.setTimeout(() => reject(new Error('It has not exited')), goneMs))]));
    leaving.phase = 'stopped';
    stopped();
    if (!leaving.install) {
      timers.setTimeout(exit, goneMs);
      return quit();
    }
    timers.setTimeout(notInstalled, installMs);
    try {
      leaving.install();
    } catch (error) {
      logError('The update could not be installed:', error);
      notInstalled();
    }
  }

  async function closes(window, { saveDrafts, close }) {
    await tried('saving the drafts', saveDrafts);
    if (closing !== window) return; // It closed meanwhile.
    // Mail is quitting since, or as this was asked: the window goes with it, and is asked about there.
    if (underway() || !may(window) || underway()) return void (closing = null);
    window.saved = true;
    close();
  }

  return {
    /** app.on('before-quit'). */
    beforeQuit(event) {
      if (mail?.phase === 'stopped') return;
      event.preventDefault();
      if (mail?.phase === 'leaving') return;
      const mine = (mail ??= leave('asked'));
      mine.phase = 'asked';
      // Asked before anything stops, so Cancel leaves Mail as it was.
      const yes = may(mine);
      if (mail !== mine || underway()) return; // Settled by another quit, asked for while the question was open.
      if (!yes) return stay(mine);
      mine.phase = 'leaving';
      begun();
      void go(mine);
    },
    /**
     * Mail's window's 'close'. `last`: Mail goes with it (off a Mac), so it is a quit. Else the window alone: the same
     * question, `saveDrafts()`, then `close()`, which comes back here.
     */
    beforeClose(event, { last, saveDrafts, close }) {
      if (mail?.saved || closing?.saved) return;
      event.preventDefault();
      // It goes with Mail, once its drafts are saved; or it is closing already.
      if (underway() || closing) return;
      if (last) {
        mail ??= leave('asked');
        mail.how = 'close';
        return quit();
      }
      const window = { ...leave('closing'), how: 'close' };
      if (!may(window) || closing || underway()) return; // Or settled by another, asked for while the question was open.
      closing = window;
      void closes(window, { saveDrafts, close });
    },
    /** Mail's window has closed: the next one is asked about anew. */
    closed() {
      closing = null;
    },
    /** Quits as any quit does, asked from outside: of one already begun too, as nobody may be there to answer what it still asks. */
    fromOutside() {
      mail ??= leave('asked');
      mail.outside = true;
      if (!underway()) quit();
    },
    /**
     * Restart to update. Asked of the Outbox first; then the update is made ready while Mail still runs (`stage`), so one
     * that can't be installed leaves Mail as it was; then Mail quits, and `install` runs last. A quit cancelled while it
     * is made ready (minutes, on a Mac) calls off the restart too. Gives 'stayed', 'failed' or 'leaving'.
     */
    async restartToUpdate({ stage, install }) {
      if (mail) return 'stayed';
      const mine = leave('readying');
      // Or Mail quits since, for another reason, asked for while the question was open.
      if (!may(mine) || mail) return 'stayed';
      mail = mine;
      try {
        await stage();
      } catch (error) {
        logError('The update could not be made ready:', error);
        // Not one that quits by now, for another reason: what was agreed to for that holds.
        if (mail === mine && mine.phase === 'readying') mail = null;
        return 'failed';
      }
      // Called off, or quitting anyway.
      if (mail !== mine || mine.phase !== 'readying') return 'stayed';
      mine.install = install;
      quit();
      return mail === mine ? 'leaving' : 'stayed';
    },
    /** While Mail quits: `fn` runs should that be called off, in place of one given before. False: it isn't quitting. */
    onceStayed(fn) {
      if (!underway()) return false;
      mail.after = fn;
      return true;
    },
    /** Quitting has begun, and hasn't been called off: from leaving() until stayed(), or Mail goes. */
    get underway() {
      return underway();
    },
    /** Quitting, or its window closes with its drafts saved: its page going is no fault. */
    get windowGoing() {
      return underway() || !!closing?.saved;
    },
    /** Quitting for an update. */
    get installing() {
      return !!mail?.install;
    },
    /** The service has stopped, and there is no way back. */
    get stopped() {
      return mail?.phase === 'stopped';
    },
  };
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

/**
 * SIGTERM and SIGINT, from outside (a session ending, an update's restart, Ctrl+C in the terminal Mail was started
 * from): a quit as any other, through before-quit, so the drafts are saved and the service stopped (#489). Electron's
 * own handler (Chromium's) quits on the first one too, but then puts back the system's default, so a second kills Mail
 * at once, in the middle of saving drafts or stopping the service, its JVM left on the database. Registered once the app
 * is ready (`on`: process.on), so after Electron's own, which they replace. A signal while Mail quits is logged, and
 * has it go on past a Cancel at what is still asked, unless something would be lost (#539). It does nothing more: it
 * doesn't quit again (an update's install would go at once, as before-quit no longer stops anything then), nor go at
 * once, which would lose what quitting is there to keep. Quitting is bounded (the page's answer, then GONE_MS), but for a
 * question already open, which waits for its answer (#541); whoever can't wait has SIGKILL. Messages waiting in the
 * Outbox are kept, there again at the next start, so it asks only about what would be lost (outbox-guard.cjs mayLeave,
 * #494). A quit called off (Cancel at that question) is quit again by the next.
 */
function quitOnSignals({ on = (signal, fn) => process.on(signal, fn), quitting, log = () => {}, signals = ['SIGTERM', 'SIGINT'] }) {
  for (const signal of signals) {
    on(signal, () => {
      log(quitting.underway ? `${signal}: already quitting` : `${signal}: quitting`);
      quitting.fromOutside();
    });
  }
}

module.exports = { GONE_MS, INSTALL_MS, createQuit, outOfFullScreen, printsToNobody, quitOnSignals };
