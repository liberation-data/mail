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
2. **Start.** Otherwise `java … MailParentWatch serve --port <free port>`, with `MAIL_PARENT_PID` set to the app's pid. Packaged, the Java is the app's own (`resources/service/jre`); from source, `MAIL_JAVA`, `$JAVA_HOME/bin/java` or `java`. One retry on a new port if the first is taken in the meantime.
3. **Wait** for `/api/ready` to answer (60 s at most, 2 s an ask; it counts nothing, unlike the status, which takes seconds in a large mailbox), failing at once if the JVM exits first.
4. **Stop.** At quit the app sends SIGTERM and waits for the JVM to exit (SIGKILL after 5 s), then quits. If the app is killed or crashes, `MailParentWatch` sees the pid go (`ProcessHandle.onExit`) and exits the JVM: Fornax4j Studio's `FORNAX_STUDIO_PARENT_PID`, kept outside the service so `service/` needed no change. If the service stops while the app runs, a dialog offers to start it again; the page is then reloaded, unless messages wait in its Outbox. While any do (sent and not gone yet, or not sent), closing the window or quitting asks first, with Cancel the default (electron/outbox-guard.cjs).

## Sign-in

The service keeps the accounts (README, "Signing in"); the app asks it, `GET /api/accounts`, after the service starts and whenever the page says they changed (`mailNative.accountsChanged()`):

- **signed-out** (no account signed in): the window shows the first-run screen, Sign in with Google, instead of the mail. An account whose sign-in is gone from the keyring shows as signed out in Settings › Accounts, with Sign in again.
- **expired**: Gmail refused a refresh (`invalid_grant`, or a 401), as the service's log or the light `/api/sync/status?light=1`'s `lastError` says; checked every 30 s. A dialog says so once and points to Settings › Accounts; a later successful sync puts it back to signed-in.

