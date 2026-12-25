package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import jakarta.mail.Multipart
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.FilesOf
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Headers
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.NO_FILES
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.OutgoingMessage
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendTime
import org.liberationdata.mail.gmail.SendTooSlowException
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.gmail.WrittenMail
import org.liberationdata.mail.gmail.megabytes
import org.liberationdata.mail.gmail.message
import org.liberationdata.mail.gmail.recipients
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.sync.SyncProblem
import java.io.ByteArrayInputStream
import java.time.Duration
import java.time.Instant
import java.util.Properties

/*
 * Sending from a Microsoft account (#217): `POST /me/sendMail` with the message as MIME, or with Bcc as its fields.
 *
 * Why MIME through sendMail, not a draft then `/send`: the message is the one every outbox writes ([Outgoing.written]),
 * so its Message-ID (made from the send id), a reply's In-Reply-To and References and the `X-Send-ID` header go as Mail
 * wrote them, and the send is one call that either reached Graph or didn't. A draft then `/send` is three calls (make,
 * add files, send), each with its own lost answer to settle, and the draft's id changes as it is sent, so it names
 * nothing afterwards either. Graph files what sendMail sends in Sent Items itself.
 *
 * With Bcc (#255), the message goes to the same sendMail as its fields, not its MIME ([asFields]): Graph's documentation
 * doesn't say that a MIME message's Bcc header is sent to, and one report says it isn't, so its people could be left out
 * unseen; `bccRecipients` is Graph's own field for them. It is one call all the same, with the same Message-ID, threading
 * and `X-Send-ID`. Graph's body is one form, so it goes as HTML, without the text Mail writes beside it. Its documentation
 * shows sendMail with files and `x-` headers; it doesn't say that sendMail keeps an `internetMessageId`, or the MAPI
 * properties a reply's threading goes in, and neither has been tried on a real account.
 *
 * Graph's sendMail answers 202 with no id, so the message is known by what Mail put in it: its Message-ID, which Graph
 * keeps as `internetMessageId`, and its `X-Send-ID`. After a send it is looked for in Sent Items by that Message-ID
 * (`$filter=internetMessageId eq …`) a few times, so it shows there and in its conversation at once; not found in that
 * time, the sync brings it. That is "filed": Graph's own copy, nothing for Mail to make.
 *
 * Never twice ([OnceOutbox] around this): how far a send got is kept before it is handed over ([OnceOutbox.Outcomes.leaving]);
 * a write that may have reached Graph is never tried again blind ([GraphClient.Write.ONCE]). Which failures sent nothing:
 * a connection never made, a 401 (renewed once and tried again), a 429 (waited out and tried again inside the send's
 * time, else too slow), and any other 4xx (refused, in words). Which may have gone: a connection lost once the request
 * left, no answer in time, a 5xx ([SendUncertainException]). A retry of one that may have gone looks first ([findSent]):
 * the Message-ID in Sent Items, then the newest of Sent Items since the first try for either header; found, it went;
 * not found, the person is asked, as for Gmail and IMAP.
 *
 * Files: Graph takes at most 4 MB in one request, and sendMail has no upload session, so a message is at most
 * [MIME_LIMIT] as MIME (its base64 inside 4 MB), and with Bcc [REQUEST_LIMIT] as fields too: about 2 MB of files. A larger one is refused in words before anything
 * goes, and the page says the limit as files are attached ([filesLimit]). Larger files would need a draft with an upload
 * session (up to 150 MB), not done here.
 */

