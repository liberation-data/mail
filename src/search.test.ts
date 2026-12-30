import { describe, expect, it, vi } from 'vitest'
import { NOW, THREADS } from './data'
import type { Thread } from './data'
import { chips, foundLabel, hitSections, isQuestion, marks, nothingFound, search, sections, standOut, understand } from './search'

const ids = (q: string, threads: readonly Thread[] = THREADS) => search(threads, understand(q)).map(h => h.thread.id)

describe('understand', () => {
  it('reads a sender, a kind of file and a topic', () => {
    const f = understand('photos of nature from Lena')
    expect(f.from).toEqual({ label: 'Lena Vos', ids: ['lena'] })
    expect(f.has).toBe('photo')
    expect(f.topic).toEqual(['nature'])
  })

  it('keeps the word after a one-word sender as topic', () => {
    const f = understand('from marco about brakes')
    expect(f.from?.ids).toEqual(['marco'])
    expect(f.topic).toEqual(['brakes'])
  })

  it('reads a time after a one-word sender ("from Tess this week")', () => {
    const f = understand('from Tess this week')
    expect(f.from?.ids).toEqual(['tess'])
    expect(f.since?.label).toBe('Last 7 days')
    expect(f.topic).toEqual([])
  })

  it('reads the sender after an article ("from a friend", "from my brother")', () => {
    expect(understand('photos from a friend').from?.ids).toEqual(['lena'])
    expect(understand('from my brother').from?.ids).toEqual(['sam'])
    // The look-alike sender borrows the bank's name, so a search by the name finds it too, as real mail's would.
    expect(understand('from the bank').from?.ids).toEqual(['bank', 'lookalike'])
  })

  it('"from me" is the mail you sent, not names with "me" in them (#133)', () => {
    expect(understand('from me about brakes')).toEqual({ from: { label: 'Me', ids: ['me'] }, topic: ['brakes'] })
    expect(understand('From me, this week').since?.label).toBe('Last 7 days')
    // "my" goes with the word after it.
    expect(understand('from my brother').from?.ids).toEqual(['sam'])
    expect(understand('from melanie').from).toBeUndefined()
    const sent = search(THREADS, understand('from me'))
    expect(sent.length).toBeGreaterThan(0)
    expect(sent.every(h => h.thread.messages.some(m => m.from === 'me'))).toBe(true)
  })

  it('names a sender shared by several people by the word typed', () => {
    expect(understand('from northwind').from).toEqual({ label: 'Northwind', ids: ['noah', 'priya'] })
  })

  it('reads a sender by address, as Show mail from this sender writes it', () => {
    expect(understand('from:tess@harbourside.example')).toEqual({ from: { label: 'tess@harbourside.example', ids: ['tess'] }, topic: [] })
    expect(understand('invoices from Ada@Lindqvist.example.').from?.ids).toEqual(['ada'])
    expect(understand('invoices from ada@lindqvist.example').topic).toEqual(['invoices'])
    // Real mail's people are their addresses: one not met yet is that address.
    expect(understand('from:new.person@elsewhere.example').from).toEqual({ label: 'new.person@elsewhere.example', ids: ['new.person@elsewhere.example'] })
    expect(search(THREADS, understand('from:tess@harbourside.example')).map(h => h.thread.id)).toContain('t-banksia')
  })

  describe('with who is in the person’s address books (#499)', () => {
    const saved = [
      { name: 'Teresa Calder', also: ['Mum'], addresses: ['tess@harbourside.example', 'tess@home.example'] },
      { name: 'Zoë Ångström', also: ['Fjord Tools'], addresses: ['zoe@example.org'] },
      { name: 'Zoltan Berg', also: ['Fjord Tools'], addresses: ['zoltan@example.org'] },
    ]
    const from = (q: string) => understand(q, saved).from

    it('finds all of someone’s addresses, by their name in the mail or in the address book, or what else they are called', () => {
      for (const q of ['from tess', 'from teresa', 'from teresa calder', 'from mum', 'from my mum']) expect(from(q)).toEqual({ label: 'Teresa Calder', ids: ['tess', 'tess@home.example'] })
      expect(understand('from mum about rent', saved).topic).toEqual(['rent'])
      expect(search(THREADS, understand('from mum', saved)).map(h => h.thread.id)).toContain('t-banksia')
    })

    it('finds a name with or without its accents, by the start of a word of it', () => {
      for (const q of ['from zoë', 'from zoe', 'from ZOË Ångström', 'from angstrom', 'from zo\u0065\u0308']) expect(from(q)).toEqual({ label: 'Zoë Ångström', ids: ['zoe@example.org'] })
      expect(from('from strom')).toBeUndefined()
    })

    const only = (q: string, ...people: [name: string, ...also: string[]][]) => understand(q, people.map(([name, ...also], i) => ({ name, also, addresses: [`p${i}@example.org`] })))

    it('leaves a day, a week or a month to the date, whoever’s name starts so', () => {
      expect(only('invoices from march', ['Ann Marchetti'])).toMatchObject({ since: { label: 'March' }, topic: ['invoices'] })
      for (const [q, name] of [['from may', 'Maya Lin'], ['from last week', 'LastPass'], ['from this week', 'Thistle'], ['from today', 'Today Show'], ['from yesterday', 'Yesterday Ltd']] as const) expect(only(q, [name]).from).toBeUndefined()
      expect(only('from last week', ['LastPass']).since?.label).toBe('Last week')
      expect(only('from april', ['April Jones']).from?.label).toBe('April Jones')
    })

    it('finds a name as Compose does: each word starts a word of it, in any order, whatever stands between', () => {
      for (const [q, name] of [["from st. mary's", 'St. Mary’s Clinic'], ['from dr hopper', 'Dr. Hopper'], ['from anne marie', 'Anne-Marie Dubois'], ['from marie', 'Anne-Marie Dubois'], ['from ada lindgren', 'Lindgren, Ada'], ['from grace hopper', 'Grace B. Hopper'], ['from soren', 'Søren Berg'], ['from lukasz', 'Łukasz'], ["from o'brien", 'O’Brien'], ['from o’brien', "O'Brien"], ['from 김민준', '김민준']] as const)
        expect([q, only(q, ['Steve Ng', 'Annika'], ['Zelda'], [name])]).toEqual([q, { from: { label: name, ids: ['p2@example.org'] }, topic: [] }])
    })

    it('keeps one person’s mail apart from another’s who shares an address', () => {
      const family = [{ name: 'Mum', also: [], addresses: ['tess@harbourside.example', 'mum@work.example'] }, { name: 'Dad', also: [], addresses: ['tess@harbourside.example', 'dad@work.example'] }]
      expect(understand('from tess', family).from).toEqual({ label: 'Mum', ids: ['tess', 'mum@work.example'] })
      expect(understand('from dad', family).from).toEqual({ label: 'Dad', ids: ['tess', 'dad@work.example'] })
    })

    it('puts those not met in the mail last, as a search takes only so many', () => {
      expect(understand('from northwind', [{ name: 'Northwind Bakery', also: [], addresses: ['bread@example.org', 'kai@trailclub.example'] }]).from?.ids).toEqual(['kai', 'noah', 'priya', 'bread@example.org'])
    })

    it('takes a small word after a name for the rest of the search, not a surname', () => {
      for (const [q, other] of [['from zelda in may', 'Zelda Ingram'], ['from zelda with photos', 'Zelda Withers'], ['from zelda on holiday', 'Zelda Onslow'], ['from zelda new photos', 'Zelda Newton']] as const) expect([q, only(q, ['Zelda Kay'], [other]).from?.ids]).toEqual([q, ['p0@example.org', 'p1@example.org']])
      expect(only('from zelda in may', ['Zelda Kay']).since?.label).toBe('May')
      expect(only('from will', ['Will Berg'], ['Willow']).from?.label).toBe('Will Berg')
    })

    it('writes the words typed with capitals, accents or not', () => {
      expect(only('from müller', ['Ann Müller'], ['Bo Müller']).from?.label).toBe('Müller')
      expect(only("from o'neil", ['Ann O’Neil'], ['Bo O’Neil']).from?.label).toBe("O'Neil")
      expect(only("from mary's", ['St. Mary’s Clinic'], ['Mary’s Bakery']).from?.label).toBe("Mary's")
    })

    it('keeps a curly apostrophe in the words looked for, as the mail has it', () => {
      expect(understand('Ada’s invoice', saved).topic).toEqual(['ada’s', 'invoice'])
      expect(understand('haven’t read from mum', saved)).toMatchObject({ unread: true, from: { label: 'Teresa Calder' }, topic: [] })
    })

    it('says several by the word typed', () => {
      expect(from('from fjord tools')).toEqual({ label: 'Fjord Tools', ids: ['zoe@example.org', 'zoltan@example.org'] })
    })

    it('keeps to the one address when that is what is asked for', () => {
      expect(from('from:tess@harbourside.example')?.ids).toEqual(['tess'])
    })
  })

  it('is quick with a long text pasted, however many dates it names', () => {
    const text = 'june last year and last year in june '.repeat(2500)
    const began = performance.now()
    expect(understand(text).topic).toHaveLength(9998)
    expect(performance.now() - began).toBeLessThan(1000)
  })

  it('reads the first of two spans of years as one; the other’s words are read as any', () => {
    const twice = 'receipts from last year to this year, invoices last year and this year'
    expect(understand(twice)).toMatchObject({ since: { label: 'This year' }, topic: ['receipts', 'since', 'last', 'year', 'invoices', 'last', 'year'] })
  })

  it('puts back an unknown sender as topic words', () => {
    expect(understand('from zebra').from).toBeUndefined()
    expect(understand('from zebra').topic).toEqual(['zebra'])
  })

  it('reads unread, flagged, pdfs and attachments', () => {
    expect(understand('unread invoices')).toMatchObject({ unread: true, topic: ['invoices'] })
    expect(understand('flagged')).toMatchObject({ flagged: true, topic: [] })
    expect(understand('pdfs about tax').has).toBe('pdf')
    expect(understand('files').has).toBe('attachment')
  })

  describe('times, the reader’s own days', () => {
    // Wednesday 30 December 2026, in the afternoon wherever this runs.
    const at = (y: number, m: number, d: number) => new Date(y, m - 1, d)
    const read = async (q: string, now = new Date(2026, 11, 30, 15, 30), saved: Parameters<typeof understand>[1] = []) => {
      vi.stubEnv('VITE_MAIL_SOURCE', 'service')
      vi.useFakeTimers({ now })
      try {
        return understand(q, saved)
      } finally {
        vi.useRealTimers()
        vi.unstubAllEnvs()
      }
    }

    it.each([
      ['today', 'Today', at(2026, 12, 30), undefined],
      ['yesterday', 'Yesterday', at(2026, 12, 29), at(2026, 12, 30)],
      ['since yesterday', 'Since yesterday', at(2026, 12, 29), undefined],
      ['two days ago', '2 days ago', at(2026, 12, 28), at(2026, 12, 29)],
      ['10 days ago', '10 days ago', at(2026, 12, 20), at(2026, 12, 21)],
      ['1 day ago', 'Yesterday', at(2026, 12, 29), at(2026, 12, 30)],
      ['last week', 'Last week', at(2026, 12, 21), at(2026, 12, 28)],
      ['this week', 'Last 7 days', at(2026, 12, 23), undefined],
      ['past week', 'Last 7 days', at(2026, 12, 23), undefined],
      ['last month', 'November', at(2026, 11, 1), at(2026, 12, 1)],
      ['this month', 'Last 30 days', at(2026, 11, 30), undefined],
      ['in december', 'December', at(2026, 12, 1), at(2027, 1, 1)],
      ['since december', 'Since December', at(2026, 12, 1), undefined],
      ['after june', 'Since June', at(2026, 6, 1), undefined],
      ['came before june', 'Before June', new Date(0), at(2026, 6, 1)],
      ['came before june 5', 'Before June 5', new Date(0), at(2026, 6, 5)],
      ['came before june 21st', 'Before June 21', new Date(0), at(2026, 6, 21)],
      ['came before may', 'Before May', new Date(0), at(2026, 5, 1)],
      ['since sunday', 'Since Sunday', at(2026, 12, 27), undefined],
      ['came before monday', 'Before Monday', new Date(0), at(2026, 12, 28)],
      ['came on sunday', 'Sunday', at(2026, 12, 27), at(2026, 12, 28)],
      ['came on wednesday', 'Wednesday', at(2026, 12, 30), at(2026, 12, 31)],
      ['came last wednesday', 'Wednesday', at(2026, 12, 23), at(2026, 12, 24)],
      ['before yesterday', 'Before yesterday', new Date(0), at(2026, 12, 29)],
      ['the day before yesterday', '2 days ago', at(2026, 12, 28), at(2026, 12, 29)],
      ['since two days ago', 'Since 2 days ago', at(2026, 12, 28), undefined],
      ['since last week', 'Since last week', at(2026, 12, 21), undefined],
      ['before last week', 'Before last week', new Date(0), at(2026, 12, 21)],
      ['since last month', 'Since November', at(2026, 11, 1), undefined],
      ['before this week', 'Before the last 7 days', new Date(0), at(2026, 12, 23)],
      ['since this month', 'Last 30 days', at(2026, 11, 30), undefined],
      ['in the last week', 'Last 7 days', at(2026, 12, 23), undefined],
      ['in the past week', 'Last 7 days', at(2026, 12, 23), undefined],
      ['from last monday', 'Monday', at(2026, 12, 28), at(2026, 12, 29)],
      ['in the last month', 'Last 30 days', at(2026, 11, 30), undefined],
      ['came on last wednesday', 'Wednesday', at(2026, 12, 23), at(2026, 12, 24)],
    ] as const)('reads "%s"', async (q, label, from, until) => {
      expect(await read(q)).toEqual({ since: { label, at: from, ...(until ? { until } : {}) }, topic: [] })
    })

    it.each([
      ['5 june', '5 June', at(2026, 6, 5), at(2026, 6, 6)],
      ['June 5th, 2025', 'June 5 2025', at(2025, 6, 5), at(2025, 6, 6)],
      ['came on the 5th of june', '5 June', at(2026, 6, 5), at(2026, 6, 6)],
      ['since 5 june', 'Since 5 June', at(2026, 6, 5), undefined],
      ['since june the 5th', 'Since June 5', at(2026, 6, 5), undefined],
      ['came after june 5', 'Since June 5', at(2026, 6, 5), undefined],
      ['came before 5 june', 'Before 5 June', new Date(0), at(2026, 6, 5)],
      ['came before 31 december', 'Before 31 December', new Date(0), at(2026, 12, 31)],
      ['came on 31 december', '31 December', at(2025, 12, 31), at(2026, 1, 1)],
      ['came on 30 december', '30 December', at(2026, 12, 30), at(2026, 12, 31)],
      ['came on 29 february', '29 February', at(2024, 2, 29), at(2024, 3, 1)],
      ['june 5?', 'June 5', at(2026, 6, 5), at(2026, 6, 6)],
      ['5 june ', '5 June', at(2026, 6, 5), at(2026, 6, 6)],
      ['show me emails 5 june', '5 June', at(2026, 6, 5), at(2026, 6, 6)],
      ['5 may', '5 May', at(2026, 5, 5), at(2026, 5, 6)],
      ['june 2025', 'June 2025', at(2025, 6, 1), at(2025, 7, 1)],
      ['may 2025', 'May 2025', at(2025, 5, 1), at(2025, 6, 1)],
      ['in december 2025', 'December 2025', at(2025, 12, 1), at(2026, 1, 1)],
      ['since june 2025', 'Since June 2025', at(2025, 6, 1), undefined],
      ['came before june 2025', 'Before June 2025', new Date(0), at(2025, 6, 1)],
      ['in 2025', '2025', at(2025, 1, 1), at(2026, 1, 1)],
      ['since 2025', 'Since 2025', at(2025, 1, 1), undefined],
      ['came before 2025', 'Before 2025', new Date(0), at(2025, 1, 1)],
    ] as const)('reads a date: "%s"', async (q, label, from, until) => {
      expect(await read(q)).toEqual({ since: { label, at: from, ...(until ? { until } : {}) }, topic: [] })
    })

    it('reads a date beside a kind of file or a mark, not beside other words', async () => {
      const since = { label: '5 June', at: at(2026, 6, 5), until: at(2026, 6, 6) }
      expect(await read('photos on 5 june')).toEqual({ has: 'photo', since, topic: [] })
      expect(await read('unread 5 june')).toEqual({ unread: true, since, topic: [] })
      expect(await read('from:ada@example.org on 5 june')).toMatchObject({ since, topic: [] })
      expect(await read('photos last week about 2024 or 2025')).toMatchObject({ has: 'photo', since: { label: 'Last week' }, topic: ['2024', '2025'] })
      expect(await read('from:ada@example.org about the flight on 5 june')).toMatchObject({ topic: ['flight', '5', 'june'] })
    })

    it.each([
      ['flight on 5 june', ['flight', '5', 'june']],
      ['june 5 flight', ['june', '5', 'flight']],
      ['june the 5th party', ['june', '5th', 'party']],
      ['the 5th of june party', ['5th', 'june', 'party']],
      ['emails on 31 june', ['31', 'june']],
      ['came on 29 february 2025', ['came', '29', 'february', '2025']],
      ['open from 5 june to 10 june', ['open', '5', 'june', '10', 'june']],
      ['open from 5 june 2025 to 4 june 2026', ['open', '5', 'june', '2025', '4', 'june', '2026']],
      ['came from 5 june to 10 june', ['came', '5', 'june', '10', 'june']],
      ['came between 5 and 10 june', ['came', 'between', '5', '10', 'june']],
      ['came on 5 june or the 6th', ['came', '5', 'june', '6th']],
      ['came from 5 june onwards', ['came', '5', 'june', 'onwards']],
      ['came from 5 june on', ['came', '5', 'june']],
      ['invoices from 2024 on', ['invoices', '2024']],
      ['from june 5 through june 10', ['june', '5', 'through', 'june', '10']],
      ['from 2023 through now', ['2023', 'through', 'now']],
      ['in 2023 & 2024', ['2023', '&', '2024']],
      ['from 2023 to 2025', ['2023', '2025']],
      ['invoices june and july 2025', ['invoices', 'june', 'july', '2025']],
      ['came on 5 june 2027', ['came', '5', 'june', '2027']],
      ['trip in june 2027', ['trip', 'june', '2027']],
      ['trip june 2027', ['trip', 'june', '2027']],
      ['plans in 2027', ['plans', '2027']],
      ['tax return 2024', ['tax', 'return', '2024']],
      ['tax return for 2024', ['tax', 'return', '2024']],
      ['room 2024', ['room', '2024']],
      ['house from 1985', ['house', '1985']],
      ['trains after 1900', ['trains', 'after', '1900']],
    ] as const)('leaves "%s" to the words', async (q, topic) => {
      expect(await read(q)).toEqual({ topic })
    })

    it('reads a year as when it came, not one the mail is about', async () => {
      expect(await read('invoices from 2024')).toMatchObject({ since: { label: '2024' }, topic: ['invoices'] })
      expect(await read('notes from 2024 on the lease')).toMatchObject({ since: { label: '2024' }, topic: ['notes', 'lease'] })
      expect(await read('from:ada@example.org about the trip in 2024')).toMatchObject({ topic: ['trip', '2024'] })
      expect((await read('from:ada@example.org about the trip in 2024')).since).toBeUndefined()
    })

    it('reads "what did I get on" a day', async () => {
      expect(await read('what did I get on 5 june')).toMatchObject({ since: { label: '5 June' }, topic: [] })
      expect(await read('which emails did I get on 5 june')).toMatchObject({ since: { label: '5 June' }, topic: [] })
      expect(await read('what did I get on sunday')).toMatchObject({ since: { label: 'Sunday' }, topic: [] })
      expect(await read('what photos did we get on sunday')).toMatchObject({ has: 'photo', since: { label: 'Sunday' }, topic: [] })
      // The tickets may be for that day.
      expect(await read('did I get tickets on friday')).toEqual({ topic: ['tickets', 'friday'] })
    })

    it('reads this year, last year and the year up to now (#772)', async () => {
      const { chips, understand } = await import('./search')
      const read = (q: string) => {
        const f = understand(q)
        const day = (d?: Date) => d && [d.getFullYear(), d.getMonth() + 1, d.getDate()].join('-')
        return [chips(f), day(f.since?.at), day(f.since?.until)]
      }
      const { currentTime } = await import('./data')
      const now = currentTime()
      const y = now.getFullYear()
      for (const q of ['receipts from this year', 'receipts this year', 'this year’s receipts', "this year's receipts"]) expect(read(q), q).toEqual([['This year', 'About: receipts'], `${y}-1-1`, undefined])
      expect(read('invoices last year')).toEqual([['Last year', 'About: invoices'], `${y - 1}-1-1`, `${y}-1-1`])
      expect(read('invoices since last year')).toEqual([['Since last year', 'About: invoices'], `${y - 1}-1-1`, undefined])
      expect(read('invoices before this year')).toEqual([['Before this year', 'About: invoices'], '1970-1-1', `${y}-1-1`])
      for (const q of ['invoices from the last year', 'invoices in the past year']) expect(read(q), q).toEqual([['Last 12 months', 'About: invoices'], `${y - 1}-${now.getMonth() + 1}-${now.getDate()}`, undefined])
      expect(chips(understand('last year’s tax return'))).toEqual(['About: last year’s tax return'])
    })

    it.each([
      ['invoices June last year', 'June 2025', at(2025, 6, 1), at(2025, 7, 1), ['invoices']],
      ['invoices last year in June', 'June 2025', at(2025, 6, 1), at(2025, 7, 1), ['invoices']],
      ['invoices in may of last year', 'May 2025', at(2025, 5, 1), at(2025, 6, 1), ['invoices']],
      ['invoices since June last year', 'Since June 2025', at(2025, 6, 1), undefined, ['invoices']],
      ['invoices for june this year', 'June 2026', at(2026, 6, 1), at(2026, 7, 1), ['invoices']],
      ['5 June last year', '5 June 2025', at(2025, 6, 5), at(2025, 6, 6), []],
      ['came on June the 5th last year', 'June 5 2025', at(2025, 6, 5), at(2025, 6, 6), []],
      // Not a date that is read, but the year still is.
      ['flight on 5 June last year', 'Last year', at(2025, 1, 1), at(2026, 1, 1), ['flight', '5', 'june']],
      ['came on 29 February last year', 'Last year', at(2025, 1, 1), at(2026, 1, 1), ['29', 'february']],
      ['receipts this year or last year', 'Since last year', at(2025, 1, 1), undefined, ['receipts']],
      ['receipts from last year and this year', 'Since last year', at(2025, 1, 1), undefined, ['receipts']],
      ['between last year and this year', 'Since last year', at(2025, 1, 1), undefined, []],
      ['receipts during last year', 'Last year', at(2025, 1, 1), at(2026, 1, 1), ['receipts']],
      ['receipts over the past year', 'Last 12 months', at(2025, 12, 30), undefined, ['receipts']],
      ['receipts earlier this year', 'This year', at(2026, 1, 1), undefined, ['receipts']],
      ['this years receipts', 'This year', at(2026, 1, 1), undefined, ['receipts']],
      // "The" went with "photos", which is taken out of the words: not "the last year".
      ['the photos last year', 'Last year', at(2025, 1, 1), at(2026, 1, 1), []],
      ['the photos from the last year', 'Last 12 months', at(2025, 12, 30), undefined, []],
      ['the photos last month', 'November', at(2026, 11, 1), at(2026, 12, 1), []],
      ['the photos last week', 'Last week', at(2026, 12, 21), at(2026, 12, 28), []],
      ['the photos from the last week', 'Last 7 days', at(2026, 12, 23), undefined, []],
    ] as const)('reads a year beside other words: "%s"', async (q, label, from, until, topic) => {
      const { since, has: _, ...rest } = await read(q)
      expect([since?.label, since?.at, since?.until, rest]).toEqual([label, from, until, { topic }])
    })

    it.each([
      ['invoices in june from tess calder last year', 'June 2025', ['invoices']],
      ['the pictures tess sent last week', 'Last week', []],
      ['the unread mail from tess last month', 'November', []],
      ['the unread mail from tess in the last month', 'Last 30 days', []],
      ['the pictures tess sent last year', 'Last year', []],
    ] as const)('reads when it came with its sender taken out from between: "%s"', async (q, label, topic) => {
      const tess = { name: 'Tess Calder', also: [], addresses: ['tess@example.org'] }
      expect(await read(q, undefined, [tess])).toMatchObject({ from: { label: 'Tess Calder' }, since: { label }, topic })
    })

    it('leaves what is for or about last year to the words, as last year’s is', async () => {
      expect(await read('tax return for last year')).toEqual({ topic: ['tax', 'return', 'last', 'year'] })
      expect(await read('from:ada@example.org about last year')).toMatchObject({ topic: ['last', 'year'] })
      expect((await read('every year')).since).toBeUndefined()
      expect(await read('from:ada@example.org last year')).toMatchObject({ since: { label: 'Last year' }, topic: [] })
    })

    it('goes back over a year’s end, and to last year for a month still to come', async () => {
      const jan = new Date(2027, 0, 1, 9)
      expect((await read('last month', jan)).since).toEqual({ label: 'December', at: at(2026, 12, 1), until: at(2027, 1, 1) })
      expect((await read('last week', jan)).since).toEqual({ label: 'Last week', at: at(2026, 12, 21), until: at(2026, 12, 28) })
      expect((await read('in december', jan)).since).toEqual({ label: 'December', at: at(2026, 12, 1), until: at(2027, 1, 1) })
      // On a Monday and a Sunday, last week is still the whole one before.
      expect((await read('last week', new Date(2026, 11, 28, 0, 5))).since?.at).toEqual(at(2026, 12, 21))
      expect((await read('last week', new Date(2026, 11, 27, 23, 55))).since?.at).toEqual(at(2026, 12, 14))
    })

    it('reads a day of the week as when it came only where something came', async () => {
      expect(await read('dinner on sunday')).toEqual({ topic: ['dinner', 'sunday'] })
      expect(await read('sunday ride')).toEqual({ topic: ['sunday', 'ride'] })
      // Nor a day something is to be done by.
      expect(await read('reply before friday')).toEqual({ topic: ['reply', 'before', 'friday'] })
      expect(await read('meeting after monday')).toEqual({ topic: ['meeting', 'after', 'monday'] })
      expect(await read('renew before june')).toEqual({ topic: ['renew', 'before', 'june'] })
      // Mail is what came.
      expect(await read('emails on monday')).toMatchObject({ since: { label: 'Monday' }, topic: [] })
      expect(await read('unread mail before june')).toMatchObject({ unread: true, since: { label: 'Before June' }, topic: [] })
      // A day beside "about" is what it is about.
      expect((await read('from:ada@example.org about the party on saturday')).topic).toEqual(['party', 'saturday'])
      expect(await read('what came about the lease before june')).toEqual({ topic: ['came', 'lease', 'before', 'june'] })
      for (const q of ['about last friday', 'tickets for the match on sunday', 'form for the trip before june']) expect((await read(`from:ada@example.org ${q}`)).since).toBeUndefined()
      expect(await read('from:ada@example.org since sunday about the party')).toMatchObject({ since: { label: 'Since Sunday' }, topic: ['party'] })
      // Who it is from says that it came.
      expect(await read('from:ada@example.org on sunday')).toMatchObject({ since: { label: 'Sunday' }, topic: [] })
      expect(await read('from:ada@example.org before june')).toMatchObject({ since: { label: 'Before June' }, topic: [] })
      expect((await read('when does the plumber come on monday')).since).toBeUndefined()
      // Still to be sent, or to come.
      expect(await read('invoices to send before friday')).toEqual({ topic: ['invoices', 'send', 'before', 'friday'] })
      expect((await read('invoices to be sent before friday')).since).toBeUndefined()
      expect((await read('what have i got on monday')).since).toBeUndefined()
      for (const q of ['i have got to pay before friday', "i've got to pay before friday"]) expect((await read(q)).since).toBeUndefined()
      expect(await read('send money in june')).toMatchObject({ since: { label: 'June' }, topic: ['send', 'money'] })
      expect(await read('what did they send on sunday')).toMatchObject({ since: { label: 'Sunday' }, topic: ['they'] })
      expect(await read('what i got on monday')).toMatchObject({ since: { label: 'Monday' }, topic: [] })
    })

    it('reads a day of the week with its date, and leaves "from Monday to Friday" to the words', async () => {
      expect(await read('sent on sunday 7 june')).toEqual({ since: { label: '7 June', at: at(2026, 6, 7), until: at(2026, 6, 8) }, topic: [] })
      expect(await read('sent on sunday june 7')).toEqual({ since: { label: 'June 7', at: at(2026, 6, 7), until: at(2026, 6, 8) }, topic: [] })
      expect(await read('open from monday to friday')).toEqual({ topic: ['open', 'monday', 'friday'] })
      // "may" alone is a word, not a month.
      expect((await read('may')).since).toBeUndefined()
    })
  })

  describe('who sent it, without "from" (#760)', () => {
    const saved = [
      { name: 'Zelda Lindgren', also: ['Mum'], addresses: ['zelda@example.org'] },
      { name: 'Google Photos', also: [], addresses: ['photos@example.org'] },
      { name: 'Sunday Times', also: [], addresses: ['times@example.org'] },
    ]
    const zelda = { label: 'Zelda Lindgren', ids: ['zelda@example.org'] }

    it.each([
      ['what did Zelda send?', []],
      ['what did zelda lindgren say about the rent', ['rent']],
      ['what did mum want to change', ['change']],
      ['has zelda replied', []],
      ['the contract zelda sent me', ['contract']],
      ['the contract zelda lindgren sent', ['contract']],
      ['contract sent by zelda', ['contract']],
      ['contract written by zelda', ['contract']],
      ['the contract zelda wrote', ['contract']],
      ['zelda replied', []],
      ['the contract zelda emailed to Bo', ['contract', 'bo']],
    ] as const)('reads "%s"', (q, topic) => {
      expect(understand(q, saved)).toEqual({ from: zelda, topic })
    })

    it('reads it with a kind of file and a day', () => {
      expect(understand('the pictures Zelda sent on Sunday', saved)).toMatchObject({ from: zelda, has: 'photo', since: { label: 'Sunday' }, topic: [] })
    })

    it('"I sent" is the mail you sent', () => {
      expect(understand('the contract I sent', saved)).toEqual({ from: { label: 'Me', ids: ['me'] }, topic: ['contract'] })
      expect(understand('what did I send Zelda', saved)).toEqual({ from: { label: 'Me', ids: ['me'] }, topic: ['zelda'] })
      // What came to you is not.
      expect(understand('what was I sent on Sunday', saved)).toEqual({ since: expect.objectContaining({ label: 'Sunday' }), topic: [] })
    })

    it('reads the day beside "sent by"', () => {
      expect(understand('contract sent by zelda on sunday', saved)).toMatchObject({ from: zelda, since: { label: 'Sunday' }, topic: ['contract'] })
    })

    it('takes "sent by" for who sent it only where it names someone', () => {
      expect(understand('contract sent by me', saved).from).toEqual({ label: 'Me', ids: ['me'] })
      // A deadline, and a way of sending: "example" is in most addresses here.
      expect(understand('invoices to be sent by friday', saved)).toEqual({ topic: ['invoices', 'be', 'sent', 'by', 'friday'] })
      expect(understand('invoices to be sent by sunday', saved).from).toBeUndefined()
      expect(understand('sent by example', saved).from).toBeUndefined()
      // Someone whose only name is their address, and a dash.
      expect(understand('info sent', [{ name: 'info@example.org', also: [], addresses: ['info@example.org'] }]).from).toBeUndefined()
      expect(understand('invoice - sent', saved).from).toBeUndefined()
    })

    it('takes no word that only starts a name', () => {
      const people = ['Ben Hall', 'Notion', 'Justin Case', 'Helen Ray'].map(name => ({ name, also: [], addresses: [`${name.split(' ')[0]!.toLowerCase()}@example.org`] }))
      for (const q of ['invoice to be sent', 'invoice not sent', 'invoice just sent', 'what did he send']) expect(understand(q, people).from).toBeUndefined()
    })

    it('takes a small word or a thing for who sent it only as part of a whole name', () => {
      const people = ['Just Eat', 'City Tickets', 'New Example Times', 'Sunday Times', 'Example Bank'].map((name, i) => ({ name, also: [], addresses: [`p${i}@example.org`] }))
      for (const q of ['invoice just sent', 'the contract Ann just sent', 'tickets sent', 'anything new sent today', 'money sent by bank transfer']) expect(understand(q, people).from).toBeUndefined()
      for (const [q, name] of [['what did Just Eat send', 'Just Eat'], ['city tickets sent', 'City Tickets'], ['Sunday Times sent', 'Sunday Times'], ['sent by Just Eat', 'Just Eat']] as const) expect(understand(q, people)).toMatchObject({ from: { label: name }, topic: [] })
    })

    it('reads "sent by" after a "from" that says when', () => {
      expect(understand('photos from last week sent by zelda lindgren', saved)).toEqual({ from: zelda, has: 'photo', since: expect.objectContaining({ label: 'Last week' }), topic: [] })
    })

    it('reads a name with an accent, an apostrophe or a hyphen, and one that is a month or a small word', () => {
      const people = ['Zoë O’Neil', 'Anne-Marie Dupont', 'April Jones', 'Will Stone'].map((name, i) => ({ name, also: [], addresses: [`p${i}@example.org`] }))
      for (const [q, name] of [['what did zoe send', 'Zoë O’Neil'], ["what did ZOË O'NEIL send", 'Zoë O’Neil'], ['the form anne-marie sent', 'Anne-Marie Dupont'], ['what did April send', 'April Jones'], ['what did Will send', 'Will Stone']] as const) {
        expect(understand(q, people)).toMatchObject({ from: { label: name } })
        expect(understand(q, people).since).toBeUndefined()
      }
    })

    it('takes no thing, day or unknown word for who sent it', () => {
      expect(understand('photos sent in june', saved).from).toBeUndefined()
      expect(understand('mail sent on sunday', saved)).toMatchObject({ since: { label: 'Sunday' }, topic: [] })
      expect(understand('mail sent on sunday', saved).from).toBeUndefined()
      expect(understand('what did they send', saved).from).toBeUndefined()
      expect(understand('what did zebra send', saved)).toEqual({ topic: ['zebra', 'send'] })
      // Not by a part of a word or an address, as after "from": only a verb says it is a name.
      expect(understand('zel sent', saved).from).toBeUndefined()
      expect(understand('elda sent', saved).from).toBeUndefined()
      expect(understand('harbourside sent', []).from).toBeUndefined()
    })
  })

  it('drops stop words and punctuation', () => {
    expect(understand('Where is the ride?').topic).toEqual(['ride'])
  })
})

