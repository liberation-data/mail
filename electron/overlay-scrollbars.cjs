// overlay-scrollbars.cjs: on Linux, scroll bars that take no room and show only while scrolling, as a Mac's do and
// GNOME's own apps' do (#205). Chromium has them (its OverlayScrollbar feature), switched on before the app is ready.
// They are Mail's default on Linux; only GNOME's own setting turned off (Settings › Accessibility › Seeing › Always Show
// Scrollbars, org.gnome.desktop.interface overlay-scrolling) keeps bars that always show. A Mac and Windows keep their own.
const { execFileSync } = require('child_process');

/** How long (ms) GNOME may take to answer: the window waits for it, once, at start. */
const LIMIT_MS = 500;

/** True on Linux unless GNOME says its scroll bars always show; no gsettings, no such key, an error or no answer in time is true. */
function overlayScrollbars({ platform = process.platform, env = process.env, limit = LIMIT_MS } = {}) {
  if (platform !== 'linux') return false;
  try {
    const said = execFileSync('gsettings', ['get', 'org.gnome.desktop.interface', 'overlay-scrolling'], {
      env,
      timeout: limit,
      killSignal: 'SIGKILL',
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
    });
    return said.trim() !== 'false';
  } catch {
    return true;
  }
}

/**
 * Switches them on in [commandLine], app.commandLine, when overlayScrollbars says so: added to any enable-features Mail
 * was started with, as a second appendSwitch of it adds nothing: Chromium keeps only the features it was started with.
 * In mode/overlay: its default, mode/device, asks GTK, at times before GTK is ready, and then the bars always show (4
 * starts in 6 under Xvfb); GNOME's answer is overlayScrollbars'.
 */
function switchOn(commandLine, ask = {}) {
  if (!overlayScrollbars(ask)) return;
  const given = commandLine.getSwitchValue('enable-features');
  commandLine.appendSwitch('enable-features', given ? `${given},OverlayScrollbar:mode/overlay` : 'OverlayScrollbar:mode/overlay');
}

module.exports = { LIMIT_MS, overlayScrollbars, switchOn };
