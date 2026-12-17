// native-menus.cjs: how the desktop app turns the menus its page publishes (Desk's MenuHost: plain HostMenu data) into
// Electron's menu templates, and which keys it answers off a Mac. Apart from main.cjs, which needs Electron, so a test
// can drive it.
//
// Copied from Drivine Studio's native-menus.cjs (its tray's whileClosed left out: Mail has no menu bar extra, and
// reload keys left out: Ctrl+R and Ctrl+Shift+R are Reply and Reply all). Fornax4j Studio has its own (app-menu.cjs).
// A candidate for a shared package of the house's Electron shells.

/** Whether this Mac shows a menu item's sublabel: Electron draws one only from macOS 14.4. */
function showsSublabels(platform, systemVersion) {
  if (platform !== 'darwin') return false;
  const [major = 0, minor = 0] = String(systemVersion).split('.').map(Number);
  return major > 14 || (major === 14 && minor >= 4);
}

/** Electron takes a single & in a label for the key that opens it, and drops it: a mailbox named R&D keeps its &. */
const plain = label => String(label).replaceAll('&', '&&');

/**
 * The page's items as an Electron menu template. An item's detail goes under its label where the Mac shows a sublabel,
 * and after it where it doesn't. choose(id) is told the id of the item chosen.
 */
function pageItems(items, choose, { sublabels = true } = {}) {
  return items.map(item => {
    if (item.type === 'separator') return { type: 'separator' };
    const detail = item.detail ? String(item.detail) : '';
    return {
      label: plain(detail && !sublabels ? `${String(item.label)} (${detail})` : String(item.label)),
      enabled: item.enabled !== false,
      ...(typeof item.checked === 'boolean' ? { type: 'checkbox', checked: item.checked } : {}),
      ...(item.accelerator ? { accelerator: String(item.accelerator) } : {}),
      ...(detail && sublabels ? { sublabel: detail } : {}),
      // Electron flips a checkbox's tick before calling this; put back what the page says, which draws the menu again
      // only if choosing it changed anything.
      click: menuItem => {
        if (menuItem && typeof item.checked === 'boolean') menuItem.checked = item.checked;
        choose(String(item.id));
      },
    };
  });
}

/**
 * The menu bar as an Electron template, with the page's menus (Desk's MenuHost) among the app's own; with none, as
 * while the page loads, the app's own are all there, About included. items(menuItems) makes a page menu's items a
 * template. The page's app menu (Desk's: About Liberation Mail, Settings… ⌘,) joins the one named for the app, File leads Edit and
 * View, a Window menu of the page's leads the app's own Window menu, and the rest stand between. Only a Mac has it
 * (main.cjs); off a Mac the page draws Desk's menu bar, and the app has none, as Drivine Studio does.
 * View has no Reload: ⌘R and ⇧⌘R are the page's Reply and Reply all.
 */
function menuTemplate({ name, menus, items, showLog }) {
  const appMenu = menus.find(menu => menu.app);
  const pageWindow = menus.find(menu => !menu.app && !menu.status && menu.label === 'Window');
  const fileMenu = menus.find(menu => !menu.app && !menu.status && menu.label === 'File');
  const others = menus.filter(menu => menu !== appMenu && menu !== pageWindow && menu !== fileMenu && !menu.status);
  return [
    {
      label: name,
      submenu: [
        // About and Settings… are the page's, Desk's, first among the app's own items; before the page has said, the
        // system's About.
        ...(appMenu ? [...items(appMenu.items), { type: 'separator' }] : [{ role: 'about' }, { type: 'separator' }]),
        { label: 'Open log file', click: showLog },
        { type: 'separator' },
        { role: 'services' },
        { type: 'separator' },
        { role: 'hide' },
        { role: 'hideOthers' },
        { role: 'unhide' },
        { type: 'separator' },
        { role: 'quit' },
      ],
    },
    // File first after the app's menu, as a Mac app has it; then Edit and View, the app's own, and Window.
    ...(fileMenu ? [{ label: 'File', submenu: items(fileMenu.items) }] : []),
    {
      label: 'Edit',
      submenu: [
        { role: 'undo' },
        { role: 'redo' },
        { type: 'separator' },
        { role: 'cut' },
        { role: 'copy' },
        { role: 'paste' },
        { role: 'pasteAndMatchStyle' },
        { role: 'delete' },
        { role: 'selectAll' },
      ],
    },
    {
      label: 'View',
      submenu: [
        { role: 'toggleDevTools' },
        { type: 'separator' },
        { role: 'resetZoom' },
        { role: 'zoomIn' },
        { role: 'zoomOut' },
        { type: 'separator' },
        { role: 'togglefullscreen' },
      ],
    },
    ...others.map(menu => ({ label: plain(menu.label), submenu: items(menu.items) })),
    {
      label: 'Window',
      submenu: [
        ...(pageWindow ? [...items(pageWindow.items), { type: 'separator' }] : []),
        { role: 'minimize' },
        { role: 'zoom' },
        { type: 'separator' },
        { role: 'front' },
        { type: 'separator' },
        { role: 'window' },
      ],
    },
  ];
}