describe('isQuestion', () => {
  it('knows a question by its mark or first word', () => {
    expect(isQuestion('ride time?')).toBe(true)
    expect(isQuestion('when is the ride')).toBe(true)
    expect(isQuestion('dogs')).toBe(false)
    expect(isQuestion('photos of nature')).toBe(false)
  })
})

describe('chips', () => {
  it('says every filter in words', () => {
    expect(chips(understand('unread flagged photos of nature from Lena this week'))).toEqual([
      'From: Lena Vos',
      'Has photos',
      'Unread',
      'Flagged',
      'Last 7 days',
      'About: nature',
    ])
    expect(chips({ topic: [] })).toEqual([])
    expect(chips({ has: 'pdf', topic: [] })).toEqual(['Has PDFs'])
    expect(chips({ has: 'attachment', topic: [] })).toEqual(['Has attachments'])
  })

  it('a search with nothing found says what to try: fewer words only when it has words (#135)', () => {
    expect(nothingFound(understand('unread kiwis'))).toBe('Nothing matches. Try fewer words.')
    expect(nothingFound(understand('unread flagged'))).toBe('No mail matches all of these. Try fewer.')
    expect(nothingFound(understand('unread'))).toBe('No mail matches. Try another search.')
  })
})

describe('search', () => {
  it('finds pictures by what is in them', () => {
    const hits = search(THREADS, understand('photos of nature'))
    expect(hits.map(h => h.thread.id)).toContain('t-falls')
    expect(hits.every(h => h.matched.length > 0 && h.matched.every(a => a.kind === 'photo'))).toBe(true)
  })

  it('never shows the Trash', () => {
    expect(ids('summit')).not.toContain('t-old')
  })

  it('keeps unread and flagged to their kind', () => {
    const unread = search(THREADS, { unread: true, topic: [] })
    expect(unread.length).toBeGreaterThan(0)
    expect(unread.every(h => h.thread.unread)).toBe(true)
    expect(search(THREADS, { flagged: true, topic: [] }).every(h => h.thread.flagged)).toBe(true)
  })

  it('keeps a thread read while it was shown, so an unread search does not empty itself', () => {
    const read = THREADS.map(t => (t.id === 't-banksia' ? { ...t, unread: false } : t))
    expect(search(read, { unread: true, topic: [] }).map(h => h.thread.id)).not.toContain('t-banksia')
    expect(search(read, { unread: true, topic: [] }, new Set(['t-banksia'])).map(h => h.thread.id)).toContain('t-banksia')
  })

  it('never brings a thread in the Trash back, even one kept as shown', () => {
    const trashed = THREADS.map(t => (t.id === 't-trip' ? { ...t, mailbox: 'trash' as const } : t))
    expect(search(trashed, { unread: true, topic: [] }, new Set(['t-trip'])).map(h => h.thread.id)).not.toContain('t-trip')
  })

  it('counts only the files in messages the time allows', () => {
    // Narrowing by time first: an older message's pictures do not count for a recent search.
    // t-beach: its pictures came 120 hours ago, a reply 118: since 119 hours, the reply counts and the pictures do not.
    const recent = { since: { label: 'x', at: new Date(NOW.getTime() - 3_600_000 * 119) }, has: 'attachment' as const, topic: [] }
    const hits = search(THREADS, recent)
    expect(hits.length).toBeGreaterThan(0)
    expect(hits.map(h => h.thread.id)).not.toContain('t-beach')
    expect(search(THREADS, { ...recent, has: undefined }).map(h => h.thread.id)).toContain('t-beach')
    for (const h of hits) {
      expect(h.thread.messages.some(m => new Date(m.at) >= recent.since.at && m.attachments?.length)).toBe(true)
    }
  })

  it('matches by near words when the word itself is absent', () => {
    expect(ids('holiday')).toContain('t-beach')
  })

  it('treats a plural the same as its singular, near words included', () => {
    expect(ids('holidays')).toEqual(ids('holiday'))
  })

  it('finds near words for a plural however it is spelled (bikes, houses, invoices)', () => {
    for (const [plural, one] of [['bikes', 'bike'], ['houses', 'house'], ['invoices', 'invoice'], ['rides', 'ride']] as const) {
      expect(ids(plural), plural).toEqual(ids(one))
    }
    expect(marks('A walk on the trail', ['bikes'])).toEqual(marks('A walk on the trail', ['bike']))
  })

  it('narrows by sender, by time and by kind of file', () => {
    const lena = search(THREADS, { from: { label: 'Lena Vos', ids: ['lena'] }, topic: [] })
    expect(lena.length).toBeGreaterThan(0)
    expect(lena.every(h => h.thread.messages.some(m => m.from === 'lena'))).toBe(true)
    // Nothing is newer than the far future.
    expect(search(THREADS, { since: { label: 'x', at: new Date(NOW.getTime() + 86_400_000) }, topic: [] })).toEqual([])
    const pdfs = search(THREADS, { has: 'pdf', topic: [] })
    expect(pdfs.length).toBeGreaterThan(0)
    expect(pdfs.every(h => h.matched.length > 0 && h.matched.every(a => a.kind === 'pdf'))).toBe(true)
    expect(search(THREADS, { has: 'attachment', topic: [] }).every(h => h.matched.length > 0)).toBe(true)
  })

  it('needs every topic word', () => {
    expect(ids('bike zebra')).toEqual([])
  })

  it('ranks by score, then newest', () => {
    const hits = search(THREADS, understand('bike'))
    for (let i = 1; i < hits.length; i++) expect(hits[i - 1]!.score).toBeGreaterThanOrEqual(hits[i]!.score)
    const all = search(THREADS, { topic: [] })
    for (let i = 1; i < all.length; i++) expect(all[i - 1]!.thread.messages.at(-1)!.at >= all[i]!.thread.messages.at(-1)!.at).toBe(true)
  })

  it('leaves out a thread whose files do not match the topic, when asked for files', () => {
    expect(ids('photos of zebra')).toEqual([])
    expect(search(THREADS, { has: 'photo', topic: ['receipt'] }).every(h => h.matched.every(a => a.kind === 'photo'))).toBe(true)
  })

  it('gives the passage that answers, not the greeting', () => {
    const hit = search(THREADS, understand('approved-occupant form')).find(h => h.thread.id === 't-banksia')!
    expect(hit.passage?.text).toMatch(/approved-occupant form/)
    expect(hit.passage?.from).toBe('tess')
  })

  it('falls back to the last message when there is no topic', () => {
    const hit = search(THREADS, understand('from tess')).find(h => h.thread.id === 't-banksia')!
    expect(hit.passage?.text.startsWith('Hi')).toBe(false)
  })

  it('takes the passage only from the messages that matched the sender', () => {
    const hit = search(THREADS, { from: { label: 'Me', ids: ['me'] }, topic: [] }).find(h => h.thread.id === 't-banksia')!
    expect(hit.passage?.from).toBe('me')
  })

  it('in Media, matches the files by the topic and lists only those', () => {
    const hits = search(THREADS, { has: 'attachment', topic: ['nature'] })
    expect(hits.length).toBeGreaterThan(0)
    for (const h of hits) expect(h.matched.length).toBeGreaterThan(0)
    expect(hits.flatMap(h => h.matched).every(a => a.kind === 'photo')).toBe(true)
  })

  it('does not throw on regex characters in the words', () => {
    expect(() => ids('c++ (draft) [x] $')).not.toThrow()
  })
})

