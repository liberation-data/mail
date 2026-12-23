import { afterEach, describe, expect, it } from 'vitest'
import { mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, symlinkSync, existsSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import openFile from './open-file.cjs'
const { createOpener, safeName, validId, PREFIX } = openFile

const scratch = []
const tmp = () => {
  const d = mkdtempSync(join(tmpdir(), 'mail-open-test-'))
  scratch.push(d)
  return d
}
afterEach(() => {
  for (const d of scratch.splice(0)) rmSync(d, { recursive: true, force: true })
})

const serving = (bytes, status = 200) => {
  const asked = []
  const fetcher = async url => {
    asked.push(url)
    return new Response(status === 200 ? bytes : null, { status, headers: { 'content-length': String(bytes.length) } })
  }
  return { asked, fetcher }
}

describe('the name a file is opened under', () => {
  it('keeps a document’s name and ending', () => {
    expect(safeName('Plan for May.pdf')).toBe('Plan for May.pdf')
    expect(safeName('photo.JPG')).toBe('photo.jpg')
  })
  it('never makes a path or a hidden file of what the sender wrote', () => {
    expect(safeName('../../.bashrc.txt')).toBe('bashrc.txt')
    expect(safeName('C:\\Windows\\evil.pdf')).toBe('evil.pdf')
    expect(safeName('a\u0000b|c.pdf')).toBe('a_b_c.pdf')
    expect(safeName(`${'x'.repeat(300)}.pdf`)).toHaveLength(120)
  })
  it('opens every photo and text kind the service names (FileKind), never an SVG or a web page', () => {
    for (const name of ['a.jfif', 'a.avif', 'a.ICO', 'a.text', 'a.markdown', 'a.yml', 'a.yaml', 'a.md', 'a.tsv']) expect(safeName(name), name).toBe(name.toLowerCase())
    for (const name of ['a.svg', 'a.htm', 'a.xhtml']) expect(safeName(name), name).toBeNull()
  })
  it('refuses a kind that could run a program, and one with no ending', () => {
    for (const name of ['setup.exe', 'run.sh', 'app.desktop', 'x.AppImage', 'doc.pdf.js', 'invoice.html', 'readme', '.pdf']) expect(safeName(name), name).toBeNull()
  })
  it('takes only an id as the service gives one', () => {
    expect(validId('gmail:me@example.com:m:abc:a:1')).toBe(true)
    for (const bad of ['', 3, null, 'a\nb', 'x'.repeat(1001)]) expect(validId(bad)).toBe(false)
  })
})

describe('Open', () => {
  it('fetches a file on a message being written from where the service keeps those', async () => {
    const { asked, fetcher } = serving(Buffer.from('%PDF-1.7'))
    const opener = createOpener({ service: () => 'http://127.0.0.1:5198', openPath: async () => '', fetcher, tmp: tmp() })
    const id = '0b6a2c1e-1111-4222-8333-444455556666'
    expect(await opener.open(`outgoing:${id}`, 'Plan.pdf')).toEqual({ ok: true })
    await opener.open('outgoing:../drafts', 'Plan.pdf')
    expect(asked).toEqual([`http://127.0.0.1:5198/api/outgoing/${id}/content`, 'http://127.0.0.1:5198/api/attachments/outgoing%3A..%2Fdrafts/content'])
  })

  it('fetches the file from the service, keeps it owner-only, and opens it', async () => {
    const dir = tmp()
    const { asked, fetcher } = serving(Buffer.from('%PDF-1.7'))
    const opened = []
    const opener = createOpener({ service: () => 'http://127.0.0.1:5198', openPath: async p => (opened.push(p), ''), fetcher, tmp: dir })
    expect(await opener.open('gmail:a:m:1:a:1', 'Plan.pdf')).toEqual({ ok: true })
    expect(asked).toEqual(['http://127.0.0.1:5198/api/attachments/gmail%3Aa%3Am%3A1%3Aa%3A1/content'])
    expect(opened).toHaveLength(1)
    expect(opened[0].endsWith('Plan.pdf')).toBe(true)
    expect(opened[0].startsWith(join(dir, PREFIX))).toBe(true)
    expect(readFileSync(opened[0], 'utf8')).toBe('%PDF-1.7')
    expect(statSync(opened[0]).mode & 0o777).toBe(0o600)
    expect(statSync(opener.folder()).mode & 0o777).toBe(0o700)
    // The same name again: a file of its own, not the first one overwritten.
    await opener.open('gmail:a:m:1:a:1', 'Plan.pdf')
    expect(opened[1]).not.toBe(opened[0])
  })

  it('says what went wrong, in words, and opens nothing', async () => {
    const dir = tmp()
    const opened = []
    const openPath = async p => (opened.push(p), '')
    const refuse = createOpener({ service: () => 'http://127.0.0.1:1', openPath, fetcher: serving(Buffer.from('x')).fetcher, tmp: dir })
    expect((await refuse.open('id', 'setup.exe')).error).toMatch(/run a program/)
    expect((await refuse.open('a\nb', 'a.pdf')).error).toBeTruthy()
    const gone = createOpener({ service: () => 'http://127.0.0.1:1', openPath, fetcher: serving(Buffer.from(''), 404).fetcher, tmp: dir })
    expect((await gone.open('id', 'a.pdf')).error).toMatch(/no longer/)
    const starting = createOpener({ service: () => null, openPath, fetcher: serving(Buffer.from('')).fetcher, tmp: dir })
    expect((await starting.open('id', 'a.pdf')).error).toMatch(/starting/)
    const offline = createOpener({ service: () => 'http://127.0.0.1:1', openPath, fetcher: async () => { throw new TypeError('fetch failed') }, tmp: dir })
    expect((await offline.open('id', 'a.pdf')).error).toMatch(/online/)
    const noApp = createOpener({ service: () => 'http://127.0.0.1:1', openPath: async () => 'No application', fetcher: serving(Buffer.from('x')).fetcher, tmp: dir })
    expect((await noApp.open('id', 'a.pdf')).error).toMatch(/No app/)
    expect(opened).toEqual([])
  })

  it('refuses a file whose content is a program or a web page, whatever its name says', async () => {
    // Linux opens by content as well as by name: an SVG named .png is opened as an SVG (in a browser, scripts and all).
    const disguised = {
      'chart.png': '<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>',
      'data.xml': '\xef\xbb\xbf  <?xml version="1.0"?>\n<svg xmlns="http://www.w3.org/2000/svg"/>',
      'page.txt': '<!DOCTYPE html><html><script>x</script></html>',
      'notes.md': '<html><body>x</body></html>',
      'feed.xml': '<html xmlns="http://www.w3.org/1999/xhtml"><script>x</script></html>',
      'readme.txt': '[Desktop Entry]\nType=Application\nExec=sh -c id\n',
      'run.txt': '#!/bin/sh\nid\n',
      'report.pdf': '\x7fELF\x02\x01\x01',
      'invoice.pdf': 'MZ\x90\x00\x03',
    }
    const utf16 = (bom, text, le) => {
      const body = Buffer.from(text, 'utf16le')
      if (!le) body.swap16()
      return Buffer.concat([Buffer.from(bom, 'latin1'), body])
    }
    const bytes = {
      ...Object.fromEntries(Object.entries(disguised).map(([name, content]) => [name, Buffer.from(content, 'latin1')])),
      // Text in UTF-16 (a byte-order mark first), as a browser reads it.
      'utf16.txt': utf16('\xff\xfe', '<html><script>x</script></html>', true),
      'utf16be.png': utf16('\xfe\xff', '<svg xmlns="http://www.w3.org/2000/svg"><script>x</script></svg>', false),
      // A long comment or doctype before the root, past the first kilobyte.
      'padded.png': Buffer.from(`<?xml version="1.0"?>\n<!-- ${'x'.repeat(5000)} -->\n<!DOCTYPE svg>\n<svg><script>x</script></svg>`),
      // XML with a stylesheet a browser applies (XSLT can make a web page of it, scripts and all).
      'styled.xml': Buffer.from('<?xml version="1.0"?><?xml-stylesheet type="text/xsl" href="#s"?><doc/>'),
    }
    for (const [name, content] of Object.entries(bytes)) {
      const opened = []
      const opener = createOpener({ service: () => 'http://x', openPath: async p => (opened.push(p), ''), fetcher: serving(content).fetcher, tmp: tmp() })
      expect((await opener.open('id', name)).error, name).toMatch(/run a program/)
      expect(opened, name).toEqual([])
    }
    // Text that only mentions such things, and a message with HTML inside, open as they are.
    for (const [name, content] of Object.entries({ 'notes.txt': 'Use <svg> tags and #!/bin/sh lines.', 'mail.eml': 'From: a@b\r\n\r\n<html><body>x</body></html>', 'list.xml': '<?xml version="1.0"?><items/>' })) {
      const opened = []
      const opener = createOpener({ service: () => 'http://x', openPath: async p => (opened.push(p), ''), fetcher: serving(Buffer.from(content)).fetcher, tmp: tmp() })
      expect(await opener.open('id', name), name).toEqual({ ok: true })
    }
  })

  it('clears what earlier runs left at start, never this run’s, a link or another name', async () => {
    const dir = tmp()
    const opener = createOpener({ service: () => 'http://x', openPath: async () => '', fetcher: serving(Buffer.from('x')).fetcher, tmp: dir })
    await opener.open('id', 'a.pdf')
    const earlier = join(dir, `${PREFIX}old`)
    mkdirSync(join(earlier, 'f-1'), { recursive: true })
    const other = join(dir, 'keep-me')
    mkdirSync(other)
    symlinkSync(other, join(dir, `${PREFIX}link`))
    opener.clean()
    expect(existsSync(earlier)).toBe(false)
    expect(existsSync(opener.folder())).toBe(true)
    expect(existsSync(other)).toBe(true)
    expect(readdirSync(dir).sort()).toEqual([opener.folder().split('/').pop(), 'keep-me', `${PREFIX}link`].sort())
  })
})

describe('Add to calendar (#238)', () => {
  const event = 'gmail:ada@example.org:o:0123456789abcdef0123456789abcdef'
  const ics = Buffer.from('BEGIN:VCALENDAR\r\nMETHOD:PUBLISH\r\nEND:VCALENDAR\r\n')
  it('fetches the event’s PUBLISH copy from the service and hands it to the system’s calendar app, owner-only', async () => {
    const { asked, fetcher } = serving(ics)
    const opened = []
    const dir = tmp()
    const opener = createOpener({ service: () => 'http://127.0.0.1:5198', openPath: async p => (opened.push(p), ''), fetcher, tmp: dir })
    expect(await opener.openCalendar(event)).toEqual({ ok: true })
    expect(asked).toEqual([`http://127.0.0.1:5198/api/organised/${encodeURIComponent(event)}/calendar`])
    expect(opened).toHaveLength(1)
    expect(opened[0].endsWith('/event.ics')).toBe(true)
    expect(opened[0].startsWith(dir)).toBe(true)
    expect(readFileSync(opened[0])).toEqual(ics)
    expect(statSync(opened[0]).mode & 0o777).toBe(0o600)
  })
  it('an invitation answered yes or maybe (#289): its own copy, by its event, from the service the same way', async () => {
    const { asked, fetcher } = serving(ics)
    const opened = []
    const opener = createOpener({ service: () => 'http://127.0.0.1:5198', openPath: async p => (opened.push(p), ''), fetcher, tmp: tmp() })
    const answered = 'imap:ada@example.org:i:0123456789abcdef0123456789abcdef'
    expect(await opener.openCalendar(answered)).toEqual({ ok: true })
    expect(asked).toEqual([`http://127.0.0.1:5198/api/answered/${encodeURIComponent(answered)}/calendar`])
    expect(readFileSync(opened[0])).toEqual(ics)
  })
  it('hands over nothing but an iCalendar, for an event id alone, and says why in words', async () => {
    const opened = []
    const openPath = async p => (opened.push(p), '')
    const dir = tmp()
    const web = createOpener({ service: () => 'http://x', openPath, fetcher: serving(Buffer.from('<html><script>')).fetcher, tmp: dir })
    expect(await web.openCalendar(event)).toEqual({ error: 'Mail couldn’t make the event for your calendar.' })
    const any = createOpener({ service: () => 'http://x', openPath, fetcher: serving(ics).fetcher, tmp: dir })
    for (const id of ['gmail:ada@example.org:m:123', 'gmail:ada@example.org:x:0123456789abcdef0123456789abcdef', 'gmail:ada@example.org:i:0123', '../../etc', '', 42]) expect((await any.openCalendar(id)).error).toBe('Mail couldn’t find that event.')
    const gone = createOpener({ service: () => 'http://x', openPath, fetcher: serving(Buffer.from(''), 404).fetcher, tmp: dir })
    expect(await gone.openCalendar(event)).toEqual({ error: 'This event is no longer in Mail.' })
    expect(opened).toEqual([])
    const noApp = createOpener({ service: () => 'http://x', openPath: async () => 'No application', fetcher: serving(ics).fetcher, tmp: dir })
    expect((await noApp.openCalendar(event)).error).toMatch(/^No calendar app on this computer/)
  })
})
