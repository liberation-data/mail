// signed-out.cjs: what Chromium keeps of an account signed out of goes with it (#819): its cache holds the pictures of
// mail shown with its pictures loaded, and its cookies those they set. The page says when a sign-out is done; Mail may
// stop before it hears, so a sign-out is noted as it is asked for, before the service has it, and the note goes once
// Chromium's data has gone: still there at the next start, it is cleared then. A sign-out that failed leaves the note too,
// which costs only that clearing. Apart from main.cjs, which needs Electron, so a test can drive it (signed-out.test.mjs).
'use strict';

const fs = require('fs');

/** Whether a request signs out of an account: DELETE /api/accounts/<id>, not the giving up of a sign-in under way. */
const signsOut = (method, pathname) => method === 'DELETE' && /^\/api\/accounts\/[^/]+$/.test(pathname) && pathname !== '/api/accounts/sign-in';

/** [note]: the note's file. [session]: gives Electron's session. */
function createClearer({ note, session, logError = () => {} }) {
  let asked = 0;
  /** A sign-out is asked for. Signing out goes on whether or not this can be written. */
  function noted() {
    asked++;
    try {
      fs.writeFileSync(note, '', { mode: 0o600 });
    } catch (error) {
      logError('Noting a sign-out:', error);
    }
  }
  /** Clears it now. The note stays when that fails, or when another sign-out was asked for meanwhile. */
  async function clear() {
    const of = asked;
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
    if (of === asked) fs.rmSync(note, { force: true });
  }
  /** At the start: what a sign-out before it left. */
  async function clearLeft() {
    if (fs.existsSync(note)) await clear();
  }
  return { noted, clear, clearLeft };
}

module.exports = { createClearer, signsOut };
