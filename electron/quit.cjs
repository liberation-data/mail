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
 *             (nothing is left but to go: no way back); null before any of them, and for a Mac's window going alone
 *   how       'close': asked for by closing the window, for the question's words; else 'quit'
 *   outside   asked for from outside, with perhaps nobody there to answer
 *   agreedTo  what the person chose to leave behind (outbox-guard.cjs); 0 for nothing
 *   saved     the drafts are saved, and nothing is left to ask: its window closes unasked
 *   install   what to do last, in place of going
 *   after     what waits to be asked, once this is called off, or its question answered with Mail going on (onceAnswered)
 *   dropped   a window's: it closed, or Mail quits since, and the window goes with it
 *
 * Mail goes on while a question is open: messages go, its page may die, a SIGTERM is heard (#541). One question is open at
 * a time. Quitting, closing or restarting again meanwhile does nothing, as the question is there to be answered; but a
 * quit takes the place of a Mac's window's question.
 *
 * outbox         the Outbox's guard: asks(leaving), true if leaving would leave something behind not agreed to;
 *                ask(leaving, signal), a promise of true to go ahead; keepsAll, true if nothing would be lost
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
function createQuit({ outbox, leaving: begun = () => {}, stayed = () => {}, saveDrafts, hide = () => {}, stopService, stopped = () => {}, quit, exit = () => {}, notInstalled = () => {}, logError = () => {}, timers = { setTimeout }, installMs = INSTALL_MS, goneMs = GONE_MS }) {
  /** Mail leaving; null while it isn't. */
  let mail = null;
  /** A Mac's window closing, with Mail going on; until it has closed. */
  let closing = null;
  /** The question open: whose it is ({ leaving, closed }), and `closed.abort()`, which closes it. */
  let question = null;

  const leave = phase => ({ phase, how: 'quit', outside: false, agreedTo: 0, saved: false, install: null, after: null, dropped: false });
  const underway = () => mail?.phase === 'leaving' || mail?.phase === 'stopped';
  const busy = () => mail?.phase === 'asked' || underway();

  /** Something must be asked. What was agreed to for Mail or its window holds for the other, while both are leaving. */
  const asks = leaving => {
    leaving.agreedTo = Math.max(leaving.agreedTo, mail?.agreedTo ?? 0, closing?.agreedTo ?? 0);
    return outbox.asks(leaving);
  };

  /** True to go ahead: nothing to ask, or the person chose to. One sent while the question was open wasn't in it, so is asked about next (#539). */
  async function may(leaving) {
    while (!leaving.dropped && asks(leaving)) {
      const closed = new AbortController();
      const mine = (question = { leaving, closed });
      let yes = false;
      try {
        // Closed, it isn't waited for: the dialog goes a moment later, and by then a dead page would be loading again (page-life.cjs).
        const gone = new Promise(resolve => closed.signal.addEventListener('abort', () => resolve(false)));
        yes = await Promise.race([outbox.ask(leaving, closed.signal), gone]);
      } catch (error) {
        logError('Quitting, asking:', error);
      }
      if (question === mine) question = null; // Not one opened since, in place of it.
      // Closed by Mail, not answered: asked again if there is still something to ask.
      if (!yes && !closed.signal.aborted) return false;
    }
    return !leaving.dropped;
  }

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
    leaving.phase = 'leaving';
    begun();
    await tried('saving the drafts', saveDrafts);
    // One sent, or found too large to save, while they were being saved: asked about, with the service still there to send it.
    if (!(await may(leaving))) return stay(leaving);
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
    if (await may(window)) {
      await tried('saving the drafts', saveDrafts);
      if (await may(window)) {
        window.saved = true;
        close();
      }
    }
    if (window.saved) return; // Until it has closed (closed).
    if (closing === window) closing = null;
    window.after?.();
  }

  /** The window's own closing is over: it has closed, or goes with Mail. */
  function drop() {
    if (!closing) return;
    const window = closing;
    window.dropped = true;
    closing = null;
    if (question?.leaving === window) question.closed.abort();
  }

  /** Closes the question, unanswered. A SIGTERM came since it was asked for: Mail doesn't restart into an update, as nobody said yes. */
  const closeQuestion = () => {
    if (question?.leaving.outside) question.leaving.install = null;
    question?.closed.abort();
  };

  return {
    /** app.on('before-quit'). */
    beforeQuit(event) {
      if (mail?.phase === 'stopped') return;
      event.preventDefault();
      if (busy()) return;
      const mine = (mail ??= leave(null));
      const asking = asks(mine);
      if (closing) [mine.after, closing.after] = [mine.after ?? closing.after, null];
      drop();
      if (!asking) return void go(mine);
      // Asked before anything stops, so Cancel leaves Mail as it was.
      mine.phase = 'asked';
      void may(mine).then(yes => (yes ? go(mine) : stay(mine)));
    },
    /**
     * Mail's window's 'close'. `last`: Mail goes with it (off a Mac), so it is a quit. Else the window alone: the same
     * question, `saveDrafts()`, then `close()`, which comes back here.
     */
    beforeClose(event, { last, saveDrafts, close }) {
      if (mail?.saved) return;
      if (closing?.saved) {
        // It didn't close at once (a Mac leaves full screen first): one sent since is asked about too.
        if (!asks(closing)) return;
        event.preventDefault();
        closing.saved = false;
        return void closes(closing, { saveDrafts, close });
      }
      event.preventDefault();
      // It goes with Mail, or is asked about, or is closing already.
      if (busy() || closing) return;
      if (last) {
        mail ??= leave(null);
        mail.how = 'close';
        return quit();
      }
      closing = { ...leave(null), how: 'close' };
      void closes(closing, { saveDrafts, close });
    },
    /** Mail's window has closed, and its Outbox with it (outbox-guard.cjs reset): the next one is asked about anew. */
    closed() {
      const window = closing;
      drop();
      this.emptied();
      if (window?.saved) window.after?.();
    },
    /** The Outbox went with its page (outbox-guard.cjs gone, reset): a question about it closes, with nothing left to ask, and what was asked for goes on. */
    emptied() {
      closeQuestion();
    },
    /** Quits as any quit does, asked from outside: of one already begun too, as nobody may be there to answer what it still asks. */
    fromOutside() {
      mail ??= leave(null);
      mail.outside = true;
      if (busy()) this.recheck();
      else quit();
    },
    /** What waits has changed. A question asked of a quit from outside closes once nothing would be lost, and Mail goes (#541). */
    recheck() {
      if (question?.leaving.outside && outbox.keepsAll) closeQuestion();
    },
    /**
     * Restart to update. Asked of the Outbox first; then the update is made ready while Mail still runs (`stage`), so one
     * that can't be installed leaves Mail as it was; then Mail quits, and `install` runs last. A quit cancelled while it
     * is made ready (minutes, on a Mac) calls off the restart too. Gives 'stayed', 'failed' or 'leaving'.
     */
    async restartToUpdate({ stage, install }) {
      if (mail || closing) return 'stayed';
      const mine = (mail = leave('asked'));
      const yes = await may(mine);
      const { after } = mine;
      if (yes && mine.outside) {
        // Mail quits all the same, for another reason.
        mine.phase = null;
        quit();
        return 'stayed';
      }
      mine.after = null;
      mine.phase = 'readying';
      if (!yes) mail = null;
      after?.();
      if (!yes) return 'stayed';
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
      return 'leaving';
    },
    /**
     * While Mail quits, its window closes, or a question is open: `fn` runs once that is called off, answered or closed, in
     * place of one given before. False: none of them. (A Mac's window closing under a dialog answers it, with Quit.)
     */
    onceAnswered(fn) {
      const leaving = busy() ? mail : closing;
      if (!leaving) return false;
      leaving.after = fn;
      return true;
    },
    /** A question is open. */
    get asking() {
      return !!question;
    },
    /** Quitting has begun, and hasn't been called off: from leaving() until stayed(), or Mail goes. */
    get underway() {
      return underway();
    },
    /** Quitting, or its window closes, asked about or not: a dialog on it would go with it. */
    get leaving() {
      return underway() || !!closing;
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
 * closes a question still open, unless something would be lost (#541). It does nothing more: it doesn't quit again (an
 * update's install would go at once, as before-quit no longer stops anything then), nor go at once, which would lose what
 * quitting is there to keep. Quitting is bounded (the page's answer, then GONE_MS); whoever can't wait has SIGKILL.
 * Messages waiting in the Outbox are kept, there again at the next start, so it asks only about what would be lost
 * (outbox-guard.cjs asks, #494). A quit called off (Cancel at that question) is quit again by the next.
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
