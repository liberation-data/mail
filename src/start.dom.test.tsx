// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { SplashPage, type StartFailure } from './start'

/* #56: Try again after a failed start. The app says each state in the page as it is (main.cjs splashSay). */

const say = (failure: StartFailure | null) =>
  act(() => expect((globalThis as { mailSplashSay?: (failure: StartFailure | null) => true }).mailSplashSay!(failure)).toBe(true))

describe('the splash, told of a failed start and tried again', () => {
  afterEach(cleanup)

  it('says the failure with Try again focused, goes back to starting, then says a second failure’s own reason', () => {
    const tryAgain = vi.fn()
    render(<SplashPage native={{ tryAgain, showLog: () => {} }} />)
    const art = document.querySelector('.splash-art')
    expect(screen.getByText('Starting Mail')).toBeTruthy()

    say({ error: 'no Java', log: '/tmp/mail.log' })
    expect(screen.getByRole('alert').textContent).toContain('no Java')
    expect(screen.queryByText('Starting Mail')).toBeNull()
    expect(document.activeElement?.textContent).toBe('Try again')
    fireEvent.click(document.activeElement!)
    expect(tryAgain).toHaveBeenCalledTimes(1)

    say(null)
    expect(screen.queryByRole('alert')).toBeNull()
    expect(screen.getByText('Starting Mail')).toBeTruthy()

    say({ error: 'database held', log: '/tmp/mail.log' })
    expect(screen.getByRole('alert').textContent).toContain('database held')
    expect(screen.getByRole('alert').textContent).not.toContain('no Java')
    expect(document.activeElement?.textContent).toBe('Try again')
    // The same page throughout: its art is never drawn again.
    expect(document.querySelector('.splash-art')).toBe(art)
  })
})
