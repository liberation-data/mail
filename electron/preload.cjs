// preload.cjs: what the desktop app lends Mail's page, as window.mailNative. Nothing else crosses.
//
//   platform        process.platform
//   service()       the Mail service the app uses: { port, reused, syncing }. The page needs no port: its /api/* goes
//                   to the service through the app (app-protocol.cjs), as through Vite's proxy in development
//   signIn()        { state: 'signed-in' | 'signed-out' | 'expired' | 'unknown', reason }: whether new mail can come in
//   onSignIn(fn)    told of each change; returns an unsubscribe
//   onOpenAccounts(fn)  Open Settings in the app's sign-in dialog: fn opens Settings at Accounts. Returns an unsubscribe
//   menus           a Desk MenuHost ({ publish, onSelect }), for <MenuBar host={…}> on a Mac, where the app's menu bar
//                   is the system's (native-menus.cjs). Off a Mac the page draws Desk's own and needs none
//   quit()          quits Mail, as Ctrl+Q does: the app menu's Quit where the page draws the menu bar
//   zoom(what)      View's Zoom in ('in'), Zoom out ('out') and Actual size ('actual'): the whole page's size
//   showLog()       shows the app's log file in the file manager
//   tryAgain()      the splash's, after a failed start: starts Mail again, in the splash (#56)
//   openFile(id, name)  Quick Look's Open: the app fetches the attachment from the service, keeps it in a folder only
//                   you can read, and opens it in the system's app for its kind; { ok } or { error } in words
//   addToCalendar(event)  an invitation sent from Mail (#238), or one answered yes or maybe (#289): the app fetches
//                   its PUBLISH copy from the service and opens it with the system's calendar app, which offers to add
//                   it; { ok } or { error } in words
//   updates         new versions (updates.cjs), or null where Mail doesn't look for any (from source): { state(),
//                   onState(fn), check(), setAutomatic(on), putAway(), restart() }
//   doNotDisturb()  whether the system's Do Not Disturb is on, true or false: false when it can't be told
//                   (do-not-disturb.cjs)
//   onFlushDrafts(fn)  closing the window or quitting: fn saves the drafts (a promise of { unsaved, saved }: the ids of
//                   those the service didn't take, kept by the app (page-copies.cjs), and how many open in Compose it has); the
//                   app waits for it, a few seconds at most (draft-flush.cjs). Returns an unsubscribe
//   composeWindows(n)  how many Compose windows are open, as that changes: a count for the app's log (#489)
//   slowWindow(what, waited, worked, drawn)  a click or key ('click', 'key') that was slow to show anything, or a time the
//                   page answered nothing ('busy'), in ms, for the app's log (slow-window.cjs, #665)
//   outboxLog(line)  a line of the Outbox's life for the app's log (src/outboxLog.ts, #664): numbers and the app's own
//                   words only, of the shape the app takes (outbox-guard.cjs outboxLines)
//   lostOutbox()    how many messages waited in the Outbox of a page that died, told once to the one loaded after it
//                   (page-life.cjs)
//   lostStillOpen(n)  how many of those are still open in Compose, as that changes: only they are said again if it dies too
//   window          a Desk HostWindow ({ minimize, zoom, close, state, onState }) for <MenuBar frame={…}>: the window
//                   has no system title bar (desk issue), so the page's menu bar drags it and draws its controls; on a
//                   Mac, for <Desktop frame={…}>, whose top drags it under the system's own controls (windowBar)
//   pageCopies      the page's copies of drafts the service hasn't taken, of Discards it hasn't answered and of the
//                   Outbox's messages that are no draft, kept by the app in files (page-copies.cjs, #814): { list(kind),
//                   put(kind, id, account, value), remove(kind, id), adopt(copies) }. Read once, then kept here, so each
//                   call is at once, as localStorage's are; each change goes to the app in order. account: the account's
//                   id where the copy names it, else its address. What the app answers is what is held here: a put it
//                   doesn't keep is held as the app has that copy then (the one before, or none), and after an adopt or
//                   a sign-out they are read from the app again. adopt: copies from localStorage, true once the app has
//                   each in a file; onUnkept(fn): fn(kind, id) for a put the app didn't keep (the disk refused it, it
//                   was too large, or its account was signed out of), unless one put or removed since followed it.
//                   Returns an unsubscribe
//   clearPageStorage()  clears the page's whole localStorage, for the page to write again what it keeps: Chromium then
//                   writes its files anew, without the values removed (src/pageStorage.ts). The page waits (sendSync),
//                   so nothing of it reads or writes the storage in between: true once cleared
//   onPageStorageCleared(fn)  fn() when a clear answered false (not done in 10 s) is done after all, for the page to
//                   write back what it kept. Returns an unsubscribe
//   signedOut(id, copies, at)  an account was signed out of, at that time of the service's (null: not known): the app drops its cache and the files opened from [id]'s mail
//                   (#819), and deletes the copies kept under each of [copies] (its id, and its address when no other
//                   account has that)
//   signingOut()    the accounts asked to be signed out of in this run that no page said were (signedOut): one may have
//                   loaded again before the answer
//   signedIn(accounts, at)  a sign-in completed: [the account's id, its address]. The app keeps copies under them again, the
//                   only thing that does after signedOut (src/accounts.ts signedInTo). With a time, an account listed as
//                   signed in to then: only when that is later than its signedOut (#844)
//   packaged        true in a packaged app, false run from source: whether Mail says its version or its commit
//                   (src/version.ts)
//   swipeLog        true when the app runs with MAIL_SWIPE_LOG=1: the page records each swipe's wheel steps to the
//                   app's log (src/swipe.tsx), as console lines the app picks out
const { contextBridge, ipcRenderer } = require('electron');

