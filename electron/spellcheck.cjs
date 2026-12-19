// spellcheck.cjs: spellcheck in compose with no connection for it. On Linux and Windows Electron checks spelling with
// Hunspell dictionaries (.bdic) that Chromium downloads from Google the first time a language is used; on a Mac it uses
// the system's spellchecker, and none of this applies. Mail ships the dictionaries instead (electron/dictionaries,
// fetched once by scripts/dictionaries.mjs; their licences are in NOTICE) and copies them, before Chromium looks, into
// the "Dictionaries" folder of the app's profile, where Chromium finds a dictionary already there and loads it without
// downloading. The languages are still the ones Electron picks from the system's, as before.
//
// Why copy rather than serve: setSpellCheckerDictionaryDownloadURL is fetched by Chromium's browser process with its
// own network loader, which takes neither file: nor an app's protocol.handle scheme (both fail, measured on Electron 45),
// so a dictionary can't be served from the app. The download URL is still pointed at the bundled folder as a file: URL,
// so it is never remote: a language Mail doesn't ship fails to "download" at once, on this computer, and has no
// spellcheck. Apart from main.cjs, so a test can drive it (spellcheck.test.mjs).
'use strict';

const fs = require('fs');
const path = require('path');
const { pathToFileURL } = require('url');

/** Whether Electron uses Hunspell dictionaries here: not on a Mac, which has the system's spellchecker. */
const usesHunspell = (platform = process.platform) => platform !== 'darwin';

/** The dictionaries shipped with the app: resources/dictionaries when packaged, else this checkout's. */
function bundledDir({ packaged, resourcesPath }) {
  return packaged ? path.join(resourcesPath, 'dictionaries') : path.join(__dirname, 'dictionaries');
}

/** The .bdic files of a folder, or none when it is missing (a Mac build ships none). */
function bdicFiles(dir, fsImpl = fs) {
  try {
    return fsImpl.readdirSync(dir).filter(name => name.endsWith('.bdic')).sort();
  } catch {
    return [];
  }
}

/** The languages of the bundled files, as Electron names them: en-US-10-2.bdic is en-US. */
const languageOf = file => file.replace(/-\d+-\d+\.bdic$/, '');

/**
 * A .bdic's first 32 bytes: its header, which holds the MD5 digest of the rest (Chromium's BDict). Two files with the
 * same size and header hold the same words; reading the header is all a start costs, not 18 MB.
 */
function header(file, fsImpl = fs) {
  const fd = fsImpl.openSync(file, 'r');
  try {
    const buffer = Buffer.alloc(32);
    return buffer.subarray(0, fsImpl.readSync(fd, buffer, 0, 32, 0));
  } finally {
    fsImpl.closeSync(fd);
  }
}

/** Whether the profile already holds this bundled file: the same size and header (so the same words). */
function same(source, target, fsImpl = fs) {
  try {
    return fsImpl.statSync(target).size === fsImpl.statSync(source).size && header(target, fsImpl).equals(header(source, fsImpl));
  } catch {
    return false;
  }
}

/**
 * Copies each bundled .bdic that the profile's Dictionaries folder lacks, or holds with other words (a copy cut short,
 * an older download), into it: through a temp file and a rename, so Chromium never reads half a file, and a copy that
 * fails (a full disk) leaves no temp file behind. Returns the files copied. Must run before the app is ready, ahead of
 * Chromium's first look.
 */
function seedDictionaries(from, userData, fsImpl = fs) {
  const to = path.join(userData, 'Dictionaries');
  const copied = [];
  const files = bdicFiles(from, fsImpl);
  if (!files.length) return copied;
  fsImpl.mkdirSync(to, { recursive: true });
  // Temp files a run that was killed mid-copy left (named for its pid): each is a dictionary's size, and nothing reads them.
  for (const name of fsImpl.readdirSync(to)) if (/\.bdic\.\d+\.tmp$/.test(name)) fsImpl.rmSync(path.join(to, name), { force: true });
  for (const name of files) {
    const source = path.join(from, name);
    const target = path.join(to, name);
    if (same(source, target, fsImpl)) continue;
    const temp = `${target}.${process.pid}.tmp`;
    try {
      fsImpl.copyFileSync(source, temp);
      fsImpl.renameSync(temp, target);
    } catch (error) {
      fsImpl.rmSync(temp, { force: true });
      throw error;
    }
    copied.push(name);
  }
  return copied;
}

/** The download URL: the bundled folder, as a file: URL ending in a slash (Chromium appends the file's name). */
const downloadURL = from => {
  const href = pathToFileURL(from).href;
  return href.endsWith('/') ? href : `${href}/`;
}

/**
 * Before the app is ready: the bundled dictionaries into the profile. Returns what was done, for the log; nothing off
 * Hunspell's platforms.
 */
function prepare({ platform = process.platform, packaged, resourcesPath, userData, fsImpl = fs }) {
  if (!usesHunspell(platform)) return { from: null, copied: [], languages: [] };
  const from = bundledDir({ packaged, resourcesPath });
  const copied = seedDictionaries(from, userData, fsImpl);
  return { from, copied, languages: bdicFiles(from, fsImpl).map(languageOf) };
}

/**
 * Once the app is ready, before any window: the session's download URL is the bundled folder, never Google's, and what
 * Chromium does with each language is kept (status) and logged. A "download" here is Chromium asking for a language
 * Mail doesn't ship; it fails at once, on this computer.
 */
function useBundled(session, { from, log = () => {} }) {
  const status = { initialized: [], downloads: [], failures: [] };
  if (!from) return status;
  session.setSpellCheckerDictionaryDownloadURL(downloadURL(from));
  session.on('spellcheck-dictionary-initialized', (_e, language) => status.initialized.push(language));
  session.on('spellcheck-dictionary-download-begin', (_e, language) => status.downloads.push(language));
  session.on('spellcheck-dictionary-download-failure', (_e, language) => {
    status.failures.push(language);
    log(`Spellcheck: Mail has no dictionary for ${language}, so it isn't checked (Mail downloads none)`);
  });
  return status;
}

module.exports = { bdicFiles, bundledDir, downloadURL, languageOf, prepare, seedDictionaries, useBundled, usesHunspell };
