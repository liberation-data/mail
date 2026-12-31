import { afterEach, describe, expect, it, vi } from 'vitest'
import fs, { chmodSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, renameSync, rmSync, statSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import openFile from './open-file.cjs'
const { createOpener, safeName, validId, keptNote, OPENING_MS, PREFIX } = openFile

const scratch = []
const tmp = () => {
  const d = mkdtempSync(join(tmpdir(), 'mail-open-test-'))
  scratch.push(d)
  return d
}
afterEach(() => {
  vi.restoreAllMocks()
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
    expect(statSync(opened[0]).mode & 0o777).toBe(0o400)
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

  /** An opener keeping changed files in [downloads], and the paths it handed over. */
  const openerIn = (dir, downloads, more = {}) => {
    const opened = []
    return { opened, opener: createOpener({ service: () => 'http://x', openPath: async p => (opened.push(p), ''), fetcher: serving(Buffer.from('x')).fetcher, tmp: dir, keepIn: () => downloads, ...more }) }
  }
  /** As an app that doesn't mind a file's being read-only writes over it. */
  const change = (file, words) => {
    chmodSync(file, 0o600)
    writeFileSync(file, words)
  }

  it('removes what it opened as Mail quits, but what an app is at work on (#819)', async () => {
    const dir = tmp()
    const { opened, opener } = openerIn(dir, tmp())
    opener.forget()
    for (const name of ['a.pdf', 'b.odt', 'c.txt']) await opener.open('id', name)
    // An office app's lock beside the second.
    const lock = join(dirname(opened[1]), '.~lock.b.odt#')
    writeFileSync(lock, '')
    change(opened[2], 'my own words')
    opener.forget()
    expect(opened.map(p => existsSync(p))).toEqual([false, true, true])
    expect(existsSync(dirname(opened[0]))).toBe(false)
    // The app has done with it: gone the next time.
    rmSync(lock)
    opener.forget()
    expect(opened.map(p => existsSync(p))).toEqual([false, false, true])
    rmSync(dirname(opened[2]), { recursive: true })
    opener.forget()
    expect(readdirSync(dir)).toEqual([])
    // And Open still works after that.
    expect(await opener.open('id', 'd.pdf')).toEqual({ ok: true })
    expect(readFileSync(opened[3], 'utf8')).toBe('x')
  })

  it('keeps a file changed all the same in Downloads as Mail quits, once for each change, over nothing there', async () => {
    const dir = tmp()
    const downloads = join(tmp(), 'Downloads')
    const { opened, opener } = openerIn(dir, downloads)
    for (const name of ['Plan.odt', 'b.pdf']) await opener.open('id', name)
    mkdirSync(downloads)
    writeFileSync(join(downloads, 'Plan.odt'), 'theirs')
    change(opened[0], 'my own words')
    // Its app's lock is no one's work; what it saved beside the file is.
    writeFileSync(join(dirname(opened[0]), '.~lock.Plan.odt#'), '')
    writeFileSync(join(dirname(opened[0]), 'Plan 2.odt'), 'a second go')
    opener.forget()
    expect(opener.keepChanged().sort()).toEqual(['Plan (1).odt', 'Plan 2.odt'])
    expect(readFileSync(join(downloads, 'Plan.odt'), 'utf8')).toBe('theirs')
    expect(readFileSync(join(downloads, 'Plan (1).odt'), 'utf8')).toBe('my own words')
    expect(statSync(join(downloads, 'Plan (1).odt')).mode & 0o777).toBe(0o600)
    expect(opener.keepChanged()).toEqual([])
    // Written again after that, with Mail closed: the next start keeps that too, then removes the folder.
    writeFileSync(opened[0], 'more of my own words')
    expect(openerIn(dir, downloads).opener.clean()).toEqual(['Plan (2).odt'])
    expect(readFileSync(join(downloads, 'Plan (2).odt'), 'utf8')).toBe('more of my own words')
    expect(readdirSync(dir)).toEqual([])
  })

  it('keeps one at the next start when Mail was stopped before it could, and never deletes one it can’t keep', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    for (const name of ['a.odt', 'b.odt', 'c.odt']) await opener.open('id', name)
    change(opened[0], 'one')
    change(opened[1], 'two')
    // Downloads can't be had: a file is in its place.
    const none = join(tmp(), 'none')
    writeFileSync(none, '')
    expect(openerIn(dir, none).opener.clean()).toEqual([])
    // The one not changed goes all the same.
    expect(opened.map(p => existsSync(p))).toEqual([true, true, false])
    expect(openerIn(dir, downloads).opener.clean().sort()).toEqual(['a.odt', 'b.odt'])
    expect(readdirSync(dir)).toEqual([])
  })

  it('of an older Mail’s copies, which it didn’t note, removes what is the mail’s own still and keeps the rest', () => {
    const dir = tmp()
    const downloads = tmp()
    const files = tmp()
    mkdirSync(join(files, 'aa'))
    writeFileSync(join(files, 'aa', '1'), 'as it was sent')
    const older = (folder, name, words) => {
      const into = join(dir, `${PREFIX}old`, folder)
      mkdirSync(into, { recursive: true })
      writeFileSync(join(into, name), words)
    }
    older('f-1', 'unedited.odt', 'as it was sent')
    // Edited, one to the same length; and one the mail holds no more.
    older('f-2', 'edited.odt', 'as it was sent, and more')
    older('f-3', 'same length.odt', 'as it was SENT')
    older('f-4', 'gone.pdf', 'from mail deleted since')
    older('f-4', '.~lock.gone.pdf#', 'lock')
    older('e-1', 'event.ics', 'BEGIN:VCALENDAR')
    expect(openerIn(dir, downloads, { mailFiles: () => [files, join(files, 'none')] }).opener.clean().sort()).toEqual(['edited.odt', 'gone.pdf', 'same length.odt'])
    expect(readdirSync(downloads).sort()).toEqual(['edited.odt', 'gone.pdf', 'same length.odt'])
    expect(readFileSync(join(downloads, 'edited.odt'), 'utf8')).toBe('as it was sent, and more')
    expect(readdirSync(dir)).toEqual([])
  })

  it('keeps a file renamed in its folder, and a folder an app saved there', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    for (const name of ['a.odt', 'b.txt', 'c.pdf']) await opener.open('id', name)
    renameSync(opened[0], join(dirname(opened[0]), 'mine.odt'))
    const saved = join(dirname(opened[1]), 'b.pages')
    mkdirSync(join(saved, 'Data'), { recursive: true })
    writeFileSync(join(saved, 'Data', '1'), 'my own words')
    writeFileSync(join(dirname(opened[2]), '.~lock.c.pdf#'), '')
    opener.forget()
    expect(opener.keepChanged().sort()).toEqual(['b.pages', 'mine.odt'])
    expect(opener.keepChanged()).toEqual([])
    writeFileSync(join(saved, 'Data', '1'), 'and more')
    expect(openerIn(dir, downloads).opener.clean()).toEqual(['b (1).pages'])
    expect(readFileSync(join(downloads, 'b.pages', 'Data', '1'), 'utf8')).toBe('my own words')
    expect(readFileSync(join(downloads, 'b (1).pages', 'Data', '1'), 'utf8')).toBe('and more')
    expect(readdirSync(dir)).toEqual([])
  })

  it('keeps a folder with its links, and deletes one that can’t be written in', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    await opener.open('id', 'a.zip')
    // As an archive's app unpacks it beside it.
    const unpacked = join(dirname(opened[0]), 'a')
    mkdirSync(join(unpacked, 'v1'), { recursive: true })
    writeFileSync(join(unpacked, 'v1', '1'), 'my own words')
    symlinkSync('v1', join(unpacked, 'latest'))
    chmodSync(join(unpacked, 'v1'), 0o500)
    try {
      expect(openerIn(dir, downloads).opener.clean()).toEqual(['a'])
      expect(readFileSync(join(downloads, 'a', 'latest', '1'), 'utf8')).toBe('my own words')
      expect(readdirSync(dir)).toEqual([])
    } finally {
      if (existsSync(unpacked)) chmodSync(join(unpacked, 'v1'), 0o700)
    }
  })

  it('keeps a changed file once, whatever its note holds, and says why it can’t', async () => {
    for (const note of ['5', 'null', '{"f-1":true}', '{"f-1":"x"}']) {
      const dir = tmp()
      const downloads = tmp()
      const into = join(dir, `${PREFIX}old`, 'f-1')
      mkdirSync(into, { recursive: true })
      writeFileSync(join(into, 'a.odt'), 'my own words')
      writeFileSync(join(dir, `${PREFIX}old`, 'opened.json'), note)
      // Downloads is a link to a disk that isn't there.
      const gone = join(tmp(), 'Downloads')
      symlinkSync(join(gone, '..', 'none', 'x'), gone)
      const log = vi.fn()
      expect(openerIn(dir, gone, { log }).opener.clean(), note).toEqual([])
      expect(log, note).toHaveBeenCalled()
      expect(openerIn(dir, downloads).opener.clean(), note).toEqual(['a.odt'])
      expect(readdirSync(dir), note).toEqual([])
    }
  })

  it('keeps a changed file whose opening could not be noted', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    await opener.open('id', 'a.odt')
    const noted = readFileSync(join(opener.folder(), 'opened.json'))
    await opener.open('id', 'b.odt')
    writeFileSync(join(opener.folder(), 'opened.json'), noted)
    change(opened[1], 'my own words')
    expect(openerIn(dir, downloads).opener.clean()).toEqual(['b.odt'])
    expect(readdirSync(dir)).toEqual([])
  })

  it('keeps a changed file once when its folder can’t be deleted yet, and deletes the others', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    for (const name of ['a.odt', 'b.odt']) await opener.open('id', name)
    change(opened[0], 'my own words')
    // Held open by its app, on Windows.
    const rm = fs.rmSync
    const held = vi.spyOn(fs, 'rmSync').mockImplementation((p, options) => {
      if (opened[0].startsWith(p)) throw Object.assign(new Error('held'), { code: 'EBUSY' })
      rm(p, options)
    })
    expect(openerIn(dir, downloads).opener.clean()).toEqual(['a.odt'])
    expect(opened.map(p => existsSync(p))).toEqual([true, false])
    expect(openerIn(dir, downloads).opener.clean()).toEqual([])
    held.mockRestore()
    expect(openerIn(dir, downloads).opener.clean()).toEqual([])
    expect(readdirSync(downloads)).toEqual(['a.odt'])
    expect(readdirSync(dir)).toEqual([])
  })

  it('leaves no half copy in Downloads when the disk is full, and keeps the file for the next start', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    await opener.open('id', 'a.odt')
    change(opened[0], 'my own words')
    const write = fs.writeFileSync
    const full = vi.spyOn(fs, 'writeFileSync').mockImplementation((p, bytes, options) => {
      if (!String(p).startsWith(downloads)) return write(p, bytes, options)
      write(p, 'my', options)
      throw Object.assign(new Error('full'), { code: 'ENOSPC' })
    })
    expect(opener.keepChanged()).toEqual([])
    expect(openerIn(dir, downloads).opener.clean()).toEqual([])
    expect(readdirSync(downloads)).toEqual([])
    full.mockRestore()
    expect(openerIn(dir, downloads).opener.clean()).toEqual(['a.odt'])
    expect(readFileSync(join(downloads, 'a.odt'), 'utf8')).toBe('my own words')
  })

  it('keeps the other changed files of a folder when one can’t be copied', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    await opener.open('id', 'b.odt')
    change(opened[0], 'my own words')
    // Before it by name, and too big to copy.
    const big = join(dirname(opened[0]), 'a.mov')
    writeFileSync(big, 'big')
    const read = fs.readFileSync
    vi.spyOn(fs, 'readFileSync').mockImplementation((p, options) => {
      if (p === big) throw Object.assign(new Error('too big'), { code: 'ERR_FS_FILE_TOO_LARGE' })
      return read(p, options)
    })
    expect(opener.keepChanged()).toEqual(['b.odt'])
    // Not again, and the one that couldn't be is still there.
    expect(openerIn(dir, downloads).opener.clean()).toEqual([])
    expect(readdirSync(downloads)).toEqual(['b.odt'])
    expect(existsSync(big)).toBe(true)
  })

  it('leaves nothing of a file it couldn’t write whole, which would be taken for a changed one', async () => {
    const dir = tmp()
    const downloads = tmp()
    const { opened, opener } = openerIn(dir, downloads)
    const write = fs.writeFileSync
    const full = vi.spyOn(fs, 'writeFileSync').mockImplementation((p, bytes, options) => {
      write(p, 'h', options)
      throw Object.assign(new Error('full'), { code: 'ENOSPC' })
    })
    await expect(opener.open('id', 'a.odt')).rejects.toThrow('full')
    full.mockRestore()
    expect(opened).toEqual([])
    expect(readdirSync(opener.folder())).toEqual([])
    expect(openerIn(dir, downloads).opener.clean()).toEqual([])
    expect(readdirSync(downloads)).toEqual([])
  })

  it('keeps a file on a disk that has no modes', async () => {
    const downloads = tmp()
    const { opened, opener } = openerIn(tmp(), downloads)
    await opener.open('id', 'a.odt')
    change(opened[0], 'my own words')
    const chmod = fs.chmodSync
    vi.spyOn(fs, 'chmodSync').mockImplementation((p, mode) => {
      if (String(p).startsWith(downloads)) throw Object.assign(new Error('no modes'), { code: 'EPERM' })
      chmod(p, mode)
    })
    expect(opener.keepChanged()).toEqual(['a.odt'])
    expect(readdirSync(downloads)).toEqual(['a.odt'])
  })

  it('takes none of an older Mail’s copies for changed as one of the mail’s files goes meanwhile', () => {
    const dir = tmp()
    const downloads = tmp()
    const files = tmp()
    for (const name of ['1', '2']) {
      writeFileSync(join(files, name), `file ${name}`)
      const into = join(dir, `${PREFIX}old`, `f-${name}`)
      mkdirSync(into, { recursive: true })
      writeFileSync(join(into, `${name}.pdf`), `file ${name}`)
    }
    writeFileSync(join(files, '.tmp-1'), '')
    const stat = fs.statSync
    vi.spyOn(fs, 'statSync').mockImplementation((p, options) => {
      if (String(p).endsWith('.tmp-1')) rmSync(p, { force: true })
      return stat(p, options)
    })
    expect(openerIn(dir, downloads, { mailFiles: () => [files] }).opener.clean()).toEqual([])
    expect(readdirSync(downloads)).toEqual([])
    expect(readdirSync(dir)).toEqual([])
  })

  it.each(['.a.txt.swp', '.a.txt.kate-swp'])('leaves a file whose editor may still give back what was written in it, for a week (#819): %s', async name => {
    const dir = tmp()
    const { opened, opener } = openerIn(dir, tmp())
    for (const file of ['a.txt', 'b.txt']) await opener.open('id', file)
    const swap = join(dirname(opened[0]), name)
    writeFileSync(swap, 'not saved yet')
    const written = statSync(swap).mtimeMs
    const day = 24 * 60 * 60_000
    expect(openerIn(dir, tmp(), { now: () => written + 6 * day }).opener.clean()).toEqual([])
    expect([swap, ...opened].map(p => existsSync(p))).toEqual([true, true, false])
    expect(openerIn(dir, tmp(), { now: () => written + 8 * day }).opener.clean()).toEqual([])
    expect(readdirSync(dir)).toEqual([])
  })

  const A = 'gmail:ada@example.org'
  const B = 'imap:bo@example.org'
  const fileOf = account => `${account}:m:1:a:2`

  it('removes the files of an account signed out of, a swap or lock file beside them or not, and none of another’s (#819)', async () => {
    const dir = tmp()
    const downloads = tmp()
    const swap = file => {
      const p = join(dirname(file), '.x.txt.swp')
      writeFileSync(p, 'not saved')
      return p
    }
    // From an earlier run, left for their swap files.
    const before = openerIn(dir, downloads)
    for (const account of [A, B]) await before.opener.open(fileOf(account), 'old.txt')
    const oldSwaps = before.opened.map(swap)
    const { opened, opener } = openerIn(dir, downloads)
    expect(opener.clean()).toEqual([])
    expect(before.opened.map(p => existsSync(p))).toEqual([true, true])
    await opener.open(fileOf(A), 'a.txt')
    await opener.open(fileOf(A), 'b.odt')
    await opener.open(fileOf(A), 'c.odt')
    await opener.open(fileOf(B), 'd.txt')
    await opener.open(fileOf(B), 'e.pdf')
    // On a message being written: the person's own, of no account.
    await opener.open('outgoing:0f0e0d0c-0b0a-4908-8706-050403020100', 'f.pdf')
    swap(opened[0])
    writeFileSync(join(dirname(opened[1]), '.~lock.b.odt#'), '')
    change(opened[2], 'my own words')
    const theirs = swap(opened[3])
    expect(opener.forgetAccount(A)).toEqual(['c.odt'])
    expect(readdirSync(downloads)).toEqual(['c.odt'])
    expect(readFileSync(join(downloads, 'c.odt'), 'utf8')).toBe('my own words')
    expect(opened.map(p => existsSync(p))).toEqual([false, false, false, true, true, true])
    expect(before.opened.map(p => existsSync(p))).toEqual([false, true])
    expect([theirs, ...oldSwaps].map(p => existsSync(p))).toEqual([true, false, true])
    // Then B's too, and Open still works after that.
    expect(opener.forgetAccount(B)).toEqual([])
    expect([...opened, ...before.opened].filter(p => existsSync(p))).toEqual([opened[5]])
    expect(await opener.open(fileOf(A), 'g.pdf')).toEqual({ ok: true })
    expect(readFileSync(opened[6], 'utf8')).toBe('x')
  })

  it('knows this run’s files without the note, and leaves an earlier one’s that nothing says whose they are', async () => {
    const dir = tmp()
    const older = openerIn(dir, tmp())
    const { opened, opener } = openerIn(dir, tmp())
    for (const o of [older.opener, opener]) await o.open(fileOf(A), 'a.pdf')
    for (const p of [older.opened[0], opened[0]]) rmSync(join(dirname(dirname(p)), 'opened.json'))
    expect(opener.forgetAccount(A)).toEqual([])
    expect([older.opened[0], opened[0]].map(p => existsSync(p))).toEqual([true, false])
  })

  it('at the next start after a sign-out was cut off, removes that account’s with a swap file beside them too', async () => {
    const dir = tmp()
    const { opened, opener } = openerIn(dir, tmp())
    for (const account of [A, B]) {
      await opener.open(fileOf(account), 'a.txt')
      writeFileSync(join(dirname(opened.at(-1)), '.a.txt.swp'), 'not saved')
    }
    expect(openerIn(dir, tmp()).opener.clean({ signedOut: [A] })).toEqual([])
    expect(opened.map(p => existsSync(p))).toEqual([false, true])
  })

  it('leaves a changed file where it is when a sign-out can’t keep it', async () => {
    const dir = tmp()
    const none = join(tmp(), 'none')
    writeFileSync(none, '')
    const { opened, opener } = openerIn(dir, none)
    for (const name of ['a.odt', 'b.odt']) await opener.open(fileOf(A), name)
    change(opened[0], 'my own words')
    expect(opener.forgetAccount(A)).toEqual([])
    expect(opened.map(p => existsSync(p))).toEqual([true, false])
    expect(openerIn(dir, tmp()).opener.clean()).toEqual(['a.odt'])
  })

  it('gives the names of the files kept once, through a restart', () => {
    const file = join(tmp(), 'kept-files')
    keptNote(file).add([])
    expect(existsSync(file)).toBe(false)
    keptNote(file).add(['a.odt'])
    keptNote(file).add(['b.odt'])
    expect(keptNote(file).take()).toEqual(['a.odt', 'b.odt'])
    expect(keptNote(file).take()).toEqual([])
  })

  it('as Mail quits, leaves a file only just opened, which its app may not have read yet', async () => {
    let at = 1_000_000
    const opened = []
    const opener = createOpener({ service: () => 'http://x', openPath: async p => (opened.push(p), ''), fetcher: serving(Buffer.from('x')).fetcher, tmp: tmp(), now: () => at })
    await opener.open('id', 'a.pdf')
    at += OPENING_MS
    await opener.open('id', 'b.pdf')
    opener.forget({ settled: OPENING_MS })
    expect(opened.map(p => existsSync(p))).toEqual([false, true])
  })

  it('clears what earlier runs left at start, never this run’s, a link or another name', async () => {
    const dir = tmp()
    const files = tmp()
    writeFileSync(join(files, '1'), 'x')
    const opener = createOpener({ service: () => 'http://x', openPath: async () => '', fetcher: serving(Buffer.from('x')).fetcher, tmp: dir, mailFiles: () => [files] })
    await opener.open('id', 'a.pdf')
    const earlier = join(dir, `${PREFIX}old`)
    mkdirSync(join(earlier, 'f-1'), { recursive: true })
    writeFileSync(join(earlier, 'f-1', 'a.pdf'), 'x', { mode: 0o400 })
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
    expect(statSync(opened[0]).mode & 0o777).toBe(0o400)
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