A sign-in starts in the app, not the page: `mailNative.startSignIn()` asks main.cjs, which asks the service (`POST /api/accounts/sign-in`, with the run's secret) for Google's page and opens it in the system browser, only if it is `https://accounts.google.com/`. The page then asks the service every second how it went. Naming an account and signing out go through the page's `/api/accounts/<id>` (PUT, DELETE), which app-protocol.cjs passes on with the secret (`pageWrite`), as it does a send.

## The page (electron/app-protocol.cjs)

The built UI (`npm run build:electron`: `VITE_MAIL_SOURCE=service`, into `electron/ui`) is served on the app's own scheme, `mail-app://mail/`, with a Content-Security-Policy keeping it to its own files. `/api/*` is fetched from the service, path and query only (no cookies or origin), so the page's relative `/api/threads` works as it does through Vite's proxy. No port is opened for the UI and no web page in a browser can reach it. `window.mailNative.service()` gives the service's port anyway.

In development (`ELECTRON_DEV=1`, `npm run electron:dev`) the app starts its own Vite on a free port with `MAIL_SERVICE_URL` pointed at the service (vite.config.ts reads it; the default is still 5198), and leaves any dev server on 5199 alone. `MAIL_DEV_URL` uses a dev server you started instead.

## Menus, window and keys (electron/native-menus.cjs, from Drivine Studio)

- **Off a Mac** the app has no menu bar of its own: the page draws Desk's, whose app menu has About Liberation Mail and Settings… (Ctrl+,). The app answers the keys a native bar's roles would: Ctrl+Q, Ctrl+Shift+I, zoom and F11, but not Ctrl+R / Ctrl+Shift+R, which are Reply and Reply all.
- **On a Mac** the system menu bar carries the page's menus among the app's own, through a Desk `MenuHost` the preload exposes as `window.mailNative.menus`. The page doesn't pass it yet: `MailMenuBar` needs `host={window.mailNative?.menus}` on a Mac (one line in `src/app.tsx`, left for after milestone 2). Until then a Mac gets the app's own menus with the system's About.
- **Window title**: the page's title names the window and the app (`“invoices” — Liberation Mail`) as a browser tab needs; the app's window drops the app name, so it names only the thing shown (HIG).
- **Linux launcher**: `liberation-mail.desktop`, the executable and the window class are all `liberation-mail` (never `mail`, which is mailx's command). The settings folder is `liberation-mail` too: `~/.config/mail` is the service's sign-in, and a Mac's `~/Library/Application Support/Mail` is Apple Mail's.
- **Icon**: `electron/build/icon.png` and `icons/*`, rendered from `public/favicon.svg` (the tray on blue). A placeholder until Mail has a designed icon.

## Packaging

`npm run service:build` (electron/build-service.sh: Fornax4j Studio's build-server.sh and build-jre.sh, for Mail) runs the service's `installDist` (whose `checkRuntimeClasspath` fails the build if a test or container library, JUnit, Testcontainers, docker-java or the like, is on the runtime classpath: #9), copies its jars, writes `classpath.txt` in the launcher's order, compiles `MailParentWatch` into `parent-watch.jar`, and jlinks a Java runtime with only the modules the jars use: `package.json`'s `mailService.jre.modules`, checked against `jdeps` (the build fails, printing both lists, when they differ). electron-builder packs all of it as `resources/service`.

`npm run package:linux:installers` gives `release/liberation-mail-linux-x86_64.rpm` and `.AppImage`. The rpm installs to `/opt/Liberation Mail` and the launcher under the Liberation Mail name. Mac (`dmg`, `zip`) and Windows (`nsis`) have config only: neither is built or signed yet, and a Mac build needs its icon padded and a jlinked runtime from a Mac JDK.

On Fedora, electron-builder's own fpm (which makes the rpm) needs `libcrypt.so.1`: `sudo dnf install libxcrypt-compat`, or point `LD_LIBRARY_PATH` at a copy extracted from that package.

## Tests

- `npm test` runs `electron/*.test.mjs` with the UI's tests: finding, starting and stopping the service (with real processes and HTTP servers), the scheme's file serving and proxy, the menus and keys, the Linux launcher, and the real staged JVM under MailParentWatch (skipped unless staged): it answers, is found on its database, and stops once its parent is SIGKILLed.
- `npm run electron:test` (electron/e2e.mjs) runs the app itself under `xvfb-run` (X11, and refused without xvfb-run, so no window opens on the screen; `MAIL_TEST_WINDOWS=background` elsewhere) on a temp database: the app's own service started, reached through the app's scheme and stopped at quit, and a service already on the database reused and left running. `MAIL_E2E_SHOTS=<dir>` keeps a picture of each window.

## Shared with the other apps

Copied, and so candidates for a shared package of the house's Electron shells: `waitForServer`/`answers` (Drivine Studio and Fornax4j Studio's server-start.cjs; here `waitForService`), `ownPage`/`guardWindow` (Drivine Studio's server-start.cjs), `native-menus.cjs` (Drivine Studio's, Fornax4j Studio's app-menu.cjs is a third copy), the JVM backend start with a parent pid and SIGTERM at quit (Fornax4j Studio's main.cjs and backendCommand), and the jdeps-checked jlink (Fornax4j Studio's build-jre.sh).

**Open, from Quick Look.** `mailNative.openFile(id, name)` asks main.cjs, which fetches the file from the service itself, writes it (0600) into a folder of this run's made by `mkdtemp` (0700) in the temp directory, and hands it to `shell.openPath`. Only kinds a viewer or editor opens are handed over (`open-file.cjs`: pictures, PDFs, documents, text, sound, video, zip); a program, a script, a `.desktop` file or HTML is refused in words, and so is a file whose content starts as one (an executable's magic number, `#!`, a desktop entry, an HTML page or an SVG, in UTF-8 or UTF-16 and after any XML declaration, comments or doctype, or XML with a stylesheet a browser would apply) whatever its name says, since Linux opens by content too (an SVG named `.png` opens as an SVG). The folder stays after the app quits, as an app may still have the file open; the next start removes earlier runs' folders.
