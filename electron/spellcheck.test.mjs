// Spellcheck with the app's own dictionaries (spellcheck.cjs): the copying and the download URL without Electron, then
// Electron itself (on Linux on an Xvfb screen of its own, xvfb-run.mjs, so no window reaches the person's; skipped on
// a Mac, which uses the system's spellchecker) with every request it makes through a proxy of the test's own: none may
// go out, every bundled language loads without a download, and a misspelling gets a suggestion from the bundled
// dictionary.
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import * as fs from 'node:fs'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { afterAll, describe, expect, it } from 'vitest'
import { COMMIT, DICTIONARIES, REPO } from '../scripts/dictionaries.mjs'
import { XVFB_RUN } from './xvfb-run.mjs'

const require = createRequire(import.meta.url)
const spellcheck = require('./spellcheck.cjs')
const bundled = join(import.meta.dirname, 'dictionaries')
const temps = []
const temp = () => {
  const dir = mkdtempSync(join(tmpdir(), 'mail-spellcheck-'))
  temps.push(dir)
  return dir
}
afterAll(() => temps.forEach(dir => rmSync(dir, { recursive: true, force: true })))

describe('spellcheck: the bundled dictionaries', () => {
  it('ships each dictionary scripts/dictionaries.mjs names, with its README, as SHA256SUMS lists them', () => {
    expect(spellcheck.bdicFiles(bundled)).toEqual(DICTIONARIES.map(d => d.file).sort())
    for (const { readme } of DICTIONARIES) expect(existsSync(join(bundled, readme)), readme).toBe(true)
    const sums = readFileSync(join(bundled, 'SHA256SUMS'), 'utf8').trim().split('\n').map(line => line.split(/\s+/))
    expect(sums.map(([, name]) => name).sort()).toEqual(readdirSync(bundled).filter(n => n !== 'SHA256SUMS').sort())
    for (const [sum, name] of sums) expect(createHash('sha256').update(readFileSync(join(bundled, name))).digest('hex'), name).toBe(sum)
  })

  it('says, beside the dictionaries the app ships, where their source is (LGPL and MPL ask it)', () => {
    const source = readFileSync(join(bundled, 'SOURCE'), 'utf8')
    expect(source).toContain(`${REPO}/+/${COMMIT}`)
  })

  it('names a language by its file, as Electron does', () => {
    expect(spellcheck.languageOf('en-US-10-2.bdic')).toBe('en-US')
    expect(spellcheck.languageOf('de-DE-3-0.bdic')).toBe('de-DE')
  })

  it('points the download URL at the bundled folder, a file: URL ending in a slash: never a remote one', () => {
    const url = spellcheck.downloadURL(bundled)
    expect(url.startsWith('file:///')).toBe(true)
    expect(url.endsWith('/dictionaries/')).toBe(true)
    expect(spellcheck.downloadURL(`${bundled}/`)).toBe(url)
  })

  it('reads the packaged copy from resources/dictionaries', () => {
    expect(spellcheck.bundledDir({ packaged: true, resourcesPath: '/opt/app/resources' })).toBe(join('/opt/app/resources', 'dictionaries'))
    expect(spellcheck.bundledDir({ packaged: false })).toBe(bundled)
  })
})

