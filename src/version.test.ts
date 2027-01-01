import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { pathToFileURL } from 'node:url'
import { afterEach, beforeEach, expect, it } from 'vitest'
import { commit } from '../vite.config'

/* #845: the commit a development build says, as vite.config.ts reads it from git. */

declare const __MAIL_COMMIT__: ReturnType<typeof commit>

let repo: string
const git = (...args: string[]) => execFileSync('git', args, { cwd: repo, encoding: 'utf8', stdio: ['pipe', 'pipe', 'ignore'] }).trim()
const url = (dir: string) => pathToFileURL(`${dir}/`)

beforeEach(() => {
  repo = mkdtempSync(join(tmpdir(), 'mail-commit-'))
  git('init', '-q')
})
afterEach(() => rmSync(repo, { recursive: true, force: true }))

const made = () =>
  git('-c', 'user.name=Alex', '-c', 'user.email=alex@example.com', '-c', 'commit.gpgSign=false', 'commit', '-q', '--allow-empty', '-m', 'One')

it('is the checkout’s commit and its day', () => {
  made()
  expect(commit(url(repo))).toEqual({ hash: git('rev-parse', '--short', 'HEAD'), date: expect.stringMatching(/^\d{4}-\d\d-\d\d$/) })
})

it('is none for a checkout with no commit yet', () => {
  expect(commit(url(repo))).toBeNull()
})

it('is none for the source unpacked inside another repository, not that one’s', () => {
  made()
  const unpacked = join(repo, 'mail')
  mkdirSync(unpacked)
  expect(commit(url(unpacked))).toBeNull()
})

it('is the commit, not what git says of its signature, where git is set to show signatures', () => {
  // A commit with a signature nothing can check, so no key is needed: git prints a line about it either way.
  made()
  const [head, ...message] = git('cat-file', 'commit', 'HEAD').split('\n\n')
  const signed = `${head}\ngpgsig -----BEGIN SSH SIGNATURE-----\n AAAA\n -----END SSH SIGNATURE-----\n\n${message.join('\n\n')}\n`
  const hash = execFileSync('git', ['hash-object', '-t', 'commit', '-w', '--stdin'], { cwd: repo, encoding: 'utf8', input: signed }).trim()
  git('update-ref', 'HEAD', hash)
  git('config', 'log.showSignature', 'true')
  expect(git('log', '-1', '--format=%h')).toContain('\n')
  expect(commit(url(repo))?.hash).toBe(git('rev-parse', '--short', 'HEAD'))
})

it('is built into the page from this checkout', () => {
  const head = existsSync('.git') ? execFileSync('git', ['rev-parse', '--short', 'HEAD'], { encoding: 'utf8' }).trim() : undefined
  expect(__MAIL_COMMIT__?.hash).toBe(head)
})
