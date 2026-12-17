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
    detail: `If you ${verb.toLowerCase()} Mail now, ${count === 1 ? 'it' : 'they'} won't be sent. Wait a few seconds for ${count === 1 ? 'it' : 'them'} to go, or open the Outbox to see why not.`,
    buttons: ['Cancel', `${verb} anyway`],
    defaultId: 0,
    cancelId: 0,
    noLink: true,
  };
}

/**
 * Keeps the page's Outbox count and asks before leaving it. `ask(options)` shows the question and gives the chosen
 * button's index. Once someone has chosen to leave them, it doesn't ask again on the way out.
 */
function createOutboxGuard(ask) {
  let unsent = 0;
  let leaving = false;
  return {
    /** The page's count, as it reports it: a whole number, else ignored. */
    report(count) {
      if (Number.isInteger(count) && count >= 0 && count < 10_000) {
        unsent = count;
        if (count === 0) leaving = false;
      }
    },
    /** True to go ahead with closing or quitting: nothing waits, or the person chose to leave it unsent. */
    mayLeave(how) {
      if (unsent === 0 || leaving) return true;
      leaving = ask(outboxQuestion(unsent, how)) === 1;
      return leaving;
    },
    /** True while messages wait: the page mustn't be reloaded under them. */
    waiting() {
      return unsent > 0;
    },
    /** A new window: its page has an Outbox of its own, empty. */
    reset() {
      unsent = 0;
      leaving = false;
    },
  };
}

module.exports = { outboxQuestion, createOutboxGuard };
