package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.ai.Passages
import org.liberationdata.mail.contacts.AccountContacts
import org.liberationdata.mail.contacts.AddressBooks
import org.liberationdata.mail.contacts.Card
import org.liberationdata.mail.contacts.KeptBook
import org.liberationdata.mail.contacts.KeptCard
import org.liberationdata.mail.contacts.PhotoKeeper
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Parts
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.search.SearchIndex
import org.liberationdata.mail.search.SmartMailbox
import org.liberationdata.mail.search.SmartMailboxes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftCopyNode
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.DraftTombstoneNode
import org.liberationdata.mail.store.EventTryNode
import org.liberationdata.mail.store.FolderNode
import org.liberationdata.mail.store.InviteAnswerNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.OrganisedEventNode
import org.liberationdata.mail.store.OutgoingFiles
import org.liberationdata.mail.store.PictureNode
import org.liberationdata.mail.store.QuietMoved
import org.liberationdata.mail.store.QuietRule
import org.liberationdata.mail.store.QuietRules
import org.liberationdata.mail.store.SendNode
import org.liberationdata.mail.store.SummaryNode
import org.liberationdata.mail.store.WebPictureNode
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.summaries.Cite
import org.liberationdata.mail.summaries.OwnMessage
import org.liberationdata.mail.summaries.Sentence
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.io.path.deleteRecursively
import kotlin.io.path.isRegularFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Signing out erases the account's data from disk, not only from Mail's view: made-up mail comes in from a made-up Gmail
 * with words found nowhere else in its subjects, bodies, files, names and addresses, and once the account is signed out of
 * none of them is in any file under the data folder, read byte by byte: the stores, their logs (-wal, -shm), and every
 * other file. Looked at as a quit leaves them (Mail's quitting doesn't close the stores: the process ends), then again
 * once they are closed. The search index keeps its words in lower case, each after the part it shares with the word before
 * it, so the end of each is looked for too.
 */
class SignOutErasesTest {
    private val json = jacksonObjectMapper()
    private val dir: Path = Files.createTempDirectory("sign-out-erases-test")
    private val data: Path = dir.resolve("data").also(Files::createDirectories)
    private val threads = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { executor = threads }
    private val now = System.currentTimeMillis()

    /**
     * An account's words, each found nowhere else: no two begin with the same three letters, nor any word the test's mail
     * has besides, so the search index never keeps one as the end of another.
     */
    private class Words(
        val owner: String, val sender: String, val senderName: String, val written: String, val subject: String, val body: String,
        val fileName: String, val fileText: String, val bigFile: String, val summary: String, val quoted: String, val notes: String, val draft: String, val passage: String,
        /** What its mail calls the person both accounts have mail from. */
        val sharedName: String,
        /** Kept of it only where the other account's data meets it ([cross]): a summary of a conversation of both, an invitation, a contact, a file to send. */
        val spanning: String, val invite: String, val contact: String, val outgoing: String,
    ) {
        val all get() = listOf(owner, sender, senderName, written, subject, body, fileName, fileText, bigFile, summary, quoted, notes, draft, passage, sharedName)
        val cross get() = listOf(spanning, invite, contact, outgoing)
        val email get() = "$owner@example.com"
    }

    private val ada = Words(
        owner = "qajvorlund", sender = "zibwettlan", senderName = "xuplomarck", written = "vekdrossin", subject = "jormquastel", body = "wyxtrombal",
        fileName = "fizquandrel", fileText = "ghulvetrask", bigFile = "kribblonzet", summary = "yalmistrok", quoted = "gwezmontrul", notes = "plorvanduk", draft = "drumquivel", passage = "nebzorlath",
        sharedName = "osquabelt", spanning = "brimtolsek", invite = "glanvoshet", contact = "hepwintrol", outgoing = "kostrumvel",
    )
    private val bea = Words(
        // After the first's in the alphabet, so a conversation of both is named by the first's thread.
        owner = "tobstrevlin", sender = "huntzibrol", senderName = "ixmortlung", written = "unkvelostra", subject = "ezquarnith", body = "ryvoltashp",
        fileName = "taflunorki", fileText = "smivergolt", bigFile = "lepzondrik", summary = "corvathnil", quoted = "pnolgravisk", notes = "mipstrolve", draft = "bevunkrast", passage = "aklewtrozy",
        sharedName = "duvrelpisk", spanning = "ewtrimbol", invite = "fopselgurn", contact = "yuntrapelk", outgoing = "zovkleptar",
    )
    /** Someone both accounts have mail from, each calling them by a name of its own; one message of theirs came to both. */
    private val shared = "shared@example.org"

