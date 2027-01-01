package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Misread
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.RangeIndex
import org.drivine.annotation.Unique

/*
 * The mail graph, as docs/ARCHITECTURE.md draws it:
 *
 *   (:Account)-[:OWNS]->(:Thread)<-[:IN_THREAD]-(:Message)-[:HAS_ATTACHMENT]->(:Attachment)
 *   (:Person)-[:SENT]->(:Message)-[:TO|CC]->(:Person)
 *   (:Message)-[:LABELLED]->(:Label)
 *   (:Message)-[:HAS_BODY]->(:Body)
 *   (:Message)-[:IS]->(:MessageId)-[:REPLIES_TO|REFERS_TO]->(:MessageId)   // threads from headers
 *   (:Picture), (:WebPicture)                                             // senders' logos, and their pictures from the web ([PictureNode], [WebPictureNode])
 *   (:Split)-[:SPLITS]->(:Message)                                         // Move to a new conversation ([SplitNode])
 *   (:Draft)                                                               // a message being written ([DraftNode])
 *   (:OutgoingFile)                                                        // a file to send ([OutgoingFileNode])
 *   (:InviteAnswer)                                                        // an answer sent to an invitation ([InviteAnswerNode])
 *   (:OrganisedEvent)                                                      // an invitation sent from Mail ([OrganisedEventNode])
 *   (:EventTry)                                                            // a version of one, handed over to be sent ([EventTryNode])
 *   (:Listing), (:ListingSpan)                                             // the threads each place lists, by time ([ListingNode])
 *   (:ThreadPeople), (:Correspondent)                                      // who the mail is from and to ([CorrespondentNode])
 *   (:ThreadReads), (:UnbodiedSpan), (:DmarcDomain), (:AccountReads)        // what the sync's own reads find by an equality ([Reads])
 *   (:Summary)                                                             // a long conversation's, by a local model ([SummaryNode])
 *
 * Every id is the provider's own, namespaced by account (`gmail:<account>:<id>`), so a resync matches what is there
 * rather than adding to it. A few values are kept on the nodes as well as in the edges (a message's sender and
 * recipients' addresses, its thread's id, its label ids, and a thread's summary), so the message list is one read of
 * the Thread nodes, and a thread's summary is worked out from its messages without walking edges.
 */

object Rel {
    const val SPLITS = "SPLITS"
    const val OWNS = "OWNS"
    const val IN_THREAD = "IN_THREAD"
    const val SENT = "SENT"
    const val TO = "TO"
    const val CC = "CC"
    const val LABELLED = "LABELLED"
    const val HAS_ATTACHMENT = "HAS_ATTACHMENT"
    const val HAS_BODY = "HAS_BODY"
}

/** One mailbox at one provider, and where its sync has got to. */
@NodeFragment(labels = ["Account"])
data class AccountNode(
    @NodeId @Unique val id: String,
    val provider: String,
    val email: String,
    /** The sync's progress, as [org.liberationdata.mail.sync.SyncState] is stored: see there. */
    val phase: String? = null,
    val listPageToken: String? = null,
    val listed: Long? = null,
    /** The mailbox's historyId when the first sync began: incremental sync starts from it. */
    val startHistoryId: String? = null,
    /** The last historyId every change up to has been applied: where the next incremental sync starts. */
    val historyId: String? = null,
    /** Gmail: the listing going on is one over mail already here, whose labels are to be read again once it is done. */
    val relabel: Boolean? = null,
    /** Gmail: messages it announced and couldn't give, to be asked for again ([org.liberationdata.mail.sync.NotYet]). */
    val notYet: List<String>? = null,
    val messagesTotal: Long? = null,
    val threadsTotal: Long? = null,
    val firstSyncStartedAt: Long? = null,
    val firstSyncFinishedAt: Long? = null,
    val lastSyncAt: Long? = null,
    /**
     * Its stored messages' conversations have been joined once ([MailStore.joinStoredConversations]): for mail whose
     * threading headers were kept before conversations were.
     */
    val conversationsJoined: Boolean? = null,
    /**
     * Its stored messages have been keyed by subject and joined by it once ([MailStore.joinStoredSubjects]): for mail
     * stored before replies without threading headers were joined by their subjects.
     */
    val subjectsJoined: Boolean? = null,
    /**
     * IMAP: its stored messages' conversations have been joined again once ([MailStore.joinStoredConversations]), for
     * mail stored before replies to one message Mail doesn't hold were joined with each other (#286).
     */
    val siblingsJoined: Boolean? = null,
)

/**
 * A message. Listing makes it as a stub (`fetched` null, `listOrder` its place in the list, newest first); fetching its
 * metadata fills in the rest and sets `fetched`. A stub saved again leaves what was fetched alone, since a null field
 * is not written.
 */
