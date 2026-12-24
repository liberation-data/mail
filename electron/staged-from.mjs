// staged-from.mjs <checkout> <jdk>: one hash of all that electron/service is made from, for build-service.sh to leave it
// alone while that is as it was: the script, MailParentWatch.java, the JDK (its release file names its build), the
// modules, and what the service's installDist made, its launcher (which lists the jars in order) and the jars. By what
// is in them, not their dates.
import { createHash } from 'node:crypto'
import { readdirSync, readFileSync, realpathSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'

export function stagedFrom(here, jdk) {
  const hash = createHash('sha256')
  const add = (name, data) => hash.update(`${name} ${data.length}\n`).update(data)
  const dist = join(here, 'service', 'build', 'install', 'mail-service')
  add('script', readFileSync(join(here, 'electron', 'build-service.sh')))
  add('watcher', readFileSync(join(here, 'electron', 'MailParentWatch.java')))
  add('jdk', readFileSync(join(jdk, 'release')))
  add('modules', Buffer.from(JSON.stringify(JSON.parse(readFileSync(join(here, 'package.json'), 'utf8')).mailService.jre)))
  add('launcher', readFileSync(join(dist, 'bin', 'mail-service')))
  for (const jar of readdirSync(join(dist, 'lib')).sort()) add(jar, readFileSync(join(dist, 'lib', jar)))
  return hash.digest('hex')
}

// Through a link to the checkout too: node gives its own path with links followed, and argv's as typed.
if (process.argv[1] && fileURLToPath(import.meta.url) === realpathSync(process.argv[1])) console.log(stagedFrom(process.argv[2], process.argv[3]))
