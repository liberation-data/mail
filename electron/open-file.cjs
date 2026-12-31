// open-file.cjs: Quick Look's Open in the desktop app. The page names a file by its attachment id; the app fetches it
// from the Mail service itself (the page never hands over bytes or a path), writes it to a folder of this run's that
// only this user can read, and hands it to the system's app for its kind (shell.openPath). A file someone sent could
// be a program, so only kinds that open in a viewer or an editor are handed over: anything else is refused with what
// to do; so is one whose content is a program or a web page whatever its name says (runnable). Apart from main.cjs,
// which needs Electron, so a test can drive it (open-file.test.mjs).
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');

const PREFIX = 'liberation-mail-open-';

/** How long an app may take to have read a file handed to it: one opened just before Mail quits stays till the next start. */
const OPENING_MS = 60 * 1000;

/** Beside a run's opened files: each folder's account and its files as Mail left them, to tell whose they are and what was changed since. */
const OPENED = 'opened.json';

/** What a file is as it stands, or a folder all through, to tell whether it was written since. */
const stamp = file => {
  const st = fs.lstatSync(file);
  if (st.isDirectory()) return fs.readdirSync(file).sort().map(name => `${name} ${stamp(path.join(file, name))}`).join('\n');
  return `${st.size} ${st.mtimeMs}`;
};
/** An app's own files beside the one it has open: its lock, its swap file. */
const ofAnApp = name => /^(\.|~\$)/.test(name);
/**
 * Vim's swap file, and Kate's, hold what was written and not saved, given back after a crash: a folder with one stays until
 * nothing has been written in it for [RECOVERY_MS]. An office app's lock holds none of it.
 */
const RECOVERY_MS = 7 * 24 * 60 * 60_000;
const recovers = (folder, now) => fs.readdirSync(folder).some(name => /^\..*\.(sw[a-z]|kate-swp)$/.test(name) && now - fs.lstatSync(path.join(folder, name)).mtimeMs < RECOVERY_MS);

/**
 * The files in [folder] that aren't as in [known] (name to [stamp]): the one opened, changed although it is read-only, or
 * one an app saved beside it (a folder too: some documents are one, as Pages can save them). Somebody's work, not Mail's to delete.
 */
const changedIn = (folder, known) =>
  fs
    .readdirSync(folder, { withFileTypes: true })
    .filter(entry => (entry.isFile() || entry.isDirectory()) && !ofAnApp(entry.name) && stamp(path.join(folder, entry.name)) !== known[entry.name])
    .map(entry => entry.name);

/** Whether the files [a] and [b], of one size, hold the same. */
function sameBytes(a, b) {
  const fds = [];
  try {
    for (const file of [a, b]) fds.push(fs.openSync(file, 'r'));
    const [ofA, ofB] = [Buffer.alloc(1024 * 1024), Buffer.alloc(1024 * 1024)];
    for (let at = 0; ; ) {
      const read = fs.readSync(fds[0], ofA, 0, ofA.length, at);
      if (fs.readSync(fds[1], ofB, 0, ofB.length, at) !== read || !ofA.subarray(0, read).equals(ofB.subarray(0, read))) return false;
      if (!read) return true;
      at += read;
    }
  } finally {
    fds.forEach(fd => fs.closeSync(fd));
  }
}

/** Tells whether a file is, byte for byte, one of those in [folders] (the mail's own files), which are looked through once. */
function heldIn(folders) {
  let bySize = null;
  return file => {
    if (!fs.lstatSync(file).isFile()) return false;
    if (!bySize) {
      const found = new Map();
      for (const folder of folders) {
        if (!fs.existsSync(folder)) continue;
        for (const entry of fs.readdirSync(folder, { withFileTypes: true, recursive: true })) {
          if (!entry.isFile()) continue;
          const p = path.join(entry.parentPath, entry.name);
          // The service is running: one it was still writing may have gone since.
          const size = fs.statSync(p, { throwIfNoEntry: false })?.size;
          if (size !== undefined) found.set(size, [...(found.get(size) ?? []), p]);
        }
      }
      // Only once whole: with some missing, the mail's own files would count as changed.
      bySize = found;
    }
    return (bySize.get(fs.statSync(file).size) ?? []).some(p => sameBytes(file, p));
  };
}