// What the app sends, alone: the event that carries it carries ipcRenderer.
function hear(channel, listener) {
  const heard = (_event, what) => listener(what);
  ipcRenderer.on(channel, heard);
  return () => ipcRenderer.removeListener(channel, heard);
}

/*
 * The menus last published, sent with whether focus is in a text field: the Mac's bar then leaves the field the keys
 * it uses (native-menus.cjs). Desk publishes again on focusin only when an item changed, and focus dropping to nothing
 * (a field removed, a click on no control) has no focusin at all, so this says itself when that changes.
 */
const TEXT_FIELD = 'textarea, [contenteditable]:not([contenteditable="false" i]), input:not([type=checkbox], [type=radio], [type=button], [type=submit], [type=reset], [type=range], [type=color], [type=file], [type=image], [type=hidden])';
const inTextField = () => document.activeElement instanceof Element && document.activeElement.closest(TEXT_FIELD) !== null;
let published = null;
let typing = false;
const sendMenus = () => ipcRenderer.send('mail:menus', published, typing);
function focusMoved() {
  if (published === null || inTextField() === typing) return;
  typing = !typing;
  sendMenus();
}
window.addEventListener('focusin', focusMoved);
// Once focus has gone where it is going: during focusout it is nowhere yet.
window.addEventListener('focusout', () => setTimeout(focusMoved));

let windowState = ipcRenderer.sendSync('mail:window-state') ?? { focused: true, zoomed: false, fullScreen: false };
ipcRenderer.on('mail:window-state', (_event, state) => (windowState = state));

// Asked once, then kept up to date by the app, as the window's state is.
let updates = ipcRenderer.sendSync('mail:updates') ?? null;
ipcRenderer.on('mail:updates', (_event, state) => (updates = state));
const updatesDo = (what, value) => ipcRenderer.send('mail:updates-do', what, value);

