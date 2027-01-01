package org.liberationdata.mail.api

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.accounts.AccountView
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.ComputerContactsView
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.accounts.KeyringState
import org.liberationdata.mail.contacts.ContactBook
import org.liberationdata.mail.contacts.MailContacts
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.drafts.DraftSignInRefused
import org.liberationdata.mail.drafts.wordsLeftOut
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.Steps
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.imap.ImapRequest
import org.liberationdata.mail.imap.ImapSettingsException
import org.liberationdata.mail.imap.ImapSignInException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.invites.GuestReplies
import org.liberationdata.mail.invites.Invites
import org.liberationdata.mail.invites.ProviderCalendar
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendTooSlowException
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.ofThisMessage
import org.liberationdata.mail.gmail.asDraft
import org.liberationdata.mail.gmail.digest
import org.liberationdata.mail.gmail.whyNotSent
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.pictures.Domains
import org.liberationdata.mail.pictures.SvgSafety
import org.liberationdata.mail.quiet.RuleInWords
import org.liberationdata.mail.search.MailSearch
import org.liberationdata.mail.search.MediaKind
import org.liberationdata.mail.search.MediaSearch
import org.liberationdata.mail.search.Narrow
import org.liberationdata.mail.search.Search
import org.liberationdata.mail.search.SmartMailbox
import org.liberationdata.mail.search.SmartMailboxes
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsException
import org.liberationdata.mail.models.FornaxRestart
import org.liberationdata.mail.models.RestartView
import org.liberationdata.mail.models.install.FornaxInstall
import org.liberationdata.mail.models.install.InstallView
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.Start
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.summaries.Summaries
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.FileRefusedException
import org.liberationdata.mail.store.OutgoingFileNode
import org.liberationdata.mail.store.OutgoingFiles
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.store.ThreadNode
import org.liberationdata.mail.store.WebPictureNode
import org.liberationdata.mail.store.Drawn
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.FileKind
import org.liberationdata.mail.store.PageCache
import org.liberationdata.mail.store.PageCursor
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.store.QuietRuleList
import org.liberationdata.mail.store.QuietRules
import org.liberationdata.mail.sync.QuietCounts
import org.liberationdata.mail.store.SendNode
import org.liberationdata.mail.store.facts
import org.liberationdata.mail.store.sortedBy
import org.liberationdata.mail.store.Thumbnailer
import org.liberationdata.mail.sync.Download
import org.liberationdata.mail.sync.ContentFetcher
import org.liberationdata.mail.sync.MailSync
import org.liberationdata.mail.sync.SyncProblem
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatterBuilder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/*
 * The thin API between the UI and the service, on 127.0.0.1 only, GET only:
 *
 *   GET /api/threads?place=inbox|quiet|flagged|sent|drafts|archive|trash|media&limit=100&before=<cursor>
 *       { me, mine, threads: [ThreadJson], next: <before for the next page> | null, total: <threads in the place>,
 *         totals: { <account address>: <its threads in the place> } }. Of one time, by id; a page's `next` names its last
 *         thread's time and id ([PageCursor]), so none of one time is skipped at its end; a time alone is taken too
 *   GET /api/threads?place=…&through=<id>,<id>…
 *                                       the first page, made as long as it takes to hold the newest of those threads and
 *                                       some after it; `through` false, and the plain page: none is there, or too far down
 *   GET /api/threads?ids=<id>,<id>…     those threads, wherever they are; `missing` names the ids that are gone
 *   GET /api/threads/<id>               one thread, every message's headers, snippet and files
 *   GET /api/threads/<id>/bodies        its messages' bodies: text, and HTML made safe (HtmlSafety); those not
 *                                       fetched yet are fetched now, ahead of the background; `pictures`: those in
 *                                       its text too small to be among its files, when it has any; `apart`: true for a
 *                                       draft that says more than these (its plain text cut short, or apart from its HTML)
 *   GET /api/threads/<id>/summary       its conversation's summary by a local model ([Summaries]), whether one is being
 *                                       written, and whether one would be if asked for (`due`); POST has one written, or brought up to date, when it should be
 *                                       ({again: true}: from the whole conversation again), and gives the same at once: a
 *                                       `summaries` event names its `id` once it is done, or couldn't be. ?account=<address>:
 *                                       of that account's messages alone, as its own mailbox shows the conversation
 *   GET /api/attachments/<id>/content   a file: from disk, or fetched from Gmail now and kept
 *   GET /api/attachments/<id>/thumb     its thumbnail (JPEG, 256 px), for a picture or a PDF; 404 when it has none (yet).
 *                                       ?make=1: a picture's is made now, its file downloaded first if need be, and kept
 *                                       only if Download attachments would (#658); with none to be had, the file if it is here
 *   GET /api/attachments/<id>/pages     a PDF's pages for Quick Look: {count, of} (the first 20 shown, of how many)
 *   GET /api/attachments/<id>/pages/<n> page n (from 0) of a PDF, drawn as a JPEG 1600 px on its longest side
 *   GET /api/search?q=<words>&limit=30  threads whose messages hold the words (bodies, subjects, senders), best first:
 *                                       { query, hits: [HitJson], next: <after for the next page> | null }; every match,
 *                                       a page at a time, each thread once across the pages (#285)
 *   GET /api/search?…&after=<next>      the page after: the same search, ranked as of the time its first page was
 *   GET /api/search?q=<words>&files=1   threads with files found: by the file's name first, then files on messages
 *                                       that hold the words; each hit names its files
 *   GET /api/search?q=…&from=<address>,…&since=<ISO time>&until=<ISO time>&unread=1&flagged=1&kind=photo|pdf|attachment
 *                                       narrowed by any of these, before the limit ([MailSearch]): one message is from one
 *                                       of the senders (100 at most), from `since` and before `until`, with a file of the
 *                                       kind, in a thread that is unread, flagged. No words: newest first
 *   GET /api/search?q=…&since=…&until=…&names=november,2026 11
 *                                       or, with words, from around those times and saying one of these phrases (#6)
 *   GET /api/search?…&trash=1           conversations in the Trash too, as a smart mailbox may ask (#7)
 *   GET /api/search?…&order=newest      newest first with words too, as a smart mailbox lists them (#7)
 *   GET /api/search?…&count=1           how many threads order=newest finds, 999 at most, and no hits: {query, count, more}
 *   GET /api/smart-mailboxes            the searches kept as mailboxes, in the sidebar's order: {rev, mailboxes: [{id,
 *                                       name, words, trash}]} ([SmartMailboxes]); PUT, with the `rev` it was read as, keeps all
 *                                       of them in place of those (409, with those kept: changed since by another window)
 *   GET /api/quiet-rules                what keeps mail in the Inbox though it is filed for Quiet (#428): {rev, rules: [{id,
 *                                       from, subject, madeAt, gmail, keeps, waiting}], back} ([QuietRules]; `keeps`: how many
 *                                       conversations now, `waiting`: those Gmail is still to be told of, `back`: those still to
 *                                       be put back there; [QuietCounts]); PUT as smart mailboxes are; POST …/change {rules}: what
 *                                       they would change in Gmail: {moves, kept, back}; POST …/suggest {threads, said}: the rules
 *                                       a local model reads in the person's words ([RuleInWords]): {answer, rules, model}
 *   GET /api/media?kind=all|photo|document|file&q=<words>&limit=60&before=<cursor>
 *                                       Media's files of a kind holding every word (name, subject, sender), newest
 *                                       first ([MediaSearch]): { me, mine, threads: [ThreadJson], files: [{id, thread,
 *                                       message}], next: <before for the next page> | null }. Each file's message is
 *                                       among its thread's messages, however far back.
 *   GET /api/people?q=<typed>&not=<address>,…
 *                                       who to write to, as it is typed in Compose ([ContactBook]): {people: [{name, email,
 *                                       saved, foundBy, foundBySaved, photo}]}, the best six first; `not`: those in the field already; `saved`:
 *                                       the name is from the person's address book; `foundBy`: what was typed starts this
 *                                       other name, nickname or organisation of theirs, not the name shown;
 *                                       `foundBySaved`: that is from the address book too
 *   GET /api/contacts                   {people: [{name, also, addresses, photo}]}: everyone in the address books, by the name they
 *                                       have there; `also`: their other names, nickname and organisation (#499); `photo`: their
 *                                       photo there, by hash, when they have one (#481)
 *   GET /api/events                     Server-Sent Events: `threads` {kind: mail|content|arrived, ids} as threads
 *                                       change; arrived: new mail just in the Inbox, beside its mail (Changes.Kind);
 *                                       `accounts` {ids} when an account's sign-in stopped working, or works again, or it was signed in to or out of (#844),
 *                                       or its address books can't be read, or can again, or its aliases changed (#275), or the keyring is another: GET /api/accounts says which
 *   GET /api/ready                      {service: "mail", ready: true}, at once: that the service answers (counts nothing)
 *   GET /api/sync/status[?light=1]      counts, progress, the last historyId; light=1 without the counts (stored,
 *                                       places and content.stored null): each account's state (signed-in, signed-out, refused or
 *                                       send-refused), lastError, lastSyncAt and the like, at once
 *   POST /api/stop                      the service stops as on SIGTERM, drafts taken to their accounts first; 202 at once
 *   POST /api/sync                      Get new mail: every signed-in account's sync at once; answers once they are done,
 *                                       or after 45 s, with those not checked: {failed: [{account, problem}]}, problem
 *                                       being unreachable, sign-in, locked (the keyring: asked for first, once), limited or failed
 *   POST /api/keyring/remove            tries again to remove what signing out left in the keyring, which may ask the
 *                                       person, and gives what is `left`, as GET /api/accounts does (#843)
 *   POST /api/keyring/unlock            asks the person to unlock the keyring, answering at once: an `accounts` event says
 *                                       when GET /api/accounts has another `keyring` (open, locked, missing: it doesn't answer, or
 *                                       opening, as the service starts)
 *   POST /api/send                      sends a message (JSON: to, cc, subject, text, html, inReplyTo, attachments: the ids of
 *                                       its files (POST /api/outgoing), in order): through Gmail, or an IMAP account's SMTP; gives {id},
 *                                       and already: true when an earlier try had sent it (with draft, the draft its words are kept in, when changed since); not sent, {error}, and
 *                                       uncertain: true when it may have gone, looked: true when it was looked for too and not found, or
 *                                       not all of Sent could be looked through: the person decides; locked: true when it waits for
 *                                       the keyring, and wasn't tried
 *   GET /api/models[?check=1]           Mail's local models: whether Fornax4j runs on this computer (state, version,
 *                                       startedByMail; not running, stuck, why as far as someone can do something, and
 *                                       needs, the version that will do) and each role's model (id, title, available,
 *                                       loaded); check=1 looks again first, never starting one. Never the server's token
 *                                       or URL.
 *   POST /api/summaries/again           every summary is deleted, to be written again (#739); 409 while none could be
 *   POST /api/models/check              Start Fornax4j, or Check again: as check=1, and Fornax4j started when none runs
 *                                       and its install names a launcher. Needs the secret.
 *   POST /api/models/download/<role>    has Fornax4j download that role's model ({summary}, say); DELETE stops it. Both
 *                                       answer as GET /api/models: a role's download, how far it is, or problem, why it
 *                                       failed. Need the secret.
 *   GET /api/models/restart[?offer=1]   whether Settings offers to restart Fornax4j to use the one installed (#752), what
 *                                       it is doing (models loaded and downloading, requests under way), a restart as it
 *                                       goes, and how the last ended (a while; offer=1 asks for the offer afresh)
 *   POST /api/models/restart            restarts it: stopped politely, the installed one started; answers at once, as GET.
 *                                       409: none offered. Needs the secret.
 *   GET /api/models/install             whether Fornax4j can be installed from here, and how far an install is ([InstallView]).
 *                                       Asks Fornax4j's site for the offer when none is known: only when the offer is looked at
 *   POST /api/models/install            installs the {version} offered, and with {model: true} then the model
 *                                       for summaries, answering at once with the same; 409: it isn't on offer
 *   DELETE /api/models/install          ends an install under way: the offer stands again
 *   GET /api/messages/<id>/bcc          the Bcc of a draft made elsewhere (#254), read from its server now, as the sync
 *                                       stores none: {bcc: [PersonJson]}. 404: not a draft of an account shown, or gone
 *                                       from its server; 502: its server couldn't be asked
 *   GET /api/drafts/<id>/sent     before a draft is sent: whether another device may have sent it already (#179), and as which message
 *   GET /api/drafts/<id>/opened?from=<message id>&messageId=<Message-ID>  before a draft opened from one made elsewhere is sent: whether that
 *                                       one is still as it was read (#347): {same, changed, latest: {id, thread} or null}.
 *                                       404: not of an account shown; 502: its server couldn't be asked
 *   GET /api/pictures/<hash>            a sender's picture: a BIMI logo, made safe (SvgSafety), as image/svg+xml; or one
 *                                       from the web, drawn again by Mail, as image/jpeg; both under a CSP that allows no
 *                                       script and no fetch; or a photo from the address books (#481, made safe:
 *                                       Thumbnailer.photo) as image/jpeg. A message names its own by `picture` and `photo`;
 *                                       a person suggested or in the address books by `photo`
 *   GET /api/contacts/computer          {available, on, failing}: whether people from this computer's own address books are
 *                                       suggested; PUT {on} sets it. Apart from the settings, as the desktop is asked
 *   GET /api/preferences                the settings the service acts on ({ownRepliesRead, name, downloadAttachments,
 *                                       pictureLookups, pictureServices: false until it is turned on, summaries}); PUT changes them
 *   POST /api/threads/change            JSON {threads: [ids], unread?, flagged?, mailbox?, quiet?}: makes it so in
 *                                       each thread's Gmail, IMAP server or Outlook (see ThreadChange; mailbox: inbox,
 *                                       archive, trash or spam); gives {failed: [{id, error}]};
 *                                       waits: true on one not made for want of the keyring, for the window to ask again.
 *                                       `step`: the window's id for it, for its Undo: {threads, undo: <step>} takes back
 *                                       what that step did in each thread, and only that ([Steps]); `forgotten`: true
 *                                       on one it isn't known of any more (Mail restarted since)
 *   GET /api/drafts                     the messages being written, kept in the store (#42): {drafts: [DraftJson]},
 *                                       the most recently changed first
 *   PUT /api/drafts/<id>                JSON DraftJson: keeps it, in place of what was kept under the id, if its `rev`
 *                                       is greater; gives what is kept then (an older save: the newer draft, unchanged).
 *                                       409: its message has been sent; 410: it was discarded, and this `rev` is no
 *                                       newer than every version before (Undo's is); 422: its account isn't signed in
 *   DELETE /api/drafts/<id>?rev=<n>     forgets it (Discard), leaving its tombstone: `rev` is the newest revision the
 *                                       page gave out; a send that went (POST /api/send naming it as `draft`) forgets
 *                                       it too, for good. Tombstones are never pruned.
 *   POST /api/outgoing?name=<name>      keeps the body, whatever its type, as a file to send (#137); gives OutgoingJson. 413:
 *                                       over the most one file may be; 507: the disk has too little room. Once no draft
 *                                       or message still to go names it, it is removed a day later ([OutgoingFiles])
 *   POST /api/outgoing?attachment=<id>  the same of a received file (for Forward), fetched first if it isn't here. 404: it is
 *                                       gone; 502: its server didn't give it just now
 *   GET /api/outgoing?ids=<id>,<id>…    {files: [OutgoingJson], missing: [ids]}: a kept draft's files, by its attachments
 *   GET /api/outgoing/<id>/content      a file to send, as GET /api/attachments/<id>/content gives a received one
 *   GET /api/outgoing/<id>/thumb        a PDF's to send: its first page small, drawn now; …/pages and …/pages/<n> as a received one's
 *   GET /api/outgoing/limit?account=<address>
 *                                       {account, bytes, file}: the most bytes of files a message from it may have (null: not
 *                                       known, or no limit said; an SMTP server is asked, which can take some seconds), and
 *                                       the most one file may be here
 *
 * A request whose Host is not this machine is refused, so a web page can't reach the API by DNS rebinding. Every
 * write (a send, a change to threads, an account change) also needs the secret the Mail app made for this run, in X-Mail-Secret, and a JSON body (a file's own bytes, for one to send): a
 * web page can send neither to another origin without a CORS preflight, which this server never allows, and it
 * can't know the secret. A service started without a secret sends nothing.
 */

/** Someone, by the name last seen for their address in any mail; [given], what this message itself calls them, where that is known. */
data class PersonJson(
    val email: String,
    val name: String?,
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val given: String? = null,
)
/**
 * A file: `local` when it is on this computer; `thumb` when it has a thumbnail (GET …/thumb); `kind` what it is
 * ([FileKind]: photo, pdf, text or file), which the app shows it as.
 */
