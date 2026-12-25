package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Flags
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import jakarta.mail.search.HeaderTerm
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPTransport
import org.liberationdata.mail.gmail.Address
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.FilesOf
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.NO_FILES
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.Recipients
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendTime
import org.liberationdata.mail.gmail.SendTooSlowException
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.WrittenMail
import org.liberationdata.mail.gmail.megabytes
import org.liberationdata.mail.gmail.message
import org.liberationdata.mail.gmail.recipients
import org.liberationdata.mail.html.HtmlSafety
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.SendNode
import java.io.ByteArrayInputStream
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Properties
import java.util.UUID
import kotlin.concurrent.withLock

/*
 * Sending from an IMAP account (Zoho Mail, iCloud Mail, any server): SMTP, then a copy in Sent.
 *
 * The message is the one Gmail's outbox sends ([Outgoing.written]): From with the account's name as set in Mail (an
 * IMAP account has no provider name for the person, so else the address alone), To and Cc, a reply's In-Reply-To and
 * References from the answered message as stored (or as it was, if it has been filed or deleted elsewhere since), and a Message-ID made from the send id. Those exact bytes go over
 * SMTP (Angus's transport, never Transport.send, which would rewrite the Message-ID) and, where the server doesn't
 * keep one itself, into Sent.
 *
 * Bcc (#254): its people are given to SMTP in the envelope (RCPT TO) with To's and Cc's, and the bytes that go over SMTP
 * have no Bcc header ([Outgoing.written], `bcc` false), so no one it goes to can read who else it went to. The copy Mail
 * puts in Sent is the same bytes with the Bcc header added, as Apple Mail and Thunderbird keep it: that copy is the
 * person's own. A copy the server filed itself is what went over SMTP, without it. An address whose domain went as DNS
 * has it ([SmtpAddress]) is as typed in Mail's copy too.
 *
 * The copy in Sent. Some servers file what is sent over SMTP in Sent themselves (Zoho Mail; Gmail's IMAP), others
 * don't (iCloud Mail; most others), and a server's habit can change. So it is looked for, never assumed: after the
 * send, Sent is searched for the message's Message-ID a few times over a few seconds ([sentChecks]: longer for Zoho,
 * which is known to file it, a short look for iCloud, which isn't). Found, the server kept it; not found, Mail APPENDs
 * the exact bytes it sent, marked \Seen. Either way the store gets that copy from Sent at once (its UID from
 * APPENDUID, or the search), so it shows in Sent and in its conversation before the outbox says it went. A server that
 * files its copy later than the last look leaves two copies in Sent; it is never left with none. The copy is made
 * while the send's time allows; past that, it carries on in the background, and the send is answered. Not made (Mail
 * stopped, or the connection went), it is made after a later sync round from the message, which is kept until then ([fileWaiting]).
 *
 * Files (#137) are read from the disk as the message is handed over, and again for its copy in Sent. A message over what
 * the server says it takes (SIZE, RFC 1870, asked anew with each connection) isn't handed over at all. One that stops
 * part way (a file not as it was, no time left, the connection gone) was never whole there, so it surely didn't go.
 *
 * The password is the account's app password (the same as IMAP), read from the keyring as the send connects. iCloud's
 * SMTP signs in with the whole address, whatever IMAP signs in with. A password the server turns down for good (5xx, as
 * 535) is said in words, and not tried again over SMTP until the account is signed in to again (a new run, a new outbox): servers lock
 * accounts that keep failing; Settings › Accounts shows the account as send-refused ([refused]). A sign-in put off for now (4xx, as 454) sent
 * nothing, and the next send tries again. Errors never carry the server's own words (they can quote what was sent) nor the
 * password; a reply code may be named.
 *
 * Which failures sent nothing: a connection or sign-in that failed, and a message or address the server turned down
 * (SMTP 4xx or 5xx) did not go, and may be sent again ([NotSentException], [SendRefusedException]). A connection lost
 * while the message was being handed over may have gone ([SendUncertainException]): [findSent] looks for it in Sent,
 * and [org.liberationdata.mail.gmail.OnceOutbox] never sends it blind.
 */

