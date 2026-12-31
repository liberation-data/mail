package org.liberationdata.mail.gmail

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.sync.HistoryChange
import org.liberationdata.mail.sync.RetryWait
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.ConnectException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

/** The mailbox's profile: its address, totals and current historyId. */
data class Profile(val email: String, val messagesTotal: Long, val threadsTotal: Long, val historyId: String)

data class GmailLabel(val id: String, val name: String, val type: String?)

data class IdPage(val ids: List<Pair<String, String>>, val nextPageToken: String?)

data class HistoryPage(val changes: List<HistoryChange>, val historyId: String, val nextPageToken: String?)

/** What format=metadata gives of a message, headers as Gmail sent them. */
data class GmailMessage(
    val id: String,
    val threadId: String,
    val labelIds: List<String>,
    val snippet: String?,
    val internalDate: Long?,
    val sizeEstimate: Long?,
    val mimeType: String?,
    val headers: Map<String, String>,
    /**
     * The topmost Authentication-Results header alone: the one the receiving provider added as it took the message
     * (any lower down came with it). See [org.liberationdata.mail.pictures.AuthResults].
     */
    val authResults: String? = null,
    /** Whether it has exactly one From header, as every message should: several are in [headers] as one list. */
    val oneFrom: Boolean = true,
)

/** Gmail said the history id is too old to list from: a full sync is needed. */
class HistoryExpiredException : RuntimeException("Gmail has no history from that id")

class GmailException(val status: Int, message: String) : IOException(message)

/**
 * A send whose answer was lost: Gmail may or may not have sent it, so it isn't sent again. [looked]: it was looked for
 * and not found, so only the person can say whether to send it ([SendRequest.anyway]).
 */
class SendUncertainException(message: String, cause: Throwable? = null, val looked: Boolean = false) : IOException(message, cause)

/** A send that ran out of time before it went to Gmail (it would still have been going after the app stopped waiting): nothing was sent. */
class SendTooSlowException : IOException("Gmail was too slow to take it just now")

/**
 * What looking for a message in Sent came to. [id]: it is there. Null: it wasn't found, which says it didn't go only as far
 * as Sent was looked through: [whole], all of it that could hold it, else some of it wasn't read. [copyGone]: its draft's
 * copy has gone from the account's Drafts, as happens when it is sent, though it can have been deleted elsewhere.
 */
data class Look(val id: String? = null, val whole: Boolean = true, val copyGone: Boolean = false) {
    /** Nothing seen says that it may have gone. */
    val clear: Boolean get() = id == null && whole && !copyGone
}

/** What a reply to a message needs from it: its Message-ID and References, and Gmail's thread. */
data class ReplyHeaders(val messageId: String?, val references: List<String>, val threadId: String?)

/** An account's addresses besides its main one (#275): the person's [own], and someone else's they may send as ([sendsAs]). */
data class OtherAddresses(val own: List<String>, val sendsAs: List<String> = emptyList())

/**
 * Gmail's REST API. Reads are GETs (profile, labels, messages.list, messages.get with format=metadata or format=full,
 * messages.attachments.get, history.list, threads.get with format=minimal or format=full, drafts.get and drafts.list). The writes are
 * [send] (messages.send), the label changes Mail's actions make ([modifyThread], [modifyMessage], [trashThread],
 * [untrashThread], and [trashMessage], [untrashMessage] for a thread split here), and a draft's copy in the account's
 * Drafts (#43: [createDraft], [updateDraft], [deleteDraft], [sendDraft]): the only thing deleted is one of Mail's own
 * drafts' copies, whatever scope the token has, and [WRITES] lists every write it may make, which a test holds it to.
 * A label change, a draft's update and its deletion can be made twice to no harm, so they are retried after a dropped
 * connection or a 5xx as well; a send and a draft's making are not (see [request]).
 * Calls take their quota ([GmailCall]'s costs) from [limiter]. Those someone waits for go ahead of the background's:
 * opening a message or a file, a label change, a send, a draft's copy (a send of that draft waits for it), and the three
 * small calls a sync round starts with (Get new mail). The rest, messages listed and fetched, are the background, where
 * headers go before bodies and files ([RateLimiter]'s `later`). A 429, a rate-limit 403 or a 5xx is retried with exponential backoff and
 * jitter (or Gmail's Retry-After, if longer), the background paused meanwhile; a 401 refreshes the token once. The
 * account's quota may be shared (Mail on another computer, #186), so a rate limit halves the background's pace and
 * holds it there for minutes ([RateLimiter.refused]), while whoever waits goes on at the full pace.
 */
