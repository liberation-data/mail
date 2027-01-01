// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'

/* Who a rule is from, with real mail, against a made-up service (the rest is in smartMailboxes.dom.test.tsx). */

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

it('someone saved as "Me" at an address that isn’t yours, and one that is: that address, never the mail you sent', async () => {
  vi.resetModules()
  vi.stubEnv('VITE_MAIL_SOURCE', 'service')
  vi.stubGlobal('fetch', vi.fn(async () => Response.json({ people: [{ name: 'Me', email: 'old@example.net', saved: true }] })))
  const { setOwnAddresses } = await import('./data')
  const { RuleChips } = await import('./ruleChips')
  setOwnAddresses(['alex@example.com'])
  const onWords = vi.fn()
  const saved = [{ name: 'Me', also: [], addresses: ['old@example.net', 'alex@example.com'] }]
  render(<RuleChips words="photos" saved={saved} onWords={onWords} onChoosing={() => {}} />)
  fireEvent.click(screen.getByRole('button', { name: /^Add to what it finds/ }))
  fireEvent.click(await screen.findByRole('option', { name: 'From someone…' }))
  const input = await screen.findByRole('combobox', { name: 'From' })
  act(() => input.focus())
  fireEvent.change(input, { target: { value: 'me' } })
  fireEvent.click(await screen.findByRole('option', { name: /^Me/ }))
  await waitFor(() => expect(onWords).toHaveBeenCalledWith('photos from:old@example.net'))
})
