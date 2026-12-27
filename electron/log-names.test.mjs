import { describe, expect, it } from 'vitest'
import { withoutAddresses } from './log-names.cjs'

describe('a line of the app’s log', () => {
  it('carries no mail address', () => {
    expect(withoutAddresses('Sign-in: Mail already has ada@example.com.')).toBe('Sign-in: Mail already has an address.')
    expect(withoutAddresses('at imap:jörg@bücher.example, /users/ada%40example.com/x')).toBe('at an address, /users/an address/x')
  })

  it('carries none of an unusual kind: quoted, in another script, encoded, at a domain with no dot, an underscore or an IP address', () => {
    for (const address of ['"ada b"@example.com', 'राम@उदाहरण.भारत', 'jo\u0308rg@bu\u0308cher.example', 'j%C3%B6rg%40b%C3%BCcher.example', 'ada@mail_1.example.com', 'ada@localhost', 'ada@exampl', 'ada@cafe.example', 'ada@192.168.1.5', 'ada@[IPv6:2001:db8::1]'])
      expect(withoutAddresses(`to <${address}>: no`)).toBe('to <an address>: no')
    expect(withoutAddresses('/api/files/x%3Aada%40example.com%3Am%3A12')).toBe('/api/files/an address%3Am%3A12')
  })

  it('takes no time over a long line', () => {
    const begun = performance.now()
    for (const line of [`${'a'.repeat(40_000)} @ ${'a.'.repeat(20_000)}`, 'a@'.repeat(20_000), '"'.repeat(40_000) + '@', '"\\a'.repeat(12_000) + '@', '1@' + 'a'.repeat(40_000), 'a@1.'.repeat(10_000)]) withoutAddresses(line)
    expect(performance.now() - begun).toBeLessThan(5000)
  })

  it('is otherwise as it was', () => {
    for (const line of ['Loading mail-app://ui/index.html', 'java.lang.Thread@1a2b3c', 'Thread@abcdef12[done]', 'a Thread@abcdef12.', 'java.base@25.0.1/java.lang', 'vite@7.1.2', 'node_modules/@electron/rebuild', '50%40', "Cannot find module '@electron/rebuild'", 'import "x" from "@vitejs/plugin-react"', '{"code":"x","@odata.type":"y"}'])
      expect(withoutAddresses(line)).toBe(line)
  })
})