describe('spellcheck: copying them into the profile', () => {
  const source = () => {
    const from = temp()
    writeFileSync(join(from, 'en-US-10-2.bdic'), 'en-us words')
    writeFileSync(join(from, 'fr-FR-3-0.bdic'), 'mots')
    writeFileSync(join(from, 'README_en_US.txt'), 'not a dictionary')
    return from
  }

  it('copies each .bdic into Dictionaries, and nothing else', () => {
    const from = source()
    const userData = temp()
    expect(spellcheck.seedDictionaries(from, userData)).toEqual(['en-US-10-2.bdic', 'fr-FR-3-0.bdic'])
    expect(readdirSync(join(userData, 'Dictionaries')).sort()).toEqual(['en-US-10-2.bdic', 'fr-FR-3-0.bdic'])
    expect(readFileSync(join(userData, 'Dictionaries', 'en-US-10-2.bdic'), 'utf8')).toBe('en-us words')
  })

  it('leaves one already there alone, and replaces one cut short', () => {
    const from = source()
    const userData = temp()
    spellcheck.seedDictionaries(from, userData)
    writeFileSync(join(userData, 'Dictionaries', 'fr-FR-3-0.bdic'), 'mo')
    expect(spellcheck.seedDictionaries(from, userData)).toEqual(['fr-FR-3-0.bdic'])
    expect(readFileSync(join(userData, 'Dictionaries', 'fr-FR-3-0.bdic'), 'utf8')).toBe('mots')
    expect(spellcheck.seedDictionaries(from, userData)).toEqual([])
    expect(readdirSync(join(userData, 'Dictionaries')).filter(n => n.endsWith('.tmp'))).toEqual([])
  })

  it('replaces one of the right size but other words (an older or damaged copy)', () => {
    const from = source()
    const userData = temp()
    spellcheck.seedDictionaries(from, userData)
    writeFileSync(join(userData, 'Dictionaries', 'fr-FR-3-0.bdic'), 'mot!')
    expect(spellcheck.seedDictionaries(from, userData)).toEqual(['fr-FR-3-0.bdic'])
    expect(readFileSync(join(userData, 'Dictionaries', 'fr-FR-3-0.bdic'), 'utf8')).toBe('mots')
  })

  it('leaves no half-written temp file when a copy fails (a full disk)', () => {
    const from = source()
    const userData = temp()
    const full = { ...fs, copyFileSync: (_from, to) => {
      fs.writeFileSync(to, 'e')
      throw Object.assign(new Error('ENOSPC: no space left on device'), { code: 'ENOSPC' })
    } }
    expect(() => spellcheck.seedDictionaries(from, userData, full)).toThrow(/ENOSPC/)
    expect(readdirSync(join(userData, 'Dictionaries'))).toEqual([])
  })

  it('removes temp files a killed run left in Dictionaries (another pid), and only those', () => {
    const from = source()
    const userData = temp()
    spellcheck.seedDictionaries(from, userData)
    const dir = join(userData, 'Dictionaries')
    writeFileSync(join(dir, 'fr-FR-3-0.bdic.4242.tmp'), 'half')
    writeFileSync(join(dir, 'other.txt'), 'mine')
    spellcheck.seedDictionaries(from, userData)
    expect(readdirSync(dir).sort()).toEqual(['en-US-10-2.bdic', 'fr-FR-3-0.bdic', 'other.txt'])
  })

  it('does nothing on a Mac, or with no bundled folder', () => {
    const userData = temp()
    expect(spellcheck.prepare({ platform: 'darwin', packaged: false, userData })).toEqual({ from: null, copied: [], languages: [] })
    expect(existsSync(join(userData, 'Dictionaries'))).toBe(false)
    expect(spellcheck.seedDictionaries(join(userData, 'none'), userData)).toEqual([])
    expect(existsSync(join(userData, 'Dictionaries'))).toBe(false)
  })

  it('copies the real ones off a Mac, and names their languages', () => {
    const userData = temp()
    const done = spellcheck.prepare({ platform: 'linux', packaged: false, userData })
    expect(done.from).toBe(bundled)
    expect(done.languages).toEqual(DICTIONARIES.map(d => spellcheck.languageOf(d.file)).sort())
    for (const { file } of DICTIONARIES) expect(statSync(join(userData, 'Dictionaries', file)).size).toBe(statSync(join(bundled, file)).size)
  })
})