describe('word forms', () => {
  it('keeps the ending of short words, -ss words and short -ing words', () => {
    // Stripped, these were ba, ty, mis, com, spr: found inside back, city, mistake, .com, spread.
    expect(marks('Back at the bank', ['bas'])).toEqual([])
    expect(marks('A city party', ['ties'])).toEqual([])
    expect(marks('A small mistake', ['miss'])).toEqual([])
    expect(marks('Write to tess@harbourside.com', ['coming'])).toEqual([])
    expect(marks('Spread the word', ['spring'])).toEqual([])
    expect(marks('BAS for the quarter', ['bas'])).toEqual(['bas'])
  })

  it('finds a -y word and its -ies plural either way, and not the bare stem', () => {
    expect(marks('Two retries, then one retry', ['retries'])).toEqual(['retry', 'retries'])
    expect(marks('Both cities', ['city'])).toEqual(['cities'])
    expect(marks('New movies out', ['movies'])).toEqual(['movies'])
    // "party" is not "part".
    expect(marks('Part of the apartment', ['party'])).toEqual([])
  })

  it('still strips -ing from a long word and -es after x', () => {
    expect(marks('We camp by the creek', ['camping'])).toEqual(['camp'])
    expect(marks('The tax is due', ['taxes'])).toEqual(['tax'])
  })
})

