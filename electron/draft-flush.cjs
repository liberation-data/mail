/*
 * Drafts (src/drafts.ts) are saved a second after typing stops. Closing the window or quitting asks the page to save
 * what it hasn't yet, and waits for it to say so, a few seconds at most, before the page goes and before the Mail
 * service stops: a draft typed just before quitting is there at the next start.
 */

/** The longest closing or quitting waits for the page. */
const FLUSH_TIMEOUT_MS = 3000;

/** A draft id as the page makes them, for the log: anything else the page says isn't written there. */
const DRAFT_ID = /^[A-Za-z0-9-]{1,64}$/;

/** The most Compose windows the log believes the page has open: anything else it says isn't a count. */
const MOST_WINDOWS = 1000;

/** A count the page gives, or null: a whole number from 0 to `most`. */
const count = (n, most) => (Number.isInteger(n) && n >= 0 && n <= most ? n : null);

/**
 * Asks pages to save their drafts. `flush(webContents)` sends 'mail:flush-drafts' with a number and resolves
 * `{ answered: true, unsaved, saved }` once the page answers it (`done(number, unsaved, saved)`, from
 * 'mail:drafts-flushed': the ids of drafts the service didn't take, kept in the page's own storage until it does; one
 * too large to save, or whose account is signed out of, is asked about instead, outbox-guard.cjs; and how many drafts open in Compose the service has),
 * `{ answered: false }` after
 * `timeoutMs`, or at once with no page, or one that has died (a page dying while it is asked: `gone()`).
 */
function createDraftFlush({ timeoutMs = FLUSH_TIMEOUT_MS, timers = { setTimeout, clearTimeout } } = {}) {
  let next = 0;
  /** Each flush waiting for its answer: how to end it. */
  const waiting = new Map();
  return {
    flush(webContents) {
      if (!webContents || webContents.isDestroyed?.() || webContents.isCrashed?.()) return Promise.resolve({ answered: false, unsaved: [], saved: 0 });
      const id = ++next;
      return new Promise(resolve => {
        let timer = null;
        const end = result => {
          if (!waiting.has(id)) return;
          timers.clearTimeout(timer);
          waiting.delete(id);
          resolve(result);
        };
        waiting.set(id, end);
        const unanswered = () => end({ answered: false, unsaved: [], saved: 0 });
        timer = timers.setTimeout(unanswered, timeoutMs);
        try {
          webContents.send('mail:flush-drafts', id);
        } catch {
          unanswered();
        }
      });
    },
    /**
     * The page's answer: its drafts are saved, but for `unsaved` (ids only kept), `saved` of those open in Compose; with
     * no count, it couldn't save them. Any other number is ignored.
     */
    done(id, unsaved, saved) {
      const ids = Array.isArray(unsaved) ? unsaved.filter(u => typeof u === 'string' && DRAFT_ID.test(u)).slice(0, 50) : [];
      const drafts = count(saved, MOST_WINDOWS);
      // No count: the page's saving failed, so it confirms nothing.
      waiting.get(id)?.(drafts === null ? { answered: false, unsaved: [], saved: 0 } : { answered: true, unsaved: ids, saved: drafts });
    },
    /** The page died: no flush waiting for it will be answered. */
    gone() {
      for (const end of [...waiting.values()]) end({ answered: false, unsaved: [], saved: 0 });
    },
    /** How many flushes wait for an answer. */
    get pending() {
      return waiting.size;
    },
  };
}

/*
 * What the log says of drafts, so a restart from outside (a SIGTERM, an update's) can tell from it alone, without
 * opening the store, that none was lost (#489). Counts only: never a subject, an address or an id.
 */

/**
 * How many Compose windows the page has open, as it says when that changes ('mail:compose-windows'): one line in the
 * log each time, `Compose windows open: 2`. A page that dies leaves its count as it was: those are what quitting can't
 * have saved, if it isn't back by then.
 */
function composeWindows({ log }) {
  let open = 0;
  return {
    told(n) {
      const windows = count(n, MOST_WINDOWS);
      if (windows === null || windows === open) return;
      open = windows;
      log(`Compose windows open: ${open}`);
    },
    /**
     * Mail's window closed, its page and Compose windows with it. Their drafts saved as it closed (`answered`): none left
     * for a later quit to say had no answer. Not answered then: left as they were, what a later quit, on a
     * Mac, can't have saved, with no page left to ask.
     */
    closed(answered) {
      if (answered) this.told(0);
    },
    get open() {
      return open;
    },
  };
}

/**
 * Quitting's line, after the page's answer (or none): how many drafts open in Compose the service has, and how many
 * Compose windows had no answer, whose drafts are only what was saved before. Those the service didn't take are named
 * on a line of their own (main.cjs logFlush), kept by the app (page-copies.cjs).
 */
function quitLine({ answered, saved }, open) {
  return `Quitting: ${answered ? saved : 0} drafts saved, ${answered ? 0 : open} not answered`;
}

module.exports = { composeWindows, createDraftFlush, FLUSH_TIMEOUT_MS, quitLine };
