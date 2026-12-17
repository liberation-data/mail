// Screenshots of the prototype in a headless Chrome, for review and the PR.
//   node scripts/shots.mjs [outDir]    (dev server on :5199, or MAIL_URL=http://localhost:5201/; CHROME=/path to override)
import puppeteer from 'puppeteer-core'
import { mkdirSync, mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'

const out = process.argv[2] ?? 'shots'
mkdirSync(out, { recursive: true })
const profile = mkdtempSync(join(tmpdir(), 'mail-shots-'))
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME ?? '/usr/bin/google-chrome-stable',
  headless: true,
  userDataDir: profile,
  args: ['--no-first-run', '--no-default-browser-check', '--hide-scrollbars'],
})
const errors = []
try {
  const page = await browser.newPage()
  page.on('pageerror', e => errors.push(String(e)))
  page.on('console', m => m.type() === 'error' && errors.push(m.text()))
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 2 })
  const shot = async name => page.screenshot({ path: join(out, `${name}.png`) })
  const go = async (scheme = 'light') => {
    await page.emulateMediaFeatures([{ name: 'prefers-color-scheme', value: scheme }])
    await page.goto(process.env.MAIL_URL ?? 'http://localhost:5199/', { waitUntil: 'networkidle0' })
    await page.waitForSelector('.row')
  }

  await go('light')
  await shot('1-inbox-light')

  const find = async q => {
    await page.focus('input[aria-label="Search mail"]')
    await page.keyboard.press('Escape')
    await page.type('input[aria-label="Search mail"]', q)
    await new Promise(r => setTimeout(r, 300))
  }
  const scope = async label => {
    for (const b of await page.$$('.list-title [role="radio"], .list-title button')) {
      if ((await b.evaluate(e => e.textContent ?? ''))?.startsWith(label)) { await b.click(); break }
    }
    await new Promise(r => setTimeout(r, 300))
  }

  // Plain-English search, in place: All, then Media filling the reading pane.
  await find('photos of nature')
  await shot('2-search-nature-all')
  await scope('Media')
  await shot('3-search-nature-media')

  // A question gets an answer above the results; messages show the passage that matched.
  await find('where are we meeting saturday?')
  await shot('3b-question-answer')
  await find('retries')
  await scope('Messages')
  await shot('3c-messages-passage')

  // A trackpad swipe: sideways wheel events, as a two-finger swipe sends them, held part way and then past half.
  await go('light')
  const swipe = (id, steps) =>
    page.evaluate(async (id, steps) => {
      const row = document.querySelector(`#row-${id} .swipe`)
      for (let i = 0; i < steps; i++) {
        row.dispatchEvent(new WheelEvent('wheel', { deltaX: 12, bubbles: true, cancelable: true }))
        await new Promise(r => setTimeout(r, 16))
      }
    }, id, steps)
  await swipe('t-falls', 7)
  await shot('4-swipe-short')
  await new Promise(r => setTimeout(r, 400))
  await page.click('#row-t-banksia')
  await new Promise(r => setTimeout(r, 300))
  await swipe('t-falls', 22)
  await shot('5-swipe-latched')
  await new Promise(r => setTimeout(r, 900))
  await shot('6-after-trash-undo-toast')

  // Dark, and Media from the sidebar.
  await go('dark')
  await shot('7-inbox-dark')
  for (const b of await page.$$('.mail-side button, .mail-side [role="option"], .mail-side li')) {
    if ((await b.evaluate(e => e.textContent ?? '')).trim().startsWith('Media')) { await b.click(); break }
  }
  await new Promise(r => setTimeout(r, 400))
  await shot('8-media-dark')
  await page.click('.tile')
  await new Promise(r => setTimeout(r, 300))
  await shot('8b-media-opened')

  // A long thread with a summary, then a drafted reply.
  await go('light')
  await page.click('#row-t-agent')
  await new Promise(r => setTimeout(r, 200))
  await shot('9-thread-summary')
  const reply = await page.$$('button')
  for (const b of reply) if ((await b.evaluate(e => e.textContent)) === 'Reply') { await b.click(); break }
  await new Promise(r => setTimeout(r, 400))
  for (const b of await page.$$('button')) if ((await b.evaluate(e => e.textContent))?.includes('Draft a reply')) { await b.click(); break }
  await new Promise(r => setTimeout(r, 1500))
  await shot('10-compose-draft')

  // HTML mail in its sandboxed frame, web pictures held back until Load images.
  await go('light')
  for (const b of await page.$$('.mail-side [role="option"], .mail-side button, .mail-side li')) {
    if ((await b.evaluate(e => e.textContent ?? '')).trim().startsWith('Quiet')) { await b.click(); break }
  }
  await new Promise(r => setTimeout(r, 300))
  await page.click('#row-t-rail')
  await page.waitForSelector('iframe.mail-html')
  await new Promise(r => setTimeout(r, 500))
  await shot('12-html-mail')

  // A person's page.
  await go('light')
  await page.click('#row-t-banksia')
  for (const b of await page.$$('.reader-people button')) { await b.click(); break }
  await new Promise(r => setTimeout(r, 400))
  await shot('11-person')
} finally {
  await browser.close()
  rmSync(profile, { recursive: true, force: true })
}
if (errors.length) {
  console.error('Page errors:\n' + errors.join('\n'))
  process.exitCode = 1
}
console.log(`Screenshots in ${out}`)