// The page's copies, by kind and id: read from the app at the first use, then changed here as the app is told.
const COPY_KINDS = ['draft', 'removal', 'outbox'];
const copyKey = (kind, id) => `${kind}:${id}`;
let copies = null;
/** Counts the times they are read from the app again (a sign-out, an adopt): an answer to a put asked before is in that. */
let reads = 0;
const readAgain = () => {
  copies = null;
  reads++;
};
function heldCopies() {
  if (copies) return copies;
  copies = new Map();
  const listed = ipcRenderer.sendSync('mail:page-copies');
  for (const c of Array.isArray(listed) ? listed : []) {
    if (COPY_KINDS.includes(c?.kind) && typeof c.id === 'string' && typeof c.value === 'string') copies.set(copyKey(c.kind, c.id), { kind: c.kind, id: c.id, account: null, value: c.value });
  }
  return copies;
}
const accountOf = account => (typeof account === 'string' && account ? account.toLowerCase() : null);
// A time of the service's (its RunTime), or null for anything else.
const timeOf = at => (Number.isFinite(at?.started) && typeof at.run === 'string' && Number.isFinite(at.n) ? { started: at.started, run: at.run, n: at.n } : null);
const accountsOf = accounts => (Array.isArray(accounts) ? accounts : []).map(accountOf).filter(a => a !== null);
// A put the app doesn't keep (the disk refused it, it was too large, or its account was signed out of) is answered with
// what the app holds of that copy instead, the one before or none, which is held here then, and the page is told, unless
// a newer one of that copy was put, or it was removed, since: then that one's answer counts. The app answers in the
// order it is told.
let puts = 0;
const latestPut = new Map();
const unkeptListeners = new Set();
function putCopy(c) {
  const key = copyKey(c.kind, c.id);
  const n = ++puts;
  const read = reads;
  latestPut.set(key, n);
  Promise.resolve(ipcRenderer.invoke('mail:page-copy-put', c.kind, c.id, c.account, c.value))
    .catch(() => false)
    .then(kept => {
      if (latestPut.get(key) !== n) return;
      latestPut.delete(key);
      if (kept === true) return;
      // The app's answer is the truth: not this one, but what it has of it. Unless read from the app again since: that
      // reading came after it (the app answers in order), and a sign-out may have deleted the copy it answered with.
      const held = typeof kept?.value === 'string' ? kept.value : null;
      if (copies && read === reads) {
        if (held === null) copies.delete(key);
        else copies.set(key, { ...c, value: held });
      }
      for (const listener of unkeptListeners) {
        try {
          listener(c.kind, c.id);
        } catch {
          // The others are told all the same.
        }
      }
    });
}

