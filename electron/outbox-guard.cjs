/*
 * Messages still in the page's Outbox live only in the page: closing its window, or quitting, would drop
 * them unsent. While any wait, both ask first, with Cancel the default (the HIG: Return never does what can't be
 * taken back).
 */

/** The question asked before closing or quitting with `count` messages unsent: dialog.showMessageBox options. */
function outboxQuestion(count, leaving) {
  const verb = leaving === 'quit' ? 'Quit' : 'Close';
  return {
    type: 'warning',
    message: count === 1 ? 'A message is still in the Outbox.' : `${count} messages are still in the Outbox.`,
    // No wait of seconds is promised: one may be held until the keyring is unlocked, or have failed.
    detail: `If you ${verb.toLowerCase()} Mail now, ${count === 1 ? 'it' : 'they'} won't be sent. Open the Outbox to see what ${count === 1 ? 'it waits' : 'they wait'} for.`,
    buttons: ['Cancel', `${verb} anyway`],
    defaultId: 0,
    cancelId: 0,
    noLink: true,
  };
}

/**
 * Keeps the page's Outbox count and asks before leaving it. `ask(options)` shows the question and gives the chosen
 * button's index. Once someone has chosen to leave them, it doesn't ask again on the way out, unless more are sent.
 */
function createOutboxGuard(ask) {
  let unsent = 0;
  let leaving = false;
  /** Messages that waited in an Outbox gone with its page, until the page loaded again asks (takeLost). */
  let lost = 0;
  /**
   * Those the page was told of (takeLost) and still open there (stillOpen), until something is sent from it: if it dies
   * too, its notice went with it.
   */
  let told = 0;
  return {
    /** The page's count, as it reports it: a whole number, else ignored. */
    report(count) {
      if (Number.isInteger(count) && count >= 0 && count < 10_000) {
        // One sent since the person chose to leave the others wasn't part of that choice: asked about.
        if (count === 0 || count > unsent) leaving = false;
        if (count > 0) told = 0;
        unsent = count;
      }
    },
    /** True to go ahead with closing or quitting: nothing waits, or the person chose to leave it unsent. */
    mayLeave(how) {
      if (unsent === 0 || leaving) return true;
      leaving = ask(outboxQuestion(unsent, how)) === 1;
      return leaving;
    },
    /** Leaving them was agreed to, and then Mail stayed after all: asked again next time. */
    stay() {
      leaving = false;
    },
    /** True while messages wait: the page mustn't be reloaded under them. */
    waiting() {
      return unsent > 0;
    },
    /**
     * The page died, and its Outbox with it (page-life.cjs): nothing there is sent any more, however long Mail waits, so
     * closing and quitting don't ask. Each message is a draft the Mail service keeps, with its send id. Gives how many.
     */
    gone() {
      const waited = unsent;
      lost += waited + told;
      told = 0;
      unsent = 0;
      leaving = false;
      return waited;
    },
    /** How many messages waited in the pages that died, not told yet, or told to a page that died too: to say so. */
    get lost() {
      return lost;
    },
    /** The same, told once to a page: the one loaded again says that they are open again. */
    takeLost() {
      told = lost;
      lost = 0;
      return told;
    },
    /** The page says how many of those are still open in Compose: the rest went, or were discarded or closed, and aren't said again. */
    stillOpen(count) {
      if (Number.isInteger(count) && count >= 0) told = Math.min(told, count);
    },
    /** A new window: its page has an Outbox of its own, empty. What a page that died held is still to be told, in this one. */
    reset() {
      unsent = 0;
      leaving = false;
      told = 0;
    },
  };
}

module.exports = { outboxQuestion, createOutboxGuard };
