// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, expect, it, vi } from 'vitest'
import { QuietBar } from './reader'

// Real mail: no model sorts it, Gmail's own categories do (#427).
vi.mock('./models', async original => ({ ...(await original<typeof import('./models')>()), modelDoes: () => false }))
afterEach(cleanup)

it.each([
  ['newsletter', 'In Quiet: Gmail files this as a newsletter.'],
  ['notification', 'In Quiet: Gmail files this as a notification.'],
] as const)('with real mail, a %s says Gmail filed it, beside Move to Inbox', (quiet, words) => {
  const onInbox = vi.fn()
  render(<QuietBar quiet={quiet} onInbox={onInbox} />)
  expect(screen.getByRole('group', { name: 'Quiet' }).querySelector('p')!.textContent).toBe(words)
  fireEvent.click(screen.getByRole('button', { name: 'Move to Inbox' }))
  expect(onInbox).toHaveBeenCalledOnce()
})
