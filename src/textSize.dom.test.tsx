// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { createDesk, setTextScale, textScale } from '@liberation-data/desk'
import { DeskShell } from '@liberation-data/desk/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Thread } from './data'
import { passKeys, setMailTextScale, srcdoc } from './mailHtml'
import { Reader } from './reader'
import { heedGestures, keepPlace, settlePlace } from './readingPlace'

/* The text size, its keys and View's items (#522), over the made-up mail; and the page's zoom, the desktop app's only. */

// The frame's page, which this test document doesn't load: the one the message's text size is put on.
const page = Object.defineProperty(document.implementation.createHTMLDocument(), 'images', { value: [] })
vi.mock('./mailHtml', async real => ({
  ...(await real<typeof import('./mailHtml')>()),
  whenParsed: (frame: HTMLIFrameElement, then: () => void) => {
    Object.defineProperty(frame, 'contentDocument', { value: page, configurable: true })
    then()
    return () => {}
  },
}))

vi.mock('./readingPlace', () => ({ heedGestures: vi.fn(), keepPlace: vi.fn(), settlePlace: vi.fn() }))

const native = globalThis as { mailNative?: unknown }
afterEach(() => {
  cleanup()
  act(() => setTextScale(1))
  delete native.mailNative
})

const press = (key: string, more: object = {}) => act(() => void fireEvent.keyDown(document.body, { key, ctrlKey: true, ...more }))
const view = async () => {
  fireEvent.click(screen.getByRole('menuitem', { name: 'View' }))
  await screen.findByRole('menuitem', { name: /^Make text bigger/ })
  return (name: string) => screen.queryByRole('menuitem', { name: new RegExp(`^${name}`) })
}