/** Writes what [from] holds into [to], a file or a folder just made. Not copyFile, which gives the copy the read-only mode, and fails on a disk without modes. */
function fill(from, to) {
  if (!fs.lstatSync(from).isDirectory()) return fs.writeFileSync(to, fs.readFileSync(from), { mode: 0o600 });
  for (const entry of fs.readdirSync(from, { withFileTypes: true })) {
    const into = path.join(to, entry.name);
    if (entry.isDirectory()) fs.mkdirSync(into, { mode: 0o700 });
    if (entry.isDirectory() || entry.isFile()) fill(path.join(from, entry.name), into);
    if (entry.isSymbolicLink()) {
      try {
        fs.symlinkSync(fs.readlinkSync(path.join(from, entry.name)), into);
      } catch {
        // A disk without links: what a link names is kept where it is, or with the folder.
      }
    }
  }
}

/** Copies [file] (or a folder) into the folder [to] under its name, or "name (1)" and so on where that is taken; gives the name. */
function copyInto(to, file) {
  fs.mkdirSync(to, { recursive: true });
  const { name, ext, base } = path.parse(file);
  const folder = fs.lstatSync(file).isDirectory();
  for (let i = 0; ; i++) {
    const free = i ? `${name} (${i})${ext}` : base;
    const copy = path.join(to, free);
    try {
      if (folder) fs.mkdirSync(copy, { mode: 0o700 });
      else fs.closeSync(fs.openSync(copy, 'wx', 0o600));
    } catch (error) {
      if (error.code === 'EEXIST' && i < 1000) continue;
      throw error;
    }
    try {
      fill(file, copy);
    } catch (error) {
      // Half a copy, on a full disk: it would be taken for the file, and another left at each start.
      fs.rmSync(copy, { recursive: true, force: true });
      throw error;
    }
    return free;
  }
}

/** The names of changed files kept, noted in a file until the page has said so, once ([take]): they are found as Mail quits. */
function keptNote(file, { logError = () => {} } = {}) {
  const read = () => {
    try {
      const names = JSON.parse(fs.readFileSync(file, 'utf8'));
      return Array.isArray(names) ? names.filter(n => typeof n === 'string') : [];
    } catch {
      return []; // None.
    }
  };
  return {
    add(names) {
      if (!names.length) return;
      try {
        fs.writeFileSync(file, JSON.stringify([...read(), ...names]), { mode: 0o600 });
      } catch (error) {
        logError('Which changed files were kept could not be noted:', error);
      }
    },
    take() {
      const names = read();
      fs.rmSync(file, { force: true });
      return names;
    },
  };
}

/** Removes [folder] and what is in it: files of ours are read-only, which Windows doesn't delete, and a folder unpacked there may be. */
function remove(folder) {
  fs.chmodSync(folder, 0o700);
  for (const entry of fs.readdirSync(folder, { withFileTypes: true })) {
    const p = path.join(folder, entry.name);
    if (entry.isDirectory()) remove(p);
    else if (entry.isFile()) fs.chmodSync(p, 0o600);
  }
  fs.rmSync(folder, { recursive: true, force: true });
}

/** Kinds a viewer or an editor opens: pictures, PDFs, documents, text, sound and video, archives. Never a program. */
const OPENS = new Set([
  'pdf', 'jpg', 'jpeg', 'jfif', 'png', 'gif', 'webp', 'avif', 'ico', 'heic', 'heif', 'bmp', 'tif', 'tiff',
  'txt', 'text', 'csv', 'tsv', 'md', 'markdown', 'rtf', 'log', 'json', 'xml', 'yml', 'yaml', 'ics', 'vcf',
  'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx', 'odt', 'ods', 'odp', 'pages', 'numbers', 'key', 'epub',
  'mp3', 'm4a', 'wav', 'ogg', 'flac', 'aac', 'mp4', 'm4v', 'mov', 'webm', 'mkv', 'avi',
  'zip', 'eml',
]);

