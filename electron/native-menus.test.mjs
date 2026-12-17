// Adapted from Drivine Studio's native-menus.test.mjs, as native-menus.cjs is from its native-menus.cjs.
import { describe, expect, it, vi } from 'vitest'
import { menuTemplate, offMacKey, pageItems, rebuildsBar, runKey, showsSublabels, windowTitle } from './native-menus.cjs'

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
      { type: 'item', id: 'message:0:Reply', label: 'Reply', enabled: true, accelerator: 'CmdOrCtrl+R' },
      { type: 'separator' },
      { type: 'item', id: 'mailbox:R&D', label: 'R&D', enabled: true },
    ], choose)
    expect(item).toMatchObject({ label: 'Reply', enabled: true, accelerator: 'CmdOrCtrl+R' })
    expect(separator).toEqual({ type: 'separator' })
    expect(amp.label).toBe('R&&D')
    item.click()
    expect(choose).toHaveBeenCalledWith('message:0:Reply')
  })

  it('keeps an item checked as the page says when clicked, as Electron flips a checkbox before its click', () => {
    const [item] = pageItems([{ type: 'item', id: 'v:Threads', label: 'Threads', enabled: true, checked: true }], () => {})
    const drawn = { checked: false }
    item.click(drawn)
    expect(drawn.checked).toBe(true)
  })
})

describe('menuTemplate', () => {
  const item = (id, label) => ({ type: 'item', id, label, enabled: true })
  const menus = [
    { label: 'Mail', app: true, items: [item('app:0', 'About Mail'), item('app:1', 'Settings…')] },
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
    expect(labels(bar[5])).toEqual(['Minimize', 'separator', 'minimize', 'zoom', 'separator', 'front', 'separator', 'window'])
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

describe('rebuildsBar', () => {
  it('builds the bar again only when the window or its menus change', () => {
    const win = {}
    const drawn = { win, bar: '[bar]' }
    expect(rebuildsBar(drawn, { win: {}, bar: '[bar]' })).toBe(true)
    expect(rebuildsBar(drawn, { win, bar: '[other]' })).toBe(true)
    expect(rebuildsBar(drawn, { win, bar: '[bar]' })).toBe(false)
  })
})

describe('offMacKey', () => {
  const key = (k, mods = {}) => ({ type: 'keyDown', key: k, control: false, shift: false, alt: false, meta: false, ...mods })

  it('answers the keys the native bar answered, with no menu bar off a Mac', () => {
    expect(offMacKey(key('q', { control: true }))).toBe('quit')
    expect(offMacKey(key('I', { control: true, shift: true }))).toBe('toggleDevTools')
    expect(offMacKey(key('0', { control: true }))).toBe('resetZoom')
    expect(offMacKey(key('=', { control: true }))).toBe('zoomIn')
    expect(offMacKey(key('+', { control: true, shift: true }))).toBe('zoomIn')
    expect(offMacKey(key('-', { control: true }))).toBe('zoomOut')
    expect(offMacKey(key('F11'))).toBe('togglefullscreen')
  })

  it('answers them by the key pressed on a layout that types no Latin letter there', () => {
    expect(offMacKey(key('й', { control: true, code: 'KeyQ' }))).toBe('quit')
    expect(offMacKey(key('Ш', { control: true, shift: true, code: 'KeyI' }))).toBe('toggleDevTools')
    expect(offMacKey(key('à', { control: true, code: 'Digit0' }))).toBe('resetZoom')
    expect(offMacKey(key('a', { control: true, code: 'KeyQ' }))).toBeNull()
  })

  it('leaves Mail its own keys: Reply and Reply all (Ctrl+R, Ctrl+Shift+R), Settings, Show Mail (Ctrl+Alt+0)', () => {
    for (const k of [key('r', { control: true }), key('R', { control: true, shift: true }), key('к', { control: true, code: 'KeyR' }),
      key(',', { control: true }), key('0', { control: true, alt: true }), key('m', { control: true }), key('q'),
      key('r', { meta: true }), key('F11', { control: true }), { ...key('q', { control: true }), type: 'keyUp' }]) {
      expect(offMacKey(k)).toBeNull()
    }
    expect(offMacKey(undefined)).toBeNull()
  })
})

describe('runKey', () => {
  it('does what the native bar’s role did for each key offMacKey names', () => {
    let zoom = 0
    let full = false
    const win = {
      webContents: { toggleDevTools: vi.fn(), getZoomLevel: () => zoom, setZoomLevel: vi.fn(level => { zoom = level }) },
      isFullScreen: () => full,
      setFullScreen: vi.fn(f => { full = f }),
    }
    const quit = vi.fn()
    for (const action of ['toggleDevTools', 'zoomIn', 'zoomIn', 'zoomOut', 'togglefullscreen']) runKey(win, action, quit)
    expect(win.webContents.toggleDevTools).toHaveBeenCalledTimes(1)
    expect(win.webContents.setZoomLevel.mock.calls).toEqual([[0.5], [1], [0.5]])
    expect(win.setFullScreen).toHaveBeenCalledWith(true)
    runKey(win, 'resetZoom', quit)
    expect(zoom).toBe(0)
    expect(quit).not.toHaveBeenCalled()
    runKey(win, 'quit', quit)
    expect(quit).toHaveBeenCalledTimes(1)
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