@NodeFragment(labels = ["Message"])
// By sender within an account: a sender's mail found by index (the first-time sender check, GET /api/sender; a search
// narrowed to senders), not by reading every message of the account (#298). Both are asked as one equality
// (`{account: …, fromEmail: …}`): up to drivine4j 12.1, all that its SQL on SQLite looked up by an index.
@RangeIndex(properties = ["account", "fromEmail"])
// What the content fetch and the threading headers' reading take next, found by an equality ([Reads], #362).
@RangeIndex(properties = ["account", "unbodiedSpan"])
@RangeIndex(properties = ["account", "threadingUnread"])
// By when, for a search with a date and no words (#361).
@RangeIndex(properties = ["account", "timeSpan"])
data class MessageNode(
    @NodeId @Unique val id: String,
    /** Indexed for an account's counts (GET /api/sync/status), found by `{account: $a}`. */
    @RangeIndex val account: String,
    /** Indexed for [MailStore.held] by provider ids, asked for every page of a Microsoft account's listings. */
    @RangeIndex val providerId: String,
    @RangeIndex val threadId: String,
    val fetched: Boolean? = null,
    @RangeIndex val listOrder: Long? = null,
    /** The listing that last saw it (the startHistoryId of that sync): after a resync, one not seen is gone. */
    val listedIn: String? = null,
    /** Gmail's internalDate: when it arrived, in epoch millis. What lists sort by. */
    val at: Long? = null,
    /** The Date header as written, and as an instant where it parses. */
    val dateHeader: String? = null,
    val sentAt: Long? = null,
    val subject: String? = null,
    val snippet: String? = null,
    val sizeEstimate: Long? = null,
    val labelIds: List<String>? = null,
    val fromEmail: String? = null,
    val fromName: String? = null,
    val toEmails: List<String>? = null,
    val ccEmails: List<String>? = null,
    /**
     * What this message calls each of [toEmails], in their order: empty for one it gives by address alone. Null on mail
     * stored before Mail kept them ([org.liberationdata.mail.sync.NamesAgain] reads them again).
     */
    val toNames: List<String>? = null,
    /** [toNames], for [ccEmails]. */
    val ccNames: List<String>? = null,
    /** Its Reply-To addresses, where a reply goes in place of the sender: null with none (or mail stored before Mail read it). */
    val replyToEmails: List<String>? = null,
    /** The top MIME type. */
    val mimeType: String? = null,
    /**
     * Whether it has a file to list ([Attachments.listed]). Until its body is fetched this is a guess from the top
     * MIME type (`multipart/mixed`); after, it is what the MIME tree holds.
     */
    val hasAttachments: Boolean? = null,
    /** Its body and attachments' names are stored (a Body node, Attachment nodes); false when Gmail refuses them. */
    val bodyFetched: Boolean? = null,
    /** Its Message-ID header (without the brackets): the same message held by two accounts has the same one. */
    @RangeIndex val messageId: String? = null,
    /** The message it answers (In-Reply-To, or else the last of References), and all of References, in order. */
    val inReplyTo: String? = null,
    val references: List<String>? = null,
    /**
     * The one message its In-Reply-To names, by Message-ID, and only that header's: empty with none, or several; null
     * on mail stored before Mail kept it (drafts' headers are read again for it, once).
     * What a draft made elsewhere is a reply to ([MailStore.answeredBy]).
     */
    val answersId: String? = null,
    /** Its threading headers have been read (true even when it has none): those stored before were read again once. */
    val idsRead: Boolean? = null,
    /**
     * Its subject as a reply without threading headers is matched by ([Subjects.key]): null for none, or one too
     * common to join messages by.
     */
    @RangeIndex val subjectKey: String? = null,
    /**
     * The From domain DMARC passed for, as the receiving provider's own Authentication-Results said
     * ([org.liberationdata.mail.pictures.AuthResults]): the only mail a sender picture (a BIMI logo) is shown on. Null:
     * no pass, or not known (mail stored before Mail read the header, IMAP mail). What is shown goes by [provenDomain].
     */
    @RangeIndex val dmarcDomain: String? = null,
    /**
     * How From was read for [dmarcDomain], when there is one: [SENDER_STRICTLY], or null, as before #546: it counts for
     * nothing then, until From is read again ([org.liberationdata.mail.sync.SendersAgain]).
     */
    val senderRead: String? = null,
    /**
     * Fetched, its body not ([MailStore.unbodied]): the span of its time ([Listings.spanOf]; [Reads.TIMELESS] with none),
     * else null. Kept by the store ([Reads.unbodiedSpan]), never set from outside it.
     */
    val unbodiedSpan: Long? = null,
    /** Fetched, its threading headers not read ([MailStore.threadingUnread]): true, else null. Kept by the store ([Reads.threadingUnread]). */
    val threadingUnread: Boolean? = null,
    /** The span [at] is in ([TimeSpans]), worked out from it here; null on mail stored before they were kept, until [MailStore.keepTimeSpans] has run. */
    val timeSpan: Long? = at?.let(TimeSpans::of),
) {
    /** [dmarcDomain], if From was read strictly for it: what a picture is shown by. */
    fun provenDomain(): String? = dmarcDomain.takeIf { senderRead == SENDER_STRICTLY }

    /** Who it is from, as its body is searched by it ([BodyNode.sender]). */
    fun sender(): String? = listOfNotNull(fromName, fromEmail).joinToString(" ").ifBlank { null }

    /** Whether an address, a name or the subject looks misread ([Misread]), or it has no sender, IMAP mail's only: read again when opened ([org.liberationdata.mail.imap.ImapAddressesAgain]). */
    fun misread(): Boolean = Ids.providerOf(account) == "imap" &&
        ((listOf(fromEmail) + toEmails.orEmpty() + ccEmails.orEmpty() + replyToEmails.orEmpty()).any(Misread::looksSo) ||
            (listOf(fromName, subject) + toNames.orEmpty() + ccNames.orEmpty()).any(Misread::textLooksSo) ||
            // An "à" in an address made a space of its second byte, and the address was taken for none.
            (fromEmail == null && "DRAFT" !in labelIds.orEmpty()))

    /** Whether [dmarcDomain] waits for From to be read again. */
    fun senderToRead(): Boolean = dmarcDomain != null && senderRead != SENDER_STRICTLY

    companion object {
        const val SENDER_STRICTLY = "strictly"
    }
}

/**
 * A message as the world knows it, by its Message-ID: every copy (a Message in each account that holds it) IS it, and
 * a reply's REPLIES_TO points at the one it answers, held or not (then it is a placeholder, with no copy). Threads come
 * from these links, the same for every provider (README, "Threads from headers").
 */
@NodeFragment(labels = ["MessageId"])
data class MessageIdNode(
    @NodeId @Unique val id: String,
)

/** A conversation, with the summary the message list shows, worked out from its messages by [ThreadSummary]. */
@NodeFragment(labels = ["Thread"])
@RangeIndex(properties = ["account", "mailbox", "lastAt"])
// The threads of an account in a conversation with others, found by an equality ([MailStore.threadingComparison], #362).
@RangeIndex(properties = ["account", "inConversation"])
// The unread and the flagged, for a search for them (#361).
@RangeIndex(properties = ["account", "unread"])
@RangeIndex(properties = ["account", "flagged"])
data class ThreadNode(
    @NodeId @Unique val id: String,
    val account: String,
    /** The provider's thread: a part split off one ([Splits]) has the same, so its changes reach its messages one by one. */
    @RangeIndex val providerId: String,
    val subject: String? = null,
    /** inbox, sent, drafts, archive or trash; spam for a thread only in Spam, which Junk lists. */
    val mailbox: String? = null,
    /** Listed in Sent and Drafts as well when any live message is: a sent thread with a reply is in both. */
    val inSent: Boolean? = null,
    val inDrafts: Boolean? = null,
    /** newsletter or notification: Gmail's categories, for an inbox thread the UI keeps in Quiet. */
    val quiet: String? = null,
    /** The rule that keeps an inbox thread out of Quiet, by its id ([QuietRule], #428). */
    val keptBy: String? = null,
    val unread: Boolean? = null,
    val flagged: Boolean? = null,
    val hasAttachments: Boolean? = null,
    val messageCount: Long? = null,
    val lastAt: Long? = null,
    val latestMessageId: String? = null,
    val latestFromEmail: String? = null,
    val latestFromName: String? = null,
    val latestToEmails: List<String>? = null,
    val latestSnippet: String? = null,
    /**
     * The conversation it is part of: the smallest thread id among the threads whose messages share a Message-ID
     * (the same message in two accounts) or answer or refer to one another (README, "Threads from headers"). Null
     * means a conversation of its own, by its own id ([conversationOf]).
     */
    @RangeIndex val conversation: String? = null,
    /**
     * The split ([SplitNode], by its id) whose part of a provider thread this is ([Splits.part]); null for the
     * provider's thread itself, and for its junk ([Splits.junk]).
     */
    @RangeIndex val split: String? = null,
    /** True when [conversation] is set, else null: so an account's threads in conversations are found by an equality. */
    val inConversation: Boolean? = null,
)