contextBridge.exposeInMainWorld('mailNative', {
  platform: process.platform,
  service: () => ipcRenderer.invoke('mail:service'),
  signIn: () => ipcRenderer.invoke('mail:sign-in'),
  // Opens Google's sign-in page in the browser; gives {ok} or {error}. With an account's id: to read its contacts too; with an address: to sign in to that.
  startSignIn: (contacts, email) => ipcRenderer.invoke('mail:start-sign-in', contacts == null ? null : String(contacts), email == null ? null : String(email)),
  // Opens Microsoft's sign-in page in the browser; gives {ok} or {error}. With an account's address: to sign in to it again.
  startMicrosoftSignIn: again => ipcRenderer.invoke('mail:start-microsoft-sign-in', again == null ? null : String(again)),
  accountsChanged: () => ipcRenderer.send('mail:accounts-changed'),
  // An account was signed out of, and the page has dropped what it kept of it: the app drops its cache and the files
  // opened from the account's mail ([id], as the service has it), and deletes the copies' files of each of [copies] (its
  // id, and its address when no other account has that). The copies are read from the app again at the next use, as it
  // has them after (those read from its files name no account here).
  signedOut: (id, copies, at) => {
    ipcRenderer.send('mail:signed-out', String(id), accountsOf(copies), timeOf(at));
    readAgain();
  },
  pageCopies: {
    list: kind => [...heldCopies().values()].filter(c => c.kind === kind).map(c => ({ id: c.id, value: c.value })),
    put: (kind, id, account, value) => {
      const c = { kind: String(kind), id: String(id), account: accountOf(account), value: String(value) };
      heldCopies().set(copyKey(c.kind, c.id), c);
      putCopy(c);
    },
    remove: (kind, id) => {
      heldCopies().delete(copyKey(String(kind), String(id)));
      latestPut.delete(copyKey(String(kind), String(id)));
      ipcRenderer.send('mail:page-copy-remove', String(kind), String(id));
    },
    adopt: list => {
      const given = (Array.isArray(list) ? list : []).map(c => ({ kind: String(c?.kind), id: String(c?.id), account: accountOf(c?.account), value: String(c?.value) }));
      if (ipcRenderer.sendSync('mail:page-copies-adopt', given) !== true) return false;
      // Read from the app again at the next use, as it keeps them: those it had already stay as they were, and one of an
      // account signed out of is dropped.
      readAgain();
      return true;
    },
    onUnkept: listener => {
      unkeptListeners.add(listener);
      return () => void unkeptListeners.delete(listener);
    },
  },
  clearPageStorage: () => ipcRenderer.sendSync('mail:clear-page-storage') === true,
  onPageStorageCleared: listener => hear('mail:page-storage-cleared', listener),
  signingOut: () => ipcRenderer.sendSync('mail:signing-out') ?? [],
  signedIn: (accounts, at) => {
    const time = timeOf(at);
    // One that can't be read is none, which would say that a sign-in completed.
    if (time || at == null) ipcRenderer.send('mail:signed-in', accountsOf(accounts), time);
  },
  onSignIn: listener => hear('mail:sign-in', listener),
  onOpenAccounts: listener => hear('mail:open-accounts', listener),
  menus: {
    publish: menus => {
      published = menus;
      typing = inTextField();
      sendMenus();
    },
    onSelect: listener => hear('mail:menu', listener),
  },
  quit: () => ipcRenderer.send('mail:quit'),
  zoom: what => ipcRenderer.send('mail:zoom', String(what)),
  showLog: () => ipcRenderer.send('mail:show-log'),
  tryAgain: () => ipcRenderer.send('mail:try-again'),
  openFile: (id, name) => ipcRenderer.invoke('mail:open-file', String(id), String(name)),
  // The names of files opened that way and changed all the same, which Mail kept in Downloads: given once.
  keptFiles: () => ipcRenderer.invoke('mail:kept-files'),
  // There may be some now, as an account was signed out of.
  onFilesKept: listener => hear('mail:files-kept', listener),
  addToCalendar: event => ipcRenderer.invoke('mail:add-to-calendar', String(event)),
  updates: updates && {
    state: () => updates,
    onState: listener => hear('mail:updates', listener),
    check: () => updatesDo('check'),
    setAutomatic: on => updatesDo('automatic', on === true),
    putAway: () => updatesDo('put-away'),
    restart: () => updatesDo('restart'),
  },
  doNotDisturb: () => ipcRenderer.invoke('mail:do-not-disturb'),
  // How many messages wait in the Outbox, and how many drafts are too large to save, so closing or quitting asks first.
  // And how many of the messages are kept nowhere else: a quit from outside asks about those (#494); and how many are no draft, but kept by the page (#512).
  outbox: (count, drafts, unkept, noDraft) => ipcRenderer.send('mail:outbox', count, drafts, unkept, noDraft),
  lostOutbox: () => ipcRenderer.invoke('mail:lost-outbox'),
  lostStillOpen: count => ipcRenderer.send('mail:lost-still-open', count),
  composeWindows: count => ipcRenderer.send('mail:compose-windows', count),
  slowWindow: (what, waited, worked, drawn) => ipcRenderer.send('mail:slow-window', String(what), waited, worked, drawn),
  outboxLog: line => ipcRenderer.send('mail:outbox-log', String(line)),
  // Answered once fn's promise settles, saved or not, with the ids of drafts not saved and how many were (for the log):
  // the app waits a few seconds at most anyway.
  onFlushDrafts: listener =>
    hear('mail:flush-drafts', id => {
      Promise.resolve()
        .then(() => listener())
        .then(
          answer => ({ unsaved: Array.isArray(answer?.unsaved) ? answer.unsaved.filter(u => typeof u === 'string') : [], saved: Number.isInteger(answer?.saved) ? answer.saved : null }),
          // Saving failed: nothing confirmed, no count.
          () => ({ unsaved: [], saved: null }),
        )
        .then(({ unsaved, saved }) => ipcRenderer.send('mail:drafts-flushed', id, unsaved, saved));
    }),
  packaged: process.argv.includes('--mail-packaged'),
  swipeLog: process.argv.includes('--mail-swipe-log'),
  window: {
    minimize: () => ipcRenderer.send('mail:window', 'minimize'),
    zoom: () => ipcRenderer.send('mail:window', 'zoom'),
    close: () => ipcRenderer.send('mail:window', 'close'),
    // Asked once, then kept up to date by the app: the controls read it on every render.
    state: () => windowState,
    onState: listener => hear('mail:window-state', listener),
  },
  // Whether first run shows: Mail's window is small for it. Waits, so that it is known before the page first paints.
  firstRun: first => void ipcRenderer.sendSync('mail:first-run', first === true),
});
