// @vitest-environment happy-dom
import { act, cleanup, render } from '@testing-library/react'
import { readFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* #845: package.json's version is a release's only in a packaged Mail; run from source, Mail says its commit. */

const { version: PACKAGE } = JSON.parse(readFileSync('package.json', 'utf8')) as { version: string }

describe('which Mail this is', () => {
  beforeEach(() => vi.resetModules())
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
  })

  /** About's words, in a Mail whose desktop app says [native] (undefined: a browser tab). */
  async function about(native?: { packaged?: boolean }) {
    if (native) vi.stubGlobal('mailNative', native)
    const { App, desk } = await import('./app')
    render(<App />)
    act(() => void desk.open('about'))
    return document.querySelector('.desk-about')!.textContent!
  }

  it('About says the version when packaged, and nothing of a development build', async () => {
    const words = await about({ packaged: true })
    expect(words).toContain(`Version ${PACKAGE}`)
    expect(words).not.toContain('Development build')
  })

  it.each([['the desktop app from source', { packaged: false }], ['a browser tab', undefined]])('About says a development build, and no version, in %s', async (_where, native) => {
    const words = await about(native)
    // The commit as vite.config.ts has it here; none where the tests run without git.
    expect(words).toMatch(/Development build( [0-9a-f]{7,40} \(\d{4}-\d\d-\d\d\))?Mail that stays/)
    expect(words).not.toContain('Version')
    expect(words).not.toContain(PACKAGE)
  })

  it('names the commit and its day when known, as it is when built without git', async () => {
    const { developmentBuild } = await import('./version')
    expect(developmentBuild({ hash: 'abc1234', date: '2027-01-01' })).toBe('Development build abc1234 (2027-01-01)')
    expect(developmentBuild(null)).toBe('Development build')
  })

  it('the splash says the same, without the commit, which it has no room for', async () => {
    const { SplashPage } = await import('./start')
    const words = () => document.querySelector('.splash-version')!.textContent
    render(<SplashPage native={{}} />)
    expect(words()).toBe('Development build')
    cleanup()
    vi.resetModules()
    vi.stubGlobal('mailNative', { packaged: true })
    const { SplashPage: Packaged } = await import('./start')
    render(<Packaged native={{}} />)
    expect(words()).toBe(`Version ${PACKAGE}`)
  })
})