/** Sends as an IMAP account over its SMTP server, and keeps the copy in Sent. */
class ImapOutbox(
    private val connection: ImapConnection,
    private val store: MailStore,
    private val account: String,
    /** The name set in Mail for an address, if any. */
    private val nameFor: (String) -> String? = { null },
    private val log: (String) -> Unit = ::println,
    /** Asks the account's sync to run now: after a send, for mail it brings (a copy to oneself in the Inbox), or a password turned down. */
    private val syncSoon: () -> Unit = {},
    /** How long a send may take here, the copy in Sent included where it can: as Gmail's, inside the app's 60 s. */
    private val within: Duration = Duration.ofSeconds(45),
    private val connectTimeout: Duration = Duration.ofSeconds(15),
    /** For each step of the SMTP conversation: a server that doesn't answer in this is given up on. */
    private val stepTimeout: Duration = Duration.ofSeconds(15),
    /** The waits before each look in Sent for the server's own copy; null: by the service ([checksFor]). */
    private val sentChecks: List<Duration>? = null,
    /** Told as a message is about to go, when the server has taken it, and when its copy is in Sent. */
    private val outcomes: OnceOutbox.Outcomes = OnceOutbox.Outcomes(),
    private val filesOf: FilesOf = NO_FILES,
    /** How long a copy with files that couldn't be put in Sent waits for its next try, twice as long after each, a day at most: each can send all of it again. */
    private val copyAgain: Duration = Duration.ofMinutes(10),
    /** Gives the password SMTP signs in with: IMAP's, but for a GNOME account, where it can be another. */
    private val password: () -> String? = connection.password,
) : Outbox {
    private val settings get() = connection.settings
    private val service get() = Presets.label(settings)
    private val email = Ids.emailOf(account)

    /** A hash of the password the SMTP server last turned down, if it did. */
    @Volatile private var refusedPassword: Int? = null

    /** The SMTP server turned down the password Mail has: nothing is sent until the account is signed in to again. */
    val refused: Boolean get() = refusedPassword != null

    /** The most bytes a message may have, as the SMTP server last said (SIZE): 0, no limit; null, not known. */
    @Volatile private var takes: Long? = null

    private val port get() = settings.smtpPort ?: if (settings.smtpSecurity == Security.STARTTLS) 587 else 465

    /** [takes] less what base64 adds; asked now if it isn't known, without signing in. Null: no limit said, or no answer. */
    override fun filesLimit(account: String): Long? {
        if (takes == null) settings.smtpHost?.let { host ->
            val transport = session(host, port, signIn = false).getTransport(protocol) as SMTPTransport
            try {
                transport.connect(host, port, null, null)
                takes = sizeOf(transport)
            } catch (e: MessagingException) {
                log("$service: couldn't ask how large a message may be (${(e.cause ?: e).javaClass.simpleName})")
            } finally {
                runCatching { transport.close() }
            }
        }
        return takes?.takeIf { it > 0 }?.let(WrittenMail::filesWithin)
    }

    private fun sizeOf(transport: SMTPTransport): Long = transport.getExtensionParameter("SIZE")?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0

    override fun send(account: String, request: SendRequest): String = outcomes.handing(account, request) { sendNow(account, request) }

    private fun sendNow(account: String, request: SendRequest): String {
        val started = System.nanoTime()
        val recipients = request.recipients()
        val host = settings.smtpHost
            ?: throw SendRefusedException("Mail has no SMTP server for $email, so it can't send from it. Sign in to it again ${connection.signInPlace} and fill in its SMTP server.")
        val files = filesOf(request.attachments)
        val more = SendTime.forFiles(files)
        val deadline = started + (within + more).toNanos()
        // The server may look through the files before it answers.
        val answer = stepTimeout + more.dividedBy(4)
        val reply = request.inReplyTo?.let { id ->
            store.answered(account, id, request.draft?.let(store::draft))
                ?: throw SendRefusedException("The message this replies to isn't in this account.")
        }
        val message = request.message(
            from = from(request),
            recipients = recipients,
            inReplyTo = reply?.messageId,
            references = reply?.references.orEmpty(),
            // Always one, with or without a send id: the copy in Sent is found by it.
            messageId = messageIdFor(request.sendId ?: UUID.randomUUID().toString()),
            files = files,
        )
        // One time and one boundary for both: what goes over SMTP, without the Bcc header, and the copy for Sent, with it.
        val date = ZonedDateTime.now()
        val boundary = "mail-" + UUID.randomUUID()
        // As a server takes them ([SmtpAddress]), on the envelope and in the headers alike; the copy for Sent has them as typed.
        fun wire(all: List<Address>) = all.map { it.copy(email = SmtpAddress.of(it.email)) }
        val sent = message.copy(from = wire(listOf(message.from)).single(), to = wire(message.to), cc = wire(message.cc), bcc = wire(message.bcc))
        // The account's own too, the envelope's sender, where From is an alias.
        val everyone = listOf(message.from.email, email) + recipients.everyone.map { it.email }
        everyone.firstOrNull { !SmtpAddress.whole(it) }?.let {
            throw SendRefusedException("The address ${it.filterNot(Char::isISOControl)} has a character Mail can't send, so nothing was sent. Type it again.")
        }
        val beyondAscii = everyone.firstOrNull { SmtpAddress.needsUtf8(SmtpAddress.of(it)) }
        val mail = Outgoing.written(sent, date, boundary, bcc = false)
        // IMAP turned the password down already: SMTP, with the same one, would too.
        if (connection.refused) throw SendRefusedException(REFUSED.format(service, connection.signInPlace))
        val password = try {
            this.password()
        } catch (e: ImapSignInException) {
            // GNOME didn't give it just now: in words already.
            throw NotSentException("Nothing was sent: ${e.message}")
        } ?: throw SendRefusedException("Mail has no password for $email. Sign in to it again ${connection.signInPlace}.")
        if (refusedPassword == password.hashCode()) throw SendRefusedException(refusedWords())

        val session = session(host, port, answer)
        // Angus then gives the server its addresses in UTF-8, and asks for SMTPUTF8 (RFC 6531). Only for a message that needs
        // it, as not every server on its way takes it; and one that needs it goes only to a server that offers it (below, #595).
        if (beyondAscii != null) session.properties["mail.mime.allowutf8"] = "true"
        val mime = mime(session, mail)
        // The envelope: everyone it goes to, Bcc's people among them, each once. Not parsed: an address could change.
        val to = wire(recipients.everyone).distinctBy { it.email }.map { InternetAddress().apply { address = it.email } }.toTypedArray()
        val transport = session.getTransport(protocol) as SMTPTransport
        try {
            try {
                transport.connect(host, port, smtpUsername(), password)
            } catch (e: AuthenticationFailedException) {
                // Only a permanent refusal (5xx, as 535) says the password is wrong; a 4xx (454: try again later) is
                // the server's trouble, not this send's, and so is a connection lost meanwhile (Angus's code -1, or 0 when it
                // failed or the answer didn't come in time): nothing went, and the next send tries again. The exception's message is the server's own words, so the code is
                // read from the transport.
                val code = transport.lastReturnCode
                if (code <= 0) throw NotSentException("Nothing was sent: $service couldn't take Mail's sign-in just now. Try again in a moment.")
                if (code in 400..499) throw NotSentException("Nothing was sent: $service couldn't take Mail's sign-in just now (SMTP $code). Try again in a moment.")
                refusedPassword = password.hashCode()
                // The round then tells the window ([org.liberationdata.mail.accounts.AccountRun.state]).
                syncSoon()
                throw SendRefusedException(refusedWords())
            } catch (e: MessagingException) {
                log("$service: couldn't sign in to send (${(e.cause ?: e).javaClass.simpleName})")
                throw NotSentException("Nothing was sent: " + ImapConnection.explain(e, settings, host, port).message)
            }
            // Turned down before, and taken now: GNOME has a new one, with no new sign-in in Mail.
            if (refusedPassword != null) {
                refusedPassword = null
                syncSoon()
            }
            if (beyondAscii != null && !transport.supportsExtension("SMTPUTF8"))
                throw SendRefusedException("$service doesn't take the letters in the address $beyondAscii, so nothing was sent. Use another address, or send it another way.")
            takes = sizeOf(transport)
            takes?.takeIf { it > 0 && mail.size > it }?.let {
                val why = "The message is ${megabytes(mail.size)}${if (files.isEmpty()) "" else " with its files"}, and $service takes ${megabytes(it)} at most, so nothing was sent."
                throw SendRefusedException(if (files.isEmpty()) why else "$why Remove a file, or send it another way.")
            }
            // Said with the sender's address, so a server that has no room for it says so before it is handed over.
            if (mail.hasFiles && transport.supportsExtension("SIZE")) session.properties["mail.$protocol.mailextension"] = "SIZE=${mail.size}"
            // From here it may go: kept first, so a stop from now on is never taken for a message not sent.
            outcomes.leaving(account, request)
            // Too little time left to hand it over and hear back: it could go after the app has stopped waiting.
            if (System.nanoTime() > deadline - (stepTimeout.multipliedBy(2) + more).toNanos()) throw SendTooSlowException()
            try {
                (mime as? FilesMime)?.until = deadline - answer.toNanos()
                transport.sendMessage(mime, to)
            } catch (e: SendFailedException) {
                // Turned down before it was taken (an address, the sender, or the message at its end): it didn't go.
                // Only a 4xx or 5xx reply says so: a connection closed with no reply (Angus's code -1, also after the
                // message's end) may have sent it.
                val chain = generateSequence<Exception>(e) { (it as? MessagingException)?.nextException }.toList()
                val codes = chain.mapNotNull { (it as? SMTPSendFailedException)?.returnCode ?: (it as? SMTPAddressFailedException)?.returnCode } +
                    listOfNotNull(transport.lastReturnCode.takeIf { chain.none { c -> c is SMTPSendFailedException || c is SMTPAddressFailedException } })
                if (codes.isEmpty() || codes.any { it !in 400..599 }) {
                    stoppedShort(mail)
                    throw SendUncertainException("the connection to $service was lost while sending")
                }
                val bad = e.invalidAddresses.orEmpty().map { a -> ((a as? InternetAddress)?.address ?: a.toString()).let { given -> everyone.firstOrNull { SmtpAddress.of(it) == given } ?: given } }
                val code = codes.first()
                throw if (code == 552 && mail.hasFiles) SendRefusedException("$service turned the message down as too big (SMTP 552), so nothing was sent. Remove a file, or send it another way.")
                else if (bad.isNotEmpty()) SendRefusedException("$service wouldn't send to ${bad.joinToString(", ")}. Check the address; nothing was sent.")
                else NotSentException("$service turned the message down (SMTP $code), so nothing was sent. Try again later, or send it from $service itself.")
            } catch (e: MessagingException) {
                stoppedShort(mail)
                // The connection went while the message was being handed over: it may have gone.
                throw SendUncertainException("the connection to $service was lost while sending", e.cause ?: e)
            }
            outcomes.taken(account, request, filed = false)
            (mime as? FilesMime)?.until = null
        } finally {
            runCatching { transport.close() }
        }
        log("Sent a message from $email through $service")
        val copy = if (message.bcc.isEmpty() && sent == message) mime else mime(Session.getInstance(Properties()), Outgoing.written(message, date, boundary))
        return fileInSent(request, copy, message.messageId!!, minOf(deadline, System.nanoTime() + within.toNanos()))
    }

    /** A message with files that wasn't handed over to its end: the server never had it whole, so it surely didn't go. */
    private fun stoppedShort(mail: WrittenMail) {
        if (!mail.hasFiles) return
        mail.failure?.let { throw it }
        if (!mail.whole) throw NotSentException("Nothing was sent: the connection to $service was lost while the files were on their way. Try again in a moment.")
    }

    private fun mime(session: Session, mail: WrittenMail): MimeMessage = FilesMime.of(session, mail)

    /**
     * The id of the message sent with [sendId] from [account], if it is in Sent (the server's copy, or Mail's); else
     * null. For [org.liberationdata.mail.gmail.OnceOutbox], after a send whose answer was lost.
     */
    fun findSent(account: String, sendId: String): String? {
        val name = sentFolder() ?: return null
        return connection.folder(name) { f -> find(f, messageIdFor(sendId))?.let { ImapFolders.providerId(FolderRole.SENT, f.uidValidity, it) } }
    }

    /**
     * Puts the sent message in Sent unless the server did ([find] first, as [sentChecks] or [checksFor] say), and in the
     * store; gives its provider id there, or its Message-ID when that isn't known in time. Never throws: the message
     * went, and a copy that couldn't be kept is logged and left to [fileWaiting].
     */
    private fun fileInSent(request: SendRequest, mime: MimeMessage, messageId: String, deadline: Long): String {
        val filed = java.util.concurrent.atomic.AtomicReference<String?>()
        val work = Thread({
            try {
                filed.set(file(mime, messageId))
                outcomes.taken(account, request, filed.get())
            } catch (e: Exception) {
                request.sendId?.let { couldNotFile(SendNode.idOf(account, it), request.attachments) }
                log("$service: the copy of a sent message couldn't be kept in Sent (${e.javaClass.simpleName})")
            } finally {
                outcomes.stoppedFiling(account, request)
                syncSoon()
            }
        }, "sent copy $email").apply { isDaemon = true }
        work.start()
        work.join(maxOf(1, (deadline - System.nanoTime()) / 1_000_000))
        return filed.get() ?: messageId
    }

    /** The copies with files that couldn't be put in Sent, by their sends' ids: how often, and when last (System.nanoTime). */
    private val notFiled = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, Long>>()

    private fun couldNotFile(id: String, files: List<String>) {
        if (files.isNotEmpty()) notFiled.compute(id) { _, before -> (before?.first ?: 0) + 1 to System.nanoTime() }
    }

    /** Whether the copy of [sent] may be tried now ([copyAgain]). */
    private fun due(sent: SendNode): Boolean {
        val (times, last) = notFiled[sent.id] ?: return true
        return System.nanoTime() - last >= minOf(copyAgain.multipliedBy(1L shl minOf(times - 1, 10)), Duration.ofDays(1)).toNanos()
    }

    @Volatile private var filingWaiting: Thread? = null

    /** The last copy left unmade that was tried couldn't be, as Mail couldn't sign in: the server is away, or turned it down. */
    @Volatile private var noSignIn = false

    /**
     * Makes the copies in Sent that a stop, or a lost connection, left unmade: asked by the sync after a round
     * that worked. Each is looked for first, as after a send; not there, it is made from the message as it was sent,
     * kept for this ([MailStore.saveSend]). Never throws: one that can't be
     * made is tried again after the next round, for a week (one with files after longer: [copyAgain]). On a thread of its own, waited for
     * only [ASIDE], and not once [stop] says so: with files it can take minutes, and new mail doesn't wait for it.
     */
    fun fileWaiting(stop: () -> Boolean) {
        val work = startWaiting(stop, ::due) ?: return
        val until = System.nanoTime() + ASIDE.toNanos()
        while (work.isAlive && !stop() && System.nanoTime() < until) work.join(50)
    }

    /** A thread making the copies left unmade that are [due], or null: none is, or one is at it already. */
    @Synchronized
    private fun startWaiting(stop: () -> Boolean, due: (SendNode) -> Boolean): Thread? {
        if (filingWaiting?.isAlive == true) return null
        val waiting = runCatching { outcomes.toFile(account) }.getOrDefault(emptyList()).filter(due)
        if (waiting.isEmpty() || stop()) return null
        return Thread({ for (sent in waiting) if (stop()) break else fileNow(sent) }, "sent copies $email").apply { isDaemon = true }.also {
            filingWaiting = it
            it.start()
        }
    }

    /**
     * Before signing out, which forgets them (#571): every copy left unmade is made now, whenever it was last tried, and those
     * on their way, or of messages still being sent (#574), waited for, [millis] at most. What is left after is [OnceOutbox.Outcomes.notFiled]'s. Those not tried by then
     * still are, but not of a server Mail can't sign in to: signing out would wait for each in turn ([finish]). Never throws.
     */
    fun fileBefore(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        val tried = HashSet<String>()
        while (System.nanoTime() < until && !connection.ended) {
            val going = busy()
            // Each once. Beside one a send is still making, which can take all the time there is; that one too, should the send give up.
            val began = startWaiting({ connection.ended || (noSignIn && System.nanoTime() >= until) }) { tried.add(it.id) } != null
            // Looked at again: the sync may have begun on them just now. Waited for, then those it left are tried.
            if (!began && !going && !busy()) return
            Thread.sleep(20)
        }
    }

    /** Whether a copy is on its way to Sent, or about to be: the next of several, or that of a message still being sent (#574). */
    private fun busy() = outcomes.handing(account) > 0 || filing()

    private fun filing() = outcomes.isFiling(account) || filingWaiting?.isAlive == true

    /**
     * Waits, [millis] at most, for the copies on their way to Sent, before [ImapConnection.end]: cut off between looking
     * for it there and putting it there, the copy of a message from an account signed out of would never be made. [signedOut] of,
     * the messages still being sent are waited for too (#574); signed in to again they aren't, as their copies are made after a round then ([fileWaiting]).
     */
    fun finish(millis: Long, signedOut: Boolean = false) {
        val until = System.nanoTime() + millis * 1_000_000
        // One sent by the run before a sign-in again can't make its copy, its connection ended: made here once it has gone.
        if (signedOut && outcomes.handing(account) > 0) fileBefore(millis)
        while ((if (signedOut) busy() else filing()) && System.nanoTime() < until) Thread.sleep(20)
    }

    private fun fileNow(sent: SendNode) {
        // Made by the send itself, or by the run before a sign-in again, which is still at it.
        if (!outcomes.startFiling(sent)) return
        try {
            val draft = store.draft(sent.id)
            val request = SendRequest(
                to = draft?.to.orEmpty(), cc = draft?.cc, bcc = draft?.bcc, subject = draft?.subject.orEmpty(), text = HtmlSafety.text(draft?.html.orEmpty()), html = draft?.html.orEmpty(),
                inReplyTo = draft?.inReplyTo, sendId = sent.sendId, draft = sent.draft, fromAddress = draft?.fromAddress,
                attachments = draft?.attachments.orEmpty(),
                // As the invitation went (#569): the organiser's own has invite.ics too, an answer hasn't.
                calendar = sent.calendar, calendarMethod = sent.calendarMethod, calendarFile = sent.calendarMethod != null,
            )
            val id = if (draft == null || System.currentTimeMillis() - sent.at > GIVE_UP.toMillis()) {
                log("$service: the copy of a sent message can't be made, so it isn't in Sent unless the server put it there")
                null
            } else file(copy(request, sent, draft), messageIdFor(sent.sendId), listOf(Duration.ZERO))
            outcomes.taken(account, request, id, digest = sent.digest)
            notFiled.remove(sent.id)
            noSignIn = false
        } catch (e: Exception) {
            noSignIn = e is ImapSignInException
            couldNotFile(sent.id, sent.files.orEmpty())
            log("$service: the copy of a sent message couldn't be kept in Sent yet (${e.javaClass.simpleName})")
        } finally {
            outcomes.stoppedFiling(sent)
        }
    }

    /** The Message-ID of the message sent with [sendId], its domain as [SmtpAddress] has it: in ASCII where it can be. */
    private fun messageIdFor(sendId: String) = Outgoing.messageIdFor(sendId, SmtpAddress.of("mail@" + email.substringAfterLast('@')))

    /** Who [request] says it is from: the account, or an alias of its (#275). */
    private fun from(request: SendRequest): Address = (request.fromAddress ?: email).let { Address(it, nameFor(it)) }

    /** [request], as kept in [draft], as the message [sent] was: the same Message-ID, answering the same message, dated when it went. */
    private fun copy(request: SendRequest, sent: SendNode, draft: DraftNode): MimeMessage {
        val reply = request.inReplyTo?.let { store.answered(account, it, draft) }
        // Not [recipients], which refuses what may not go now: this went.
        val to = Recipients(Addresses.parse(request.to), Addresses.parse(request.cc.orEmpty()), Addresses.parse(request.bcc.orEmpty()))
        val message = request.message(from(request), to, reply?.messageId, reply?.references.orEmpty(), messageIdFor(sent.sendId), filesOf(request.attachments))
        val date = Instant.ofEpochMilli(sent.at).atZone(ZoneId.systemDefault())
        return mime(Session.getInstance(Properties()), Outgoing.written(message, date))
    }

    private fun file(mime: MimeMessage, messageId: String, checks: List<Duration> = sentChecks ?: checksFor(settings.service)): String? {
        val name = sentFolder() ?: run {
            log("$service has no Sent folder Mail can find, so the sent message's copy isn't kept there")
            return null
        }
        var uid: Long? = null
        for (wait in checks) {
            Thread.sleep(wait.toMillis())
            uid = connection.folder(name) { f -> find(f, messageId) }
            if (uid != null) break
        }
        // Not under the changes' lock: with files it can take minutes, and the account's changes and sync would wait for it.
        // A sync that sees it first keeps it as the message it is, under the same id.
        val id = uid ?: append(name, mime, messageId) ?: return null
        // Held as a change is, so the sync never compares Sent with the store halfway through.
        return connection.changing.withLock {
            try {
                connection.folder(name) { f ->
                    val fetched = ImapSync.fetchHeaders(f, FolderRole.SENT, f.uidValidity, listOf(id))
                    // Signed out of meanwhile, nothing of it is stored again.
                    store.alone { if (!connection.ended) store.saveFetched(account, fetched.map { Mapping.parse(account, it) }) }
                    fetched.firstOrNull()?.id
                }
            } finally {
                connection.changesMade.incrementAndGet()
            }
        }
    }

    /**
     * APPENDs [mime] to [name], \Seen: its UID from APPENDUID (UIDPLUS), else found by its Message-ID. One with files, which can
     * take minutes, on a connection of its own ([ImapConnection.upload]), so the account's reading never waits for it.
     */
    private fun append(name: String, mime: MimeMessage, messageId: String): Long? {
        mime.setFlags(Flags(Flags.Flag.SEEN), true)
        fun put(f: IMAPFolder) = f.appendUIDMessages(arrayOf(mime))?.firstOrNull()?.uid?.takeIf { it > 0 }
        val appended = if (mime is FilesMime) connection.upload(name, block = ::put) else connection.folder(name, ::put)
        return appended ?: connection.folder(name) { f -> find(f, messageId) }
    }

    /** The UID of the message in [f] (open) with [messageId], not marked \Deleted; the newest if several. */
    private fun find(f: IMAPFolder, messageId: String): Long? {
        val bare = messageId.trim().removePrefix("<").removeSuffix(">")
        // Servers match a HEADER search as a substring, so each hit's own Message-ID is checked.
        return f.search(HeaderTerm("Message-ID", bare))
            .filter { !it.isExpunged && !it.isSet(Flags.Flag.DELETED) }
            .filter { m -> m.getHeader("Message-ID")?.any { ImapSync.utf8(it).trim().removePrefix("<").removeSuffix(">").equals(bare, ignoreCase = true) } == true }
            .maxOfOrNull { f.getUID(it) }
    }

    /** The Sent folder: as the sync found it, else as the server lists it now. */
    private fun sentFolder(): String? = ImapFolders.named(connection, store, account, FolderRole.SENT)

    /** iCloud's SMTP signs in with the whole address, also where its IMAP takes the address's own part. */
    private fun smtpUsername() = if (settings.service == Presets.ICLOUD) email else settings.smtpUsername ?: settings.username

    private fun refusedWords() = when (settings.service) {
        Presets.ICLOUD -> "iCloud Mail turned down Mail's password for sending, so nothing was sent. Make a new app-specific password at account.apple.com (Sign-In and Security › App-Specific Passwords) and sign in to this account again ${connection.signInPlace}."
        Presets.ZOHO -> "Zoho Mail turned down Mail's password for sending, so nothing was sent. Check that SMTP access is allowed for your account in Zoho Mail, and if you made a new app password, sign in to this account again ${connection.signInPlace}."
        else -> "$service turned down Mail's username and password for sending, so nothing was sent. Check that the server allows sending with them, and sign in to this account again ${connection.signInPlace}."
    }

    private val protocol get() = if (settings.smtpSecurity == Security.SSL) "smtps" else "smtp"

    /** [step]: how long the server may take to answer. [signIn] false: for asking what it takes only ([filesLimit]). */
    private fun session(host: String, port: Int, step: Duration = stepTimeout, signIn: Boolean = true): Session {
        val p = Properties()
        val k = "mail.$protocol"
        p["mail.transport.protocol"] = protocol
        p["$k.host"] = host
        p["$k.port"] = port.toString()
        p["$k.auth"] = signIn.toString()
        // The envelope's sender: the account's own address, which it signs in as, whichever of its addresses is in From.
        p["$k.from"] = SmtpAddress.of(email)
        p["$k.connectiontimeout"] = connectTimeout.toMillis().toString()
        p["$k.timeout"] = step.toMillis().toString()
        p["$k.writetimeout"] = stepTimeout.toMillis().toString()
        when (settings.smtpSecurity) {
            Security.SSL -> p["$k.ssl.checkserveridentity"] = "true"
            Security.NONE -> {}
            // STARTTLS, and a server kept from before SMTP's security was: never the password in the clear.
            else -> {
                p["$k.starttls.enable"] = "true"
                p["$k.starttls.required"] = "true"
                p["$k.ssl.checkserveridentity"] = "true"
            }
        }
        return Session.getInstance(p)
    }

    companion object {
        /** How long a copy in Sent that can't be made is tried for. */
        private val GIVE_UP: Duration = Duration.ofDays(7)

        /** How long the sync waits for the copies left unmade ([fileWaiting]). */
        private val ASIDE: Duration = Duration.ofSeconds(10)

        const val REFUSED = "%s turned down Mail's password for this account, so nothing was sent. Sign in to it again %s with a new app password."

        /**
         * The waits before each look in Sent for the server's own copy: Zoho Mail files mail sent over SMTP in Sent
         * itself, so it is given 15 s; iCloud Mail doesn't, so one look after a second (in case that changes); any
         * other server 7 s.
         */
        fun checksFor(service: String): List<Duration> = when (service) {
            Presets.ZOHO -> listOf(1, 2, 4, 8)
            Presets.ICLOUD -> listOf(1)
            else -> listOf(1, 2, 4)
        }.map { Duration.ofSeconds(it.toLong()) }
    }
}