/**
 * A thread as one place lists it (#359): one for each place a summarised thread is in ([Listings.of]), kept with the
 * summary as it is saved ([MailStore.refreshThreads]). A list page reads them by account, place and [span], an
 * equality the index answers, a span at a time ([ListingSpanNode] says which hold any), instead of every thread of the
 * place: on SQLite, Drivine's SQL looked rows up by an index for an equality only (up to drivine4j 12.1), never for a range or an order.
 */
@NodeFragment(labels = ["Listing"])
@RangeIndex(properties = ["account", "place", "span"])
data class ListingNode(
    /** `<thread id>|<place id>` ([Listings.idOf]). */
    @NodeId @Unique val id: String,
    val account: String,
    /** The [Place]'s id. */
    val place: String,
    /** The thread's [ThreadNode.lastAt] by [Listings.SPAN_MS] ([Listings.spanOf]). */
    val span: Long,
    val lastAt: Long,
    @RangeIndex val thread: String,
)

/** How many threads one place of one account lists from one [ListingNode.span]: only spans that list any have one. */
@NodeFragment(labels = ["ListingSpan"])
@RangeIndex(properties = ["account", "place"])
data class ListingSpanNode(
    /** `<account>|<place id>|<span>` ([Listings.SpanKey.id]). */
    @NodeId @Unique val id: String,
    val account: String,
    val place: String,
    val span: Long,
    val n: Long,
)

/** That every thread has its listings, by the rules of [id] ([Listings.KEPT]): a store from before them has none till [MailStore.keepListings] has run. */
@NodeFragment(labels = ["ListingsKept"])
data class ListingsKeptNode(
    @NodeId @Unique val id: String,
)

/**
 * Who one thread's mail is from and to, as the people Compose suggests count them ([People]): kept with the thread's
 * summary ([MailStore.refreshThreads]), so that each [CorrespondentNode] is changed by the difference when the thread is
 * (#360). `heard` and `written` are [People.Entry]s, as JSON. A thread whose mail counts no one has none.
 */