describe('spellcheck: the session', () => {
  const fake = () => {
    const handlers = {}
    return { url: null, handlers, setSpellCheckerDictionaryDownloadURL(u) { this.url = u }, on(name, fn) { handlers[name] = fn } }
  }

  it('points the download URL at the bundled folder, keeps what Chromium does per language, and logs a failure', () => {
    const session = fake()
    const lines = []
    const status = spellcheck.useBundled(session, { from: bundled, log: line => lines.push(line) })
    expect(session.url).toBe(spellcheck.downloadURL(bundled))
    session.handlers['spellcheck-dictionary-initialized']({}, 'en-US')
    session.handlers['spellcheck-dictionary-download-begin']({}, 'es')
    session.handlers['spellcheck-dictionary-download-failure']({}, 'es')
    expect(status).toEqual({ initialized: ['en-US'], downloads: ['es'], failures: ['es'] })
    expect(lines).toHaveLength(1)
    expect(lines[0]).toContain('es')
  })

  it('leaves the session alone when there is no bundled folder (a Mac)', () => {
    const session = fake()
    expect(spellcheck.useBundled(session, { from: null })).toEqual({ initialized: [], downloads: [], failures: [] })
    expect(session.url).toBe(null)
    expect(session.handlers).toEqual({})
  })
})

// The app's part, in Electron: spellcheck.cjs as main.cjs uses it, in a window as compose's editor has (spellcheck on).
const FIXTURE = `
const { app, BrowserWindow, session } = require('electron');
const fs = require('fs');
const http = require('http');
const spellcheck = require(process.env.SPELLCHECK_MODULE);
const seen = [];
// Every request the browser process makes, dictionary downloads included, goes through this proxy, which answers none.
const proxy = http.createServer((req, res) => { seen.push(req.method + ' ' + req.url); res.statusCode = 502; res.end(); });
proxy.on('connect', (req, socket) => { seen.push('CONNECT ' + req.url); socket.destroy(); });
proxy.listen(Number(process.env.SPELLCHECK_PROXY_PORT), '127.0.0.1');
app.commandLine.appendSwitch('proxy-server', 'http://127.0.0.1:' + process.env.SPELLCHECK_PROXY_PORT);
app.setPath('userData', process.env.SPELLCHECK_USER_DATA);
const bundled = process.env.SPELLCHECK_BUNDLED === '1';
const prepared = bundled ? spellcheck.prepare({ packaged: false, userData: app.getPath('userData') }) : { from: null };
const sleep = ms => new Promise(r => setTimeout(r, ms));
app.whenReady().then(async () => {
  const s = session.defaultSession;
  const status = bundled ? spellcheck.useBundled(s, { from: prepared.from }) : { initialized: [], downloads: [], failures: [] };
  if (!bundled) {
    s.on('spellcheck-dictionary-download-begin', (_e, l) => status.downloads.push(l));
    s.on('spellcheck-dictionary-download-failure', (_e, l) => status.failures.push(l));
  }
  const languages = JSON.parse(process.env.SPELLCHECK_LANGUAGES);
  s.setSpellCheckerLanguages(languages);
  const win = new BrowserWindow({ show: false, webPreferences: { spellcheck: true, nodeIntegration: true, contextIsolation: false, sandbox: false } });
  await win.loadURL('data:text/html,<div contenteditable spellcheck="true">helo</div>');
  // As Electron names them (nl-NL is nl, sv-SE sv), which is how its events name them too.
  const named = s.getSpellCheckerLanguages();
  const done = () => named.every(l => status.initialized.includes(l) || status.failures.includes(l));
  for (let i = 0; i < 80 && !done(); i++) await sleep(250);
  const words = JSON.parse(process.env.SPELLCHECK_WORDS);
  const checked = {};
  for (const word of words) {
    let r = null;
    for (let i = 0; i < 40; i++) {
      r = await win.webContents.executeJavaScript('(() => { const { webFrame } = require("electron"); return { misspelled: webFrame.isWordMisspelled(' + JSON.stringify(word) + '), suggestions: webFrame.getWordSuggestions(' + JSON.stringify(word) + ') }; })()');
      if (r.misspelled) break;
      await sleep(250);
    }
    checked[word] = r;
  }
  await sleep(1000);
  fs.writeFileSync(process.env.SPELLCHECK_RESULT, JSON.stringify({ status, seen, languages: s.getSpellCheckerLanguages(), checked, dictionaries: fs.readdirSync(app.getPath('userData') + '/Dictionaries').sort() }));
  app.quit();
});
`

