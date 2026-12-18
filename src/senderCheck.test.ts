import { describe, expect, it } from 'vitest'
import { CONFUSABLES, CONFUSABLES_VERSION } from './confusables'
import { asciiDomain, brandsOf, fold, nameClaim, needsHistory, registrable, shownName, showsAddress, skeleton } from './senderCheck'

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
    expect(fold('ＧｉｔＦｏｒｇｅ')).toBe('gltforge') // i as l, as a sans face shows I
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

describe('review: bypasses and false alarms', () => {
  it('a brand split by spaces, dots, dashes or zero-width characters', () => {
    for (const name of ['Harbour  Bank', 'H-a-r-b-o-u-r B-a-n-k', 'Harbour\u200BBank', 'Harbour\u2060Bank'])
      expect(nameClaim(name, 'x@verify-now.test', brands)?.kind).toBe('brand')
  })

  it('a brand spelt with Armenian or Cherokee look-alikes', () => {
    expect(nameClaim('Harb\u0585ur Bank', 'x@verify-now.test', brands)?.kind).toBe('brand') // Armenian օ
    expect(nameClaim('\u13BBarbour \u13F4ank', 'x@verify-now.test', brands)?.kind).toBe('brand') // Cherokee Ꮋ, Ᏼ
    expect(nameClaim('\u13BBarbour \u13F4ank'.toLowerCase(), 'x@verify-now.test', brands)?.kind).toBe('brand') // their small forms
  })

  it('an address in quotes or angle brackets in the name', () => {
    expect(nameClaim('"billing@harbourbank.example"', 'x@evil.test', brands)?.kind).toBe('address')
    expect(nameClaim('Billing <billing@harbourbank.example>', 'x@evil.test', brands)?.kind).toBe('address')
  })

  it('a domain named with an ideographic full stop', () => {
    expect(nameClaim('harbourbank\u3002example', 'x@evil.test', brands)?.kind).toBe('domain')
  })

  it('a brand domain hidden in front of the sender’s own', () => {
    expect(nameClaim('harbourbank.example.evil.test', 'x@evil.test', brands)).toEqual({ kind: 'domain', named: 'harbourbank.example' })
    expect(nameClaim('www.paypal.com.secure-login.io', 'x@secure-login.io', brands)).toEqual({ kind: 'domain', named: 'paypal.com' })
    // The sender's own hosts stay fine.
    expect(nameClaim('alerts.harbourbank.example', 'x@harbourbank.example', brands)).toBeNull()
    expect(nameClaim('shop.bank.com.au', 'x@bank.com.au', brands)).toBeNull()
  })

  it('a person’s degree after their name is no domain', () => {
    expect(nameClaim('Jane Smith M.Sc.', 'jane@gmail.example', brands)).toBeNull()
    expect(nameClaim('Sam Lee, B.Sc', 'sam@gmail.example', brands)).toBeNull()
  })

  it('a mailing list naming the poster by address ("via") is only for a first-time sender', () => {
    const claim = nameClaim("'ada@example.org' via Northwind Dev", 'northwind-dev@googlegroups.example', brands)
    expect(claim).not.toBeNull()
    expect(showsAddress(claim, false)).toBe(false)
    expect(showsAddress(claim, true)).toBe(true)
    expect(nameClaim("'Ada Lovelace' via Northwind Dev", 'northwind-dev@googlegroups.example', brands)).toBeNull()
  })

  it('a capital I for a small l, or an Arabic-Indic one for it', () => {
    expect(nameClaim('PayPaI', 'x@evil.test', brandsOf(['paypal.com']))).toEqual({ kind: 'brand', named: 'paypal.com' })
    expect(nameClaim('PayPa\u0661', 'x@evil.test', brandsOf(['paypal.com']))?.kind).toBe('brand')
    // The company's own second domain, its name in capitals, is still no claim; one spelt with an i for the l is.
    expect(nameClaim('AIRBNB', 'x@airbnb.net', brandsOf(['airbnb.com']))).toBeNull()
    expect(nameClaim('PayPal', 'x@paypai.net', brandsOf(['paypal.com']))?.kind).toBe('brand')
  })

  it('a capital that looks like I (Cyrillic І, Greek Ι) for a capital I: read as i as well as l', () => {
    const intel = brandsOf(['intel.example'])
    expect(nameClaim('Intel', 'x@evil.test', intel)?.kind).toBe('brand')
    expect(nameClaim('\u0406ntel', 'x@evil.test', intel)?.kind).toBe('brand') // Cyrillic І
    expect(nameClaim('\u0399ntel', 'x@evil.test', intel)?.kind).toBe('brand') // Greek Ι
  })

  it('a domain with an invisible character in it', () => {
    expect(nameClaim('harbourbank\u200B.example', 'x@evil.test', brands)?.kind).toBe('domain')
    expect(nameClaim('support@harbourbank.example\u200B', 'x@evil.test', brands)?.kind).toBe('address')
  })

  it('takes linear time on a long name', () => {
    for (const name of ['а'.repeat(20_000), 'a.'.repeat(10_000) + 'com', 'x'.repeat(20_000) + '@']) {
      const start = performance.now()
      nameClaim(name, 'x@evil.test', brands)
      expect(performance.now() - start).toBeLessThan(100)
    }
  })
})