@NodeFragment(labels = ["ThreadPeople"])
data class ThreadPeopleNode(
    /** The thread's id. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val heard: String,
    val written: String,
)

/**
 * One address of one account's mail, as Compose's suggestions count it ([org.liberationdata.mail.contacts.MailContacts]):
 * the mail heard from it by each name it gave, and the mail sent to it, summed over the threads' [ThreadPeopleNode]s.
 * Read by the index on account, so the first suggestion reads these and not every message (#360).
 */
@NodeFragment(labels = ["Correspondent"])
data class CorrespondentNode(
    /** `<account>|<address>` ([People.idOf]). */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val email: String,
    /** By name: how many messages came from the address with it, and the newest's time ([People.Named], as JSON). */
    val heard: String,
    /** How many times sent mail went to it (To and Cc), and the newest's time. */
    val written: Long,
    val writtenLast: Long? = null,
)

/** That every message and file has its span, by the rules of [id] ([TimeSpans.KEPT]): in a store from before them not all have till [MailStore.keepTimeSpans] has run. */
@NodeFragment(labels = ["TimeSpansKept"])
data class TimeSpansKeptNode(
    @NodeId @Unique val id: String,
)

/** That every thread has its [ThreadPeopleNode], by the rules of [id] ([People.KEPT]): a store from before them has none till [MailStore.keepPeople] has run. */
@NodeFragment(labels = ["PeopleKept"])
data class PeopleKeptNode(
    @NodeId @Unique val id: String,
)

/**
 * What one thread's mail adds to the sync's reads that count or list an account's mail ([Reads], #362): kept with the
 * thread's summary ([MailStore.refreshThreads]), so each [AccountReadsNode] and [DmarcDomainNode] is changed by the
 * difference when the thread is. A thread whose mail adds nothing has none.
 */
@NodeFragment(labels = ["ThreadReads"])
data class ThreadReadsNode(
    /** The thread's id. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    /** Some message of it has its threading headers read: [MailStore.threadingComparison] counts it. */
    val headersRead: Boolean? = null,
    /** Of those, some no header links to the rest ([Reads.linked]). */
    val unlinked: Boolean? = null,
    /** The domains its mail passed DMARC for ([MessageNode.dmarcDomain]), each once, in order; null for none. */
    val dmarcDomains: List<String>? = null,
)

/** The sums of an account's [ThreadReadsNode]s, for [MailStore.threadingComparison]: how many threads have headers read, and how many are unlinked. */
@NodeFragment(labels = ["AccountReads"])
data class AccountReadsNode(
    /** The account's id. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val threads: Long,
    val unlinked: Long,
)

/** How many threads of one account have mail that passed DMARC for one domain ([MailStore.dmarcDomains]): only a domain with some has one. */
@NodeFragment(labels = ["DmarcDomain"])
data class DmarcDomainNode(
    /** `<account>|<domain>`. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val domain: String,
    val n: Long,
)

/**
 * A span of time ([Listings.spanOf]) some message of an account was waiting for its body in ([MessageNode.unbodiedSpan]):
 * [MailStore.unbodied] reads those spans, newest first. It may hold none by now (made as a message is, not counted):
 * each start's check ([MailStore.keepReads]) drops those.
 */
@NodeFragment(labels = ["UnbodiedSpan"])
data class UnbodiedSpanNode(
    /** `<account>|<span>`. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val span: Long,
)

/**
 * The summary a local model wrote of a long conversation (#12, [org.liberationdata.mail.summaries.Summaries]): plain text, to
 * show and never to act on. It goes with any account it has words of ([MailStore.removeAccount]); one that covers a message no
 * longer in the conversation isn't shown, and is written again when the conversation is opened.
 */
@NodeFragment(labels = ["Summary"])
data class SummaryNode(
    /** [conversation]; for one account's part of a conversation that others have more of, `<account>|<conversation>`. */
    @NodeId @Unique val id: String,
    /** The conversation's id ([conversationOf]) as it was written. */
    val conversation: String,
    /** The account and thread it was asked for in. */
    val account: String,
    val threadId: String,
    /** Every account with a message it covers. */
    val accounts: List<String>,
    /** The messages it covers: each one's Message-ID (a move between IMAP folders keeps that), or its id with none. */
    val covers: List<String>,
    /** When the latest of them is from. */
    val coversTo: Long,
    val text: String,
    /** Its sentences, each with the words of the mail it rests on, as JSON ([org.liberationdata.mail.summaries.Sentence], #736). Null: from before they were. */
    val sentences: String? = null,
    /** What the next summary is made from, with the messages that came since ([org.liberationdata.mail.summaries.Summariser.Written.notes]); null: the whole conversation. */
    val notes: String? = null,
    /** The model that wrote it: its id, and Fornax4j's name for it. */
    val model: String,
    val modelTitle: String? = null,
    val writtenAt: Long,
    /** How often it was added to since the whole conversation was read. */
    val updates: Long = 0,
    /** What it was written with: the model Mail asked for, and the version of what it was told. Null: from before this was kept. */
    val writtenWith: String? = null,
)

/** That every message and thread has its reads kept, by the rules of [id] ([Reads.KEPT]): a store from before them has none till [MailStore.keepReads] has run. */
@NodeFragment(labels = ["ReadsKept"])
data class ReadsKeptNode(
    @NodeId @Unique val id: String,
)

/**
 * That what Mail 0.1.8 and earlier left of the accounts they signed out of is gone ([MailStore.eraseLeftovers]): a store
 * from before has none till then; a new one has it from the first.
 */
@NodeFragment(labels = ["LeftoversErased"])
data class LeftoversErasedNode(
    @NodeId @Unique val id: String,
)

/** The conversation [this] thread is part of: see [ThreadNode.conversation]. */
val ThreadNode.conversationOf: String get() = conversation ?: id

/**
 * A message moved to a new conversation by the person (Move to a new conversation): the user's decision, kept so that
 * every later threading run honours it ([MailStore.splitOff], [Splits]). The message and the messages that answer it
 * by their headers are put in a part of their provider threads of their own, which joins nothing outside it. Per
 * account; the provider's own thread (Gmail's threadId) is never changed on the server. Undo deletes it
 * ([MailStore.rejoin]).
 */
@NodeFragment(labels = ["Split"])
data class SplitNode(
    /** The message's node id, which stays the same through a resync (and an IMAP move made in Mail); a new one after another app's move ([MailStore.settleSplits]). */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    /** The message's Message-ID header: its copies are split with it, and it is found by it under a new [id] ([MailStore.settleSplits]). */
    val messageId: String? = null,
    /** When it was made, epoch millis. */
    val at: Long,
    /** IMAP: a whole round of the sync found neither the message nor a copy of it ([MailStore.settleSplits]). */
    val missing: Boolean? = null,
)

/** Someone mail is from or to, by email address (lowercased). */
@NodeFragment(labels = ["Person"])
data class PersonNode(
    @NodeId @Unique val id: String,
    val email: String,
    /** The display name last seen with the address. */
    val name: String? = null,
)

/** A provider label: Gmail's system labels (INBOX, TRASH, CATEGORY_…) and the user's own. */
@NodeFragment(labels = ["Label"])
data class LabelNode(
    @NodeId @Unique val id: String,
    /** Indexed for an account's counts (GET /api/sync/status), found by `{account: $a}`: not every label of every account (#360). */
    @RangeIndex val account: String,
    val providerId: String,
    val name: String? = null,
    /** system or user, as Gmail says. */
    val type: String? = null,
)

/**
 * A file on a message: name and size for every one, from the MIME tree. The file itself is kept for messages of the
 * last 14 days (fetched ahead) and fetched when opened for older ones; `localPath` is where, relative to the data
 * directory ([ContentFiles]).
 */
@NodeFragment(labels = ["Attachment"])
// By when, for a search for a kind of file with no words (#361).
@RangeIndex(properties = ["account", "timeSpan"])
data class AttachmentNode(
    /** The message's and the part's, and on a Microsoft account more; another file is never given it ([MailStore.saveContent], #600). */
    @NodeId @Unique val id: String,
    @RangeIndex val messageId: String,
    /** Indexed for an account's counts (GET /api/sync/status), found by `{account: $a}`. */
    @RangeIndex val account: String? = null,
    val threadId: String? = null,
    /**
     * The message's time, epoch millis: what the 14-day preload and the Media grid go by. Not indexed by itself: SQLite would take
     * that index for a file's time before the one on account and span, and read every file ([RetiredIndexes]).
     */
    val at: Long? = null,
    /** The MIME part, and Gmail's attachmentId to fetch it by. */
    val partId: String? = null,
    val providerAttachmentId: String? = null,
    val name: String? = null,
    val mimeType: String? = null,
    val size: Long? = null,
    val contentId: String? = null,
    /** Shown in the HTML body by its Content-ID, rather than attached. */
    val inline: Boolean? = null,
    /** Listed as a file: the paperclip, the reader's files and Media ([Attachments.listed]). */
    val listed: Boolean? = null,
    /** Where the file is kept on disk once fetched; null until then. */
    val localPath: String? = null,
    val fetchedAt: Long? = null,
    /** Gmail would not give the file: not asked for again in the background. */
    val failed: Boolean? = null,
    /** Its thumbnail on disk ([Thumbs]): a small JPEG of a picture or a PDF's first page, beside the file; null: none yet. */
    val thumbPath: String? = null,
    /** A thumbnail was tried and none can be made (not a picture or PDF, or one that won't decode): not tried again. */
    val noThumb: Boolean? = null,
    /**
     * A calendar part whose message has been read for a guest's reply to an event organised here (#244): not read for
     * that again. Null until then, and on every part an older Mail kept, so those are read once too.
     */
    val replyRead: Boolean? = null,
    /** The span [at] is in, as [MessageNode.timeSpan]. */
    val timeSpan: Long? = at?.let(TimeSpans::of),
)

/**
 * A message's body as text, for search and for a reader with no HTML: the text/plain part, or the words of the HTML.
 * The HTML itself is on disk ([ContentFiles], `htmlFile`), cleaned when it is shown. Subject and sender are here too,
 * so the search index ([org.liberationdata.mail.search.SearchIndex]) is built again from these alone.
 */
@NodeFragment(labels = ["Body"])
data class BodyNode(
    @NodeId @Unique val id: String,
    @RangeIndex val threadId: String,
    val account: String,
    val at: Long? = null,
    val subject: String? = null,
    /** The sender's name and address. */
    val sender: String? = null,
    val text: String? = null,
    /** The text is from a text/plain part (else it is the HTML's words). */
    val plain: Boolean? = null,
    val htmlFile: String? = null,
    val fetchedAt: Long? = null,
    /** It has words its HTML doesn't show ([org.liberationdata.mail.gmail.MessageContent.textApart]), so nor does Compose. Null: read before this was noted. */
    val textApart: Boolean? = null,
)

/**
 * A folder Mail syncs ([FolderRole]), and where its sync has got to. An IMAP folder's UIDVALIDITY (a change means its
 * UIDs mean other messages now, so its messages are dropped and read again) and the highest UID stored; a Microsoft
 * account's folder's Graph id and its delta link. Still labelled ImapFolder, as stores kept before Graph name it so.
 */
@NodeFragment(labels = ["ImapFolder"])
data class FolderNode(
    /** `<account>:f:<role>`. */
    @NodeId @Unique val id: String,
    val account: String,
    /** inbox, sent, drafts, archive, trash or junk. */
    val role: String,
    /** The folder's name on the IMAP server; Graph's id of the folder. */
    val name: String,
    /** IMAP's UIDVALIDITY; 0 for Graph. */
    val uidValidity: Long,
    val lastUid: Long? = null,
    /** How many messages the folder held at the last sync. */
    val messages: Long? = null,
    /** Every message the folder held was stored once: the first sync of it is done. */
    val complete: Boolean? = null,
    val lastSyncAt: Long? = null,
    /** Graph: where its delta query goes on from, the `@odata.nextLink` of a listing under way or the `@odata.deltaLink` after it. */
    val delta: String? = null,
    /**
     * Graph: the listing under way is one over mail already here (its delta link expired): what it doesn't bring is
     * asked for by itself at its end before anything is deleted.
     */
    val relisting: Boolean? = null,
)

/**
 * A sender picture looked up for one account: a domain's BIMI logo, made safe ([org.liberationdata.mail.pictures.SvgSafety])
 * and kept in `pictures/` beside the store ([ContentFiles]), or that it has none. Looked up again once [expiresAt] has
 * passed. Removed with the account, and all of them when picture lookups are turned off.
 */
@NodeFragment(labels = ["Picture"])
data class PictureNode(
    /** `<account>|<domain>`. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val domain: String,
    /** The logo's SHA-256 (hex): what the app asks for it by. Null: the domain has none. */
    @RangeIndex val hash: String? = null,
    /** Where it is on disk, relative to the data directory; null with no logo. */
    val file: String? = null,
    val checkedAt: Long,
    val expiresAt: Long,
    /** It couldn't be found whether it has one (its DNS or a server didn't answer): asked again soon. Null: it was. */
    val failed: Boolean? = null,
)

/**
 * What a source on the web ([source]: [org.liberationdata.mail.pictures.PictureSource]) gave for a sender of one
 * account's mail: their picture, drawn again small as a JPEG and kept in `pictures/` ([ContentFiles]), or that it has
 * none. Asked again once [expiresAt] has passed. Removed with the account, and all of them when the web isn't to be asked.
 */
@NodeFragment(labels = ["WebPicture"])
data class WebPictureNode(
    /** [idOf]. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val source: String,
    /** What the source knows the sender by. */
    @RangeIndex val key: String,
    /** The picture's SHA-256 (hex): what the app asks for it by. Null: the source has none. */
    @RangeIndex val hash: String? = null,
    /** Where it is on disk, relative to the data directory; null with none. */
    val file: String? = null,
    val checkedAt: Long,
    val expiresAt: Long,
) {
    companion object {
        fun idOf(account: String, source: String, key: String) = "$account|$source|$key"
    }
}

/**
 * A message being written in Compose (#42), saved as it is typed so it outlives a restart, and copied to its account's
 * Drafts by the account's draft uploader (#43, [DraftCopyNode]): this node is the source of truth, the copy follows it. Private: what it says is never logged (its id and counts only).
 * Removed when its message has been sent (by POST /api/send) and when it is discarded, each leaving a
 * [DraftTombstoneNode] ([MailStore.removeDraft]), and with its account.
 */
@NodeFragment(labels = ["Draft"])
data class DraftNode(
    /** Made by Compose (a UUID). */
    @NodeId @Unique val id: String,
    /**
     * Its revision: Compose counts up with each version it saves, and a save is kept only over an older one, so the
     * newest wins whatever order saves arrive in. 0 on a draft kept before drafts had revisions.
     */
    val rev: Long = 0,
    /** The account it goes from (`gmail:<address>`), or null when none was chosen yet. */
    @RangeIndex val account: String? = null,
    /** new, reply, replyAll or forward. */
    val kind: String,
    /** Compose's route when it was opened, so it opens again as the same reply or forward. */
    val route: String,
    /** The conversation it answers or forwards; the message it answers (`<account>:m:<id>`). */
    val threadId: String? = null,
    val inReplyTo: String? = null,
    /** The fields as typed. */
    val to: String = "",
    val cc: String = "",
    val bcc: String = "",
    val subject: String = "",
    /** The body as the editor keeps it (its HTML). */
    val html: String = "",
    /** Files added, in order, by the ids they are kept under ([OutgoingFileNode]). */
    val attachments: List<String> = emptyList(),
    /** The send id Compose made for it, kept so a send after a restart is still sent once (OnceOutbox). */
    val sendId: String? = null,
    /** Open in a Compose window (or waiting in the Outbox) when last saved: opened again at start. */
    val open: Boolean = true,
    /** When it was last changed, epoch millis. */
    val modifiedAt: Long,
    /**
     * A draft made elsewhere that this one was opened from, by its message's store id: adopted by the uploader, which
     * looks at it once, while the account has no [DraftCopyNode] of this draft.
     */
    val adopt: String? = null,
    /**
     * What became of [adopt] once the uploader looked at it (#347): [TAKEN], this draft's copy since; [CHANGED] or [GONE]
     * on another device after that, which Compose says before this one is sent; or [LEFT], not taken, a draft of its own
     * there. [APART] from the first save: Compose can't hold all it says, so the uploader never takes it. Null until
     * then, and on a draft kept before this was noted. The service's own, never the page's.
     */
    val adopted: String? = null,
    /** [CHANGED]: the provider id its newer version had then, if known. */
    val changedTo: String? = null,
    /**
     * The draft made elsewhere, by its message's store id, whose Bcc Compose hasn't read into this one yet (#254): the
     * sync stores none, so Compose reads it as this draft opens again, and the uploader doesn't adopt until it has. ""
     * once read, or none to read; null on a draft kept before #254, whose [adopt] is read in its place (#257).
     */
    val bccFrom: String? = null,
    /**
     * What it says of the message it answers, noted as that one leaves the store under [inReplyTo] (deleted, or filed
     * on another device, which gives it a new id on IMAP): see [Answered]. The service's own, never the page's.
     * [answersMessageId] is null until then.
     */
    val answersMessageId: String? = null,
    val answersReferences: List<String>? = null,
    val answersThread: String? = null,
    /**
     * When Send was first pressed on it, epoch millis: no try of it is older, and any since has its [SendNode]. The service's own, never the page's; null when
     * that isn't known, as [sendId] was there when the service first had it, or its [SendNode] went with an account signed out of.
     */
    val pressedAt: Long? = null,
    /** The address it goes from when that isn't [account]'s own (#275): see [org.liberationdata.mail.gmail.SendRequest.fromAddress]. */
    val fromAddress: String? = null,
    /**
     * Compose put the files of [adopt] on this one as it opened (#157), so one not on it now was taken off by the person,
     * and nothing is lost as this takes its place. Null when it has none, or on a draft kept before that.
     */
    val tookFiles: Boolean? = null,
    /**
     * Its copy in the account's Drafts was found gone (#179), at [goneAt], epoch millis: another device may have sent it, under a
     * Message-ID of that device's own, since [goneFrom], when the copy was made. Null: not so, or not known. The service's own, never the page's.
     */
    val goneFrom: Long? = null,
    val goneAt: Long? = null,
    /**
     * The accounts whose Drafts such a copy was in, last the one [goneAt] is of; null: [account]'s own ([goneAccounts]). It may go from another since (#434), and was sent,
     * if it was, from one of these.
     */
    val goneIn: List<String>? = null,
    /** The message in Sent that looks to be this one, by its store id; [SOMEWHERE], known to be there but not held here yet. Null: none found. */
    val sentAs: String? = null,
) {
    /** A file of it isn't kept here yet, or couldn't be: Compose names such a one by what it is to be made of (`received:<id>`). */
    val awaitsFiles: Boolean get() = attachments.any { ':' in it }

    /** The accounts its copy was found gone from: [goneIn], or its own where that wasn't noted yet (before #434). Null: none. */
    fun goneAccounts(): List<String>? = if (goneAt == null) null else goneIn ?: listOfNotNull(account)

    companion object {
        const val TAKEN = "taken"
        const val LEFT = "left"
        const val APART = "apart"
        const val CHANGED = "changed"
        const val GONE = "gone"
        const val SOMEWHERE = ""
    }

    /** [SendNode.digestOf] what it says, as the message [sendId], from [from] if it names no account. */
    fun sendDigest(sendId: String, from: String) = SendNode.digestOf(sendId, account ?: from, to, cc, subject, html, attachments, bcc, fromAddress)

    /** What was noted of the message it answers, once that one has gone. */
    fun answered(): Answered? = answersMessageId?.let { Answered(it, answersReferences.orEmpty(), answersThread) }

    /** A hash of what it says, as its copy in an account's Drafts holds it ([DraftCopyNode.says]): whatever its revision, window or send. */
    fun says() = SendNode.digestOf("", account.orEmpty(), to, cc, subject, html, listOf(bcc.trim()) + attachments, from = fromAddress)
}

/**
 * What a reply says of the message it answers: all a reply needs of it, so it goes as the reply it was written as
 * though the message is no longer held under the id it was answered by ([MailStore.answered]).
 */
data class Answered(
    /** Its Message-ID: empty when it has none, null when its headers haven't been read. */
    val messageId: String?,
    val references: List<String>,
    /** The provider's thread it is in (Gmail's id), or was: null when nothing else is held there. */
    val thread: String?,
    /** The provider's id of the message, while it is held. */
    val providerId: String? = null,
)

/**
 * The copy of a draft in one account's own Drafts (#43): one for each draft and account, so accounts never share one.
 * Written only by that account's uploader ([org.liberationdata.mail.drafts.DraftUploader]) and its Gmail send, under
 * the account's draft lock, and deleted with the account; never by a save, a Discard or an Undo. It outlives its draft:
 * one whose draft is gone, or goes from another account now, is the uploader's to remove from the server, then here.
 *
 * Every write after a call to the server is made only while the node is still there with the [messageId] the call was
 * made with ([MailStore.updateDraftCopy]), so an answer that comes after a sign-out, or a sign-in again, changes nothing.
 */
@NodeFragment(labels = ["DraftCopy"])
data class DraftCopyNode(
    /** [idOf] its draft and account. */
    @NodeId @Unique val id: String,
    val draftId: String,
    @RangeIndex val account: String,
    /**
     * The Message-ID header the copy carries, written before the copy is made, so one whose answer was lost is found by
     * it. Null: unlinked, no copy here is Mail's (it was finished or lost elsewhere, sent, or a draft wasn't adopted).
     */
    val messageId: String? = null,
    /** Gmail's draft id, or the IMAP copy's provider id; null until the copy is known to be made. */
    val serverId: String? = null,
    /** Gmail's message id of the copy; none for IMAP. */
    val serverMessage: String? = null,
    /** The draft's revision the copy holds (unlinked: held), copied again once the draft's is above it; [NONE] for none. */
    val rev: Long = NONE,
    /** [DraftNode.says] of the draft as the copy holds it: one kept again since (Undo) may say the same at a newer revision. */
    val says: String? = null,
    /**
     * The version being put in the copy's place ([org.liberationdata.mail.gmail.Outgoing.DRAFT_VERSION]), written before the
     * server is asked, on IMAP, where it is a message beside the copy at first: not null after, its answer was lost, and it may be there (#388).
     */
    val making: String? = null,
    /** When this version of it was made, or taken over, epoch millis; null when it was before Mail kept that (#179). */
    val madeAt: Long? = null,
) {
    /** No longer naming a copy on the server; the draft makes a new one once it changes past [rev]. */
    fun unlinked(rev: Long = this.rev) = copy(messageId = null, serverId = null, serverMessage = null, rev = rev, says = null, making = null, madeAt = null)

    companion object {
        const val NONE = -1L
        fun idOf(draftId: String, account: String) = "$account:d:$draftId"
    }
}

/**
 * A version of a draft made elsewhere that Mail itself made into another by flagging it (#379): on a Microsoft account each version
 * is a message of its own here, so what was opened from [id] follows it to [now]. Kept as long as the account: a window may
 * name the one it was opened from at any time later.
 */
@NodeFragment(labels = ["DraftVersion"])
data class DraftVersionNode(
    /** The message's store id as the version it was. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    /** Its store id as the version Mail last made of it. */
    val now: String,
)

/**
 * What is left of a draft removed by a send or a Discard (#42): its id, never its text. A save that comes after (a late
 * one, or a copy the page kept) is refused by it, so the draft isn't made again: always once its message was sent, and
 * after a Discard unless its revision is above [rev] (Undo). Never pruned by age: a copy the page kept may come any time
 * later. A discarded one goes as its [account] is signed out of: a save for an account signed out of is refused by that
 * instead. A sent one stays, without its account, so a copy can't send it twice once that is signed in to again; so does
 * one of a draft of no account, as the draft does. Those that stay, the other accounts' too, forget what they noted of an account signed out of.
 */
@NodeFragment(labels = ["DraftTombstone"])
data class DraftTombstoneNode(
    /** The draft's id. */
    @NodeId @Unique val id: String,
    /** The newest revision written before it was removed: the draft's kept one, or the one the Discard named, if higher. */
    val rev: Long,
    /** [SENT] or [DISCARDED]. */
    val reason: String,
    /** When it was removed, epoch millis. */
    val at: Long,
    /**
     * Discarded, its copy found sent on another device ([DraftCopyNode.says] of what went): an Undo keeps it again only
     * if it says something else, or the message could be sent a second time.
     */
    val sentElsewhere: String? = null,
    /** The draft's [DraftNode.adopt], and what became of it ([DraftNode.adopted], [DraftNode.changedTo]), and [DraftNode.tookFiles], for an Undo. */
    val adopt: String? = null,
    val adopted: String? = null,
    val changedTo: String? = null,
    val tookFiles: Boolean? = null,
    /** The draft's [DraftNode.goneFrom], [DraftNode.goneAt], [DraftNode.goneIn] and [DraftNode.sentAs], for an Undo. */
    val goneFrom: Long? = null,
    val goneAt: Long? = null,
    val goneIn: List<String>? = null,
    val sentAs: String? = null,
    /** The draft's account, when it had one: a discarded one's tombstone goes as that is signed out of, a sent one's forgets it ([MailStore.removeAccount]). Null: of no account, or kept before this was, or sent and signed out of. */
    val account: String? = null,
) {
    companion object {
        const val SENT = "sent"
        const val DISCARDED = "discarded"
    }
}

/**
 * How far a send got ([org.liberationdata.mail.gmail.OnceOutbox]), kept so a restart knows it: ids, a state
 * and a hash, nothing of the message but, until its copy is in Sent, an invitation's calendar ([calendar]). Goes with its account; else once it is old and its draft is gone ([MailStore.pruneSends]).
 */
@NodeFragment(labels = ["Send"])
data class SendNode(
    /** [idOf]. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    /** The send id Compose made; the Message-ID follows from it ([org.liberationdata.mail.gmail.Outgoing.messageIdFor]). */
    val sendId: String,
    /** [BEGUN], [LEFT], [SENT] or [FILED]. */
    val state: String,
    /** The draft it was written in, if any. */
    val draft: String? = null,
    /** The sent message's provider id, once known. */
    val providerId: String? = null,
    /** When it came to [state], epoch millis. */
    val at: Long,
    /**
     * A hash of what was handed over ([digestOf]), to tell whether the message was changed since; [SEVERAL] when different
     * versions were, and any of them may have gone. Null: not known.
     */
    val digest: String? = null,
    /** The files on it ([OutgoingFileNode]), kept while it may still be sent or its copy made in Sent: any [state] but [FILED]. */
    val files: List<String>? = null,
    /** For [LEFT]: when it was first handed over, epoch millis, however often since: an earlier try is looked for back to then. Null before Mail kept this. */
    val since: Long? = null,
    /** The account it went, or may have gone, from, when that isn't [account]: signed out of since ([org.liberationdata.mail.gmail.OnceOutbox.Outcomes.forget]). */
    val wentFrom: String? = null,
    /** For [SENT]: the calendar part of an invitation or an answer to one, and its METHOD ([org.liberationdata.mail.gmail.SendRequest.calendarMethod]), which the copy in Sent has too (#569). */
    val calendar: String? = null,
    val calendarMethod: String? = null,
) {
    /** The server took it. */
    val went: Boolean get() = state == SENT || state == FILED

    companion object {
        /** Asked for, and surely not gone: not handed over yet, or turned down. */
        const val BEGUN = "begun"
        /** About to be handed over, or handed over with no answer: it may have gone. */
        const val LEFT = "left"
        /** The server took it; its copy isn't in Sent yet (IMAP), so the message is kept, as a draft never listed whose id is [id], to make it from. */
        const val SENT = "sent"
        /** The server took it, and nothing is left to do. */
        const val FILED = "filed"

        const val SEVERAL = ""

        fun idOf(account: String, sendId: String) = "$account:s:$sendId"

        /** Whether [id] is one [idOf] makes: never a draft's of the page's own, which has no colon. */
        fun isId(id: String) = ":s:" in id

        /** A hash of what the person can change in the message [sendId]: who it is from and goes to, its subject, body and files. */
        fun digestOf(sendId: String, account: String, to: String, cc: String, subject: String, html: String, files: List<String> = emptyList(), bcc: String = "", from: String? = null): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            // A Bcc, when there is one (#254), is a part of its own, marked so no file's id can stand for it: a message
            // without one hashes as before Mail sent Bcc, so a try kept then still matches.
            val bccPart = bcc.trim().takeIf { it.isNotEmpty() }?.let { listOf("\u0000bcc:$it") }.orEmpty()
            // As Bcc: an address other than the account's own (#275).
            val fromPart = listOfNotNull(from?.let { "\u0000from:$it" })
            for (part in listOf(sendId, account, to.trim(), cc.trim(), subject, html) + files + bccPart + fromPart) hash.update("${part.length}:$part".toByteArray())
            return hash.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * The answer this account sent to an invitation (#227): kept by the event (its UID, and RECURRENCE-ID for one instance
 * of a series), not by the message, so every copy and update of the invitation shows it. Written once the reply has
 * gone. Goes with its account.
 */
@NodeFragment(labels = ["InviteAnswer"])
data class InviteAnswerNode(
    /** [idOf]. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val uid: String,
    /** The RECURRENCE-ID's value, or null for a whole event or series. */
    val recurrenceId: String? = null,
    /** The invitation's SEQUENCE answered: an update with a higher one may have changed what was answered. */
    val sequence: Long,
    /** accepted, tentative or declined ([org.liberationdata.mail.invites.Answer.json]). */
    val answer: String,
    /** The invitation's message the answer was sent from. */
    val message: String,
    /** When it went, epoch millis. */
    val at: Long,
) {
    companion object {
        fun idOf(account: String, uid: String, recurrenceId: String?): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            for (part in listOf(uid, recurrenceId.orEmpty())) hash.update("${part.length}:$part".toByteArray())
            return "$account:i:" + hash.digest().joinToString("") { "%02x".format(it) }.take(32)
        }
    }
}

/**
 * An event this account organised and sent invitations to from Mail (#238): the iCalendar REQUEST as it was last sent (or
 * its CANCEL, once cancelled, #241), and each guest's answer as their replies say it. Written once the invitation has gone; goes with its account.
 */
@NodeFragment(labels = ["OrganisedEvent"])
data class OrganisedEventNode(
    /** [idOf]. */
    @NodeId @Unique val id: String,
    @RangeIndex val account: String,
    val uid: String,
    val sequence: Long,
    /** The REQUEST's calendar part (the CANCEL's, once cancelled), as last sent: what the banner reads and the calendar's PUBLISH copy is made from. */
    val calendar: String,
    /** Each guest and their answer, as JSON ([org.liberationdata.mail.invites.Guest]), in the order invited. */
    val guests: String,
    /** The send that made it what it is: the invitation's, or its last change's or cancellation's (#241). */
    val sendId: String,
    /** When it first went, epoch millis: replies are looked for among the mail that came after. */
    val sentAt: Long,
    /**
     * The SEQUENCE everyone was last asked to answer at (#241): the first, or that of the last change of its time. An
     * answer to an earlier one doesn't count. Null, one never changed since it was sent: [sequence].
     */
    val askedAt: Long? = null,
    /**
     * The CANCEL for guests taken off the invitation by its last change, while it hasn't gone to them (#241); null for
     * none. Kept, so Send again, or the next change, still tells them.
     */
    val untold: String? = null,
    /** The dates of a repeating one changed or cancelled on their own (#567), as JSON ([org.liberationdata.mail.invites.OneDate]); null for none. [calendar] has them too. */
    val dates: String? = null,
    /** The day of the series its last version was about, when that was one date alone; null: all of it. */
    val about: String? = null,
    /** What the guests were sent then: that date's REQUEST or CANCEL. Null when they were sent [calendar]. */
    val oneDate: String? = null,
    /** The day its last version cancelled a repeating one from, that date and all after it (#617), when that is all it said; else null. */
    val endedFrom: String? = null,
    /** Of the dates its last version cancelled so, whether or not that is all it said, those that had been moved to before that day, as JSON as [dates] is; null for none. */
    val endedMoved: String? = null,
    /** When its last version ended a repeating one before a day, a new invitation going on from there (#618): that day and what the new one needs of it, as JSON ([org.liberationdata.mail.invites.SplitAt]); else null. */
    val splitAt: String? = null,
    /** The event this one goes on from, and the one that goes on from it (#618), as JSON ([org.liberationdata.mail.invites.LinkedEvent]); null for none. */
    val goesOnFrom: String? = null,
    val goesOnIn: String? = null,
    /** The day after the last date left before a new invitation that was to go on from this one (#618), the earliest there was, whatever this one was changed to since, and whether or not Mail knows that it went; null: none. */
    val splitFrom: String? = null,
    /** The mail its last version was, when that was about one date alone, and those that go after it, not gone yet, to guests of single dates (#619), as JSON ([org.liberationdata.mail.invites.DateMail]); null for none. */
    val dateMail: String? = null,
    val dateMails: String? = null,
) {
    companion object {
        fun idOf(account: String, uid: String): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(uid.toByteArray())
            return "$account:o:" + hash.joinToString("") { "%02x".format(it) }.take(32)
        }
    }
}

/**
 * A version of an event organised here that was handed over to be sent (#301): kept before it goes, so one whose answer
 * is lost, then changed or abandoned, still counts. The next version's SEQUENCE is above it, and anyone only it invited
 * is told. One that surely didn't go is dropped; one that went stays, for a retry of it, until a later one goes. Each has
 * a send id of its own, so its send is one message, whatever is changed after.
 */
@NodeFragment(labels = ["EventTry"])
data class EventTryNode(
    /** [idOf]. */
    @NodeId @Unique val id: String,
    /** The event's id ([OrganisedEventNode.idOf]), which for an invitation that hasn't gone is not kept yet. */
    @RangeIndex val event: String,
    val account: String,
    val sequence: Long,
    /** The page's send id: the same for every try of one press, edited or not. */
    val press: String,
    /** The send id it goes with. */
    val sendId: String,
    /** What the page asked for, as JSON: a try that asks for the same again is this one. */
    val said: String,
    /** The event to keep once it has gone, as JSON ([OrganisedEventNode]). */
    val next: String,
) {
    companion object {
        fun idOf(event: String, sequence: Long) = "$event:$sequence"
    }
}

/**
 * A file to send (#137), its bytes in `outgoing/` beside the store under [id] ([OutgoingFiles]). It has no owner of its
 * own: it is kept while a draft ([DraftNode.attachments]) or a message that may still go ([SendNode.files]) names it.
 */
@NodeFragment(labels = ["OutgoingFile"])
data class OutgoingFileNode(
    /** Made by the service (a random UUID): all that names the file, here or on the disk. */
    @NodeId @Unique val id: String,
    /** As it was given, made safe for a header and to show ([OutgoingFiles.safeName]). */
    val name: String,
    /** What it is by its content and name ([FileKind.typeOf]), never by the page's or a sender's word. */
    val type: String,
    /** UTF-8, for text that is; null for anything else. */
    val charset: String? = null,
    val size: Long,
    /** Its content's, hex: what is sent is what was attached. */
    val sha256: String,
    val at: Long,
    /** When it was first found with nothing naming it ([MailStore.sweepOutgoing]); null while something does. */
    val freeSince: Long? = null,
) {
    /** A type Mail couldn't tell is a file to save, though its name says picture or PDF: its content isn't one. */
    val kind: FileKind get() = FileKind.of(type, name).takeUnless { type == FileKind.BYTES && (it == FileKind.PHOTO || it == FileKind.PDF) } ?: FileKind.FILE
}

object Attachments {
    /** A picture shown in the body this big or more is a photo (as phones send them), listed too; smaller is a logo. */
    const val INLINE_PHOTO_BYTES = 100_000L

    /** Whether a file is listed: anything attached, and pictures in the body big enough to be photos. */
    fun listed(inline: Boolean, mimeType: String, size: Long): Boolean =
        !inline || (mimeType.startsWith("image/") && size >= INLINE_PHOTO_BYTES)
}