/** Sends as a Microsoft account through Graph's sendMail, the MIME Mail wrote, or with Bcc its fields; Graph files it in Sent Items. */
class GraphOutbox(
    private val graph: GraphClient,
    private val store: MailStore,
    private val account: String,
    /** The name set in Mail for an address, if any. */
    private val nameFor: (String) -> String? = { null },
    private val log: (String) -> Unit = ::println,
    /** Asks the account's sync to run now: after a send, for what it brings (the copy in Sent Items, a copy to oneself). */
    private val syncSoon: () -> Unit = {},
    /** How long a send may take here, as Gmail's: inside the app's 60 s, more with files. */
    private val within: Duration = Duration.ofSeconds(45),
    /** The waits before each look in Sent Items for Graph's copy, after a send. */
    private val sentChecks: List<Duration> = listOf(1, 2, 4).map { Duration.ofSeconds(it.toLong()) },
    private val outcomes: OnceOutbox.Outcomes = OnceOutbox.Outcomes(),
    private val filesOf: FilesOf = NO_FILES,
) : Outbox {
    private val email = Ids.emailOf(account)

    override fun filesLimit(account: String): Long = FILES_LIMIT

    override fun send(account: String, request: SendRequest): String {
        val started = System.nanoTime()
        val recipients = request.recipients()
        val files = filesOf(request.attachments)
        val total = files.sumOf { it.size }
        if (total > FILES_LIMIT) throw SendRefusedException(tooBig(total))
        val deadline = started + (within + SendTime.forFiles(files)).toNanos()
        val reply = request.inReplyTo?.let { id ->
            val m = store.answered(account, id, request.draft?.let(store::draft))
                ?: throw SendRefusedException("The message this replies to isn't in this account.")
            // Its own headers, as Graph has them while it has the message: its References reach further back than what Mail stores.
            val asHeld = m.providerId?.let { pid -> runCatching { graph.fields(pid, "id,internetMessageId,internetMessageHeaders", deadline) }.getOrNull() }
            val references = asHeld?.let { header(it, "References") }?.let(Headers::messageIds)?.takeIf { it.isNotEmpty() } ?: m.references
            (asHeld?.path("internetMessageId")?.asText(null)?.takeIf { it.isNotBlank() } ?: m.messageId)?.let { it to references }
                ?: throw SendRefusedException("The message this replies to has no Message-ID Mail can answer, so nothing was sent. Reply to it from Outlook.")
        }
        val messageId = Outgoing.messageIdFor(request.sendId ?: java.util.UUID.randomUUID().toString(), email)
        val message = request.message(
            from = Address(email, nameFor(email)),
            recipients = recipients,
            inReplyTo = reply?.first,
            references = reply?.second.orEmpty(),
            messageId = messageId,
            files = files,
        ).copy(sendId = request.sendId)
        val mail = Outgoing.written(message)
        if (mail.size > MIME_LIMIT) throw tooLong(mail.size, MIME_LIMIT)
        // Read whole before it is handed over: a file not as it was stops it here, where nothing has gone.
        val bytes = mail.open(deadline).use { it.readAllBytes() }
        val fields = if (recipients.bcc.isEmpty()) null else asFields(bytes, message)
        if (fields != null && fields.size > REQUEST_LIMIT) throw tooLong(fields.size.toLong(), REQUEST_LIMIT.toLong())
        // From here it may go: kept first, so a stop from now on is never taken for a message not sent.
        outcomes.leaving(account, request)
        try {
            if (fields != null) graph.sendFields(fields, deadline) else graph.sendMime(bytes, deadline)
        } catch (e: GraphUncertainException) {
            throw SendUncertainException("the connection to Outlook was lost while sending", e)
        } catch (_: GraphTooSlowException) {
            // Throttled past the send's time, no time left to start, or still trying to reach it: Graph never had it.
            if (graph.silentSince != null) throw NotSentException("Nothing was sent: Mail couldn't reach Outlook. Try again when you're online.")
            throw SendTooSlowException()
        } catch (e: GraphException) {
            throw refused(e, request)
        } catch (e: java.io.IOException) {
            // Never connected: Graph had none of it.
            log("Outlook couldn't be reached to send (${e.javaClass.simpleName})")
            throw NotSentException("Nothing was sent: Mail couldn't reach Outlook. Try again in a moment.")
        }
        // Graph took it (202), and files it in Sent Items itself: nothing is left for Mail to make.
        outcomes.taken(account, request, messageId, filed = true)
        log("Sent a message from $email through Outlook")
        val id = fileFound(messageId, reply, deadline)
        if (id != null) outcomes.taken(account, request, id, filed = true)
        syncSoon()
        return id ?: messageId
    }

    /**
     * [m], written as [mime], as sendMail takes a message's fields: its Bcc people in `bccRecipients`, and in no header.
     * Its files' bytes are [mime]'s, read as they were attached.
     */
    private fun asFields(mime: ByteArray, m: OutgoingMessage): ByteArray {
        val read = MimeMessage(AS_WRITTEN, ByteArrayInputStream(mime))
        val fields = GraphFields.of(read)
        // Everyone as they were typed, or it doesn't go: one left out, or changed as it was read back, would go unseen.
        val people = json.valueToTree<JsonNode>(fields)
        for ((field, typed) in listOf("toRecipients" to m.to, "ccRecipients" to m.cc, "bccRecipients" to m.bcc)) {
            if (people.path(field).map { it.path("emailAddress").path("address").asText() } != typed.map { it.email }) throw SendRefusedException(NOT_AS_TYPED)
        }
        val message = fields + buildMap {
            put("internetMessageId", m.messageId)
            m.sendId?.let { put("internetMessageHeaders", listOf(mapOf("name" to Outgoing.SEND_ID, "value" to it))) }
            // After the body, the first part of a message with files ([Outgoing.written]).
            if (m.files.isNotEmpty()) put("attachments", m.files.mapIndexed { i, f ->
                val part = (read.content as Multipart).getBodyPart(i + 1)
                mapOf(
                    "@odata.type" to "#microsoft.graph.fileAttachment",
                    "name" to f.name,
                    "contentType" to part.contentType.substringBefore(';').trim(),
                    "contentBytes" to part.inputStream.use { it.readAllBytes() },
                )
            })
        }
        return json.writeValueAsBytes(mapOf("message" to message, "saveToSentItems" to true))
    }

    private fun tooLong(size: Long, most: Long) =
        SendRefusedException("The message is ${megabytes(size)} as it would go, and Mail can send ${megabytes(most)} at most from an Outlook account, so nothing was sent. Make it shorter or remove a file, or send it from Outlook.")

    /**
     * Graph's copy of the message sent as [messageId], looked for in Sent Items as [sentChecks] say (inside [deadline]),
     * and stored: its immutable id, or null when it isn't there yet (the sync brings it). Never throws: the message went.
     */
    private fun fileFound(messageId: String, reply: Pair<String, List<String>>?, deadline: Long): String? {
        for (wait in sentChecks) {
            if (System.nanoTime() + wait.toNanos() >= deadline) break
            Thread.sleep(wait.toMillis())
            val n = runCatching { graph.withMessageId(FolderRole.SENT.graph, messageId, deadline = deadline).firstOrNull() }.getOrNull() ?: continue
            runCatching { store.alone { store.saveFetched(account, listOf(Mapping.parse(account, asSent(n, reply)))) } }
                .onFailure { log("Outlook: a sent message couldn't be stored yet (${it.javaClass.simpleName}); the sync brings it") }
            return n.path("id").asText().ifEmpty { null }
        }
        return null
    }

    /** [n], Graph's copy in Sent Items, as the sync stores it, with the reply's own headers, which Graph's fields don't hold. */
    private fun asSent(n: JsonNode, reply: Pair<String, List<String>>?): GmailMessage {
        val m = GraphSync.message(n, FolderRole.SENT)
        if (reply == null) return m
        val refs = (reply.second + reply.first).distinct().joinToString(" ") { "<${it.removePrefix("<").removeSuffix(">")}>" }
        return m.copy(headers = m.headers + mapOf("in-reply-to" to "<${reply.first.removePrefix("<").removeSuffix(">")}>", "references" to refs))
    }

    /** Graph turned it down before taking it: in words, never Graph's own. */
    private fun refused(e: GraphException, request: SendRequest): Exception {
        log("Outlook didn't send a message (HTTP ${e.status} ${e.code})")
        val files = request.attachments.isNotEmpty()
        return when {
            SyncProblem.of(e) == SyncProblem.SIGN_IN && e.status == 401 -> SignInEndedException("Outlook no longer accepts Mail's sign-in")
            e.status == 413 || e.code == "ErrorMessageSizeExceeded" -> SendRefusedException("Outlook turned the message down as too big, so nothing was sent.${if (files) " Remove a file, or send it from Outlook." else ""}")
            e.code == "ErrorSubmissionQuotaExceeded" || e.code == "ErrorQuotaExceeded" || e.code.contains("Quota") ->
                NotSentException("Outlook says this account has sent as much as it may for now, so nothing was sent. Try again later.")
            e.status == 403 || e.code == "ErrorAccessDenied" || e.code == "ErrorSendAsDenied" ->
                SendRefusedException("Outlook wouldn't let Mail send from $email, so nothing was sent. Sign in to it again in Settings › Accounts and allow Mail to send mail.")
            e.code == "ErrorInvalidRecipients" -> SendRefusedException("Outlook wouldn't send to one of its addresses. Check them; nothing was sent.")
            e.status == 429 || e.status >= 500 -> NotSentException("Nothing was sent: Outlook is busy just now. Try again in a moment.")
            else -> SendRefusedException("Outlook turned the message down (HTTP ${e.status}), so nothing was sent. Try again, or send it from Outlook.")
        }
    }

    /**
     * Looks for an earlier try of [request] from [account], made at [since] (epoch millis) or after: in Sent Items by its
     * Message-ID; not found, the newest there since then (at most [LOOK_TOP], in [LOOK_FOR]) for its Message-ID or its
     * `X-Send-ID`, in case Graph gave it another. For [OnceOutbox], after a send whose answer was lost.
     */
    fun findSent(account: String, request: SendRequest, since: Long): Look {
        val sendId = request.sendId ?: return Look(whole = false)
        val messageId = Outgoing.messageIdFor(sendId, Ids.emailOf(account))
        val deadline = System.nanoTime() + LOOK_FOR.toNanos()
        graph.withMessageId(FolderRole.SENT.graph, messageId, select = "id,internetMessageId", deadline = deadline).firstOrNull()?.let { return Look(it.path("id").asText()) }
        val page = graph.sentSince(Instant.ofEpochMilli(since - CLOCKS.toMillis()), LOOK_TOP, deadline)
        val bare = messageId.removePrefix("<").removeSuffix(">")
        val hit = page.items.firstOrNull { n ->
            n.path("internetMessageId").asText("").removePrefix("<").removeSuffix(">").equals(bare, ignoreCase = true) ||
                header(n, Outgoing.SEND_ID)?.trim() == sendId
        }
        return Look(hit?.path("id")?.asText(), whole = hit != null || page.next == null)
    }

    private fun tooBig(total: Long) =
        "The files are ${megabytes(total)} together, and Mail can send ${megabytes(FILES_LIMIT)} of files at most from an Outlook account, so nothing was sent. Remove one, or send it from Outlook."

    companion object {
        /** The most a message may be as MIME: its base64, as sendMail takes it, inside Graph's 4 MB for one request. */
        const val MIME_LIMIT = 3_000_000L

        /** The most a message may be as fields: Graph's 4 MB for one request. */
        const val REQUEST_LIMIT = 4_000_000

        /** Said when someone a message with Bcc goes to can't be given to Graph as typed: an unseen character in the address, say. */
        const val NOT_AS_TYPED = "One of the addresses has a character Mail can't give to Outlook, so nothing was sent. Type the addresses in To, Cc and Bcc again, or send it from Outlook."

        private val json = jacksonObjectMapper()

        /** Reads a message's addresses as Mail wrote them: in UTF-8, and any that Mail takes (`a..b@example.com`), not only RFC 5322's. */
        private val AS_WRITTEN = Session.getInstance(Properties().apply {
            put("mail.mime.allowutf8", "true")
            put("mail.mime.address.strict", "false")
        })

        /** About how much of files fits [MIME_LIMIT] (its text and headers aside). */
        val FILES_LIMIT: Long = WrittenMail.filesWithin(MIME_LIMIT)

        /** How long Sent Items is looked through for an earlier try: inside [OnceOutbox]'s 10 s, so a send can still follow. */
        val LOOK_FOR: Duration = Duration.ofSeconds(8)

        /** How many of Sent Items' newest are read when the Message-ID isn't found. */
        const val LOOK_TOP = 100

        /** How far a message's time may be from what this computer noted. */
        val CLOCKS: Duration = Duration.ofHours(1)

        /** A header of [n]'s `internetMessageHeaders`, by its name. */
        internal fun header(n: JsonNode, name: String): String? =
            n.path("internetMessageHeaders").firstOrNull { it.path("name").asText().equals(name, ignoreCase = true) }?.path("value")?.asText()
    }
}
