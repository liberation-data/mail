/*
 * Messages in the page's Outbox are sent only by the page: closing its window, or quitting, leaves them unsent, kept for
 * the next start (as drafts, or by the page: outbox.ts). Kept nowhere are the words of a draft too large to save (#454), or whose account is signed out of (#866). While there are any, both ask first, with Cancel the
 * default (the HIG: Return never does what can't be taken back). A quit from outside (a SIGTERM), with perhaps nobody there
 * to answer, asks only about what is kept nowhere else (#494).
 */

/**
 * The question asked before closing or quitting with `count` messages unsent, `large` drafts too large to save and
 * `signedOut` whose account is signed out of, in one: dialog.showMessageBox options.
 */
function outboxQuestion(count, how, large = 0, signedOut = 0) {
  const verb = how === 'quit' ? 'Quit' : 'Close';
  const drafts = large + signedOut;
  const [it, its] = drafts === 1 ? ['it', 'its account'] : ['them', 'their accounts'];
  const parts = [
    count && (count === 1 ? 'a message is still in the Outbox' : `${count} messages are still in the Outbox`),
    large && (large === 1 ? 'a draft is too large to save' : `${large} drafts are too large to save`),
    signedOut && (signedOut === 1 ? "a draft isn't being saved because Mail is signed out of its account" : `${signedOut} drafts aren't being saved because Mail is signed out of their accounts`),
  ].filter(Boolean);
  const all = parts.length === 1 ? parts[0] : `${parts.slice(0, -1).join(', ')}, and ${parts.at(-1)}`;
  const now = `If you ${verb.toLowerCase()} Mail now`;
  // No wait of seconds is promised: one may be held until the keyring is unlocked, or have failed.
  const see = `Open the Outbox to see what ${count === 1 ? 'it waits' : 'they wait'} for.`;
  // What to do about a draft, where it is the only thing to say. Not another account in From: a reply has no other, nor
  // has Mail perhaps (Compose says which, others.tsx noAccountWords).
  const fix = !signedOut
    ? ` Shorten ${it}, or attach the long part as a file.`
    : !large
      ? ` To keep ${it}, sign in to ${its} again in Settings.`
      : '';
  const detail = !drafts
    ? `${now}, ${count === 1 ? 'it' : 'they'} won't be sent. ${see}`
    : !count
      ? `${now}, what wasn't saved of ${it} will be lost.${fix}`
      : `${now}, the ${count === 1 ? 'message' : 'messages'} won't be sent, and what wasn't saved of the ${drafts === 1 ? 'draft' : 'drafts'} will be lost. ${see}`;
  const message = `${all[0].toUpperCase()}${all.slice(1)}.`;
  return {
    type: 'warning',
    message,
    detail,
    buttons: ['Cancel', `${verb} anyway`],
    defaultId: 0,
    cancelId: 0,
    noLink: true,
  };
}

/**
 * How many drafts sent and not gone a quit from outside left, unsaid: in a file, for the next start to say (takeLost). A
 * number and nothing else of them.
 */
function keptUnsaid(file, { fs = require('fs'), logError = () => {} } = {}) {
  return {
    get() {
      try {
        const count = Number(fs.readFileSync(file, 'utf8'));
        return isCount(count) ? count : 0;
      } catch {
        return 0; // None: nothing was left.
      }
    },
    set(count) {
      try {
        if (count) fs.writeFileSync(file, String(count));
        else fs.rmSync(file, { force: true });
      } catch (error) {
        logError('How many messages were kept could not be noted:', error);
      }
    },
  };
}

const isCount = n => Number.isInteger(n) && n >= 0 && n < 10_000;

/**
 * Keeps the page's Outbox count, and its drafts that can't be saved, and asks before leaving it. `ask(options, signal)` shows the question and gives
 * (a promise of) the chosen button's index; aborted, it closes. What someone chose to leave is noted in the leaving it was asked for (quit.cjs), and isn't asked again of
 * that one, unless more are sent. `before`: how many a quit from outside left at the last start's end (keptUnsaid).
 */