describe('View’s text size', () => {
  const zoom = vi.fn()
  const start = async (app: boolean) => {
    if (app) native.mailNative = { platform: 'linux', zoom }
    vi.resetModules()
    const { App } = await import('./app')
    render(<App />)
  }
  beforeEach(() => zoom.mockClear())

  it('its keys go one step each, stop at the ends, and go back to the default', async () => {
    await start(true)
    press('=')
    expect(textScale()).toBe(1.1)
    press('+', { shiftKey: true })
    expect(textScale()).toBe(1.25)
    press('-')
    expect(textScale()).toBe(1.1)
    for (let i = 0; i < 5; i++) press('=')
    expect(textScale()).toBe(1.5)
    press('0')
    expect(textScale()).toBe(1)
    expect(zoom).not.toHaveBeenCalled()
  })

  it('goes by the character typed, not the key’s place: + is where a US keyboard has - on a Swedish one', async () => {
    await start(true)
    const plus = () => (press('+', { code: 'Minus' }), textScale())
    expect([plus(), plus(), plus(), plus()]).toEqual([1.1, 1.25, 1.5, 1.5])
    press('-', { code: 'Slash' })
    expect(textScale()).toBe(1.25)
  })

  it('an item chosen from a menu left open goes on from the size as it is now', async () => {
    await start(true)
    const item = await view()
    const bigger = item('Make text bigger')!
    press('=')
    fireEvent.click(bigger)
    expect(textScale()).toBe(1.25)
  })

  it('its items do the same, off where there is no further to go', async () => {
    await start(true)
    const item = await view()
    expect(item('Default text size')!.getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(item('Make text bigger')!)
    expect(textScale()).toBe(1.1)
    act(() => setTextScale(1.5))
    expect((await view())('Make text bigger')!.getAttribute('aria-disabled')).toBe('true')
  })

  it('the page’s zoom is the desktop app’s, by its items; a browser tab has its own', async () => {
    await start(true)
    for (const [name, what] of [['Zoom in', 'in'], ['Zoom out', 'out'], ['Actual size', 'actual']] as const) {
      fireEvent.click((await view())(name)!)
      expect(zoom).toHaveBeenLastCalledWith(what)
    }
    cleanup()
    delete native.mailNative
    await start(false)
    expect((await view())('Zoom in')).toBeNull()
  })
})

describe('a message’s own text', () => {
  const thread: Thread = {
    id: 't', subject: 'Plans', mailbox: 'inbox', unread: false, flagged: false,
    messages: [{ id: 'm', from: 'ada', to: ['me'], at: '2026-12-01T00:00:00Z', body: 'Hi', html: '<p>Hi</p>', attachments: [] }],
  }
  const scaleOf = (d: Document) => d.documentElement.style.getPropertyValue('--mail-text-scale')

  it('is the size chosen as it opens, and follows a new one in the same frame, so its pictures stay', () => {
    act(() => setTextScale(1.25))
    render(<DeskShell desk={createDesk()}><Reader thread={thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
    const frame = document.querySelector('iframe.mail-html')
    expect(scaleOf(page)).toBe('1.25')
    act(() => setTextScale(1.5))
    expect(scaleOf(page)).toBe('1.5')
    expect(document.querySelector('iframe.mail-html')).toBe(frame)
  })

  it('keeps the place in it (#525): before a new size or width, and once its frame has another height; not as it first comes', () => {
    // The pane scrolls, as nothing is laid out here.
    const styles = vi.spyOn(globalThis, 'getComputedStyle').mockImplementation(e => ({ overflowY: (e as HTMLElement).className === 'reader' ? 'auto' : 'visible' }) as CSSStyleDeclaration)
    const tall = vi.spyOn(HTMLElement.prototype, 'scrollHeight', 'get').mockReturnValue(0)
    for (const f of [heedGestures, keepPlace, settlePlace]) vi.mocked(f).mockClear()
    render(<DeskShell desk={createDesk()}><Reader thread={thread} onReply={() => {}} actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
    const pane = document.querySelector('.reader')
    expect(heedGestures).toHaveBeenCalledOnce()
    const [at, paneOf] = vi.mocked(heedGestures).mock.lastCall!
    expect(at).toBe(page)
    // The pane scrolls once the frame has its height: found then.
    expect(paneOf()).toBeNull()
    tall.mockReturnValue(500)
    expect(paneOf()).toBe(pane)
    expect(settlePlace).not.toHaveBeenCalled()
    fireEvent.load(document.querySelector('iframe.mail-html')!)
    expect(settlePlace).not.toHaveBeenCalled()
    vi.mocked(settlePlace).mockImplementationOnce(() => expect(scaleOf(page)).toBe('1'))
    act(() => setTextScale(1.5))
    expect(settlePlace).toHaveBeenCalledExactlyOnceWith(pane)
    fireEvent(window, new Event('resize'))
    expect(settlePlace).toHaveBeenCalledTimes(2)
    vi.mocked(keepPlace).mockClear()
    tall.mockReturnValue(900)
    fireEvent.load(document.querySelector('iframe.mail-html')!)
    expect(keepPlace).toHaveBeenCalledExactlyOnceWith(pane)
    styles.mockRestore()
    tall.mockRestore()
  })

  it('is what the page’s styles size its text by, and nothing it sizes itself', () => {
    const doc = srcdoc('<p style="font-size:12px">Hi</p>', { origin: 'http://localhost', images: false })
    expect(doc).toContain('body { font: calc(14px * var(--mail-text-scale, 1))/1.5')
    expect(doc).toContain('<p style="font-size:12px">')
    const d = document.implementation.createHTMLDocument()
    setMailTextScale(d, 1.1)
    expect(scaleOf(d)).toBe('1.1')
  })

  it('leaves the text size’s keys to Mail while it has the keyboard', () => {
    render(<DeskShell desk={createDesk()}><p>Mail</p></DeskShell>)
    const d = document.implementation.createHTMLDocument()
    passKeys(d, screen.getByText('Mail'))
    act(() => void d.dispatchEvent(new KeyboardEvent('keydown', { key: '=', ctrlKey: true, bubbles: true, cancelable: true })))
    expect(textScale()).toBe(1.1)
  })
})
