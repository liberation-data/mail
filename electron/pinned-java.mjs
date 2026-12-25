// pinned-java.mjs <folder>: downloads this platform's Temurin JDK, the one pinned-java.json names, from its GitHub release
// into <folder>, and prints its path. The builds' JDK, and so the Java runtime every installer carries, comes from here
// (release.yml, test.yml): it is written only if its SHA-256 is the one checked in, so no download service decides what
// ships (#558). docs/DESKTOP.md, "The JDK", says how to move to a newer one.
import { createHash } from 'node:crypto'
import { readFileSync, realpathSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'

const RELEASES = 'https://github.com/adoptium/temurin25-binaries/releases/download'

export async function pinnedJava(folder, { pins, platform = `${process.platform}-${process.arch}`, get = fetch, wait = 5000 }) {
  const pin = pins[platform]
  if (!pin) throw new Error(`No JDK is pinned for ${platform} in electron/pinned-java.json`)
  const url = `${RELEASES}/${encodeURIComponent(pins.release)}/${pin.file}`
  const data = await download(url, get, wait)
  const sum = createHash('sha256').update(data).digest('hex')
  if (sum !== pin.sha256) throw new Error(`${pin.file} isn't the one pinned: its SHA-256 is ${sum}, not ${pin.sha256}`)
  const path = join(folder, pin.file)
  writeFileSync(path, data)
  return path
}

/** [url]'s bytes, asked for three times at most: a download fails now and then. One that is whole but wrong isn't asked for again. */
async function download(url, get, wait) {
  for (let tries = 1; ; tries++) {
    try {
      const answer = await get(url, { signal: AbortSignal.timeout(300_000) })
      if (!answer.ok) throw new Error(`HTTP ${answer.status}`)
      return Buffer.from(await answer.arrayBuffer())
    } catch (e) {
      if (tries === 3) throw new Error(`${url} couldn't be downloaded: ${e.message}`, { cause: e })
      await sleep(wait)
    }
  }
}

// Through a link to the checkout too: node gives its own path with links followed, and argv's as typed.
if (process.argv[1] && fileURLToPath(import.meta.url) === realpathSync(process.argv[1])) {
  const pins = JSON.parse(readFileSync(new URL('pinned-java.json', import.meta.url), 'utf8'))
  console.log(await pinnedJava(process.argv[2], { pins }))
}
