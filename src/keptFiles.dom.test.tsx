// @vitest-environment happy-dom
import { act, cleanup, render, screen } from '@testing-library/react'
import { ToastProvider } from '@liberation-data/desk/react'
import { afterEach, expect, it, vi } from 'vitest'
import { KeptFiles } from './quickLook'

afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
})

it('files kept as an account is signed out of are said beside those said before, not in their place (#819)', async () => {
  let kept = ['a.odt']
  let tell = () => {}
  vi.stubGlobal('mailNative', { keptFiles: async () => kept.splice(0), onFilesKept: (listener: () => void) => ((tell = listener), () => {}) })
  render(<ToastProvider><KeptFiles /></ToastProvider>)
  await screen.findByText(/a\.odt/)
  kept = ['b.odt']
  act(() => tell())
  await screen.findByText(/b\.odt/)
  expect(screen.queryByText(/a\.odt/)).not.toBeNull()
})
