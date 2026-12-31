#!/usr/bin/env bash
# Stages the Mail service for the desktop app in electron/service, where the app starts it from and electron-builder
# packs it (resources/service):
#
#   lib/              the service's jars (service/, ./gradlew installDist)
#   classpath.txt     their order, as installDist's launcher has it
#   parent-watch.jar  electron/MailParentWatch.java, which stops the service when the app has gone
#   jre/              a Java runtime: jlink, from the JDK at JAVA_HOME, with only the modules the jars use
#
# Fornax4j Studio's scripts/build-server.sh and build-jre.sh, for Mail: the modules jlink links are package.json's
# mailService.jre.modules; jdeps' list over the jars must be the same, or this fails, printing both: update
# package.json. MAIL_SKIP_GRADLE=1 stages what service/build/install already has, without building it.
#
# When all it is made from is as it was last time, electron/service is left alone: made again, its files have new dates,
# and the service's class archive, which the JVM uses only with the files it was made with, is no use (class-archive.cjs).
#
#   JAVA_HOME   the JDK to build and link with (22 or later; default: the one java on the PATH belongs to)
set -euo pipefail
here="$(cd "$(dirname "$0")/.." && pwd)"
out="$here/electron/service"
dist="$here/service/build/install/mail-service"
jdk="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
# On Windows (Git Bash, as release.yml runs this) JAVA_HOME is C:\...: Git Bash's own form, so tests and globs work. The
# JDK's tools print CRLF there, which is taken off wherever their output is read.
if command -v cygpath > /dev/null; then jdk="$(cygpath -u "$jdk")"; fi
[ -x "$jdk/bin/jlink" ] || { echo "No jlink in $jdk: set JAVA_HOME to a JDK 22 or later" >&2; exit 1; }

if [ -z "${MAIL_SKIP_GRADLE:-}" ]; then
  (cd "$here/service" && ./gradlew --no-daemon -q installDist)
fi
[ -f "$dist/bin/mail-service" ] || { echo "No $dist: the service's installDist failed" >&2; exit 1; }

# A hash of all electron/service is made from, kept once it is made whole.
staged="$here/service/build/staged-service.sha256"
from="$(node "$here/electron/staged-from.mjs" "$here" "$jdk")"
[ -n "$from" ] || { echo "No hash from electron/staged-from.mjs" >&2; exit 1; }
if [ -d "$out/lib" ] && [ -s "$out/classpath.txt" ] && [ -f "$out/parent-watch.jar" ] && [ -x "$out/jre/bin/java" ] && [ "$(cat "$staged" 2>/dev/null)" = "$from" ]; then
  echo "The Mail service in electron/service is up to date"
  exit 0
fi

rm -f "$staged"
rm -rf "$out"
mkdir -p "$out/lib"
cp "$dist"/lib/*.jar "$out/lib/"
sed -n 's/^CLASSPATH=//p' "$dist/bin/mail-service" | tr -d '\r' | tr ':' '\n' | sed 's|^\$APP_HOME/lib/||' > "$out/classpath.txt"
[ -s "$out/classpath.txt" ] || { echo "No CLASSPATH in $dist/bin/mail-service" >&2; exit 1; }

classes="$(mktemp -d)"
trap 'rm -rf "$classes"' EXIT
"$jdk/bin/javac" --release 21 -d "$classes" "$here/electron/MailParentWatch.java"
"$jdk/bin/jar" --create --file "$out/parent-watch.jar" -C "$classes" .

# jdeps, a jar at a time: on the class path for a plain jar, and on the module path for the named modules among them
# (Jackson, Kotlin, Netty), whose requires it then resolves. A named module jdeps can't resolve either way (the Neo4j
# driver: drivine4j and drivine-cypher-compiler both export org.drivine.schema.ddl) is read from its module-info instead: the JDK modules it
# requires, other than static (optional) ones. Lines that aren't module names ("Warning: split package") are left out.
found="$(
  for jar in "$out"/lib/*.jar; do
    "$jdk/bin/jdeps" --multi-release 21 --ignore-missing-deps --print-module-deps "$jar" 2>/dev/null ||
      "$jdk/bin/jdeps" --module-path "$out/lib" --multi-release 21 --ignore-missing-deps --print-module-deps "$jar" 2>/dev/null ||
      "$jdk/bin/jar" --describe-module --file "$jar" 2>/dev/null | awk '$1 == "requires" && $3 != "static" { print $2 }' || true
  done | tr -d '\r' | tr ',' '\n' | grep -E '^(java|jdk)\.' | LC_ALL=C sort -u | paste -sd, -
)"
modules="$(node -p "require(process.argv[1]).mailService.jre.modules.join(',')" "$here/package.json" | tr -d '\r')"
if [ "$found" != "$modules" ]; then
  echo "jdeps' modules for the service's jars differ from package.json's mailService.jre.modules:" >&2
  echo "  jdeps finds:  $found" >&2
  echo "  package.json: $modules" >&2
  echo "Update mailService.jre.modules in package.json to jdeps' list, sorted." >&2
  exit 1
fi
# Modules the service loads by name, which jdeps can't see: package.json's mailService.jre.runtimeModules (jdk.charsets,
# the charsets outside java.base that mail comes in, ISO-2022-JP among them: #758; jdk.naming.dns, the DNS client sender
# pictures look BIMI records up with: pictures/Dns.kt).
extra="$(node -p "(require(process.argv[1]).mailService.jre.runtimeModules || []).join(',')" "$here/package.json" | tr -d '\r')"
"$jdk/bin/jlink" --add-modules "$modules${extra:+,$extra}" --strip-debug --no-man-pages --no-header-files --compress zip-6 --output "$out/jre"
# jlink writes the runtime's legal/ files read-only. Squirrel.Mac takes the quarantine attribute off every file of an
# update it installs, fails (EACCES) on one its owner can't write, and gives the update up: the old version opens again
# (#715). Made writable here, before anything signs the runtime; release.yml checks it (electron/check-writable.mjs).
chmod -R u+w "$out/jre"
# The runtime must read mail in the charsets jdk.charsets brings, through the service's own decoding: checked here, as no
# test on a full JDK can see the module missing (electron/RuntimeCharsets.java, not packed: #758). The class path is
# given in the JDK's own form: Git Bash on Windows would not convert one of two entries.
classpath() { if command -v cygpath > /dev/null; then cygpath -wp "$1"; else printf '%s' "$1"; fi; }
mkdir "$classes/check"
# Each jar is named, not "lib/*": with the wildcard, javac on Windows found none of the service's classes (#795).
jars=$(printf '%s:' "$out"/lib/*.jar); jars=${jars%:}
[ -f "${jars%%:*}" ] || { echo "No jars in $out/lib" >&2; exit 1; }
echo "Checking the runtime's charsets against $(ls "$out"/lib/*.jar | wc -l | tr -d ' ') jars"
"$jdk/bin/javac" --release 21 -cp "$(classpath "$jars")" -d "$classes/check" "$here/electron/RuntimeCharsets.java"
"$out/jre/bin/java" -cp "$(classpath "$classes/check:$jars")" RuntimeCharsets | tr -d '\r'
echo "The Mail service is in electron/service ($(du -sh "$out/lib" | cut -f1) of jars), with a Java runtime of $modules${extra:+,$extra} ($(du -sh "$out/jre" | cut -f1))"
"$out/jre/bin/java" -version
printf '%s\n' "$from" > "$staged"
