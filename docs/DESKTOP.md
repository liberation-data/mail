# Mail's desktop app

`electron/` wraps Mail's UI and its service in one app. It follows Drivine Studio and Fornax4j Studio rather than inventing a pattern; where code is copied from them, the file says so.

```
 Electron main (electron/main.cjs)                      Mail service (service/, JVM)
 ───────────────────────────────────                    ───────────────────────────────
 window ── mail-app://mail/        files of electron/ui
           mail-app://mail/api/* ── fetch ───────────▶  127.0.0.1:<free port>/api/*
 MailParentWatch: MAIL_PARENT_PID ◀────────── watches ── exits when the app's pid has gone
```

## Starting, reusing and stopping the service (electron/service.cjs)

1. **Reuse.** The app looks for a Mail service that already has the database open (`MAIL_DB`, else `~/.local/share/mail/mail.db`): on Linux by the `/proc/<pid>/fd` links of this user's processes, on a Mac with `lsof`. A `serve` that answers `GET /api/ready` (or, one from before that check, `GET /api/sync/status`) is used as it is, and left running at quit: it isn't the app's. A `sync` (or a `serve` that doesn't answer) is "busy": the app's own service then starts with `--no-sync`, so only one process syncs. Other programs holding the file (a `sqlite3` shell, Drivine Studio) are ignored.
2. **Start.** Otherwise `java … MailParentWatch serve --port <free port>`, with `MAIL_PARENT_PID` set to the app's pid. Packaged, the Java is the app's own (`resources/service/jre`); from source, `MAIL_JAVA`, `$JAVA_HOME/bin/java` or `java`. The JVM's memory flags are below ("The service's memory"). One retry on a new port if the first is taken in the meantime.
3. **Wait** for `/api/ready` to answer (60 s at most, 2 s an ask; it counts nothing, unlike the status, which takes seconds in a large mailbox), failing at once if the JVM exits first, with the last 40 lines it printed in the error (each address shown as "(an address)" and the home folder as `~`, as the error may be pasted into a bug report).
4. **Stop.** At quit the app sends SIGTERM and waits for the JVM to exit (SIGKILL after 5 s), then quits. If the app is killed or crashes, `MailParentWatch` sees the pid go (`ProcessHandle.onExit`) and exits the JVM: Fornax4j Studio's `FORNAX_STUDIO_PARENT_PID`, kept outside the service so `service/` needed no change. If the service stops while the app runs, a dialog offers to start it again; the page is then reloaded, unless messages wait in its Outbox. While any do (sent and not gone yet, or not sent), closing the window or quitting asks first, with Cancel the default (electron/outbox-guard.cjs).

The window comes first (electron/start-up.cjs, #51): on the start page, `mail-app://mail/start.html` (src/start.tsx: Mail's artwork with "Starting Mail" on a frosted strip, served as Mail's page is, with the same policy), shown once it has painted, while the service starts behind it. Off a Mac its app menu is the main page's, with About and Settings… disabled until Mail's page is there, and Quit (Ctrl+Q). When the service answers, the start page goes on to Mail's page itself, so the two crossfade (a view transition; in development Vite's page is loaded instead). A start that fails comes back to the start page with the error, the log's path and Quit; a dialog only when there is no window. Closing the window while the service starts quits on Linux and stops the JVM still starting; on a Mac the app runs on, and the dock or a second launch reopens the window on the start page. A second launch brings an open window forward, starting or not. On a Mac, a service that stops while the window is closed is asked about when it reopens: on the start page, the same Start again or Quit as Mail's page would ask. The packaged Linux entry says `StartupNotify=true`, so the dock shows Mail launching until its window maps.

## The service's memory

The JVM is started with flags that bound its memory and give unused heap back (`jvmOptions` in electron/service.cjs): `-Xms64m -Xmx2g -XX:+UseG1GC -XX:G1PeriodicGCInterval=60000 -XX:MaxHeapFreeRatio=30 -XX:MinHeapFreeRatio=10`, and `-XX:+UseCompactObjectHeaders` when the runtime's `release` file says Java 25 or later (the app's own runtime does; on 21 the flag would stop the JVM starting). On Linux the service also gets `MALLOC_ARENA_MAX=2`, unless it is set already: glibc otherwise keeps a malloc arena of up to 64 MB for each thread that allocates (SQLite's, the JVM's), and gives little of it back.

