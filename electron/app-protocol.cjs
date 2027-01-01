// app-protocol.cjs: how the desktop app serves Mail's page. The built UI (electron/ui) is served on a scheme of the
// app's own, mail-app://mail/, and the page's /api/* goes on to the Mail service, as Vite's /api proxy does in
// development: the page fetches /api/threads the same in a browser tab and here, and needs no port. No web page in a
// browser can reach this scheme, and no port is opened for the UI. Apart from main.cjs, which needs Electron, so a test
// can drive it (app-protocol.test.mjs).
'use strict';

const fs = require('fs');
const path = require('path');
const { signsOut } = require('./signed-out.cjs');

const SCHEME = 'mail-app';
const HOST = 'mail';
const ORIGIN = `${SCHEME}://${HOST}`;

/** Electron's privileges for the scheme: a standard, secure origin (storage, fetch, modules), as https is. */
const PRIVILEGES = { standard: true, secure: true, supportFetchAPI: true, corsEnabled: false, stream: true, codeCache: true };

const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.mp3': 'audio/mpeg',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.txt': 'text/plain; charset=utf-8',
  '.map': 'application/json; charset=utf-8',
};

/**
 * Only the app's own page and the service: in development, eval too, for Vite's hot reload. The inline script is
 * Desk's colour scheme, set before the page paints (vite.config.ts).
 */
function contentSecurityPolicy({ dev = false } = {}) {
  return [
    `default-src 'self'`,
    `script-src 'self' 'unsafe-inline'${dev ? " 'unsafe-eval'" : ''}`,
    `style-src 'self' 'unsafe-inline'`,
    // Web pictures too: a message's HTML is drawn in a frame made from this page (srcdoc), which keeps this page's
    // policy as well as its own. The frame's own policy (src/mailHtml.ts) still holds them back until Load images.
    `img-src 'self' data: blob: https: http:`,
    `connect-src 'self'${dev ? ' ws: http://localhost:* http://127.0.0.1:*' : ''}`,
    `font-src 'self' data:`,
    `object-src 'none'`,
    `base-uri 'none'`,
  ].join('; ');
}

/**
 * The file under root a path asks for, or null when it would leave root. A path with no file extension that names no
 * file is the page (index.html), as a single-page app's routes are.
 */
function assetPath(root, pathname, exists = fs.existsSync) {
  let decoded;
  try {
    decoded = decodeURIComponent(pathname);
  } catch {
    return null;
  }
  if (decoded.includes('\0')) return null;
  const file = path.resolve(root, `.${path.posix.normalize(`/${decoded}`)}`);
  if (file !== path.resolve(root) && !file.startsWith(path.resolve(root) + path.sep)) return null;
  if (decoded === '/' || decoded === '') return path.join(root, 'index.html');
  if (exists(file)) return file;
  return path.extname(decoded) ? null : path.join(root, 'index.html');
}

/**
 * The changes Mail's page may ask of the service, each sent on with the app's secret: sending a message, adding an
 * IMAP account (its address and app password, typed in the page, or one of GNOME's by its id), naming or signing out of an account (its drafts copied
 * to its own Drafts first, #66, and the copies missing from its Sent made, #571), saving or deleting a draft, keeping a file to attach, whether this computer's contacts are read, the smart mailboxes (#7), the rules over Quiet, what a change of them would do in Gmail, and those a local model reads in the person's words (#428), having a conversation's summary written (#12), or all of them again (#739), moving a message to a new conversation and back (#656), Get new mail (the sync run now), and Start Fornax4j or Check again in Settings › On-device AI (either may start Fornax4j), installing Fornax4j or cancelling that (#31), and restarting it to use the one installed, once the person has said yes (#752). Any other write is refused here. (A Google sign-in starts in
 * the app itself, main.cjs, which opens Google's page in the browser.)
 */
