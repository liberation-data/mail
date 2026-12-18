import { describe, expect, it } from 'vitest'
import { asciiDomain, brandsOf, fold, nameClaim, needsHistory, registrable, showsAddress } from './senderCheck'

// Domains mail has come from before: the brands a name can claim.
const brands = brandsOf(['harbourbank.example', 'mail.gitforge.example', 'northwind.example', 'example.com', 'bücher.example', 'ab.example'])

describe('rule (a): an address in the name', () => {
  it('shows when the name holds a different address', () => {
    expect(nameClaim('support@harbourbank.example', 'x9@mailer.test', brands)).toEqual({ kind: 'address', named: 'support@harbourbank.example' })
    expect(nameClaim('Harbour Bank (alerts@harbourbank.example)', 'alerts@harbourbank.example.evil.test', brands)?.kind).toBe('address')
  })

  it('stays away when the name is the sending address, case aside', () => {
    expect(nameClaim('Ada@Example.ORG', 'ada@example.org', brands)).toBeNull()
    expect(nameClaim('ada@example.org.', 'ada@example.org', brands)).toBeNull()
  })

  it('catches a look-alike address: a Cyrillic letter in the name, or a fullwidth one', () => {
    expect(nameClaim('аlerts@harbourbank.example', 'alerts@harbourbank.example', brands)?.kind).toBe('address')
    // Fullwidth letters are the same address once normalised (NFKC).
    expect(nameClaim('ａｌｅｒｔｓ@harbourbank.example', 'alerts@harbourbank.example', brands)).toBeNull()
  })

  it('shows whether the sender is new or not', () => {
    const claim = nameClaim('support@harbourbank.example', 'x9@mailer.test', brands)
    expect(showsAddress(claim, false)).toBe(true)
    expect(showsAddress(claim, undefined)).toBe(true)
    expect(needsHistory(claim)).toBe(false)
  })
})

describe('rule (b): a domain or brand in the name, for a first-time sender', () => {
  it('a domain named that is not the sender’s', () => {
    const claim = nameClaim('HarbourBank.example Security', 'no-reply@hb-secure.test', brands)
    expect(claim).toEqual({ kind: 'domain', named: 'harbourbank.example' })
    expect(needsHistory(claim)).toBe(true)
    expect(showsAddress(claim, true)).toBe(true)
    expect(showsAddress(claim, false)).toBe(false)
    expect(showsAddress(claim, undefined)).toBe(false)
    expect(nameClaim('Sign in at https://www.paypal.com/login', 'x@pay-pal-verify.test', brands)?.kind).toBe('domain')
  })

  it('a domain named that is the sender’s own, from any of its hosts, is fine', () => {
    expect(nameClaim('harbourbank.example', 'alerts@mail.harbourbank.example', brands)).toBeNull()
    expect(nameClaim('Shop at bank.com.au', 'orders@shop.bank.com.au', brands)).toBeNull()
  })

  it('a brand mail came from on another domain', () => {
    expect(nameClaim('Harbour Bank', 'security@harbourbank-alerts.example', brands)).toEqual({ kind: 'brand', named: 'harbourbank.example' })
    expect(nameClaim('Harbour Bank Security Team', 'x@verify-now.test', brands)?.kind).toBe('brand')
    expect(nameClaim('GitForge Notifications', 'noreply@gitforge-mail.test', brands)).toEqual({ kind: 'brand', named: 'gitforge.example' })
  })

  it('a brand spelt with look-alike letters or digits still names it', () => {
    expect(nameClaim('Hаrbour Bаnk', 'x@verify-now.test', brands)?.kind).toBe('brand') // Cyrillic а
    expect(nameClaim('GitF0rge', 'x@verify-now.test', brands)?.kind).toBe('brand')
    expect(nameClaim('ＨＡＲＢＯＵＲ ＢＡＮＫ', 'x@verify-now.test', brands)?.kind).toBe('brand') // fullwidth
  })

  it('a look-alike of the brand’s own domain is no excuse', () => {
    // hаrbourbank.example with a Cyrillic а: another domain that only looks the same.
    expect(nameClaim('Harbour Bank', 'alerts@hаrbourbank.example', brands)?.kind).toBe('brand')
    expect(nameClaim('Harbour Bank', 'alerts@xn--hrbourbank-7fi.example', brands)?.kind).toBe('brand')
  })

  it('the brand’s own domain, or another domain bearing its name, is fine', () => {
    expect(nameClaim('Harbour Bank', 'alerts@harbourbank.example', brands)).toBeNull()
    expect(nameClaim('Harbour Bank', 'alerts@au.harbourbank.example', brands)).toBeNull()
    expect(nameClaim('Harbour Bank', 'alerts@harbourbank.com.au', brands)).toBeNull()
    expect(nameClaim('Harbour-Bank', 'alerts@harbour-bank.test', brands)).toBeNull()
  })

  it('an internationalised brand on its own second domain is fine', () => {
    expect(nameClaim('Bücher', 'shop@bücher.test', brands)).toBeNull()
    expect(nameClaim('Bücher', 'shop@xn--bcher-kva.example', brands)).toBeNull()
  })
})

describe('plain names never trigger', () => {
  const plain = [
    ['Tess Calder', 'tess@harbourside.example'],
    ['Lena Vos', 'lena.vos@example.net'],
    ['Noah Okafor', 'noah.okafor@gmail.test'],
    ['Mr. Smith', 'smith@example.org'],
    ['J.R.R. Tolkien', 'jrrt@example.org'],
    ['Dr.Who', 'who@example.org'],
    ['St.Kilda Football Club', 'club@saints.test'],
    ['Ab', 'ab@other.test'],
    ['Sam@Home', 'sam@example.org'],
    ['Zoë Ångström', 'zoe@example.org'],
    ['山田 太郎', 'taro@example.jp'],
    ['Северин', 'sev@example.ru'],
    ['Northwind Labs Engineering', 'eng@northwind-labs.test'],
    ['', 'x@example.org'],
  ] as const
  for (const [name, address] of plain) {
    it(`“${name}” <${address}>`, () => expect(nameClaim(name, address, brands)).toBeNull())
  }

  it('nothing to check: no name, or no address', () => {
    expect(nameClaim(undefined, 'a@example.org', brands)).toBeNull()
    expect(nameClaim('support@harbourbank.example', '', brands)).toBeNull()
  })

  it('words alone (Support, Team) name no brand', () => {
    expect(nameClaim('Support Team', 'help@desk.test', brands)).toBeNull()
  })
})

describe('the helpers', () => {
  it('folds look-alikes, accents and widths', () => {
    expect(fold('Hаrbour Bаnk')).toBe('harbour bank')
    expect(fold('Zoë')).toBe('zoe')
    expect(fold('ＧｉｔＦｏｒｇｅ')).toBe('gitforge')
  })

  it('puts a domain in ASCII', () => {
    expect(asciiDomain('Bücher.Example')).toBe('xn--bcher-kva.example')
    expect(asciiDomain('not a domain')).toBeNull()
    expect(asciiDomain('localhost')).toBeNull()
  })

  it('finds the registered domain', () => {
    expect(registrable('mail.harbourbank.example')).toBe('harbourbank.example')
    expect(registrable('alerts.bank.com.au')).toBe('bank.com.au')
    expect(registrable('harbourbank.example')).toBe('harbourbank.example')
  })

  it('leaves out names too short to mean anything', () => {
    expect(brands.has('ab')).toBe(false)
    expect(brands.get('harbourbank')).toEqual(new Set(['harbourbank.example']))
  })
})
