import { describe, expect, it } from 'vitest'
import { withoutAddresses } from './log-names.cjs'

describe('a line of the app’s log', () => {
  it('carries no mail address', () => {
    expect(withoutAddresses('Sign-in: Mail already has ada@example.com.')).toBe('Sign-in: Mail already has an address.')
    expect(withoutAddresses('at imap:jörg@bücher.example, /users/ada%40example.com/x')).toBe('at an address, /users/an address/x')
  })

  it('is otherwise as it was', () => {
    for (const line of ['Loading mail-app://ui/index.html', 'java.lang.Thread@1a2b3c', 'vite@7.1.2', 'node_modules/@electron/rebuild', '50%40'])
      expect(withoutAddresses(line)).toBe(line)
  })
})