function pageWrite(method, pathname) {
  if (method === 'POST' && (pathname === '/api/send' || pathname === '/api/threads/change' || pathname === '/api/conversations/split' || pathname === '/api/conversations/rejoin' || pathname === '/api/accounts/imap' || pathname === '/api/accounts/gnome' || pathname === '/api/sync' || pathname === '/api/models/check' || pathname === '/api/models/install' || pathname === '/api/models/restart' || pathname === '/api/keyring/unlock' || pathname === '/api/keyring/remove' || pathname === '/api/outgoing' || /^\/api\/accounts\/[^/]+\/(drafts|copies)$/.test(pathname) || /^\/api\/threads\/[^/]+\/summary$/.test(pathname))) return true;
  if (method === 'POST' && (pathname === '/api/summaries/again' || pathname === '/api/quiet-rules/change' || pathname === '/api/quiet-rules/suggest')) return true;
  if ((method === 'POST' || method === 'DELETE') && /^\/api\/models\/download\/[a-z]+$/.test(pathname)) return true;
  if (method === 'PUT' && (pathname === '/api/preferences' || pathname === '/api/smart-mailboxes' || pathname === '/api/quiet-rules' || pathname === '/api/contacts/computer')) return true;
  if (method === 'DELETE' && pathname === '/api/models/install') return true;
  return (method === 'PUT' || method === 'DELETE') && /^\/api\/(accounts|drafts)\/[^/]+$/.test(pathname);
}

/**
 * How long the service may take to answer. A message with files takes as long as they take to go: as long here as
 * the service itself gives it at most (SendTime), so it is the service that says how it went. Five minutes is also the
 * longest Node's fetch waits for an answer.
 */
function patience(method, pathname, body) {
  const long = 5 * 60000;
  if (pathname === '/api/outgoing') return long;
  // Signing out deletes all of an account's mail, a little at a time (#678).
  if (method === 'DELETE' && pathname.startsWith('/api/accounts/')) return long;
  // The keyring may ask the person first (#843).
  if (pathname === '/api/keyring/remove') return long;
  // A tile's picture may wait for the files of those before it to be downloaded (#658).
  if (/^\/api\/attachments\/[^/]+\/thumb$/.test(pathname)) return long;
  // A model that isn't loaded yet is loaded before it reads the person's words, which can take minutes (#428).
  if (pathname === '/api/quiet-rules/suggest') return long;
  if (pathname !== '/api/send') return 60000;
  try {
    return JSON.parse(new TextDecoder().decode(body)).attachments?.length > 0 ? long : 60000;
  } catch {
    return 60000;
  }
}

/**
 * The handler for protocol.handle: a Request in, a Response out. /api/* goes to service() (the service's URL now, or
 * null while there is none: the page gets 503, as from a service that is starting); everything else is a file of root.
 * Reads are GET and HEAD. The writes are those [pageWrite] allows, which go on with this run's [secret] in
 * X-Mail-Secret: the service changes nothing without it, and only this handler has it, so only Mail's own page can.
 * signingOut(account) is told as a sign-out is asked for, before the service has it (signed-out.cjs).
 * answered(method, path, ms, got) is told how long the service took to begin its answer, or to fail (got false; slow-window.cjs).
 */
