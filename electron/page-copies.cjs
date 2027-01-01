/*
 * The page's last-resort copies (#814): drafts the Mail service hasn't taken, Discards it hasn't answered, and the
 * Outbox's messages that are no draft, kept by the app in files rather than in Chromium's localStorage. A removed
 * localStorage value stays in its LevelDB files until they next compact, and nothing in Electron compacts one origin's;
 * a file here is gone once it is deleted, and signing out of an account deletes that account's folder.
 *
 *   <dir>/<account>/<kind>-<id>.json   one copy, as the page wrote it (text: the page reads it)
 *
 * <account> is the first 32 hex digits of the SHA-256 of the account the page names, lowercased (a folder name of fixed
 * length that nothing the page says can make a path of), or `none` for one that names no account. The page names the
 * account's id where the copy says it (`imap:ada@…`, an Outbox message's event), else what it is called (a draft): its
 * address, or `<address>/<kind>` where another account had that first (#840). Signing out of one deletes its id's folder,
 * and its name's when no other account is called that (src/accounts.ts). <kind>: draft, removal or outbox.
 * Written whole or not at all: to a temp file, synced, renamed over the copy, and the folder synced; a crash at any step
 * leaves the old copy or the new one. A temp file left by a crash, and a folder left being erased, go at the next start.
 * An account erased (an id or an address) is refused any copy from then on, until the page says a sign-in to it
 * completed (`signedIn`), or Mail starts again: a put the page makes late, after the sign-out, can't make its folder again.
 */
const crypto = require('crypto');
const path = require('path');

const KINDS = new Set(['draft', 'removal', 'outbox']);
/** An id as the page makes them: draft ids and send ids. */
const ID = /^[A-Za-z0-9_-]{1,128}$/;
/** A file name of a copy. */
const FILE = /^(draft|removal|outbox)-([A-Za-z0-9_-]{1,128})\.json$/;
/** An account's folder, or the one of none. */
const FOLDER = /^(?:[0-9a-f]{32}|none)$/;
/** The most one copy may be: a draft is at most 10 MB (drafts.ts MOST_DRAFT_BYTES) as sent, its escapes with it. */
const MOST_BYTES = 32 * 1024 * 1024;
/** The most an account may be: an address (RFC 5321, 320), with its provider before it (`microsoft:`) or after (`/microsoft`). */
const MOST_ACCOUNT = 340;

/** The folder of an account's copies: of its id or address, any case; `none` for none. Null for anything else. */
function folderOf(account) {
  if (account === null || account === undefined || account === '') return 'none';
  if (typeof account !== 'string' || account.length > MOST_ACCOUNT) return null;
  return crypto.createHash('sha256').update(account.toLowerCase()).digest('hex').slice(0, 32);
}

/**
 * Whether the service's time `a` is later than `b` (its RunTime: { started, run, n }; src/accounts.ts has the same). Not
 * when either isn't known, nor of two runs that started at once: then a sign-out goes on refusing.
 */
const later = (a, b) => !!a && !!b && (a.run === b.run ? a.n > b.n : a.started > b.started);

const valid = (kind, id) => KINDS.has(kind) && typeof id === 'string' && ID.test(id);

/**
 * The copies in `dir`. `list()`: every one, `{ kind, id, value }`, read once; `put(kind, id, account, value)`: kept,
 * true, or false when it couldn't be (logged); `adopt(copies)`: copies the page kept in localStorage before (#814),
 * each written unless one of its kind and id is kept already, true once all are (one of an account erased is dropped;
 * when one can't be, none written by it stays);
 * `get(kind, id)`: the value kept, or null; `remove(kind, id)`; `eraseAccount(account, when)`: every copy kept under that
 * account (an id or an address), and none kept under it again until `signedIn(accounts, at)` names it: a sign-in
 * completed, or, with `at`, one listed as signed in to then, which counts only when that is later than the sign-out.
 */
