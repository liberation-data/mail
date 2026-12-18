// The preload, run without Electron: a stand-in ipcRenderer, window and document.
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { describe, expect, it } from 'vitest'

const source = readFileSync(new URL('./preload.cjs', import.meta.url), 'utf8')

function load() {
  class Element {
    constructor(textField) { this.textField = textField }
    closest() { return this.textField ? this : null }
  }
  const sent = []
  const listeners = {}
  const document = { activeElement: new Element(false) }
  const exposed = {}
  const electron = {
    contextBridge: { exposeInMainWorld: (name, api) => (exposed[name] = api) },
    ipcRenderer: { send: (channel, ...args) => sent.push([channel, ...args]), sendSync: () => null, on() {}, removeListener() {}, invoke() {} },
  }
  const window = { addEventListener: (type, fn) => (listeners[type] = fn) }
  runInNewContext(source, { require: () => electron, process: { platform: 'darwin' }, window, document, Element, setTimeout: fn => fn() })
  const focus = textField => {
    const from = document.activeElement
    document.activeElement = textField === null ? { body: true } : new Element(textField)
    if (from !== document.activeElement) listeners.focusout?.()
    if (textField !== null) listeners.focusin?.()
  }
  return { native: exposed.mailNative, menus: () => sent.filter(([c]) => c === 'mail:menus'), focus }
}

describe('preload: the menus and whether focus is in a text field', () => {
  it('sends the menus with where focus is, and again only when that changes', () => {
    const { native, menus, focus } = load()
    native.menus.publish([{ id: 'm' }])
    expect(menus()).toEqual([['mail:menus', [{ id: 'm' }], false]])
    focus(false) // another button: nothing to say
    expect(menus()).toHaveLength(1)
    focus(true) // into search, with menus Desk didn't change
    expect(menus().at(-1)).toEqual(['mail:menus', [{ id: 'm' }], true])
    focus(true)
    expect(menus()).toHaveLength(2)
  })

  it('says when focus drops out of a field to nothing, which has no focusin', () => {
    const { native, menus, focus } = load()
    focus(true)
    native.menus.publish([{ id: 'm' }])
    expect(menus().at(-1)[2]).toBe(true)
    focus(null)
    expect(menus().at(-1)).toEqual(['mail:menus', [{ id: 'm' }], false])
  })

  it('sends nothing before the page has published', () => {
    const { menus, focus } = load()
    focus(true)
    expect(menus()).toEqual([])
  })
})