data class AttachmentJson(val id: String, val name: String?, val mimeType: String?, val size: Long?, val inline: Boolean, val local: Boolean, val thumb: Boolean, val kind: String)
data class MessageJson(
    val id: String,
    val from: PersonJson?,
    val to: List<PersonJson>,
    val cc: List<PersonJson>,
    val at: String?,
    val snippet: String?,
    val subject: String?,
    val hasAttachments: Boolean,
    val attachments: List<AttachmentJson> = emptyList(),
    val bodyFetched: Boolean = false,
    /** Its Message-ID header: copies of one message in two accounts share it, so a conversation shows it once. */
    val messageId: String? = null,
    /**
     * Its sender's picture (its domain's BIMI logo, or else theirs from the web), by hash, for GET /api/pictures/<hash>:
     * only on mail that passed DMARC for its From domain, when one is kept. Null: initials.
     */
    val picture: String? = null,
    /** It is only the icon of their domain's website, which says nothing of who they are: drawn apart from the rest. Given only when so. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val icon: Boolean? = null,
    /**
     * Its sender's photo from the address books (#481), by hash, for GET /api/pictures/<hash>: only on mail that passed
     * DMARC for its From domain with From read strictly ([MessageNode.provenDomain]), as [picture], since anyone can
     * write an address in From. Shown before [picture]. Null: none.
     */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val photo: String? = null,
    /**
     * It starts its conversation in its account (MailStore.conversationStarts): Move to a new conversation isn't
     * offered for it, as the service would refuse. Only on threads fetched by id or alone (it costs a look at their
     * whole conversations); left out of list pages, search and Media, where the app takes it as unknown.
     */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val first: Boolean? = null,
    /** A draft in the account's Drafts made elsewhere (#43; Mail's own copies aren't stored): opens in Compose. Only when true. */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val draft: Boolean? = null,
    /** Such a draft's: the message it is a reply to, when its account holds it ([MailStore.answeredBy]). Only then. */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val answers: AnsweredJson? = null,
    /** Its Reply-To, by address, where Reply and Reply all send in place of the sender. Only when it has one. */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val replyTo: List<PersonJson>? = null,
)
/** The message a draft made elsewhere answers, and the thread it is in, by their ids. */
data class AnsweredJson(val id: String, val thread: String)
data class LatestJson(val id: String?, val from: PersonJson?, val to: List<PersonJson>, val at: String?, val snippet: String?)
/** A [QuietRule], and how many conversations it keeps in the Inbox now ([keeps]). */
data class QuietRuleJson(val id: String, val from: String, val subject: String, val madeAt: Long, val gmail: Boolean, val suggestedBy: String?, val keeps: Int, val waiting: Int)
data class ThreadJson(
    val id: String,
    val subject: String?,
    val mailbox: String?,
    val inSent: Boolean,
    val inDrafts: Boolean,
    val quiet: String?,
    val unread: Boolean,
    val flagged: Boolean,
    val hasAttachments: Boolean,
    val messageCount: Long,
    val latest: LatestJson,
    val messages: List<MessageJson>,
    /** The address of the account it is in. */
    val account: String? = null,
    /** The conversation it is part of (the store's ThreadNode.conversation, or its own id): the app shows one row for each. */
    val conversation: String? = null,
    /** The split it is the part of (Move to a new conversation), for Move back to the original conversation; null: none. */
    val split: String? = null,
    /** Who the message that has it in Quiet is from ([sortedBy]), whom a rule to keep it out is about (#428). Only in Quiet. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val quietFrom: PersonJson? = null,
)
data class BodyJson(
    val id: String,
    val text: String?,
    val html: String?,
    val remoteImages: Boolean,
    val fetched: Boolean,
    /** The pictures in its text too small to be listed as its files ([Attachments.listed]): a forward says it goes without them (#149). */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    val pictures: List<AttachmentJson> = emptyList(),
    /** A draft made elsewhere that says more than is here ([wordsLeftOut]): Compose opens it as a second one, and says so (#438). */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    val apart: Boolean = false,
)
/**
 * A message being written (#42), as Compose saves it and opens it again: [DraftNode] with its account as an address.
 * `modifiedAt` is set by the service when it is kept.
 */
data class DraftJson(
    val id: String,
    /** Its revision ([DraftNode.rev]): Compose's count of the versions it saved. */
    val rev: Long = 0,
    val account: String? = null,
    val kind: String,
    val route: String,
    val threadId: String? = null,
    val inReplyTo: String? = null,
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    val html: String = "",
    val attachments: List<String> = emptyList(),
    val sendId: String? = null,
    val open: Boolean = true,
    val modifiedAt: Long = 0,
    /**
     * A save only: the draft made elsewhere (in the account's Drafts, #43) it was opened from, by its message's id.
     * The service adopts that one: this draft takes its place there. Never given back.
     */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val server: String? = null,
    /** A save only: [server] has files, and Compose put them on this one ([DraftNode.tookFiles], #157). */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val serverFiles: Boolean? = null,
    /**
     * The draft made elsewhere whose Bcc Compose hasn't read into this one yet ([DraftNode.bccFrom], #254): "" for none.
     * Given back so Compose reads it as the draft opens again: a draft kept before #254 gives its [DraftNode.adopt] (#257).
     */
    val bccFrom: String? = null,
    /** The address it goes from when that isn't its account's own (#275), null for the account's. */
    val fromAddress: String? = null,
    /**
     * Given back only (a save's is ignored): the draft made elsewhere the service is still to adopt for this one
     * ([DraftNode.adopt], while the uploader has made no copy of it: neither adopted nor found it couldn't), so Compose
     * keeps the two in one window (#260). Not [server]: a page that sent that back would ask for it again.
     */
    val adopt: String? = null,
    /** The draft made elsewhere it was opened from, taken over or not: Compose asks after it before it sends (#347). A save's counts only as the first to name one: without [server], it is never adopted. */
    val openedFrom: String? = null,
    /** Given back only: Compose can't hold all [openedFrom] says ([DraftNode.APART]), so this is a second draft, without that. Compose says so (#67). */
    val apart: Boolean = false,
    /** Given back only: why it has no copy in its account's Drafts, in words to show, when its files are too large for one (#157). */
    val keptHere: String? = null,
    /** Given back only: another device may have sent it (#179, [DraftNode.sentAs]). Its row says so, and Send asks first. */
    val maybeSent: Boolean = false,
)
/** A file to send: its name made safe, its type and `kind` ([FileKind]) as the service found them. */
data class OutgoingJson(val id: String, val name: String, val type: String, val size: Long, val kind: String)
/** A search's hit. For a file search, `files` are the ids of the thread's files it found. */
data class HitJson(
    val thread: ThreadJson,
    val score: Double,
    val messageId: String,
    val passage: String?,
    val from: PersonJson?,
    val at: String?,
    val files: List<String>? = null,
)