describe('marks', () => {
  it('marks whole words', () => {
    expect(marks('A walk in the rainforest', ['forest'])).toEqual(['rainforest'])
  })

  it('marks the near word that stood in', () => {
    expect(marks('We went to the beach', ['holiday'])).toEqual(['beach'])
  })

  it('takes a near word literally, not as a pattern ("$" for money)', () => {
    expect(marks('Total $312.50 paid in full', ['money'])).toEqual(['total', '$312'])
  })

  it('takes a topic word literally', () => {
    expect(marks('we use c++ here', ['c++'])).toEqual(['c++'])
  })
})

describe('months', () => {
  it('"for June" is the month of June', async () => {
    const { understand } = await import('./search')
    const f = understand('invoice for june')
    expect(f.since?.label).toBe('June')
    expect(f.since?.until).toBeDefined()
    expect(f.topic).toEqual(['invoice'])
    expect(f.since?.names).toEqual(['june', 'jun', `${f.since?.at.getFullYear()} 06`])
  })
  it('a month beside what it may be for has its names; one that says when mail came has none (#6)', async () => {
    const { understand } = await import('./search')
    for (const q of ['invoice for june', 'june invoice', "june's rent", 'invoice from june', 'bill for june 2025', 'from:ada@example.org invoice for june']) expect(understand(q).since?.names, q).toContain('june')
    for (const q of ['photos from june', 'june', 'from:ada@example.org june', 'invoice in june', 'invoice since june', 'photos sent in june', 'what came for june']) {
      expect(understand(q).since, q).toBeDefined()
      expect(understand(q).since, q).not.toHaveProperty('names')
    }
    expect(understand('rent for may').since?.names).not.toContain('may')
    expect(understand('bill for september 2025').since?.names).toEqual(['september', 'sep', 'sept', '2025 09'])
  })
  it('"for June" finds what names it and came around then, before what came in it (#6)', async () => {
    const { search } = await import('./search')
    const mail = (id: string, at: string, body: string, file?: string) => ({
      id, subject: 'Heron', mailbox: 'inbox', unread: false, flagged: false, labels: [],
      messages: [{ id: `m-${id}`, from: 'ada@example.org', to: [], at, body, attachments: file ? [{ id: `f-${id}`, name: file, kind: 'pdf', tags: [], size: '1 KB' }] : [] }],
    })
    const threads = [
      mail('came', '2026-06-20T09:00:00Z', 'Your bill'),
      mail('names', '2026-07-03T09:00:00Z', 'The bill for June'),
      mail('file', '2026-07-04T09:00:00Z', 'The bill', 'bill_2026-06.pdf'),
      mail('later', '2026-07-05T09:00:00Z', 'The bill for July, not Juneau'),
      mail('lastyear', '2025-07-03T09:00:00Z', 'The bill for June'),
    ] as unknown as Parameters<typeof search>[0]
    const since = { label: 'June', at: new Date(2026, 5, 1), until: new Date(2026, 6, 1) }
    const ids = (f: object) => search(threads, { topic: ['bill'], ...f }).map(h => h.thread.id)
    expect(ids({ since: { ...since, names: ['june', '2026 06'] } })).toEqual(['file', 'names', 'came'])
    expect(ids({ since })).toEqual(['came'])
  })
  it('"since June" runs on', async () => {
    const { understand } = await import('./search')
    expect(understand('invoice since june').since?.until).toBeUndefined()
  })
  it('a bare "may" stays a word', async () => {
    const { understand } = await import('./search')
    expect(understand('may i ask').since).toBeUndefined()
    expect(understand('receipts in may').since?.label).toBe('May')
  })
})

