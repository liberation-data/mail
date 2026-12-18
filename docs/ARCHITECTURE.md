# Mail: what the real app needs behind this UI

The prototype fakes everything below the React components. This is what replaces each fake. The sketches are shapes to start from, not settled APIs; **Open:** marks what nobody has decided yet.

```
 Desk UI (browser tab or Electron)          Mail service (local JVM)              fornax-server (own process)
 ─────────────────────────────────          ─────────────────────────────          ───────────────────────────
 React components                            MailProvider (Gmail, Graph, IMAP)     models by role, load/unload/pin
 MailClient  ── HTTP + WebSocket ─────────▶  Store on Drivine (graph + vectors) ◀─ shared by Studio, Worlds, Mail
 (thin: views, commands, optimistic UI)      Search, Models port  ─── HTTP ──────▶
```

## Where things run

The UI stays a Desk app: it renders, keeps the selection, and sends commands. Everything that touches mail, the graph or a model runs in a **local JVM service** (Drivine and Fornax4j are Java), reached on `localhost` over one thin API: HTTP for queries and commands, a WebSocket for changes pushed to every open window (new mail, a step done or undone elsewhere).

```ts
interface MailClient {
  threads(view: ViewId, opts?: { unreadOnly?: boolean; cursor?: string }): Promise<Page<ThreadSummary>>
  thread(id: ThreadId): Promise<Thread>
  search(query: string, scope: 'all' | 'messages' | 'media'): Promise<SearchResult>
  apply(op: Operation): Promise<{ stepId: string }>   // move, flag, read… (see Store)
  undo(stepId: string): Promise<void>
  send(draft: Draft): Promise<void>
  draft(threadId: ThreadId): AsyncIterable<string>    // streamed, as the prototype fakes
  models(): Promise<ModelsStatus>
  changes(): WebSocket                                 // ThreadChanged, StepDone, ModelsChanged
}
```

Fakes today: `src/store.ts` (in-memory state + `useSyncExternalStore`), `src/search.ts`, `src/data.ts`. The component code should only need `useThreads()` and friends swapped for hooks over `MailClient`. The desktop app starts the service itself, or uses one already running on the same database (see [DESKTOP.md](DESKTOP.md)). **Open:** how a browser-tab UI authenticates to it (a local token, as for fornax-server?).

## MailProvider

```ts
interface MailProvider {
  readonly kind: 'gmail' | 'graph' | 'imap' | 'jmap'
  /** First run: pages of everything, newest first. Then only what changed since the cursor. */
  sync(account: AccountId, cursor: SyncCursor | null): AsyncIterable<SyncBatch>   // { upserts, deletes, labels, next: SyncCursor }
  fetchMessage(id: ProviderMessageId): Promise<RawMessage>                       // RFC 822 or provider JSON
  fetchAttachment(message: ProviderMessageId, part: string): Promise<Blob>
  modify(ids: ProviderMessageId[], change: { addLabels?: string[]; removeLabels?: string[]; read?: boolean; flagged?: boolean; mailbox?: MailboxId }): Promise<void>
  send(message: OutgoingMessage): Promise<ProviderMessageId>
}
```

One adapter per provider, in order: **Gmail** (REST API; `history.list` from the last `historyId` for incremental sync, a full resync when Gmail says the id is too old), then **Microsoft Graph** (delta queries), then **IMAP** (UIDVALIDITY + UID, CONDSTORE/QRESYNC where offered) and **JMAP** (`Email/changes`). Every id the store keeps is the provider's own stable id, namespaced by account (`gmail:<account>:<messageId>`), so a resync matches rather than duplicates. Mailboxes map onto each provider's model: Gmail labels (INBOX, TRASH, STARRED…), Graph folders and flags, IMAP folders and `\Flagged`/`\Seen`. On Gmail, Quiet is Gmail's own categories (Promotions; Social, Updates, Forums), out of Quiet is Primary, and Archive removes INBOX. OAuth and token storage are settled: Google's sign-in in the browser (RFC 8252), every sign-in in the system keyring (README, "Signing in").

