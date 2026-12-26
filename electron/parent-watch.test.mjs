// The real service under MailParentWatch: it answers, the app would find it on its database and reuse it, and it
// stops by itself once the app that started it has been killed. Each way is skipped when it isn't built
// (npm run service:build). Never the real mailbox: a database and token in a temp folder.
import { spawn } from 'node:child_process'
import { existsSync, mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import svc from './service.cjs'

const root = join(import.meta.dirname, '..')
// Staged (as packed: the app's own Java and parent-watch.jar), and from source (installDist, and the JDK running
// MailParentWatch.java as a source file), as npm run electron:dev without a staged service.
const ways = [
  { name: 'staged', roots: [join(root, 'electron')], ready: existsSync(join(root, 'electron', 'service', 'jre')) && existsSync(join(root, 'electron', 'service', 'parent-watch.jar')) },
  { name: 'from source', roots: [root], ready: existsSync(join(root, 'service', 'build', 'install', 'mail-service', 'bin', 'mail-service')) },
]

const alive = pid => {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

describe.runIf(process.platform === 'linux').each(ways)('the Mail service under MailParentWatch, $name', ({ roots, ready }) => {
  it.runIf(ready)('answers, is found on its database, and stops once the app that started it is killed', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-parent-watch-'))
    const db = join(dir, 'mail.db')
    const port = await svc.freePort()
    // A stand-in for the app: it starts the service as main.cjs does, says the service's pid, and waits to be killed.
    const app = spawn(process.execPath, ['-e', `
      const { spawn } = require('child_process');
      const svc = require(${JSON.stringify(join(root, 'electron', 'service.cjs'))});
      const { command, args, env } = svc.serviceCommand({ roots: ${JSON.stringify(roots)}, port: ${port}, parentPid: process.pid, sync: false,
        env: { ...process.env, MAIL_SECRETS: 'file', MAIL_DB: ${JSON.stringify(db)}, MAIL_TOKEN: ${JSON.stringify(join(dir, 'token.json'))}, MAIL_OAUTH_CLIENT: ${JSON.stringify(join(dir, 'client_secret.json'))}, MAIL_MICROSOFT_CLIENT: ${JSON.stringify(join(dir, 'microsoft-client.json'))} } });
      const child = spawn(command, args, { env, stdio: 'ignore', detached: true });
      child.unref();
      process.stdout.write(String(child.pid));
      setInterval(() => {}, 1000);
    `], { stdio: ['ignore', 'pipe', 'inherit'] })
    const jvm = Number(await new Promise(resolve => app.stdout.once('data', resolve)))
    try {
      const url = `http://127.0.0.1:${port}`
      await svc.waitForService(url, { timeoutMs: 60000, stopped: () => (alive(jvm) ? null : 'the service exited') })
      const found = await svc.findRunning(db)
      expect(found.reuse).toMatchObject({ pid: jvm, url })

      app.kill('SIGKILL')
      const deadline = Date.now() + 15000
      while (alive(jvm) && Date.now() < deadline) await new Promise(resolve => setTimeout(resolve, 200))
      expect(alive(jvm)).toBe(false)
      expect(await svc.serviceStatus(url, 500)).toBeNull()
    } finally {
      app.kill('SIGKILL')
      if (alive(jvm)) process.kill(jvm, 'SIGKILL')
    }
  }, 90000)

  // How the app quits it on Windows (#483): asked, not signalled. Its shutdown runs, as an exit of its own shows.
  it.runIf(ready)('stops by itself when the app that started it asks, and for no one else', async () => {
    const dir = mkdtempSync(join(tmpdir(), 'mail-stop-'))
    const port = await svc.freePort()
    const url = `http://127.0.0.1:${port}`
    const secret = 's'.repeat(64)
    const { command, args, env } = svc.serviceCommand({ roots, port, parentPid: process.pid, sync: false, secret,
      env: { ...process.env, MAIL_SECRETS: 'file', MAIL_DB: join(dir, 'mail.db'), MAIL_TOKEN: join(dir, 'token.json'), MAIL_OAUTH_CLIENT: join(dir, 'client_secret.json'), MAIL_MICROSOFT_CLIENT: join(dir, 'microsoft-client.json') } })
    const child = spawn(command, args, { env, stdio: 'ignore' })
    try {
      await svc.waitForService(url, { timeoutMs: 60000, stopped: () => (child.exitCode === null && child.signalCode === null ? null : 'the service exited') })
      await expect(svc.stopRequest({ platform: 'win32', url, secret: 'x'.repeat(64) })()).rejects.toThrow('403')
      expect(await svc.serviceStatus(url, 5000)).not.toBeNull()
      await svc.stopChild(child, { graceMs: 15000, ask: svc.stopRequest({ platform: 'win32', url, secret }) })
      expect([child.exitCode, child.signalCode]).toEqual([0, null])
    } finally {
      child.kill('SIGKILL')
    }
  }, 90000)
})
