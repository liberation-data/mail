# Mail

A Mac-like mail app built on [Desk](https://github.com/liberation-data/desk), [Drivine](https://github.com/liberation-data/drivine) and [Fornax4j](https://github.com/liberation-data/fornax4j). Private, a Liberation Data product. The plan is in ops issue.

**This is the UI prototype.** All the mail in it is made up, and the AI is simulated: plain-English search, picture descriptions, summaries and drafts are stand-ins that name the local model that will do each job. No mail leaves the computer, because there is no mail.

```
npm install
npm run dev          # http://localhost:5199
npm run typecheck
npm test             # vitest: the search and store logic
node scripts/shots.mjs shots    # screenshots in a headless Chrome (dev server running)
```

## Real mail: the Mail service

`service/` is the local JVM service that syncs Gmail (and IMAP accounts, below) into a [Drivine](https://github.com/liberation-data/drivine4j) graph on one SQLite file (`~/.local/share/mail/mail.db`) and serves the UI on `127.0.0.1:5198`. Milestone 1 was headers only, read-only: every message's From, To, Cc, Subject, date, labels and snippet. Bodies and attachments are milestone 2.

```
cd service
./gradlew installDist
build/install/mail-service/bin/mail-service sync      # first sync (resumable: run it again to carry on), then incremental
build/install/mail-service/bin/mail-service serve     # the API, syncing every 2 minutes; --no-sync for the API alone
build/install/mail-service/bin/mail-service status    # counts
VITE_MAIL_SOURCE=service npm run dev                  # the UI on the service's threads (Vite proxies /api)
MAIL_BENCH=40000 ./gradlew test --tests '*SaveFetchedBench*'   # times saving batches of 200 in a made-up 40k-message store
```

The first sync of a 30k-message mailbox took about 90 minutes: Gmail held this project to about 5 messages a second ("Units per minute per user"), well under its documented 250 units/s. `MAIL_GMAIL_UNITS` (35 a second) and `MAIL_GMAIL_CONCURRENCY` (4) raise the pace where a project allows more. A stopped sync carries on where it was when run again.

**Threads from headers.** Each message's Message-ID, In-Reply-To and References are kept, and the graph links messages by them: a `Message` IS a `MessageId` (two accounts holding the same message share it), and a `MessageId` REPLIES_TO the one it answers and REFERS_TO each of its references, held or not. Mail stored before these headers were kept has them read again in the background, read-only, up to 1,000 messages a sync run (5 quota units each, as a metadata fetch), so a 30k mailbox catches up in two to three hours; `threadingToRead` in the status counts what's left. Mail deleted for good takes its body, files and search index entries with it; mail deleted for good, or an account signed out of, leaves no Message-ID behind that no message left holds or points at. Threads whose messages are the same message (in two accounts) or answer or refer to one another make one conversation, kept on each `Thread` as `conversation` (the smallest thread id among them) as messages are linked; mail linked before conversations were kept is joined once per account. The app lists one row for each conversation (in one account's own mailbox, of that account's threads only, and a reply from there answers those), shows each message once (reading it marks every copy read), and an action on the row reaches the threads it stands for in that list: archiving from the Inbox leaves a copy already in the Trash where it is. Gmail's own threads stay as they are.

**Signing in.** The desktop app signs in from the window: Sign in with Google on first run, and Add account in Settings › Accounts. Google's page opens in the browser, and its answer comes back to a listener the service opens on 127.0.0.1 for that sign-in alone (PKCE and a state check; RFC 8252). Mail asks for `gmail.modify`: read, send, label and move to Trash, but not delete for good or change Gmail's settings. It needs Mail's OAuth client, Google's `client_secret.json` for a desktop client, at `~/.config/mail/client_secret.json` (`MAIL_OAUTH_CLIENT`).

Each account's sign-in is kept in the system keyring (Secret Service on Linux, the Keychain on a Mac, Credential Manager on Windows), under "Liberation Data Mail"; on a machine with none, or with `MAIL_SECRETS=file` (the end-to-end tests), in `sign-ins.json` beside the store, readable only by you. The accounts are in `accounts.json` beside the store, with the name an account sends as when it has its own; the service's settings, among them the one name every other account sends as, are in `preferences.json`. Settings › Accounts starts with Your name, for every account; each account's Use a different name for this account switch gives it its own. With neither, mail goes out under Gmail's name for you, or the address alone. A Mail that had a name on each account moves it, at the first start, to the one name when every named account had the same one; names that differ stay each account's own. A `~/.config/mail/token.json` from before (google-auth's format) is moved into the keyring at the first start and then left alone: delete it once Mail works. The command-line `sync` and `bodies` still read that file (`MAIL_TOKEN`). Signing out stops the account's sync, removes its sign-in and everything of it on this computer (mail, files and search index), and then withdraws Mail's access at Google (its refresh token revoked; a sign-in to the same address meanwhile waits for it, as the revoke ends the whole grant); if that fails (offline, say), Settings says where the user can remove it.

**IMAP: Zoho Mail, iCloud Mail and other servers (reading).** Settings › Accounts › Add account offers Google, Zoho Mail, iCloud Mail or another IMAP server. Mail asks for the address and an app password, logs in once to check them, and keeps the password in the keyring like a Google sign-in (as `imap:<address>`); it is never logged or written to `accounts.json`, which keeps the account's servers. Signing out forgets the password and removes the account's mail from this computer; there is nothing to revoke.

- **Zoho Mail**: `imap.zoho.<data centre>` (com, eu, in, com.au), port 993, SSL; `smtp.zoho.<data centre>`, 465, SSL. An address on your own domain tries Zoho's paid-plan servers (`imappro.zoho.*`, `smtppro.zoho.*`) first, then the free ones. IMAP access must be on in Zoho Mail (Settings › Mail accounts › IMAP); with two-factor authentication, use an app password (accounts.zoho.com, Security › App passwords). The sheet gives the steps, in the providers' own words, with a button that opens the page in the browser.
- **iCloud Mail**: `imap.mail.me.com`, 993, SSL; `smtp.mail.me.com`, 587, STARTTLS. Always an app-specific password (account.apple.com, Sign-In and Security › App-Specific Passwords). For an icloud.com, me.com or mac.com address the username is tried as the address's own part (as Apple's help says), then the whole address.
- **Another server**: its IMAP (and SMTP, kept for sending) names, ports and security (SSL/TLS or STARTTLS). No TLS only for a server on this computer, so a password never crosses the network in the clear.

