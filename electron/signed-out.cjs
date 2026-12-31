// signed-out.cjs: what Chromium keeps of an account signed out of goes with it (#819): its cache holds the pictures of
// mail shown with its pictures loaded, and its cookies those they set. The page says when a sign-out is done; Mail may
// stop before it hears, so a sign-out is noted as it is asked for, before the service has it, and the note goes once
// Chromium's data has gone and no other sign-out is under way: still there at the next start, it is cleared then. A sign-out that failed leaves the note too,
// which costs only that clearing. Apart from main.cjs, which needs Electron, so a test can drive it (signed-out.test.mjs).
'use strict';

const fs = require('fs');

/** Whether a request signs out of an account: DELETE /api/accounts/<id>, not the giving up of a sign-in under way. */
const signsOut = (method, pathname) => method === 'DELETE' && /^\/api\/accounts\/[^/]+$/.test(pathname) && pathname !== '/api/accounts/sign-in';

/** [note]: the note's file. [session]: gives Electron's session. */
function createClearer({ note, session, logError = () => {} }) {
  /** Sign-outs asked for and not cleared up after yet: the note stays while there is one. The first is an earlier run's. */
  let left = fs.existsSync(note) ? 1 : 0;
  /** A sign-out is asked for. Signing out goes on whether or not this can be written. */
  function noted() {
    left++;
    try {
      fs.writeFileSync(note, '', { mode: 0o600 });
    } catch (error) {
      logError('Noting a sign-out:', error);
    }
  }
  /** Clears it now. The note stays when that fails, or while another sign-out is under way. */
  async function clear() {
    const ses = session();
    try {
      // What the page dropped from its storage is written now, not when Chromium next gets to it.
      ses.flushStorageData();
    } catch {
      // Written when Chromium next gets to it.
    }
    const done = await Promise.allSettled([ses.clearCache(), ses.clearStorageData({ storages: ['cookies'] })]);
    const failed = done.find(d => d.status === 'rejected');
    if (failed) return logError('Clearing the cache after a sign-out:', failed.reason);
    left = Math.max(0, left - 1);
    if (!left) fs.rmSync(note, { force: true });
  }
  /** At the start: whether a sign-out before it was cut off. */
  const cutOff = () => fs.existsSync(note);
  /** At the start: what a sign-out before it left. */
  async function clearLeft() {
    if (cutOff()) await clear();
  }
  return { noted, clear, cutOff, clearLeft };
}

module.exports = { createClearer, signsOut };
