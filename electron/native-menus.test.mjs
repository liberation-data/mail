// Adapted from Drivine Studio's native-menus.test.mjs, as native-menus.cjs is from its native-menus.cjs.
import { readFileSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import { accelerator, menuTemplate, offMacKey, opensChooser, pageItems, rebuildsBar, ROLES, runKey, showsSublabels, windowTitle, zoomLevel } from './native-menus.cjs'

describe('showsSublabels', () => {
  it('is true on a Mac from macOS 14.4, where Electron draws a sublabel', () => {
    expect(['14.4', '14.4.1', '15.0', '26.1'].map(v => showsSublabels('darwin', v))).toEqual([true, true, true, true])
    expect(['13.6', '14.3.1', '14'].map(v => showsSublabels('darwin', v))).toEqual([false, false, false])
    expect(showsSublabels('linux', '15.0')).toBe(false)
  })
})

describe('pageItems', () => {
  it('puts a detail under the label as a sublabel where the Mac shows one, else after it', () => {
    const item = { type: 'item', id: 'm:0:Inbox', label: 'Inbox', enabled: false, checked: true, detail: '3 unread' }
    expect(pageItems([item], () => {})[0]).toMatchObject({ label: 'Inbox', sublabel: '3 unread', enabled: false, type: 'checkbox', checked: true })
    expect(pageItems([item], () => {}, { sublabels: false })[0].label).toBe('Inbox (3 unread)')
  })

  it('tells choose the id of the item clicked, keeps a separator, and doubles an &', () => {
    const choose = vi.fn()
    const [item, separator, amp] = pageItems([
      { type: 'item', id: 'message:0:Reply', label: 'Reply', enabled: true, shortcut: 'mod+r' },
      { type: 'separator' },
      { type: 'item', id: 'mailbox:R&D', label: 'R&D', enabled: true },
    ], choose)
    expect(item).toMatchObject({ label: 'Reply', enabled: true, accelerator: 'CmdOrCtrl+R' })
    expect(separator).toEqual({ type: 'separator' })
    expect(amp.label).toBe('R&&D')
    item.click()
    expect(choose).toHaveBeenCalledWith('message:0:Reply')
  })

  it('gives a shortcut the page answers itself (showOnly) no key, only its place beside the item', () => {
    const [item] = pageItems([{ type: 'item', id: 'a:0:Next', label: 'Next', enabled: true, shortcut: 'mod+alt+]', showOnly: true }], () => {})
    expect(item).toMatchObject({ accelerator: 'CmdOrCtrl+Alt+]', registerAccelerator: false })
  })

  it('keeps an item checked as the page says when clicked, as Electron flips a checkbox before its click', () => {
    const [item] = pageItems([{ type: 'item', id: 'v:Threads', label: 'Threads', enabled: true, checked: true }], () => {})
    const drawn = { checked: false }
    item.click(drawn)
    expect(drawn.checked).toBe(true)
  })
})

it('only File › Attach files… is taken for something done in the page, by the name the page gives it', () => {
  expect(opensChooser('file:4:Attach files…')).toBe(true)
  for (const id of ['file:0:New message', 'message:2:Archive', 'window:5:Attach files…', 'file:4:', undefined]) expect(opensChooser(id)).toBe(false)
  expect(readFileSync(new URL('../src/app.tsx', import.meta.url), 'utf8')).toMatch(/id: 'file',[^]*?menuCommand\('Attach files…', Commands\.attachFiles/)
})

describe('menuTemplate', () => {
  const item = (id, label) => ({ type: 'item', id, label, enabled: true })
  const menus = [
    { label: 'Mail', primary: true, items: [item('app:0', 'About Mail'), item('app:1', 'Settings…')] },
    { label: 'File', app: false, items: [item('file:0', 'New message')] },
    { label: 'Message', app: false, items: [item('message:0', 'Reply')] },
    { label: 'Window', app: false, items: [item('window:0', 'Minimize')] },
  ]
  const labels = menu => menu.submenu.map(i => i.label ?? i.role ?? i.type)
  const template = list => menuTemplate({ name: 'Mail', menus: list, items: l => l.map(i => ({ label: i.label, id: i.id })), showLog: () => {} })

  it('puts Desk’s About and Settings… first in the app menu, and the page’s menus among the app’s own', () => {
    const bar = template(menus)
    expect(bar.map(menu => menu.label)).toEqual(['Mail', 'File', 'Edit', 'View', 'Message', 'Window'])
    expect(labels(bar[0])).toEqual([
      'About Mail', 'Settings…', 'separator', 'Open log file', 'separator',
      'services', 'separator', 'hide', 'hideOthers', 'unhide', 'separator', 'quit',
    ])
    // The page's Minimize gives way to the system's (#33).
    expect(labels(bar[5])).toEqual(['minimize', 'zoom', 'separator', 'front', 'separator', 'window'])
  })

  it('has the app’s own menus, with the system’s About, before the page has sent any', () => {
    const bar = template([])
    expect(bar.map(menu => menu.label)).toEqual(['Mail', 'Edit', 'View', 'Window'])
    expect(labels(bar[0])[0]).toBe('about')
  })

  it('gives View no Reload, whose ⌘R and ⇧⌘R are Mail’s Reply and Reply all', () => {
    const roles = labels(template([]).find(menu => menu.label === 'View'))
    expect(roles).not.toContain('reload')
    expect(roles).not.toContain('forceReload')
  })
})

describe('accelerator', () => {
  it('reads Desk’s shortcuts as Electron’s accelerators', () => {
    expect(accelerator('mod+shift+v')).toBe('CmdOrCtrl+Shift+V')
    expect(accelerator('mod+alt+shift+v')).toBe('CmdOrCtrl+Alt+Shift+V')
    expect(accelerator('mod+comma')).toBe('CmdOrCtrl+,')
    expect(accelerator('mod+ctrl+a')).toBe('CmdOrCtrl+Ctrl+A')
    expect(accelerator('mod+alt+arrowright')).toBe('CmdOrCtrl+Alt+Right')
    expect(accelerator('mod+backspace')).toBe('CmdOrCtrl+Backspace')
    expect(accelerator("mod+alt+'")).toBe("CmdOrCtrl+Alt+'")
    expect(accelerator('mod++')).toBe('CmdOrCtrl+Plus')
    expect(accelerator('f11')).toBe('F11')
    expect(accelerator('mod+scrollwheel')).toBeUndefined()
  })

  it('gives none for a key outside ASCII, which Electron refuses', () => {
    expect(accelerator('mod+é')).toBeUndefined()
    expect(accelerator('mod+ß')).toBeUndefined()
  })
})

/*
 * Mail's page menus as Desk's HostedMenuBar publishes them on a Mac (src/app.tsx, About and Settings… placed by Desk):
 * with a message's body in focus (editing), Mail's Undo is off and the editor's pastes are on; elsewhere the other way.
 */
function mailMenus(editing) {
  let n = 0
  const it = (menu, label, shortcut, extra = {}) => ({ type: 'item', id: `${menu}:${n++}:${label}`, label, enabled: true, ...(shortcut ? { shortcut } : {}), ...extra })
  const sep = { type: 'separator' }
  return [
    { id: 'app', label: 'Liberation Mail', primary: true, items: [it('app', 'About Liberation Mail'), sep, it('app', 'Settings…', 'mod+comma')] },
    { id: 'file', label: 'File', items: [it('file', 'New message', 'mod+n'), sep, it('file', 'Close window', 'mod+w')] },
    { id: 'edit', label: 'Edit', items: [
      it('edit', editing ? 'Undo' : 'Undo Archive', 'mod+z', { enabled: !editing }), sep,
      it('edit', 'Paste and match style', 'mod+alt+shift+v', { enabled: editing }), it('edit', 'Paste as quotation', 'mod+shift+v', { enabled: editing }), sep,
      it('edit', 'Find in mail…', 'mod+alt+f'),
    ] },
    { id: 'view', label: 'View', items: [
      it('view', 'Show unread only', 'mod+shift+u', { checked: false }), it('view', 'Media', 'mod+alt+t'), sep,
      it('view', 'Show Bcc field', 'mod+alt+b', { checked: false, enabled: editing }), sep,
      it('view', 'Expand all messages', 'mod+alt+arrowright'), it('view', 'Collapse all messages', 'mod+alt+arrowleft'), sep,
      it('view', 'Make text bigger', 'mod+=', { showOnly: true }), it('view', 'Default text size', 'mod+0', { showOnly: true }), sep, it('view', 'Zoom out'),
    ] },
    { id: 'format', label: 'Format', items: [it('format', 'Bold', 'mod+b'), it('format', 'Italic', 'mod+i'), sep, it('format', 'Increase quote level', "mod+'")] },
    { id: 'message', label: 'Message', items: [it('message', 'Send', 'mod+shift+d', { enabled: editing }), sep, it('message', 'Reply', 'mod+r'), it('message', 'Reply all', 'mod+shift+r'), it('message', 'Archive', 'mod+ctrl+a'), it('message', 'Move to Trash', 'mod+backspace')] },
    { id: 'window', label: 'Window', items: [it('window', 'Minimize', 'mod+m'), it('window', 'Zoom'), it('window', 'Arrange', 'mod+alt+a'), sep, it('window', 'Liberation Mail', 'mod+alt+0')] },
  ]
}

describe('the menu bar on each platform (#29: one Edit, one View)', () => {
  const build = (platform, editing) => {
    const chosen = []
    const bar = menuTemplate({ platform, name: 'Liberation Mail', menus: mailMenus(editing), items: list => pageItems(list, id => chosen.push(id)), showLog: () => {} })
    return { bar, chosen }
  }
  // Each page item's id, by choosing every item the bar holds that isn't a role.
  const pageIds = ({ bar, chosen }) => {
    chosen.length = 0
    for (const item of bar.flatMap(menu => menu.submenu)) if (!item.role && item.click && item.label !== 'Open log file') item.click()
    return [...chosen]
  }
  const menu = (bar, label) => bar.find(m => m.label === label).submenu
  const names = items => items.map(i => i.role ?? i.label ?? '|')
  // On a Mac: Cmd, Option, Control, Shift and the key, in any order and spelling.
  const keyOf = i => {
    const acc = i.accelerator ?? (i.role ? ROLES[i.role]?.accelerator : undefined)
    if (!acc) return null
    const parts = acc.split('+')
    const key = parts.pop().toUpperCase()
    return [...new Set(parts.map(p => (/^(cmdorctrl|command|cmd)$/i.test(p) ? 'cmd' : /^(control|ctrl)$/i.test(p) ? 'ctrl' : p.toLowerCase())))].sort().concat(key).join('+')
  }

  for (const editing of [false, true]) {
    describe(`darwin, ${editing ? 'in a message’s body' : 'in the message list'}`, () => {
      const built = build('darwin', editing)
      const { bar } = built

      it('has one of each menu: the app’s, File, Edit, View, Format, Message, Window', () => {
        expect(bar.map(m => m.label)).toEqual(['Liberation Mail', 'File', 'Edit', 'View', 'Format', 'Message', 'Window'])
      })

      it('puts each of the page’s items in the bar once', () => {
        const ids = pageIds(built)
        expect(new Set(ids).size).toBe(ids.length)
        // All but the page's items that a role stands for while the page can't do them, and Window's Minimize and
        // Zoom, which always give way to the system's (#33).
        const standIn = [editing ? 'Undo' : 'Paste and match style', 'Minimize', 'Zoom']
        const all = mailMenus(editing).flatMap(m => m.items).filter(i => i.type === 'item' && !standIn.includes(i.label)).map(i => i.id)
        expect(ids.sort()).toEqual(all.sort())
      })

      it('has the system’s editing roles in Edit, with the page’s items where Apple Mail has them', () => {
        expect(names(menu(bar, 'Edit'))).toEqual(editing
          ? ['undo', 'redo', '|', 'cut', 'copy', 'paste', 'Paste and match style', 'Paste as quotation', 'delete', 'selectAll', '|', 'Find in mail…']
          : ['Undo Archive', 'redo', '|', 'cut', 'copy', 'paste', 'pasteAndMatchStyle', 'Paste as quotation', 'delete', 'selectAll', '|', 'Find in mail…'])
        const quotation = menu(bar, 'Edit').find(i => i.label === 'Paste as quotation')
        expect(quotation).toMatchObject({ accelerator: 'CmdOrCtrl+Shift+V', enabled: editing })
      })

      it('has the page’s View items first, then the app’s developer tools and full screen', () => {
        expect(names(menu(bar, 'View'))).toEqual([
          'Show unread only', 'Media', '|', 'Show Bcc field', '|', 'Expand all messages', 'Collapse all messages', '|',
          'Make text bigger', 'Default text size', '|', 'Zoom out', '|',
          'toggleDevTools', '|', 'togglefullscreen',
        ])
      })

      it('gives each key to one item in the whole bar', () => {
        const keys = bar.flatMap(m => m.submenu).map(keyOf).filter(Boolean)
        expect(keys.length).toBeGreaterThan(20)
        expect(keys.filter((k, i) => keys.indexOf(k) !== i)).toEqual([])
      })

      it('has one Minimize (⌘M) and one Zoom in Window, the system’s, then the page’s items, Bring All to Front and the window list (#33)', () => {
        const window = menu(bar, 'Window')
        expect(names(window)).toEqual(['minimize', 'zoom', 'Arrange', '|', 'Liberation Mail', '|', 'front', '|', 'window'])
        expect(window.filter(i => /^minimize$/i.test(i.role ?? i.label ?? ''))).toEqual([{ role: 'minimize' }])
        expect(window.filter(i => /^(zoom|maximize)$/i.test(i.role ?? i.label ?? ''))).toEqual([{ role: 'zoom' }])
        // ⌘M is the role's, the system's Minimize, and no page item's anywhere in the bar.
        expect(bar.flatMap(m => m.submenu).filter(i => keyOf(i) === 'cmd+M')).toEqual([{ role: 'minimize' }])
        expect(window.find(i => i.label === 'Arrange')).toMatchObject({ accelerator: 'CmdOrCtrl+Alt+A' })
      })
    })
  }

  for (const platform of ['linux', 'win32']) {
    it(`has no native bar on ${platform}: the page draws Desk’s, the only Edit and View`, () => {
      expect(build(platform, false).bar).toBeNull()
    })
  }
})

it('in first run, with only the page’s app menu and Window, keeps the system’s Edit and View, and ⌘W in Window (#564)', () => {
  const item = (label, shortcut) => ({ type: 'item', id: label, label, enabled: true, ...(shortcut ? { shortcut } : {}) })
  const menus = mailMenus(false).filter(m => ['app', 'window'].includes(m.id)).map(m => (m.id === 'window' ? { ...m, items: [item('Close window', 'mod+w'), ...m.items] } : m))
  for (const inTextField of [false, true]) {
    const bar = menuTemplate({ platform: 'darwin', name: 'Liberation Mail', menus, items: list => pageItems(list, () => {}), showLog: () => {}, inTextField })
    expect(bar.map(m => m.label)).toEqual(['Liberation Mail', 'Edit', 'View', 'Window'])
    const names = label => bar.find(m => m.label === label).submenu.map(i => i.role ?? i.label ?? '|')
    expect(names('Edit')).toEqual(['undo', 'redo', '|', 'cut', 'copy', 'paste', 'pasteAndMatchStyle', 'delete', 'selectAll'])
    expect(names('View')).toEqual(['toggleDevTools', '|', 'togglefullscreen'])
    expect(names('Window')).toEqual(['minimize', 'zoom', 'Close window', 'Arrange', '|', 'Liberation Mail', '|', 'front', '|', 'window'])
    expect(bar.at(-1).submenu.find(i => i.label === 'Close window')).toMatchObject({ accelerator: 'CmdOrCtrl+W' })
  }
})

/*
 * Focus in a text field (search, a compose field, a message's body). Electron gives the page a key first and the menu
 * only what the page leaves unhandled (render_widget_host_view_cocoa.mm performKeyEquivalent:, then
 * electron_api_web_contents_mac.mm PlatformHandleKeyboardEvent): a key the field doesn't take reaches the bar.
 */
describe('the menu bar while typing in a text field', () => {
  const bar = (menus, inTextField = true) => menuTemplate({ platform: 'darwin', name: 'Liberation Mail', menus, items: list => pageItems(list, () => {}), showLog: () => {}, inTextField })
  const all = b => b.flatMap(m => m.submenu.map(item => ({ menu: m.label, item })))
  const TEXT_KEYS = ['Cmd+A', 'Cmd+Z', 'Shift+Cmd+Z', 'Cmd+X', 'Cmd+C', 'Cmd+V', 'Cmd+Backspace', 'Alt+Backspace', 'Cmd+Left', 'Cmd+Right', 'Alt+Left', 'Alt+Right', 'Return', 'Delete', 'Backspace']
  const norm = acc => acc.split('+').map(p => p.toLowerCase().replace(/^(cmdorctrl|command)$/, 'cmd')).sort().join('+')

  for (const editing of [false, true]) {
    it(`leaves no item acting on messages a key, and no page item a key the field uses (${editing ? 'body' : 'search'})`, () => {
      const items = all(bar(mailMenus(editing)))
      for (const { menu, item } of items.filter(({ menu, item }) => menu === 'Message' && item.label && item.label !== 'Send')) {
        expect(item.accelerator, item.label).toBeUndefined()
        expect(item.enabled, item.label).toBe(true)
      }
      const pageKeys = items.filter(({ item }) => !item.role && item.accelerator).map(({ item }) => norm(item.accelerator))
      for (const key of TEXT_KEYS) expect(pageKeys, key).not.toContain(norm(key))
      // The field keeps the system's own: the roles still have theirs.
      expect(items.find(({ item }) => item.role === 'undo')).toBeDefined()
      expect(items.find(({ item }) => item.role === 'selectAll')).toBeDefined()
    })
  }

  it('keeps Send’s key (⇧⌘D) in a field, in To, Subject or the body: it acts on the message being written, not the selection (#234)', () => {
    for (const inField of [true, false]) {
      const message = bar(mailMenus(true), inField).find(m => m.label === 'Message').submenu
      expect(message[0]).toMatchObject({ label: 'Send', accelerator: 'CmdOrCtrl+Shift+D', enabled: true })
      expect(message[1]).toEqual({ type: 'separator' })
      // Reply's goes in a field still: it would answer the message selected behind the one being written.
      expect(message.find(i => i.label === 'Reply').accelerator).toBe(inField ? undefined : 'CmdOrCtrl+R')
    }
  })

  it('keeps View › Show Bcc field’s key (⌥⌘B) in a field: it acts on the message being written, which To and Bcc are (#254)', () => {
    for (const inField of [true, false]) {
      const view = bar(mailMenus(true), inField).find(m => m.label === 'View').submenu
      expect(view.find(i => i.label === 'Show Bcc field')).toMatchObject({ accelerator: 'CmdOrCtrl+Alt+B', type: 'checkbox', checked: false })
    }
  })

  it('keeps the keys of items that act on the field or the app (Bold, Paste as quotation, Settings…)', () => {
    const items = all(bar(mailMenus(true))).map(({ item }) => item)
    expect(items.find(i => i.label === 'Bold').accelerator).toBe('CmdOrCtrl+B')
    expect(items.find(i => i.label === 'Paste as quotation').accelerator).toBe('CmdOrCtrl+Shift+V')
    expect(items.find(i => i.label === 'Settings…').accelerator).toBe('CmdOrCtrl+,')
  })

  it('never lets a page item take an editing role’s key from the field, even one left enabled', () => {
    const menus = mailMenus(false) // Undo Archive enabled, as if the page forgot the field
    const edit = all(bar(menus)).filter(({ menu }) => menu === 'Edit').map(({ item }) => item.role ?? item.label)
    expect(edit[0]).toBe('undo')
  })

  it('lets the editor’s Paste and match style stand in for the role in a message’s body: no field uses its key', () => {
    const edit = all(bar(mailMenus(true))).filter(({ menu }) => menu === 'Edit').map(({ item }) => item.role ?? item.label ?? '|')
    expect(edit).toEqual(['undo', 'redo', '|', 'cut', 'copy', 'paste', 'Paste and match style', 'Paste as quotation', 'delete', 'selectAll', '|', 'Find in mail…'])
  })

  it('draws the Window menu the same in a field as outside it: one Minimize (⌘M) and one Zoom, the system’s (#33)', () => {
    for (const editing of [false, true]) {
      const window = b => b.find(m => m.label === 'Window').submenu
      // Each item as drawn (its click, a new function each build, left out).
      const drawn = b => JSON.stringify(window(b))
      expect(drawn(bar(mailMenus(editing)))).toBe(drawn(bar(mailMenus(editing), false)))
      expect(window(bar(mailMenus(editing))).map(i => i.role ?? i.label ?? '|')).toEqual(['minimize', 'zoom', 'Arrange', '|', 'Liberation Mail', '|', 'front', '|', 'window'])
    }
  })

  it('lets a page’s Maximize, Desk’s name for Zoom in another look, give way to the system’s Zoom too', () => {
    const menus = [{ id: 'window', label: 'Window', items: [
      { type: 'item', id: 'window:0', label: 'Minimize', enabled: true, shortcut: 'mod+m' },
      { type: 'item', id: 'window:1', label: 'Maximize', enabled: true },
      { type: 'item', id: 'window:2', label: 'Arrange', enabled: true, shortcut: 'mod+alt+a' },
    ] }]
    const window = bar(menus, false).find(m => m.label === 'Window').submenu.map(i => i.role ?? i.label ?? '|')
    expect(window).toEqual(['minimize', 'zoom', 'Arrange', '|', 'front', '|', 'window'])
  })

  it('gives the items their keys back outside a field', () => {
    const items = all(bar(mailMenus(false), false)).map(({ item }) => item)
    expect(items.find(i => i.label === 'Move to Trash').accelerator).toBe('CmdOrCtrl+Backspace')
    expect(items.find(i => i.label === 'Archive').accelerator).toBe('CmdOrCtrl+Ctrl+A')
  })
})

describe('rebuildsBar', () => {
  it('builds the bar again only when the window or its menus change', () => {
    const win = {}
    const drawn = { win, bar: '[bar]' }
    expect(rebuildsBar(drawn, { win: {}, bar: '[bar]' })).toBe(true)
    expect(rebuildsBar(drawn, { win, bar: '[other]' })).toBe(true)
    expect(rebuildsBar(drawn, { win, bar: '[bar]' })).toBe(false)
  })

  it('builds it again when focus moves into or out of a text field, and only then', () => {
    const win = {}
    const drawn = { win, bar: '[bar]', inTextField: false }
    expect(rebuildsBar(drawn, { win, bar: '[bar]', inTextField: true })).toBe(true)
    expect(rebuildsBar({ ...drawn, inTextField: true }, { win, bar: '[bar]', inTextField: false })).toBe(true)
    expect(rebuildsBar(drawn, { win, bar: '[bar]', inTextField: false })).toBe(false)
  })
})

describe('offMacKey', () => {
  const key = (k, mods = {}) => ({ type: 'keyDown', key: k, control: false, shift: false, alt: false, meta: false, ...mods })

  it('answers the keys the native bar answered, with no menu bar off a Mac', () => {
    expect(offMacKey(key('q', { control: true }))).toBe('quit')
    expect(offMacKey(key('I', { control: true, shift: true }))).toBe('toggleDevTools')
    expect(offMacKey(key('F11'))).toBe('togglefullscreen')
  })

  it('answers them by the key pressed on a layout that types no Latin letter there', () => {
    expect(offMacKey(key('й', { control: true, code: 'KeyQ' }))).toBe('quit')
    expect(offMacKey(key('Ш', { control: true, shift: true, code: 'KeyI' }))).toBe('toggleDevTools')
    expect(offMacKey(key('a', { control: true, code: 'KeyQ' }))).toBeNull()
  })

  it('leaves Desk the text size’s keys (Ctrl+=, Ctrl+-, Ctrl+0: #522), and Mail its own: Reply and Reply all (Ctrl+R, Ctrl+Shift+R), Settings, Show Mail (Ctrl+Alt+0)', () => {
    for (const k of [key('r', { control: true }), key('R', { control: true, shift: true }), key('к', { control: true, code: 'KeyR' }),
      key(',', { control: true }), key('0', { control: true, alt: true }), key('m', { control: true }), key('q'),
      key('0', { control: true }), key('=', { control: true }), key('+', { control: true, shift: true }), key('-', { control: true }),
      key('r', { meta: true }), key('F11', { control: true }), { ...key('q', { control: true }), type: 'keyUp' }]) {
      expect(offMacKey(k)).toBeNull()
    }
    expect(offMacKey(undefined)).toBeNull()
  })
})

describe('runKey', () => {
  it('does what the native bar’s role did for each key offMacKey names', () => {
    let full = false
    const win = {
      webContents: { toggleDevTools: vi.fn() },
      isFullScreen: () => full,
      setFullScreen: vi.fn(f => { full = f }),
    }
    const quit = vi.fn()
    for (const action of ['toggleDevTools', 'togglefullscreen']) runKey(win, action, quit)
    expect(win.webContents.toggleDevTools).toHaveBeenCalledTimes(1)
    expect(win.setFullScreen).toHaveBeenCalledWith(true)
    expect(quit).not.toHaveBeenCalled()
    runKey(win, 'quit', quit)
    expect(quit).toHaveBeenCalledTimes(1)
  })
})

describe('zoomLevel', () => {
  const eightOut = platform => Array.from({ length: 8 }).reduce(levels => [...levels, zoomLevel(levels.at(-1), 'out', platform)], [0]).slice(1)

  it('goes half a level a step, and back to none', () => {
    expect([zoomLevel(0, 'in'), zoomLevel(1, 'out', 'linux'), zoomLevel(2.5, 'actual'), zoomLevel(1, 'else')]).toEqual([0.5, 0.5, 0, 1])
    expect(eightOut('linux').at(-1)).toBe(-4)
  })

  it('stops zooming in while View, with the way back, is still in the smallest window with the largest text', () => {
    expect([zoomLevel(3.5, 'in'), zoomLevel(4, 'in')]).toEqual([4, 4])
    // View ends 344 px along the menu bar at 150% text; the window is at least 760 px wide.
    expect(760 / 1.2 ** 4).toBeGreaterThan(344)
  })

  it('stops on a Mac before the window’s controls cover the sidebar’s buttons (#449)', () => {
    expect(eightOut('darwin')).toEqual([-0.5, -1, -1.5, -2, -2.5, -3, -3, -3])
    // The buttons start 53 px down the page, the controls end 27 px down the window.
    expect(1.2 ** -3 * 53).toBeGreaterThan(27)
  })
})

describe('windowTitle', () => {
  it('is the thing shown, without the app’s name the browser tab adds', () => {
    expect(windowTitle('“invoices” — Mail', 'Mail')).toBe('“invoices”')
    expect(windowTitle('Mail — Mail', 'Mail')).toBe('Mail')
    expect(windowTitle('Tess Morgan — Mail', 'Mail')).toBe('Tess Morgan')
    expect(windowTitle('Mail', 'Mail')).toBe('Mail')
    expect(windowTitle('', 'Mail')).toBe('Mail')
    expect(windowTitle('A — Mailbox', 'Mail')).toBe('A — Mailbox')
    // The app's name as main.cjs sets it, two words.
    expect(windowTitle('“invoices” — Liberation Mail', 'Liberation Mail')).toBe('“invoices”')
    expect(windowTitle('Liberation Mail', 'Liberation Mail')).toBe('Liberation Mail')
  })
})