describe('look-alikes by Unicode’s list (UTS #39 confusables)', () => {
  it('is generated from a known Unicode version', () => expect(CONFUSABLES_VERSION).toMatch(/^\d+\.\d+\.\d+$/))

  it('takes the skeleton: each character as the ASCII one it looks like', () => {
    expect(skeleton('p\u0430yp\u0430l')).toBe('paypal') // Cyrillic а
    expect(skeleton('G0')).toBe('GO')
    expect(skeleton('m')).toBe('rn')
  })

  it('catches look-alikes from scripts the hand-made table never had', () => {
    for (const name of [
      'Harb\uA4F3ur Bank', // Lisu ꓳ
      '\u2C8Farbour Bank', // Coptic ⲏ
      'Harb\u2D54ur Bank', // Tifinagh ⵔ
      'Harb\u0966ur Bank', // Devanagari ०
      'Harbour Ba\u057Ck', // Armenian ռ
      'Harbour \u13F4\u13AAnk', // Cherokee Ᏼ, Ꭺ
    ])
      expect(nameClaim(name, 'x@verify-now.test', brands)?.kind).toBe('brand')
  })

  it('reads rn as m, both ways, and a look-alike domain of the brand is no excuse', () => {
    const amazon = brandsOf(['amazon.example'])
    expect(nameClaim('Arnazon', 'x@evil.test', amazon)?.kind).toBe('brand')
    expect(nameClaim('Amazon', 'x@arnazon.example', amazon)?.kind).toBe('brand')
    expect(nameClaim('Amazon', 'x@amazon.co.uk', amazon)).toBeNull()
    expect(nameClaim('Amazon Team', 'x@amazon.co.uk', amazon)).toBeNull()
  })

  it('reads what looks like a 3 or a 5 as the letter an ASCII 3 or 5 stands for', () => {
    expect(nameClaim('GitForg3', 'x@evil.test', brands)?.kind).toBe('brand')
    expect(nameClaim('GitForg\u0417', 'x@evil.test', brands)?.kind).toBe('brand') // Cyrillic З, like a 3
    expect(nameClaim('GitForg\u01B7', 'x@evil.test', brands)?.kind).toBe('brand') // Latin Ʒ
    expect(nameClaim('Harbour Bank\u01BC', 'x@evil.test', brandsOf(['harbourbanks.example']))?.kind).toBe('brand') // Ƽ, like a 5
  })

  it('a domain named with a character that looks like a dot', () => {
    expect(nameClaim('harbourbank\uA4F8example', 'x@evil.test', brands)?.kind).toBe('domain') // Lisu ꓸ
  })
})