function createOutboxGuard(ask, { before = 0 } = {}) {
  let unsent = 0;
  /** Drafts written in the page that nothing keeps, as they are too large or their account is signed out of. */
  let unsaved = 0;
  /** Those of them whose account is signed out of. */
  let signedOut = 0;
  /** Messages in the Outbox kept nowhere else: whose draft the service turned down for good, or with the page's storage full (a file the app couldn't write). */
  let unkept = 0;
  /** Those that are no draft, kept by the page: back in its Outbox as it starts, which says so itself (#512). */
  let listed = 0;
  /** The same, of a page that died, until the next one reports them again. */
  let listedGone = 0;
  /** Moves on as there is more to ask about than there was, or nothing any more: what was agreed to before is then no answer. */
  let asking = 1;
  /** Messages that waited in an Outbox gone with its page, or with Mail (before), until the page loaded next asks (takeLost). */
  let lost = before;
  /**
   * Those the page was told of (takeLost) and still open there (stillOpen), until something is sent from it: if it dies
   * too, its notice went with it.
   */
  let told = 0;
  return {
    /** The page's counts, as it reports them: whole numbers, else ignored. */
    report(count, large = 0, nowhere = 0, noDraft = 0, noAccount = 0) {
      if ([count, large, nowhere, noDraft, noAccount].every(isCount)) {
        const drafts = large + noAccount;
        // One sent, or one more draft that can't be saved, since the person chose to leave the others wasn't part of that choice: asked about.
        if (count + drafts === 0 || count > unsent || drafts > unsaved) asking++;
        // One more, but for those that are no draft: back from before, they were never among the told.
        if (count - noDraft > unsent - listed) told = 0;
        unsent = count;
        unsaved = drafts;
        signedOut = noAccount;
        unkept = nowhere;
        listed = noDraft;
        listedGone = 0;
      }
    },
    /** Something would be left behind by `leaving` (quit.cjs: how, outside, agreedTo) that the person hasn't agreed to. */
    asks(leaving) {
      if (unsent + unsaved === 0 || leaving.agreedTo === asking) return false;
      // From outside (a SIGTERM): nothing asked while all of them are kept, there again at the next start (#494).
      return !(leaving.outside && this.keepsAll);
    },
    /** Asks: a promise of true if the person chose to leave them. `signal`: aborted, the question closes, unanswered. */
    async ask(leaving, signal) {
      // One sent while it is open isn't in it: noted before.
      const about = asking;
      const yes = (await ask(outboxQuestion(unsent, leaving.how, unsaved - signedOut, signedOut), signal)) === 1 && !signal?.aborted;
      if (yes) leaving.agreedTo = about;
      return yes;
    },
    /** What waits is all kept, there again at the next start. */
    get keepsAll() {
      return unsaved + unkept === 0;
    },
    /**
     * How many messages `leaving`, a quit from outside, leaves without having asked, to log: those of a page that died too, not told
     * yet, as what stops Mail may stop its page first. `toSay`: how many of them the next start says are open again.
     */
    leftUnasked(leaving) {
      if (!leaving.outside || leaving.agreedTo === asking) return { count: 0, toSay: 0 };
      return { count: unsent + lost + listedGone, toSay: unsent - listed + lost };
    },
    /** True while messages wait: the page mustn't be reloaded under them. */
    // Nor under a draft that can't be saved, kept nowhere but in it.
    waiting() {
      return unsent + unsaved > 0;
    },
    /**
     * The page died, and its Outbox with it (page-life.cjs): nothing there is sent any more, however long Mail waits, so
     * closing and quitting don't ask. Each message is a draft the Mail service keeps, with its send id, or kept by the page
     * (outbox.ts): gives how many (`kept`), and how many were neither, so went with it (`notKept`). A draft that couldn't be
     * saved went too, but for what was saved of it before.
     */
    gone() {
      const notKept = Math.min(unkept, unsent);
      const kept = unsent - notKept;
      lost += kept - listed + told;
      listedGone += listed;
      told = 0;
      unsent = 0;
      unsaved = 0;
      signedOut = 0;
      unkept = 0;
      listed = 0;
      asking++;
      return { kept, notKept };
    },
    /** How many messages waited in the pages that died, not told yet, or told to a page that died too: to say so. */
    get lost() {
      return lost + listedGone;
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
      unsaved = 0;
      signedOut = 0;
      unkept = 0;
      listed = 0;
      asking++;
      told = 0;
    },
  };
}

/**
 * The page's lines of its Outbox's life (src/outboxLog.ts, #664), and its count, for the app's log, so whoever restarts
 * Mail can see from the log alone what waits and why, without opening anything. A line from the page is taken only in
 * the shape the page writes: `Outbox <8 hex digits>: ` and the app's own words, numbers and punctuation, short; anything
 * else (an address's @, quotes, another script) is dropped, so a mistake in the page can't put what a message says here.
 */
const LINE = /^Outbox [0-9a-f]{8}: [A-Za-z0-9 ,.;:()'’+/-]{1,300}$/;

function outboxLines({ log }) {
  let waiting = 0;
  return {
    /** A line from the page: logged as it is, if it has the shape above. */
    told(line) {
      if (typeof line === 'string' && LINE.test(line)) log(line);
    },
    /** The Outbox's count as the page reports it (`mail:outbox`): a line when it changes. */
    counted(count) {
      if (!isCount(count) || count === waiting) return;
      waiting = count;
      log(`Outbox: ${count} waiting`);
    },
    get waiting() {
      return waiting;
    },
  };
}

module.exports = { outboxQuestion, createOutboxGuard, keptUnsaid, outboxLines };