**IMAP (milestones A to D: reading, changes, sending and push; Zoho Mail, iCloud Mail, any server).** In the service each account's run is four small parts: a sync (`MailSync`), a content source behind the one `ContentFetcher` (`ContentSource`), an outbox and a thread changer. Gmail's are `SyncEngine`, `GmailContent`, `GmailOutbox` and `ThreadChanges`; IMAP's are `ImapSync`, `ImapContent`, `ImapOutbox` and `ImapChanges`. Account ids name the provider (`gmail:<address>`, `imap:<address>`); an IMAP message's provider id is `<folder role>.<UIDVALIDITY>.<UID>`, and each starts as its own thread, joined into conversations by Message-ID (a reply from a mail app that sends no threading headers, by its subject: README, "Threads from headers"). Folders are chosen by SPECIAL-USE, else by name, and their place is kept on an `ImapFolder` node (UIDVALIDITY, last UID). Each round fetches every UID and its flags (`FETCH 1:* (UID FLAGS)`) to find removals and flag changes, then the headers of what isn't stored, newest first; CONDSTORE/QRESYNC can make that cheaper later. A message's folder and flags become Gmail-style labels (INBOX, SENT, DRAFT, TRASH, SPAM, UNREAD, STARRED; Archive is no folder label), so the store, places and counts are the same code. **Archive on IMAP is the server's Archive folder** (SPECIAL-USE `\Archive`, else one named Archive); **Quiet has nothing on IMAP** (no categories), so IMAP mail never goes to Quiet until a local rule or model sorts it. **Changes (milestone B)** are `STORE ±FLAGS` for \Seen and \Flagged, and moves between INBOX, the Archive folder and the Trash: `MOVE` where offered, else `COPY` + `\Deleted` + `UID EXPUNGE` (UIDPLUS), else a plain `EXPUNGE` only when nothing else in the folder is marked \Deleted (otherwise left marked). A server with no Archive folder is said so in words; Mail makes none. A moved message gets its new UID (MOVEUID/COPYUID, else found by Message-ID among the UIDs from the folder's UIDNEXT before the move) as its provider id in place, so message and thread ids stay and the window never sees it vanish and come back; the sync compares each folder with the store under the changes' lock (`ImapConnection.changing`), re-reading what is stored if a change was made since its round began, so it never sees a move half made. Out of the Trash, Undo's `archive` puts a draft (`\Draft`) back in Drafts and other mail the account sent back in Sent. Quiet: refused in words for now (nothing to keep it in). **Sending (milestone C)** is `ImapOutbox` behind the same `OnceOutbox` as Gmail's (one send per send id; a lost answer looked for by Message-ID, here in Sent). Both outboxes build the message the same way (`SendRequest.recipients`, `SendRequest.message`, `Outgoing.rfc5322`); IMAP's goes over SMTP with Angus's transport (`sendMessage`, so the Message-ID stays the one made from the send id), signing in with the app password (iCloud's SMTP with the whole address). The copy in Sent is looked for, not assumed: Sent is searched for the Message-ID a few times after the send (longest for Zoho, which files SMTP mail itself; one short look for iCloud, which doesn't), and the exact bytes sent are APPENDed, `\Seen`, only when it isn't found; the copy (by APPENDUID or the search) is then stored at once under the changes' lock, so it is in Sent and its conversation before the send is answered (or, past the send's 45 s, just after). The trade: a server filing its copy later than the last look leaves a duplicate, never a missing copy. Failures sort into surely-not-sent (connect, sign-in, a 4xx/5xx reply: `NotSentException`, `SendRefusedException`) and maybe-sent (the connection lost mid-handover: `SendUncertainException`). A password only SMTP turns down (5xx; a 4xx sign-in reply is a not-sent send, nothing more) isn't tried again until the account is signed in to again, and shows as the account state `send-refused` (`ImapOutbox.refused`): mail still comes in and the account stays in From. **Push (milestone D)** is `ImapIdle`: a second connection per account (its own `ImapConnection`, same settings and keyring password) that EXAMINEs INBOX and waits in IDLE (RFC 2177), never the shared connection, which IDLE would block. EXISTS, EXPUNGE or FETCH (flags) during IDLE only wake the account's sync (its `syncNow` queue), debounced by 1 s so a burst syncs once; the sync stays the one source of truth, and what it stores reaches the windows as every change does (the store's `Changes`, sent on as `GET /api/events`). Only when CAPABILITY offers IDLE; otherwise the 2-minute rounds alone, as before. IDLE is ended with a NOOP and begun again every 10 minutes (servers may drop it after 30); the connection's read timeout is 2 minutes, which Angus ignores while in IDLE but which ends a connection that doesn't answer the renewal's DONE, so one that died silently (a NAT drop) is found within about 12 minutes. A dropped connection is made again after 1 s, 2 s, 4 s… up to 5 minutes (back to 1 s after a connection that lasted a minute), and the sync woken once it is back. A refused password, or none stored, stops it until the account is signed in to again (a new run); only the error's kind is logged. Its thread is a daemon's, and the run's stop closes its connection on a thread of its own (a dead connection's close can take its read timeout). **Open:** whether a local Quiet label should be kept for IMAP mail (the sync would have to keep it through relabelling).