What works: Inbox, Sent, Drafts, Archive, Trash and Junk (found by SPECIAL-USE, else by their usual names) are synced every 2 minutes by UID, with UIDVALIDITY checked (a change reads that folder again); new mail, read and flag changes made elsewhere, and messages removed. Each message is stored as a Gmail one is, with labels from its folder and flags, so the lists, counts, the unified Inbox, conversations (by Message-ID), bodies, files, the 14-day preload and search work the same. Mail reads with EXAMINE and BODY.PEEK, so it never marks anything read on the server. What doesn't yet: read, flag, Archive, Trash and Undo (the window puts the change back and says so), sending (Compose says so), and push (IDLE). Quiet has nothing to sort on IMAP. A password the server turns down isn't tried again: Settings › Accounts says so on the account (its state `refused`), and Sign in again… asks for a new one (the account's address and servers filled in), which replaces the kept password and starts the sync again.

The API:

- `GET /api/threads?place=inbox|quiet|flagged|sent|drafts|archive|trash&limit=100&before=<epoch ms>`: thread summaries, newest first, each with its messages' headers (`messageId` among them) and snippets and its `conversation` (see Threads from headers), `next` for the page after, `total` (the place's threads) and `totals` (each account's, by address: the counts under each account in the sidebar).
- `GET /api/threads/<id>`: one thread.
- `GET /api/sync/status`: the first account's mailbox totals, what is stored, each place's count, the sync's phase and historyId; every account's the same under `accounts`.
- `GET /api/accounts`: each account (address, name, `state`: `signed-in`, `signed-out`, or `refused` when its IMAP server turned down the password; `provider`, and for IMAP `service`, Zoho's `region`, and another server's `server`: names, ports, security and username, never the password), whether the app can sign in, and the latest sign-in's progress. `POST /api/accounts/sign-in` starts one and gives Google's page; `POST /api/accounts/imap` (JSON `email`, `password`, `provider` `zoho|icloud|other`, and `region`, or `imapHost`, `imapPort`, `imapSecurity`, `smtpHost`, `smtpPort`, `smtpSecurity`, `username`) adds an IMAP account after logging in to check, or says what to do (401: the server turned the password down); `PUT /api/accounts/<id>` (JSON `name`) gives one a name of its own over the one name (null clears it); `DELETE /api/accounts/<id>` signs out, giving `revoked`: whether Mail's access at Google was withdrawn. These need the app's secret, as a send does. The lists hold every account's mail, each thread naming its `account`.
- `GET /api/preferences`: the settings the service acts on itself (`ownRepliesRead`, on by default; `name`, the one name every account without its own sends as, null for none); `PUT /api/preferences` (JSON with any of them: `ownRepliesRead` true or false, `name` text or null) changes them, and needs the app's secret.
- `POST /api/send` (JSON: `to`, `cc`, `subject`, `text`, `html`, `inReplyTo`, `sendId`, `retry`, `account`): sends through Gmail's `messages.send`. It needs the `X-Mail-Secret` header to equal `MAIL_SERVICE_SECRET` (at least 32 characters), which the desktop app makes each run and adds to sends, changes to threads and account changes only; a service started without one sends and changes nothing. The token's scopes must allow sending (`gmail.send`, `gmail.compose` or `gmail.modify`). Each message is sent once however often it is asked (`sendId`, made by Compose and kept for its retries): a retry while it is still going waits for it, one after it went gives the sent id, and one after Gmail's answer was lost looks for it in Gmail by the Message-ID the send id gave it, and never sends blind. What was sent is kept in memory for a day; a retry (`retry`) the service has no outcome for (restarted since, or a day later) is looked for the same way before it is sent, as good a guard as Gmail's search by Message-ID.
- `POST /api/threads/change` (JSON: `threads`, 1 to 500 ids, and any of `unread`, `flagged`, `mailbox` `inbox|archive|trash`, `quiet` `none|newsletter|notification`): makes Mail's changes in each thread's Gmail. Read marks every message read and Unread the latest; Flag stars the latest and Unflag every one; Archive removes INBOX; Trash and back are Gmail's `threads.trash` and `threads.untrash` (nothing is deleted for good); out of Quiet is Gmail's Primary category. Each thread's labels are then stored as Gmail holds them. It needs the secret, as a send does, and answers `{failed: [{id, error}]}`: the window puts those back and says why. A label change is retried after a dropped connection or a server error too (twice, as a send turned away for the rate is), since it can be made twice to no harm, but none starts after 45 s: threads not reached by then fail untouched, so nothing changes in Gmail after the window has put it back.

## The desktop app

`electron/` is Mail as a desktop app, in the house pattern of Drivine Studio and Fornax4j Studio. It starts the Mail service on a free port on 127.0.0.1 (or uses the one already serving the same database, and leaves that running), waits for it to answer, and opens a window on the UI in service mode; the page's `/api/*` goes to the service through the app, so the page needs no port. Quitting stops the service it started; so does killing the app (`electron/MailParentWatch.java` stops the JVM once the app's pid has gone). See [docs/DESKTOP.md](docs/DESKTOP.md).