function appHandler({ root, service, secret = null, fetcher = fetch, readFile = fs.promises.readFile, exists = fs.existsSync, dev = false, answered = () => {}, signingOut = () => {} }) {
  const csp = contentSecurityPolicy({ dev });
  return async request => {
    const url = new URL(request.url);
    if (url.host !== HOST) return new Response('Not found', { status: 404 });
    if (url.pathname === '/api' || url.pathname.startsWith('/api/')) {
      const read = request.method === 'GET' || request.method === 'HEAD';
      const write = pageWrite(request.method, url.pathname);
      const send = write && url.pathname === '/api/send';
      if (!read && !write) return json(405, { error: 'Mail makes no such change' });
      const base = service();
      if (!base) return json(503, { error: 'The Mail service is starting' });
      const signedOut = signsOut(request.method, url.pathname);
      if (signedOut) signingOut(signedOut);
      const from = performance.now();
      let got = false;
      try {
        // A file to attach goes on as it comes, never held whole here.
        const streamed = url.pathname === '/api/outgoing';
        const body = read ? undefined : streamed ? request.body : await request.arrayBuffer();
        // Only what the page asked: no cookies or origin of the app's scheme go to the service.
        const res = await fetcher(`${base}${url.pathname}${url.search}`, {
          method: request.method,
          headers: {
            accept: request.headers.get('accept') ?? 'application/json',
            ...(write ? { 'content-type': request.headers.get('content-type') ?? '', ...(secret ? { 'x-mail-secret': secret } : {}) } : {}),
          },
          ...(read ? {} : { body }),
          ...(streamed && body ? { duplex: 'half' } : {}),
          // The events stream stays open as long as the page: cut off, it would miss what comes before it is back.
          ...(url.pathname === '/api/events' ? {} : { signal: AbortSignal.timeout(patience(request.method, url.pathname, body)) }),
        });
        got = true;
        const headers = new Headers();
        // A file's too: its name, and how it may be shown.
        for (const name of ['content-type', 'cache-control', 'content-disposition', 'content-security-policy', 'x-content-type-options']) {
          const value = res.headers.get(name);
          if (value) headers.set(name, value);
        }
        return new Response(res.body, { status: res.status, headers });
      } catch (error) {
        // A send may have reached the service, and Gmail, before its answer was lost (or the time ran out).
        if (send) return json(502, { error: `The Mail service did not answer (${error.name}). Look in Sent; Send again won't send it twice.`, uncertain: true });
        return json(502, { error: `The Mail service did not answer (${error.name})` });
      } finally {
        answered(request.method, url.pathname, performance.now() - from, got);
      }
    }
    if (request.method !== 'GET' && request.method !== 'HEAD') return new Response('GET only', { status: 405 });
    const file = assetPath(root, url.pathname, exists);
    if (!file) return new Response('Not found', { status: 404 });
    try {
      const body = await readFile(file);
      const type = TYPES[path.extname(file).toLowerCase()] ?? 'application/octet-stream';
      // The page and its scripts are never cached past a reload: an update of the app shows at once.
      return new Response(request.method === 'HEAD' ? null : body, {
        status: 200,
        headers: { 'content-type': type, 'content-security-policy': csp, 'cache-control': 'no-cache' },
      });
    } catch {
      return new Response('Not found', { status: 404 });
    }
  };
}

const json = (status, body) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json; charset=utf-8' } });

/**
 * Whether a page's URL is the app's own: the same scheme, host and port as the page it loads, compared parsed, never
 * as a prefix (Drivine Studio's ownPage, drivine-studio#205). A custom scheme's URL has no origin in WHATWG terms
 * ('null'), so protocol and host are compared instead.
 */
function ownPage(url, page) {
  try {
    const a = new URL(url);
    const b = new URL(page);
    return a.protocol === b.protocol && a.host === b.host && a.host !== '';
  } catch {
    return false;
  }
}

/**
 * Keeps the window on the app's own page (Drivine Studio's guardWindow): a link to anything else, or a new window,
 * opens in the browser instead. Only a web page or a mail address is handed to the system: a file: or another scheme
 * could start a program, so it isn't opened at all. page is the page's address, or a function giving it as it is now:
 * the splash opens before Mail's page is known (in development, Vite's, main.cjs).
 */
function guardWindow(contents, page, openExternal) {
  const current = typeof page === 'function' ? page : () => page;
  const outside = url => {
    if (/^(https?|mailto):/i.test(url)) openExternal(url);
  };
  contents.setWindowOpenHandler(({ url }) => {
    outside(url);
    return { action: 'deny' };
  });
  contents.on('will-navigate', event => {
    if (ownPage(event.url, current())) return;
    event.preventDefault();
    outside(event.url);
  });
}

module.exports = { HOST, ORIGIN, PRIVILEGES, SCHEME, appHandler, assetPath, contentSecurityPolicy, guardWindow, ownPage, pageWrite, patience };