`MAIL_JAVA_OPTS` adds JVM flags after these, split on spaces, so they win: `MAIL_JAVA_OPTS=-Xmx4g` for a larger ceiling. One that names a collector replaces G1, e.g. `MAIL_JAVA_OPTS="-XX:+UseZGC -XX:SoftMaxHeapSize=256m -XX:ZUncommitDelay=30"`.

The heap flags (all but the collector and compact headers) are one list, package.json's `mailService.jvm.memory`, which the terminal launcher (`bin/mail-service`, service/build.gradle.kts) is given too. The launcher names no collector, so the JVM's own choice stands (G1 on 2 or more CPUs and 1.8 GB or more) and `JAVA_OPTS` can name another; it has no `MALLOC_ARENA_MAX` or compact headers, which on Java 25 go in the environment: `MALLOC_ARENA_MAX=2 JAVA_OPTS=-XX:+UseCompactObjectHeaders`.

Measured 2026-12-18 on sidepiece (128 GB, Java 25.0.3, the jlinked runtime), never on real mail: `MAIL_BENCH=120000 MAIL_BENCH_KEEP=<dir> ./gradlew test --tests '*SaveFetchedBench*'` builds a made-up store of 120,002 messages in three accounts, each with a body and one in twelve with a file, indexed (1 GB on disk). The staged service was started on a copy of it with `serve --no-sync` (temp `HOME`, `MAIL_DB`, `MAIL_TOKEN`, `MAIL_OAUTH_CLIENT`, `MAIL_SECRETS=file`, `FORNAX_DATA_DIR`), sent 400 requests four at a time (`/api/threads` paged and by place, `/api/threads/<id>` and `/bodies`, `/api/search` for messages and files, `/api/media`, `/api/sync/status`), then left idle; PSS is `/proc/<pid>/smaps_rollup`'s, sampled every 250 ms for the peak. MB:

| Flags | Started | Peak | Idle 1 min | Idle 2 min | Idle 5 min |
|---|---|---|---|---|---|
| None (before) | 226 | 1036 | 1035 | 1035 | 1035 |
| G1 as above, `MALLOC_ARENA_MAX=2` | 199 | 507 | 506 | 313 | 316 |
| ZGC, `-Xms32m -Xmx2g -XX:SoftMaxHeapSize=384m -XX:ZUncommitDelay=30`, compact headers, arenas 2 | 254 | 607 | 499 | 393 | 352 |
| ZGC, the same with `SoftMaxHeapSize=256m` | 253 | 592 | 412 | 364 | 328 |

With no flags the heap grew to 1 GB committed (207 MB used) and none came back. G1's periodic collection gives back in one step a minute into idle; ZGC gives back as much, a little at a time over five minutes, from a higher peak, so G1 is the default. Java 25 has no automatic heap sizing for ZGC (no such flag in `java -XX:+PrintFlagsFinal`, experimental and diagnostic ones included). Runs vary: three more G1 runs side by side, under more CPU contention, peaked at 576 to 743 MB and idled at 305 to 447; the 447 was the one without `MALLOC_ARENA_MAX=2`. At idle, Native Memory Tracking put the JVM's own at 272 MB: heap 64, G1's structures 82, code 55, metaspace 41, other malloc. The store build itself, what a sync writes, never kept more than 45 MB live on the heap, so the 2 GB ceiling is room for a large message or picture, not a target.

## Sign-in

The service keeps the accounts (README, "Signing in"); the app asks it, `GET /api/accounts`, after the service starts and whenever the page says they changed (`mailNative.accountsChanged()`):

- **signed-out** (no account signed in): the window shows the first-run screen, Sign in with Google, instead of the mail. An account whose sign-in is gone from the keyring shows as signed out in Settings › Accounts, with Sign in again.
- **expired**: Gmail refused a refresh (`invalid_grant`, or a 401), as the service's log or the light `/api/sync/status?light=1`'s `lastError` says; checked every 30 s. A dialog says so once and points to Settings › Accounts; a later successful sync puts it back to signed-in.