```
npm run service:build      # the service's jars and a jlinked Java runtime, in electron/service
npm run build:electron     # the UI in service mode, in electron/ui
npx electron .             # the app, on the built UI
npm run electron:dev       # the app on its own Vite dev server (hot reload), pointed at the service it started
npm test                   # includes electron/*.test.mjs: service start, reuse and stop, the app's scheme, menus
npm run electron:test      # the app end to end under xvfb-run, on a temp database: no window on the screen
npm run package:linux:installers   # release/liberation-mail-linux-x86_64.rpm and .AppImage
```

With no account signed in, the window shows Sign in with Google instead of the mail; when Gmail stops taking a sign-in, a dialog says so and points to Settings › Accounts.

## What to try

- **Swipe** a row in the list with two fingers on a trackpad (touch works too). A short swipe opens a button; a long one, past about 70% of the row, commits when you let go, after a felt detent just past the button. Left is Trash, right is Flag. A click on an open button acts too (Trash's once it has stopped moving). Every action has Undo: the toast, Edit > Undo, or Ctrl/⌘Z.
- **Opening a thread:** a read thread opens its newest message. An unread one opens what arrived since your own last reply (the newest two if you haven't written), and the list scrolls to the first of them, so the new message is in sight in a long thread.
- **Search in plain words:** "photos of nature", "from Tess this week", "unread invoices", "pictures of dogs". The chips show what was understood.
- **Search, in place**: type in plain words; All | Messages | Media chooses what kind. Questions get an answer card. Escape leaves the search. Ctrl/⌘ Enter (or Open in window, by the count) opens the search in a window of its own.
- **Several accounts:** the sidebar's Inbox, Sent and the rest hold every account's mail together; with more than one signed in, each account also has its own Inbox, Drafts, Sent, Archive and Trash under a short name from its domain (Gmail, Northwind; with the address's own part, or the whole address, when two would share one). A reply sent from one of your accounts into another, with someone else on it, arrives read (Settings › Accounts turns it off); notes to yourself and first messages stay unread.
- **Media** (sidebar, under Sorted for you, or Ctrl/⌘ Alt T): every picture and file, filling the window beside the sidebar (the list is for mail). Above the grid, All | Photos | Documents (PDFs, office, text and spreadsheet files) | Other picks the kind, and Search Media finds files by name, message subject and sender, and in the prototype by what is in the pictures (real pictures wait for the vision model); Find in mail goes to Search Media there, and choosing Media again starts afresh. Opening one shows its message, with a way back; Next and Previous message go through the messages of the files shown.
- **No dock**: New message is the button by the search field (and File › New message); Window › Liberation Mail (Ctrl/⌘ Alt 0) brings the main window back once closed.
- **From:** with more than one account signed in, a new message or a forward chooses the account it goes from; a new message starts from the account whose mailbox the Mail window in front shows, else the first. A reply goes from the account holding the message it answers.
- **Quiet:** newsletters and notifications are moved out of the Inbox and kept in Quiet. The (i) explains why.
- **Summaries** on long threads, and **Draft a reply** when replying.
- **People:** click a name in a message to see everything with that person.
- Settings (Ctrl/⌘ ,) has Accounts, Reading, Quiet and On-device AI, plus Desk's Appearance (light, dark, and the Mac, GNOME and Windows looks).

## Next

Next: Gmail sync, the Drivine store and Fornax4j models behind this UI: see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).
