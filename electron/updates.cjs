/*
 * New versions (#20): finds out that there is one, the same way on every platform, and says how this copy of Mail gets
 * it. On a Mac and Windows it is downloaded, then installed when the person asks (updater.cjs, quit.cjs); on Linux Mail
 * downloads and installs nothing: it shows the command for how it was installed, or a link. Apart from main.cjs, which
 * needs Electron, so a test can drive it (updates.test.mjs).
 *
 * What comes from the network is only ever compared: a version must be three plain numbers, and every link and command
 * is built here from it.
 */
'use strict';

const fs = require('fs');
const path = require('path');

const REPO = 'https://github.com/liberation-data/mail';
/** GitHub's latest published release: never a draft or a pre-release. */
const LATEST = 'https://api.github.com/repos/liberation-data/mail/releases/latest';
const PACKAGE = 'liberation-mail';
/** The house's package repository: its address in dnf's or apt's files means it is set up (repositorySetUp). */
const PACKAGES_HOST = 'packages.liberation-data.com';

/** The first look, once Mail has settled, then one a day. Whether a day has passed is asked each hour: a computer sleeps. */
const FIRST_MS = 60_000;
const DAY_MS = 24 * 3600_000;
const HOUR_MS = 3600_000;
/**
 * How long Windows' installer may still be at work after Mail quit for it. Mail opened again by hand in that time is the
 * old one, and not yet a failed update: the installer closes it and opens the new one.
 */
const INSTALLER_MS = 3 * 60_000;

/** 'v1.2.3' or '1.2.3' as '1.2.3'; null for anything else, so nothing else is ever put in a command or a link. */
function parseVersion(text) {
  const at = typeof text === 'string' ? /^v?((?:0|[1-9]\d{0,4})(?:\.(?:0|[1-9]\d{0,4})){2})$/.exec(text) : null;
  return at ? at[1] : null;
}

/** Whether version a comes after b. Both as parseVersion gives them; false when either isn't a version. */
function newer(a, b) {
  if (!parseVersion(a) || !parseVersion(b)) return false;
  const [x, y] = [a, b].map(v => parseVersion(v).split('.').map(Number));
  const at = x.findIndex((n, i) => n !== y[i]);
  return at >= 0 && x[at] > y[at];
}

/**
 * The file of a release that each kind of copy takes, by process.arch: the names electron-builder gives them (package.json
 * artifactName). On a Mac and Windows the list electron-updater reads, which names the file and its SHA-512.
 */
const FILES = {
  rpm: { x64: 'liberation-mail-linux-x86_64.rpm', arm64: 'liberation-mail-linux-aarch64.rpm' },
  deb: { x64: 'liberation-mail-linux-amd64.deb', arm64: 'liberation-mail-linux-arm64.deb' },
  appimage: { x64: 'liberation-mail-linux-x86_64.AppImage', arm64: 'liberation-mail-linux-arm64.AppImage' },
  mac: { arm64: 'latest-mac.yml' },
  win: { x64: 'latest.yml' },
};

const releasePage = version => `${REPO}/releases/tag/v${version}`;
const releaseFolder = version => `${REPO}/releases/download/v${version}`;

/** The file Mail's .rpm and .deb own (electron/build/linux/installed-by-package.*), as the package repository asks. */
const MARKER = `/usr/share/${PACKAGE}/installed-by-package`;

/**
 * 'dnf' or 'apt' when this running copy of Mail is the one that package manager installed, else null: the marker
 * (MARKER) is there, names Mail's package and a manager, and its prefix, an absolute path, is the folder Mail runs
 * from, real paths compared. A copy elsewhere (a build, an unpacked folder, a second copy) isn't, whatever the file
 * says. The package repository's own reader (its README, "Installed-by-package"), with the file system passed in for
 * the tests, and a relative prefix refused rather than read from the folder Mail was started in.
 */
function installedByPackage({ platform = process.platform, execPath = process.execPath, read = readText, realpath = fs.realpathSync, file = MARKER } = {}) {
  if (platform !== 'linux') return null;
  const text = read(file);
  if (typeof text !== 'string') return null;
  const fields = {};
  for (const line of text.split('\n')) {
    const at = line.indexOf('=');
    if (at > 0 && !line.startsWith('#')) fields[line.slice(0, at).trim()] = line.slice(at + 1).trim();
  }
  if (fields.package !== PACKAGE || !['dnf', 'apt'].includes(fields.manager) || !path.isAbsolute(fields.prefix ?? '')) return null;
  try {
    const here = realpath(path.dirname(execPath));
    const prefix = realpath(fields.prefix);
    if (here !== prefix && !here.startsWith(prefix + path.sep)) return null;
  } catch {
    return null;
  }
  return fields.manager;
}