describe('a name as shown', () => {
  it('drops the controls that turn text around, so "paypal‮moc." shows as written', () => {
    expect(shownName('paypal\u202Emoc.')).toBe('paypalmoc.')
    expect(shownName('\u2067x\u2069 \u202Ay\u202C')).toBe('x y')
    expect(shownName('שלום עולם')).toBe('שלום עולם')
  })
})

describe('every one-letter look-alike of a brand (property)', () => {
  const BRANDS = [
    ['Harbour Bank', 'harbourbank.example'], ['GitForge', 'gitforge.example'], ['Northwind', 'northwind.example'],
    ['PayPal', 'paypal.com'], ['Intel', 'intel.example'], ['Amazon', 'amazon.example'], ['Airbnb', 'airbnb.com'],
    ['Microsoft', 'microsoft.com'], ['DocuSign', 'docusign.com'], ['Wells Fargo', 'wellsfargo.com'],
  ] as const
  // Swaps Unicode doesn't list but a reader doesn't notice: I, l, 1 and |; O and 0; rn for m, vv for w, cl for d.
  const SWAPS: Record<string, string[]> = { l: ['I', '1', '|'], L: ['1', '|'], I: ['l', '1', '|'], i: ['l', '1'], o: ['0'], O: ['0'], m: ['rn'], M: ['rn'], w: ['vv'], W: ['VV'], d: ['cl'], D: ['Cl'] }
  const lookalikes = (c: string) =>
    new Set([...(CONFUSABLES[c] ?? ''), ...(CONFUSABLES[c.toLowerCase()] ?? ''), ...(CONFUSABLES[c.toUpperCase()] ?? ''), ...(SWAPS[c] ?? [])])

  for (const [name, domain] of BRANDS) {
    it(`${name} (${domain})`, () => {
      const brands = brandsOf([domain])
      const missed: string[] = []
      for (const form of [name, name.toLowerCase(), name.toUpperCase()]) {
        const chars = [...form]
        chars.forEach((c, i) => {
          if (!/[A-Za-z]/.test(c)) return
          for (const s of lookalikes(c)) {
            const v = [...chars.slice(0, i), s, ...chars.slice(i + 1)].join('')
            if (nameClaim(v, 'x@evil.test', brands)?.kind !== 'brand') missed.push(v)
          }
        })
      }
      expect(missed).toEqual([])
      expect(nameClaim(name, `x@${domain}`, brands)).toBeNull()
    })
  }

  it('no alarm for people’s names in many languages', () => {
    const brands = brandsOf(BRANDS.map(([, d]) => d))
    const people = [
      'Tess Calder', "Liam O'Connell", 'Aoife Ní Bhriain', 'Siobhán Clarke', 'Claude Dubois', 'Clémence Lévy', 'Willem van der Wiel',
      'Vivienne Westwood', 'Ingrid Lindqvist', 'Inti Illimani', 'Ilse Wittig', 'Mikko Virtanen', 'Nguyễn Thị Minh', 'Lê Văn Linh',
      'Iñigo Aldecoa', 'Chidi Okonkwo', 'Oluwaseun Adeyemi', 'Priya Iyer', 'Lakshmi Iyengar', 'Kim Min-jun', 'Иван Петров',
      'Αλέξανδρος Παπαδόπουλος', 'Mohammed Al-Amin', 'محمد علي', 'Yuki Tanaka', 'Bilal Clifton', 'Delia Wills', 'Fatima Zahra El Idrissi',
      'Wiremu Ngata', 'Marie-Claire Wells', 'Paolo Fargo', 'Amaz Onye',
    ]
    expect(people.filter(p => nameClaim(p, 'p@example.org', brands))).toEqual([])
  })
})