class ApiServer(
    private val store: MailStore,
    private val sync: MailSync?,
    private val port: Int,
    private val content: ContentFetcher? = null,
    private val files: ContentFiles? = null,
    search: Search? = null,
    /** How long an events stream stays quiet before a keep-alive comment, and how long it gathers a burst. */
    private val heartbeatMillis: Long = 25_000,
    private val coalesceMillis: Long = 300,
    /** How a burst is gathered: [coalesceMillis] slept. Tests wait instead until their whole burst is in. */
    private val gather: (millis: Long) -> Unit = { Thread.sleep(it) },
    /** Sends mail; null when this service has no Gmail (no sync). */
    private val outbox: Outbox? = null,
    /** The Mail app's secret for this run, which every write must carry; null: no writes. */
    private val secret: String? = null,
    /** The accounts signed in, each with its sync, content fetch and outbox; null: the one in [sync], [content], [outbox]. */
    private val accounts: Accounts? = null,
    /** Makes Mail's changes (read, flag, archive, trash, Quiet) in an account's Gmail; null: none for it. */
    private val changesOf: (account: String) -> ThreadChanger? = { a -> accounts?.run(a)?.changes },
    /**
     * How long a change request may take Gmail, well inside the app's 60 s (with [ThreadChanges.READ_BACK] after):
     * threads not reached by then fail untouched, so nothing changes in Gmail after the window has put it back.
     */
    private val changeWithin: Duration = Duration.ofSeconds(45),
    /** Mail's local models, for GET /api/models; null: this service has none. */
    private val models: Models? = null,
    /** Installs Fornax4j, for /api/models/install; null: this service can't. */
    private val install: FornaxInstall? = null,
    /** Restarts Fornax4j to use the one installed (#752), for /api/models/restart; null: this service can't. */
    private val restart: FornaxRestart? = null,
    /** Writes summaries of long conversations with [models]; null: this service has none. */
    private val summaries: Summaries? = null,
    /** The searches kept as mailboxes; null: this service keeps none. */
    private val smartMailboxes: SmartMailboxes? = null,
    private val quietRules: QuietRules? = null,
    /** Told of each list page read (GET /api/threads?place=…), so the start's work waits for the window's first ones. */
    private val firstPages: FirstPages? = null,
    /** The files to send; null: this service keeps none. */
    private val outgoing: OutgoingFiles? = accounts?.outgoing,
    /** Told what kind of failure an answer says in words: an exception's class, never its message. */
    private val log: (String) -> Unit = ::println,
    /** The events a change or a cancellation is being sent of now. */
    private val changing: ConcurrentHashMap<String, Changing> = ConcurrentHashMap(),
    /** Stops the whole service, its shutdown run (POST /api/stop); returns at once. Null: this one can't be asked to. */
    private val stopService: (() -> Unit)? = null,
) {
    /** The accounts whose mail is shown. */
    private fun shown(): Set<String> = accounts?.ids()?.toSet() ?: setOfNotNull(sync?.account ?: store.accounts().firstOrNull()?.id)
    private fun contentOf(account: String?): ContentFetcher? = if (accounts != null) account?.let { accounts.run(it)?.content } else content
    /** Whose servers [account]'s mail is on, in words ([Accounts.serviceOf]). */
    private fun serviceOf(account: String?): String = account?.let { accounts?.serviceOf(it) } ?: "Gmail"
    private fun outboxOf(account: String): Outbox? = if (accounts != null) accounts.run(account)?.outbox else outbox
    private fun engineOf(account: String?): MailSync? = if (accounts != null) account?.let { accounts.run(it)?.engine } else sync
    /** The account with the address [email]: of those signed in, or (with no [accounts]) the one shown, whatever its provider; else a Gmail one. */
    private fun accountByAddress(email: String): String =
        accounts?.idOf(email) ?: shown().firstOrNull { Ids.emailOf(it) == email.trim().lowercase() } ?: Ids.account(email)
    /** The addresses of the accounts shown, then their aliases (#275): each is "me". */
    private fun mine(ids: Set<String>): List<String> = (ids.map(Ids::emailOf) + ids.flatMap { accounts?.aliasesOf(it).orEmpty() }).distinct()

    private val json = jacksonObjectMapper()
    /** Invitations on messages (#227): their files from disk, or fetched now; "me" by the account's addresses, its aliases among them. */
    private val invites = Invites(
        store,
        fileOf = { a ->
            a.localPath?.let { files?.file(it) } ?: runCatching { contentOf(a.account ?: Ids.accountOf(a.id))?.fileNow(a.id)?.second }.getOrNull()
        },
        addresses = { account -> (runCatching { outboxOf(account)?.addresses(account) }.getOrNull() ?: setOf(Ids.emailOf(account))) + accounts?.aliasesOf(account).orEmpty() },
        onDisk = { a -> a.localPath?.let { files?.file(it) } },
        ownCalendar = { account -> ProviderCalendar.adds(account, accounts?.imapHostOf(account)) },
    )
    /** Guests' replies to invitations sent from Mail, counted as they arrive (#244): a file not on disk fetched in the background's turn. */
    private val guestReplies = GuestReplies(store, invites.organised, open = { a ->
        a.localPath?.let { files?.file(it) } ?: runCatching { contentOf(a.account ?: Ids.accountOf(a.id))?.fileNow(a.id, urgent = false)?.second }.getOrNull()
    }, log = log)
    private val media = MediaSearch(store)
    private val mailSearch = MailSearch(store, search)
    private val mailContacts = MailContacts(store)
    private val contacts = ContactBook(listOfNotNull(accounts?.addressBooks, accounts?.computerContacts, mailContacts))
    private lateinit var server: HttpServer
    @Volatile private var stopping = false
    /** The start's own work ([start]), waited for by [stop]. */
    private var starting: Thread? = null

    fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
        // A thread each: an events stream holds its request open for as long as the window is.
        server.executor = Executors.newVirtualThreadPerTaskExecutor()
        server.createContext("/api/") { ex ->
            // A place's page (GET /api/threads?place=…): what the window asks for first.
            val placePage = firstPages != null && ex.requestMethod == "GET" && ex.requestURI.rawPath == "/api/threads" &&
                ex.requestURI.rawQuery.orEmpty().split('&').any { it.startsWith("place=") }
            if (placePage) firstPages!!.begin()
            try {
                // An events stream is open for as long as the window is: nothing to time.
                if (ex.requestMethod != "GET" || ex.requestURI.rawPath == "/api/events") handle(ex)
                else store.readTimes.answer({ asked(ex.requestURI) }) { handle(ex) }
            } catch (_: IOException) {
                // The window went away mid-answer.
            } catch (e: Exception) {
                log("${ex.requestMethod} ${ex.httpContext.path} failed (${e.javaClass.simpleName})")
                runCatching { send(ex, 500, mapOf("error" to "Something went wrong in Mail. Try again in a moment.")) }
            } finally {
                ex.close()
                if (placePage) firstPages!!.end()
            }
        }
        server.start()
        // Once each start: what came since the last, and the replies an older Mail kept unread. Once the window's first
        // pages are out: the accounts' work has started by then (a file can be fetched), and the window goes first.
        starting = Thread.ofPlatform().daemon().name("guest-replies-start").priority(Thread.MIN_PRIORITY).start {
            firstPages?.await { stopping }
            if (!stopping) runCatching { shown().forEach(guestReplies::soon) }
        }
    }

    /** Stops answering, and the work it started with it: none of it reads or writes the store once this returns. */
    fun stop() {
        stopping = true
        server.stop(0)
        starting?.join()
        mailContacts.close()
        guestReplies.close()
    }

    /**
     * What [uri] asks for, for the log ([ReadTimes]): the API's own words (`threads place=media`, `media kind=photo with words`),
     * never an id, an address or the words searched for.
     */
    private fun asked(uri: URI): String = runCatching {
        val path = uri.rawPath.split('/').filter { it.isNotEmpty() }.drop(1)
        val q = params(uri)
        listOfNotNull(
            path.firstOrNull()?.takeIf { WORD.matches(it) } ?: "something",
            // An id, then what of it.
            path.getOrNull(1)?.let { "…" },
            path.getOrNull(2)?.takeIf { WORD.matches(it) },
            q["place"]?.let(Place::of)?.let { "place=${it.id}" },
            q["kind"]?.let(MediaKind::of)?.let { "kind=${it.id}" },
            "with words".takeIf { !q["q"].isNullOrBlank() },
            "by id".takeIf { q["ids"] != null },
            "a page further down".takeIf { q["before"] != null || q["after"] != null },
        ).joinToString(" ")
    }.getOrDefault("something")

    private fun handle(ex: HttpExchange) {
        val host = ex.requestHeaders.getFirst("Host")?.substringBefore(':')
        if (host !in setOf("127.0.0.1", "localhost", "[::1]")) return send(ex, 403, mapOf("error" to "not this machine"))
        // Answered before anything is read or counted: the app waits on it at start, however large the mailbox.
        if (ex.requestMethod == "GET" && ex.requestURI.rawPath == "/api/ready") return send(ex, 200, mapOf("service" to "mail", "ready" to true))
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/send") return sendMail(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/sync") return syncNow(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/models/check") return checkModels(ex)
        if (ex.requestURI.rawPath.startsWith("/api/models/download/") && ex.requestMethod in setOf("POST", "DELETE")) return downloadModel(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/keyring/unlock") return unlock(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/keyring/remove") return removeLeft(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/stop") return stopAsked(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/threads/change") return changeThreads(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/conversations/split") return splitConversation(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/conversations/rejoin") return rejoinConversation(ex)
        if (ex.requestMethod == "PUT" && ex.requestURI.rawPath == "/api/preferences") return putPreferences(ex)
        if (ex.requestMethod == "PUT" && ex.requestURI.rawPath == "/api/smart-mailboxes") return putSmartMailboxes(ex)
        if (ex.requestMethod == "PUT" && ex.requestURI.rawPath == "/api/quiet-rules") return putQuietRules(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/quiet-rules/change") return changeOfQuietRules(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/quiet-rules/suggest") return suggestQuietRules(ex)
        if (ex.requestMethod == "PUT" && ex.requestURI.rawPath == "/api/contacts/computer") return putComputerContacts(ex)
        if (ex.requestURI.rawPath.startsWith("/api/accounts/") && ex.requestMethod in setOf("POST", "PUT", "DELETE")) return accountWrite(ex)
        if (ex.requestURI.rawPath == "/api/drafts" || ex.requestURI.rawPath.startsWith("/api/drafts/")) return drafts(ex)
        if (ex.requestURI.rawPath == "/api/outgoing" || ex.requestURI.rawPath.startsWith("/api/outgoing/")) return outgoing(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath.startsWith("/api/threads/") && ex.requestURI.rawPath.endsWith("/summary")) return askSummary(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/summaries/again") return summariesAgain(ex)
        if (ex.requestURI.rawPath == "/api/models/install" && ex.requestMethod in setOf("POST", "DELETE")) return installFornax(ex)
        if (ex.requestMethod == "POST" && ex.requestURI.rawPath == "/api/models/restart") return restartFornax(ex)
        if (ex.requestMethod != "GET") return send(ex, 405, mapOf("error" to "GET only"))
        // The raw path, decoded once a segment: an id may hold '+' or '@' (an account's address).
        val segments = ex.requestURI.rawPath.split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8) }
        val q = params(ex.requestURI)
        val shown = shown()
        if (segments == listOf("api", "sync", "status")) return send(ex, 200, status(shown.firstOrNull(), shown, light = q["light"] == "1"))
        if (segments == listOf("api", "events")) return events(ex)
        if (segments == listOf("api", "smart-mailboxes")) return smartMailboxes?.let { send(ex, 200, it.get()) } ?: send(ex, 404, mapOf("error" to "This Mail service keeps no smart mailboxes."))
        if (segments == listOf("api", "quiet-rules")) return quietRules?.let { send(ex, 200, rulesJson(it.get())) } ?: send(ex, 404, mapOf("error" to "This Mail service keeps no rules over Quiet."))
        if (segments == listOf("api", "accounts")) return send(ex, 200, accountsJson())
        if (segments == listOf("api", "accounts", "gnome")) return send(ex, 200, gnomeJson())
        if (segments == listOf("api", "contacts", "computer")) return send(ex, 200, accounts?.computerContactsView() ?: ComputerContactsView(available = false))
        if (segments == listOf("api", "models")) {
            val models = models ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
            // ?check=1: looked for now, never started (a GET carries no secret: POST /api/models/check may).
            return send(ex, 200, models.status(check = q["check"] == "1"))
        }
        if (segments == listOf("api", "models", "install")) return send(ex, 200, install?.look() ?: InstallView(InstallView.NONE))
        // ?offer=1: the offer asked for afresh, as the question before a restart is about to be asked.
        if (segments == listOf("api", "models", "restart")) return send(ex, 200, restart?.look(offer = q["offer"] == "1") ?: RestartView(RestartView.NONE))
        if (segments == listOf("api", "preferences")) {
            return accounts?.let { send(ex, 200, it.preferences.get().shown()) } ?: send(ex, 404, mapOf("error" to "This Mail service has no settings."))
        }
        if (shown.isEmpty()) return send(ex, 503, mapOf("error" to "no account synced yet"))
        when {
            segments == listOf("api", "threads") && q["ids"] != null -> {
                val ids = q["ids"]!!.split(',').filter { it.isNotBlank() }.take(500)
                val found = store.threadsById(ids).filter { it.account in shown && it.mailbox != null }
                send(ex, 200, mapOf(
                    "me" to mine(shown).firstOrNull(),
                    "mine" to mine(shown),
                    "threads" to render(found, starts = true),
                    "next" to null,
                    "missing" to ids.toSet() - found.map { it.id }.toSet(),
                ))
            }
            segments == listOf("api", "threads") -> {
                val place = Place.of(q["place"] ?: "inbox") ?: return send(ex, 400, mapOf("error" to "unknown place"))
                val limit = (q["limit"]?.toIntOrNull() ?: 100).coerceIn(1, 500)
                // A time alone, as an older window asks, or a cursor of [PageCursor]'s.
                val before = q["before"]?.let { PageCursor.parse(it) ?: it.toLongOrNull()?.let(PageCursor::before) ?: return send(ex, 400, mapOf("error" to "bad before")) }
                send(ex, 200, listPage(shown, place, limit, before, q["through"].orEmpty().split(',').filter { it.isNotBlank() }.take(500)))
            }
            segments.size == 3 && segments[1] == "threads" -> {
                val t = shownThread(segments[2], shown) ?: return send(ex, 404, mapOf("error" to "no such thread"))
                send(ex, 200, render(listOf(t), perThread = 500, starts = true).single())
            }
            segments.size == 4 && segments[1] == "threads" && segments[3] == "bodies" -> {
                val t = shownThread(segments[2], shown) ?: return send(ex, 404, mapOf("error" to "no such thread"))
                send(ex, 200, mapOf("thread" to t.id, "messages" to bodies(t)))
            }
            segments.size == 4 && segments[1] == "threads" && segments[3] == "summary" -> {
                val summaries = summaries ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
                val t = shownThread(segments[2], shown) ?: return send(ex, 404, mapOf("error" to "no such thread"))
                send(ex, 200, summaries.read(t, shown, ownAddresses(shown), q["account"]?.let(::accountByAddress)))
            }
            segments.size == 3 && segments[1] == "pictures" -> picture(ex, segments[2], shown)
            // A draft made elsewhere's Bcc, read from its server as it opens in Compose (#254): the sync stores none.
            segments.size == 4 && segments[1] == "messages" && segments[3] == "bcc" -> {
                val m = store.draftOpened(segments[2])?.takeIf { it.account in shown && Gmail.DRAFT in it.labelIds.orEmpty() }
                    ?: return send(ex, 404, mapOf("error" to "no such draft"))
                val bcc = try {
                    accounts?.draftBcc(m) ?: return send(ex, 404, mapOf("error" to "no such draft"))
                } catch (e: Exception) {
                    log("Couldn't read a draft's Bcc (${e.javaClass.simpleName})")
                    return notAsked(ex, m.account, e)
                }
                send(ex, 200, mapOf("bcc" to bcc.map { PersonJson(it.email, it.name) }))
            }
            segments.size == 3 && segments[1] == "invites" -> {
                // An invitation it can't read is none: the message shows as it is, never with an error.
                val id = segments[2]
                val m = store.messages(listOf(id)).firstOrNull()?.takeIf { it.account in shown } ?: return send(ex, 404, mapOf("error" to "no such message"))
                send(ex, 200, mapOf("invite" to runCatching { invites.json(m.id) }.getOrNull()))
            }
            // The organiser's own copy of an event sent from Mail (#238), for the desktop's calendar app: METHOD:PUBLISH.
            segments.size == 4 && segments[1] == "organised" && segments[3] == "calendar" -> {
                val e = store.organisedEvent(segments[2])?.takeIf { it.account in shown } ?: return send(ex, 404, mapOf("error" to "no such event"))
                publishCopy(ex, invites.organised.publish(e))
            }
            // A guest's own copy of an event they answered yes or maybe from Mail (#289), for the calendar app: METHOD:PUBLISH.
            segments.size == 4 && segments[1] == "answered" && segments[3] == "calendar" -> {
                val event = segments[2].takeIf { it.substringBefore(":i:", "") in shown } ?: return send(ex, 404, mapOf("error" to "no such event"))
                publishCopy(ex, runCatching { invites.publishAnswered(event) }.getOrNull() ?: return send(ex, 404, mapOf("error" to "no such event")))
            }
            segments.size == 4 && segments[1] == "attachments" && segments[3] == "content" -> file(ex, segments[2], shown)
            segments.size == 4 && segments[1] == "attachments" && segments[3] == "thumb" -> thumb(ex, segments[2], shown, make = q["make"] == "1")
            segments.size == 4 && segments[1] == "attachments" && segments[3] == "pages" -> pageCount(ex, segments[2], shown)
            segments.size == 5 && segments[1] == "attachments" && segments[3] == "pages" -> page(ex, segments[2], segments[4], shown)
            segments == listOf("api", "search") -> {
                val limit = (q["limit"]?.toIntOrNull() ?: 30).coerceIn(1, 200)
                val narrow = try {
                    require(q["order"] in setOf(null, "newest")) { "unknown order" }
                    require(q["count"] in setOf(null, "1")) { "bad count" }
                    Narrow.of(q)
                } catch (e: IllegalArgumentException) {
                    return send(ex, 400, mapOf("error" to e.message))
                }
                if (q["count"] == "1") {
                    val n = mailSearch.count(shown, q["q"].orEmpty(), narrow, MOST_COUNTED + 1, files = q["files"] == "1")
                    return send(ex, 200, mapOf("query" to q["q"], "count" to minOf(n, MOST_COUNTED), "more" to (n > MOST_COUNTED)))
                }
                // Where a page starts: the time the first page was ranked as of, so the pages after it follow on, and how many threads came before it.
                val (now, offset) = q["after"]?.let { searchCursor(it) ?: return send(ex, 400, mapOf("error" to "bad after")) } ?: (System.currentTimeMillis() to 0)
                // One more than the page: whether there is a next.
                val found = mailSearch.find(shown, q["q"].orEmpty(), narrow, limit + 1, files = q["files"] == "1", offset = offset, now = now, newest = q["order"] == "newest")
                val next = if (found.size > limit) "$now:${offset + limit}" else null
                send(ex, 200, mapOf("query" to q["q"], "hits" to hits(found.take(limit)), "next" to next))
            }
            segments == listOf("api", "media") -> {
                val kind = MediaKind.of(q["kind"] ?: "all") ?: return send(ex, 400, mapOf("error" to "unknown kind"))
                val limit = (q["limit"]?.toIntOrNull() ?: 60).coerceIn(1, 200)
                val before = q["before"]?.let { PageCursor.parse(it) ?: return send(ex, 400, mapOf("error" to "bad before")) }
                val page = media.find(shown, kind, q["q"].orEmpty(), limit, before)
                val threads = page.files.map { it.thread }.distinctBy { it.id }
                send(ex, 200, mapOf(
                    "me" to mine(shown).firstOrNull(),
                    "mine" to mine(shown),
                    "threads" to render(threads, keep = page.files.mapTo(HashSet()) { it.file.messageId }),
                    "files" to page.files.map { mapOf("id" to it.file.id, "thread" to it.thread.id, "message" to it.file.messageId) },
                    "next" to page.next?.toString(),
                ))
            }
            segments == listOf("api", "people") -> {
                val not = q["not"].orEmpty().split(',').mapNotNullTo(HashSet()) { a -> a.trim().lowercase().ifEmpty { null } }
                send(ex, 200, mapOf("people" to contacts.suggest(q["q"].orEmpty(), shown, own = mine(shown).toSet(), not = not)))
            }
            segments == listOf("api", "contacts") -> send(ex, 200, mapOf("people" to contacts.saved(shown)))
            segments == listOf("api", "sender") -> {
                val address = q["address"]?.trim()?.lowercase()?.takeIf { '@' in it } ?: return send(ex, 400, mapOf("error" to "address needed"))
                val before = q["before"]?.toLongOrNull() ?: Long.MAX_VALUE
                send(ex, 200, mapOf("address" to address, "earlier" to shown.sumOf { store.sentBefore(it, address, before) }))
            }
            else -> send(ex, 404, mapOf("error" to "not found"))
        }
    }

    /** A page of [place]'s list, as GET /api/threads?place= answers it: [limit] threads, or as many as it takes to reach one of [through]. */
    private fun listPage(shown: Set<String>, place: Place, limit: Int, before: PageCursor?, through: List<String> = emptyList()): Map<String, Any?> {
        val at = if (through.isEmpty() || before != null) null else store.timeIn(shown, place, through)
        // Each account's own count too, by address, for its mailboxes in the sidebar (Inbox under each account), and how
        // many of them are down to [at].
        val counts = shown.map { if (at == null) store.placeCount(it, place) to 0L else store.placeCountTo(it, place, at) }
        val totals = shown.map(Ids::emailOf).zip(counts) { email, n -> email to n.first }.toMap()
        val rows = counts.sumOf { it.second }
        val reached = at != null && rows <= THROUGH_MOST
        val size = if (reached) maxOf(limit, rows.toInt() + THROUGH_AFTER) else limit
        // Every account's, newest first: each account's newest [limit], or its own down to [at] and those after, merged.
        val threads = shown.zip(counts).flatMap { (a, n) -> store.threads(a, place, if (reached) maxOf(limit, n.second.toInt() + THROUGH_AFTER) else limit, before) }.sortedWith(PageCursor.NEWEST_FIRST).take(size)
        return mapOf(
            "me" to mine(shown).firstOrNull(),
            "mine" to mine(shown),
            "threads" to render(threads),
            "next" to if (threads.size == size) threads.last().let { PageCursor(it.lastAt ?: 0, it.id).toString() } else null,
            "total" to totals.values.sum(),
            "totals" to totals,
        ) + if (through.isEmpty()) emptyMap() else mapOf("through" to reached)
    }

    /**
     * Reads the Inbox's first page once and answers no one: at start, while the app opens its window, so the window's
     * own first pages find the code compiled and the store's pages read in (issue #37). A failure is the window's to
     * meet, not this.
     */
    fun warm(limit: Int = 100) {
        runCatching {
            val shown = shown()
            if (shown.isNotEmpty()) json.writeValueAsBytes(listPage(shown, Place.INBOX, limit, null))
        }
    }

    /** Reads who is in the mail, for Compose's suggestions, before anyone types: the first answer would wait for it. */
    fun warmPeople() {
        val shown = shown()
        if (shown.isNotEmpty()) contacts.suggest("a", shown, own = emptySet())
    }

    /** Whether [ex] carries this run's secret: every write needs it. Compared in constant time. */
    private fun authorized(ex: HttpExchange): Boolean {
        val given = ex.requestHeaders.getFirst("X-Mail-Secret")
        return secret != null && given != null && MessageDigest.isEqual(secret.toByteArray(), given.toByteArray())
    }

    private fun jsonBody(ex: HttpExchange): Boolean = ex.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim()?.lowercase() == "application/json"

    /**
     * GET /api/accounts: each account, whether Mail can sign in from the app (to Google: canSignIn; to Microsoft:
     * canSignInMicrosoft), and the latest sign-in's progress. `now` is when they were listed ([RunTime]), and each one's
     * `signedInAt` when it was last signed in to; `leaving`, those left out as they are being signed out of ([Accounts.Listed]).
     */
    private fun accountsJson(): Map<String, Any?> {
        // First: one signed in to as they are listed is later than this, or among them.
        val now = accounts?.now()
        val (list, leaving) = accounts?.listed() ?: Accounts.Listed(shown().map { AccountView(it, Ids.emailOf(it), null, "signed-in") })
        return mapOf("accounts" to list, "leaving" to leaving, "now" to now, "keyring" to (accounts?.keyringState ?: KeyringState.OPEN).json, "left" to accounts?.leftSignIns().orEmpty(), "canSignIn" to (accounts?.canSignIn == true), "canSignInMicrosoft" to (accounts?.canSignInMicrosoft == true), "signIn" to accounts?.signInState)
    }

    /**
     * GET /api/accounts/gnome: the accounts in GNOME's Online Accounts that Mail can have, {accounts: [{id, email, kind:
     * imap|google, service, inMail}]}; none on another desktop. Apart from the list, which needn't wait for GNOME.
     */
    private fun gnomeJson(): Map<String, Any?> = mapOf("accounts" to accounts?.gnomeAccounts().orEmpty())

    /**
     * The account writes, each needing the secret:
     *   POST /api/accounts/sign-in      starts a sign-in; gives {url}, Google's page, for the app to open in the browser.
     *                                   JSON {contacts: <id>}: asks for that Google account's contacts as well, and turns them
     *                                   on once Google says yes. JSON {email}: a sign-in to that address, filled in on Google's page
     *   DELETE /api/accounts/sign-in?contacts=<id>  gives that asking up
     *   POST /api/accounts/microsoft    starts a sign-in to a Microsoft account; gives {url}, Microsoft's page. JSON
     *                                   {again: <address>}: one Mail has, signed in to again
     *   POST /api/accounts/imap         JSON {email, password, provider: zoho|icloud|other, region?, imapHost?,
     *                                   imapPort?, imapSecurity?, smtpHost?, smtpPort?, smtpSecurity?, username?}:
     *                                   logs in to check, then adds the account; gives it, or {error} saying what to do
     *   POST /api/accounts/gnome        JSON {id}: adds one of GNOME's IMAP accounts ([gnomeJson]), checked first; answers as imap's does
     *   PUT /api/accounts/<id>          JSON {name}: the name it sends as; {contacts: true|false}: whether people from its
     *                                   address books are suggested (off removes those read); 409: Google is to be asked first;
     *                                   {aliases: [address]}: an IMAP account's other addresses, all of them (404: another's, whose provider says them)
     *   POST /api/accounts/<id>/drafts  before signing out: copies its drafts to its own Drafts, seconds at most, and gives
     *                                   {notCopied, maybeSent}, how many aren't there as they are here (#66), and how many of
     *                                   those may have been sent from another device (#179); 502: its server didn't say of every copy.
     *                                   JSON {unsaved: [draft id]}: its drafts Compose couldn't save, too large to keep (#445), counted too
     *   POST /api/accounts/<id>/copies  before signing out: makes the copies in its Sent still to be made, seconds at most, and
     *                                   gives {notInSent, sending}, how many messages that went still have none there (#571), and how many are still being sent (#574)
     *   DELETE /api/accounts/<id>       signs out: its sign-in and its mail on this computer gone; `at` says when ([RunTime], #844);
     *                                   `left` names the keyring entry that may still be there, which is removed once it can be
     */
    private fun accountWrite(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change accounts."))
        val accounts = accounts ?: return send(ex, 503, mapOf("error" to "This Mail service doesn't manage accounts."))
        val rest = URLDecoder.decode(ex.requestURI.rawPath.removePrefix("/api/accounts/").replace("+", "%2B"), StandardCharsets.UTF_8)
        when {
            ex.requestMethod == "POST" && rest == "sign-in" -> {
                if (!accounts.canSignIn) return send(ex, 503, mapOf("error" to "Mail has no Google sign-in set up (client_secret.json)."))
                val asked = if (jsonBody(ex)) runCatching { json.readTree(ex.requestBody.readNBytes(4096)) }.getOrNull() else null
                val contacts = asked?.path("contacts")
                if (contacts == null || contacts.isMissingNode) {
                    val email = asked?.path("email")?.takeIf { it.isTextual }?.asText()?.trim()?.lowercase()?.takeIf { '@' in it }
                    return send(ex, 200, mapOf("url" to accounts.signIn(email)))
                }
                val url = accounts.askContacts(contacts.asText("")) ?: return send(ex, 404, mapOf("error" to "This account has no contacts Mail can read."))
                send(ex, 200, mapOf("url" to url))
            }
            ex.requestMethod == "DELETE" && rest == "sign-in" -> {
                params(ex.requestURI)["contacts"]?.let(accounts::cancelAskContacts)
                send(ex, 200, emptyMap<String, Any?>())
            }
            ex.requestMethod == "POST" && rest == "microsoft" -> {
                if (!accounts.canSignInMicrosoft) return send(ex, 503, mapOf("error" to "Microsoft accounts can't be added yet."))
                val again = if (jsonBody(ex)) runCatching { json.readTree(ex.requestBody.readNBytes(4096)) }.getOrNull()?.path("again")?.takeIf { it.isTextual }?.asText() else null
                send(ex, 200, mapOf("url" to accounts.signInMicrosoft(again?.trim()?.lowercase()?.takeIf { '@' in it })))
            }
            ex.requestMethod == "POST" && rest == "imap" -> addImap(ex, accounts)
            ex.requestMethod == "POST" && rest == "gnome" -> {
                if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
                val id = runCatching { json.readTree(ex.requestBody.readNBytes(4096)) }.getOrNull()?.path("id")?.asText("").orEmpty()
                added(ex) { accounts.addGnome(id) }
            }
            ex.requestMethod == "PUT" && '/' !in rest -> {
                if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
                val body = runCatching { json.readTree(ex.requestBody.readNBytes(16_384)) }.getOrNull()
                    ?: return send(ex, 400, mapOf("error" to "Not something Mail understands."))
                val aliases = body.path("aliases")
                if (!aliases.isMissingNode) {
                    if (!aliases.isArray || aliases.any { !it.isTextual }) return send(ex, 400, mapOf("error" to "aliases is a list of addresses."))
                    if (aliases.size() > MAX_ALIASES) return send(ex, 400, mapOf("error" to "Mail keeps $MAX_ALIASES other addresses at most for an account."))
                    val given = aliases.map { it.asText().trim() }
                    given.firstOrNull { !Addresses.sendable(it) }?.let { return send(ex, 400, mapOf("error" to "“${it.take(100)}” ${Addresses.whyNot(it) ?: "isn’t an email address."}")) }
                    val done = accounts.setAliases(rest, given) ?: return send(ex, 404, mapOf("error" to "This account’s other addresses can’t be set in Mail."))
                    return send(ex, 200, done)
                }
                val contacts = body.path("contacts")
                if (!contacts.isMissingNode) {
                    if (!contacts.isBoolean) return send(ex, 400, mapOf("error" to "contacts is true or false."))
                    val done = accounts.setContacts(rest, contacts.asBoolean()) ?: return send(ex, 404, mapOf("error" to "This account has no contacts Mail can read."))
                    // Not given, or the keyring didn't give the sign-in that has it: turned on again, the window asks Google or it is found.
                    if (contacts.asBoolean() && done.contacts?.ask == true) return send(ex, 409, mapOf("error" to "Mail couldn't find Google's permission to read this account's contacts just now, so this stays off. Turn it on again in a moment."))
                    if (!body.has("name")) return send(ex, 200, done)
                }
                val name = body.path("name").takeIf { it.isTextual || it.isNull }?.asText(null)
                val done = accounts.rename(rest, name) ?: return send(ex, 404, mapOf("error" to "no such account"))
                send(ex, 200, done)
            }
            ex.requestMethod == "POST" && rest.endsWith("/drafts") ->
                try {
                    // Ids only, a few hundred at most: anything else in it is not one.
                    val asked = if (jsonBody(ex)) runCatching { json.readTree(ex.requestBody.readNBytes(64 * 1024)) }.getOrNull() else null
                    val unsaved = asked?.path("unsaved")?.takeIf { it.isArray }?.mapNotNull { n -> n.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() && it.length <= 128 } }?.distinct()?.take(500).orEmpty()
                    accounts.draftsNotCopied(rest.removeSuffix("/drafts"), unsaved)?.let { send(ex, 200, it) } ?: send(ex, 404, mapOf("error" to "no such account"))
                } catch (e: IOException) {
                    notAsked(ex, rest.removeSuffix("/drafts"), e)
                }
            ex.requestMethod == "POST" && rest.endsWith("/copies") ->
                accounts.copiesNotInSent(rest.removeSuffix("/copies"))?.let { send(ex, 200, it) } ?: send(ex, 404, mapOf("error" to "no such account"))
            ex.requestMethod == "DELETE" && '/' !in rest ->
                accounts.signOut(rest)?.let { send(ex, 200, mapOf("removed" to rest, "revoked" to it.revoked, "at" to it.at) + (it.left?.let { left -> mapOf("left" to left) }.orEmpty())) } ?: send(ex, 404, mapOf("error" to "no such account"))
            else -> send(ex, 404, mapOf("error" to "not found"))
        }
    }

    /**
     * POST /api/accounts/imap: an IMAP account signed in to. The password is read from the body, handed to the
     * keyring, and never logged or put in an answer: a refusal says only what to do.
     */
    private fun addImap(ex: HttpExchange, accounts: Accounts) {
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val body = runCatching { json.readTree(ex.requestBody.readNBytes(16 * 1024)) }.getOrNull()
            ?: return send(ex, 400, mapOf("error" to "Not something Mail understands."))
        fun text(name: String) = body.path(name).takeIf { it.isTextual }?.asText()?.trim()?.ifEmpty { null }
        fun port(name: String): Int? {
            val v = body.path(name)
            return when {
                v.isInt -> v.asInt()
                v.isTextual && v.asText().isNotBlank() -> v.asText().trim().toIntOrNull() ?: -1
                else -> null
            }
        }
        val password = body.path("password").takeIf { it.isTextual }?.asText().orEmpty()
        val request = ImapRequest(
            email = text("email").orEmpty(),
            service = text("provider") ?: "",
            region = text("region"),
            imapHost = text("imapHost"),
            imapPort = port("imapPort"),
            imapSecurity = text("imapSecurity"),
            smtpHost = text("smtpHost"),
            smtpPort = port("smtpPort"),
            smtpSecurity = text("smtpSecurity"),
            username = text("username"),
        )
        added(ex) { accounts.addImap(request, password) }
    }

    /** Answers with the IMAP account [add] adds, or why it wasn't; null: there is none to add. */
    private fun added(ex: HttpExchange, add: () -> AccountView?) {
        try {
            add()?.let { send(ex, 200, it) } ?: send(ex, 404, mapOf("error" to "This account is no longer in GNOME’s Settings, or its mail is switched off there."))
        } catch (e: ImapSettingsException) {
            send(ex, 400, mapOf("error" to e.message))
        } catch (e: ImapSignInException) {
            send(ex, if (e.refused) 401 else 502, mapOf("error" to e.message))
        }
    }

    /** POST /api/threads/<id>/summary {again?}: the secret, as it sets a model to work and changes what is kept. */
    private fun askSummary(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can ask for a summary."))
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val body = runCatching { json.readTree(ex.requestBody.readNBytes(1024)) }.getOrNull() ?: return send(ex, 400, mapOf("error" to "Not something Mail understands."))
        val summaries = summaries ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
        val segments = ex.requestURI.rawPath.split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it.replace("+", "%2B"), StandardCharsets.UTF_8) }
        val shown = shown()
        val t = segments.takeIf { it.size == 4 }?.let { shownThread(it[2], shown) } ?: return send(ex, 404, mapOf("error" to "no such thread"))
        send(ex, 200, summaries.ask(t, shown, ownAddresses(shown), only = params(ex.requestURI)["account"]?.let(::accountByAddress), again = body.path("again").asBoolean(false)))
    }

    /** POST /api/summaries/again: every summary kept is gone, to be written again; 409 while none could be, and then they stay. The secret, as for one. */
    private fun summariesAgain(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can have summaries written again."))
        val summaries = summaries ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
        if (!summaries.again()) return send(ex, 409, mapOf("error" to "Fornax4j isn’t running with the model for summaries, so those you have were kept."))
        send(ex, 200, mapOf("ok" to true))
    }

    /** The reader's own addresses, as summaries know them. */
    private fun ownAddresses(shown: Set<String>): Set<String> = mine(shown).mapTo(HashSet()) { it.lowercase() }

    /**
     * PUT /api/preferences: JSON with ownRepliesRead, name (text, or null for none) and/or downloadAttachments (all,
     * recent or opened) and/or summaries; gives them all. Needs the secret. A new download choice wakes each account's content fetch.
     */
    private fun putPreferences(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change settings."))
        val accounts = accounts ?: return send(ex, 503, mapOf("error" to "This Mail service has no settings."))
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val body = runCatching { json.readTree(ex.requestBody.readNBytes(4096)) }.getOrNull()
            ?: return send(ex, 400, mapOf("error" to "Not something Mail understands."))
        val own = body.path("ownRepliesRead")
        if (!own.isMissingNode && !own.isBoolean) return send(ex, 400, mapOf("error" to "ownRepliesRead is true or false."))
        val name = body.path("name")
        if (!name.isMissingNode && !name.isTextual && !name.isNull) return send(ex, 400, mapOf("error" to "name is text, or null for none."))
        val download = body.path("downloadAttachments")
        val choice = if (download.isMissingNode) null else Download.of(download.takeIf { it.isTextual }?.asText())
            ?: return send(ex, 400, mapOf("error" to "downloadAttachments is all, recent or opened."))
        val pictures = body.path("pictureLookups")
        if (!pictures.isMissingNode && !pictures.isBoolean) return send(ex, 400, mapOf("error" to "pictureLookups is true or false."))
        val services = body.path("pictureServices")
        if (!services.isMissingNode && !services.isBoolean) return send(ex, 400, mapOf("error" to "pictureServices is true or false."))
        val summarise = body.path("summaries")
        if (!summarise.isMissingNode && !summarise.isBoolean) return send(ex, 400, mapOf("error" to "summaries is true or false."))
        if (summarise.isBoolean) summaries?.set(summarise.asBoolean()) ?: accounts.preferences.update { it.copy(summaries = summarise.asBoolean()) }
        if (own.isBoolean) accounts.preferences.update { it.copy(ownRepliesRead = own.asBoolean()) }
        if (pictures.isBoolean) accounts.setPictureLookups(pictures.asBoolean())
        if (services.isBoolean) accounts.setPictureServices(services.asBoolean())
        if (!name.isMissingNode) accounts.setName(name.takeIf { it.isTextual }?.asText())
        if (choice != null) {
            accounts.preferences.update { it.copy(downloadAttachments = choice.json) }
            for (run in accounts.runs()) run.content.wake()
        }
        send(ex, 200, accounts.preferences.get().shown())
    }

    /**
     * PUT /api/smart-mailboxes: JSON {rev, mailboxes: [{id, name, words}]}, all of them in order, in place of those of
     * `rev`; gives them with their new one. 409, with those kept, where another window has changed them since. Needs the secret.
     */
    private fun putSmartMailboxes(ex: HttpExchange) =
        putRevised(ex, "smart mailboxes", smartMailboxes, "mailboxes", SmartMailbox::class.java, { rev, all -> put(rev, all) }, { get() })

    /**
     * PUT /api/quiet-rules: JSON {rev, rules: [{id, from, subject, madeAt}]}, kept as smart mailboxes are, and the Inbox
     * and Quiet sorted by them before it answers, as GET does. Needs the secret. 500 where the rules were kept but the
     * mail couldn't be sorted: it says so, as asking the same again would.
     */
    private fun putQuietRules(ex: HttpExchange) = try {
        putRevised(ex, "rules over Quiet", quietRules, "rules", QuietRule::class.java, { rev, all -> if (rev == 0L) accounts?.forgetQuietMoves(); get().rules.let { was -> put(rev, all)?.also { sortByRules(was) } }?.let(::rulesJson) }, { rulesJson(get()) })
    } catch (e: NotSortedException) {
        log("Sorting by the rules over Quiet failed (${e.cause?.javaClass?.simpleName})")
        send(ex, 500, mapOf("error" to "Your rules are saved, but Mail couldn’t sort your mail by them. It tries again when it next starts."))
    }

    private class NotSortedException(cause: Exception) : RuntimeException(cause)

    private fun sortByRules(was: List<QuietRule>) = try {
        store.applyQuietRules(was).also { accounts?.quietRulesChanged() }
    } catch (e: Exception) {
        throw NotSortedException(e)
    }

    /** The rules, each with how many conversations it keeps in the Inbox now (`keeps`). */
    private fun rulesJson(list: QuietRuleList): Map<String, Any> {
        val counted = quietCounts.now(shown(), list.rules)
        return mapOf("rev" to list.rev, "back" to counted.back, "rules" to list.rules.map { r ->
            val n = counted.byRule[r.id] ?: QuietCounts.Of()
            QuietRuleJson(r.id, r.from, r.subject, r.madeAt, r.gmail, r.suggestedBy, n.keeps, n.waiting)
        })
    }

    private val quietCounts = QuietCounts(store, accounts?.quietMoved)

    /**
     * POST /api/quiet-rules/change {rules}: what those in place of the ones kept would change in Gmail, {moves, kept, back} ([QuietCounts.Change]), to
     * be asked about before they are saved. Changes nothing. Needs the secret, as saving them does.
     */
    private fun changeOfQuietRules(ex: HttpExchange) {
        val kept = quietRules ?: return send(ex, 404, mapOf("error" to "This Mail service keeps no rules over Quiet."))
        val body = writeBody(ex, MOST_LIST_BYTES) ?: return
        val next = body.path("rules").takeIf { it.isArray }?.let { a -> runCatching { a.map { requireNotNull(json.treeToValue(it, QuietRule::class.java)) } }.getOrNull() }
            ?: return send(ex, 400, mapOf("error" to "Not something Mail understands."))
        send(ex, 200, quietCounts.change(shown(), kept.get().rules, next))
    }

    /**
     * POST /api/quiet-rules/suggest {threads, said}: the rules a local model reads in what the person says of a conversation
     * in Quiet ([threads]: those the window shows as one), to be shown to them ([RuleInWords]): {answer, rules: [{from, subject}], model}. Whom they are about is
     * from the conversation: its newest thread's sender, whom the window names. Keeps and changes nothing, and the words aren't logged. 404: it isn't in Quiet, or this service
     * has no models; 503 while the model can't answer, and why. The secret, as it sets a model to work.
     */
    private fun suggestQuietRules(ex: HttpExchange) {
        val body = writeBody(ex) ?: return
        val models = models ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
        val said = body.path("said").asText().trim()
        if (said.isEmpty() || said.length > RuleInWords.LONGEST) return send(ex, 400, mapOf("error" to "Say it in ${RuleInWords.LONGEST} characters at most."))
        val shown = shown()
        val thread = body.path("threads").take(100).mapNotNull { id -> shownThread(id.asText(), shown)?.takeIf { it.quiet != null } }.maxByOrNull { it.lastAt ?: 0 }
        val by = thread?.let { store.filedBy(listOf(it.id))[it.id] }?.let { store.messages(listOf(it.id)).firstOrNull() }
        val email = by?.fromEmail ?: return send(ex, 404, mapOf("error" to "This conversation isn’t in Quiet any more."))
        val recent = store.subjectsFrom(thread.account, email, RuleInWords.SUBJECTS)
        // This conversation's too, however old: its kind is likely the one meant, and one no subject has is asked back about.
        val own = by.subject?.takeIf { it.isNotBlank() && it !in recent }
        val subjects = if (own == null) recent else recent.take(RuleInWords.SUBJECTS - 1) + own
        val suggestion = try {
            RuleInWords.read(models, said, by.fromName, email, subjects)
        } catch (e: ModelsException) {
            log("Reading a rule in words failed (${e.javaClass.simpleName})")
            return send(ex, 503, mapOf("error" to e.message))
        }
        send(ex, 200, suggestion)
    }

    /** A PUT of JSON {rev, [field]: [[type]]}, all of [what] in place of those of `rev`: [put] by [kept], null where they have changed since `rev`, and then 409 with those there are ([now]). */
    private fun <K : Any, T : Any> putRevised(ex: HttpExchange, what: String, kept: K?, field: String, type: Class<T>, put: K.(Long, List<T>) -> Any?, now: K.() -> Any) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change $what."))
        kept ?: return send(ex, 503, mapOf("error" to "This Mail service keeps no $what."))
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val body = runCatching { json.readTree(ex.requestBody.readNBytes(MOST_LIST_BYTES)) }.getOrNull()
        val rev = body?.path("rev")?.takeIf { it.isIntegralNumber }?.asLong()
        val all = body?.path(field)?.takeIf { it.isArray }?.let { a -> runCatching { a.map { requireNotNull(json.treeToValue(it, type)) } }.getOrNull() }
        if (rev == null || all == null) return send(ex, 400, mapOf("error" to "Not something Mail understands."))
        val next = try {
            kept.put(rev, all)
        } catch (e: IllegalArgumentException) {
            return send(ex, 400, mapOf("error" to e.message))
        }
        if (next == null) send(ex, 409, kept.now()) else send(ex, 200, next)
    }

    /**
     * PUT /api/contacts/computer {on}: people from this computer's own address books suggested, or not: then those read
     * are forgotten. Answers as GET does. Needs the secret.
     */
    private fun putComputerContacts(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change settings."))
        val accounts = accounts ?: return send(ex, 503, mapOf("error" to "This Mail service has no settings."))
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val on = runCatching { json.readTree(ex.requestBody.readNBytes(4096)) }.getOrNull()?.path("on")?.takeIf { it.isBoolean }
            ?: return send(ex, 400, mapOf("error" to "on is true or false."))
        accounts.setComputerContacts(on.asBoolean())
        send(ex, 200, accounts.computerContactsView())
    }

    /**
     * POST /api/models/install {version, model}: Fornax4j is installed, as it was offered to the person, then with model true the model for summaries; DELETE: that ends. Both
     * answer at once with what GET gives. Both need the secret.
     */
    private fun installFornax(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can install Fornax4j."))
        val install = install ?: return send(ex, 404, mapOf("error" to "This Mail service installs nothing."))
        if (ex.requestMethod == "DELETE") {
            install.cancel()
            return send(ex, 200, install.now())
        }
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "Send JSON."))
        val asked = runCatching { json.readTree(ex.requestBody.readNBytes(4096)) }.getOrNull()
        val version = asked?.path("version")?.takeIf { it.isTextual }?.asText()
            ?: return send(ex, 400, mapOf("error" to "Say which version."))
        if (!install.start(version, model = asked.path("model").asBoolean(false))) return send(ex, 409, mapOf("error" to "That version isn't on offer any more."))
        send(ex, 200, install.now())
    }

    /**
     * POST /api/models/restart: Settings' Restart, once the person has said yes (#752). The server running is asked to
     * stop and the one installed started, on a thread of its own; answers at once with how it stands, as GET does. 409:
     * none is offered now. Needs the secret: stopping the server every app shares is a change no web page may ask for.
     */
    private fun restartFornax(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can restart Fornax4j."))
        val restart = restart ?: return send(ex, 404, mapOf("error" to "This Mail service can't restart Fornax4j."))
        if (!restart.start()) return send(ex, 409, mapOf("error" to "There's no restart to make now."))
        send(ex, 200, restart.now())
    }

    /** POST /api/keyring/unlock: the person is asked to unlock it ([Accounts.unlock]); answers at once. Needs the secret; no body. */
    private fun unlock(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can ask for the keyring."))
        accounts?.unlock()
        send(ex, 200, emptyMap<String, Any?>())
    }

    /**
     * POST /api/keyring/remove: what signing out left in the keyring is tried again, which may ask the person: answers once
     * that is over, with what is `left` ([Accounts.removeLeftNow]). Needs the secret; no body.
     */
    private fun removeLeft(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can ask for the keyring."))
        send(ex, 200, mapOf("left" to accounts?.removeLeftNow().orEmpty()))
    }

    /**
     * POST /api/stop: the service stops, as on SIGTERM, for the app where there is none (Windows, #483). Answered first,
     * so the app knows it was heard. Needs the secret; no body.
     */
    private fun stopAsked(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can stop the service."))
        val stop = stopService ?: return send(ex, 503, mapOf("error" to "This Mail service can't be asked to stop."))
        send(ex, 202, emptyMap<String, Any?>())
        stop()
    }

    /** POST /api/sync: Get new mail ([Accounts.checkNow]). Needs the secret, as a write does; no body. */
    private fun syncNow(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can ask for new mail."))
        val accounts = accounts ?: return send(ex, 503, mapOf("error" to "This Mail service doesn't manage accounts."))
        send(ex, 200, mapOf("failed" to accounts.checkNow().map { (email, problem) -> mapOf("account" to email, "problem" to problem.json) }))
    }

    /**
     * POST /api/models/check: Settings' Start Fornax4j and Check again. Fornax4j looked for now, and started when none runs and its install
     * names a launcher ([org.liberationdata.mail.models.Models.status] with start). Needs the secret, as a write does:
     * starting a program is a change no web page may ask for. No body; answers as GET /api/models does.
     */
    private fun checkModels(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can start Fornax4j."))
        val models = models ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
        send(ex, 200, models.status(check = true, start = Start.ALLOWED))
    }

    /** POST or DELETE /api/models/download/<role>: Settings' Download, and its Cancel. Gigabytes, so never at a web page's asking: needs the secret. */
    private fun downloadModel(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can download a model."))
        val models = models ?: return send(ex, 404, mapOf("error" to "This Mail service has no models."))
        val role = Role.of(ex.requestURI.rawPath.removePrefix("/api/models/download/")) ?: return send(ex, 404, mapOf("error" to "No such model."))
        send(ex, 200, models.download(role, cancel = ex.requestMethod == "DELETE"))
    }

    /** What the window's steps did, for Undo. */
    private val steps = Steps()

    /**
     * POST /api/threads/change: the secret, the body, then each thread's change in its account's Gmail, one at a time.
     * A thread that fails is named with why, for the window to put it back and say so; the rest go ahead.
     */
    private fun changeThreads(ex: HttpExchange) {
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change mail."))
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val body = runCatching { json.readTree(ex.requestBody.readNBytes(64 * 1024)) }.getOrNull()
            ?: return send(ex, 400, mapOf("error" to "Not something Mail understands."))
        val ids = body.path("threads").takeIf { it.isArray }?.map { it.asText() }?.distinct()
        if (ids == null || ids.isEmpty() || ids.size > 500) return send(ex, 400, mapOf("error" to "Name 1 to 500 threads."))
        fun bool(name: String) = body.path(name).takeIf { it.isBoolean }?.asBoolean()
        fun text(name: String) = body.path(name).takeIf { it.isTextual }?.asText()
        val step = text("step")?.take(64)
        val undo = text("undo")?.take(64)
        val change = runCatching { ThreadChange(bool("unread"), bool("flagged"), text("mailbox"), text("quiet")) }.getOrNull()
            ?: return send(ex, 400, mapOf("error" to "Not a change Mail can make."))
        val shown = shown()
        val deadline = System.nanoTime() + changeWithin.toNanos()
        val failed = ids.mapNotNull { id ->
            if (System.nanoTime() >= deadline) return@mapNotNull mapOf("id" to id, "error" to ThreadChanges.TOO_SLOW)
            val thread = store.thread(id)?.takeIf { it.account in shown } ?: return@mapNotNull mapOf("id" to id, "error" to "That conversation is gone.")
            val changes = changesOf(thread.account)
                ?: return@mapNotNull keyringSays()?.let { mapOf("id" to id, "error" to it, "waits" to true) } ?: mapOf("id" to id, "error" to "Mail isn't signed in to ${Ids.emailOf(thread.account)}.")
            try {
                if (undo != null) {
                    val did = steps.of(undo, id) ?: return@mapNotNull mapOf("id" to id, "error" to Steps.FORGOTTEN, "forgotten" to true)
                    if (did.isNotEmpty()) changes.undo(did, deadline)
                    steps.undone(undo, id)
                } else changes.apply(id, change, deadline, step?.let { steps.begin(it, id) } ?: {})
                null
            } catch (e: KeyringNotOpenException) {
                mapOf("id" to id, "error" to e.message, "waits" to true)
            } catch (e: ChangeFailedException) {
                // Left where it was moved since, the rest taken back: the window says only that (#353).
                val left = undo != null && e.message == Steps.MOVED_SINCE
                if (left) steps.undone(undo, id)
                mapOf("id" to id, "error" to e.message) + if (left) mapOf("left" to true) else emptyMap()
            } catch (e: Exception) {
                // Never a token or a body: the class only, and that in the log.
                log("A change to ${Ids.emailOf(thread.account)} failed (${e.javaClass.simpleName})")
                val service = accounts?.serviceOf(thread.account) ?: "Gmail"
                mapOf("id" to id, "error" to when (SyncProblem.of(e)) {
                    SyncProblem.SIGN_IN -> signInEnded(thread.account, service)
                    SyncProblem.UNREACHABLE -> "Mail couldn't reach $service. Try again in a moment."
                    else -> "Mail couldn't make the change. Try again in a moment."
                })
            }
        }
        send(ex, 200, mapOf("failed" to failed))
    }

    /** What to say of an account with no work started, when that is for want of the keyring; null: it isn't. */
    private fun keyringSays(): String? = accounts?.keyringState?.takeIf { it != KeyringState.OPEN }?.let { KeyringNotOpenException(it).message }

    /** A write's JSON body after the secret, or null with the refusal sent. */
    private fun writeBody(ex: HttpExchange, most: Int = 64 * 1024): com.fasterxml.jackson.databind.JsonNode? {
        if (!authorized(ex)) return null.also { send(ex, 403, mapOf("error" to "Only the Mail app can change mail.")) }
        if (!jsonBody(ex)) return null.also { send(ex, 415, mapOf("error" to "JSON only")) }
        return runCatching { json.readTree(ex.requestBody.readNBytes(most)) }.getOrNull()
            ?: null.also { send(ex, 400, mapOf("error" to "Not something Mail understands.")) }
    }

    /**
     * POST /api/conversations/split `{message}`: Move to a new conversation ([MailStore.splitOff]), here only (the
     * provider's own thread isn't changed). Answers the split's id, for Undo, and the threads changed, for the window
     * to load again; a refusal says why, in words.
     */
    private fun splitConversation(ex: HttpExchange) {
        val body = writeBody(ex) ?: return
        val id = body.path("message").takeIf { it.isTextual }?.asText() ?: return send(ex, 400, mapOf("error" to "Name a message."))
        if (Ids.accountOf(id) !in shown()) return send(ex, 404, mapOf("error" to "That message is gone."))
        when (val r = store.splitOff(id)) {
            is MailStore.SplitResult.Done -> send(ex, 200, mapOf("split" to r.split, "threads" to r.threads))
            is MailStore.SplitResult.Refused -> send(ex, 409, mapOf("error" to r.why))
        }
    }

    /** POST /api/conversations/rejoin `{split}`: Undo of a split ([MailStore.rejoin]). Answers the threads changed. */
    private fun rejoinConversation(ex: HttpExchange) {
        val body = writeBody(ex) ?: return
        val id = body.path("split").takeIf { it.isTextual }?.asText() ?: return send(ex, 400, mapOf("error" to "Name a split."))
        if (Ids.accountOf(id) !in shown()) return send(ex, 404, mapOf("error" to "That conversation is gone."))
        send(ex, 200, mapOf("threads" to (store.rejoin(id) ?: emptySet())))
    }

    /**
     * GET /api/drafts, PUT and DELETE /api/drafts/<id> (#42). Each change needs the secret. What they
     * say is never logged.
     */
    private fun drafts(ex: HttpExchange) {
        val rest = ex.requestURI.rawPath.removePrefix("/api/drafts").removePrefix("/")
        if (rest.isEmpty()) {
            if (ex.requestMethod != "GET") return send(ex, 405, mapOf("error" to "GET only"))
            return send(ex, 200, mapOf("drafts" to store.drafts().map { it.json() }))
        }
        if (rest.endsWith("/opened") && DRAFT_ID.matches(rest.removeSuffix("/opened"))) return opened(ex, rest.removeSuffix("/opened"))
        if (rest.endsWith("/sent") && DRAFT_ID.matches(rest.removeSuffix("/sent"))) return sentElsewhere(ex, rest.removeSuffix("/sent"))
        if (!DRAFT_ID.matches(rest)) return send(ex, 404, mapOf("error" to "no such draft"))
        when (ex.requestMethod) {
            "GET" -> store.draft(rest)?.takeUnless(store::hasGone)?.let { send(ex, 200, it.json()) } ?: send(ex, 404, mapOf("error" to "no such draft"))
            "DELETE" -> {
                if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change drafts."))
                val rev = params(ex.requestURI)["rev"]?.toLongOrNull()?.coerceAtLeast(0) ?: 0
                // Sent this run though its tombstone couldn't be written then: the page's Discard after it (drafts.sent)
                // leaves it sent, so no later save of it, after a restart too, is taken for an Undo.
                val reason = if (store.wentUnwritten(rest)) DraftTombstoneNode.SENT else DraftTombstoneNode.DISCARDED
                send(ex, 200, mapOf("removed" to store.removeDraft(rest, reason, rev)))
                // Its copy in the account's Drafts goes too (#43).
                accounts?.draftsChanged()
            }
            "PUT" -> {
                if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can change drafts."))
                if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
                val bytes = ex.requestBody.readNBytes(MAX_SEND_BYTES + 1)
                if (bytes.size > MAX_SEND_BYTES) return refuse(ex, 413, "This draft is too large to keep.")
                val given = try {
                    json.readValue<DraftJson>(bytes)
                } catch (_: Exception) {
                    return send(ex, 400, mapOf("error" to "Not a draft Mail can keep."))
                }
                if (given.id != rest || given.kind !in DRAFT_KINDS || given.attachments.size > MAX_FILES || given.sendId?.let { !SEND_ID.matches(it) } == true) {
                    return send(ex, 400, mapOf("error" to "Not a draft Mail can keep."))
                }
                val account = given.account?.trim()?.takeIf { it.isNotEmpty() }?.let(::accountByAddress)
                // Opened from a draft made elsewhere: named if it is one, or has gone from here since (changed there, say),
                // so Send asks after it (#347). The uploader takes it only if it is still here, in the account this goes from.
                // One Compose can't hold all of comes as `openedFrom` alone: named too, never taken ([DraftNode.APART]).
                val adopt = (given.server ?: given.openedFrom)?.takeIf { id -> account != null && id.length <= 2048 && Ids.accountOf(id)?.let(store::account) != null && store.messages(listOf(id)).all { Gmail.DRAFT in it.labelIds.orEmpty() } }
                val node = DraftNode(
                    id = rest, rev = given.rev, account = account, kind = given.kind, route = given.route.take(2048), threadId = given.threadId,
                    inReplyTo = given.inReplyTo, to = given.to, cc = given.cc, bcc = given.bcc, subject = given.subject, html = given.html,
                    attachments = given.attachments, sendId = given.sendId, open = given.open, modifiedAt = System.currentTimeMillis(), adopt = adopt,
                    adopted = if (given.server == null && adopt != null) DraftNode.APART else null,
                    bccFrom = given.bccFrom?.take(2048), fromAddress = account?.let { otherFrom(it, given.fromAddress?.take(320)) },
                    tookFiles = given.serverFiles?.takeIf { it && given.server != null && adopt != null },
                )
                // An Undo: sent on another device meanwhile, it must not come back to be sent again.
                if (account != null && store.draftTombstone(rest)?.let { it.reason == DraftTombstoneNode.DISCARDED && given.rev > it.rev } == true) accounts?.lookForSentDraft(account, rest)
                // Checked and kept in one transaction, so a send or a sign-out between the two can't be undone by it.
                val (status, answer) = store.transaction {
                    val tombstone = store.draftTombstone(rest)
                    when {
                        // Its message has gone: a save that was on its way, or a copy the page kept, must not bring it
                        // back, whatever its revision (it would be sent again); only words changed since are kept.
                        (store.wentUnwritten(rest) || tombstone?.reason == DraftTombstoneNode.SENT) && !store.changedSinceSent(node) -> 409 to mapOf("error" to "This message has been sent.")
                        // Discarded, and sent as it is on another device: only words changed since are kept.
                        tombstone?.sentElsewhere != null && tombstone.sentElsewhere == node.says() -> 409 to mapOf("error" to "This message has been sent.")
                        // Discarded: a version written before (a late save, a copy) is refused; one newer than all of
                        // them is the page's Undo, kept again (and the tombstone lifted).
                        tombstone?.reason == DraftTombstoneNode.DISCARDED && given.rev <= tombstone.rev -> 410 to mapOf("error" to "This draft was discarded.")
                        // Signed out (its drafts went with it), or never signed in: kept for no account, it would stay.
                        account != null && store.account(account) == null -> 422 to mapOf("error" to "This draft's account isn't signed in to Mail.")
                        // Kept if newer than the one kept; an older one (a retry, a slow save landing late) is answered with the kept one.
                        else -> 200 to store.saveDraftIfNewer(node).json()
                    }
                }
                send(ex, status, answer)
                // Its copy in the account's Drafts follows, in a while (#43).
                if (status == 200) accounts?.draftsChanged()
            }
            else -> send(ex, 405, mapOf("error" to "GET, PUT or DELETE"))
        }
    }

    /**
     * GET /api/drafts/<id>/opened?from=<message id>: before Compose sends draft [id], opened from the draft made elsewhere
     * `from` (and its Message-ID then, `messageId`, if known, which finds its newer version), whether that one is still as it was read (#347). `same`; else `changed` (known not to be deleted) and
     * `latest`, its newer version's message here and its thread, or null. 502 when its server can't be asked now.
     */
    private fun opened(ex: HttpExchange, id: String) {
        if (ex.requestMethod != "GET") return send(ex, 405, mapOf("error" to "GET only"))
        val asked = params(ex.requestURI)
        val from = asked["from"]?.take(2048)
        val account = (store.draft(id)?.adopt ?: from)?.let(Ids::accountOf)?.takeIf { it in shown() } ?: return send(ex, 404, mapOf("error" to "no such draft"))
        val now = try {
            accounts?.draftAsOpened(account, id, from, asked["messageId"]?.take(998)?.takeIf { it.isNotBlank() }) ?: return send(ex, 404, mapOf("error" to "no such draft"))
        } catch (e: Exception) {
            log("Couldn't ask whether a draft is as it was opened (${e.javaClass.simpleName})")
            return notAsked(ex, account, e)
        }
        send(ex, 200, mapOf("same" to now.same, "changed" to now.changed, "latest" to now.latest?.let { id -> store.messages(listOf(id)).firstOrNull() }?.let { mapOf("id" to it.id, "thread" to it.threadId) }))
    }

    /**
     * GET /api/drafts/<id>/sent: before Compose sends draft [id], whether another device may have sent it (#179). `sent`, and
     * `message`, what it was most likely sent as, with its thread, or null when that isn't here. Not sent, for all Mail knows, when its server can't be asked.
     */
    private fun sentElsewhere(ex: HttpExchange, id: String) {
        if (ex.requestMethod != "GET") return send(ex, 405, mapOf("error" to "GET only"))
        val account = store.draft(id)?.account?.takeIf { it in shown() }
        val found = account?.let { accounts?.draftSentElsewhere(it, id) }
        send(ex, 200, mapOf("sent" to (found != null), "message" to found?.message?.let { store.messages(listOf(it)).firstOrNull() }?.let { mapOf("id" to it.id, "thread" to it.threadId) }))
    }

    /** 502: [account]'s server couldn't be asked about a draft, as [e] says; `signIn` when it won't be until the person signs in again, which `error` says then (#364). */
    private fun notAsked(ex: HttpExchange, account: String, e: Exception) {
        val service = accounts?.serviceOf(account) ?: "the mail server"
        // As Settings shows it: with no sign-in kept there may be no work to ask at all.
        val state = accounts?.all()?.firstOrNull { it.id == account }?.state
        val signIn = when {
            state == "signed-out" -> "Mail isn't signed in to ${Ids.emailOf(account)}. Sign in to it again ${accounts?.signInPlace(account)}."
            state == "refused" || e is DraftSignInRefused || SyncProblem.of(e) == SyncProblem.SIGN_IN -> signInEnded(account, service)
            else -> null
        }
        send(ex, 502, if (signIn != null) mapOf("error" to signIn, "signIn" to true) else mapOf("error" to "Mail couldn't ask $service just now."))
    }

    /** [given] as the address a message from [account] goes from, lower case; null when it is the account's own, or none is given. */
    private fun otherFrom(account: String, given: String?): String? =
        given?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != Ids.emailOf(account).lowercase() }

    private fun DraftNode.json() = DraftJson(
        id = id, rev = rev, account = account?.let(Ids::emailOf), kind = kind, route = route, threadId = threadId, inReplyTo = inReplyTo,
        to = to, cc = cc, bcc = bcc, subject = subject, html = html, attachments = attachments, sendId = sendId, open = open, modifiedAt = modifiedAt,
        bccFrom = bccFrom ?: adopt.orEmpty(), fromAddress = fromAddress,
        adopt = adopt?.takeIf { account != null && adopted != DraftNode.APART && store.draftCopy(id, account) == null }, openedFrom = adopt, apart = adopted == DraftNode.APART,
        keptHere = account?.let { accounts?.run(it)?.drafts?.keptHere(this) }, maybeSent = sentAs != null,
    )

    private fun OutgoingFileNode.json() = OutgoingJson(id, name, type, size, kind.json)

    /** /api/outgoing: the files to send ([OutgoingFiles]). Only an id gives one, and nothing here takes or gives a path. */
    private fun outgoing(ex: HttpExchange) {
        val files = outgoing ?: return send(ex, 503, mapOf("error" to "This Mail service keeps no files to send."))
        val rest = ex.requestURI.rawPath.removePrefix("/api/outgoing").removePrefix("/")
        val q = params(ex.requestURI)
        when {
            rest.isEmpty() && ex.requestMethod == "POST" -> keepOutgoing(ex, files, q)
            ex.requestMethod != "GET" -> send(ex, 405, mapOf("error" to if (rest.isEmpty()) "GET or POST" else "GET only"))
            rest.isEmpty() -> {
                val ids = q["ids"].orEmpty().split(',').filter { it.isNotBlank() }.distinct().take(MAX_FILES)
                val kept = files.kept(ids)
                send(ex, 200, mapOf("files" to kept.map { it.json() }, "missing" to ids - kept.map { it.id }.toSet()))
            }
            rest == "limit" -> {
                val address = q["account"]?.trim()?.lowercase() ?: return send(ex, 400, mapOf("error" to "account needed"))
                val account = (accounts?.idOf(address) ?: Ids.account(address)).takeIf { it in shown() } ?: return send(ex, 404, mapOf("error" to "Mail isn't signed in to $address."))
                send(ex, 200, mapOf("account" to address, "bytes" to outboxOf(account)?.filesLimit(account), "file" to files.oneFile))
            }
            rest.endsWith("/content") -> {
                val (f, path) = files.file(rest.removeSuffix("/content")) ?: return send(ex, 404, mapOf("error" to "no such file"))
                serve(ex, path, f.name, f.type, f.kind)
            }
            OUTGOING_DRAWN.matches(rest) -> {
                val (id, what, n) = OUTGOING_DRAWN.matchEntire(rest)!!.destructured
                val (f, path) = files.file(id) ?: return send(ex, 404, mapOf("error" to "no such file"))
                when {
                    f.kind != FileKind.PDF -> send(ex, 404, mapOf("error" to "not a PDF"))
                    what == "thumb" -> outgoingThumb(ex, f, path)
                    n.isEmpty() -> sendPageCount(ex, path)
                    else -> sendPage(ex, outgoingKey(id), n) { path }
                }
            }
            else -> send(ex, 404, mapOf("error" to "no such file"))
        }
    }

    /** What [pages] keeps a file to send by: never a received file's id. */
    private fun outgoingKey(id: String) = "outgoing:$id"

    /** A PDF to send, small, for Compose: drawn when it is shown and kept in memory only, as most are sent and gone soon. */
    private fun outgoingThumb(ex: HttpExchange, f: OutgoingFileNode, path: java.nio.file.Path) {
        val key = outgoingKey(f.id)
        val jpeg = pages.get(key, THUMB) ?: when (val t = Thumbnailer.thumbnail(path, f.type, f.name)) {
            is Drawn.Made -> t.value.also { pages.put(key, THUMB, it) }
            Drawn.None -> return send(ex, 404, mapOf("error" to "no thumbnail"))
            Drawn.Busy -> return send(ex, 503, mapOf("error" to BUSY_DRAWING))
        }
        sendJpeg(ex, jpeg, "private, max-age=86400")
    }

    private fun keepOutgoing(ex: HttpExchange, files: OutgoingFiles, q: Map<String, String>) {
        // Before any of the body is read.
        if (!authorized(ex)) return send(ex, 403, mapOf("error" to "Only the Mail app can attach files."))
        try {
            val from = q["attachment"]
            val kept = if (from == null) {
                val name = q["name"] ?: return send(ex, 400, mapOf("error" to "name needed"))
                files.keep(name, ex.requestBody, ex.requestHeaders.getFirst("Content-Length")?.toLongOrNull())
            } else {
                val a = shownAttachment(from, shown()) ?: return send(ex, 404, mapOf("error" to "That file isn't in Mail any more, so it can't be attached."))
                val account = a.account ?: Ids.accountOf(from)
                val service = serviceOf(account)
                val named = a.name?.let { "“${OutgoingFiles.safeName(it)}”" } ?: "The file"
                val path = a.localPath?.let { this.files?.file(it) } ?: try {
                    contentOf(account)?.fileNow(from)?.second
                } catch (e: Exception) {
                    log("A file to attach couldn't be fetched (${e.javaClass.simpleName})")
                    return send(ex, 502, mapOf("error" to "$service didn't give Mail the file just now, so it isn't attached. Try again in a moment."))
                } ?: return send(ex, 404, mapOf("error" to "$named isn't on this computer, and $service no longer has it, so it can't be attached."))
                files.keepReceived(a.name ?: "attachment", path)
            }
            send(ex, 200, kept.json())
        } catch (e: FileRefusedException) {
            refuse(ex, e.status, e.message)
        }
    }

    /** POST /api/send: the secret first, then the body, then Gmail. Refusals say what to do, for Compose to show. */
    private fun sendMail(ex: HttpExchange) {
        if (!authorized(ex)) {
            return send(ex, 403, mapOf("error" to "Sending needs the Mail app's own service. Quit any other Mail service and open Mail again."))
        }
        if (!jsonBody(ex)) return send(ex, 415, mapOf("error" to "JSON only"))
        val bytes = ex.requestBody.readNBytes(MAX_SEND_BYTES + 1)
        if (bytes.size > MAX_SEND_BYTES) return refuse(ex, 413, "This message is too large to send.")
        val asked = try {
            json.readValue<SendRequest>(bytes)
        } catch (_: Exception) {
            return send(ex, 400, mapOf("error" to "Not a message Mail can send."))
        }
        // Every send names itself, so a retry of it can't send it twice (OnceOutbox).
        if (asked.sendId == null || !SEND_ID.matches(asked.sendId) || asked.draft?.let { !DRAFT_ID.matches(it) } == true ||
            asked.attachments.size > MAX_FILES || asked.attachments.any { !OutgoingFiles.ID.matches(it) }) {
            return send(ex, 400, mapOf("error" to "Not a message Mail can send."))
        }
        // An answer to an invitation: the service writes it, from what the invitation says; the page gives only the choice.
        if (asked.calendar != null || asked.calendarMethod != null || asked.calendarFile || (asked.invite != null && (asked.attachments.isNotEmpty() || !asked.bcc.isNullOrBlank()))) return send(ex, 400, mapOf("error" to "Not a message Mail can send."))
        // A new invitation (#238): the service writes it too, from the meeting as the person set it; the page gives the guests in To.
        if (asked.event != null && (asked.invite != null || asked.attachments.isNotEmpty() || asked.inReplyTo != null || asked.draft != null || !asked.cc.isNullOrBlank() || !asked.bcc.isNullOrBlank())) {
            return send(ex, 400, mapOf("error" to "Not a message Mail can send."))
        }
        // A change of one sent, or its cancellation (#241): the event it names, and nothing else of a message.
        if ((asked.change != null && asked.event == null) ||
            (asked.cancel != null && (asked.event != null || asked.invite != null || asked.attachments.isNotEmpty() || asked.inReplyTo != null || asked.draft != null || !asked.cc.isNullOrBlank() || !asked.bcc.isNullOrBlank()))) {
            return send(ex, 400, mapOf("error" to "Not a message Mail can send."))
        }
        // Its life in the log (#664): begun now, and ended with its answer, whichever way that comes.
        val begunAt = System.nanoTime()
        log(SendLog.begun(asked, logAccount(asked)))
        val reply = { status: Int, body: Any? ->
            log(SendLog.ended(asked, status, body, (System.nanoTime() - begunAt) / 1_000_000))
            send(ex, status, body)
        }
        // One change or cancellation of an event at a time (#241): two made from the same version would both go, with one SEQUENCE.
        val event = (asked.change ?: asked.cancel)?.event ?: return sendAsked(asked) { status, body -> reply(status, body) }
        // Another try of the same one may go beside it: the event is held until the last of them has ended (#398).
        val going = changing.compute(event) { _, held -> if (held == null) Changing(asked.sendId, 1) else if (held.sendId == asked.sendId) held.copy(tries = held.tries + 1) else held }
        if (going?.sendId != asked.sendId) return reply(400, notSent(asked, null, "Another change of this invitation is being sent. Try again in a moment."))
        // Answered once this try has let the event go: whoever has the answer may change it again at once (#393), unless another try is still going.
        lateinit var answer: Pair<Int, Map<String, Any?>>
        try {
            val say = { status: Int, body: Map<String, Any?> -> answer = status to body }
            if (asked.change?.after == true) sendSplit(asked, say) else sendAsked(asked, send = say)
        } finally {
            changing.computeIfPresent(event) { _, held -> held.copy(tries = held.tries - 1).takeIf { it.tries > 0 } }
        }
        reply(answer.first, answer.second)
    }

    /** The account [asked] goes from, as the log names it ([SendLog.account]): as [sendAsked] chooses it for a message. */
    private fun logAccount(asked: SendRequest): String {
        // A change or cancellation goes from the invitation's own account, whatever it asks: the store knows which.
        if (asked.change != null || asked.cancel != null) return SendLog.INVITATION_ACCOUNT
        val shown = shown().toList()
        // An answer to an invitation, from the account the invitation is in.
        val id = asked.invite?.let { Ids.accountOf(it.message) } ?: asked.account?.let(::accountByAddress) ?: asked.inReplyTo?.let(Ids::accountOf) ?: shown.firstOrNull()
            ?: return SendLog.account(null, 0)
        // Its kind from its id ("imap:…"): no read of the store, which a send mustn't wait on for a log line.
        return SendLog.account(id.substringBefore(':'), shown.indexOf(id) + 1)
    }

    /** The change or cancellation [sendId] of an event being sent now, by so many [tries] of it at once. */
    data class Changing(val sendId: String, val tries: Int)

    /** Whether an earlier try of [request] may have gone, or did ([OnceOutbox.Outcomes.mayHaveGone]). */
    private fun mayHaveGone(account: String?, request: SendRequest): Boolean = accounts?.mayHaveGone(account, request) ?: (outbox as? OnceOutbox)?.mayHaveGone(account, request) ?: false

    /** The answer to [asked] refused for [why], before anything was handed over: uncertain, and in those words, when an earlier try may have gone (#516), or the first of a split's two mails, which goes by a send id of its own (#618). [from]: null, as the page names it. */
    private fun notSent(asked: SendRequest, from: String?, why: String?): Map<String, Any?> =
        if (mayHaveGone(from ?: asked.account?.let(::accountByAddress) ?: shown().firstOrNull(), asked) || (asked.change?.after == true && invites.organised.endingMayHaveGone(asked))) mapOf("error" to why?.replace("nothing was sent", "nothing more was sent"), "uncertain" to true) else mapOf("error" to why)

    /**
     * Sends [asked], a change of a repeating event from one of its dates on (#618): the event ended before it, then the new invitation
     * that goes on from there ([Organised.split]). When only the first went, the answer says so, and asked again sends the second alone.
     */
    private fun sendSplit(asked: SendRequest, send: (Int, Map<String, Any?>) -> Unit) {
        val version = asked.change!!
        val from = store.organisedEvent(version.event)?.account?.takeIf { it in shown() } ?: return send(400, notSent(asked, null, "This invitation is no longer in Mail, so nothing more was sent."))
        val split = try {
            invites.organised.split(asked, asked.event!!, from, accounts?.nameOf(Ids.emailOf(from)), ownAddresses(from))
        } catch (e: SendRefusedException) {
            return send(400, notSent(asked, from, e.message))
        }
        // With no date before it, all of it is changed.
        if (split == null) return sendAsked(asked.copy(change = version.copy(date = null, after = false)), send = send)
        var ended: Pair<Int, Map<String, Any?>>? = null
        val missed = Missed()
        sendAsked(split.endingAsked, split.ending, missed) { status, body -> ended = status to body }
        val (first, why) = ended!!
        // It may have gone all the same, only those an earlier change took off not told: the new invitation goes too, and that is said after.
        if (first != 200 && store.organisedEvent(version.event)?.sendId != split.ending.event.sendId) return send(first, why)
        // Those of the first half not told are named with the second's, or beside why that didn't go.
        sendAsked(split.goesOnAsked, split.goesOn, missed) { status, said ->
            val body = missed.beside(said)
            // Kept, it has gone, by this try or an earlier one: what is wrong then is with its change, or with telling those that took off.
            if (status == 200 || store.organisedEvent(split.goesOn.event.id) != null) {
                runCatching { invites.organised.link(split) }.onFailure { log("An invitation's two halves couldn't be linked (${it.javaClass.simpleName})") }
                return@sendAsked if (status == 200 && first != 200) send(first, why) else send(status, body)
            }
            // Never as waiting for the keyring, which would say that nothing has gone. One looked for and not found, Send again may send twice: its own words say so.
            send(status, body - setOf("locked", "keyring") + mapOf("uncertain" to true,
                "error" to "Guests have been told that the event ends before ${split.dayWords}, but the new invitation from then on hasn't gone, as far as Mail knows: ${(body["error"] as? String).orEmpty().replace("Nothing was sent", "Nothing more was sent").replace("nothing was sent", "nothing more was sent")}${if (body["looked"] == true) "" else " Send again sends only what is missing."}"))
        }
    }

    /** What a change that went still owes: the [mails] to some of its guests that couldn't go after it (#241, #619); of both halves of a split. */
    private class Missed {
        val mails = mutableListOf<org.liberationdata.mail.invites.Organised.Owed>()
        /** One was looked for in Sent, and not found ([SendUncertainException.looked]). */
        var looked = false
        /** One wasn't tried, as nothing goes just now ([ofThisMessage]), or its answer was lost: it may have gone, and Send again must look for it first. */
        var unsettled = false

        /** Whom Mail couldn't tell, and of what. */
        private fun what(): String {
            fun names(those: List<org.liberationdata.mail.invites.Organised.Owed>) = those.flatMap { it.guests }.map { it.name ?: it.email }.distinct().joinToString(", ")
            val (dates, off) = mails.partition { it.mail != null }
            return listOfNotNull(
                off.takeIf { it.isNotEmpty() }?.let { "tell those you took off the invitation (${names(it)})" },
                dates.takeIf { it.isNotEmpty() }?.let { "write to ${names(it)} about their date" },
            ).joinToString(" or ")
        }

        /** Names everyone not told. `looked` only when none is [unsettled]: Send again is the word to send all of them, also a second time. */
        fun answer(): Map<String, Any?> =
            mapOf("error" to "The change was sent, but Mail couldn't ${what()}. Send again ${if (mails.none { it.mail != null }) "tells them" else "does"}, and sends nothing twice to the others.", "uncertain" to true) +
                if (looked && !unsettled) mapOf("looked" to true) else emptyMap()

        /** [body], why a split's second mail didn't go, naming too those of its first half not told; `looked` only as in [answer], since Send again is for them as well. */
        fun beside(body: Map<String, Any?>): Map<String, Any?> {
            if (mails.isEmpty() || body == answer()) return body
            val error = (body["error"] as? String).orEmpty().let { if (unsettled) it.removeSuffix(SENT_ANYWAY) else it }
            return (if (unsettled) body - "looked" else body) + ("error" to "$error Mail also couldn't ${what()}.")
        }
    }

    /** Who isn't a guest of an invitation from [account]: as the page has it, so not someone else they may send as, who is one (#275). */
    private fun ownAddresses(account: String): Set<String> = accounts?.let { a -> (a.aliasesOf(account) + Ids.emailOf(account)).map(Invites::normal).toSet() } ?: invites.own(account)

    /**
     * Sends [asked], checked by [sendMail]: the message as it is, or the one the service writes for an invitation or an answer to one, [planned]
     * when that is done already ([sendSplit]). [missed]: gets the mails of a change that couldn't go. [send]: given the answer, once, last.
     */
    private fun sendAsked(asked: SendRequest, planned: org.liberationdata.mail.invites.Organised.Plan? = null, missed: Missed = Missed(), send: (Int, Map<String, Any?>) -> Unit) {
        // Nothing goes now; but an earlier try of it may have, or did, and then it isn't said not to have (#516).
        fun refused(from: String?, why: String?, status: Int = 400) = notSent(asked, from, why).let { send(status, it) }
        // From the account that sent the invitation, whatever the page says.
        val changed = (asked.change ?: asked.cancel)?.let { v -> store.organisedEvent(v.event)?.account?.takeIf { it in shown() } ?: return refused(null, "This invitation is no longer in Mail, so nothing more was sent.") }
        val cancelling = asked.cancel?.let { version ->
            planned ?: try {
                invites.organised.cancel(asked, version)
            } catch (e: SendRefusedException) {
                return refused(changed, e.message)
            }
        }
        val inviting = cancelling ?: planned ?: asked.event?.let { event ->
            val from = changed ?: asked.account?.let(::accountByAddress) ?: shown().firstOrNull()
                ?: return refused(null, "Mail isn't signed in to any account.", 503)
            if (from !in shown()) return refused(from, "Mail isn't signed in to ${Ids.emailOf(from)}.")
            try {
                invites.organised.plan(asked, event, from, accounts?.nameOf(Ids.emailOf(from)), ownAddresses(from))
            } catch (e: SendRefusedException) {
                return refused(from, e.message)
            }
        }
        val answering = asked.invite?.let { choice ->
            if (Ids.accountOf(choice.message)?.takeIf { it in shown() } == null) return refused(Ids.accountOf(choice.message), "That invitation isn't in an account Mail is signed in to.")
            try {
                invites.reply(asked, choice)
            } catch (e: SendRefusedException) {
                return refused(Ids.accountOf(choice.message), e.message)
            }
        }
        val given = answering?.first ?: inviting?.send?.copy(fromAddress = null) ?: asked
        val sendId = given.sendId ?: return send(400, mapOf("error" to "Not a message Mail can send."))
        // From the account asked for; a reply from the account its message is in; else the first.
        val shown = shown()
        val account = given.account?.let(::accountByAddress)
            ?: given.inReplyTo?.let(Ids::accountOf)
            ?: shown.firstOrNull()
            ?: return send(503, mapOf("error" to "Mail isn't signed in to any account."))
        val request = given.copy(fromAddress = otherFrom(account, given.fromAddress))
        // Nothing goes now; but an earlier try may have, and isn't said not to.
        fun notNow(status: Int, why: String) = send(status, mapOf("error" to why) + if (inviting?.edited == true || mayHaveGone(account, request)) mapOf("uncertain" to true) else emptyMap())
        if (account !in shown) return notNow(400, "Mail isn't signed in to ${Ids.emailOf(account)}.")
        request.fromAddress?.takeIf { it !in accounts?.sendsFrom(account).orEmpty() }?.let {
            return notNow(400, "${Ids.emailOf(account)} doesn’t have $it as another address to send from now. Choose another in From.")
        }
        val service = accounts?.serviceOf(account) ?: "Gmail"
        // Nor is this a try: the window keeps it as it is, and sends it once the keyring is open.
        fun locked(e: KeyringNotOpenException) = send(503, mapOf("error" to e.message, "locked" to true, "keyring" to e.state.json))
        if (accounts?.waitsForKeyring(account) == true) return locked(KeyringNotOpenException(accounts.keyringState))
        val outbox = outboxOf(account) ?: return notNow(503, "Mail isn't connected to $service for ${Ids.emailOf(account)}. Sign in again in Settings.")
        try {
            inviting?.let(invites.organised::begin)
            val sent = try {
                outbox.deliver(account, request)
            } catch (e: Exception) {
                if (inviting == null) throw e
                if (e is SendUncertainException) {
                    invites.organised.mayHaveGone(inviting)
                    throw e
                }
                invites.organised.notSent(inviting)
                if (!inviting.edited || e is KeyringNotOpenException) throw e
                // Never told as nothing sent: the guests have, or may have, what an earlier try said (#241).
                log("What was changed since a try of an invitation couldn't be sent (${e.javaClass.simpleName})")
                val why = if (SyncProblem.of(e) == SyncProblem.SIGN_IN) signInEnded(account, service).trimEnd('.') else whyNotSent(e, service)
                return send(502, mapOf("error" to "Your changes couldn't be sent. $why. An earlier try may have sent this invitation as it was before you changed it. Send again sends your changes.", "uncertain" to true))
            }
            // Its first try went with other words, and nothing is kept of it (signed out of since): what it says now didn't go.
            if (inviting?.fresh == true && sent.edited) {
                invites.organised.notSent(inviting)
                return send(502, mapOf("error" to "An earlier try sent this invitation as it was before you changed it, and Mail no longer knows what that said, so your changes weren't sent. Look in Sent.", "uncertain" to true))
            }
            // An invitation answered: the answer is kept, by the event, now that it has gone; an earlier try's going counts.
            // Yes or maybe: the event the desktop hands to the calendar app now (#289), as `calendar`, once it is kept.
            answering?.let { (_, kept) ->
                val saved = runCatching { store.saveInviteAnswer(kept) }.onFailure { log("An invitation's answer went and couldn't be kept (${it.javaClass.simpleName})") }.isSuccess
                return send(200, mapOf("id" to sent.id) + (if (sent.already) mapOf("already" to true) else emptyMap()) +
                    if (saved && invites.handsOver(kept)) mapOf("calendar" to kept.id) else emptyMap())
            }
            // An invitation sent, changed or cancelled: the event is kept, its guests' answers followed from here. Its send id
            // is its version's own (#301), so what went is what it says, whatever a kept hash of it makes of that.
            inviting?.let { plan ->
                val kept = runCatching { invites.organised.keep(plan) }
                    .onFailure { log("An invitation went and its event couldn't be kept (${it.javaClass.simpleName})") }.getOrDefault(plan.event)
                // Those a change took off it, and guests of single dates (#619): told once the others have it. Not told, they are kept, and Send again tells them.
                // One that can't go keeps none of the others from it (#628).
                val waiting = mutableListOf<org.liberationdata.mail.invites.Organised.Owed>()
                var nothingGoes = false
                for (owed in invites.organised.owed(kept, asked)) {
                    // One that follows another is never tried before that has gone, so it surely hasn't.
                    val follows = waiting.any { invites.organised.follows(owed, it) }
                    if (nothingGoes || follows) {
                        waiting += owed
                        if (!follows) missed.unsettled = true
                        continue
                    }
                    try {
                        outbox.deliver(account, owed.send)
                    } catch (e: Exception) {
                        // The keyring locked by now too: held as not sent yet, it would say the change hadn't gone.
                        log("A change of an invitation went; a mail to some of its guests couldn't (${e.javaClass.simpleName})")
                        waiting += owed
                        if (!ofThisMessage(e)) nothingGoes = true
                        if (e is SendUncertainException) if (e.looked) missed.looked = true else missed.unsettled = true
                        continue
                    }
                    runCatching { invites.organised.told(kept, owed) }
                }
                missed.mails += waiting
                if (missed.mails.isNotEmpty()) return send(502, missed.answer())
                return send(200, mapOf("id" to sent.id) + (if (cancelling == null) mapOf("event" to kept.id) else emptyMap()) + if (sent.already) mapOf("already" to true) else emptyMap())
            }
            // Changed since the try that went: those words are kept as a draft of their own, to send as a new message.
            if (sent.edited) {
                val draft = try {
                    val id = java.util.UUID.nameUUIDFromBytes("${request.sendId}:${request.digest(account)}".toByteArray()).toString()
                    store.keepEdited(request.asDraft(id, account, request.inReplyTo?.let { store.messages(listOf(it)).firstOrNull()?.threadId }), request.draft)
                } catch (_: Exception) {
                    // Left in the Outbox as it is, with nothing lost; asked again, this is tried again.
                    return send(500, mapOf("error" to "An earlier try sent it as it was before you changed it, and Mail couldn't keep your changes as a draft. Check that this computer's disk has room, then press Send again.", "uncertain" to true))
                }
                // The old draft's copy in the account's Drafts goes, and the new one's is made (#43).
                accounts?.draftsChanged()
                return send(200, mapOf("id" to sent.id, "already" to true) + (draft?.let { mapOf("draft" to it.json()) }.orEmpty()))
            }
            // Sent: its draft goes now, whether or not the app is still there to say so. Never before: a send that
            // fails, or may not have gone, keeps it.
            // A draft that can't be deleted is no reason to answer that the message wasn't sent: the store
            // knows it has gone, and removes it once it can (MailStore.hasGone). Mail stopped before that, it comes back at the
            // next start, its send then a retry, looked for before it is sent again.
            request.draft?.let { draft ->
                runCatching { store.removeSent(draft, SendNode(SendNode.idOf(account, sendId), account, sendId, SendNode.FILED, draft, sent.id, System.currentTimeMillis(), request.digest(account))) }
                // A copy still in the account's Drafts (IMAP's; Gmail's drafts.send removed its own) goes now (#43).
                accounts?.draftsChanged()
            }
            send(200, if (sent.already) mapOf("id" to sent.id, "already" to true) else mapOf("id" to sent.id))
        } catch (e: KeyringNotOpenException) {
            locked(e)
        } catch (e: SendRefusedException) {
            send(400, mapOf("error" to e.message))
        } catch (e: SendUncertainException) {
            // Looked for, its words can name who it goes to (an address the server turned down): not logged.
            log("A send from ${Ids.emailOf(account)} may have gone: ${if (e.looked) "looked for, and not found" else e.message}${e.cause?.let { " (${it.javaClass.simpleName})" }.orEmpty()}")
            // Not found: nothing more will tell, so the person decides. Send again is then that decision.
            if (e.looked) return send(502, mapOf("error" to "${e.message}.$SENT_ANYWAY", "uncertain" to true, "looked" to true))
            send(502, mapOf("error" to "Mail can't tell yet whether it went (${e.message}). Look in Sent; Send again won't send it twice.", "uncertain" to true))
        } catch (_: SendTooSlowException) {
            send(503, mapOf("error" to "$service was too slow to take it just now. Nothing was sent; try again in a moment."))
        } catch (e: GmailException) {
            if (e.status == 413) return send(400, mapOf("error" to "Gmail turned the message down as too big, so nothing was sent.${if (request.attachments.isEmpty()) "" else " Remove a file, or send it another way."}"))
            val problem = SyncProblem.of(e)
            if (problem == SyncProblem.SIGN_IN) return send(502, mapOf("error" to signInEnded(account, service, ", so nothing was sent")))
            // A 403 that isn't a rate limit: the sign-in can't send, so waiting won't help.
            val why = if (e.status == 403 && problem != SyncProblem.LIMITED) "Mail's sign-in to Gmail may not allow sending; sign in again." else "Try again in a moment."
            send(502, mapOf("error" to "Gmail didn't send it (HTTP ${e.status}). $why"))
        } catch (e: NotSentException) {
            // A send that surely didn't go (an IMAP account's SMTP server), already in words.
            send(502, mapOf("error" to e.message) + if (inviting?.edited == true) mapOf("uncertain" to true) else emptyMap())
        } catch (e: IOException) {
            log("A send from ${Ids.emailOf(account)} couldn't reach $service (${e.javaClass.simpleName})")
            send(502, mapOf("error" to "Mail couldn't reach $service. Nothing was sent; try again."))
        } catch (e: IllegalStateException) {
            // OAuthToken's refresh, before anything was sent: the sign-in withdrawn, or Google down for the moment.
            if (SyncProblem.of(e) == SyncProblem.SIGN_IN) return send(502, mapOf("error" to signInEnded(account, service, ", so nothing was sent")))
            send(502, mapOf("error" to "$service couldn't check Mail's sign-in just now. Nothing was sent; try again in a moment."))
        }
    }

    /** What to say when a send, a change or a question about a draft finds [account]'s sign-in withdrawn; and a round soon, for Settings to say the same. */
    private fun signInEnded(account: String, service: String, so: String = ""): String {
        accounts?.run(account)?.syncSoon()
        return "$service no longer accepts Mail's sign-in$so. Sign in to ${Ids.emailOf(account)} again ${accounts?.signInPlace(account) ?: "in Settings › Accounts"}."
    }

    private fun shownThread(id: String, shown: Set<String>): ThreadNode? = store.thread(id)?.takeIf { it.account in shown && it.mailbox != null }

    /**
     * Threads with their messages' headers, snippets and files, the newest [perThread] of each, and those of [keep]
     * however far back (a file's message, for Media); with [starts], each message's `first` mark.
     */
    internal fun render(threads: List<ThreadNode>, perThread: Int = 30, keep: Set<String> = emptySet(), starts: Boolean = false): List<ThreadJson> {
        val messages = store.messagesOf(threads.map { it.id }).groupBy { it.threadId }
        val emails = threads.flatMap { it.latestToEmails.orEmpty() + listOfNotNull(it.latestFromEmail) } +
            messages.values.flatten().flatMap { it.toEmails.orEmpty() + it.ccEmails.orEmpty() + listOfNotNull(it.fromEmail) }
        val people = store.people(emails.toSet())
        fun person(email: String?, name: String? = null): PersonJson? = email?.let { PersonJson(it, name ?: people[it]?.name) }
        fun recipients(emails: List<String>?, names: List<String>?) =
            emails.orEmpty().mapIndexed { i, email -> PersonJson(email, people[email]?.name, names?.getOrNull(i)?.ifEmpty { null }) }
        val shown = threads.associate { t ->
            val all = messages[t.id].orEmpty().filter { shownIn(it, t) }
            val newest = all.takeLast(perThread)
            t.id to if (keep.isEmpty() || all.size == newest.size) newest else newest.mapTo(HashSet()) { it.id }.let { n -> all.filter { it.id in n || it.id in keep } }
        }
        val pictures = picturesFor(shown.values.flatten())
        // Only messages that have files are looked up: most have none. Also while one's body is to be fetched again.
        val atts = store.attachmentsOf(shown.values.flatten().filter { it.hasAttachments == true }.map { it.id })
        val answered = store.answeredBy(shown.values.flatten().filter { Gmail.DRAFT in it.labelIds.orEmpty() })
        val firsts = if (starts) store.conversationStarts(threads) else null
        return threads.map { t ->
            val ms = shown[t.id].orEmpty()
            ThreadJson(
                id = t.id,
                account = Ids.emailOf(t.account),
                conversation = t.conversationOf,
                split = t.split,
                subject = t.subject,
                mailbox = t.mailbox,
                inSent = t.inSent == true,
                inDrafts = t.inDrafts == true,
                quiet = t.quiet,
                quietFrom = t.quiet?.let { sortedBy(messages[t.id].orEmpty().map { it.facts() }) }?.let { person(it.fromEmail, it.fromName) },
                unread = t.unread == true,
                flagged = t.flagged == true,
                hasAttachments = t.hasAttachments == true,
                messageCount = t.messageCount ?: ms.size.toLong(),
                latest = LatestJson(t.latestMessageId, person(t.latestFromEmail, t.latestFromName), t.latestToEmails.orEmpty().mapNotNull { person(it) }, iso(t.lastAt), t.latestSnippet),
                messages = ms.map { m ->
                    MessageJson(
                        m.id, person(m.fromEmail, m.fromName), recipients(m.toEmails, m.toNames), recipients(m.ccEmails, m.ccNames),
                        iso(m.at), m.snippet, m.subject, m.hasAttachments == true,
                        attachments = atts[m.id].orEmpty().filter { it.listed == true }.map(::attachmentJson),
                        bodyFetched = m.bodyFetched == true,
                        messageId = m.messageId,
                        picture = pictures[m.id]?.picture,
                        icon = pictures[m.id]?.icon?.takeIf { it },
                        photo = pictures[m.id]?.photo,
                        first = firsts?.let { m.id in it },
                        draft = true.takeIf { Gmail.DRAFT in m.labelIds.orEmpty() },
                        answers = answered[m.id]?.let { AnsweredJson(it.id, it.threadId) },
                        replyTo = m.replyToEmails?.ifEmpty { null }?.map { PersonJson(it, null) },
                    )
                },
            )
        }
    }

    /**
     * The pictures of [messages]' senders, by message id: only of mail proven for them ([MessageNode.provenDomain]), in
     * the one order they are shown in: the photo in the address books for the From address (only when its own domain is
     * the one proven: a From anyone could have written gets none, as the photo would vouch for a message it never came
     * with), then its domain's logo, then what the first of the sources on the web gave, as far as each is on. The
     * photo is given apart ([MessagePictures.photo]), as it follows the contacts' switches rather than Look up sender
     * pictures, so the app can drop either at once; the app draws the first it has ([picturesInOrder] in ui.tsx).
     */
    private fun picturesFor(messages: List<MessageNode>): Map<String, MessagePictures> {
        val proven = messages.filter { it.provenDomain() != null }
        if (proven.isEmpty()) return emptyMap()
        val photos = contacts.photos(shown())
        val logos = pictureHashes(proven.mapTo(HashSet()) { it.account })
        val found = HashMap<String, MessagePictures>()
        for (m in proven) {
            val from = m.fromEmail?.lowercase()
            val photo = from?.takeIf { Domains.of(it) == m.provenDomain() }?.let(photos::get)
            val logo = logos[m.account to m.provenDomain()!!]
            if (photo != null || logo != null) found[m.id] = MessagePictures(photo, logo)
        }
        val accounts = this.accounts?.takeIf { it.preferences.get().asksPictureServices() } ?: return found
        for (source in accounts.pictureSources) {
            val asked = proven.filter { found[it.id]?.picture == null && it.fromEmail != null }
                .mapNotNull { m -> source.keyOf(MailStore.Sender(m.fromEmail!!, m.provenDomain()!!))?.let { m.id to WebPictureNode.idOf(m.account, source.name, it) } }
            val given = store.webPictureHashes(asked.map { it.second })
            for ((message, id) in asked) given[id]?.let { found[message] = MessagePictures(found[message]?.photo, it, source.icon) }
        }
        return found
    }

    /** Each account's kept logos by domain, while picture lookups are on: `(account, domain)` to hash. */
    private fun pictureHashes(accounts: Set<String>): Map<Pair<String, String>, String> {
        if (this.accounts?.preferences?.get()?.pictureLookups == false) return emptyMap()
        return accounts.flatMap { a -> store.pictures(a).mapNotNull { p -> p.hash?.let { (a to p.domain) to it } } }.toMap()
    }

    /**
     * A sender's picture, served so it can do nothing but be drawn: a logo made safe again as it is read ([SvgSafety]), as
     * image/svg+xml, never sniffed, under a CSP with no scripts and no fetches, in a sandbox. The app draws it with
     * `<img>`, which runs no script in an SVG anyway. One from the web ([WebPictureNode]) is the JPEG Mail drew of it. Or
     * a photo from the address books ([ContactBook.photo]), a JPEG made by Mail, served as a thumbnail is. Named by its
     * hash, so it never changes: cached a week. Logos while picture lookups are on, those from the web while their
     * sources are asked too; photos while the contacts they are of are kept, whatever those switches say.
     */
    private fun picture(ex: HttpExchange, hash: String, shown: Set<String>) {
        if (!Regex("^[0-9a-f]{64}$").matches(hash)) return send(ex, 404, mapOf("error" to "no such picture"))
        val prefs = this.accounts?.preferences?.get()
        fun kept(file: String?) = file?.let { files?.file(it) }?.let { Files.readAllBytes(it) }
        val logo = store.pictureByHash(hash, shown)?.takeIf { prefs?.pictureLookups != false }
        val bytes = if (logo != null) kept(logo.file)?.let(SvgSafety::sanitise)
        else store.webPictureByHash(hash, shown)?.takeIf { prefs?.asksPictureServices() == true }?.let { kept(it.file) }
        if (bytes == null) {
            val photo = contacts.photo(hash, shown) ?: return send(ex, 404, mapOf("error" to "no such picture"))
            return sendJpeg(ex, photo, "private, max-age=604800, immutable")
        }
        ex.responseHeaders.set("Content-Type", if (logo != null) "image/svg+xml" else "image/jpeg")
        ex.responseHeaders.set("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.set("Cache-Control", "private, max-age=604800, immutable")
        ex.responseHeaders.set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun attachmentJson(a: AttachmentNode) = AttachmentJson(a.id, a.name, a.mimeType, a.size, a.inline == true, a.localPath != null, a.thumbPath != null, FileKind.of(a.mimeType, a.name).json)

    /** A thread's messages as it is shown: in the Trash, all of them; elsewhere those not in the Trash or Spam. */
    private fun shownIn(m: MessageNode, t: ThreadNode): Boolean {
        val labels = m.labelIds.orEmpty()
        return t.mailbox == "trash" || t.mailbox == "spam" || ("TRASH" !in labels && "SPAM" !in labels)
    }

    /** The bodies of a thread's shown messages, fetching those not stored yet; HTML made safe, `cid:` pictures served here. */
    private fun bodies(t: ThreadNode): List<BodyJson> {
        val ms = store.messagesOf(listOf(t.id)).filter { shownIn(it, t) }.takeLast(500)
        runCatching { contentOf(t.account)?.bodiesNow(ms.map { it.id }) }
        // Any whose picture, or right addresses (#599), wait for this shows them a moment later, the window told.
        accounts?.openedToRead(t.account, ms.filter { it.senderToRead() || it.misread() }.map { it.id })
        val bodies = store.bodies(ms.map { it.id })
        // One whose body can't be had (gone, or refused: false) has its snippet, all there is to read; a draft doesn't count as
        // fetched then, as Compose would open those first words as the whole of it.
        val fetched = store.messages(ms.map { it.id }).associate { it.id to (it.bodyFetched == true || (it.bodyFetched == false && Gmail.DRAFT !in it.labelIds.orEmpty())) }
        val atts = store.attachmentsOf(ms.map { it.id })
        return ms.map { m ->
            val b = bodies[m.id]
            val byCid = atts[m.id].orEmpty().filter { it.contentId != null }.associateBy { it.contentId!!.lowercase() }
            val html = b?.htmlFile?.let { files?.html(it) }
            // A blank text part beside the HTML says nothing: the HTML's words, or a forward would hold only the snippet.
            val text = b?.text?.takeUnless(String::isBlank) ?: html?.let { HtmlSafety.text(it).take(ContentFetcher.MAX_TEXT) } ?: b?.text
            val safe = html?.let { HtmlSafety.sanitize(it) { cid -> byCid[cid.lowercase()]?.let { contentUrl(it.id) } } }
            val small = atts[m.id].orEmpty().filter { it.inline == true && it.listed != true && it.mimeType.orEmpty().startsWith("image/", ignoreCase = true) }
            BodyJson(m.id, text, safe?.html, safe?.remoteImages == true, fetched[m.id] == true, small.map(::attachmentJson), apart = b != null && Gmail.DRAFT in m.labelIds.orEmpty() && wordsLeftOut(b))
        }
    }

    private fun contentUrl(attachmentId: String) = "/api/attachments/${URLEncoder.encode(attachmentId, StandardCharsets.UTF_8)}/content"

    /** An event's copy for the desktop's calendar app (Add to calendar, #238 and #289): an iCalendar to save, never shown. */
    private fun publishCopy(ex: HttpExchange, calendar: String) {
        val bytes = calendar.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "text/calendar; charset=UTF-8; method=PUBLISH")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.set("Content-Disposition", "attachment; filename=\"invitation.ics\"")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /**
     * A file, served so it can do no harm on this origin: its own type only where that is a well-formed one, never
     * sniffed, and in a sandbox (no scripts, an origin of its own) unless it is a PDF, which the browser's viewer
     * shows. Photos (as [FileKind] decides them: pictures the window shows), PDFs and plain text open in place;
     * anything else downloads under its name.
     */
    private fun file(ex: HttpExchange, id: String, shown: Set<String>) {
        val (a, path) = localFile(ex, id, shown) ?: return
        serve(ex, path, a.name ?: "attachment", a.mimeType, FileKind.of(a.mimeType, a.name))
    }

    /** The file at [path], received or to send: shown in place only as a picture, a PDF or plain text, and never able to run anything. */
    private fun serve(ex: HttpExchange, path: java.nio.file.Path, named: String, mimeType: String?, kind: FileKind) {
        val type = FileKind.type(mimeType).takeIf { Regex("""^[a-z0-9.+-]+/[a-z0-9.+-]+$""").matches(it) } ?: "application/octet-stream"
        val inline = kind == FileKind.PHOTO || type == "application/pdf" || type == "text/plain"
        val name = named.replace(Regex("""[\p{Cntrl}"\\]"""), "_")
        ex.responseHeaders.set("Content-Type", if (type == "text/plain") "text/plain; charset=utf-8" else type)
        ex.responseHeaders.set("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.set("Cache-Control", "private, max-age=86400")
        if (type != "application/pdf") ex.responseHeaders.set("Content-Security-Policy", "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'")
        ex.responseHeaders.set(
            "Content-Disposition",
            "${if (inline) "inline" else "attachment"}; filename=\"${name.filter { it.code in 32..126 }}\"; filename*=UTF-8''${URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20")}",
        )
        ex.sendResponseHeaders(200, Files.size(path))
        ex.responseBody.use { Files.copy(path, it) }
    }

    /** An attachment of an account shown, if there is one. */
    private fun shownAttachment(id: String, shown: Set<String>): AttachmentNode? {
        val owner = Ids.accountOf(id)
        return store.attachment(id)?.takeIf { (it.account ?: owner) in shown }
    }

    /** An attachment of an account shown and its file: from disk, or fetched now and kept. Null once it has answered [ex]. */
    private fun localFile(ex: HttpExchange, id: String, shown: Set<String>): Pair<AttachmentNode, java.nio.file.Path>? {
        val a = shownAttachment(id, shown) ?: return null.also { send(ex, 404, mapOf("error" to "no such file")) }
        val account = a.account ?: Ids.accountOf(id)
        val content = contentOf(account)
        val path = a.localPath?.let { files?.file(it) }
            ?: try {
                content?.fileNow(id)?.second
            } catch (e: Exception) {
                // Not only an IOException: an IMAP connection has its own. Nor only no answer: a sign-in refused, or no room to keep it.
                log("A file couldn't be fetched (${e.javaClass.simpleName})")
                return null.also { send(ex, 502, mapOf("error" to "${serviceOf(account)} didn't give Mail the file just now. Try again in a moment.")) }
            }
            ?: return null.also { send(ex, 404, mapOf("error" to if (content == null) "not fetched" else "gone from ${serviceOf(account)}")) }
        return a to path
    }

    /**
     * A file's thumbnail, served as [file] serves a picture: JPEG only, never sniffed, in a sandbox. 404 with none. [make]: a
     * picture's is made now, its file downloaded first if need be, behind anything someone opens ([ContentFetcher.thumbNow]);
     * a picture Mail can't make one of is given itself, as [file] gives it.
     */
    private fun thumb(ex: HttpExchange, id: String, shown: Set<String>, make: Boolean = false) {
        val a = shownAttachment(id, shown) ?: return send(ex, 404, mapOf("error" to "no such file"))
        val path = a.thumbPath?.let { files?.file(it) }
            ?: a.thumbPath?.let { runCatching { contentOf(a.account ?: Ids.accountOf(id))?.thumbAgain(a) }.getOrNull() }
            ?: if (!make || FileKind.of(a.mimeType, a.name) != FileKind.PHOTO) null else {
                val content = contentOf(a.account ?: Ids.accountOf(id))
                val tile = try {
                    // Its account isn't connected (signed out, or its password can't be read yet): the file itself, if it is here.
                    if (content != null) content.thumbNow(id) else a.localPath?.let { files?.file(it) }?.let { ContentFetcher.ForTile(it, thumbnail = false) }
                } catch (_: Exception) {
                    // Not only an IOException: an IMAP connection has its own.
                    return send(ex, 502, mapOf("error" to "the mail server did not answer"))
                }
                if (tile?.thumbnail == false) return serve(ex, tile.path, a.name ?: "attachment", a.mimeType, FileKind.PHOTO)
                tile?.path
            }
            ?: return send(ex, 404, mapOf("error" to "no thumbnail"))
        sendJpeg(ex, Files.readAllBytes(path), "private, max-age=86400")
    }

    /** A PDF's pages for Quick Look: how many are shown (the first [Thumbnailer.PAGES]) and how many it has. */
    private fun pageCount(ex: HttpExchange, id: String, shown: Set<String>) {
        val a = shownAttachment(id, shown) ?: return send(ex, 404, mapOf("error" to "no such file"))
        if (FileKind.of(a.mimeType, a.name) != FileKind.PDF) return send(ex, 404, mapOf("error" to "not a PDF"))
        val (_, path) = localFile(ex, id, shown) ?: return
        sendPageCount(ex, path)
    }

    private fun sendPageCount(ex: HttpExchange, path: java.nio.file.Path) {
        when (val n = Thumbnailer.pageCount(path)) {
            is Drawn.Made -> send(ex, 200, mapOf("count" to n.value.first, "of" to n.value.second))
            Drawn.None -> send(ex, 422, mapOf("error" to "This PDF can’t be shown here. Open it in another app."))
            Drawn.Busy -> send(ex, 503, mapOf("error" to BUSY_DRAWING))
        }
    }

    /** Quick Look's pages drawn lately, so stepping back to one doesn't draw it again. */
    private val pages = PageCache()

    /** Page n of a PDF, drawn for Quick Look (or kept from lately: [pages]). */
    private fun page(ex: HttpExchange, id: String, n: String, shown: Set<String>) {
        val a = shownAttachment(id, shown) ?: return send(ex, 404, mapOf("error" to "no such file"))
        if (FileKind.of(a.mimeType, a.name) != FileKind.PDF) return send(ex, 404, mapOf("error" to "not a PDF"))
        sendPage(ex, a.id, n) { localFile(ex, id, shown)?.second }
    }

    /** Page [n] of the PDF kept in [pages] by [key], its file asked of [at] only when it has to be drawn; [at] answers itself when there is none. */
    private fun sendPage(ex: HttpExchange, key: String, n: String, at: () -> java.nio.file.Path?) {
        val index = n.toIntOrNull()?.takeIf { it in 0 until Thumbnailer.PAGES } ?: return send(ex, 404, mapOf("error" to "no such page"))
        pages.get(key, index)?.let { return sendJpeg(ex, it, "private, max-age=3600") }
        val path = at() ?: return
        when (val page = Thumbnailer.page(path, index)) {
            is Drawn.Made -> {
                pages.put(key, index, page.value)
                sendJpeg(ex, page.value, "private, max-age=3600")
            }
            Drawn.None -> send(ex, 404, mapOf("error" to "no such page"))
            Drawn.Busy -> send(ex, 503, mapOf("error" to BUSY_DRAWING))
        }
    }

    private fun sendJpeg(ex: HttpExchange, bytes: ByteArray, cache: String) {
        ex.responseHeaders.set("Content-Type", "image/jpeg")
        ex.responseHeaders.set("X-Content-Type-Options", "nosniff")
        ex.responseHeaders.set("Cache-Control", cache)
        ex.responseHeaders.set("Content-Security-Policy", "sandbox; default-src 'none'")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /** A search page's `after` (`<now>:<offset>`), as `next` gave it; null when it isn't one. */
    private fun searchCursor(s: String): Pair<Long, Int>? {
        val now = s.substringBefore(':', "").toLongOrNull() ?: return null
        val offset = s.substringAfter(':', "").toIntOrNull()?.takeIf { it >= 0 } ?: return null
        return now to offset
    }

    /** A search's threads as hits: each with the messages that matched, however far back, as the app looks for them in it too. */
    private fun hits(found: List<MailSearch.Found>): List<HitJson> {
        val rendered = render(found.map { it.thread }, keep = found.flatMapTo(HashSet()) { it.messages }).associateBy { it.id }
        val messages = store.messages(found.map { it.messageId }).associateBy { it.id }
        val people = store.people(messages.values.mapNotNull { it.fromEmail }.toSet())
        return found.map { f ->
            val m = messages[f.messageId]
            HitJson(rendered.getValue(f.thread.id), f.score, f.messageId, f.passage, m?.fromEmail?.let { PersonJson(it, m.fromName ?: people[it]?.name) }, iso(m?.at), f.files?.toList())
        }
    }

    /**
     * Server-Sent Events: a `threads` event names threads that changed, as each write commits (a burst is gathered
     * for [coalesceMillis] into one), an `accounts` event the accounts whose sign-in changed, an `answers` event the events
     * organised here whose guests' answers changed (#244) or a later version of which may have gone (#314), a `summaries` event the summaries ([SummaryView.id]) that were written, or couldn't be (#12), a `photos` event the addresses whose photo in the address books changed (#828), and a comment every [heartbeatMillis] keeps the stream open.
     */
    private fun events(ex: HttpExchange) {
        ex.responseHeaders.set("Content-Type", "text/event-stream; charset=utf-8")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("X-Accel-Buffering", "no")
        ex.sendResponseHeaders(200, 0)
        val queue = LinkedBlockingQueue<Pair<Changes.Kind, Set<String>>>()
        store.changes.listen { kind, ids -> if (kind != Changes.Kind.PEOPLE) queue.offer(kind to ids) }.use {
            val out = ex.responseBody
            fun write(s: String) {
                out.write(s.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            }
            write("retry: 3000\n: connected\n\n")
            while (true) {
                val first = queue.poll(heartbeatMillis, TimeUnit.MILLISECONDS)
                if (first == null) {
                    write(": ping\n\n")
                    continue
                }
                if (coalesceMillis > 0) gather(coalesceMillis)
                val burst = mutableListOf(first)
                queue.drainTo(burst)
                val byKind = burst.groupBy({ it.first }, { it.second }).mapValuesTo(mutableMapOf()) { (_, v) -> v.flatten().toSortedSet() }
                // By a name of its own: a page from before it takes any `threads` event for mail.
                byKind.remove(Changes.Kind.ACCOUNTS)?.let { write("event: accounts\ndata: ${json.writeValueAsString(mapOf("ids" to it))}\n\n") }
                byKind.remove(Changes.Kind.ANSWERS)?.let { write("event: answers\ndata: ${json.writeValueAsString(mapOf("ids" to it))}\n\n") }
                byKind.remove(Changes.Kind.SUMMARIES)?.let { write("event: summaries\ndata: ${json.writeValueAsString(mapOf("ids" to it))}\n\n") }
                byKind.remove(Changes.Kind.PHOTOS)?.let { write("event: photos\ndata: ${json.writeValueAsString(mapOf("ids" to it))}\n\n") }
                for ((kind, ids) in byKind) for (chunk in ids.chunked(200)) {
                    write("event: threads\ndata: ${json.writeValueAsString(mapOf("kind" to kind.name.lowercase(), "ids" to chunk))}\n\n")
                }
            }
        }
    }

    /**
     * The first account's status at the top, and every account's under `accounts`: each worked out once, and what the
     * accounts share (people) counted once. [light] leaves the counts out (`stored`, `places` and
     * `content.stored` are null): the sync's state alone, at once however large the mailbox, for the app's sign-in check.
     */
    private fun status(account: String?, shown: Set<String>, light: Boolean): Map<String, Any?> {
        val shared = if (light || shown.isEmpty()) null else store.sharedCounts()
        val each = shown.associateWith { accountStatus(it, shared) }
        return (each[account] ?: accountStatus(account, shared)) + mapOf("accounts" to shown.map { each.getValue(it) })
    }

    private fun accountStatus(account: String?, shared: MailStore.SharedCounts?): Map<String, Any?> {
        val a = account?.let(store::account)
        val counts = if (account != null && shared != null) store.stored(account, shared) else null
        val p = engineOf(account)?.progress
        val c = contentOf(account)?.progress
        return mapOf(
            "account" to a?.email,
            /** Whether its provider takes its sign-in ([AccountRun.state]); null when it has none, or does no work here. */
            "state" to account?.let { accounts?.run(it)?.state },
            "phase" to a?.phase,
            "running" to (p?.running ?: false),
            "activity" to p?.phase,
            "historyId" to a?.historyId,
            "startHistoryId" to a?.startHistoryId,
            "mailbox" to mapOf("messagesTotal" to a?.messagesTotal, "threadsTotal" to a?.threadsTotal),
            "stored" to counts?.counts,
            "places" to counts?.places,
            "listed" to a?.listed,
            "fetchedThisRun" to p?.fetchedThisRun?.get(),
            "firstSyncStartedAt" to iso(a?.firstSyncStartedAt),
            "firstSyncFinishedAt" to iso(a?.firstSyncFinishedAt),
            "lastSyncAt" to iso(a?.lastSyncAt),
            "lastError" to p?.lastError,
            /** Messages stored before Mail kept threading headers, still to have them read; null until a run counts. */
            "threadingToRead" to p?.threadingLeft,
            "content" to mapOf(
                "stored" to counts?.content,
                "activity" to c?.phase,
                "bodiesThisRun" to c?.bodiesThisRun?.get(),
                "filesThisRun" to c?.filesThisRun?.get(),
                "onDemand" to c?.onDemand?.get(),
                "startedAt" to iso(c?.startedAt),
                "lastError" to c?.lastError,
            ),
        )
    }

    /** Always with milliseconds, so the window can order times as strings: Instant's own words leave out `.000`, and "00Z" sorts after "00.500Z". */
    private fun iso(ms: Long?): String? = ms?.let { ISO.format(Instant.ofEpochMilli(it)) }

    private fun params(uri: URI): Map<String, String> = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate {
        val k = it.substringBefore('=')
        val v = it.substringAfter('=', "")
        URLDecoder.decode(k, StandardCharsets.UTF_8) to URLDecoder.decode(v, StandardCharsets.UTF_8)
    }

    private companion object {
        /** The most threads a search's count says (?count=1): a badge has no room for more. */
        private const val MOST_COUNTED = 999
        /** The most of a list of smart mailboxes read: more than the longest there may be. */
        private const val MOST_LIST_BYTES = 512 * 1024
        /** A word of the API's own in a path, for the log ([asked]): an id has more than letters. */
        private val WORD = Regex("[a-z]{1,20}")
        /** A PDF to send as a picture: `<id>/thumb`, `<id>/pages` or `<id>/pages/<n>`. */
        private val OUTGOING_DRAWN = Regex("([^/]+)/(thumb|pages)(?:(?<=pages)/([^/]+))?")
        /** The place of a file's thumbnail in [PageCache], beside its pages from 0. */
        private const val THUMB = -1
        private const val BUSY_DRAWING = "Mail is busy drawing other files. Try again in a moment."

        /** What Send again does about a message looked for and not found ([SendUncertainException.looked]). */
        private const val SENT_ANYWAY = " Send again in the Outbox sends it now, a second time if it did."

        /** A message's text and HTML together; its files are kept before ([outgoing]), and only named. */
        const val MAX_SEND_BYTES = 10 * 1024 * 1024
        /** The most files on one message. */
        const val MAX_FILES = 100

        /** The most other addresses the person can give an account (#275). */
        const val MAX_ALIASES = 50
        /** The most read and dropped of a body turned down ([refuse]). */
        const val DRAIN_BYTES = 1024L * 1024 * 1024
        /** A send id, and a draft's id: Compose makes both (UUIDs). */
        private val SEND_ID = Regex("[A-Za-z0-9-]{16,64}")
        private val DRAFT_ID = SEND_ID
        /**
         * The furthest down a place's first page reaches for a thread asked for (`through`). Of a store of 50,000
         * messages, Mail draws one through row 500 about 0.1 s later than a plain page, through row 1,000 about 0.27 s.
         */
        const val THROUGH_MOST = 500
        /** Rows after that message, for the next one to be there. */
        const val THROUGH_AFTER = 50
        private val ISO = DateTimeFormatterBuilder().appendInstant(3).toFormatter()
        private val DRAFT_KINDS = setOf("new", "reply", "replyAll", "forward")
    }

    /** Refuses a body not read to its end (too large, or no room for it): the rest of it is read and dropped first, as the app, cut off while it sends, would never read why. */
    private fun refuse(ex: HttpExchange, status: Int, why: String?) {
        runCatching {
            val buffer = ByteArray(64 * 1024)
            var left = DRAIN_BYTES
            while (left > 0) left -= ex.requestBody.read(buffer).also { if (it < 0) return@runCatching }
        }
        send(ex, status, mapOf("error" to why))
    }

    private fun send(ex: HttpExchange, status: Int, body: Any?) {
        val bytes = json.writeValueAsBytes(body)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}

/**
 * A message's sender pictures ([ApiServer]'s picturesFor): the photo in the address books, then a logo or one from the
 * web, by hash; an [icon] [picture] is their domain's, not of them nor verified.
 */
private data class MessagePictures(val photo: String?, val picture: String?, val icon: Boolean = false)
