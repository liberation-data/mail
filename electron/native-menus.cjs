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

/** Desk's names for keys an accelerator names otherwise; any other single character is itself, a letter upper-cased. */
const KEYS = {
  arrowup: 'Up', arrowdown: 'Down', arrowleft: 'Left', arrowright: 'Right', backspace: 'Backspace', delete: 'Delete',
  escape: 'Escape', esc: 'Escape', enter: 'Return', return: 'Return', tab: 'Tab', ' ': 'Space', space: 'Space',
  comma: ',', backquote: '`', '+': 'Plus', home: 'Home', end: 'End', pageup: 'PageUp', pagedown: 'PageDown',
};

/**
 * A Desk shortcut ('mod+shift+v', 'mod+alt+arrowright') as an Electron accelerator ('CmdOrCtrl+Shift+V',
 * 'CmdOrCtrl+Alt+Right'); undefined for a key Electron has no name for (any outside ASCII: accelerator_util.cc refuses
 * them), which then gets none rather than a wrong one.
 */
function accelerator(shortcut) {
  const parts = String(shortcut).toLowerCase().split('+');
  // 'mod++' is mod and the + key.
  const key = parts.at(-1) === '' && parts.at(-2) === '' ? (parts.splice(-2), '+') : parts.pop();
  const name = KEYS[key] ?? (/^f([1-9]|1[0-9]|2[0-4])$/.test(key) ? key.toUpperCase() : /^[!-~]$/.test(key) ? key.toUpperCase() : undefined);
  if (!name) return undefined;
  const mods = [
    parts.includes('mod') || parts.includes('super') ? 'CmdOrCtrl' : '',
    parts.includes('ctrl') ? 'Ctrl' : '',
    parts.includes('alt') || parts.includes('option') ? 'Alt' : '',
    parts.includes('shift') ? 'Shift' : '',
  ];
  return [...mods.filter(Boolean), name].join('+');
}

/**
 * The page's items as an Electron menu template. An item's detail goes under its label where the Mac shows a sublabel,
 * and after it where it doesn't. Its shortcut is its accelerator: Desk leaves keys with ⌘ to the host (MenuHost), so the
 * native bar is what answers them. An action's (showOnly) is the page's to answer: Desk binds it, and takes the key. It is
 * marked registerAccelerator: false, which Electron honours only on Linux and Windows: on a Mac it is a key equivalent
 * all the same, but the bar comes after the page, so it answers only a key the page has left. choose(id) is told the id
 * of the item chosen.
 */
