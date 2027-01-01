// slow-window.cjs: the app's log says when Mail's window was slow to answer (#665), for a mailbox nobody else can look
// at: a click or key that showed nothing for half a second (the page tells, src/slowWindow.ts), and a request of the
// page's the service took that long to answer (app-protocol.cjs). Milliseconds and names from the code: never an
// address, an id or a word typed. Apart from main.cjs, which needs Electron, so a test can drive it.
'use strict';

/** From how long on, in ms: as the service's own slow lines (ReadTimes.kt, WriteTimes.kt). */
const SLOW = 500;
/** A line of a kind is said this often at most, in ms, unless it is twice as slow as the last. */
const QUIET = 10_000;
/** Longer than a request is waited for (app-protocol.cjs patience, a minute): the computer slept meanwhile. */
const ASLEEP = 90_000;

/** The parts of the API's paths that are the code's words. Any other part is an id, or an account's address. */
const WORDS = new Set(('accounts again answered attachments bcc bodies calendar change check computer contacts content conversations copies drafts events files gnome imap ' +
  'invites keyring limit media messages models opened organised outgoing pages people pictures preferences ready rejoin search send sender sent split status stop summaries summary sync threads thumb unlock').split(' '));

/** `threads/…/summary` for /api/threads/<id>/summary. */
const route = pathname => pathname.replace(/^\/api\/?/, '').split('/').map(part => (WORDS.has(part) ? part : '…')).join('/');

/** Those that take as long as they take: the stream of events, a file or a message going, a picture made, a sync, a summary written, a rule read in the person's words, a password typed for the keyring, or its question answered. */
const LONG = /^\/api\/(events|outgoing(\/[^/]+\/.*)?|send|sync|models\/check|keyring\/(unlock|remove)|attachments\/.*|threads\/[^/]+\/summary|quiet-rules\/suggest|accounts\/.*)$/;

const ms = n => (typeof n === 'number' && Number.isFinite(n) && n >= 0 && n < 86_400_000 ? Math.round(n) : null);

/** now: a clock that is never set back. */
function slowWindow({ log, now = () => performance.now() }) {
  const last = new Map();
  function say(kind, took, line) {
    const before = last.get(kind);
    if (before && now() - before.at < QUIET && took < 2 * before.took) {
      before.unsaid++;
      return;
    }
    last.set(kind, { at: now(), took, unsaid: 0 });
    log(line + (before?.unsaid ? `; ${before.unsaid} more since the last such line` : ''));
  }
  return {
    /** The page's: what it was ('click', 'key' or 'busy'), and how long it waited, was worked on and took to be drawn. */
    told(what, waited, worked, drawn) {
      const [w, h, d] = [ms(waited), ms(worked), ms(drawn)];
      if (w === null || h === null || d === null || w + h + d < SLOW) return;
      if (what === 'busy') say(what, h, `Slow window: busy for ${h} ms, answering nothing`);
      else if (what === 'click' || what === 'key') say(what, w + h + d, `Slow window: a ${what} showed after ${w + h + d} ms: ${w} ms before Mail had it, ${h} ms in its code, ${d} ms to draw`);
    },
    /** A request of the page's was answered (its first byte), or failed (`got` false), after `took` ms. */
    answered(method, pathname, took, got = true) {
      if (took < SLOW || took > ASLEEP || LONG.test(pathname)) return;
      const what = `${method} ${route(pathname)}`;
      say(what, took, `Slow window: ${what} ${got ? 'was answered' : 'had no answer'} after ${Math.round(took)} ms`);
    },
  };
}

module.exports = { QUIET, SLOW, route, slowWindow };