/**
 * How this copy of Mail was installed: { kind, arch, tool, packaged }. kind: 'mac', 'win', 'rpm', 'deb', 'appimage', or
 * 'other' (an unpacked folder). tool: what installs a package here, 'dnf', 'zypper' or 'apt'; null when none of them
 * does. packaged: the package manager installed this very copy (installedByPackage), so it is updated by that alone. No
 * package manager is asked.
 *
 * The marker comes first, where its manager is on this computer (and, for dnf, the system is neither an image nor
 * openSUSE, whose own is zypper). Then electron-builder's resources/package-type, which the rpm and the deb carry too.
 * An AppImage runs from where it mounted itself ($APPDIR); $APPIMAGE alone may come from another AppImage that started
 * this Mail, a terminal say.
 */
function installedAs({ platform = process.platform, arch = process.arch, env = process.env, execPath = process.execPath, resourcesPath = process.resourcesPath, read = readText, exists = fs.existsSync, realpath = fs.realpathSync } = {}) {
  if (platform === 'darwin') return { kind: 'mac', arch, tool: null, packaged: false };
  if (platform === 'win32') return { kind: 'win', arch, tool: null, packaged: false };
  if (platform !== 'linux') return { kind: 'other', arch, tool: null, packaged: false };
  if (env.APPIMAGE && env.APPDIR && execPath.startsWith(`${env.APPDIR.replace(/\/+$/, '')}/`)) return { kind: 'appimage', arch, tool: null, packaged: false };
  const manager = installedByPackage({ platform, execPath, read, realpath });
  if (manager && exists(`/usr/bin/${manager}`) && !(manager === 'dnf' && (exists('/run/ostree-booted') || suse(read)))) {
    return { kind: manager === 'dnf' ? 'rpm' : 'deb', arch, tool: manager, packaged: true };
  }
  return { ...installedFrom({ arch, resourcesPath, read, exists }), packaged: false };
}

/** installedAs without the marker: by electron-builder's resources/package-type, and what installs packages here. */
function installedFrom({ arch, resourcesPath, read, exists }) {
  const type = (read(path.join(resourcesPath, 'package-type')) ?? '').trim();
  if (type === 'deb') return { kind: 'deb', arch, tool: exists('/usr/bin/apt') ? 'apt' : null };
  if (type !== 'rpm') return { kind: 'other', arch, tool: null };
  // An image-based system (Silverblue) has dnf, which can't change what the system is made of.
  if (exists('/run/ostree-booted')) return { kind: 'rpm', arch, tool: null };
  // openSUSE may have dnf too, and Fedora zypper: the system's own first.
  const tool = (suse(read) ? ['zypper', 'dnf'] : ['dnf', 'zypper']).find(name => exists(`/usr/bin/${name}`)) ?? null;
  return { kind: 'rpm', arch, tool };
}

const suse = read => /^ID(_LIKE)?=.*suse/m.test(read('/etc/os-release') ?? '');

function readText(file) {
  try {
    return fs.readFileSync(file, 'utf8');
  } catch {
    return null;
  }
}

/** The text of the files in a folder whose names end so; none when it can't be read. */
function readFolder(dir, ending) {
  try {
    return fs.readdirSync(dir).filter(name => ending.test(name)).map(name => readText(path.join(dir, name)) ?? '');
  } catch {
    return [];
  }
}

/**
 * Whether the house's package repository is set up for this tool, and on: by its address in the files dnf and apt
 * read. `folder(dir, ending)` gives the files' text (readFolder), `read(file)` one file's.
 */
