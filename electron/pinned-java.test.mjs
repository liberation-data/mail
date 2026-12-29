import { createHash } from 'node:crypto'
import { mkdtempSync, readdirSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { load } from 'js-yaml'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { pinnedJava } from './pinned-java.mjs'

const jdk = Buffer.from('a JDK')
const pins = { release: 'jdk-25.0.1+2', 'linux-x64': { file: 'jdk.tar.gz', sha256: createHash('sha256').update(jdk).digest('hex') } }
let folder
beforeEach(() => { folder = mkdtempSync(join(tmpdir(), 'mail-java-')) })
afterEach(() => rmSync(folder, { recursive: true, force: true }))

/** Answers each ask with the next of [answers]: bytes, a status, or an Error thrown. Never the network. */
function answering(...answers) {
  const asked = []
  const get = async url => {
    asked.push(url)
    const a = answers.shift()
    if (a instanceof Error) throw a
    return typeof a === 'number' ? new Response('no', { status: a }) : new Response(a)
  }
  return { get, asked }
}
const workflow = name => load(readFileSync(new URL(`../.github/workflows/${name}.yml`, import.meta.url), 'utf8'))
const from = (get, platform = 'linux-x64') => pinnedJava(folder, { pins, platform, get, wait: 0 })

describe('the pinned JDK (#558)', () => {
  it('is kept when it is the one pinned', async () => {
    const { get, asked } = answering(jdk)
    expect(await from(get)).toBe(join(folder, 'jdk.tar.gz'))
    expect(readFileSync(join(folder, 'jdk.tar.gz'))).toEqual(jdk)
    expect(asked).toEqual(['https://github.com/adoptium/temurin25-binaries/releases/download/jdk-25.0.1%2B2/jdk.tar.gz'])
  })

  it('is refused, and not written, when it is another, without asking again', async () => {
    const { get, asked } = answering(Buffer.from('another JDK'), jdk)
    await expect(from(get)).rejects.toThrow("isn't the one pinned")
    expect(readdirSync(folder)).toEqual([])
    expect(asked).toHaveLength(1)
  })

  it('is asked for again when the download fails, three times at most', async () => {
    expect(await from(answering(503, new TypeError('fetch failed'), jdk).get)).toBe(join(folder, 'jdk.tar.gz'))
    const { get, asked } = answering(503, 503, 503, jdk)
    await expect(from(get)).rejects.toThrow('HTTP 503')
    expect(asked).toHaveLength(3)
  })

  it('is asked for again when the download stops part way', async () => {
    const cut = new ReadableStream({ start: c => c.enqueue(jdk.subarray(0, 2)), pull: c => c.error(new TypeError('terminated')) })
    const { get, asked } = answering(cut, jdk)
    await from(get)
    expect(readFileSync(join(folder, 'jdk.tar.gz'))).toEqual(jdk)
    expect(asked).toHaveLength(2)
  })

  it('is one of the platforms pinned', async () => {
    await expect(from(answering(jdk).get, 'darwin-x64')).rejects.toThrow('No JDK is pinned for darwin-x64')
  })

  it('is pinned for each platform release.yml builds on, all of one release', () => {
    const { release, ...platforms } = JSON.parse(readFileSync(new URL('pinned-java.json', import.meta.url), 'utf8'))
    // Each leg's name is its platform's, but for Node's own names of the systems; each file is that platform's JDK.
    const legs = workflow('release').jobs.build.strategy.matrix.include.map(leg => leg.name.replace(/^mac-/, 'darwin-').replace(/^win-/, 'win32-'))
    expect(Object.keys(platforms).sort()).toEqual(legs.sort())
    const names = { 'linux-x64': 'x64_linux', 'linux-arm64': 'aarch64_linux', 'darwin-arm64': 'aarch64_mac', 'win32-x64': 'x64_windows' }
    for (const [platform, { file }] of Object.entries(platforms)) expect(file).toContain(`-jdk_${names[platform]}_hotspot_`)
    const version = release.replace(/^jdk-/, '').replace('+', '_')
    for (const { file, sha256 } of Object.values(platforms)) {
      expect(file).toContain(`_hotspot_${version}.`)
      expect(sha256).toMatch(/^[0-9a-f]{64}$/)
    }
    expect(new Set(Object.values(platforms).map(p => p.sha256)).size).toBe(4)
  })

  it.each([['release', 'build'], ['test', 'service']])('is the only one %s.yml sets up, never one from a cache', (name, job) => {
    const { jobs } = workflow(name)
    const { steps } = jobs[job]
    // A Set: release.yml's dry run is the build's own steps by a YAML alias (#724), so the very same step, counted once.
    const java = [...new Set(Object.values(jobs).flatMap(j => j.steps ?? []))].filter(s => s.uses?.startsWith('actions/setup-java@'))
    expect(java).toHaveLength(1)
    // Without force-download it looks in the runner's tool cache first, then in Actions' cache, which cache-jdk: false keeps off when Gradle's is on.
    expect(java[0].with).toMatchObject({ distribution: 'jdkfile', 'jdk-file': '${{ steps.jdk.outputs.file }}', 'force-download': true, 'cache-jdk': false })
    const before = steps[steps.indexOf(java[0]) - 1]
    expect(before?.id).toBe('jdk')
    // An assignment of its own: inside the echo, node's failure wouldn't stop the step.
    expect(before.run).toContain('file="$(node electron/pinned-java.mjs "$RUNNER_TEMP")"\n')
  })
})