const REFUSED = 'This kind of file could run a program, so Mail won’t open it. Save it, then open it yourself if you trust it.';

/** The biggest calendar Add to calendar hands over: an event is a few KB. */
const CALENDAR_BYTES = 1024 * 1024;

/** The biggest file Open fetches. */
const MAX_BYTES = 512 * 1024 * 1024;

/**
 * A name for the file on disk from the one its sender gave: its last part only, no control or path characters, no
 * leading dots, at most 120 characters with its ending kept. Null when its ending isn't one [OPENS] holds.
 */
function safeName(name) {
  const base = String(name ?? '')
    .split(/[\\/]/)
    .pop()
    .replace(/[\u0000-\u001f\u007f<>:"|?*]/g, '_')
    .replace(/^[.\s]+/, '')
    .trim();
  const dot = base.lastIndexOf('.');
  const ending = dot > 0 ? base.slice(dot + 1).toLowerCase() : '';
  if (!OPENS.has(ending)) return null;
  const stem = base.slice(0, dot).slice(0, 120 - ending.length - 1) || 'attachment';
  return `${stem}.${ending}`;
}

/**
 * Whether a file's content is a program or a web page, whatever its name: Linux opens a file by its content as well as
 * its name (an SVG named chart.png opens as an SVG, in a browser where that's the default), so the name alone is not
 * enough. Looks at its start: an executable's magic number, a script's #!, a .desktop entry, or markup that is a web
 * page or an SVG, or XML with a stylesheet (only when the file starts with it, after any XML declaration, comments and
 * doctype, so a message or a note that quotes some isn’t refused).
 */
function runnable(bytes) {
  const head = Buffer.from(bytes.subarray(0, 64 * 1024));
  const raw = head.subarray(0, 1024).toString('latin1');
  if (/^(\x7fELF|MZ|\xfe\xed\xfa[\xce\xcf]|[\xce\xcf]\xfa\xed\xfe|\xca\xfe\xba\xbe)/.test(raw)) return true;
  // Text as a browser reads it: UTF-16 by its byte-order mark, else byte by byte.
  let text;
  if (raw.startsWith('\xff\xfe')) text = head.subarray(2).toString('utf16le');
  else if (raw.startsWith('\xfe\xff')) text = Buffer.from(head.subarray(2, head.length - (head.length % 2))).swap16().toString('utf16le');
  else text = head.toString('latin1').replace(/^\xef\xbb\xbf/, '');
  text = text.trimStart();
  if (text.startsWith('#!') || /^\s*\[desktop entry\]/im.test(text.slice(0, 1024))) return true;
  if (!text.startsWith('<')) return false;
  // XML a browser would style (XSLT can make a web page of it), or markup whose first element, after the
  // declaration, comments and doctype however long, is a web page's or an SVG's.
  const prolog = /^(\s+|<\?[\s\S]*?\?>|<!--[\s\S]*?-->|<!doctype[^>]*>)*/i.exec(text)[0];
  if (/<\?xml-stylesheet\b/i.test(prolog)) return true;
  const root = text.slice(prolog.length, prolog.length + 1024);
  return /<(svg|html|script)\b|<!doctype html|www\.w3\.org\/(1999\/xhtml|2000\/svg)/i.test(text.slice(0, 1024) + root);
}

/** An attachment id as the service gives them: printable, short, no path. */
const validId = id => typeof id === 'string' && id.length > 0 && id.length <= 1000 && !/[\u0000-\u001f]/.test(id);

/** The account a received file's or an event's id names (the service's Ids.accountOf); null for a file on a message being written, the person's own. */
const accountOf = id => /^((?:gmail|imap|microsoft):[^:]+):[a-z]:/.exec(id)?.[1] ?? null;

/** Where the service has a file: a received one by its id, one on a message being written as "outgoing:<its id>". */
const contentPath = id => {
  const outgoing = /^outgoing:([0-9a-f-]{36})$/.exec(id);
  return outgoing ? `/api/outgoing/${outgoing[1]}/content` : `/api/attachments/${encodeURIComponent(id)}/content`;
};

/**
 * Where the service has an event's copy for the calendar app (METHOD:PUBLISH): one sent from Mail by its organised id
 * ("<account>:o:<hash>", #238), one answered yes or maybe from Mail by its event ("<account>:i:<hash>", #289). Null for
 * anything else.
 */
const calendarPath = id => {
  const kind = /:([oi]):[0-9a-f]{32}$/.exec(id)?.[1];
  if (!kind) return null;
  return `/api/${kind === 'o' ? 'organised' : 'answered'}/${encodeURIComponent(id)}/calendar`;
};

/**
 * Makes `open(id, name)`: fetches the file from `service()` (the service's URL), writes it under a folder made for
 * this run (0700, by mkdtemp), the file read-only (0400), and opens it with `openPath`. Gives { ok: true } or { error } in
 * words. Read-only, as a browser's "Open with" makes its own: an app that changes it has to save it elsewhere, so no one's
 * work is in a copy Mail deletes ([forget], [clean]). Changed all the same, it is kept in the folder [keepIn] gives.
 */
function createOpener({ service, openPath, fetcher = fetch, tmp = os.tmpdir(), log = () => {}, now = Date.now, keepIn = () => null, mailFiles = () => [] }) {
  let dir = null;
  /** The files handed over in this run, each in a folder of its own: [at] when, of which [account], and what is in it, as Mail left it ([changedIn]). */
  let handed = [];
  /** Writes [bytes] as [name] in a folder of its own, so two files of one name don't meet, and hands it to its app. */
  const hand = (kind, name, bytes, account) => {
    const into = fs.mkdtempSync(path.join(folder(), kind));
    const target = path.join(into, name);
    try {
      fs.writeFileSync(target, bytes, { mode: 0o400, flag: 'wx' });
    } catch (error) {
      // Half of it, on a full disk: no sign-out would delete it, and the next start would take it for a changed one.
      remove(into);
      throw error;
    }
    handed.push({ into, target, at: now(), account, known: { [name]: stamp(target) } });
    note();
    return openPath(target);
  };
  /** Written each time that changes, as Mail may be stopped at any time. Without it, the file still opens. */
  const note = () => {
    try {
      fs.writeFileSync(path.join(dir, OPENED), JSON.stringify(Object.fromEntries(handed.map(({ into, account, known }) => [path.basename(into), { account, known }]))), { mode: 0o600 });
    } catch (error) {
      log('Open: what was opened could not be noted', error.code);
    }
  };
  /**
   * Keeps what was changed in the folder [into] since it was as in [known], which is brought up to date: copied to where
   * the person's downloads go, their names there added to [kept]. Throws when one can't be: its folder must stay then.
   */
  const keep = (into, known, kept) => {
    let failed = null;
    for (const name of changedIn(into, known)) {
      try {
        const file = path.join(into, name);
        const as = stamp(file);
        kept.push(copyInto(keepIn(), file));
        known[name] = as;
      } catch (error) {
        // The others are kept all the same.
        failed ??= error;
      }
    }
    if (failed) throw failed;
  };
  const folder = () => {
    if (!dir) dir = fs.mkdtempSync(path.join(tmp, PREFIX));
    return dir;
  };
  async function open(id, name) {
    if (!validId(id)) return { error: 'Mail couldn’t open the file.' };
    const file = safeName(name);
    if (!file) return { error: REFUSED };
    const base = service();
    if (!base) return { error: 'The Mail service is starting. Try again in a moment.' };
    let res;
    try {
      res = await fetcher(`${base}${contentPath(id)}`, { signal: AbortSignal.timeout(120000) });
    } catch (error) {
      log('Open: the service did not answer', error?.name);
      return { error: 'Mail couldn’t fetch the file. Try again when you’re online.' };
    }
    if (!res.ok) return { error: res.status === 404 ? (id.startsWith('outgoing:') ? 'This file isn’t on this computer any more.' : 'This file is no longer in your mail.') : 'Mail couldn’t fetch the file. Try again when you’re online.' };
    const size = Number(res.headers.get('content-length') ?? 0);
    if (size > MAX_BYTES) return { error: 'This file is too big to open from Mail. Save it, then open it from your files.' };
    const bytes = Buffer.from(await res.arrayBuffer());
    if (bytes.length > MAX_BYTES) return { error: 'This file is too big to open from Mail. Save it, then open it from your files.' };
    if (runnable(bytes)) return { error: REFUSED };
    const failed = await hand('f-', file, bytes, accountOf(id));
    if (failed) {
      log('Open: the system could not open it:', failed);
      return { error: 'No app on this computer opens this kind of file. Save it instead.' };
    }
    return { ok: true };
  }
  /**
   * Add to calendar: the person's own copy of an event (METHOD:PUBLISH, [calendarPath]), one sent from Mail (#238) or
   * one they answered yes or maybe (#289), fetched from the service by its id, written as event.ics in this run's folder
   * and opened with the system's handler for calendars (GNOME Calendar, Calendar on a Mac, Outlook), which shows it and
   * offers to add it. Only an iCalendar is handed over.
   */
  async function openCalendar(id) {
    const where = validId(id) ? calendarPath(id) : null;
    if (!where) return { error: 'Mail couldn’t find that event.' };
    const base = service();
    if (!base) return { error: 'The Mail service is starting. Try again in a moment.' };
    let res;
    try {
      res = await fetcher(`${base}${where}`, { signal: AbortSignal.timeout(30000) });
    } catch (error) {
      log('Add to calendar: the service did not answer', error?.name);
      return { error: 'Mail couldn’t reach its service. Try again in a moment.' };
    }
    if (!res.ok) return { error: res.status === 404 ? 'This event is no longer in Mail.' : 'Mail couldn’t make the event for your calendar. Try again in a moment.' };
    const bytes = Buffer.from(await res.arrayBuffer());
    if (bytes.length > CALENDAR_BYTES || !bytes.subarray(0, 15).toString('latin1').startsWith('BEGIN:VCALENDAR')) {
      return { error: 'Mail couldn’t make the event for your calendar.' };
    }
    const failed = await hand('e-', 'event.ics', bytes, accountOf(id));
    if (failed) {
      log('Add to calendar: the system could not open it:', failed);
      return { error: 'No calendar app on this computer opens events. Install one, such as GNOME Calendar, then try again.' };
    }
    return { ok: true };
  }
  /** Whether only the file is there, as it was written: an app's lock or swap file beside it says it is at work on it. */
  const untouched = ({ into, target, known }) => {
    const [name, ...more] = fs.readdirSync(into);
    return name === path.basename(target) && !more.length && stamp(target) === known[name];
  };
  /**
   * Removes the files handed over (#819), as Mail quits: those handed over [settled] ms
   * ago or more, and not changed or being worked on. An app that shows one goes on showing it. What stays goes at the next
   * start ([clean]), what was changed kept first ([keepChanged]). Never throws.
   */
  function forget({ settled = 0 } = {}) {
    handed = handed.filter(file => {
      if (now() - file.at < settled) return true;
      try {
        if (!untouched(file)) return true;
        remove(file.into);
        return false;
      } catch (error) {
        // Gone already, or held open, as Windows does.
        return error.code !== 'ENOENT';
      }
    });
    if (!dir) return;
    note();
    if (handed.length) return;
    try {
      fs.rmSync(path.join(dir, OPENED), { force: true });
      fs.rmdirSync(dir);
    } catch {
      // Gone, or something is in it: for the next start.
    }
    if (!fs.existsSync(dir)) dir = null;
  }
  /**
   * As Mail quits: keeps the files of this run that were changed, as the temp folder may be emptied before Mail starts
   * again. Gives the names they are kept under. Never throws.
   */
  function keepChanged() {
    const kept = [];
    for (const { into, known } of handed) {
      try {
        keep(into, known, kept);
      } catch (error) {
        log('Open: a changed file could not be kept yet', error.code);
      }
    }
    if (kept.length) note();
    return kept;
  }
  /**
   * Goes through every run's folder in the temp folder, only those owned by this user, and removes the files' folders in
   * them that [what] says to: it is given each one's path and entry in the note of what was opened ({ account, known }, or
   * undefined), and gives the entry to go by, or null for one to leave. What was changed in one is kept first; gives the
   * names. One whose changed files couldn't be kept stays, as does one [staying] says to.
   */
  function sweep(what, staying = () => false) {
    const kept = [];
    for (const entry of fs.readdirSync(tmp, { withFileTypes: true })) {
      if (!entry.name.startsWith(PREFIX) || !entry.isDirectory()) continue;
      const p = path.join(tmp, entry.name);
      try {
        const st = fs.lstatSync(p);
        if (!st.isDirectory() || st.isSymbolicLink() || (typeof process.getuid === 'function' && st.uid !== process.getuid())) continue;
        let opened = {};
        try {
          const noted = JSON.parse(fs.readFileSync(path.join(p, OPENED), 'utf8')) ?? {};
          opened = Object.fromEntries(Object.entries(noted).filter(([, of]) => of?.known && typeof of.known === 'object'));
        } catch {
          // None, or not whole.
        }
        // This run's are known without the note, which may not have been written.
        if (p === dir) for (const { into, account, known } of handed) opened[path.basename(into)] = { account, known };
        let stays = false;
        let touched = false;
        for (const folder of fs.readdirSync(p, { withFileTypes: true })) {
          if (!folder.isDirectory()) continue;
          const into = path.join(p, folder.name);
          try {
            const of = what(into, opened[folder.name]);
            if (!of) {
              stays = true;
              continue;
            }
            touched = true;
            opened[folder.name] = of;
            if (of.known) keep(into, of.known, kept);
            if (staying(into, of)) stays = true;
            else remove(into);
          } catch (error) {
            // A changed file that couldn't be kept, or one held open, as Windows does. The others go all the same.
            stays = true;
            log('Open: an opened file stays for now', error.code);
          }
        }
        // Those kept so far aren't kept again.
        if (!stays) remove(p);
        else if (touched) fs.writeFileSync(path.join(p, OPENED), JSON.stringify(opened), { mode: 0o600 });
      } catch (error) {
        // Gone meanwhile, or some of it has to stay.
        if (error.code !== 'ENOENT') log('Open: opened files stay for now', error.code);
      }
    }
    handed = handed.filter(({ into }) => fs.existsSync(into));
    if (dir && !fs.existsSync(dir)) dir = null;
    return kept;
  }
  /**
   * At start: removes what earlier runs left, but one an editor may still give back what was written in ([recovers]),
   * unless it is of an account in [signedOut], whose sign-out was cut off. A file's folder that isn't in the note is of a
   * Mail from before it made one, whose copies could be edited, or of one that couldn't write it: a file there that isn't
   * the same as one of the mail's own ([mailFiles]: their folders) counts as changed. An event's copy, which Mail makes
   * anew each time, doesn't.
   */
  function clean({ signedOut = [] } = {}) {
    const held = heldIn(mailFiles());
    const unnoted = into => Object.fromEntries(changedIn(into, {}).filter(name => held(path.join(into, name))).map(name => [name, stamp(path.join(into, name))]));
    return sweep(
      (into, of) => {
        if (path.dirname(into) === dir) return null;
        return of ?? { account: null, known: path.basename(into).startsWith('f-') ? unnoted(into) : null };
      },
      (into, { account }) => !signedOut.includes(account) && recovers(into, now()),
    );
  }
  /**
   * As [account] is signed out of: removes the files opened from its mail, in this run or an earlier one, with an app at
   * work on them or not, as signing out erases the account. Another account's stay, and so does one nothing says whose it
   * is, for the next start.
   */
  const forgetAccount = account => sweep((into, of) => (of?.account === account ? of : null));
  return { open, openCalendar, clean, forget, forgetAccount, keepChanged, folder: () => dir };
}

module.exports = { OPENING_MS, OPENS, MAX_BYTES, PREFIX, createOpener, keptNote, runnable, safeName, validId };