    private val accountsByEmail = mapOf(ada.email to ada, bea.email to bea)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        server.stop(0)
        threads.shutdownNow()
        dir.deleteRecursively()
    }

    /**
     * Six messages for each account: four received, from its own correspondent and from the shared one, and two it sent.
     * The shared one's first (m1) came to both: one Message-ID, so each account's first conversation is one of both.
     */
    private fun handle(ex: HttpExchange) {
        val path = ex.requestURI.path.removePrefix("/gmail")
        val parts = path.split('/').filter { it.isNotEmpty() }
        val email = ex.requestHeaders.getFirst("Authorization").removePrefix("Bearer ")
        val w = accountsByEmail.getValue(email)
        val full = "format=full" in ex.requestURI.query.orEmpty()
        fun headersOf(id: String): List<Pair<String, String>> {
            val n = id.drop(1).toInt()
            val from = when {
                n >= 4 -> "Owner Self <${w.email}>"
                n % 2 == 0 -> "${w.senderName} Correspondent <${w.sender}@example.net>"
                else -> "${w.sharedName} Shared <$shared>"
            }
            val to = if (n >= 4) "Written To <${w.written}@example.net>" else w.email
            val messageId = if (n == 1) "<both-$id@example.org>" else "<$id.${w.owner}@example.com>"
            return listOf("From" to from, "To" to to, "Subject" to "About ${w.subject} today", "Message-ID" to messageId)
        }
        fun whole(id: String) = mapOf("id" to id, "payload" to Parts.part("", "multipart/mixed", headers = headersOf(id).toMap(), parts = listOf(
            Parts.part("0", "text/html", data = "<p>Hello ${w.body} there</p>"),
            Parts.part("1", "text/plain", filename = "${w.fileName}.txt", data = "inside ${w.fileText} words"),
            Parts.part("2", "application/pdf", filename = "${w.bigFile}.pdf", attachmentId = "a2", size = 30),
        )))
        val body: Any = when {
            path == "/profile" -> mapOf("emailAddress" to email, "messagesTotal" to 6, "threadsTotal" to 2, "historyId" to "100")
            path == "/labels" -> mapOf("labels" to listOf(mapOf("id" to "INBOX", "name" to "INBOX", "type" to "system"), mapOf("id" to "SENT", "name" to "SENT", "type" to "system")))
            path == "/messages" -> mapOf("messages" to (0 until 6).map { mapOf("id" to "m$it", "threadId" to "t${it / 3}") })
            path == "/history" -> mapOf("historyId" to "100")
            parts.size == 4 -> mapOf("size" to 30, "data" to Parts.b64("%PDF ${w.bigFile} contents"))
            parts.size == 2 && parts[0] == "messages" && !full -> mapOf(
                "id" to parts[1], "threadId" to "t${parts[1].drop(1).toInt() / 3}",
                "labelIds" to listOf(if (parts[1].drop(1).toInt() >= 4) "SENT" else "INBOX"),
                "internalDate" to (now - parts[1].drop(1).toLong() * 1000).toString(),
                "payload" to mapOf("mimeType" to "multipart/mixed", "headers" to headersOf(parts[1]).map { (n, v) -> mapOf("name" to n, "value" to v) }),
            )
            parts.size == 2 && parts[0] == "threads" && full -> mapOf("messages" to (0 until 6).filter { "t${it / 3}" == parts[1] }.map { whole("m$it") })
            parts.size == 2 && parts[0] == "messages" -> whole(parts[1])
            else -> emptyMap<String, Any>()
        }
        val bytes = json.writeValueAsBytes(body)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    /** Mail as the service makes it, over [data]: the store, the search index, the AI's passages, the files, the settings. */
    private inner class Mail(log: (String) -> Unit = {}) : AutoCloseable {
        val store = MailStore(data.resolve("mail.db"))
        val index = SearchIndex(data.resolve("search.db"))
        val passages = Passages(data.resolve(Passages.FILE))
        val files = ContentFiles(data)
        val preferences = Preferences(data.resolve("preferences.json"))
        val quietMoved = QuietMoved(data.resolve(QuietMoved.FILE))
        val addressBooks = AddressBooks(data.resolve("contacts"))
        val outgoing = OutgoingFiles(store, data, freeSpace = { Long.MAX_VALUE })
        val list = AccountList(data.resolve("accounts.json"))
        val accounts = Accounts(
            store, MemorySecrets(), list, files, index,
            gmailFor = { GmailClient(OAuthToken(it), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${server.address.port}/gmail") },
            signIn = null, log = log, preferences = preferences, quietMoved = quietMoved, addressBooks = addressBooks,
            signedOut = { passages.forgetAccount(it) },
            // As the service does while the AI isn't loaded yet: they are erased as they are opened ([start]).
            erasePassages = { Passages.owe(data.resolve(Passages.FILE)) },
        )

        init {
            accounts.migrate(dir.resolve("none.json"))
        }

        /** Signs in to [w]'s account and waits for all its mail, bodies and files; then keeps a summary, a draft, a discarded draft and passages of it. */
        fun signIn(w: Words): String {
            val id = accounts.add(SignedIn(w.email, json.createObjectNode().put("token", w.email).put("refresh_token", "r").put("expiry", "2999-01-01T00:00:00Z").put("account", w.email))).id
            until("its mail comes: ${store.counts(id)}, ${store.contentCounts(id)}") {
                accounts.run(id)?.content?.wake()
                store.counts(id).fetched == 6L && store.contentCounts(id).let { it.bodies == 6L && it.files == 12L } && index.search(w.body, 100).size == 6
            }
            // Of its second conversation: its first may be one of both accounts.
            val thread = Ids.thread(id, "t1")
            val conversation = store.thread(thread)!!.conversationOf
            assertTrue(store.saveSummary(SummaryNode(conversation, conversation, id, thread, listOf(id), listOf("m0"), now, "They talk of ${w.summary}.", quoting(w.quoted), "Notes: ${w.notes}", "made-up", writtenAt = now)))
            store.saveDraftIfNewer(DraftNode(id = "kept-${w.owner}", rev = 1, account = id, kind = "new", route = "new", to = "${w.draft}@example.net", subject = "Re ${w.draft}", html = "<p>${w.draft}</p>", modifiedAt = 1))
            store.saveDraftIfNewer(DraftNode(id = "gone-${w.owner}", rev = 1, account = id, kind = "new", route = "new", html = "<p>${w.draft} again</p>", modifiedAt = 1))
            store.removeDraft("gone-${w.owner}", DraftTombstoneNode.DISCARDED, rev = 1)
            passages.keep(thread, listOf(OwnMessage("m0", "${w.senderName} Correspondent", now, "Words of ${w.passage} here")))
            return id
        }

        override fun close() {
            // None, with a list that can't be read.
            runCatching { accounts.ids() }.getOrDefault(emptyList()).forEach(addressBooks::stop)
            accounts.runs().forEach { it.stop() }
            passages.close()
            index.close()
            store.close()
        }
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 30_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { what }
            Thread.sleep(5)
        }
    }

    /** What a summary keeps of the words its one sentence rests on, [words] among them. */
    private fun quoting(words: String) = json.writeValueAsString(listOf(Sentence("They talk.", listOf(Cite("m0", "We talk of $words")))))

    /** Each of [w]'s words found in a file under [data], whole or its end, with the file: as `word in file`. */
    private fun found(w: Words): List<String> = found(w.all)

    private fun found(words: List<String>): List<String> {
        val files = Files.walk(data).use { s -> s.filter { it.isRegularFile() }.toList() }
        return files.flatMap { f ->
            val raw = Files.readAllBytes(f)
            // A body's HTML is kept gzipped: looked at unzipped too.
            val unzipped = if (raw.size > 2 && raw[0] == 0x1f.toByte() && raw[1] == 0x8b.toByte()) runCatching { GZIPInputStream(raw.inputStream()).use { it.readAllBytes() } }.getOrNull() else null
            val all = listOfNotNull(raw, unzipped)
            // In UTF-8 and UTF-16 (a SQLite file may keep its text in either).
            fun has(word: String) = listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE).any { cs -> all.any { contains(it, word.toByteArray(cs)) } }
            words.filter { word -> has(word) || has(word.drop(3)) }.map { "$it in ${data.relativize(f)}" }
        }
    }

    /**
     * Where in the store each of [words] is, whole or its end: as `Label.property` of the nodes that hold it. Read from the
     * store's file itself, with a connection of its own, so nothing the store would leave out of a read is missed.
     */
    private fun nodesWith(words: List<String>): Map<String, Set<String>> {
        val found = LinkedHashMap<String, MutableSet<String>>()
        DriverManager.getConnection("jdbc:sqlite:${data.resolve("mail.db")}").use { c ->
            val table = c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND sql LIKE '%labels%' AND sql LIKE '%props%'").use { it.next(); it.getString(1) }
            }
            c.createStatement().use { st ->
                st.executeQuery("SELECT labels, props FROM \"$table\"").use { rs ->
                    while (rs.next()) {
                        val label = json.readValue(rs.getString(1), List::class.java).joinToString(":")
                        val props = json.readValue(rs.getString(2), Map::class.java)
                        for ((key, value) in props) {
                            val text = json.writeValueAsString(value)
                            for (word in words) if (word in text || word.drop(3) in text) found.getOrPut(word) { HashSet() } += "$label.$key"
                        }
                    }
                }
            }
        }
        return found
    }

    /** The drafts not of [account], each as the store's file holds it: its id, and its properties' bytes there. */
    private fun draftRows(account: String): Map<String, String> = buildMap {
        DriverManager.getConnection("jdbc:sqlite:${data.resolve("mail.db")}").use { c ->
            val table = c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND sql LIKE '%labels%' AND sql LIKE '%props%'").use { it.next(); it.getString(1) }
            }
            c.createStatement().use { st ->
                st.executeQuery("SELECT labels, props FROM \"$table\"").use { rs ->
                    while (rs.next()) {
                        if (json.readValue(rs.getString(1), List::class.java) != listOf("Draft")) continue
                        val raw = rs.getString(2)
                        val props = json.readValue(raw, Map::class.java)
                        if (props["account"] != account) put(props["id"] as String, raw)
                    }
                }
            }
        }
    }

    private fun contains(hay: ByteArray, needle: ByteArray): Boolean {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    /** What is left of an account signed out of: how many people and discarded drafts the store knows, and its words found on the disk. */
    private data class Left(val people: Long, val tombstones: Long, val words: List<String>)

    private fun people(store: MailStore) = store.count("MATCH (p:Person) RETURN count(p)", emptyMap())
    private fun tombstones(store: MailStore) = store.count("MATCH (g:DraftTombstone) RETURN count(g)", emptyMap())

    @Test
    fun `signing out of the only account erases its data from disk, not only from Mail's view`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            val id = mail.signIn(ada)
            // The look finds them while they are there.
            assertEquals(ada.all.toSet(), found(ada).map { it.substringBefore(" in ") }.toSet(), "every word is somewhere before")
            // A draft of no account, opened from one of its drafts, then sent: its tombstone stays, so it can't be sent again.
            mail.store.saveDraftIfNewer(DraftNode(id = "loose", rev = 1, kind = "new", route = "new", html = "<p>Hello</p>", adopt = Ids.message(id, "m0"), modifiedAt = 1))
            mail.store.removeDraft("loose", DraftTombstoneNode.SENT)
            assertTrue(mail.accounts.remove(id))
            // Nobody's mail is left to name anyone, nor is a draft of it known but the one of no account, which forgets
            // the account's draft it was opened from; and none of its words is anywhere, as a quit leaves the files.
            assertEquals(Left(0, 1, emptyList()), Left(people(mail.store), tombstones(mail.store), found(ada)))
            assertEquals(DraftTombstoneNode.SENT to null, mail.store.draftTombstone("loose")!!.let { it.reason to it.adopt })
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }

    /** A contact of [w]'s, in an address book of its own: as a provider's would be read. */
    private fun contactsOf(w: Words) = object : AccountContacts {
        override val name = "made-up"
        override fun read(kept: Map<String, KeptBook>, stop: () -> Boolean, save: (Map<String, KeptBook>) -> Unit, photos: PhotoKeeper) =
            mapOf("book" to KeptBook(ctag = "1", cards = mapOf("card" to KeptCard("e1", Card(name = "${w.contact} Person", emails = listOf("${w.contact}@example.net"))))))
    }

    /**
     * Everywhere the data of [a] (signed in as [ada]) can come to be kept beside that of [b] ([bea]), as the inventory in
     * docs/ARCHITECTURE.md (Signing out) lists them, each with [ada]'s words: what is the other's own stays, and the
     * rest goes as [a] is signed out of ([CROSS_LEFT] says which of [ada]'s words stay, and where).
     */
    private fun Mail.meet(a: String, b: String) {
        val mA0 = Ids.message(a, "m0")
        val tA0 = Ids.thread(a, "t0")
        // The first's own kinds the mail doesn't make here: a sender's logos looked up, an IMAP folder, a version of a draft made elsewhere.
        store.savePicture(PictureNode("$a|${ada.sender}.example", a, "${ada.sender}.example", checkedAt = now, expiresAt = now))
        store.saveWebPicture(WebPictureNode("$a|w|${ada.sender}", a, "gravatar", "${ada.sender}@example.net", checkedAt = now, expiresAt = now))
        store.saveFolder(FolderNode("$a:f:box", a, "inbox", "${ada.subject} folder", 1))
        store.noteDraftVersion(a, Ids.message(a, "m2"), Ids.message(a, "m3"))
        // A file to send of each, on a draft of each.
        val fileA = outgoing.keep("${ada.outgoing}.txt", "words ${ada.outgoing} inside".byteInputStream())
        val fileB = outgoing.keep("${bea.outgoing}.txt", "words ${bea.outgoing} inside".byteInputStream())
        store.saveDraftIfNewer(DraftNode(id = "files-${ada.owner}", rev = 1, account = a, kind = "new", route = "new", html = "<p>Files</p>", attachments = listOf(fileA.id), modifiedAt = 1))
        // The other's reply to the first's message (From changed to the other's), quoting it, from the first's mailbox,
        // with a file of the message it answers still to be fetched: all of it the other's own, its links to the first's
        // mail too, which hold the first's address.
        store.saveDraftIfNewer(DraftNode(
            id = "reply-${bea.owner}", rev = 1, account = b, kind = "reply", route = "reply@${ada.email}:$tA0", threadId = tA0, inReplyTo = mA0,
            to = shared, subject = "Re: a word", html = "<p>${bea.draft} answers</p><blockquote>${ada.body}</blockquote>",
            attachments = listOf("received:$mA0:a:1", fileB.id), modifiedAt = 1,
        ))
        // Sent from the first, as far as is known, before From was changed: kept as the other's, naming the first (Outcomes.forget).
        store.saveSend(SendNode(SendNode.idOf(a, "send-moved"), a, "send-moved", SendNode.LEFT, draft = "reply-${bea.owner}", at = now, digest = "x"))
        // The other's draft opened from the first's Drafts, its copy there found gone and likely sent from its Sent; and
        // a copy in each account's Drafts.
        val mA2 = Ids.message(a, "m2")
        store.saveDraftIfNewer(DraftNode(
            id = "opened-${bea.owner}", rev = 1, account = b, kind = "new", route = "server-draft:$mA2", html = "<p>${bea.draft} opened</p>",
            adopt = mA2, adopted = DraftNode.TAKEN, changedTo = "m2-later", bccFrom = mA2, tookFiles = true, modifiedAt = 1,
        ))
        store.noteGone("opened-${bea.owner}", a, from = 1, at = 2)
        store.noteSentAs("opened-${bea.owner}", Ids.message(a, "m4"))
        store.saveDraftCopy(DraftCopyNode(DraftCopyNode.idOf("opened-${bea.owner}", a), "opened-${bea.owner}", a, messageId = "<copy.${ada.owner}@example.com>", serverId = "r-a", rev = 1))
        store.saveDraftCopy(DraftCopyNode(DraftCopyNode.idOf("opened-${bea.owner}", b), "opened-${bea.owner}", b, messageId = "<copy.${bea.owner}@example.com>", serverId = "r-b", rev = 1))
        // A draft of no account opened from the first's, and one of the other's opened from it, then discarded.
        store.saveDraftIfNewer(DraftNode(id = "loose-open", rev = 1, kind = "new", route = "server-draft:$mA0", html = "<p>Loose</p>", adopt = mA0, adopted = DraftNode.LEFT, modifiedAt = 1))
        store.saveDraftIfNewer(DraftNode(id = "dropped-${bea.owner}", rev = 1, account = b, kind = "new", route = "server-draft:$mA2", html = "<p>Dropped</p>", adopt = mA2, adopted = DraftNode.TAKEN, modifiedAt = 1))
        store.removeDraft("dropped-${bea.owner}", DraftTombstoneNode.DISCARDED, rev = 1)
        // A summary of the conversation of both, and one of the other's part of it.
        val both = store.thread(tA0)!!.conversationOf
        val tB0 = Ids.thread(b, "t0")
        assertEquals(both, store.thread(tB0)!!.conversationOf, "one conversation of both")
        assertTrue(store.saveSummary(SummaryNode(both, both, b, tB0, listOf(a, b), listOf("m0"), now, "Both of ${ada.spanning}.", quoting(ada.spanning), "Notes of ${ada.spanning}", "made-up", writtenAt = now)))
        assertTrue(store.saveSummary(SummaryNode("$b|$both", both, b, tB0, listOf(b), listOf("m0"), now, "Its part.", quoting("Its words"), "Notes", "made-up", writtenAt = now)))
        // Invitations between the two: each organised one, each answered the other's; and a try of the first's.
        val eventA = OrganisedEventNode.idOf(a, "uid-a@example.org")
        store.saveOrganisedEvent(OrganisedEventNode(eventA, a, "uid-a@example.org", 0, "BEGIN:VCALENDAR\r\nSUMMARY:${ada.invite}\r\nATTENDEE:mailto:${bea.email}\r\nEND:VCALENDAR", """[{"email":"${bea.email}"}]""", "send-a", now))
        store.saveEventTry(EventTryNode(EventTryNode.idOf(eventA, 1), eventA, a, 1, "press-a", "send-a2", """{"about":"${ada.invite}"}""", "{}"))
        store.saveInviteAnswer(InviteAnswerNode(InviteAnswerNode.idOf(a, "uid-b@example.org", null), a, "uid-b@example.org", null, 0, "accepted", mA0, now))
        store.saveOrganisedEvent(OrganisedEventNode(OrganisedEventNode.idOf(b, "uid-b@example.org"), b, "uid-b@example.org", 0, "BEGIN:VCALENDAR\r\nSUMMARY:${bea.invite}\r\nATTENDEE:mailto:${ada.email}\r\nEND:VCALENDAR", """[{"email":"${ada.email}"}]""", "send-b", now))
        store.saveInviteAnswer(InviteAnswerNode(InviteAnswerNode.idOf(b, "uid-a@example.org", null), b, "uid-a@example.org", null, 0, "accepted", Ids.message(b, "m0"), now))
        // A rule over Quiet naming the first's correspondent, what it moved in each, and a smart mailbox of the first's words: the person's own.
        QuietRules(data.resolve(QuietRules.FILE)).put(0, listOf(QuietRule("rule", "${ada.sender}@example.net", madeAt = now)))
        quietMoved.note(a, tA0, mA0, Did(mA0, "m0", added = setOf("INBOX")))
        quietMoved.note(b, tB0, Ids.message(b, "m0"), Did(Ids.message(b, "m0"), "m0", added = setOf("INBOX")))
        SmartMailboxes(data.resolve(SmartMailboxes.FILE)).put(0, listOf(SmartMailbox("box", "Box", ada.subject)))
        // Each one's contacts, and what the settings say of each.
        for ((id, w) in listOf(a to ada, b to bea)) addressBooks.start(id, contactsOf(w))
        until("their contacts are kept") { Files.isDirectory(data.resolve("contacts")) && Files.list(data.resolve("contacts")).use { l -> l.filter { it.toString().endsWith(".json") }.count() } == 2L }
        preferences.update { it.copy(contactsOff = setOf(a, b), aliasesRead = setOf(a, b)) }
    }

    @Test
    fun `signing out of one account erases its data from disk, and another's stays`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            // The other first: what the first's mail calls the person both have mail from is the name kept then.
            val b = mail.signIn(bea)
            val a = mail.signIn(ada)
            mail.meet(a, b)
            assertEquals("${ada.sharedName} Shared", mail.store.people(listOf(shared)).values.single().name)
            val words = ada.all + ada.cross
            assertEquals(words.toSet(), found(words).map { it.substringBefore(" in ") }.toSet(), "every word is somewhere before")
            assertEquals(emptySet(), filesIn(data) - KNOWN_FILES - TRANSIENT_FILES, "every file under the data folder is named by the inventory")
            val peopleOfBea = 4L
            val drafts = draftRows(a)
            assertEquals(setOf("kept-${bea.owner}", "reply-${bea.owner}", "opened-${bea.owner}", "loose-open"), drafts.keys)
            assertTrue(mail.accounts.remove(a))
            // The shared person stays, named by the other's mail, as do its owner, its correspondent and the one it wrote
            // to; the other's discarded draft is still known; and none of the first's words is anywhere, as a quit leaves
            // the files, but those that are the other's own, or the person's, each where it is said to be.
            assertEquals(CROSS_LEFT.nodes(ada), nodesWith(words))
            assertEquals(Left(peopleOfBea, 2, CROSS_LEFT.files(ada)), Left(people(mail.store), tombstones(mail.store), found(words).sorted()))
            assertEquals("${bea.sharedName} Shared", mail.store.people(listOf(shared)).values.single().name, "as the other's mail calls them")
            assertEquals(6, mail.index.search(bea.body, 100).size)
            assertEquals(1, mail.passages.search(bea.passage, 10).size)
            assertTrue(mail.store.summary(mail.store.thread(Ids.thread(b, "t1"))!!.conversationOf) != null)
            // Its first conversation keeps its id, the first's thread, its own (its reply names it so: Compose finds it by
            // that), though the summary of its part of it goes;
            // its drafts, and the one of no account, are as they were, byte for byte; and the address the message may have
            // gone from stays. What a tombstone of its own noted of the first's Drafts goes.
            assertEquals(Ids.thread(a, "t0"), mail.store.thread(Ids.thread(b, "t0"))!!.conversationOf)
            assertNull(mail.store.summary("$b|${Ids.thread(a, "t0")}"))
            assertEquals(drafts, draftRows(a))
            assertEquals(a, mail.store.sends("send-moved").single().wentFrom)
            assertNull(mail.store.draftTombstone("dropped-${bea.owner}")!!.adopt)
            assertNotNull(mail.quietMoved.of(Ids.message(b, "m0")))
            assertEquals(setOf(b), mail.preferences.get().contactsOff)
            assertEquals(setOf(b), mail.preferences.get().aliasesRead)
            assertEquals(bea.all.toSet() + bea.invite + bea.contact + bea.outgoing, found(bea.all + bea.cross).map { it.substringBefore(" in ") }.toSet(), "the other's words are all still there")
        }
        assertEquals(CROSS_LEFT.files(ada), found(ada.all + ada.cross).sorted(), "once the stores are closed")
    }

    /** The node types the store and the AI's passages keep: each is in the inventory, which says what signing out does with it. */
    @Test
    fun `every kind of node kept is named by the inventory`() {
        val main = Path.of("src/main/kotlin")
        val sources = Files.walk(main).use { s -> s.filter { it.toString().endsWith(".kt") }.toList() }.map(Files::readString)
        val labels = sources.flatMap { f -> Regex("""@NodeFragment\(labels = \["(\w+)"]""").findAll(f).map { it.groupValues[1] }.toList() }
        // One written otherwise (more labels, another form) would be missed by the look above: it fails here instead.
        assertEquals(sources.sumOf { f -> Regex("""@NodeFragment\b""").findAll(f).count() }, labels.size, "a @NodeFragment the look above can't read")
        assertEquals(KNOWN_NODES, labels.toSet())
        // And each file beside the store that a name in the code makes.
        val named = Files.walk(main).use { s -> s.filter { it.toString().endsWith(".kt") }.toList() }
            .flatMap { f -> Regex("""const val (?:FILE|BODIES|FILES|PICTURES|OUTGOING|SIGNING_OUT|ERASING|LEFT_IN_KEYRING) = "([^"]+)"|dataDir\.resolve\("([^"]+)"\)""").findAll(Files.readString(f)).map { it.groupValues[1].ifEmpty { it.groupValues[2] } }.toList() }.toSet()
        assertEquals(emptySet(), named.filterNot { it in KNOWN_FILES || "$it/" in KNOWN_FILES || it in TRANSIENT_FILES }.toSet(), "a file the inventory doesn't name")
    }

    /**
     * Rows moved between pages before they are deleted (pages split as mail comes, rows change size as it is changed) leave
     * copies in the unused part of pages still used, which deleting never overwrites, however SQLite is set to delete: so
     * the store is written again whole as it is erased.
     */
    @Test
    fun `rows moved within the store before they are deleted leave no copy once it is erased`() {
        MailStore(data.resolve("mail.db")).use { store ->
            val rnd = Random(1)
            for (batch in (0 until 3000).chunked(50)) {
                val rows = batch.map { i -> mapOf("id" to "b$i", "a" to if (i % 3 == 0) "gone" else "stays", "t" to (if (i % 3 == 0) "${ada.body} " else "kept ").repeat(rnd.nextInt(5, 60))) }
                store.execForTest("UNWIND \$rows AS r CREATE (b:Body {id: r.id, account: r.a, text: r.t})", mapOf("rows" to rows))
            }
            for (i in 1 until 3000 step 7) store.execForTest("MATCH (b:Body {id: \$id}) SET b.text = \$t", mapOf("id" to "b$i", "t" to "y".repeat(rnd.nextInt(1, 300))))
            store.execForTest("MATCH (b:Body) WHERE b.account = 'gone' DETACH DELETE b")
            DriverManager.getConnection("jdbc:sqlite:${data.resolve("mail.db")}").use { c -> c.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }
            assertTrue(found(listOf(ada.body)).isNotEmpty(), "deleted, copies of them are still in the file")
            assertTrue(store.erase())
            assertEquals(emptyList(), found(listOf(ada.body)))
        }
    }

    @Test
    fun `an erase kept from being over, by reads going on then Mail stopping, is over at the next start`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        // Mail stopped: never closed, as a process that ends doesn't close its stores.
        val stopped = Mail()
        try {
            val id = stopped.signIn(ada)
            // A read of each store going on through the sign-out keeps their logs from being cut.
            val reads = listOf("mail.db", "search.db", Passages.FILE).map { name ->
                DriverManager.getConnection("jdbc:sqlite:${data.resolve(name)}").apply {
                    autoCommit = false
                    createStatement().use { st -> st.executeQuery("SELECT count(*) FROM sqlite_master").use { it.next() } }
                }
            }
            try {
                assertTrue(stopped.accounts.remove(id))
            } finally {
                reads.forEach { it.close() }
            }
            Mail().use { next ->
                // As Mail starts again: the erase left is done, and the AI's passages finish theirs as they are opened.
                next.accounts.eraseLeft()
                next.passages.keepAccounts(next.accounts.kept())
                assertEquals(emptyList(), found(ada))
            }
        } finally {
            stopped.close()
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }

    /**
     * Signs out of [a] (signed in as [w]) as Mail 0.1.8 and earlier did: its messages with their files and words, then its
     * other nodes (those kinds 0.1.8 deleted), its summaries, its words, its place in the list and its passages, each
     * deleted, and nothing erased from the disk. The people only its mail named, its tombstones, what the others' noted of
     * it, and a summary of the other's part of a conversation named by its thread stay. Not [index]: its words stay in the
     * search index too, as one of 0.1.8's writes there that failed left them.
     */
    private fun Mail.signOutAsBefore(a: String, index: Boolean = true) {
        accounts.run(a)?.stop(signedOut = true)
        store.removeMessages(a, named = {}) { ids, paths -> files.deleteEach(paths); if (index) this.index.removeMessages(ids) }
        for (label in KINDS_BEFORE) store.execForTest("MATCH (n:$label) WHERE n.account = \$a DETACH DELETE n", mapOf("a" to a))
        store.execForTest("MATCH (n:Account {id: \$a}) DETACH DELETE n", mapOf("a" to a))
        store.execForTest("MATCH (s:Summary) WHERE s.account = \$a DETACH DELETE s", mapOf("a" to a))
        if (index) this.index.removeAccount(a)
        list.update { now -> now.filterNot { it.id == a } }
        preferences.update { it.copy(contactsOff = it.contactsOff - a, aliasesRead = it.aliasesRead - a) }
        passages.forget(Ids.thread(a, "t1"))
        // Its store had no mark that this was done: a store made now has it from the first.
        store.execForTest("MATCH (k:LeftoversErased) DETACH DELETE k")
    }

    /**
     * As the service starts: a sign-out's erase left over is done, and, after the start's other work, what an earlier Mail
     * left of accounts signed out of is erased; then the AI's passages are opened.
     */
    private fun Mail.start() {
        accounts.eraseLeft()
        accounts.eraseLeftovers()
        passages.keepAccounts(accounts.ids())
    }

    @Test
    fun `what an earlier Mail left of its only account signed out of is erased once, at the next start`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            val id = mail.signIn(ada)
            mail.store.saveDraftIfNewer(DraftNode(id = "loose", rev = 1, kind = "new", route = "new", html = "<p>Hello</p>", adopt = Ids.message(id, "m0"), modifiedAt = 1))
            mail.store.removeDraft("loose", DraftTombstoneNode.SENT)
            mail.signOutAsBefore(id)
            assertTrue(people(mail.store) > 0 && tombstones(mail.store) == 2L && found(ada).isNotEmpty(), "as Mail 0.1.8 left it")
        }
        val said = ArrayList<String>()
        Mail(log = { synchronized(said) { said += it } }).use { mail ->
            mail.start()
            // As a sign-out now leaves it: nobody, the sent draft's tombstone of no account, without the draft it was opened from.
            assertEquals(Left(0, 1, emptyList()), Left(people(mail.store), tombstones(mail.store), found(ada)))
            assertNull(mail.store.draftTombstone("loose")!!.adopt)
            assertEquals(emptySet(), filesIn(data).filter { it in TRANSIENT_FILES }.toSet(), "nothing left to do")
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
        assertTrue(said.none { "@" in it || ada.owner in it }, "said by kind only: $said")
        // Done once: a tombstone of an account long gone, written now, is the next start's to leave.
        MailStore(data.resolve("mail.db")).use { store ->
            store.saveDraftIfNewer(DraftNode(id = "later", rev = 1, account = id(ada), kind = "new", route = "new", html = "<p>Later</p>", modifiedAt = 1))
            store.removeDraft("later", DraftTombstoneNode.DISCARDED, rev = 1)
        }
        val again = ArrayList<String>()
        Mail(log = { synchronized(again) { again += it } }).use { mail ->
            mail.start()
            assertNotNull(mail.store.draftTombstone("later"))
            assertEquals(emptySet(), filesIn(data).filter { it in TRANSIENT_FILES }.toSet())
        }
        assertEquals(emptyList(), again)
    }

    @Test
    fun `what an earlier Mail left of one of two accounts signed out of is erased once, and the other's stays`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            val b = mail.signIn(bea)
            val a = mail.signIn(ada)
            val both = mail.store.thread(Ids.thread(a, "t0"))!!.conversationOf
            val tB0 = Ids.thread(b, "t0")
            // A summary of the other's part of the conversation of both, named by the first's thread.
            assertTrue(mail.store.saveSummary(SummaryNode("$b|$both", both, b, tB0, listOf(b), listOf("m0"), now, "Its part.", quoting("Its words"), "Notes", "made-up", writtenAt = now)))
            // A draft of the first's, sent; and one of the other's, opened from the first's Drafts, discarded.
            mail.store.saveDraftIfNewer(DraftNode(id = "sent-of-first", rev = 1, account = a, kind = "new", route = "new", html = "<p>Sent</p>", modifiedAt = 1))
            mail.store.removeDraft("sent-of-first", DraftTombstoneNode.SENT)
            val mA2 = Ids.message(a, "m2")
            mail.store.saveDraftIfNewer(DraftNode(id = "dropped-${bea.owner}", rev = 1, account = b, kind = "new", route = "server-draft:$mA2", html = "<p>Dropped</p>", adopt = mA2, adopted = DraftNode.TAKEN, modifiedAt = 1))
            mail.store.removeDraft("dropped-${bea.owner}", DraftTombstoneNode.DISCARDED, rev = 1)
            mail.signOutAsBefore(a)
            assertEquals("${ada.sharedName} Shared", mail.store.people(listOf(shared)).values.single().name, "as Mail 0.1.8 left it")
            assertTrue(people(mail.store) > 4 && tombstones(mail.store) == 4L && found(ada).isNotEmpty(), "as Mail 0.1.8 left it")
        }
        Mail().use { mail ->
            mail.start()
            val b = id(bea)
            // As a sign-out now leaves it: the other's people, named as its mail names them; its tombstones, and the first's
            // sent one without its account; none of the first's words, but its address in the conversation id of the
            // other's thread, its own.
            assertEquals("${bea.sharedName} Shared", mail.store.people(listOf(shared)).values.single().name)
            assertEquals(Left(4, 3, listOf("${ada.owner} in mail.db")), Left(people(mail.store), tombstones(mail.store), found(ada).sorted()))
            assertEquals(mapOf(ada.owner to setOf("Thread.conversation")), nodesWith(ada.all))
            assertNull(mail.store.draftTombstone("dropped-${bea.owner}")!!.adopt)
            assertEquals(DraftTombstoneNode.SENT to null, mail.store.draftTombstone("sent-of-first")!!.let { it.reason to it.account })
            assertNull(mail.store.draftTombstone("gone-${ada.owner}"))
            assertNotNull(mail.store.draftTombstone("gone-${bea.owner}"))
            assertNull(mail.store.summary("$b|${Ids.thread(id(ada), "t0")}"))
            assertTrue(mail.store.summary(mail.store.thread(Ids.thread(b, "t1"))!!.conversationOf) != null)
            assertEquals(Ids.thread(id(ada), "t0"), mail.store.thread(Ids.thread(b, "t0"))!!.conversationOf)
            assertEquals(6, mail.index.search(bea.body, 100).size)
            assertEquals(1, mail.passages.search(bea.passage, 10).size)
            assertEquals(emptySet(), filesIn(data).filter { it in TRANSIENT_FILES }.toSet())
        }
        assertEquals(listOf("${ada.owner} in mail.db"), found(ada).sorted(), "once the stores are closed")
    }

    @Test
    fun `a new store has nothing an earlier Mail left, and is marked so as it is made`() {
        val said = ArrayList<String>()
        Mail(log = { synchronized(said) { said += it } }).use { mail ->
            // Of an account no longer here, as if left: a new store is never looked at for those.
            mail.store.saveDraftIfNewer(DraftNode(id = "later", rev = 1, account = id(ada), kind = "new", route = "new", html = "<p>Later</p>", modifiedAt = 1))
            mail.store.removeDraft("later", DraftTombstoneNode.DISCARDED, rev = 1)
            mail.start()
            assertNotNull(mail.store.draftTombstone("later"))
            assertEquals(emptySet(), filesIn(data).filter { it in TRANSIENT_FILES }.toSet())
        }
        assertEquals(emptyList(), said)
    }

    @Test
    fun `while the list of accounts can't be read, what an earlier Mail left stays and the store stays unmarked`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        val listFile = data.resolve("accounts.json")
        val kept = Mail().use { mail ->
            mail.signIn(bea)
            mail.signOutAsBefore(mail.signIn(ada))
            people(mail.store) to tombstones(mail.store)
        }
        val words = found(ada).map { it.substringBefore(" in ") }.toSet()
        val listed = Files.readAllBytes(listFile)
        // Damaged, or cut to nothing. One not there is made from the store's accounts as Mail starts ([Accounts.migrate]).
        for (list in listOf("[{\"email\": ".toByteArray(), ByteArray(0))) {
            Files.write(listFile, list)
            Mail().use { mail ->
                mail.accounts.eraseLeftovers()
                assertEquals(kept, people(mail.store) to tombstones(mail.store), "nothing done")
                assertEquals(false, mail.store.leftoversErased())
                assertEquals(emptySet(), filesIn(data).filter { it in TRANSIENT_FILES }.toSet(), "nothing owed")
            }
            assertEquals(words, found(ada).map { it.substringBefore(" in ") }.toSet(), "nothing erased")
        }
        Files.write(listFile, listed)
        Mail().use { mail ->
            mail.accounts.eraseLeftovers()
            assertEquals(true, mail.store.leftoversErased(), "done once the list can be read")
            assertEquals(6, mail.index.search(bea.body, 100).size)
        }
    }

    @Test
    fun `with the list of accounts empty, an account still in the store keeps its data`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        val listFile = data.resolve("accounts.json")
        Mail().use { mail ->
            mail.signIn(bea)
            mail.signOutAsBefore(mail.signIn(ada))
        }
        Files.writeString(listFile, "[]")
        Mail().use { mail ->
            mail.accounts.eraseLeftovers()
            val b = id(bea)
            assertEquals(6L, mail.store.counts(b).fetched)
            assertEquals(6, mail.index.search(bea.body, 100).size)
            assertNotNull(mail.store.draftTombstone("gone-${bea.owner}"))
            assertTrue(mail.store.summary(mail.store.thread(Ids.thread(b, "t1"))!!.conversationOf) != null)
            assertNull(mail.store.draftTombstone("gone-${ada.owner}"), "the other's left over goes")
        }
    }

    @Test
    fun `the words an earlier Mail left in the search index of an account signed out of go, and the other's stay`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            mail.signIn(bea)
            mail.signOutAsBefore(mail.signIn(ada), index = false)
            assertEquals(6, mail.index.search(ada.body, 100).size, "as Mail 0.1.8 left it")
        }
        Mail().use { mail ->
            mail.start()
            assertEquals(0 to 0, mail.index.search(ada.body, 100).size to mail.index.searchFiles(ada.fileName, 100).size)
            assertEquals(6, mail.index.search(bea.body, 100).size)
            assertTrue(mail.index.searchFiles(bea.fileName, 100).isNotEmpty())
        }
        assertEquals(listOf("${ada.owner} in mail.db"), found(ada).sorted(), "once the stores are closed")
    }

    @Test
    fun `a new store beside a search index from before has what an earlier Mail left there erased, once`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        Mail().use { mail ->
            mail.signIn(bea)
            mail.signOutAsBefore(mail.signIn(ada), index = false)
        }
        // The store made again (deleted, say), beside the search index and the passages it had.
        for (f in listOf("mail.db", "mail.db-wal", "mail.db-shm")) Files.deleteIfExists(data.resolve(f))
        Mail().use { mail ->
            assertEquals(false, mail.store.leftoversErased(), "not marked as it is made")
            mail.start()
            assertEquals(true, mail.store.leftoversErased())
            assertEquals(0, mail.index.search(ada.body, 100).size)
            assertEquals(6, mail.index.search(bea.body, 100).size)
        }
    }

    @Test
    fun `a new store is marked as it is made only when the search index and the passages are new too`() {
        for (beside in listOf("search.db", Passages.FILE)) {
            val other = Files.createTempDirectory(dir, "beside")
            Files.write(other.resolve(beside), ByteArray(0))
            MailStore(other.resolve("mail.db")).use { assertEquals(false, it.leftoversErased(), beside) }
        }
        MailStore(Files.createTempDirectory(dir, "alone").resolve("mail.db")).use { assertEquals(true, it.leftoversErased()) }
    }

    /** The id of [w]'s account. */
    private fun id(w: Words) = Ids.account(w.email)

    @Test
    fun `an erase the store is closed in the middle of leaves erasing, and is over at the next start`() {
        server.createContext("/gmail") { ex -> ex.use { runCatching { handle(it) } } }
        server.start()
        val stopped = Mail()
        try {
            val id = stopped.signIn(ada)
            // A read of the store going on keeps its erase going, so the store is closed in the middle of it.
            val read = DriverManager.getConnection("jdbc:sqlite:${data.resolve("mail.db")}").apply {
                autoCommit = false
                createStatement().use { st -> st.executeQuery("SELECT count(*) FROM sqlite_master").use { it.next() } }
            }
            try {
                var removed: Boolean? = null
                val signingOut = thread { removed = stopped.accounts.remove(id) }
                until("the store's erase begins") { signingOut.stackTrace.any { it.className == "org.liberationdata.mail.store.Checkpoints" && it.methodName.startsWith("erase") } }
                stopped.store.close()
                signingOut.join(60_000)
                assertFalse(signingOut.isAlive, "the erase never ended")
                assertEquals(true, removed)
            } finally {
                read.close()
            }
            assertTrue(Files.exists(data.resolve(Accounts.ERASING)), "erasing went with the erase not over")
            Mail().use { next ->
                next.accounts.eraseLeft()
                next.passages.keepAccounts(next.accounts.kept())
                assertFalse(Files.exists(data.resolve(Accounts.ERASING)))
                assertEquals(emptyList(), found(ada))
            }
        } finally {
            runCatching { stopped.close() }
        }
        assertEquals(emptyList(), found(ada), "once the stores are closed")
    }

    /** The files and folders directly under [dir], a folder's name ending with a slash. */
    private fun filesIn(dir: Path): Set<String> = Files.list(dir).use { l -> l.map { if (Files.isDirectory(it)) "${it.fileName}/" else "${it.fileName}" }.toList().toSet() }

    /** Of an account signed out of, what stays because it is another's own or the person's, as the inventory says. */
    private object CROSS_LEFT {
        /** As `word in file`, sorted. */
        fun files(w: Words) = listOf("${w.body} in mail.db", "${w.owner} in mail.db", "${w.sender} in ${QuietRules.FILE}", "${w.subject} in ${SmartMailboxes.FILE}").sorted()

        /** As [nodesWith] finds them. */
        fun nodes(w: Words) = mapOf(
            // The other's reply quoting its message: what the other wrote.
            w.body to setOf("Draft.html"),
            // Its address: in the other's invitation to it, and as where the other's message may have gone from; in the
            // other's drafts' links to its mail (the conversation and message a reply answers, its route and the file it
            // is to fetch, the draft one was opened from, where its copy went and was sent as), unchanged; and as the
            // conversation id the other's threads keep, their own.
            w.owner to setOf(
                "OrganisedEvent.calendar", "OrganisedEvent.guests", "Send.wentFrom", "Thread.conversation",
                "Draft.threadId", "Draft.inReplyTo", "Draft.route", "Draft.attachments", "Draft.adopt", "Draft.bccFrom", "Draft.goneIn", "Draft.sentAs",
            ),
        )
    }

    private companion object {
        /**
         * The node types of the inventory (docs/ARCHITECTURE.md, Signing out). One that isn't here is a new kind of data: what
         * signing out does with it is to be decided, put in the inventory and here, and driven in [meet] if another account's
         * data can name the one signed out of.
         */
        val KNOWN_NODES = setOf(
            "Account", "Message", "MessageId", "Thread", "Listing", "ListingSpan", "ListingsKept", "ThreadPeople", "Correspondent",
            "TimeSpansKept", "PeopleKept", "ThreadReads", "AccountReads", "DmarcDomain", "UnbodiedSpan", "Summary", "ReadsKept", "LeftoversErased",
            "Split", "Person", "Label", "Attachment", "Body", "ImapFolder", "Picture", "WebPicture", "Draft", "DraftCopy",
            "DraftVersion", "DraftTombstone", "Send", "InviteAnswer", "OrganisedEvent", "EventTry", "OutgoingFile",
        )

        /** The files and folders under the data folder the inventory names, as [filesIn] gives them. */
        val KNOWN_FILES = setOf(
            "mail.db", "mail.db-wal", "mail.db-shm", "mail.db.lock", "search.db", "search.db-wal", "search.db-shm",
            Passages.FILE, "${Passages.FILE}-wal", "${Passages.FILE}-shm", "accounts.json", "sign-ins.json", "preferences.json",
            QuietMoved.FILE, QuietRules.FILE, SmartMailboxes.FILE,
            "${ContentFiles.BODIES}/", "${ContentFiles.FILES}/", "${ContentFiles.PICTURES}/", "${ContentFiles.OUTGOING}/", "contacts/",
        )

        /** The kinds of node of an account that Mail 0.1.8 deleted as it was signed out of ([signOutAsBefore]), as on that tag. */
        val KINDS_BEFORE = listOf(
            "Message", "Thread", "Label", "Body", "Attachment", "ImapFolder", "Picture", "WebPicture", "Split", "Draft", "DraftCopy", "DraftVersion", "Send",
            "InviteAnswer", "OrganisedEvent", "EventTry", "Listing", "ListingSpan", "ThreadPeople", "Correspondent", "ThreadReads", "AccountReads", "DmarcDomain", "UnbodiedSpan",
        )

        /** Those there only while an account is signed out of, or after one that couldn't all be done. */
        val TRANSIENT_FILES = setOf(Accounts.SIGNING_OUT, Accounts.ERASING, Accounts.LEFT_IN_KEYRING, "${Passages.FILE}-erasing")
    }
}
