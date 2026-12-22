// The website's screenshots (liberation-data.com/mail), from the prototype's made-up mail, drawn as the Linux desktop
// app draws its window: the menu bar is the window's frame, with its controls at the end, and the main window has no
// title bar of its own. In a plain browser tab the page draws a desktop instead, a menu bar above a framed window.
//   npx vite --port 5226 & node scripts/site-shots.mjs <outDir>    (MAIL_URL to point elsewhere)
import puppeteer from 'puppeteer-core'
import { mkdirSync } from 'node:fs'
import { join } from 'node:path'
import { makeRunFolder, removeAtExit, useAsTemp } from '../electron/test-temp.mjs'

const out = process.argv[2] ?? 'site-shots'
mkdirSync(out, { recursive: true })
// Chrome's profile, and its own temp files, in a run folder of this script's (electron/test-temp.mjs): removed as it
// exits, done or failed or stopped, and by a later run if it was killed.
const run = makeRunFolder('shots')
useAsTemp(run)
removeAtExit(run)
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME ?? '/usr/bin/google-chrome-stable',
  headless: true,
  userDataDir: join(run, 'profile'),
  args: ['--no-first-run', '--no-default-browser-check', '--hide-scrollbars'],
})
const errors = []
try {
  const page = await browser.newPage()
  page.on('pageerror', e => errors.push(String(e)))
  // The desktop app's window, as its preload gives it, minus the parts that talk to Electron.
  await page.evaluateOnNewDocument(() => {
    const state = { focused: true, zoomed: true, fullScreen: false }
    window.mailNative = {
      platform: 'linux',
      window: { minimize() {}, zoom() {}, close() {}, state: () => state, onState: () => () => {} },
    }
  })
  await page.setViewport({ width: 1440, height: 900, deviceScaleFactor: 2 })
  const pause = ms => new Promise(r => setTimeout(r, ms))
  // The pointer off to the side first, so nothing it last touched shows as hovered.
  const shot = async name => {
    await page.mouse.move(1439, 899)
    await pause(200)
    await page.screenshot({ path: join(out, `${name}.png`) })
  }
  const go = async scheme => {
    await page.emulateMediaFeatures([{ name: 'prefers-color-scheme', value: scheme }])
    await page.goto(process.env.MAIL_URL ?? 'http://localhost:5226/', { waitUntil: 'networkidle0' })
    await page.waitForSelector('.row')
    await pause(300)
  }
  const find = async q => {
    await page.focus('input[aria-label="Search mail"]')
    await page.keyboard.press('Escape')
    await page.type('input[aria-label="Search mail"]', q)
    await pause(500)
  }
  const openRow = async id => {
    await page.click(`#row-${id}`)
    await pause(400)
  }

  await go('light')
  await shot('inbox-reader')

  await go('dark')
  await find('when is the viewing?')
  await openRow('t-banksia')
  await shot('answer')

  await go('dark')
  await find('photos of nature')
  await openRow('t-falls')
  await shot('search')

  await go('light')
  await openRow(process.env.SWIPE_OPEN ?? 't-service')
  await page.evaluate(async id => {
    const row = document.querySelector(`#row-${id} .swipe`)
    for (let i = 0; i < 7; i++) {
      row.dispatchEvent(new WheelEvent('wheel', { deltaX: 12, bubbles: true, cancelable: true }))
      await new Promise(r => setTimeout(r, 16))
    }
  }, process.env.SWIPE_OPEN ?? 't-service')
  await pause(600)
  await shot('swipe')
} finally {
  await browser.close()
}
if (errors.length) {
  console.error(errors.join('\n'))
  process.exit(1)
}