function createPageCopies(dir, { fs = require('fs'), logError = () => {} } = {}) {
  /** Where each copy is, by `<kind>-<id>`: its account's folder. Read from the disk at the first use. */
  let where = null;
  let made = 0;
  /** The folders of the accounts erased since Mail started, and not signed in to again, each with when it was signed out of (null: not known). */
  const erased = new Map();

  const syncFolder = folder => {
    try {
      const fd = fs.openSync(folder, 'r');
      try {
        fs.fsyncSync(fd);
      } finally {
        fs.closeSync(fd);
      }
    } catch {
      // Windows can't open a folder to sync it: its renames are kept as they are made.
    }
  };
  const remove = file => {
    try {
      fs.rmSync(file, { force: true });
      return true;
    } catch (error) {
      logError('A copy of the page’s could not be deleted:', error);
      return false;
    }
  };

  /** Reads every folder: drops what a crash left (temp files, folders being erased) and a copy kept twice. */
  function read() {
    const found = new Map();
    let folders = [];
    try {
      folders = fs.readdirSync(dir);
    } catch {
      return found; // None kept yet.
    }
    for (const folder of folders) {
      const at = path.join(dir, folder);
      if (folder.endsWith('.erasing')) {
        try {
          fs.rmSync(at, { recursive: true, force: true });
        } catch (error) {
          logError('An account’s copies could not be deleted:', error);
        }
        continue;
      }
      if (!FOLDER.test(folder)) continue;
      let files = [];
      try {
        files = fs.readdirSync(at);
      } catch {
        continue;
      }
      for (const name of files) {
        if (name.endsWith('.tmp')) {
          remove(path.join(at, name));
          continue;
        }
        const key = FILE.exec(name) && name.slice(0, -'.json'.length);
        if (!key) continue;
        const before = found.get(key);
        if (before === undefined) {
          found.set(key, folder);
          continue;
        }
        // Kept in two folders: its account changed, and Mail stopped before the old one went. The newer stays.
        const time = f => {
          try {
            return fs.statSync(path.join(dir, f, name)).mtimeMs;
          } catch {
            return 0;
          }
        };
        const [keep, drop] = time(folder) > time(before) ? [folder, before] : [before, folder];
        remove(path.join(dir, drop, name));
        found.set(key, keep);
      }
    }
    return found;
  }
  const index = () => (where ??= read());

  /** Writes [value] to [file], whole or not at all. */
  function write(file, value) {
    const tmp = `${file}.${process.pid}-${++made}.tmp`;
    try {
      fs.mkdirSync(path.dirname(file), { recursive: true, mode: 0o700 });
      const fd = fs.openSync(tmp, 'w', 0o600);
      try {
        fs.writeSync(fd, value);
        fs.fsyncSync(fd);
      } finally {
        fs.closeSync(fd);
      }
      fs.renameSync(tmp, file);
      syncFolder(path.dirname(file));
      return true;
    } catch (error) {
      try {
        fs.rmSync(tmp, { force: true });
      } catch {
        // Gone at the next start.
      }
      logError('A copy of the page’s could not be kept:', error);
      return false;
    }
  }

  function put(kind, id, account, value, { unlessKept = false } = {}) {
    const folder = folderOf(account);
    if (!valid(kind, id) || folder === null || typeof value !== 'string') return false;
    if (erased.has(folder)) {
      logError(`A copy of the page’s was of an account signed out of, and isn’t kept (${kind})`);
      return false;
    }
    if (Buffer.byteLength(value) > MOST_BYTES) {
      // Told to the page as not kept (preload.cjs onUnkept), as one the disk refused is.
      logError(`A copy of the page’s was too large to keep (${kind}, over ${MOST_BYTES} bytes)`);
      return false;
    }
    const key = `${kind}-${id}`;
    const before = index().get(key);
    if (unlessKept && before !== undefined) return true;
    if (!write(path.join(dir, folder, `${key}.json`), value)) return false;
    index().set(key, folder);
    // Its account changed: the copy in the old one's folder goes once the new one is kept.
    if (before !== undefined && before !== folder) remove(path.join(dir, before, `${key}.json`));
    return true;
  }

  return {
    list() {
      const copies = [];
      for (const [key, folder] of index()) {
        const [, kind, id] = FILE.exec(`${key}.json`);
        try {
          copies.push({ kind, id, value: fs.readFileSync(path.join(dir, folder, `${key}.json`), 'utf8') });
        } catch {
          index().delete(key);
        }
      }
      return copies;
    },
    put: (kind, id, account, value) => put(kind, id, account, value),
    get(kind, id) {
      if (!valid(kind, id)) return null;
      const key = `${kind}-${id}`;
      const folder = index().get(key);
      if (folder === undefined) return null;
      try {
        return fs.readFileSync(path.join(dir, folder, `${key}.json`), 'utf8');
      } catch {
        return null;
      }
    },
    adopt(copies) {
      if (!Array.isArray(copies)) return false;
      let all = true;
      const taken = [];
      for (const c of copies) {
        // Of an account signed out of: not wanted, so done with.
        if (erased.has(folderOf(c?.account ?? null))) continue;
        const kept = valid(c?.kind, c?.id) && index().has(`${c.kind}-${c.id}`);
        if (!put(c?.kind, c?.id, c?.account ?? null, c?.value, { unlessKept: true })) all = false;
        else if (!kept) taken.push(c);
      }
      // Not all kept: the page goes on with localStorage this run, so none taken now stays, or at the next start it
      // would be kept already, and win over the newer one the page wrote there since.
      if (!all) for (const c of taken) this.remove(c.kind, c.id);
      return all;
    },
    remove(kind, id) {
      if (!valid(kind, id)) return;
      const key = `${kind}-${id}`;
      const folder = index().get(key);
      if (folder === undefined) return;
      if (remove(path.join(dir, folder, `${key}.json`))) index().delete(key);
    },
    eraseAccount(account, when = null) {
      const folder = folderOf(account);
      if (folder === null || folder === 'none') return;
      erased.set(folder, when);
      for (const [key, f] of index()) if (f === folder) index().delete(key);
      const at = path.join(dir, folder);
      // Renamed first, so a crash while it is deleted leaves a folder the next start deletes, not part of the account's.
      const erasing = `${at}.erasing`;
      try {
        // One an earlier erase couldn't delete would keep it from being renamed.
        fs.rmSync(erasing, { recursive: true, force: true });
      } catch {
        // Then the rename below fails, and says so.
      }
      try {
        fs.renameSync(at, erasing);
        syncFolder(dir);
      } catch (error) {
        // None kept: nothing to delete.
        if (error?.code === 'ENOENT') return;
        logError('An account’s copies could not be deleted:', error);
        return;
      }
      try {
        fs.rmSync(erasing, { recursive: true, force: true });
      } catch (error) {
        logError('An account’s copies could not be deleted:', error);
      }
    },
    signedIn(accounts, at = null) {
      if (!Array.isArray(accounts)) return;
      for (const a of accounts) if (typeof a === 'string' && a && (at === null || later(at, erased.get(folderOf(a))))) erased.delete(folderOf(a));
    },
  };
}

module.exports = { createPageCopies, folderOf };