/*
 * Whether menus the page sent call for the Mac's menu bar to be built again: not when they are the ones drawn, since
 * building the bar again would close a menu open in it. drawn and next are { win, bar }: the window, and its menus as
 * JSON.
 */
const rebuildsBar = (drawn, next) => next.win !== drawn.win || next.bar !== drawn.bar;

/*
 * Which key a press was, as the native bar's accelerators read it on any layout (drivine-studio#188): its name where it has one
 * (F11, or Process and Dead, which are none of these keys); the character it types where that is a Latin letter, a
 * digit, =, + or -, so a remapped Latin layout keeps its own letters (AZERTY's Ctrl+A is not Ctrl+Q); else, where the
 * layout types no such character there (Russian's й, Greek's ;), the letter or digit printed on that key on a US
 * keyboard. Only a letter or digit key falls back: AZERTY types ) where US has -, and that is not Ctrl+-.
 */
function keyOf(input) {
  const typed = String(input.key ?? '').toLowerCase();
  if (/^[a-z0-9=+-]$/.test(typed) || typed.length > 1) return typed;
  const at = /^(?:Key([A-Z])|Digit([0-9]))$/.exec(String(input.code ?? ''));
  return at ? (at[1] ?? at[2]).toLowerCase() : typed;
}

/*
 * Off a Mac the app has no menu bar of its own: the page draws Desk's, whose items bind their own shortcuts (Settings…
 * Ctrl+, among them). What the native bar's roles did by key, the page can't: offMacKey says which a key press was, for
 * main.cjs to do, and null for any other, which the page gets. Copy, paste, undo and select all are the page's own, in
 * a text field, with no menu. No reload: Ctrl+R and Ctrl+Shift+R are Mail's Reply and Reply all.
 */
function offMacKey(input) {
  if (!input || input.type !== 'keyDown' || input.meta) return null;
  const key = keyOf(input);
  if (key === 'f11') return input.control || input.alt || input.shift ? null : 'togglefullscreen';
  if (!input.control || input.alt) return null;
  if (key === 'q') return input.shift ? null : 'quit';
  if (key === 'i') return input.shift ? 'toggleDevTools' : null;
  if (key === '0') return input.shift ? null : 'resetZoom';
  if (key === '=' || key === '+') return 'zoomIn';
  if (key === '-') return input.shift ? null : 'zoomOut';
  return null;
}

/** Does what offMacKey said a key was, to win (a BrowserWindow); quit() quits the app. */
function runKey(win, action, quit) {
  const contents = win.webContents;
  if (action === 'quit') quit();
  else if (action === 'toggleDevTools') contents.toggleDevTools();
  // As Electron's zoom roles do: half a level a step.
  else if (action === 'resetZoom') contents.setZoomLevel(0);
  else if (action === 'zoomIn') contents.setZoomLevel(contents.getZoomLevel() + 0.5);
  else if (action === 'zoomOut') contents.setZoomLevel(contents.getZoomLevel() - 0.5);
  else if (action === 'togglefullscreen') win.setFullScreen(!win.isFullScreen());
}

/**
 * The window's title from the page's: the thing shown, not the app (HIG). In a browser tab Desk's useDocumentTitle
 * names both, "“invoices” — Liberation Mail"; in the app's own window the app's name is already the window's, so it is left
 * off: "“invoices”". With nothing open the page's title is the app's name alone, and stays.
 */
function windowTitle(pageTitle, app, separator = ' — ') {
  const title = String(pageTitle ?? '').trim();
  const suffix = `${separator}${app}`;
  return title.endsWith(suffix) && title.length > suffix.length ? title.slice(0, -suffix.length) : title || app;
}

module.exports = { windowTitle, menuTemplate, offMacKey, runKey, rebuildsBar, showsSublabels, pageItems };