describe('Top hits, then every result (issues #44, #285)', () => {
  type R = { id: string; score: number; at: string }
  const r = (id: string, score: number, day: number): R => ({ id, score, at: `2026-12-${String(day).padStart(2, '0')}T09:00:00Z` })
  const split = (rs: readonly R[], ranked = true) => sections(rs, x => x.at, x => x.id, ranked)
  const ids = (rs: readonly R[]) => rs.map(x => x.id)
  // A person's name: many messages match about equally, a few by subject and sender too.
  const pack = Array.from({ length: 20 }, (_, i) => r(`p${i}`, 5 + (i % 5) * 0.1, (i % 9) + 1))

  it('lists every result, Top hits included: a search with words in the order ranked, one without newest first (#285)', () => {
    const rs = [r('best', 40, 2), r('next', 30, 12), ...pack]
    const { top, all } = split(rs)
    expect(ids(top)).toEqual(['best', 'next'])
    // As the scorer gave them: a later page of the service's goes below, though its mail is newer.
    expect(ids(all)).toEqual(ids(rs))
    const plain = split(rs, false).all
    expect(plain).toHaveLength(rs.length)
    for (let i = 1; i < plain.length; i++) expect(plain[i - 1]!.at >= plain[i]!.at).toBe(true)
    expect(ids(plain)[0]).toBe('next')
  })

  it('keeps one order for equal dates: the better score, then the id', () => {
    const { all } = split([r('b', 1, 3), r('a', 1, 3), r('c', 2, 3), r('d', 9, 1)], false)
    expect(ids(all)).toEqual(['c', 'a', 'b', 'd'])
    expect(ids(split([r('d', 9, 1), r('a', 1, 3), r('c', 2, 3), r('b', 1, 3)], false).all)).toEqual(['c', 'a', 'b', 'd'])
  })

  it('has no Top hits when every result is about as good', () => {
    expect(split(pack).top).toEqual([])
    expect(split(Array.from({ length: 10 }, (_, i) => r(`e${i}`, 3, i + 1))).top).toEqual([])
    // Evenly spread scores: the best is better, but not apart from the rest.
    expect(split(Array.from({ length: 10 }, (_, i) => r(`s${i}`, 10 - i, i + 1))).top).toEqual([])
  })

  it('gives at most three Top hits, best first', () => {
    const { top } = split([...pack, r('a', 20, 1), r('b', 50, 1), r('c', 30, 1), r('d', 25, 1)])
    expect(ids(top)).toEqual(['b', 'c', 'd'])
  })

  it('stands on scores relative to each other: any scale or offset gives the same Top hits', () => {
    const rs = [...pack, r('best', 40, 2)]
    const moved = rs.map(x => ({ ...x, score: x.score * 0.013 + 0.6 }))
    expect(ids(split(moved).top)).toEqual(ids(split(rs).top))
    expect(ids(split(rs).top)).toEqual(['best'])
  })

  it('a result above a pack of equal scores stands out; one only a little above a spread pack does not', () => {
    expect(ids(split([...Array.from({ length: 8 }, (_, i) => r(`q${i}`, 2, i + 1)), r('own', 4, 1)]).top)).toEqual(['own'])
    expect(split([...pack, r('near', 5.6, 1)]).top).toEqual([])
  })

  it('has none for a few results, or a search with no words to rank by', () => {
    expect(split([r('a', 1, 1), r('b', 1, 2), r('c', 90, 3)]).top).toEqual([])
    expect(split([...pack, r('best', 40, 2)], false).top).toEqual([])
  })

  it('a score that is not a number (a scorer’s 0/0) neither stands out nor hides the others that do', () => {
    const rs = [...Array.from({ length: 8 }, (_, i) => r(`q${i}`, 2, i + 1)), r('own', 4, 1)]
    for (const bad of [NaN, Infinity, undefined as unknown as number]) {
      const { top, all } = split([...rs, r('bad', bad, 5)])
      expect(ids(top)).toEqual(['own'])
      expect(all).toHaveLength(rs.length + 1)
    }
  })

  it('standOut is 0 for every score when all are the same', () => {
    expect(standOut([3, 3, 3, 3])).toEqual([0, 0, 0, 0])
    expect(standOut([])).toEqual([])
  })

  it('the stand-in search: results newest first, with no Top hits for a search by sender alone', () => {
    const { top, all } = hitSections(search(THREADS, understand('from Tess')), false)
    expect(top).toEqual([])
    for (let i = 1; i < all.length; i++) expect(all[i - 1]!.thread.messages.at(-1)!.at >= all[i]!.thread.messages.at(-1)!.at).toBe(true)
  })

  it('counts each result once, a Top hit too', () => {
    const found = split([...pack, r('best', 40, 2)])
    expect(found.top).toHaveLength(1)
    expect(foundLabel('all', 0, found)).toBe('21 found')
    expect(foundLabel('messages', 0, found)).toBe('21 found')
    expect(foundLabel('media', 7, found)).toBe('7 files')
    expect(foundLabel('all', 0, null)).toBe('0 found')
  })
})