## Local store on Drivine

```
(:Account)-[:OWNS]->(:Thread)<-[:IN_THREAD]-(:Message)-[:HAS_ATTACHMENT]->(:Attachment)
(:Person)-[:SENT]->(:Message)-[:TO|CC]->(:Person)
(:Thread|:Message)-[:LABELLED]->(:Label)      // INBOX, TRASH, quiet:newsletter, user labels
(:Message)-[:IS]->(:MessageId)-[:REPLIES_TO|REFERS_TO]->(:MessageId)   // by Message-ID, In-Reply-To, References
(:Thread {conversation})                      // smallest thread id of the threads those links join
(:Message {subjectKey})                       // subject without Re:/Fwd:/[tag]: joins header-less replies only, in one account (JWZ)
(:Split)-[:SPLITS]->(:Message)                // Move to a new conversation: the person's decision, per account
(:Thread {split})                             // a part of a provider thread holding a split's messages: <thread>:s:<message>
```

**Splitting a conversation** (`MailStore.splitOff`, `rejoin`; `store/Splits.kt`). A `Split` names a message by its node id (stable through a resync and an IMAP move). Placement (`place`) runs wherever messages are stored or regrouped: a message under a split (itself, a copy of it by Message-ID in the same account, or the side of the nearest message it answers or refers to that its account holds, by the reply graph rather than dates: a batch is placed again until nothing moves, so a reply dated before what it answers follows it) goes into the part `<provider thread>:s:<split message>` of its provider thread, otherwise its provider's thread; moved messages take their bodies' and files' `threadId` with them (search hits are mapped to their message's thread as they are read, as the FTS index keeps the old one). Joins never cross a split: header and subject links join two threads only when both are on the same side (`Splits.sideOf`), so a reply's References naming the messages before the split don't pull the parts back together, and a full rebuild (`joinStoredConversations`, `joinStoredSubjects`) keeps it. A split whose message is deleted (`deleteMessages`) is forgotten as an Undo would. A part's thread carries its split's id (`ThreadNode.split`, the thread JSON's `split`), for the app's Move back to the original conversation, which is `rejoin`. A split or its Undo works out the touched conversation's threads again (`regroup`: place, forget their `conversation`, join again, summarise; an emptied thread goes). The provider's thread is never changed: a Gmail thread held as more than one thread here is changed a message at a time (`ThreadChanges`, `MailStore.sharesProviderThread`). Per account: another account's copy stays in its own conversation. **Open:** whether a header-less reply that only shares the subject with a split-off message should follow it (today it joins nothing across the split).

**Files and thumbnails.** An `Attachment` keeps `localPath` (its file under `files/`, once fetched) and `thumbPath` (its thumbnail beside it, `<hash>.thumb.jpg`), or `noThumb` when none can be made, so it isn't tried again. `ContentFetcher` fetches files ahead by Settings' `downloadAttachments` (`Download`: all, recent = 90 days, opened = none; `Preload`), each with its thumbnail (`Thumbs`); a file fetched because it was opened gets its thumbnail just after, on a thread of its own. **A file's kind** is decided once, in the service: `FileKind.of(type, name)` gives photo, pdf, text or file (the type trimmed, lower case, without parameters; by the name's ending when the type is none or `application/octet-stream`; a photo is a picture the window shows, AVIF and ICO included; HEIC/HEIF, TIFF and SVG are files, HTML is never text). Each of a thread's files carries it as `kind`, and the app shows the file by it, with no rules of its own (made-up mail's kinds are written in `src/data.ts`). `FileKind.drawable` is narrower: the PDFs and the photos Java reads (not AVIF or ICO, shown as themselves); `Thumbnailer` hands nothing else to a reader, `/pages` serves only PDFs, and `/content` opens in place only photos, PDFs and plain text (its type read as `FileKind.type` reads it and sent as that base type, no parameters; anything else downloads). `Thumbnailer` draws them: javax.imageio (TwelveMonkeys' WebP and JPEG readers added) for pictures, PDFBox for a PDF's first page, every draw on a drawing thread with a time limit and at most two at once, so a bad file costs a thumbnail, never the fetch. `Thumbs.backlog` gives files kept before thumbnails theirs, once, at the service's start. Quick Look (`src/quickLook.tsx`) is a Desk window of its own (`preview`, one at a time, titled with the file's name), not a sheet: a preview is a thing to look at beside the mail, and must not block the reader. Its PDF pages are drawn by the service (`/pages/<n>`) rather than the browser's PDF viewer, which Chrome won't run in a sandboxed frame and which would need the desktop app's plugins turned on; drawn pages look the same in a tab and in the app, and run nothing from the PDF. Drawn pages are kept in memory (`PageCache`: 32 MB, least recently shown let go first, by file id and page, as a file's content never changes under its id), looked up only after the account and PDF checks; a page the service was too busy to draw (503) is asked for again a few times (`whenFree`). Open goes through the desktop app (`electron/open-file.cjs`): the page names the file by id, never bytes or a path.

