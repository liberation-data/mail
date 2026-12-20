/*
 * Downloading and installing a new version on a Mac and Windows, with electron-updater (#20). It is bundled into one
 * file (bundle-updater.mjs), as the packaged app has no node_modules, and the Linux packages leave it out. Mail decides
 * which version (updates.cjs); this fetches that release's own list (latest-mac.yml, latest.yml) and the file it names,
 * checked against its SHA-512. Nothing is installed but by install(), which quit.cjs calls last.
 *
 *   Mac      Squirrel.Mac unpacks the zip and takes only an app signed as this one is.
 *   Windows  the installer, run when Mail has quit. Builds aren't signed (no certificate), so there is no publisher to
 *            check: what is checked is the SHA-512 in the release's list, both fetched over HTTPS from GitHub.
 */
'use strict';

const fs = require('fs');

const STAGE_MS = 5 * 60_000;
const NAME = 'Liberation-Mail';

/**
 * `updater`: electron-updater's MacUpdater or NsisUpdater. `native`: Electron's autoUpdater, for a Mac.
 * `quietly(error)` hears what goes wrong outside a call.
 */
function createInstaller({ updater, native = null, platform = process.platform, log = () => {}, stageMs = STAGE_MS }) {
  updater.autoDownload = false;
  // Never by itself, at an ordinary quit either: that may be the computer shutting down, with no time to finish.
  updater.autoInstallOnAppQuit = false;
  updater.allowDowngrade = false;
  updater.allowPrerelease = false;
  updater.disableWebInstaller = true;
  updater.logger = { info: text => log('Updater:', text), warn: text => log('Updater:', text), error: text => log('Updater:', text) };
  // It makes an id for this computer, keeps it, and sends it with each request, for staged releases. Mail has none.
  updater.getOrCreateStagingUserId = async () => '';
  updater.computeFinalHeaders = headers => {
    const { 'x-user-staging-id': _, ...rest } = headers;
    return { ...rest, 'User-Agent': NAME };
  };
  // Each failure is also the rejection of the call that met it; an 'error' nobody hears would be thrown.
  updater.on('error', error => log('Updater:', error?.message ?? String(error)));

  let staged = false;
  let staging = null;
  let last = Promise.resolve();

  async function fetchVersion(version, folder, onPercent) {
    staged = false;
    const progress = ({ percent }) => onPercent(percent);
    updater.on('download-progress', progress);
    try {
      // GitHub's file store answers one range at a time.
      updater.setFeedURL({ provider: 'generic', url: folder, useMultipleRangeRequest: false });
      const found = await updater.checkForUpdates();
      const info = found?.updateInfo;
      if (!found?.isUpdateAvailable || info?.version !== version) throw new Error(`Its list is for version ${String(info?.version)}, not ${version}`);
      // The release's own files, by name: never a link to somewhere else.
      if (!info.files?.length || !info.files.every(f => /^liberation-mail-[\w.-]+$/.test(f.url))) throw new Error('Its list names a file that isn’t the release’s');
      await updater.downloadUpdate();
    } finally {
      updater.removeListener('download-progress', progress);
    }
  }

  return {
    /**
     * The version's file, downloaded and checked; from `folder`, its release's files. One at a time: asked for another
     * while it downloads one (a release taken back), electron-updater would give the first as the second.
     */
    download(version, folder, onPercent = () => {}) {
      const mine = last.then(() => fetchVersion(version, folder, onPercent));
      last = mine.catch(() => {});
      return mine;
    },
    /**
     * Made ready while Mail runs. On a Mac, Squirrel unpacks it and checks its signature, which can fail (another
     * signature, Mail running from its disk image). Once it has, a Mac puts the new version in place when Mail next
     * quits, however it quits. On Windows there is only to see that the installer is still there: it isn't signed, and a
     * virus scanner may have taken it away since.
     */
    stage() {
      if (platform !== 'darwin') return fs.existsSync(updater.installerPath ?? '') ? Promise.resolve() : Promise.reject(new Error('The downloaded installer is gone'));
      if (staged) return Promise.resolve();
      // Asked again meanwhile: the same one, as Squirrel refuses a second.
      staging ??= new Promise((resolve, reject) => {
        const end = (settle, value) => {
          clearTimeout(timer);
          native.removeListener('update-downloaded', ready);
          native.removeListener('update-not-available', none);
          native.removeListener('error', failed);
          settle(value);
        };
        const ready = () => {
          staged = true;
          end(resolve);
        };
        const failed = error => end(reject, error instanceof Error ? error : new Error(String(error)));
        const none = () => failed(new Error('Squirrel found no update'));
        const timer = setTimeout(() => failed(new Error('Squirrel took too long')), stageMs);
        native.on('update-downloaded', ready);
        native.on('update-not-available', none);
        native.on('error', failed);
        native.checkForUpdates();
      }).finally(() => (staging = null));
      return staging;
    },
    /** Once Mail has stopped: hands over, and the new version opens. */
    install() {
      // On Windows with the installer's own small progress window, rather than nothing to see until Mail opens again.
      if (platform === 'darwin') updater.quitAndInstall();
      else updater.quitAndInstall(false, true);
    },
  };
}

/** The one for this computer, from the bundled electron-updater. */
function platformInstaller({ log }) {
  const { session, autoUpdater: native } = require('electron');
  const { MacUpdater, NsisUpdater } = require('./electron-updater.bundle.cjs');
  // Its own session (electronHttpExecutor.js): no cookies of any other, and the same two words about Mail as its own check.
  session.fromPartition('electron-updater', { cache: false }).setUserAgent(NAME, 'en');
  const mac = process.platform === 'darwin';
  return createInstaller({ updater: mac ? new MacUpdater() : new NsisUpdater(), native: mac ? native : null, log });
}

module.exports = { NAME, createInstaller, platformInstaller };
