// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { UpdateNotice, UpdatesSettings } from './updatesView'
import type { Update, UpdatesState } from './updates'

/* New versions in the page (#20): the notice under the mailboxes, and Settings › Updates. */

const native = globalThis as { mailNative?: unknown }
const command: Update = { version: '0.2.0', how: 'command', command: 'sudo dnf upgrade --refresh liberation-mail', download: 'https://github.com/d', page: 'https://github.com/p', stage: null, percent: null }
const restart: Update = { ...command, how: 'restart', command: null, stage: 'ready' }
const calls = { check: vi.fn(), setAutomatic: vi.fn(), putAway: vi.fn(), restart: vi.fn() }

function app(platform: string, state: Partial<UpdatesState>) {
  let now: UpdatesState = { version: '0.1.1', automatic: true, checking: false, checkedAt: null, error: null, update: null, notUpdated: null, announce: false, ...state }
  const listeners = new Set<(s: UpdatesState) => void>()
  // As from the app: each state() is a new object (contextBridge).
  native.mailNative = { platform, updates: { state: () => structuredClone(now), onState: (l: (s: UpdatesState) => void) => (listeners.add(l), () => void listeners.delete(l)), ...calls } }
  return (next: Partial<UpdatesState>) => act(() => ((now = { ...now, ...next }), listeners.forEach(l => l(structuredClone(now)))))
}
const button = (name: string) => screen.getByRole('button', { name })

beforeEach(() => Object.values(calls).forEach(c => c.mockClear()))
afterEach(() => {
  cleanup()
  delete native.mailNative
})

describe('the notice of a new version', () => {
  it('says so once there is one, with the command and Copy, until it is put away', () => {
    const tell = app('linux', {})
    const { container } = render(<UpdateNotice />)
    expect(container.textContent).toBe('')
    tell({ update: command, announce: true })
    expect(screen.getByRole('status').textContent).toBe('Version 0.2.0 is available')
    // Not a dialog until it is asked for.
    expect(screen.queryByRole('dialog')).toBeNull()
    fireEvent.click(button('Update…'))
    const how = screen.getByRole('dialog')
    expect(how.textContent).toContain('sudo dnf upgrade --refresh liberation-mail')
    expect([...how.querySelectorAll('button')].some(b => /copy/i.test(b.getAttribute('aria-label') ?? b.textContent ?? ''))).toBe(true)
    fireEvent.click(button('Put away'))
    expect(calls.putAway).toHaveBeenCalledOnce()
    tell({ announce: false })
    expect(container.textContent).toBe('')
  })

  it('links to the download for an AppImage, with no command', () => {
    app('linux', { update: { ...command, how: 'download', command: null }, announce: true })
    render(<UpdateNotice />)
    fireEvent.click(button('Update…'))
    expect(screen.getByRole('link', { name: 'Download 0.2.0' }).getAttribute('href')).toBe('https://github.com/d')
    expect(screen.getByRole('dialog').textContent).not.toContain('terminal')
  })

  it('offers a restart on a Mac and Windows, once', () => {
    const tell = app('darwin', { update: restart, announce: true })
    render(<UpdateNotice />)
    fireEvent.click(button('Restart to update'))
    expect(calls.restart).toHaveBeenCalledOnce()
    tell({ update: { ...restart, stage: 'restarting' } })
    expect((button('Restarting…') as HTMLButtonElement).disabled).toBe(true)
    tell({ update: { ...restart, stage: 'stuck' } })
    expect(screen.getByRole('link', { name: 'Download it instead' })).toBeTruthy()
  })

  it('says once that a restart didn’t update Mail, with the release page, and puts it away (#715)', () => {
    const open = vi.spyOn(window, 'open').mockReturnValue(null)
    const page = 'https://github.com/liberation-data/mail/releases/tag/v0.2.0'
    // The same version found again is linked to, not restarted into.
    const tell = app('darwin', { notUpdated: { version: '0.2.0', page }, update: { ...restart, how: 'download' }, announce: true })
    const { container } = render(<UpdateNotice />)
    expect(screen.getByRole('status').textContent).toBe('Mail couldn’t update to 0.2.0. Download it from the release page.')
    expect(screen.queryByRole('button', { name: 'Restart to update' })).toBeNull()
    fireEvent.click(button('Download'))
    expect(open).toHaveBeenCalledWith(page, '_blank', 'noopener,noreferrer')
    fireEvent.click(button('Put away'))
    expect(calls.putAway).toHaveBeenCalledOnce()
    tell({ notUpdated: null, announce: false })
    expect(container.textContent).toBe('')
    open.mockRestore()
  })

  it('is nowhere in a browser tab or an app from source', () => {
    const { container } = render(<><UpdateNotice /><UpdatesSettings /></>)
    expect(container.textContent).toBe('')
  })
})

describe('Settings › Updates', () => {
  it('checks when asked, and says what it found', () => {
    const tell = app('linux', {})
    render(<UpdatesSettings />)
    fireEvent.click(button('Check now'))
    expect(calls.check).toHaveBeenCalledOnce()
    tell({ error: 'unreachable' })
    expect(screen.getByRole('alert').textContent).toContain('couldn’t reach GitHub')
    tell({ error: null, checkedAt: Date.now() })
    expect(screen.getByRole('status').textContent).toContain('Version 0.1.1 is the latest.')
    tell({ update: command })
    expect(screen.getAllByRole('status')[0]!.textContent).toBe('Version 0.2.0 is available. You have 0.1.1.')
  })

  it('still has a version found before when a later check fails', () => {
    app('darwin', { update: restart, error: 'unreachable' })
    render(<UpdatesSettings />)
    expect(screen.getByRole('alert').textContent).toContain('couldn’t reach GitHub')
    expect(button('Restart to update')).toBeTruthy()
  })

  it('says a restart didn’t update Mail, beside what it has found', () => {
    const page = 'https://github.com/liberation-data/mail/releases/tag/v0.2.0'
    const tell = app('darwin', { notUpdated: { version: '0.2.0', page } })
    render(<UpdatesSettings />)
    expect(screen.getByRole('alert').textContent).toBe('Mail couldn’t update to 0.2.0. Download it from the release page.')
    expect(screen.getByRole('link', { name: 'Download it from the release page.' }).getAttribute('href')).toBe(page)
    expect(screen.getByRole('status').textContent).toBe('This is version 0.1.1.')
    tell({ update: { ...restart, how: 'download' } })
    expect(screen.getByRole('alert').textContent).toContain('couldn’t update to 0.2.0')
    expect(screen.getAllByRole('status')[0]!.textContent).toBe('Version 0.2.0 is available. You have 0.1.1.')
  })

  it('turns the daily check off', () => {
    app('linux', {})
    render(<UpdatesSettings />)
    fireEvent.click(screen.getByRole('switch', { name: /Check for new versions every day/ }))
    expect(calls.setAutomatic).toHaveBeenCalledWith(false)
  })

  it('says how far a download is, and what became of one that failed', () => {
    const tell = app('win32', { update: { ...restart, stage: 'downloading', percent: 42 } })
    const { container } = render(<UpdatesSettings />)
    expect(container.textContent).toContain('Downloading version 0.2.0… 42%')
    tell({ update: { ...restart, stage: 'failed' } })
    expect(screen.getByRole('link', { name: 'Download it yourself' })).toBeTruthy()
  })
})