A sign-in starts in the app, not the page: `mailNative.startSignIn()` asks main.cjs, which asks the service (`POST /api/accounts/sign-in`, with the run's secret) for Google's page and opens it in the system browser, only if it is `https://accounts.google.com/`. The page then asks the service every second how it went. An installed (packaged) app keeps sign-ins in the system keyring even with `MAIL_SECRETS=file` in its environment: the service it starts is given that only with `MAIL_E2E` too (the smoke test, electron/e2e.mjs), so a variable left over from a test never moves real sign-ins into a file. From source, and on a machine with no keyring, the README's file fallback holds. The installer's own OAuth client (#40), `resources/service/oauth-client.json` when the release workflow wrote one, is passed to the service it starts as `MAIL_BUNDLED_OAUTH_CLIENT` (`serviceCommand`); the service tries it last, after `MAIL_OAUTH_CLIENT` and `~/.config/mail/client_secret.json` (README, "Signing in"), so a person's own client still wins. Until Google verifies the client, its sign-in page warns that the app is unverified. Naming an account and signing out go through the page's `/api/accounts/<id>` (PUT, DELETE), which app-protocol.cjs passes on with the secret (`pageWrite`), as it does a send.

## The page (electron/app-protocol.cjs)

The built UI (`npm run build:electron`: `VITE_MAIL_SOURCE=service`, into `electron/ui`) is served on the app's own scheme, `mail-app://mail/`, with a Content-Security-Policy keeping it to its own files. `/api/*` is fetched from the service, path and query only (no cookies or origin), so the page's relative `/api/threads` works as it does through Vite's proxy. No port is opened for the UI and no web page in a browser can reach it. `window.mailNative.service()` gives the service's port anyway.

In development (`ELECTRON_DEV=1`, `npm run electron:dev`) the app starts its own Vite on a free port with `MAIL_SERVICE_URL` pointed at the service (vite.config.ts reads it; the default is still 5198), and leaves any dev server on 5199 alone. `MAIL_DEV_URL` uses a dev server you started instead.

## Menus, window and keys (electron/native-menus.cjs, from Drivine Studio)

- **Off a Mac** the app has no menu bar of its own: the page draws Desk's, whose app menu has About Liberation Mail and Settings… (Ctrl+,). The app answers the keys a native bar's roles would: Ctrl+Q, Ctrl+Shift+I, zoom and F11, but not Ctrl+R / Ctrl+Shift+R, which are Reply and Reply all.
- **On a Mac** the system menu bar carries the page's menus among the app's own, through a Desk `MenuHost` the preload exposes as `window.mailNative.menus` (`MailMenuBar` passes it as `host`). The page's app menu (About Liberation Mail, Settings… ⌘,) joins the one named for the app; its Edit and View merge into the app's own, so there is one of each (#29): a page item doing what a role does (Undo Archive, Paste and match style) takes the role's place while the page can do it, and the role goes to the focused field otherwise. Its Window merges too (#33): the page's Minimize and Zoom (which act on whichever window is in front, a Desk window inside included) give way to the system's, which act on the app's window, so there is one Minimize, ⌘M, and one Zoom, then the page's Arrange and window items, Bring All to Front and the system's window list. Page shortcuts are the bar's accelerators, each key on one item, the system's roles first.
- **Keys while typing.** Electron gives the page each key first and the menu only what the page leaves unhandled (Chromium's `performKeyEquivalent:`, then Electron's `PlatformHandleKeyboardEvent`), so a key a text field doesn't take would reach the bar. While a text field has focus (the preload tells the app as focus moves, focus dropping to nothing included), the Message menu's items and any page item on a key a field uses (⌘⌫, ⌥⌫, ⌘/⌥ arrows, ⌘A/Z/X/C/V, ⇧⌘Z, Return, Delete) stay shown and enabled but lose their keys, and no page item on such a key stands in for an editing role (the editor's Paste and match style, ⌥⇧⌘V, still does in a message's body).
- **Window title**: the page's title names the window and the app (`“invoices” — Liberation Mail`) as a browser tab needs; the app's window drops the app name, so it names only the thing shown (HIG).
- **Linux launcher**: `liberation-mail.desktop`, the executable and the window class are all `liberation-mail` (never `mail`, which is mailx's command). The settings folder is `liberation-mail` too: `~/.config/mail` is the service's sign-in, and a Mac's `~/Library/Application Support/Mail` is Apple Mail's.
- **Icon**: `electron/build/icon.png` and `icons/*`, rendered from `public/favicon.svg` (the tray on blue). A placeholder until Mail has a designed icon.

## Spellcheck (electron/spellcheck.cjs)

Compose is spellchecked as the system's languages say, as Electron picks them; nothing about it goes over the network. On a Mac Electron uses the system's spellchecker. On Linux and Windows it uses Hunspell dictionaries, which Chromium would download from Google (`redirector.gvt1.com`) the first time a language is used; Mail ships its own instead, in `electron/dictionaries` (packed as `resources/dictionaries`, Linux and Windows only): English (US, UK, Australia, Canada), German, French, Dutch, Swedish, Polish and Russian, 18.5 MB of `.bdic` files (8 MB gzipped), each with its README and licence (NOTICE), and `SOURCE`, which says where their source is. None is GPL-only, so Spanish, Italian, Portuguese and Danish, whose Chromium dictionaries are, aren't shipped.

- **Before the app is ready**, each bundled `.bdic` the profile's `Dictionaries` folder lacks, or holds with other words (another size, or another digest in the `.bdic` header: a copy cut short, an older download), is copied there, through a temp file and a rename; a copy that fails (a full disk) leaves no temp file, and the log says so. Chromium looks there first and loads a dictionary it finds without downloading.
- **Once ready, before any window**, the session's dictionary download URL (`setSpellCheckerDictionaryDownloadURL`) is the bundled folder as a `file:` URL. Chromium fetches that URL in its browser process, which takes neither `file:` nor the app's own scheme (measured on Electron 45), so the dictionaries can't be served from there; but it is never remote: a language Mail doesn't ship fails at once, on this computer, and goes unchecked. The log says which.
- **Versions.** Chromium asks for a file by language and version (`en-US-10-2.bdic`, `de-DE-3-0.bdic`). When an Electron update asks for other versions, `electron/spellcheck.test.mjs` fails (that language would go unchecked); `node scripts/dictionaries.mjs`, with its pinned commit and list updated, fetches the files again from Chromium's `hunspell_dictionaries` and writes `SHA256SUMS`.
- **Tests.** `electron/spellcheck.test.mjs` runs Electron (under xvfb-run on Linux) with every request through a proxy of the test's own: with the bundled dictionaries there is none, every bundled language loads, and a misspelling (wrold, recieve, Fahrad) gets its suggestion; without them the proxy sees Electron go to Google, so the check means something. `electron/e2e.mjs` checks, on every build, that the app's languages loaded with nothing downloaded.

## Packaging

`npm run service:build` (electron/build-service.sh: Fornax4j Studio's build-server.sh and build-jre.sh, for Mail) runs the service's `installDist` (whose `checkRuntimeClasspath` fails the build if a test or container library, JUnit, Testcontainers, docker-java or the like, is on the runtime classpath: #9, or another database's stack drivine4j brings and Mail, on SQLite only, never loads: FalkorDB's client with Jedis, and the Neo4j driver's Netty and Reactor transport: #32; the Neo4j driver's own jar and `neo4j-bolt-connection` stay, as drivine4j 12 uses their value types on SQLite too, and HikariCP, which pools SQLite's connections), copies its jars, writes `classpath.txt` in the launcher's order, compiles `MailParentWatch` into `parent-watch.jar`, and jlinks a Java runtime with only the modules the jars use: `package.json`'s `mailService.jre.modules`, checked against `jdeps` (the build fails, printing both lists, when they differ), and `mailService.jre.runtimeModules`, the modules the service loads by name, which jdeps can't see: `jdk.naming.dns`, the JDK's DNS client, which sender pictures look BIMI records up with. electron-builder packs all of it as `resources/service`.

`npm run package:linux:installers` gives `release/liberation-mail-linux-x86_64.rpm`, `-amd64.deb` and `-x86_64.AppImage`. The rpm and deb install to `/opt/Liberation Mail` and the launcher under the Liberation Mail name. Mac (`dmg`, `zip`) and Windows (`nsis`) are built by the release workflow (below), on runners of their own: a runtime is jlinked only from a JDK of its own platform, so nothing is cross-built. A Mac build still needs its icon padded.

On Fedora, electron-builder's own fpm (which makes the rpm) needs `libcrypt.so.1`: `sudo dnf install libxcrypt-compat`, or point `LD_LIBRARY_PATH` at a copy extracted from that package.

## Releases (.github/workflows/release.yml)

To cut a release, tag a commit on main `vX.Y.Z` (the patch number only goes up: no `v1.2.3.1`, no suffixes) and push the tag. CI then:

1. **Plans**: refuses a tag of another form, or one on a commit main hasn't got, and checks `service/gradle/wrapper/gradle-wrapper.jar` against Gradle's published checksums (gradle/actions/wrapper-validation) before any build runs it. The distribution the wrapper downloads is pinned too: `distributionSha256Sum` in `gradle-wrapper.properties` (from services.gradle.org's `.sha256`, as on gradle.org/release-checksums); a Gradle upgrade updates both.
2. **Builds** on five runners, each its own OS and architecture: Linux x64 and arm64 (rpm, deb, AppImage), Mac arm64 and x64 (dmg, zip), Windows x64 (NSIS installer). Each stamps the tag's version into package.json (not committed), so the app, its About and the packages say it; builds the UI (`npm run build:electron`); builds the service and jlinks its Java runtime from that runner's Temurin 25 (`npm run service:build`, under bash: Git Bash on Windows); and packages with `electron-builder --publish never`. The Linux x64 leg also runs the service's tests (before the build), then `npm test` and `npm run electron:test` (under xvfb-run, after the service is staged).
   Each leg also writes **Mail's Google sign-in client** (#40) into the staged service before packaging, from the repository secret `MAIL_OAUTH_CLIENT_JSON` (Google's `client_secret.json` for Mail's desktop client, whole): checked first (JSON, an `installed` client, a `client_id` ending `.apps.googleusercontent.com`, a `client_secret` of letters, digits, `_` and `-`, so the mask covers it whole), its values masked in the log and never printed. After packaging, each leg checks the packed `resources/service/oauth-client.json` is the same file, byte for byte (or absent, when none was written). The secret is read on a tag or main only: a branch's dry run builds without it, with a notice, and its installers sign in only with a person's own client. **A tag release fails without it.** A repository secret rather than an environment's: Google doesn't treat a desktop client's secret as confidential (every installer carries it, readable by anyone who installs Mail, and PKCE protects each sign-in), so an environment's protection would guard little; and a job has one environment, which the Mac legs use for signing (`apple-signing`, below). To set or replace it (a maintainer, once): `gh secret set MAIL_OAUTH_CLIENT_JSON --repo liberation-data/mail < client_secret.json`.
3. **Smoke-tests each packaged app**: `MAIL_E2E_APP=<the unpacked app> MAIL_E2E_VERSION=<version> node electron/e2e.mjs` starts it on a temp database (under xvfb-run on Linux, in the background elsewhere), checks that it starts its own service on its own runtime, says the tag's version, and leaves no JVM at quit; then, when the leg bundled Mail's sign-in client, runs it again with no client of a person's own (no `MAIL_OAUTH_CLIENT`, a temp `user.home`) and checks its service signs in with the packed `resources/service/oauth-client.json` (from its log, which names the file, never what is in it; a leg without one says it skipped this).
4. **Sums**: every file gets a `.sha256` beside it, and all of them are in `SHA256SUMS`.
5. **Drafts the release**: a DRAFT GitHub Release on the tag, titled "Liberation Mail X.Y.Z", with every file and generated notes. A re-run replaces a draft's files; a published release is never touched.

CI never publishes. A person reads the draft (notes, files, sums), may try an installer, and presses Publish. A dry run is the same workflow run by hand (Actions › Release › Run workflow) on any branch: it builds, tests and sums package.json's version, keeps the files as the run's artifacts for 14 days (each leg's as `installers-<platform>`, and all of them with their sums as `liberation-mail-<version>`), and makes no release.

**Signing** (#19) is in the next section.

## Signing

**Mac: signed with Developer ID and notarized.** On a tag, or a run on main, the Mac legs run in the `apple-signing` GitHub environment, as Fornax4j Studio's `macos-signed.yml` and Drivine's `sign-notarize-macos` action do. Its deployment branches are main and `v*` tags, and it holds eight secrets:

| Secret | What it is |
| --- | --- |
| `APPLE_DEVELOPER_ID_P12_BASE64` | the Developer ID Application certificate and its key, a `.p12`, base64 |
| `APPLE_DEVELOPER_ID_P12_PASSWORD` | the `.p12`'s password |
| `APPLE_SIGNING_IDENTITY` | the identity's full name, `Developer ID Application: Name (TEAMID)` |
| `APPLE_TEAM_ID` | the team id |
| `APPLE_API_KEY_P8_BASE64` | an App Store Connect API key (`.p8`), base64, for notarytool |
| `APPLE_API_KEY_ID` | that key's id |
| `APPLE_API_ISSUER_ID` | its issuer id |
| `KEYCHAIN_PASSWORD` | any long random string: the password of the keychain the job makes |

With all eight, each Mac leg:

1. checks for them before it builds (a tag release fails here without them: no unsigned Mac file goes into a release);
2. after the build and its tests, makes a keychain of its own in the runner's temp folder and imports the certificate into it (deleted, with the decoded `.p12` and `.p8`, whatever happens, as soon as the dmg is stapled, so no signing key is on the runner when the app is checked and started);
3. signs the Mac native libraries inside the service's jars (sqlite-jdbc's and JNA's), which the JVM copies out and loads, and which Apple's notary service looks for inside jars (it fails if it finds none, or if such a jar is itself signed, as rewriting it would break that signature);
4. packages with electron-builder, which signs every Mach-O in the app with the hardened runtime, a timestamp and `electron/build/entitlements.mac.plist` (Electron and its helpers, and the jlinked runtime's `java`, `jspawnhelper` and dylibs), notarizes it with notarytool and staples it, then makes the dmg and zip from the stapled app;
5. signs, notarizes and staples the dmg;
6. verifies: `codesign --verify --deep --strict` on the app, `spctl -a -vv -t exec` and `xcrun stapler validate` on it, `stapler validate` and `spctl -a -t open` on the dmg, `stapler validate` and `spctl -t exec` on the zip's app, the app's team against `APPLE_TEAM_ID`, and the runtime's `java` and `libjvm.dylib` and the jars' libraries (as many as step 3 signed) signed with a Developer ID of that team and a secure timestamp (an ad-hoc signature fails); then the start test runs the signed app.

The entitlements are the ones Electron and HotSpot need under the hardened runtime, as Fornax4j Studio's: `allow-jit` and `allow-unsigned-executable-memory` (both write code at run time) and `disable-library-validation` (the JVM loads the native libraries sqlite-jdbc and JNA copy out of their jars).

A run by hand on another branch, or on main or in a fork without the secrets, builds the Mac app unsigned and says so in the log (a notice on the run): ad-hoc signed, without the hardened runtime, so it starts, but macOS asks before the first open of a download (System Settings › Privacy & Security › Open Anyway). Such a run makes no release.

**Windows: unsigned, for now.** There is no Windows code-signing certificate yet, so SmartScreen warns on the installer's first run: **More info › Run anyway**.

**Linux: signed by the package repository.** This workflow doesn't sign the rpm, deb or AppImage. The shared package repository (which doesn't carry Mail yet) signs what it serves with its own key, which dnf and apt check on install; a package downloaded from the release installs without a signature, as a downloaded rpm or deb always may.

## Tests

- `npm test` runs `electron/*.test.mjs` with the UI's tests: finding, starting and stopping the service (with real processes and HTTP servers), the scheme's file serving and proxy, the menus and keys, the Linux launcher, and the real staged JVM under MailParentWatch (skipped unless staged): it answers, is found on its database, and stops once its parent is SIGKILLed.
- `npm run electron:test` (electron/e2e.mjs) runs the app itself under `xvfb-run` (X11, and refused without xvfb-run, so no window opens on the screen; `MAIL_TEST_WINDOWS=background` elsewhere) on a temp database: the app's own service started, reached through the app's scheme and stopped at quit, and a service already on the database reused and left running. `MAIL_E2E_SHOTS=<dir>` keeps a picture of each window. `MAIL_E2E_APP=<executable>` runs a packaged app instead (`release/linux-unpacked/liberation-mail`; on Linux without Chromium's sandbox, as the unpacked tree has no setuid helper), its own service only, and `MAIL_E2E_VERSION` is the version it must say: the release workflow's smoke test.

## Shared with the other apps

Copied, and so candidates for a shared package of the house's Electron shells: `waitForServer`/`answers` (Drivine Studio and Fornax4j Studio's server-start.cjs; here `waitForService`), `ownPage`/`guardWindow` (Drivine Studio's server-start.cjs), `native-menus.cjs` (Drivine Studio's, Fornax4j Studio's app-menu.cjs is a third copy), the JVM backend start with a parent pid and SIGTERM at quit (Fornax4j Studio's main.cjs and backendCommand), and the jdeps-checked jlink (Fornax4j Studio's build-jre.sh).

**Open, from Quick Look.** `mailNative.openFile(id, name)` asks main.cjs, which fetches the file from the service itself, writes it (0600) into a folder of this run's made by `mkdtemp` (0700) in the temp directory, and hands it to `shell.openPath`. Only kinds a viewer or editor opens are handed over (`open-file.cjs`: pictures, PDFs, documents, text, sound, video, zip); a program, a script, a `.desktop` file or HTML is refused in words, and so is a file whose content starts as one (an executable's magic number, `#!`, a desktop entry, an HTML page or an SVG, in UTF-8 or UTF-16 and after any XML declaration, comments or doctype, or XML with a stylesheet a browser would apply) whatever its name says, since Linux opens by content too (an SVG named `.png` opens as an SVG). The folder stays after the app quits, as an app may still have the file open; the next start removes earlier runs' folders.