**Plain-text bodies.** The reader never shows a text/plain body as HTML: `src/plainText.ts` reads it into blocks (Desk's `parsePlain` for paragraphs, lists and nested `>` quotes; on top, the "wrote:" line in English, German, French, Spanish, Italian, Dutch and Swedish forms kept with its quote (not a sentence such as "Here's what she wrote:"), the signature after `-- ` (not a `--` inside a ``` code block), quotes deeper than 32 levels drawn at the 32nd (each line's marks counted as parsePlain peels them, in one pass; a body parsePlain still fails on is drawn as one paragraph of its text), and `linkify`, which links only http(s) and mailto addresses), and `src/plainView.tsx` draws them as React text, escaped, with the quote bars of the HTML frame's quotes (`mailHtml.ts`) in Desk's tokens. A `format=flowed` part (RFC 3676) is joined back into its paragraphs by the service as it is fetched (`Flowed`, through `Mime.bodyText`, for Gmail and IMAP alike: soft breaks joined within a quote level, never across an empty line or a `-- ` signature line, stuffing and `delsp=yes` spaces taken off, after the transfer encoding and charset are read), so the store, search and snippets have the writer's paragraphs; bodies stored before this keep their cut lines until fetched again.

**Snippets.** Every snippet is made by `html/Snippets` from the words the reader shows, never markup: Gmail's own (unescaped; one holding markup has it taken out) or, for a message that came without one (IMAP), its body's text/plain part (quoted lines left out), else its HTML's visible words, a hidden preheader first. A text/plain part that is really HTML (it starts with markup) is kept, searched and snippeted as its words (`plain = false`). `SnippetRepair` makes snippets and bodies stored before this (#27) again at each start, in the background, in bounded batches, writing only what changes, until a run finishes; a file beside the database (`snippets-repaired-<n>`, `Snippets.RULES`) then says so, and later starts read nothing; raising `RULES` when the rules change runs it again.

```ts
type Operation =
  | { op: 'move'; ids: ThreadId[]; to: MailboxId }
  | { op: 'flag'; ids: ThreadId[]; flagged: boolean }
  | { op: 'read'; ids: ThreadId[]; read: boolean; undoable: boolean }
  | { op: 'quiet'; ids: ThreadId[]; quiet: QuietReason | null }

interface Store {
  apply(op: Operation): Step                 // { id, label, inverse: Operation }
  undo(stepId: string): void                 // applies step.inverse
  threadsIn(view: ViewId, opts): Page<ThreadSummary>
  thread(id: ThreadId): Thread
}
```

The prototype's `store.ts` is the shape: one `change(label, ids, patch)` per user step, an undo stack capped at 50, `markRead` outside the stack. In the real store each step is written to the graph at once (the UI is optimistic: it shows the change before the provider has it), its **inverse** operation is kept as the undo entry, and the forward operation goes on a per-account **outbox** queue that the `MailProvider` drains. Undo applies the inverse locally and queues it too; if the forward op has not left yet, the two cancel in the queue. The prototype already keeps only the changed threads per step, so undo never reverts a later unrelated change (a message read since); inverse operations keep that property. Sync results merge under local pending ops (pending wins until the provider confirms). Views (Inbox, Flagged, Quiet, Media) are graph queries, not stored lists, as `threadsIn` is today. Today there is no outbox: the window sends each step to the service (`POST /api/threads/change`) at once, a thread's steps in order, Undo as the step back; a change Gmail refuses is put back in the window, said in a toast, and the thread loaded again as Gmail holds it. **Open:** whether the undo stack lives in the service (shared by windows, survives a reload) or per window.

## Search

```ts
interface Filters {                          // as in src/search.ts
  from?: { label: string; ids: PersonId[] }
  has?: 'photo' | 'pdf' | 'attachment'
  unread?: boolean; flagged?: boolean
  since?: { label: string; at: Date }
  topic: string[]
}
interface Hit { thread: ThreadSummary; score: number; matched: Attachment[]; passage: { text: string; from: PersonId; at: string } | null }

interface Search {
  understand(query: string): Promise<Filters>                       // rules first; the understand model only for what rules leave
  run(filters: Filters, scope: Scope, keep?: Set<ThreadId>): Promise<Hit[]>
  answer?(query: string, best: Hit[]): AsyncIterable<string>        // question → answer card
}
```

`understand` turns plain words into `Filters`: the prototype's rules stay as the first pass (instant, no model), and a small local model held to a JSON schema fills the rest. `run` becomes one graph query for the structured filters (sender, mailbox, flags, dates, attachment kind) joined with **vector similarity** for the topic: embeddings of message text (per passage, so the best passage comes back with the hit) and of picture captions (written by the vision model as mail arrives). The `Hit` shape is unchanged, so the UI is too. Fakes today: `understand`, `search`, `marks` and the `NEAR` table in `src/search.ts`; `ANSWERS` stands in for `answer`. **Basic search works with no model at all:** rules + words (full-text), no meaning-matching, no answers. **Open:** Drivine's vector index (native in the graph store vs a side index); passage chunking size.

**Media's own search** (the grid's kind and Search Media) runs in the service too (`search/MediaSearch`, `GET /api/media`), so a narrow search doesn't load all of Media into the window to filter it there. It reads the listed files newest first (`MailStore.listedFiles`: by message time, then id, after a cursor of both), a batch of 500 at a time, keeping those of the kind (`MediaKind.ofFile`, from `FileKind` and the name's ending, as the app's `mediaKindOf`) whose name, thread subject or sender (name or address) holds every word (the first 12, `MAX_WORDS` and the app's `MEDIA_WORDS`; split at any space, lower-cased as JavaScript does, so the service and the app's `filesMatching` agree), until a page is found or 10,000 files are read (then a short page with a `next`, which the app asks for at once, whether the grid is full or not: `mediaShort`); files of the Trash, Spam, or a trashed message are passed. The page's threads come with it, each file's message among their messages however far back, and join the window's store, so a file opens its message as any other (`foundIn` in `src/others.tsx`). What the window asks and when is a plain controller, `createMediaQuery` in `src/mediaQuery.ts` (one per window, `useNarrowedMedia`, as Desk shows several Mail windows in one renderer; tested with fake timers and a fake fetch), not React effects: the window tells it `set(kind, words)`, `close()`, `scrolledToEnd()`, and it hears `mailSeen()` from `connectEvents` (`followMail`); it shows `found()`. It asks a moment (180 ms) after typing stops, one request at a time; other words or leaving Media abort it and drop its answer (and its threads). New mail, or files filled in on threads the window has (`connectEvents`, told at most every 2 s, `MAIL_SEEN_EVERY`, so a big sync's changes don't ask on each), asks a narrowed Media again for as many files as it had scrolled to (up to 200; past that, the files below the page stay and paging goes on after them), so it keeps its place: once what is asking has answered, and after a short page is followed, however much mail came meanwhile. A scroll to the end while asking asks for the next page once that answers (and any refresh for mail meanwhile), unless what is asking is that next page (even one scrolled at the end, as the refresh may find more; a short page followed meanwhile answers it). The states and events are tabled atop `mediaQuery.ts` and tested cell by cell. A failure is not asked again by itself: the next mail (or scroll) asks again. Made-up mail keeps the app's own `filesMatching`, which real mail also uses for the files already loaded until the service answers. Captions from the vision model (#13) join the words matched; a side index (as `search.db` for files' names) is the next step if the scan is slow on a large mailbox.

