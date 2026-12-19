// do-not-disturb.cjs: whether the system's Do Not Disturb is on, read once as new mail's sound is about to play (#87).
// Electron doesn't say on any system, and no desktop portal or freedesktop.org standard does, so each Linux desktop is
// asked in its own way; a Mac and Windows aren't asked.
const { execFile } = require('child_process');

/** How long (ms) a desktop may take to answer: the sound waits for it. */
const LIMIT_MS = 500;

/** By the desktop's name in XDG_CURRENT_DESKTOP: the tool, what it is asked, and its answer with Do Not Disturb on. */
const DESKTOPS = {
  // GNOME Shell's switch is this setting, the other way round.
  GNOME: ['gsettings', ['get', 'org.gnome.desktop.notifications', 'show-banners'], 'false'],
  // Plasma's own property of the notifications service: also on while an app or a mirrored screen holds them back.
  KDE: ['busctl', ['--user', '--auto-start=no', 'get-property', 'org.freedesktop.Notifications', '/org/freedesktop/Notifications', 'org.freedesktop.Notifications', 'Inhibited'], 'b true'],
};

/** True only when the desktop says so: another desktop, no such tool, an error or no answer in time is false. */
function doNotDisturb({ platform = process.platform, env = process.env, limit = LIMIT_MS } = {}) {
  // A list, as in ubuntu:GNOME.
  const name = platform === 'linux' && (env.XDG_CURRENT_DESKTOP ?? '').split(':').find(n => Object.hasOwn(DESKTOPS, n));
  if (!name) return Promise.resolve(false);
  const [tool, args, on] = DESKTOPS[name];
  return new Promise(resolve => {
    execFile(tool, args, { env, timeout: limit, killSignal: 'SIGKILL' }, (error, stdout) => resolve(!error && stdout.trim() === on));
  });
}

module.exports = { LIMIT_MS, doNotDisturb };
