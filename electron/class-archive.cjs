// class-archive.cjs: the service JVM's class archive (#471). Most of the service's start is the JVM reading and checking
// classes; with an archive of them it maps them ready. Plain node, so node tests can drive it.
//
// The first start after an install or an update has the JVM list the classes it loads, and a minute later another JVM
// makes the archive from that list, beside the service: used from the next start on. The service's own JVM never makes it
// (-XX:+AutoCreateSharedArchive, as it stops): one stopped while its threads still ran crashed as it wrote.
'use strict';

const { spawn } = require('child_process');
const crypto = require('crypto');
const fs = require('fs');
const os = require('os');
const path = require('path');

const NAME = /^service-[0-9a-f]{16}\./;

/** Flags in MAIL_JAVA_OPTS, or in the variables the JVM reads itself (JVM_ENV), for classes of the person's own: most stop the JVM starting beside these. */
const OWN_CLASSES = /^-Xshare|^-XX:(AOT|ArchiveClassesAtExit|SharedArchiveFile|SharedClassListFile|DumpLoadedClassList|[+-]AutoCreateSharedArchive)/;

/** Where the JVM takes flags from by itself, beside its command line. */
const JVM_ENV = ['JDK_JAVA_OPTIONS', 'JAVA_TOOL_OPTIONS', '_JAVA_OPTIONS'];

/** How long after the service answers the archive is made: its start and the first look at the mail are over. */
const MAKE_AFTER_MS = 60_000;

/** How long making it may take: a few seconds, longer on a busy machine. */
const MAKE_MS = 120_000;

/**
 * The name of the archive for this runtime (its `release` file), these flags, and these jars by name, size and date,
 * which are what the JVM checks one against (it passes over one that doesn't match, and keeps it). Not the folder they
 * are in: the JVM allows another, as an AppImage's is each time.
 */
function archiveName({ java, classpath, options }) {
  const hash = crypto.createHash('sha256');
  hash.update(fs.readFileSync(path.join(path.dirname(path.dirname(java)), 'release')));
  hash.update(JSON.stringify(options));
  for (const jar of classpath) {
    const { size, mtimeMs } = fs.statSync(jar);
    hash.update(JSON.stringify([path.basename(jar), size, Math.floor(mtimeMs / 1000)]));
  }
  return `service-${hash.digest('hex').slice(0, 16)}`;
}

/**
 * The service's class archive in [dir] (made owner-only), what is left there of others deleted: `flags` for the JVM, and
 * `make`, what makeArchive needs when there is none yet. No flags when it can't be kept, or [options] or [env] have some of
 * their own: the service then starts as it would without one.
 *
 * -XX:+VerifySharedSpaces has the JVM check the archive's checksums before it uses it: a damaged one, which would
 * otherwise crash it at every start, is passed over.
 */
function classArchive({ dir, java, classpath, options, env = {}, logError = () => {} }) {
  const none = { flags: [], make: null };
  const given = [...options, ...JVM_ENV.flatMap(name => (env[name] ?? '').split(/\s+/))];
  if (given.some(flag => OWN_CLASSES.test(flag))) return none;
  try {
    const name = archiveName({ java, classpath, options });
    const file = path.join(dir, `${name}.jsa`);
    // Two archives, to the JVM, which wouldn't start.
    if (file.includes(path.delimiter)) return none;
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    for (const old of fs.readdirSync(dir)) {
      if (NAME.test(old) && old !== `${name}.jsa`) fs.rmSync(path.join(dir, old), { force: true });
    }
    if (fs.existsSync(file)) return { flags: [`-XX:SharedArchiveFile=${file}`, '-XX:+VerifySharedSpaces'], make: null };
    const list = path.join(dir, `${name}.classes`);
    return { flags: [`-XX:DumpLoadedClassList=${list}`], make: { file, list, java, classpath, options } };
  } catch (error) {
    logError('No class archive for the service, which starts slower without one:', error.message);
    return none;
  }
}

/**
 * Makes the archive from the list the running service has written so far, in a JVM of its own at the lowest priority:
 * under another name until it is whole, so a start never finds half of one. `done` is whether it was made; `stop` ends it.
 */
function makeArchive({ file, list, java, classpath, options }, { log = () => {}, logError = () => {}, timeoutMs = MAKE_MS } = {}) {
  const base = file.slice(0, -'.jsa'.length);
  const [classes, part] = [`${base}.making.classes`, `${base}.making.jsa`];
  let child = null;
  let stopped = false;
  const made = async () => {
    const listed = fs.readFileSync(list, 'utf8');
    fs.writeFileSync(classes, listed.slice(0, listed.lastIndexOf('\n') + 1)); // The service may be in the middle of a line.
    const started = Date.now();
    let said = '';
    const code = await new Promise((resolve, reject) => {
      // Its own flags after the service's, and with the service's class path: the JVM uses an archive only with the same.
      child = spawn(java, [...options, '-Xshare:dump', `-XX:SharedClassListFile=${classes}`, `-XX:SharedArchiveFile=${part}`, '-cp', classpath.join(path.delimiter)], { stdio: ['ignore', 'pipe', 'pipe'], windowsHide: true });
      child.once('error', reject); // First: with no file handles left it comes with no output to read, below.
      const timer = setTimeout(() => child.kill('SIGKILL'), timeoutMs);
      for (const out of [child.stdout, child.stderr]) out.on('data', data => (said = (said + data).slice(-2000)));
      child.once('close', (exit, signal) => {
        clearTimeout(timer);
        resolve(exit ?? signal);
      });
      try {
        os.setPriority(child.pid, os.constants.priority.PRIORITY_LOW);
      } catch {
        // As it is, then; or it never started ('error').
      }
    });
    if (stopped) return false;
    if (code !== 0) throw new Error(`java ended with ${code}: ${said.trim()}`);
    fs.renameSync(part, file);
    log(`The service's class archive made in ${Date.now() - started} ms, for its next start`);
    return true;
  };
  const done = made()
    .catch(error => {
      if (!stopped) logError('Could not make the service’s class archive; it starts slower without one:', error.message);
      return false;
    })
    .finally(() => {
      for (const left of [classes, part]) fs.rmSync(left, { force: true });
    })
    .catch(() => false); // Still open on Windows: the next start deletes it.
  return {
    done,
    stop: () => {
      stopped = true;
      child?.kill('SIGKILL');
    },
  };
}

module.exports = { MAKE_AFTER_MS, archiveName, classArchive, makeArchive };