function repositorySetUp(tool, { folder = readFolder, read = readText } = {}) {
  const ours = text => new RegExp(`\\bhttps?://${PACKAGES_HOST.replaceAll('.', '\\.')}(?=[/\\s]|$)`, 'm').test(text);
  // Comments say the address too.
  const bare = text => text.replace(/^\s*[#;].*$/gm, '');
  if (tool === 'apt') {
    const lines = [read('/etc/apt/sources.list') ?? '', ...folder('/etc/apt/sources.list.d', /\.list$/)].flatMap(text => bare(text).split('\n'));
    if (lines.some(line => /^\s*deb\s/.test(line) && ours(line))) return true;
    const stanzas = folder('/etc/apt/sources.list.d', /\.sources$/).flatMap(text => bare(text).split(/\n\s*\n/));
    return stanzas.some(stanza => ours(stanza) && !/^Enabled:\s*(no|false|0|off)\s*$/im.test(stanza));
  }
  if (tool !== 'dnf') return false;
  const sections = folder('/etc/yum.repos.d', /\.repo$/).flatMap(text => bare(text).split(/^(?=\s*\[)/m));
  return sections.some(section => ours(/^\s*baseurl\s*=.*(?:\n[ \t]+.*)*/m.exec(section)?.[0] ?? '') && !/^\s*enabled\s*=\s*(0|no|false|off)\s*$/im.test(section));
}

/**
 * How this copy of Mail gets a version: { how, command, download, page }.
 * how: 'restart' (downloaded here, installed on a restart), 'command' (one to copy and run in a terminal) or 'download'.
 * `files`: the names of the release's files; a kind whose file isn't there gets the release's page.
 * `inRepository`: the package repository's command, for a packaged copy (installedAs) where the repository is set up:
 * dnf's or apt's, as zypper's copies are never packaged.
 */
function howToGet(version, { kind, arch, tool }, { files = [], inRepository = false } = {}) {
  if (!version || parseVersion(version) !== version) throw new Error('Not a version');
  const page = releasePage(version);
  const file = FILES[kind]?.[arch];
  if (!file || !files.includes(file)) return { how: 'download', command: null, download: page, page };
  if (kind === 'mac' || kind === 'win') return { how: 'restart', command: null, download: page, page };
  const download = `${releaseFolder(version)}/${file}`;
  const command = {
    dnf: inRepository ? `sudo dnf upgrade --refresh ${PACKAGE}` : `sudo dnf install ${download}`,
    // The packages on GitHub aren't signed (the repository's are): dnf takes one named by its link, zypper asks to be told.
    zypper: `sudo zypper install --allow-unsigned-rpm ${download}`,
    // In /tmp, where apt's own user can read it: from a home folder apt warns that it can't.
    apt: inRepository ? `sudo apt update && sudo apt install --only-upgrade ${PACKAGE}` : `wget -O /tmp/${PACKAGE}.deb ${download} && sudo apt install /tmp/${PACKAGE}.deb`,
  }[tool];
  return command ? { how: 'command', command, download, page } : { how: 'download', command: null, download, page };
}

/** GitHub's answer about its latest release as { version, files }; null when it isn't one to offer. */
function readRelease(body) {
  if (!body || typeof body !== 'object' || body.draft !== false || body.prerelease !== false) return null;
  const version = parseVersion(body.tag_name);
  if (!version) return null;
  // One still uploading, or whose upload was cut off, can't be had.
  const files = Array.isArray(body.assets) ? body.assets.filter(a => (a?.state ?? 'uploaded') === 'uploaded').map(a => a?.name).filter(name => typeof name === 'string') : [];
  return { version, files };
}

/**
 * What is kept between runs, in a file of its own: the choices { automatic, putAway }, and `installing`, the version a
 * restart to update was to install (#715), with `installingAt`, when it quit for that, so the next start can tell whether
 * it did. Anything else in it is ignored.
 */
function createChoices(file, { log = () => {} } = {}) {
  let kept = { automatic: true, putAway: null, installing: null, installingAt: null };
  try {
    const read = JSON.parse(readText(file) ?? '{}');
    kept = { automatic: read?.automatic !== false, putAway: parseVersion(read?.putAway), installing: parseVersion(read?.installing), installingAt: Number.isSafeInteger(read?.installingAt) ? read.installingAt : null };
  } catch {
    log('The choices about updates could not be read; starting from the usual ones');
  }
  return {
    get automatic() {
      return kept.automatic;
    },
    get putAway() {
      return kept.putAway;
    },
    get installing() {
      return kept.installing;
    },
    get installingAt() {
      return kept.installingAt;
    },
    set(next) {
      kept = { ...kept, ...next };
      try {
        fs.writeFileSync(file, `${JSON.stringify(kept)}\n`, { mode: 0o600 });
      } catch (error) {
        log('The choices about updates could not be kept:', error.message);
      }
    },
  };
}

/**
 * Follows new versions for the page (state, changed). `version`: this Mail's. `installed`: installedAs. `get(url)`: the
 * request, a promise of a Buffer. `installer`: on a Mac and Windows, updater.cjs's { download, forget }.
 *
 * A failure nobody asked about is only logged. One check at a time, and one download; a version put away isn't
 * announced again (Settings still has it).
 */
function createUpdates({ version, installed, get, choices, installer = null, setUp = repositorySetUp, changed = () => {}, log = () => {}, now = Date.now, timers = { setTimeout, setInterval, clearTimeout, clearInterval } }) {
  let found = null; // { version, how, command, download, page, stage, percent }
  let error = null;
  let checkedAt = null;
  let tried = null;
  let checking = null;
  let asked = false;
  const running = [];
  // Mail quit to install a version, and started again older than it (#715): the update failed (on a Mac, Squirrel gives
  // up and the old version opens again). Said once, so the same restart isn't offered as though nothing happened. Kept
  // until this start alone: the next one says nothing of it. A newer version that can be had takes its place (settle).
  let notUpdated = null; // { version, page }
  // That version, linked to rather than restarted into for the rest of this run, the notice put away or not.
  let didntInstall = null;
  // The same while Windows' installer may still be at work (INSTALLER_MS): nothing is said of it yet, and it stays kept.
  let waitingFor = null;
  const failedToInstall = () => {
    log(`Mail quit to install version ${didntInstall}, but this is still ${version}: the update failed`);
    notUpdated = { version: didntInstall, page: releasePage(didntInstall) };
    waitingFor = null;
    choices.set({ installing: null, installingAt: null });
  };
  /** How much longer that may be; 0 for a time not kept, or one still to come (the clock was changed). */
  const installerLeft = () => {
    const since = installed.kind === 'win' && choices.installingAt !== null ? now() - choices.installingAt : -1;
    return since >= 0 ? Math.max(0, INSTALLER_MS - since) : 0;
  };
  if (choices.installing) {
    if (!newer(choices.installing, version)) choices.set({ installing: null, installingAt: null });
    else {
      didntInstall = choices.installing;
      if (installerLeft() > 0) {
        waitingFor = didntInstall;
        log(`Mail quit to install version ${didntInstall} a moment ago, and this is still ${version}: the installer may still be at work`);
      } else failedToInstall();
    }
  }

  /** Whether what was found can be had now: a download under way shows in Settings only. */
  const toBeHad = () => found !== null && found.version !== waitingFor && (found.how !== 'restart' || ['ready', 'restarting', 'stuck'].includes(found.stage));
  const offered = () => toBeHad() && choices.putAway !== found.version;
  /** A failed update's notice gives way to a newer version, once that can be had; one put away too, or it would be announced again. */
  const settle = () => {
    if (notUpdated && toBeHad() && newer(found.version, notUpdated.version)) notUpdated = null;
  };

  const state = () => ({
    version,
    automatic: choices.automatic,
    checking: checking !== null && asked,
    checkedAt,
    error,
    update: found && { ...found },
    notUpdated: notUpdated && { ...notUpdated },
    // A failed update is said in its place.
    announce: notUpdated !== null || offered(),
  });
  const tell = () => {
    settle();
    changed(state());
  };
  const stage = (of, next) => {
    if (found !== of) return;
    Object.assign(found, next);
    tell();
  };

  /** A newer version's file, in the background. One that failed is tried again at the next check. */
  async function download(it) {
    stage(it, { stage: 'downloading', percent: 0 });
    log(`Downloading version ${it.version}`);
    try {
      await installer.download(it.version, releaseFolder(it.version), percent => {
        const whole = Math.max(0, Math.min(100, Math.floor(percent)));
        if (whole !== it.percent) stage(it, { percent: whole });
      });
      log(`Version ${it.version} is downloaded`);
      stage(it, { stage: 'ready' });
    } catch (failure) {
      log(`Version ${it.version} could not be downloaded:`, failure.message);
      stage(it, { stage: 'failed' });
    }
  }

  async function look() {
    const release = readRelease(JSON.parse((await get(LATEST)).toString('utf8')));
    if (!release) throw new Error('The latest release is not one Mail can read');
    // The version that failed to install was withdrawn: its page is gone, and what is the latest now is offered as any is.
    if ((notUpdated || waitingFor) && newer(didntInstall, release.version)) {
      log(`Version ${didntInstall} is no longer the latest: ${release.version} is`);
      if (waitingFor) choices.set({ installing: null, installingAt: null });
      notUpdated = waitingFor = null;
    }
    if (!newer(release.version, version)) {
      log(`No newer version: the latest is ${release.version}`);
      found = null;
      return;
    }
    const same = found?.version === release.version;
    // Downloaded, on its way, or restarting into it: left as it is.
    if (found?.how === 'restart' && (['downloading', 'restarting'].includes(found.stage) || (same && found.stage === 'ready'))) return;
    // Only GitHub is asked, never the package repository. A packaged copy where the repository is set up gets its
    // command; any other copy, GitHub's (a package from GitHub carries the marker too, and the repository may not serve
    // it). The repository carries x86_64 alone. Its index may follow GitHub's release by a few minutes: dnf's --refresh
    // reads the index anew, and apt's update does.
    const inRepository = installed.arch === 'x64' && Boolean(installed.packaged && installed.tool) && setUp(installed.tool);
    const way = howToGet(release.version, installed, { files: release.files, inRepository });
    // The version that just failed to install is linked to, not offered by a restart that would fail the same way.
    if (way.how === 'restart' && (!installer || didntInstall === release.version)) way.how = 'download';
    if (!same) log(`Version ${release.version} is available (${way.how})`);
    const it = { version: release.version, ...way, stage: null, percent: null };
    found = it;
    if (it.how === 'restart') void download(it);
  }

  const api = {
    state,
    /** Asks now. `byHand`: the person did, so a failure is said. */
    check({ byHand = false } = {}) {
      if (byHand) {
        asked = true;
        error = null;
      }
      checking ??= (async () => {
        tried = now();
        try {
          await look();
          checkedAt = now();
          error = null;
        } catch (failure) {
          log('Could not check for a new version:', failure.message);
          if (asked) error = 'unreachable';
          // Again at the next hour, not the next day: a computer that wakes may not be online yet.
          tried = null;
        } finally {
          checking = null;
          asked = false;
          tell();
        }
      })();
      tell();
      return checking;
    },
    /** Once, as the app starts. */
    start() {
      const due = () => choices.automatic && (tried === null || now() - tried >= DAY_MS) && void api.check();
      running.push(timers.setTimeout(() => {
        due();
        running.push(timers.setInterval(due, HOUR_MS));
        running.at(-1)?.unref?.();
      }, FIRST_MS));
      running[0]?.unref?.();
      if (waitingFor === null) return;
      running.push(timers.setTimeout(() => {
        if (waitingFor === null) return;
        failedToInstall();
        tell();
      }, installerLeft()));
      running.at(-1)?.unref?.();
    },
    stop() {
      for (const timer of running.splice(0)) {
        timers.clearTimeout(timer);
        timers.clearInterval(timer);
      }
    },
    setAutomatic(on) {
      choices.set({ automatic: on === true });
      tell();
    },
    /** Not now: this version isn't announced again. A failed update's notice, put away, puts its version away too. */
    putAway() {
      if (notUpdated) {
        choices.set({ putAway: notUpdated.version });
        notUpdated = null;
      } else if (found) choices.set({ putAway: found.version });
      else return;
      tell();
    },
    /** Restart to update is quitting to install this version (installer.install): kept, for the next start to check. */
    installing(next) {
      if (!parseVersion(next)) return;
      waitingFor = null;
      choices.set({ installing: next, installingAt: now() });
    },
    /** Restart to update was chosen, or not gone through with ('ready'), or couldn't be done ('stuck'). */
    restarting(next = 'restarting') {
      // Any quit called off says 'ready': one that couldn't be installed still can't.
      if (next === 'ready' && found?.stage !== 'restarting') return;
      if (found?.how === 'restart' && ['ready', 'restarting', 'stuck'].includes(found.stage)) stage(found, { stage: next });
    },
    /** Whether a version waits to be installed on a restart. */
    get ready() {
      return found?.how === 'restart' && (found.stage === 'ready' || found.stage === 'stuck');
    },
  };
  return api;
}

module.exports = { DAY_MS, FILES, FIRST_MS, HOUR_MS, INSTALLER_MS, LATEST, MARKER, createChoices, createUpdates, howToGet, installedAs, installedByPackage, newer, parseVersion, readRelease, repositorySetUp };