## Senders: the card and the look-alike check

Names stay names in the UI; the address is on the sender card (`src/senderCard.tsx`, Desk's `Popover`). Whether a sender's address shows beside the name unasked is a pure function, `nameClaim` in `src/senderCheck.ts`: (a) the display name holds an address other than the sender's, always (but for a mailing list's "'<address>' via <list>", which is (b)'s); (b) the name names a domain other than the sender's registered one (or one in front of it: `paypal.com.evil.example`), or, less words like Support or Team, is the name ("brand") of a domain mail came from before while the sender's domain is another, only for a **first-time sender**. Names are folded for matching (invisible characters dropped, UTS #39's confusables skeleton both before NFKC (which would make ſ an s, ϲ a ς) and after, case and accents; 3/5/$/@, and what the skeleton makes a 3 or 5, for e/s/s/a; i as l, so I, l, 1 and | all match; vv as w, cl as d; brand keys folded the same way). The skeleton's table, `src/confusables.ts`, is generated by `scripts/confusables.mjs` from Unicode's `confusables.txt` (18.0.0; Unicode License, see NOTICE), kept to mappings onto ASCII letters, digits and `. - @ / :` (~6 KB gzipped); a domain bearing a brand's name is the company's own only when its name is the bearer's exactly, in ASCII and hyphens aside, so a look-alike (`rnicrosoft`) isn't; names and addresses show without the controls that turn text around (`shownName`: U+202E would show `paypal\u202Emoc.` as `paypal.com`); domains are compared in ASCII (IDNA) by their registered part (a short rule for `com.au`-style suffixes, not the whole public-suffix list), so a look-alike domain never passes for the real one. Brands come from the domains of every sender the window knows (`knownPeople`), first-time from `GET /api/sender` (messages from the address before the message, Spam's aside, less two minutes for a copy in another account), or the made-up mailbox's own count. **Open:** brands from every sender in the store rather than those the window has loaded; the public-suffix list; decoding punycode, so an IDN brand stored as `xn--` matches its name.

## Models

Built (#11, step 1), in `service/.../models/`:

```kotlin
enum class Role { UNDERSTAND, SUMMARY, DRAFT, EMBED, VISION }
interface Models {
  fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String = "answer",
           priority: Priority = INTERACTIVE, maxTokens: Int? = null): Done<JsonNode>   // held to the JSON schema, parsed
  fun embed(texts: List<String>, priority: Priority = INTERACTIVE): Done<List<FloatArray>>
  fun status(check: Boolean = false): ModelsStatus                                     // GET /api/models
}
data class Done<T>(val value: T, val model: ModelName)                                 // the exact model that did it, for the UI
```

- `ServerDiscovery` reads Fornax4j's `server.json` exactly as fornax#939's contract says (as changed 2026-12-18): `<data dir>/<host>/server.json` (data dir per OS or `FORNAX_DATA_DIR`; `<host>` the OS host name, never DNS: `/proc/sys/kernel/hostname` on Linux, `hostname` elsewhere, not read on Windows yet (no server found there until fornax4j#1029: `GetComputerNameExW`, never `hostname.exe` or `COMPUTERNAME`), normalised by `normalizeHost`: ASCII whitespace stripped from both ends (not Unicode white space), first label, ASCII lowercased, other code points `-`, else `localhost`; one that can't be read at all is no server, never `HOSTNAME`; no fallback to the old `<data dir>/server.json`), format 1 only, unknown fields ignored, read only when no other user can change what is read, checked first as OpenSSH's StrictModes checks `~/.ssh` (`foldersSafe`): every folder from the `<host>` folder's real path up to and including the home folder's (up to `/` when the data directory is outside home) is the user's or root's and neither group- nor other-writable, except a root-owned sticky folder (as `/tmp`) above the `<host>` folder; no link on the way named, nor in a link's target, is owned by another user; every folder the path as named or a link's target passes through (a link's own folder, one a `..` climbs out of) passes the same rule, home's parents aside; a relative data directory is refused; no group-membership heuristics (group-writable is refused); a failure names the folder and its fix (`<path> can be written by others: run chmod go-w <path>`). The threat is another local user who could write a folder on the way: with every folder writable only by the user (or root, or sticky), they can't rename or replace a folder or the file, so the swap races (a FIFO, or their own server.json swapped in and put back) are impossible rather than detected. Then server.json is refused unless the user's alone (owner-only, opened without following a link, the same file before and after the read), at most 64 KiB, on one daemon worker thread (folder checks included) and waited for at most 2 s: a read that hangs (a hung network mount, a FIFO the user left) is no server, "server.json could not be read in time", and while that read is still stuck no other is started (same reason), so at most one thread is ever stuck; once it ends, discovery goes on as before. It must name a literal loopback address (`127.0.0.1` or `[::1]`, never a name that is resolved) with a port matching `port`, never deleted. Stale check: a dead pid is stale with no call; otherwise `Attestation` sends `GET /health` with no token and `X-Desk-Challenge: <nonce>.<mac>` (K = SHA-256 of the token, a 16-byte nonce, HMAC-SHA256 over `"fornax-challenge.v1." + nonce` as its base64url text, all unpadded base64url), and the server is live only if, within 2 s and whatever the status, the reply has exactly one `X-Desk-Attestation` equal to the HMAC of `"fornax-attest.v1." + nonce`, compared in constant time. Only then is the token sent. `pidStarted` is informational (logged; one that isn't an instant is a damaged file). Before every request that carries the token the server found is checked still alive and attested again (a fresh nonce; one loopback round trip), so a pid reused and a port taken between two requests never get it; one that fails is dropped, sent nothing, and looked for again. Which key Mail sends is `ServerCredentials`' choice (`FornaxKey`): the file's token now, Mail's own keychain key with fornax4j#940. Its own reader until fornax-api ships `ServerDiscovery` on Maven Central (0.4.4, the latest there, has none); then it is replaced by that one.
- `FornaxModels` calls the server's OpenAI-shaped API: `POST /v1/chat/completions` with `response_format: json_schema`, `POST /v1/embeddings` (floats, 256 texts a request), `GET /v1/models` for status, each with `Authorization: Bearer <token>` and `X-Fornax-Priority: interactive|background`. OpenAI-shaped errors become `ModelsException`s: `NoServer` (none found, gone, or the token refused: found again), `NeedsUpdate`, `NotAvailable` (404 `model_not_found`, `model_not_loaded`; a 404 without it is a route that Fornax4j lacks: `Failed`), `Busy` (409 `insufficient_memory`, 429, 503 `server_busy`, a timeout), `Failed`. Interrupting the calling thread cancels the request.
- `ModelWork`: one low-priority worker for work nobody waits for, every call at `background`; a job waits while there is no server (no tries counted; `wake()` when one is found), is tried again when busy after 30 s doubling to at most 10 min, 10 tries in all, and is dropped (logged by name and role only) after its last busy try or a second timeout (`Busy.timedOut`); `close()` stops it at once. `ModelsWatch` looks for the server every 30 s and wakes the worker when it appears.
- Models per role, until fornax#941 (by role and size): `qwen3-4b` for understand, summary and draft; `qwen3-embedding-0.6b` for embed; `qwen3-vl-4b` for vision. `preferences.json`'s `models` overrides any.
- Settings › On-device AI (`src/modelsView.tsx`) shows `GET /api/models`: whether Fornax4j runs, each role's model and whether it is downloaded or loaded, how to start Fornax4j when it isn't (Studio's Other apps setting, or `fornax server`), and Check again.

The sketch this started from, with what is still to come (`choose` per role, sizes):

```ts
type Role = 'understand' | 'embed' | 'vision' | 'summary' | 'draft'
interface Models {
  status(): Promise<Record<Role, { model: string; sizeGb: number; loaded: boolean; mode: 'interactive' | 'background' } | null>>
  run(role: Role, input: RoleInput, opts: { priority: 'interactive' | 'batch' }): Promise<RoleOutput>
  choose(role: Role, model: string | 'auto'): Promise<void>    // Settings › On-device AI
}
```

**Everything runs on this computer, on Fornax4j. There is no cloud model and no bring-your-own-key.** `Models` asks fornax-server by **role**, not by model file ("summary, largest that fits"). The model per role is picked automatically from usable GPU memory (unified memory on Apple Silicon / Strix Halo, VRAM elsewhere), shown with its size and memory in **Settings › On-device AI**, and can be changed per role there. Starting points to measure, not decisions:

| Machine | understand / summary / draft | vision | embed |
|---|---|---|---|
| CPU only | Qwen3 0.6B–1.7B for understanding (rules first); Qwen3 1.7B in the background | a small image-embedding model | Qwen3-Embedding 0.6B |
| 16–32 GB | Qwen3 8B | Qwen3-VL 8B | Qwen3-Embedding 4B |
| 128 GB | Qwen3 30B-A3B or 32B | Qwen3-VL 32B | Qwen3-Embedding 8B |

On a CPU-only machine the slow work happens **in the background**: embeddings, picture descriptions and summaries are computed as mail arrives (the first index overnight), and interactive steps use the small models. The docs and Settings say plainly that on a weak machine this is slow. Models load on demand and unload when idle. Changing a role's model re-runs its background work (re-index for `embed`, re-describe for `vision`). Every "by MODEL, on this computer" note in the UI reads `status()`, never a constant: today it is the `MODELS` table in `src/ui.tsx` (also listed in `ModelsSettings` in `src/app.tsx`).

**Mail is always a client of a separate fornax-server process, never Fornax4j in-process.** The Mail service looks for a running server by its discovery file and never starts one: with none, Settings › On-device AI says to open Fornax4j Studio or run `fornax server`, and Mail looks again every 30 s. (Starting one for others to reuse waits on fornax#939 part 3, `FornaxClient.local()`.) One server means one copy of each model in memory (several model-loading apps can OOM even a 128 GB unified-memory machine), the server owns load/unload/pin, and models stay where they already are, in the default Hugging Face cache. If the server is too old, Settings › On-device AI says so, and basic search still works.

**Fornax4j-side work (filed 2026-12-15, neutral wording):**
- Discovery and version handshake: fornax4j issue.
- Per-client tokens: fornax4j issue.
- Requests by role and size, in the client library: fornax4j issue.
- CPU allowed for small models: fornax4j issue, (it refines the GPU-first rule).
- Request priority already exists: the GPU gate orders LIVE > INTERACTIVE > BATCH (#917, Fornax4j 0.4.4). Mail sends work nobody waits for (indexing, describing, summarising ahead) as `background`, below BATCH, and a person's question as `interactive`.
- Open: sharing a model Studio already has loaded, and how a role request is matched to it.

## Mapping

| Interface | Faked today in |
|---|---|
| `MailClient` (UI ↔ service API) | direct imports of `src/store.ts`, `src/search.ts` |
| `MailProvider` | `THREADS`, `PEOPLE` in `src/data.ts` |
| `Store` (Drivine) | `src/store.ts`: `change`/`undo`, `moveTo`, `setFlagged`, `setUnread`, `markRead`, `backToInbox`, `threadsIn`, `placeOf` |
| `Search` | `src/search.ts`: `understand`, `search`, `marks`, `NEAR`, `ANSWERS` |
| `Models` | `MODELS` in `src/ui.tsx`; captions/summaries pre-written in `src/data.ts`; `DRAFTS` in `src/others.tsx` |
