/*
 * New versions in the running app (#20): updates.cjs and updater.cjs joined to Electron, the page and quitting. Only in
 * a packaged app, and never in an end-to-end run: from source there is nothing to update. MAIL_TEST_UPDATES, from source
 * only, names a module that stands in for GitHub and the updater (e2e-updates.mjs).
 */
'use strict';

const path = require('path');
const { app, ipcMain, session } = require('electron');
const { createChoices, createUpdates, installedAs } = require('./updates.cjs');
const { NAME, platformInstaller } = require('./updater.cjs');
const { restartToUpdate } = require('./quit.cjs');

/**
 * The request for what is the latest: a session of its own, so no cookies, and a user agent that says Mail and no more
 * (Electron's names its version, the system and the processor).
 */
function getter() {
  const own = session.fromPartition('mail-updates', { cache: false });
  own.setUserAgent(NAME, 'en');
  return async url => {
    const res = await own.fetch(url, { credentials: 'omit', signal: AbortSignal.timeout(20_000) });
    if (!res.ok) throw new Error(`HTTP ${res.status} from ${new URL(url).host}`);
    return Buffer.from(await res.arrayBuffer());
  };
}

/** Null where Mail doesn't look for new versions. */
function parts(log) {
  if (!app.isPackaged) return process.env.MAIL_TEST_UPDATES ? require(path.resolve(process.env.MAIL_TEST_UPDATES)) : null;
  if (process.env.MAIL_E2E) return null;
  const installed = installedAs();
  let installer = null;
  try {
    if (installed.kind === 'mac' || installed.kind === 'win') installer = platformInstaller({ log });
  } catch (error) {
    // Mail starts all the same, and links to a new version instead.
    log('The updater could not be loaded:', error.message);
  }
  return { installed, get: getter(), installer };
}

/**
 * Once the app is ready. `fromPage(event)`: it is Mail's page asking. `send(state)`: tells the page. `guard`: the
 * Outbox's (outbox-guard.cjs). `quitting`: quit.cjs's. `updating()` while Mail stops for an install.
 */
function connectUpdates({ fromPage, send, guard, quitting, log, logError }) {
  const own = parts(log);
  if (!own) {
    ipcMain.on('mail:updates', event => (event.returnValue = null));
    return { stayed() {} };
  }
  const choices = createChoices(path.join(app.getPath('userData'), 'updates.json'), { log });
  const updates = createUpdates({ version: app.getVersion(), choices, changed: send, log, ...own });
  log(`Installed as: ${own.installed.kind}${own.installed.tool ? ` (${own.installed.tool}${own.installed.packaged ? ', which updates it' : ''})` : ''}; checks for new versions: ${choices.automatic ? 'daily' : 'off'}`);

  async function restart() {
    if (!updates.ready) return;
    updates.restarting();
    const went = await restartToUpdate({
      mayLeave: () => guard.mayLeave('quit'),
      stay: () => guard.stay(),
      stage: () => own.installer.stage(),
      quitting,
      install: () => {
        log('Installing the new version');
        own.installer.install();
      },
      logError,
    });
    if (went !== 'leaving') updates.restarting(went === 'failed' ? 'stuck' : 'ready');
  }

  // Asked once as the page starts; then told (send).
  ipcMain.on('mail:updates', event => (event.returnValue = fromPage(event) ? updates.state() : null));
  ipcMain.on('mail:updates-do', (event, what, value) => {
    if (!fromPage(event)) return;
    if (what === 'check') void updates.check({ byHand: true });
    else if (what === 'automatic') updates.setAutomatic(value);
    else if (what === 'put-away') updates.putAway();
    else if (what === 'restart') void restart();
  });
  updates.start();
  return {
    /** Quitting, for an update or not, was called off. */
    stayed: () => updates.restarting('ready'),
  };
}

module.exports = { connectUpdates };
