// class-archive.cjs: the service JVM's class archive (#471). Most of the service's start is the JVM reading and checking
// classes; with an archive of them, made by the JVM itself, it maps them ready. Plain node, so node tests can drive it.
//
// The JVM writes the archive as the service stops, when there is none (-XX:+AutoCreateSharedArchive), and uses it from
// the next start on. It won't use one made from other jars, and doesn't replace it either: so the archive is named after
// what it is made from, and an update makes a new one, the old one deleted.
'use strict';

const crypto = require('crypto');
const fs = require('fs');
const path = require('path');

const NAME = /^service-[0-9a-f]{16}\.jsa$/;

/**
 * What the archive holds for: the runtime (its `release` file), the JVM's flags, and each jar's name, size and date, as
 * the JVM checks them (to the second). Not the folder they are in: the JVM allows another, as an AppImage's is each time.
 */
function archiveName({ java, classpath, options }) {
  const hash = crypto.createHash('sha256');
  hash.update(fs.readFileSync(path.join(path.dirname(path.dirname(java)), 'release')));
  hash.update(JSON.stringify(options));
  for (const jar of classpath) {
    const { size, mtimeMs } = fs.statSync(jar);
    hash.update(JSON.stringify([path.basename(jar), size, Math.floor(mtimeMs / 1000)]));
  }
  return `service-${hash.digest('hex').slice(0, 16)}.jsa`;
}

/**
 * The JVM flags for the service's class archive in [dir] (made owner-only), other archives of the service there deleted.
 * None when it can't be kept: the service then starts as it would without one.
 *
 *   -XX:+VerifySharedSpaces  the archive's checksums are checked before it is used: a damaged one, which would otherwise
 *                            stop the JVM at every start, is passed over (no measurable time)
 *   -Xlog:…=off              the JVM's word on each class it leaves out, and on an archive passed over
 */
function archiveFlags({ dir, java, classpath, options, logError = () => {} }) {
  try {
    const name = archiveName({ java, classpath, options });
    const file = path.join(dir, name);
    // Two archives, to the JVM, which wouldn't start.
    if (file.includes(path.delimiter)) return [];
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
    for (const old of fs.readdirSync(dir)) {
      if (NAME.test(old) && old !== name) fs.rmSync(path.join(dir, old), { force: true });
    }
    return ['-XX:+AutoCreateSharedArchive', `-XX:SharedArchiveFile=${file}`, '-XX:+VerifySharedSpaces', '-Xlog:cds*=off', '-Xlog:aot*=off'];
  } catch (error) {
    logError('No class archive for the service, which starts slower without one:', error.message);
    return [];
  }
}

module.exports = { archiveFlags, archiveName };