class GmailClient(
    /** Its account's, for whatever else of Google's Mail asks with it: one owner, so two never refresh it side by side. */
    val token: OAuthToken,
    val limiter: RateLimiter = newLimiter(),
    private val http: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).connectTimeout(Duration.ofSeconds(20)).build(),
    private val base: String = "https://gmail.googleapis.com/gmail/v1/users/me",
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /** How long one try waits for Gmail's answer. */
    private val answersWithin: Duration = Duration.ofSeconds(60),
) {
    private val json = jacksonObjectMapper()

    /** Gmail's time at its last answer, epoch millis, and how far ahead of it this computer's clock was. */
    @Volatile private var gmailTime: Pair<Long, Long>? = null

    /** When Gmail stopped answering (no network, say), while calls try again; null once it answers, whatever it says. */
    @Volatile var silentSince: Long? = null
        private set
    private val waits = RetryWait()

    /**
     * Calls waiting to try again because Gmail couldn't be reached do so now. Those Gmail turned away (a rate limit, a
     * 5xx) wait their time out.
     */
    fun retryNow() {
        silentSince = null
        waits.nudge()
    }

    fun profile(): Profile {
        val n = get("/profile", GmailCall.PROFILE, URGENT)
        return Profile(n.path("emailAddress").asText(), n.path("messagesTotal").asLong(), n.path("threadsTotal").asLong(), n.path("historyId").asText())
    }

    fun labels(): List<GmailLabel> =
        get("/labels", GmailCall.LABELS_LIST, URGENT).path("labels").map { GmailLabel(it.path("id").asText(), it.path("name").asText(), it.path("type").asText(null)) }

    /** One page of every message id, or of those with [label]; Spam and Trash included, newest first. */
    fun listMessages(pageToken: String?, pageSize: Int = 500, label: String? = null): IdPage {
        val q = query("maxResults" to pageSize.toString(), "labelIds" to label, "includeSpamTrash" to "true", "pageToken" to pageToken, "fields" to "messages(id,threadId),nextPageToken")
        val n = get("/messages$q", GmailCall.MESSAGES_LIST)
        return IdPage(n.path("messages").map { it.path("id").asText() to it.path("threadId").asText() }, n.path("nextPageToken").asText(null))
    }

    /** A message's metadata, or null when it is gone (deleted since it was listed). */
    fun message(id: String): GmailMessage? {
        val q = query(
            "format" to "metadata",
            "metadataHeaders" to METADATA_HEADERS,
            "fields" to "id,threadId,labelIds,snippet,internalDate,sizeEstimate,payload(mimeType,headers)",
        )
        val n = try {
            get("/messages/${enc(id)}$q", GmailCall.MESSAGES_GET_METADATA)
        } catch (e: GmailException) {
            if (e.status == 404) return null
            throw e
        }
        return parseMessage(n)
    }

    /**
     * A message's whole MIME tree (format=full): the body parts' data and every attachment's name, size and id, for
     * three times the units of its metadata. Null when it is gone. [urgent]: someone is waiting for it, which may come to
     * be so while it waits for its quota, or to try again: then it goes at once. With nobody waiting it soon gives up on a message
     * Gmail fails to give ([PUT_OFF_RETRIES]).
     */
    fun messageFull(id: String, urgent: () -> Boolean = BACKGROUND): JsonNode? {
        val q = query("format" to "full", "fields" to "id,threadId,payload")
        return try {
            request("GET", "/messages/${enc(id)}$q", GmailCall.MESSAGES_GET_FULL, urgent, putsOff = true, later = true)
        } catch (e: GmailException) {
            if (e.status == 404) return null
            throw e
        }
    }

    /**
     * Every message of a thread as [messageFull] gives one, by id, in one answer. Whatever keeps it from coming, each can
     * still be asked for alone, so it gives up as soon as with nobody waiting ([PUT_OFF_RETRIES]), [urgent] or not, and at once when Gmail takes a minute.
     */
    fun threadFull(id: String, urgent: () -> Boolean = BACKGROUND): Map<String, JsonNode> =
        request("GET", "/threads/${enc(id)}${query("format" to "full", "fields" to "messages(id,payload)")}", GmailCall.THREADS_GET_FULL, urgent, putsOff = true, later = true, soon = true)
            .path("messages").filter { it.has("payload") }.associateBy { it.path("id").asText() }

    /** An attachment's (or a large body part's) bytes, by the attachmentId the message gave; null when gone. */
    fun attachment(messageId: String, attachmentId: String, urgent: () -> Boolean = BACKGROUND): ByteArray? {
        val n = try {
            request("GET", "/messages/${enc(messageId)}/attachments/${enc(attachmentId)}", GmailCall.ATTACHMENTS_GET, urgent, putsOff = true, later = true)
        } catch (e: GmailException) {
            if (e.status == 404 || e.status == 400) return null
            throw e
        }
        return n.path("data").asText(null)?.let(Mime::decodeBase64Url)
    }

    /** The display name Gmail sends as for [email] (settings.sendAs, a read), or null when it has none; a send's read stops at its [deadline]. */
    fun sendAsName(email: String, deadline: Long? = null): String? =
        request("GET", "/settings/sendAs", GmailCall.SEND_AS_LIST, URGENT, deadline = deadline).path("sendAs")
            .firstOrNull { it.path("sendAsEmail").asText().equals(email, ignoreCase = true) }
            ?.path("displayName")?.asText(null)?.takeIf { it.isNotBlank() }

    /** Every address Gmail sends as for the account (settings.sendAs, a read): its own and its aliases, lower case; none still to be verified. */
    fun sendAsEmails(): List<String> = sendAs(URGENT).map { it.first }

    /**
     * [sendAsEmails], for the sync's thread, as whose they are (#275): those Gmail is told not to treat as an alias
     * (`treatAsAlias`) are someone else's that the person may send as, who still gets replies.
     */
    fun otherAddresses(): OtherAddresses = sendAs(BACKGROUND).partition { it.second }.let { (own, theirs) -> OtherAddresses(own.map { it.first }, theirs.map { it.first }) }

    /** Each verified send-as address, lower case, and whether it is the person's own: a `treatAsAlias` left out is false, as JSON from Google may leave a false out. */
    private fun sendAs(urgent: () -> Boolean): List<Pair<String, Boolean>> =
        get("/settings/sendAs", GmailCall.SEND_AS_LIST, urgent).path("sendAs").mapNotNull { n ->
            val email = n.path("sendAsEmail").asText("").trim().lowercase().takeIf { '@' in it && n.path("verificationStatus").asText("accepted") == "accepted" }
            email?.let { it to (n.path("isPrimary").asBoolean(false) || n.path("treatAsAlias").asBoolean(false)) }
        }

    /**
     * Looks for the message sent as [sendId], with the Message-ID [messageId], among those in Sent since [since] (epoch
     * millis), the Trash included. Gmail gives what it sends a Message-ID of its own (#151), and its search covers no other
     * header, so each one's headers are read, the newest first (as Gmail lists them), until one is older: [Outgoing.SEND_ID], the
     * given Message-ID where Gmail is said to keep it, or the Message-ID itself. Not all of it is read when there are more
     * than [most], no time is left ([deadline], System.nanoTime), or one listed is gone as it is read: [Look.whole] says so.
     * [since] is by this computer's clock: one ahead of Gmail's goes back as much further, and a time still to come there (the
     * clock was put right since) says nothing. Throws when Gmail can't be asked at all. Never a draft: one that drafts.send put the message in and then didn't send
     * carries the same headers, and hasn't gone (#43).
     */
    fun findSent(sendId: String, messageId: String, since: Long, deadline: Long, most: Int = SENT_MOST): Look {
        var page: String? = null
        var listed = false
        var whole = true
        var read = 0
        var from = since
        try {
            do {
                val q = query("labelIds" to "SENT", "includeSpamTrash" to "true", "maxResults" to "50", "pageToken" to page, "fields" to "messages(id),nextPageToken")
                val n = request("GET", "/messages$q", GmailCall.MESSAGES_LIST, URGENT, deadline = deadline)
                if (!listed) gmailTime?.let { (now, ahead) -> from = (since - maxOf(0L, ahead)).takeIf { it <= now } ?: 0L }
                listed = true
                for (id in n.path("messages").map { it.path("id").asText() }) {
                    if (read++ == most) return Look(whole = false)
                    val m = sentHeaders(id, deadline)
                    if (m == null) {
                        whole = false
                        continue
                    }
                    val carries = m.headers[Outgoing.SEND_ID.lowercase()] == sendId || ORIGINAL_IDS.any { m.headers[it]?.trim() == messageId }
                    if (carries && "DRAFT" !in m.labelIds) return Look(id)
                    if (m.internalDate != null && m.internalDate < from) return Look(whole = whole)
                }
                page = n.path("nextPageToken").asText(null)
            } while (page != null)
        } catch (e: SendTooSlowException) {
            // Out of time before Gmail said anything: it couldn't be asked.
            if (!listed) throw e
            whole = false
        }
        return Look(whole = whole)
    }

    /** What tells a message in Sent for Mail's own ([findSent]), and when Gmail took it; null when it is gone. */
    private fun sentHeaders(id: String, deadline: Long): GmailMessage? {
        val q = query("format" to "metadata", "metadataHeaders" to SENT_HEADERS, "fields" to "id,threadId,labelIds,internalDate,payload(headers)")
        return try {
            parseMessage(request("GET", "/messages/${enc(id)}$q", GmailCall.MESSAGES_GET_METADATA, URGENT, deadline = deadline))
        } catch (e: GmailException) {
            if (e.status == 404) null else throw e
        }
    }

    /**
     * Whether a sent message (labelled SENT) carries the Message-ID header [messageId] (a search): for a draft's copy sent
     * by another app, if Gmail left it that one. Nothing Mail sends is found by it ([findSent]).
     */
    fun sentWithMessageId(messageId: String): Boolean {
        val q = query("q" to "rfc822msgid:${messageId.trim().removePrefix("<").removeSuffix(">")}", "labelIds" to "SENT", "maxResults" to "1", "fields" to "messages(id)")
        return get("/messages$q", GmailCall.MESSAGES_LIST, URGENT).path("messages").any()
    }

    /**
     * A message's Message-ID, In-Reply-To and References headers only, for messages stored before Mail kept them
     * (threads from headers): null when it is gone. They take turns with the bodies, as the list is whole without them.
     */
    fun threadingHeaders(id: String): GmailMessage? = headersLater(id, "Message-ID,In-Reply-To,References")

    /** A message's To and Cc only, for messages stored before Mail kept the names in them; as [threadingHeaders], but given up after a few tries, for its caller to put off: they would go on into a sync's round. */
    fun recipientHeaders(id: String): GmailMessage? = headersLater(id, "To,Cc", putsOff = true)

    /** A message's From and Authentication-Results only, for messages stored before From was read strictly (#551); put off as [recipientHeaders]. */
    fun senderHeaders(id: String): GmailMessage? = headersLater(id, "From,Authentication-Results", putsOff = true)

    private fun headersLater(id: String, headers: String, putsOff: Boolean = false): GmailMessage? {
        val q = query("format" to "metadata", "metadataHeaders" to headers, "fields" to "id,threadId,payload(headers)")
        val n = try {
            request("GET", "/messages/${enc(id)}$q", GmailCall.MESSAGES_GET_METADATA, BACKGROUND, later = true, putsOff = putsOff)
        } catch (e: GmailException) {
            if (e.status == 404) return null
            throw e
        }
        return parseMessage(n)
    }

    /** Message [id]'s [header] header (messages.get, metadata), its lines joined; empty with none, null when the message is gone. */
    fun header(id: String, header: String): String? {
        val q = query("format" to "metadata", "metadataHeaders" to header, "fields" to "id,threadId,payload(headers)")
        val n = try {
            get("/messages/${enc(id)}$q", GmailCall.MESSAGES_GET_METADATA, URGENT)
        } catch (e: GmailException) {
            if (e.status == 404) return null
            throw e
        }
        return parseMessage(n).headers[header.lowercase()].orEmpty()
    }

    /** A message's Message-ID and References headers, for a reply to it; null when it is gone. A send's read stops at its [deadline]. */
    fun replyHeaders(id: String, deadline: Long? = null): ReplyHeaders? {
        val q = query("format" to "metadata", "metadataHeaders" to "Message-ID,References", "fields" to "id,threadId,payload(headers)")
        val n = try {
            request("GET", "/messages/${enc(id)}$q", GmailCall.MESSAGES_GET_METADATA, URGENT, deadline = deadline)
        } catch (e: GmailException) {
            if (e.status == 404) return null
            throw e
        }
        val m = parseMessage(n)
        return ReplyHeaders(
            messageId = m.headers["message-id"],
            references = m.headers["references"]?.split(Regex("\\s+"))?.filter { it.isNotBlank() }.orEmpty(),
            threadId = m.threadId,
        )
    }

    /**
     * Sends [mail] as the account, in Gmail's thread [threadId] when it is a reply. Gives Gmail's id for the sent
     * message. One over [UPLOAD_OVER] goes to the upload address, its files read from the disk as it goes; a smaller one
     * in the JSON itself, as `raw` (base64url).
     *
     * Never retried once it may have gone: a connection lost (not one never made) or a 5xx throws [SendUncertainException], since Gmail
     * may have sent it before the answer was lost, and sending again would send it twice. (An upload that stopped before
     * its end surely didn't: Gmail never had a whole message.) Only an answer that says
     * it wasn't taken (429, a rate-limit 403, an expired token's 401) is tried again.
     *
     * [deadline] (System.nanoTime) is when the app stops waiting for the answer: no try starts after it
     * ([SendTooSlowException], nothing sent), and a try's answer is waited for only until then (uncertain once it
     * has gone), so the message can't go after the app has said it may not have.
     */
    fun send(mail: WrittenMail, threadId: String?, deadline: Long? = null): String {
        val upload = mail.takeIf { it.size > UPLOAD_OVER }
        val body = json.writeValueAsString(messageJson(if (upload == null) raw(mail) else null, threadId))
        // Gmail took it (HTTP 200): an answer that can't be read doesn't mean it wasn't sent.
        val answer = try {
            request("POST", "/messages/send", GmailCall.MESSAGES_SEND, URGENT, body = body, deadline = deadline, upload = upload)
        } catch (e: JsonProcessingException) {
            throw SendUncertainException("Gmail's answer couldn't be read")
        }
        return answer.path("id").asText().ifBlank { throw SendUncertainException("Gmail's answer had no message id") }
    }

    private fun raw(mail: WrittenMail) = Base64.getUrlEncoder().withoutPadding().encodeToString(mail.bytes())

    private fun messageJson(raw: String?, threadId: String?): Map<String, String> = buildMap { raw?.let { put("raw", it) }; threadId?.let { put("threadId", it) } }

    // ---- drafts (#43): a draft's copy in the account's Drafts ------------------------------------------------------

    /** A draft in Gmail: its id, and the id of the message it holds now (a new one with each update). */
    data class GmailDraft(val id: String, val message: String)

    /** The message draft [id] holds now (drafts.get, minimal), or null when there is no such draft (404). [deadline]: as for [send]. */
    fun draftMessage(id: String, deadline: Long? = null): String? = try {
        request("GET", "/drafts/${enc(id)}${query("format" to "minimal", "fields" to "id,message(id)")}", GmailCall.DRAFTS_GET_MINIMAL, URGENT, deadline = deadline).path("message").path("id").asText(null)
    } catch (e: GmailException) {
        if (e.status == 404) null else throw e
    }

    /** The draft whose message carries the Message-ID header [messageId] (drafts.list with a search), if any. */
    fun findDraft(messageId: String): GmailDraft? {
        val q = query("q" to "rfc822msgid:${messageId.trim().removePrefix("<").removeSuffix(">")}", "maxResults" to "1")
        return get("/drafts$q", GmailCall.DRAFTS_LIST, URGENT).path("drafts").firstOrNull()?.let(::draftOf)
    }

    /** The draft holding message [message] (drafts.list, page by page; at most [pages] of 500), if any. */
    fun draftHolding(message: String, pages: Int = 10): GmailDraft? {
        var token: String? = null
        repeat(pages) {
            val n = get("/drafts${query("maxResults" to "500", "pageToken" to token)}", GmailCall.DRAFTS_LIST, URGENT)
            n.path("drafts").map(::draftOf).firstOrNull { it.message == message }?.let { return it }
            token = n.path("nextPageToken").asText(null) ?: return null
        }
        return null
    }

    /**
     * drafts.create of [mail] (uploaded, as [send]'s, over [UPLOAD_OVER]), in [threadId] when it answers a conversation. Not tried again once it
     * may have reached Gmail (a 5xx, a dropped connection: [SendUncertainException]); the caller finds it by Message-ID.
     */
    fun createDraft(mail: WrittenMail, threadId: String?): GmailDraft = draftOf(writeDraft("POST", "/drafts", GmailCall.DRAFTS_CREATE, null, mail, threadId))

    /** drafts.update of draft [id] with [mail]: the same draft, a new message. Made twice to no harm, so tried again, but for an upload cut off before its end. */
    fun updateDraft(id: String, mail: WrittenMail, threadId: String?): GmailDraft =
        draftOf(writeDraft("PUT", "/drafts/${enc(id)}", GmailCall.DRAFTS_UPDATE, id, mail, threadId, idempotent = true))

    private fun writeDraft(method: String, path: String, call: GmailCall, id: String?, mail: WrittenMail, threadId: String?, idempotent: Boolean = false): JsonNode {
        val upload = mail.takeIf { it.size > UPLOAD_OVER }
        // An upload has as long as a poor line takes with it, as a send has.
        val deadline = upload?.let { System.nanoTime() + (Duration.ofSeconds(60) + SendTime.forBytes(it.size)).toNanos() }
        return request(method, path, call, URGENT, body = draftBody(id, if (upload == null) raw(mail) else null, threadId), idempotent = idempotent, upload = upload, deadline = deadline)
    }

    /** drafts.delete of draft [id]; one gone already (404) is no error. */
    fun deleteDraft(id: String) {
        try {
            request("DELETE", "/drafts/${enc(id)}", GmailCall.DRAFTS_DELETE, URGENT, idempotent = true)
        } catch (e: GmailException) {
            if (e.status != 404) throw e
        }
    }

    /**
     * drafts.send of draft [id], as [mail] (the message as sending builds it): Gmail sends it and removes the draft
     * (Gmail's drafts guide, "Send drafts": a message supplied in the request is what is sent, not the stored copy). As
     * [send]: never tried again once it may have gone, and not after [deadline]. Gives the sent message's id; a
     * [GmailException] 404 when the draft is gone (nothing was sent).
     */
    fun sendDraft(id: String, mail: WrittenMail, threadId: String?, deadline: Long? = null): String {
        val upload = mail.takeIf { it.size > UPLOAD_OVER }
        val body = draftBody(id, if (upload == null) raw(mail) else null, threadId)
        val answer = try {
            request("POST", "/drafts/send", GmailCall.DRAFTS_SEND, URGENT, body = body, deadline = deadline, upload = upload)
        } catch (e: JsonProcessingException) {
            throw SendUncertainException("Gmail's answer couldn't be read")
        }
        return answer.path("id").asText().ifBlank { throw SendUncertainException("Gmail's answer had no message id") }
    }

    private fun draftBody(id: String?, raw: String?, threadId: String?): String = json.writeValueAsString(
        buildMap {
            id?.let { put("id", it) }
            put("message", messageJson(raw, threadId))
        },
    )

    private fun draftOf(n: JsonNode): GmailDraft {
        val id = n.path("id").asText()
        val message = n.path("message").path("id").asText()
        if (id.isBlank() || message.isBlank()) throw IOException("Gmail's answer had no draft")
        return GmailDraft(id, message)
    }

    /** One page of history from [startHistoryId]; throws [HistoryExpiredException] when Gmail no longer has it. */
    fun history(startHistoryId: String, pageToken: String?): HistoryPage {
        val q = query("startHistoryId" to startHistoryId, "maxResults" to "500", "pageToken" to pageToken)
        val n = try {
            get("/history$q", GmailCall.HISTORY_LIST, URGENT)
        } catch (e: GmailException) {
            if (e.status == 404) throw HistoryExpiredException()
            throw e
        }
        return parseHistory(n)
    }

    /**
     * Each message of a thread and its labels, as Gmail has them now (threads.get, minimal); null when it is gone.
     * Here and in the label changes below, [deadline] (System.nanoTime) is as for [send]: no try starts after it
     * ([SendTooSlowException]), so nothing is still being changed after the app has stopped waiting and put it back.
     */
    fun threadLabels(id: String, deadline: Long? = null, waited: Boolean = true): Map<String, Set<String>>? {
        val n = try {
            request("GET", "/threads/${enc(id)}${query("format" to "minimal", "fields" to "messages(id,labelIds)")}", GmailCall.THREADS_GET_MINIMAL, if (waited) URGENT else BACKGROUND, deadline = deadline)
        } catch (e: GmailException) {
            if (e.status == 404) return null
            throw e
        }
        return n.path("messages").associate { m -> m.path("id").asText() to m.path("labelIds").map { it.asText() }.toSet() }
    }

    /** Adds and removes labels on every message of a thread (threads.modify); with nobody [waited] for, behind whoever is. */
    fun modifyThread(id: String, add: Collection<String> = emptyList(), remove: Collection<String> = emptyList(), deadline: Long? = null, waited: Boolean = true) {
        labelWrite("/threads/${enc(id)}/modify", GmailCall.THREADS_MODIFY, add, remove, deadline, waited)
    }

    /** Adds and removes labels on one message (messages.modify): Mark as Unread and Flag act on the latest only. */
    fun modifyMessage(id: String, add: Collection<String> = emptyList(), remove: Collection<String> = emptyList(), deadline: Long? = null, waited: Boolean = true) {
        labelWrite("/messages/${enc(id)}/modify", GmailCall.MESSAGES_MODIFY, add, remove, deadline, waited)
    }

    /** Moves a thread to the Trash (threads.trash): Gmail empties it after 30 days, as it does any Trash. */
    fun trashThread(id: String, deadline: Long? = null) {
        request("POST", "/threads/${enc(id)}/trash", GmailCall.THREADS_TRASH, URGENT, body = "", deadline = deadline, idempotent = true)
    }

    /** Takes a thread out of the Trash (threads.untrash), back to the labels it had. */
    fun untrashThread(id: String, deadline: Long? = null) {
        request("POST", "/threads/${enc(id)}/untrash", GmailCall.THREADS_UNTRASH, URGENT, body = "", deadline = deadline, idempotent = true)
    }

    /** Moves one message to the Trash (messages.trash): for a thread split here ([org.liberationdata.mail.store.Splits]). */
    fun trashMessage(id: String, deadline: Long? = null) {
        request("POST", "/messages/${enc(id)}/trash", GmailCall.MESSAGES_TRASH, URGENT, body = "", deadline = deadline, idempotent = true)
    }

    /** Takes one message out of the Trash (messages.untrash). */
    fun untrashMessage(id: String, deadline: Long? = null) {
        request("POST", "/messages/${enc(id)}/untrash", GmailCall.MESSAGES_UNTRASH, URGENT, body = "", deadline = deadline, idempotent = true)
    }

    private fun labelWrite(path: String, call: GmailCall, add: Collection<String>, remove: Collection<String>, deadline: Long?, waited: Boolean) {
        if (add.isEmpty() && remove.isEmpty()) return
        val body = json.writeValueAsString(mapOf("addLabelIds" to add.toList(), "removeLabelIds" to remove.toList()))
        request("POST", path, call, if (waited) URGENT else BACKGROUND, body = body, deadline = deadline, idempotent = true)
    }

    private fun get(path: String, call: GmailCall, urgent: () -> Boolean = BACKGROUND): JsonNode = request("GET", path, call, urgent)

    /**
     * One call to Gmail. A GET, or an [idempotent] write (a label change), is retried on a dropped connection, a 429
     * or a 5xx; any other write (a send) is never retried once it may have reached Gmail.
     *
     * With [upload], the message itself goes to Gmail's upload address, after [body] (the JSON about it), in one
     * multipart/related request (uploadType=multipart: one request is one try, as any send), and it has until
     * [deadline], not a minute.
     *
     * With [putsOff], the caller tries again later by itself ([org.liberationdata.mail.sync.ContentFetcher]): while nobody
     * waits for it, few retries after a 5xx or a dropped connection. A rate limit is waited out as ever. [later]: it
     * lets the background's other calls go first, as [RateLimiter] says. [soon]: those few retries though someone waits, and
     * none once Gmail was too slow to answer, as the caller has another way.
     */
    private fun request(
        method: String, path: String, call: GmailCall, urgent: () -> Boolean, body: String? = null, deadline: Long? = null,
        idempotent: Boolean = false, upload: WrittenMail? = null, putsOff: Boolean = false, later: Boolean = false, soon: Boolean = false,
    ): JsonNode {
        require(method == "GET" || WRITES.any { it.matches("$method ${path.substringBefore('?')}") }) { "not a write this client makes: $method $path" }
        val write = method != "GET" && !idempotent
        // A write stops trying long before the app stops waiting for it (60 s): a send can't still go after the app
        // has said it may not have (Compose would show "check Sent", find nothing, and it would be sent twice), and a
        // label change isn't still pending after Mail has put it back and said it failed.
        val retries = if (method != "GET") MAX_WRITE_RETRIES else MAX_ATTEMPTS
        var attempt = 0
        var failures = 0
        var refreshed = false
        fun givesUp() = attempt > retries || (putsOff && failures > PUT_OFF_RETRIES && (soon || !urgent()))
        /** Waits to try again. One someone came to wait for meanwhile goes at once, and starts counting afresh. */
        fun again(why: String, nudge: Int? = null, asked: Long = 0) {
            if (backoff(attempt, why, deadline, nudge, if (putsOff && !urgent()) urgent else BACKGROUND, asked)) {
                attempt = 0
                failures = 0
            }
        }
        while (true) {
            val nudge = waits.nudges
            // Not after the deadline: the units would be taken for a call that is never made.
            if (!limiter.acquire(call.units, deadline, later, urgent)) throw SendTooSlowException()
            // The token before the time left: refreshing it (up to 30 s) mustn't let a send go after its deadline.
            val bearer = token.accessToken()
            val left = deadline?.let { Duration.ofNanos(it - System.nanoTime()) }
            if (left != null && left.toMillis() < 1) throw SendTooSlowException()
            val req = HttpRequest.newBuilder(URI.create(if (upload == null) base + path else "$uploadBase$path?uploadType=multipart"))
                .timeout(if (upload != null && left != null) left else minOf(answersWithin, left ?: answersWithin))
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "application/json")
                .apply {
                    when {
                        upload != null -> related(upload, body.orEmpty()).let { (type, publisher) -> header("Content-Type", type).method(method, publisher) }
                        body == null && method == "GET" -> GET()
                        // drafts.delete has no body.
                        body == null -> method(method, HttpRequest.BodyPublishers.noBody())
                        // threads.trash and untrash take an empty body, as Gmail's reference says.
                        body.isEmpty() -> method(method, HttpRequest.BodyPublishers.noBody())
                        else -> header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body))
                    }
                }
                .build()
            val res = try {
                http.send(req, HttpResponse.BodyHandlers.ofString())
            } catch (e: IOException) {
                // A file wasn't as it was recorded: the rest wasn't handed over, so Gmail never had a whole message.
                upload?.failure?.let { throw it }
                // No connection was made (this computer is offline, say): the request never left, so nothing was sent.
                if (write && (e is ConnectException || e is HttpConnectTimeoutException)) throw e
                // Nor is a draft's upload sent whole again at once: the uploader has its own waits.
                if (upload?.giveUp() == true) {
                    throw if (e is HttpTimeoutException) SendTooSlowException()
                    else NotSentException("Nothing was sent: the connection to Gmail was lost while the files were on their way. Try again in a moment.")
                }
                if (write) throw SendUncertainException("the connection to Gmail failed", e)
                if (silentSince == null) silentSince = System.currentTimeMillis()
                attempt++
                failures++
                if (givesUp() || (soon && e is HttpTimeoutException)) throw e
                again("network: ${e.javaClass.simpleName}", nudge)
                continue
            }
            silentSince = null
            val status = res.statusCode()
            when {
                status == 200 -> {
                    limiter.speedUp(urgent())
                    runCatching { res.headers().firstValue("Date").orElse(null)?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() } }
                        .getOrNull()?.let { gmailTime = it to clock() - it }
                    return json.readTree(res.body())
                }
                // drafts.delete answers 204, nothing in it.
                status == 204 -> {
                    limiter.speedUp(urgent())
                    return json.createObjectNode()
                }
                status == 401 && !refreshed -> { refreshed = true; token.accessToken(force = true) }
                write && status >= 500 -> throw SendUncertainException("Gmail answered HTTP $status")
                status == 429 || status >= 500 || (status == 403 && rateLimited(res.body())) -> {
                    attempt++
                    if (status >= 500) failures++
                    if (givesUp()) throw GmailException(status, "Gmail HTTP $status ${reason(res.body())} after $attempt attempts")
                    // A gateway's 502 or 504 slows the pace as before; only a rate limit is another's use of the quota.
                    val limited = status < 500
                    val asked = if (limited) retryAfter(res) else 0L
                    if (limited) refused(res.body(), asked) else if (status != 500 && status != 503) { limiter.slowDown(); explainOnce(res.body()) }
                    // Gmail asks for longer than the deadline leaves: no try could start, so the wait isn't sat out.
                    if (deadline != null && asked > 0 && System.nanoTime() + asked * 1_000_000 >= deadline) throw SendTooSlowException()
                    again("HTTP $status ${reason(res.body())}", asked = asked)
                }
                else -> throw GmailException(status, "Gmail HTTP $status: ${reason(res.body())}")
            }
        }
    }

    /** [base]'s upload address: the same path under /upload. */
    private val uploadBase = URI.create(base).let { "${it.scheme}://${it.rawAuthority}/upload${it.rawPath}" }

    /** An upload's request: its Content-Type, and its body, [about] (JSON) then [mail], read as it is sent. */
    private fun related(mail: WrittenMail, about: String): Pair<String, HttpRequest.BodyPublisher> {
        val boundary = "upload-" + UUID.randomUUID()
        val before = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$about\r\n--$boundary\r\nContent-Type: message/rfc822\r\n\r\n".toByteArray()
        val after = "\r\n--$boundary--\r\n".toByteArray()
        val publisher = HttpRequest.BodyPublishers.ofInputStream {
            SequenceInputStream(Collections.enumeration(listOf(ByteArrayInputStream(before), Ending(mail.open()), ByteArrayInputStream(after))))
        }
        // Its length said beforehand: a body that stops short is then a broken request, never a shorter message.
        return "multipart/related; boundary=\"$boundary\"" to HttpRequest.BodyPublishers.fromPublisher(publisher, before.size + mail.size + after.size)
    }

    /** [from], ending where it fails: the client takes the body for too short, and [WrittenMail.failure] says why. */
    private class Ending(private val from: InputStream) : InputStream() {
        override fun read(): Int = try { from.read() } catch (_: IOException) { -1 }
        override fun read(b: ByteArray, off: Int, len: Int): Int = try { from.read(b, off, len) } catch (_: IOException) { -1 }
        override fun close() = from.close()
    }

    /**
     * The background pauses briefly together (someone waiting goes on); this request then waits its own exponential
     * backoff (1 s, 2 s … 64 s, with jitter), or Gmail's [asked] if longer, before trying again, so one unlucky request
     * doesn't hold up the rest for long. A wait never goes past
     * the request's [deadline]: the next try then stops at once. With [nudge] ([nudges] as the try began), [retryNow]
     * ends the wait; and so does [urgent] coming to say that someone waits: true then.
     */
    private fun backoff(attempt: Int, why: String, deadline: Long?, nudge: Int?, urgent: () -> Boolean, asked: Long = 0): Boolean {
        val millis = maxOf(asked, minOf(64_000L, 1000L shl (attempt - 1)) + ThreadLocalRandom.current().nextLong(1000))
        if (attempt >= 3) log("Gmail $why: retrying in ${millis / 1000}s (attempt $attempt, rate ${limiter.rate.toInt()} units/s)")
        limiter.pause(1000, everyone = false)
        val wait = deadline?.let { minOf(millis, maxOf(0L, (it - System.nanoTime()) / 1_000_000)) } ?: millis
        return waits.await(wait, nudge, urgent)
    }

    @Volatile private var explained = false

    /**
     * A rate-limit answer: the background's pace is cut ([RateLimiter.refused]), held off for [asked] as well. Each cut
     * is logged with this Mail's own units in the last minute: well under Gmail's [GmailCall.UNITS_A_MINUTE], the
     * account's quota is being used elsewhere too (Mail on another computer, #186).
     */
    private fun refused(body: String, asked: Long) {
        explainOnce(body)
        if (!limiter.refused(asked)) return
        val own = limiter.lastMinute
        val whose = if (own < GmailCall.UNITS_A_MINUTE * 9 / 10) "of ${GmailCall.UNITS_A_MINUTE}: the account's quota is in use elsewhere too (another computer?)" else "near Gmail's ${GmailCall.UNITS_A_MINUTE}"
        log("Gmail refused at $own units of this Mail's in the last minute, $whose; the background slows to ${limiter.rate.toInt()} units/s")
    }

    /**
     * How long Gmail asks to be left alone, in millis (0 when it doesn't say): its Retry-After, in seconds or a date, or
     * the "Retry after <time>" its message may give for the user's rate, by Gmail's clock. Never more than [RETRY_AFTER_MOST].
     */
    private fun retryAfter(res: HttpResponse<String>): Long = retryAfter(res.headers().firstValue("Retry-After").orElse(null), res.body())

    /** As above, of a Retry-After header ([given], if any) and an answer's [body]. */
    internal fun retryAfter(given: String?, body: String): Long {
        val gmailNow = clock() - (gmailTime?.second ?: 0L)
        val header = given?.trim()
        // Capped before it is made millis, so a huge number of seconds can't overflow into none.
        val millis = header?.toLongOrNull()?.let { minOf(it, RETRY_AFTER_MOST / 1000) * 1000 }
            ?: header?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() - gmailNow }.getOrNull() }
            ?: runCatching {
                val msg = json.readTree(body).path("error").path("message").asText()
                RETRY_AFTER_TEXT.find(msg)?.let { java.time.Instant.parse(it.groupValues[1]).toEpochMilli() - gmailNow }
            }.getOrNull()
            ?: 0L
        return millis.coerceIn(0L, RETRY_AFTER_MOST)
    }

    /** Gmail's message for a rate-limit answer names which quota, once a run; numbers (a project's) are left out. */
    private fun explainOnce(body: String) {
        if (explained) return
        explained = true
        val msg = runCatching { json.readTree(body).path("error").path("message").asText() }.getOrDefault("")
        log("Gmail says: " + msg.replace(Regex("\\d{4,}"), "…").take(300))
    }

    private fun rateLimited(body: String): Boolean = reason(body).let { it == "rateLimitExceeded" || it == "userRateLimitExceeded" }

    private fun reason(body: String): String = runCatching {
        val e = json.readTree(body).path("error")
        e.path("errors").firstOrNull()?.path("reason")?.asText() ?: e.path("status").asText()
    }.getOrDefault("")

    companion object {
        const val MAX_ATTEMPTS = 8

        /**
         * The longest Retry-After waited for: a refusal of the per-minute quota asks for seconds; longer would be a
         * daily limit or a mistake, and the sync's own rounds then try again.
         */
        const val RETRY_AFTER_MOST = 120_000L

        /** Gmail's words for when the user's rate comes back, as its messages give them. */
        private val RETRY_AFTER_TEXT = Regex("""Retry after (\d{4}-\d\d-\d\dT[0-9:.]+Z)""")

        /** The tries again of a message or file nobody waits for, after a 5xx or a dropped connection: some 4 s, then the caller puts it off. */
        const val PUT_OFF_RETRIES = 2

        /**
         * A write's tries again when Gmail turns it away for the rate: its waits, about 1 s and 2 s, end well inside 60 s.
         * A longer Retry-After is waited for within a send's or a label change's deadline; one that runs past it ends the call at once, as too slow.
         */
        const val MAX_WRITE_RETRIES = 2

        /** [request]'s urgent: someone is waiting for it, or nobody is. */
        private val URGENT = { true }
        private val BACKGROUND = { false }

        /** The default pace: [DEFAULT_UNITS_PER_SECOND] without MAIL_GMAIL_UNITS. */
        internal const val UNITS_PER_SECOND = 85.0

        /**
         * Quota units a second, by Google's own costs ([GmailCall]). An account has 6,000 a minute: 85 a second is 5,100
         * of them, and with the 780 that [newLimiter]'s bucket holds no minute takes more than 5,880. MAIL_GMAIL_UNITS
         * changes it (a project with another limit; less, to leave the account room for another program of the project).
         */
        val DEFAULT_UNITS_PER_SECOND: Double = paceOf(System.getenv("MAIL_GMAIL_UNITS"))

        /** The pace MAIL_GMAIL_UNITS sets; what is no number of units from 1 up (0, say, at which nothing would ever go) is as if unset. */
        internal fun paceOf(set: String?): Double = set?.toDoubleOrNull()?.takeIf { it in 1.0..1e6 } ?: UNITS_PER_SECOND

        /** How many seconds' units the background leaves for someone waiting: 680 at 85 a second, 11 whole messages or 6 sends. */
        private const val KEPT_SECONDS = 8.0

        /** The least it leaves, whatever the pace: one background call (120 at most, a whole thread) may dip into it, and a reply's 140 units are there still. */
        private const val KEPT_LEAST = 260.0

        /** What the bucket holds beyond those, for the background to start with. */
        private const val BACKGROUND_BURST = 100.0

        /** The limiter of one account at [unitsPerSecond]. */
        internal fun newLimiter(
            unitsPerSecond: Double = DEFAULT_UNITS_PER_SECOND,
            nanoTime: () -> Long = System::nanoTime,
            sleep: (Long) -> Unit = { Thread.sleep(it) },
        ) = maxOf(unitsPerSecond * KEPT_SECONDS, KEPT_LEAST).let { kept -> RateLimiter(unitsPerSecond, burst = kept + BACKGROUND_BURST, kept = kept, nanoTime = nanoTime, sleep = sleep) }

        const val METADATA_HEADERS = "From,To,Cc,Reply-To,Subject,Date,Message-ID,In-Reply-To,References,Authentication-Results"

        /** The most messages [findSent] reads: about what its time (8 s) allows at the default rate, and then some. */
        const val SENT_MOST = 100

        /** Where the Message-ID a message was given may be: as reported by others, though not in Google's documents; or where it was put. */
        private val ORIGINAL_IDS = listOf("x-google-original-message-id", "message-id")
        private const val SENT_HEADERS = "${Outgoing.SEND_ID},X-Google-Original-Message-ID,Message-ID"

        /**
         * Every write this client may make, as "METHOD /path" patterns: a test fails on any other. An id is letters
         * and digits only, as Gmail's are, so no `.`, `..` or escape in one can make the path name another call.
         */
        val WRITES: List<Regex> = listOf(
            Regex("POST /messages/send"),
            // A draft's copy in the account's Drafts (#43): drafts.create, .update, .delete and .send. Gmail's draft
            // ids are letters, digits and `-` (r-123…).
            Regex("POST /drafts"),
            Regex("PUT /drafts/[A-Za-z0-9-]+"),
            Regex("DELETE /drafts/[A-Za-z0-9-]+"),
            Regex("POST /drafts/send"),
            Regex("POST /threads/[A-Za-z0-9]+/(modify|trash|untrash)"),
            Regex("POST /messages/[A-Za-z0-9]+/(modify|trash|untrash)"),
        )

        /** A message bigger than this goes by the upload address, which Gmail's guide is for past 5 MB. */
        const val UPLOAD_OVER = 5_000_000L

        private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8)

        /** `?a=1&b=2`; a value that is a comma list of headers becomes one parameter per header, as Gmail wants. */
        internal fun query(vararg params: Pair<String, String?>): String {
            val parts = params.filter { it.second != null }.flatMap { (k, v) ->
                if (k == "metadataHeaders") v!!.split(',').map { "$k=${enc(it)}" } else listOf("$k=${enc(v!!)}")
            }
            return if (parts.isEmpty()) "" else "?" + parts.joinToString("&")
        }

        fun parseMessage(n: JsonNode): GmailMessage {
            val headers = LinkedHashMap<String, String>()
            var authResults: String? = null
            var froms = 0
            for (h in n.path("payload").path("headers")) {
                val name = h.path("name").asText().lowercase()
                // Gmail gives headers in the message's order, so the first is the topmost: Gmail's own.
                if (name == "authentication-results") {
                    if (authResults == null) authResults = h.path("value").asText()
                    continue
                }
                if (name == "from") froms++
                // A repeated header (two To lines) is one list.
                headers.merge(name, h.path("value").asText()) { a, b -> "$a, $b" }
            }
            return GmailMessage(
                id = n.path("id").asText(),
                threadId = n.path("threadId").asText(),
                labelIds = n.path("labelIds").map { it.asText() },
                snippet = n.path("snippet").asText(null),
                internalDate = n.path("internalDate").asText(null)?.toLongOrNull(),
                sizeEstimate = n.path("sizeEstimate").takeIf { !it.isMissingNode }?.asLong(),
                mimeType = n.path("payload").path("mimeType").asText(null),
                headers = headers,
                authResults = authResults,
                oneFrom = froms == 1,
            )
        }

        fun parseHistory(n: JsonNode): HistoryPage {
            val changes = mutableListOf<HistoryChange>()
            for (record in n.path("history")) {
                fun msg(e: JsonNode) = e.path("message").let { it.path("id").asText() to it.path("threadId").asText() }
                for (e in record.path("messagesAdded")) msg(e).let { (id, t) -> changes += HistoryChange.Added(id, t) }
                for (e in record.path("messagesDeleted")) msg(e).let { (id, t) -> changes += HistoryChange.Deleted(id, t) }
                for (e in record.path("labelsAdded")) msg(e).let { (id, t) -> changes += HistoryChange.LabelsAdded(id, t, e.path("labelIds").map { it.asText() }.toSet()) }
                for (e in record.path("labelsRemoved")) msg(e).let { (id, t) -> changes += HistoryChange.LabelsRemoved(id, t, e.path("labelIds").map { it.asText() }.toSet()) }
            }
            return HistoryPage(changes, n.path("historyId").asText(), n.path("nextPageToken").asText(null))
        }
    }
}
