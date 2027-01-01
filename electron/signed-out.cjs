// signed-out.cjs: what Chromium keeps of an account signed out of goes with it (#819): its cache holds the pictures of
// mail shown with its pictures loaded, and its cookies those they set. The page says when a sign-out is done; Mail may
// stop before it hears, so each account's is noted as it is asked for, before the service has it, and goes from the note
// once Chromium's data has gone: still there at the next start, it is cleared then. A sign-out that failed leaves it there
// too, which costs only that clearing. Apart from main.cjs, which needs Electron, so a test can drive it (signed-out.test.mjs).
'use strict';

const fs = require('fs');

/** The account a request signs out of (DELETE /api/accounts/<id>, not the giving up of a sign-in under way), or null. */
function signsOut(method, pathname) {
  const id = method === 'DELETE' && /^\/api\/accounts\/([^/]+)$/.exec(pathname)?.[1];
  if (!id || id === 'sign-in') return null;
  try {
    return decodeURIComponent(id);
  } catch {
    return null; // No account's.
  }
}

/** [note]: the note's file, a list of accounts. [session]: gives Electron's session. */
function createClearer({ note, session, logError = () => {} }) {
  /** The accounts an earlier run was signing out of when it stopped. */
  const cutOff = (() => {
    try {
      const accounts = JSON.parse(fs.readFileSync(note, 'utf8'));
      return Array.isArray(accounts) ? accounts.filter(a => typeof a === 'string') : [''];
    } catch (error) {
      // There, and not whole: of some account.
      return error.code === 'ENOENT' ? [] : [''];
    }
  })();
  /** Those asked for and not cleared up after yet. */
  const underWay = new Set(cutOff);
  const write = () => {
    try {
      if (underWay.size) fs.writeFileSync(note, JSON.stringify([...underWay]), { mode: 0o600 });
      else fs.rmSync(note, { force: true });
    } catch (error) {
      logError('Noting a sign-out:', error);
    }
  };
  /**
   * Those asked for in this run that the page hasn't said are done: it may have loaded again before the answer, and the next
   * page is to know, as the account goes once the service lists it no more (#844, src/accounts.ts `unanswered`).
   */
  const unanswered = new Set();
  /** A sign-in to one of [accounts] (lowercased) completed: whatever came of its sign-out, it isn't signed out of now. */
  function signedIn(accounts) {
    for (const id of [...unanswered]) if (accounts.includes(id.toLowerCase())) unanswered.delete(id);
  }
  /** A sign-out of [account] is asked for. Signing out goes on whether or not this can be written. */
  function noted(account) {
    unanswered.add(account);
    underWay.add(account);
    write();
  }
  /** Clears it now, as [accounts] have been signed out of. They stay noted when that fails, as does any other under way. */
  async function clear(...accounts) {
    for (const account of accounts) unanswered.delete(account);
    const ses = session();
    try {
      // What the page dropped from its storage is written now, not when Chromium next gets to it.
      ses.flushStorageData();
    } catch (error) {
      logError('Writing the page’s storage after a sign-out:', error);
    }
    const done = await Promise.allSettled([ses.clearCache(), ses.clearStorageData({ storages: ['cookies'] })]);
    const failed = done.find(d => d.status === 'rejected');
    if (failed) return logError('Clearing the cache after a sign-out:', failed.reason);
    for (const account of accounts) underWay.delete(account);
    write();
  }
  /** At the start: what those cut off left. */
  async function clearLeft() {
    if (cutOff.length) await clear(...cutOff);
  }
  /**
   * Those of [cutOff] that are signed out of, by the service's [accounts] (GET /api/accounts; not an array when it didn't
   * say): one signed in failed to be, or was signed in to again since, and an editor may have its files open.
   */
  const signedOut = accounts => cutOff.filter(id => !Array.isArray(accounts) || !accounts.some(a => a?.id === id && a.state !== 'signed-out'));
  return { noted, clear, signedOut, clearLeft, signedIn, unanswered: () => [...unanswered] };
}

module.exports = { createClearer, signsOut };