function pageItems(items, choose, { sublabels = true } = {}) {
  return items.map(item => {
    if (item.type === 'separator') return { type: 'separator' };
    const detail = item.detail ? String(item.detail) : '';
    const key = item.shortcut ? accelerator(item.shortcut) : undefined;
    return {
      label: plain(detail && !sublabels ? `${String(item.label)} (${detail})` : String(item.label)),
      enabled: item.enabled !== false,
      ...(typeof item.checked === 'boolean' ? { type: 'checkbox', checked: item.checked } : {}),
      ...(key ? { accelerator: key, ...(item.showOnly ? { registerAccelerator: false } : {}) } : {}),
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
 * Whether an item of the page's, by its id (Desk's: its menu, its place there and its label), opens a file chooser: a page may
 * only on what the person has just done in it, which a choice in the system's bar isn't, so main.cjs says that they did.
 */
const opensChooser = id => /^file:\d+:Attach files…$/.test(String(id));

/*
 * The keys and names Electron gives the roles this bar uses, on a Mac (Electron's menu-item-roles): what a page item is
 * matched against, to stand in a role's place, and what keeps the bar's keys apart.
 */
const ROLES = {
  undo: { label: 'Undo', accelerator: 'CmdOrCtrl+Z' },
  redo: { label: 'Redo', accelerator: 'Shift+CmdOrCtrl+Z' },
  cut: { label: 'Cut', accelerator: 'CmdOrCtrl+X' },
  copy: { label: 'Copy', accelerator: 'CmdOrCtrl+C' },
  paste: { label: 'Paste', accelerator: 'CmdOrCtrl+V' },
  pasteAndMatchStyle: { label: 'Paste and Match Style', accelerator: 'Shift+Alt+CmdOrCtrl+V' },
  delete: { label: 'Delete' },
  selectAll: { label: 'Select All', accelerator: 'CmdOrCtrl+A' },
  toggleDevTools: { label: 'Toggle Developer Tools', accelerator: 'Alt+CmdOrCtrl+I' },
  resetZoom: { label: 'Actual Size', accelerator: 'CmdOrCtrl+0' },
  zoomIn: { label: 'Zoom In', accelerator: 'CmdOrCtrl+Plus' },
  zoomOut: { label: 'Zoom Out', accelerator: 'CmdOrCtrl+-' },
  togglefullscreen: { label: 'Toggle Full Screen', accelerator: 'Ctrl+CmdOrCtrl+F' },
  hide: { label: 'Hide', accelerator: 'CmdOrCtrl+H' },
  hideOthers: { label: 'Hide Others', accelerator: 'Alt+CmdOrCtrl+H' },
  quit: { label: 'Quit', accelerator: 'CmdOrCtrl+Q' },
  minimize: { label: 'Minimize', accelerator: 'CmdOrCtrl+M' },
  // Desk names it Maximize in a look other than the Mac's.
  zoom: { label: 'Zoom', aliases: ['Maximize'] },
};

/** An accelerator as one key to compare by, on a Mac: 'Shift+Alt+CmdOrCtrl+V' and 'Command+Option+Shift+v' are one. */
function keyName(acc) {
  if (!acc) return null;
  const parts = String(acc).split('+');
  const key = parts.pop().toUpperCase();
  const mods = parts.map(m => ({ cmdorctrl: 'cmd', commandorcontrol: 'cmd', command: 'cmd', super: 'cmd', meta: 'cmd', control: 'ctrl', option: 'alt' })[m.toLowerCase()] ?? m.toLowerCase());
  return [...new Set(mods)].sort().concat(key === '=' ? 'PLUS' : key).join('+');
}

/** An item's key as keyName gives it, a role's included, or null. */
const itemKey = item => keyName(item.accelerator ?? (item.role ? ROLES[item.role]?.accelerator : undefined));

/*
 * Focus in a text field: Electron gives the page each key first and the menu only one it leaves unhandled (Chromium's
 * RenderWidgetHostViewCocoa performKeyEquivalent: sends ⌘ keys to the page; Electron's PlatformHandleKeyboardEvent,
 * electron_api_web_contents_mac.mm, hands what comes back unhandled to the main menu's performKeyEquivalent). So a key
 * the field doesn't take (⌃⌘A, ⇧⌘L) reaches the bar and acts on the selected message while the person types, and on a
 * Mac Blink binds no ⌘A, ⌘Z, ⌘X/C/V (editing_behavior.cc): the field has those only through the Edit menu's roles.
 * While a field has focus, then, the menus that act on the selection lose their keys, every page item loses a key a
 * field uses, and no page item on such a key stands in for an editing role (merge); all stay shown, enabled, to click.
 * Message › Send keeps its key (⇧⌘D, which no field uses): it acts on the message being written, in front, whose
 * fields have the keyboard while it is written (#234), never on the selection.
 */
const ACTS_ON_SELECTION = new Set(['Message']);
const ACTS_ON_THE_WINDOW = new Set(['Send']);
const EDITING_KEYS = new Set(['BACKSPACE', 'DELETE', 'LEFT', 'RIGHT', 'UP', 'DOWN', 'HOME', 'END', 'PAGEUP', 'PAGEDOWN', 'RETURN', 'ENTER', 'TAB', 'SPACE']);
/** Whether a text field uses this key: any without ⌘ (typing, ⌥ and ⌃ editing), ⌘ with an editing key, ⌘A/X/C/V, ⌘Z, ⇧⌘Z. */
function typingKey(acc) {
  const parts = keyName(acc)?.split('+');
  if (!parts) return false;
  const key = parts.pop();
  if (!parts.includes('cmd')) return true;
  const others = parts.filter(m => m !== 'cmd' && m !== 'shift');
  const shift = parts.includes('shift');
  // ⇧ with an editing key extends the selection; ⇧⌘Z is Redo, while ⇧⌘V is no field's.
  return !others.length && (EDITING_KEYS.has(key) || key === 'Z' || (!shift && ['A', 'X', 'C', 'V'].includes(key)));
}

/*
 * Zoom Out on a Mac, in the role's place: half a level a step as the role's, but no further than LEAST_ZOOM (58%). The
 * window's own controls keep their size while the page's top row, left clear for them, shrinks with it, and below about 51% the
 * sidebar's first buttons would be under them (#449); 54% at the smallest text.
 */
const LEAST_ZOOM = -3;
const ZOOM_OUT = {
  ...ROLES.zoomOut,
  click: (_item, win) => {
    const contents = win?.webContents;
    contents?.setZoomLevel(Math.max(LEAST_ZOOM, contents.getZoomLevel() - 0.5));
  },
};

/** The bar as it stands while a text field has focus (above): the same items, some without their keys. */
function leaveFieldKeys(bar) {
  return bar.map(menu => ({
    ...menu,
    submenu: menu.submenu.map(item => {
      const onSelection = ACTS_ON_SELECTION.has(menu.label) && !ACTS_ON_THE_WINDOW.has(item.label);
      if (item.role || !item.accelerator || !(onSelection || typingKey(item.accelerator))) return item;
      const { accelerator: _, registerAccelerator: __, ...keyless } = item;
      return keyless;
    }),
  }));
}

/** Whether a page item does what a role does: the same key, or, with no key, the same name ('Zoom', 'Maximize'). */
function sameAsRole(item, role) {
  const known = ROLES[role];
  if (!known || item.type === 'separator' || item.role) return false;
  if (item.accelerator) return keyName(item.accelerator) === keyName(known.accelerator);
  const label = String(item.label).toLowerCase();
  return [known.label, ...(known.aliases ?? [])].some(name => name.toLowerCase() === label);
}

/** A template's items split at its separators, empty groups left out. */
function groups(items) {
  const out = [[]];
  for (const item of items) item.type === 'separator' ? out.push([]) : out.at(-1).push(item);
  return out.filter(group => group.length);
}

/** Groups as a template, a separator between each two. */
const joined = list => list.filter(group => group.length).flatMap((group, i) => (i ? [{ type: 'separator' }, ...group] : group));

/**
 * One menu from the app's own (Edit's roles) and the page's menu of the same name, so the bar has one of each. A page
 * item that does what a role does takes the role's place while the page can do it, which then goes to whatever in the
 * page is responsible (Mail's Undo Archive; the editor's Paste and match style); while it can't, the role stays and
 * goes to the focused field, as Electron's roles do, and in a text field it always does for a key the field uses (a
 * message's body takes the role's Undo too: prosemirror-history answers the historyUndo it fires). The rest of that
 * item's group follows it (Paste as quotation after Paste and match style), and a group with no such item goes before
 * the app's items (pageFirst) or after them. rolesStay: such a page item always gives way to the role, which is
 * then the only one (Window's Minimize and Zoom: the page's act on whichever window is in front, a Desk window inside included; the roles act on the app's window).
 */
function merge(own, page, { pageFirst = false, inTextField = false, rolesStay = false } = {}) {
  const slots = own.map(item => ({ item, after: [] }));
  const rest = [];
  for (const group of groups(page)) {
    let last = null;
    const left = [];
    for (const item of group) {
      const slot = slots.find(s => s.item.role && !s.taken && sameAsRole(item, s.item.role));
      if (!slot) {
        left.push(item);
        continue;
      }
      slot.taken = true;
      if (!rolesStay && item.enabled !== false && !(inTextField && typingKey(item.accelerator))) slot.item = item;
      last = slot;
    }
    if (last) last.after.push(...left);
    else rest.push(left);
  }
  const merged = slots.flatMap(s => [s.item, ...s.after]);
  return pageFirst ? joined([...rest, merged]) : joined([merged, ...rest]);
}

/**
 * Each key once in the bar: a page item whose key an earlier item has (a role's included) keeps its place but loses the
 * key, which stays with the first. Roles are counted first, as Electron registers them whatever the page sends.
 */
function uniqueKeys(bar) {
  const taken = new Set(bar.flatMap(menu => menu.submenu).filter(item => item.role).map(itemKey).filter(Boolean));
  return bar.map(menu => ({
    ...menu,
    submenu: menu.submenu.map(item => {
      const key = item.role ? null : itemKey(item);
      if (!key) return item;
      if (!taken.has(key)) {
        taken.add(key);
        return item;
      }
      const { accelerator: _, registerAccelerator: __, ...keyless } = item;
      return keyless;
    }),
  }));
}

/**
 * The menu bar as an Electron template, with the page's menus (Desk's MenuHost) among the app's own; with none, as
 * while the page loads, the app's own are all there, About included. items(menuItems) makes a page menu's items a
 * template. The page's app menu (Desk's, its primary: About Liberation Mail, Settings… ⌘,) joins the one named for the
 * app, File leads Edit and View, and the rest stand between them and Window. The page's Edit and View are merged into the
 * app's own (merge), so the bar has one of each (#29). So is a Window menu of the page's, whose Minimize and Zoom give
 * way to the system's (#33): one Minimize, ⌘M, and one Zoom, for the app's window; the page's other Window items
 * (Arrange, its windows) follow, then Bring All to Front and the system's window list.
 * Only a Mac has it: off a Mac (any other platform) it is null, and the page draws Desk's menu bar, the only one, as
 * Drivine Studio does. View has no Reload: ⌘R and ⇧⌘R are the page's Reply and Reply all. inTextField: focus is in a
 * text field (preload.cjs), whose keys the bar then leaves to it (leaveFieldKeys).
 */
function menuTemplate({ platform = 'darwin', name, menus, items, showLog, inTextField = false }) {
  if (platform !== 'darwin') return null;
  const pageMenus = menus.filter(menu => !menu.status);
  const appMenu = pageMenus.find(menu => menu.primary || menu.app);
  const named = label => pageMenus.find(menu => menu !== appMenu && menu.label === label);
  const [fileMenu, editMenu, viewMenu, pageWindow] = ['File', 'Edit', 'View', 'Window'].map(named);
  const others = pageMenus.filter(menu => ![appMenu, fileMenu, editMenu, viewMenu, pageWindow].includes(menu));
  const roles = list => list.map(role => (role === '|' ? { type: 'separator' } : { role }));
  const bar = uniqueKeys([
    {
      label: name,
      submenu: [
        // About and Settings… are the page's, Desk's, first among the app's own items; before the page has said, the
        // system's About.
        ...(appMenu ? [...items(appMenu.items), { type: 'separator' }] : [{ role: 'about' }, { type: 'separator' }]),
        { label: 'Open log file', click: showLog },
        ...roles(['|', 'services', '|', 'hide', 'hideOthers', 'unhide', '|', 'quit']),
      ],
    },
    // File first after the app's menu, as a Mac app has it; then Edit and View, the app's roles with the page's items, and Window.
    ...(fileMenu ? [{ label: 'File', submenu: items(fileMenu.items) }] : []),
    {
      label: 'Edit',
      submenu: merge(roles(['undo', 'redo', '|', 'cut', 'copy', 'paste', 'pasteAndMatchStyle', 'delete', 'selectAll']), editMenu ? items(editMenu.items) : [], { inTextField }),
    },
    {
      label: 'View',
      submenu: merge(roles(['toggleDevTools', '|', 'resetZoom', 'zoomIn', 'zoomOut', '|', 'togglefullscreen']), viewMenu ? items(viewMenu.items) : [], { pageFirst: true, inTextField }),
    },
    ...others.map(menu => ({ label: plain(menu.label), submenu: items(menu.items) })),
    {
      label: 'Window',
      submenu: [
        ...merge(roles(['minimize', 'zoom']), pageWindow ? items(pageWindow.items) : [], { rolesStay: true }),
        ...roles(['|', 'front', '|', 'window']),
      ],
    },
  ]).map(menu => ({ ...menu, submenu: menu.submenu.map(item => (item.role === 'zoomOut' ? ZOOM_OUT : item)) }));
  return inTextField ? leaveFieldKeys(bar) : bar;
}

/*
 * Whether menus the page sent call for the Mac's menu bar to be built again: not when they are the ones drawn, since
 * building the bar again would close a menu open in it. drawn and next are { win, bar, inTextField }: the window, its
 * menus as JSON, and whether focus is in a text field. Focus moving between other things builds nothing.
 */
const rebuildsBar = (drawn, next) => next.win !== drawn.win || next.bar !== drawn.bar || Boolean(next.inTextField) !== Boolean(drawn.inTextField);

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

module.exports = { windowTitle, menuTemplate, offMacKey, runKey, rebuildsBar, showsSublabels, pageItems, opensChooser, accelerator, ROLES };