const linux = process.platform === 'linux'
const canRun = process.platform !== 'darwin' && (!linux || spawnSync('which', ['Xvfb']).status === 0)

async function runElectron({ bundled: useBundled, languages, words }) {
  const dir = temp()
  const main = join(dir, 'main.cjs')
  writeFileSync(main, FIXTURE)
  const result = join(dir, 'result.json')
  const userData = join(dir, 'user-data')
  mkdirSync(userData)
  const electron = require('electron')
  const port = await require('./service.cjs').freePort()
  const env = {
    ...process.env,
    SPELLCHECK_MODULE: require.resolve('./spellcheck.cjs'),
    SPELLCHECK_PROXY_PORT: String(port),
    SPELLCHECK_USER_DATA: userData,
    SPELLCHECK_BUNDLED: useBundled ? '1' : '0',
    SPELLCHECK_LANGUAGES: JSON.stringify(languages),
    SPELLCHECK_WORDS: JSON.stringify(words),
    SPELLCHECK_RESULT: result,
    ELECTRON_ENABLE_LOGGING: '0',
  }
  delete env.ELECTRON_RUN_AS_NODE
  const [command, args] = linux ? [process.execPath, [XVFB_RUN, electron, '--ozone-platform=x11', main]] : [electron, [main]]
  return new Promise((resolve, reject) => {
    const child = spawn(command, args, { env, stdio: ['ignore', 'ignore', 'pipe'] })
    let stderr = ''
    child.stderr.on('data', chunk => (stderr += chunk))
    const timer = setTimeout(() => child.kill('SIGKILL'), 90000)
    child.on('exit', code => {
      clearTimeout(timer)
      if (!existsSync(result)) return reject(new Error(`Electron exited (${code}) with no result:\n${stderr.slice(-4000)}`))
      resolve(JSON.parse(readFileSync(result, 'utf8')))
    })
  })
}

describe.skipIf(!canRun)('spellcheck in Electron, with nothing downloaded', () => {
  it('loads every bundled language from the profile, makes no request, and suggests from the bundled dictionary', async () => {
    const languages = DICTIONARIES.map(d => spellcheck.languageOf(d.file))
    // Electron checks a word against every language set, so each one is tried alone below; here, all load at once.
    const all = await runElectron({ bundled: true, languages: [...languages, 'es'], words: [] })
    expect(all.seen).toEqual([])
    expect(all.status.downloads).toEqual(['es']) // not shipped: asked of the bundled folder, failed on this computer
    expect(all.status.failures).toEqual(['es'])
    expect(all.languages).toHaveLength(languages.length + 1)
    expect([...all.status.initialized].sort()).toEqual(all.languages.filter(l => l !== 'es').sort())
    expect(all.dictionaries).toEqual(DICTIONARIES.map(d => d.file).sort())

    const english = await runElectron({ bundled: true, languages: ['en-US'], words: ['wrold', 'recieve'] })
    expect(english.seen).toEqual([])
    expect(english.status.downloads).toEqual([])
    expect(english.checked.wrold.misspelled).toBe(true)
    expect(english.checked.wrold.suggestions).toContain('world')
    expect(english.checked.recieve.suggestions).toContain('receive')

    const german = await runElectron({ bundled: true, languages: ['de-DE'], words: ['Fahrad'] })
    expect(german.seen).toEqual([])
    expect(german.checked.Fahrad.suggestions).toContain('Fahrrad')
  }, 300000)

  // The proxy sees a download when there is one, so the empty lists above mean something. It answers none: nothing
  // leaves the computer here either.
  it('sees Electron go to Google for a dictionary when the app does nothing about it', async () => {
    const plain = await runElectron({ bundled: false, languages: ['en-US'], words: [] })
    expect(plain.status.downloads).toEqual(['en-US'])
    expect(plain.seen.some(line => /^CONNECT [^ ]*\.(gvt1|google|googleapis)\.com:443$/.test(line))).toBe(true)
  }, 120000)
})
