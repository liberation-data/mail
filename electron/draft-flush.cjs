/*
 * Drafts (src/drafts.ts) are saved a second after typing stops. Closing the window or quitting asks the page to save
 * what it hasn't yet, and waits for it to say so, a few seconds at most, before the page goes and before the Mail
 * service stops: a draft typed just before quitting is there at the next start.
 */

/** The longest closing or quitting waits for the page. */
const FLUSH_TIMEOUT_MS = 3000;

/** A draft id as the page makes them, for the log: anything else the page says isn't written there. */
const DRAFT_ID = /^[A-Za-z0-9-]{1,64}$/;

/**
 * Asks pages to save their drafts. `flush(webContents)` sends 'mail:flush-drafts' with a number and resolves
 * `{ answered: true, unsaved }` once the page answers it (`done(number, unsaved)`, from 'mail:drafts-flushed': the ids
 * of drafts the service didn't take, kept in the page's own storage until it does; one too large to save is
 * asked about instead, outbox-guard.cjs), `{ answered: false }` after
 * `timeoutMs`, or at once with no page, or one that has died (a page dying while it is asked: `gone()`).
 */
function createDraftFlush({ timeoutMs = FLUSH_TIMEOUT_MS, timers = { setTimeout, clearTimeout } } = {}) {
  let next = 0;
  /** Each flush waiting for its answer: how to end it. */
  const waiting = new Map();
  return {
    flush(webContents) {
      if (!webContents || webContents.isDestroyed?.() || webContents.isCrashed?.()) return Promise.resolve({ answered: false, unsaved: [] });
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
        const unanswered = () => end({ answered: false, unsaved: [] });
        timer = timers.setTimeout(unanswered, timeoutMs);
        try {
          webContents.send('mail:flush-drafts', id);
        } catch {
          unanswered();
        }
      });
    },
    /** The page's answer: its drafts are saved, but for `unsaved` (ids only kept). Any other number is ignored. */
    done(id, unsaved) {
      const ids = Array.isArray(unsaved) ? unsaved.filter(u => typeof u === 'string' && DRAFT_ID.test(u)).slice(0, 50) : [];
      waiting.get(id)?.({ answered: true, unsaved: ids });
    },
    /** The page died: no flush waiting for it will be answered. */
    gone() {
      for (const end of [...waiting.values()]) end({ answered: false, unsaved: [] });
    },
    /** How many flushes wait for an answer. */
    get pending() {
      return waiting.size;
    },
  };
}

module.exports = { createDraftFlush, FLUSH_TIMEOUT_MS };
