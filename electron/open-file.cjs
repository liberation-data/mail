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
 * this run (0700, by mkdtemp), the file 0600, and opens it with `openPath`. Gives { ok: true } or { error } in words.
 */
function createOpener({ service, openPath, fetcher = fetch, tmp = os.tmpdir(), log = () => {} }) {
  let dir = null;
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
    // A folder each, so two files of one name don't meet.
    const into = fs.mkdtempSync(path.join(folder(), 'f-'));
    const target = path.join(into, file);
    fs.writeFileSync(target, bytes, { mode: 0o600, flag: 'wx' });
    const failed = await openPath(target);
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
    const into = fs.mkdtempSync(path.join(folder(), 'e-'));
    const target = path.join(into, 'event.ics');
    fs.writeFileSync(target, bytes, { mode: 0o600, flag: 'wx' });
    const failed = await openPath(target);
    if (failed) {
      log('Add to calendar: the system could not open it:', failed);
      return { error: 'No calendar app on this computer opens events. Install one, such as GNOME Calendar, then try again.' };
    }
    return { ok: true };
  }
  /**
   * Removes the folders earlier runs left (at start): only folders, owned by this user. This run's stays after it quits,
   * since an app may still have a file of it open.
   */
  function clean() {
    for (const entry of fs.readdirSync(tmp, { withFileTypes: true })) {
      if (!entry.name.startsWith(PREFIX) || !entry.isDirectory()) continue;
      const p = path.join(tmp, entry.name);
      if (p === dir) continue;
      try {
        const st = fs.lstatSync(p);
        if (st.isDirectory() && !st.isSymbolicLink() && (typeof process.getuid !== 'function' || st.uid === process.getuid())) fs.rmSync(p, { recursive: true, force: true });
      } catch {
        // Gone meanwhile.
      }
    }
  }
  return { open, openCalendar, clean, folder: () => dir };
}

module.exports = { OPENS, MAX_BYTES, PREFIX, createOpener, runnable, safeName, validId };
