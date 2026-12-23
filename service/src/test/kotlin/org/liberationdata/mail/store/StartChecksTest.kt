package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.ParsedMessage
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The start's checks from one read of each account's messages ([MailStore.checkAtStart], #409) are each check alone: on
 * a store a Mail from before them changed (its threads' people, its reads and its messages' and files' spans left as
 * they were, a correspondent counted wrong), the one read gives each check what its own read gives, and the checks from
 * it put right, count and tell what each puts right, counts and tells alone, leaving the same store.
 */
class StartChecksTest {
    private val dir: Path = Files.createTempDirectory("start-checks")
    private val gmail = Ids.account("me@example.com")
    private val imap = Ids.account("me@imap.example", "imap")
    private val accounts = listOf(gmail, imap)
    private val rnd = Random(409)
    private var made = 0

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    /** [n] messages of [account] in a few threads: from and to people by names, sent and drafts, threading headers that link or don't, DMARC domains. */
    private fun mail(account: String, n: Int, threads: Int = 25): List<ParsedMessage> = (0 until n).map {
        val i = made++
        val labels = buildList {
            add(listOf("INBOX", "SENT", "DRAFT", "SPAM", "TRASH", "INBOX", "SENT").random(rnd))
            if (rnd.nextBoolean()) add("UNREAD")
        }
        val sent = "SENT" in labels || "DRAFT" in labels
        val headers = buildMap {
            put("from", if (sent) "Me <${Ids.emailOf(account)}>" else "P${rnd.nextInt(4)} <p${rnd.nextInt(6)}@example.org>")
            put("to", (0..rnd.nextInt(3)).joinToString(", ") { "Q$it <q${rnd.nextInt(8)}@example.net>" })
            if (rnd.nextInt(3) == 0) put("cc", "r${rnd.nextInt(5)}@example.net")
            put("subject", "Subject ${rnd.nextInt(5)}")
            if (rnd.nextInt(10) > 0) put("message-id", "<m$i@x>")
            val earlier = rnd.nextInt(maxOf(1, i))
            if (rnd.nextInt(3) == 0) { put("in-reply-to", "<m$earlier@x>"); put("references", "<m$earlier@x>") }
        }
        val at = 1_700_000_000_000L + rnd.nextLong(0, 900L * 86_400_000)
        val p = Mapping.parse(account, GmailMessage("m$i", "t${rnd.nextInt(threads)}", labels, "snippet $i", at, 100, "text/plain", headers))
        val domain = if (rnd.nextInt(3) == 0) "brand${rnd.nextInt(5)}.example" else null
        p.copy(node = if (rnd.nextInt(5) == 0) p.node.copy(idsRead = null, dmarcDomain = domain) else p.node.copy(dmarcDomain = domain))
    }

    private fun MailStore.ids(account: String) = rowsForTest("MATCH (m:Message {account: \$a}) RETURN {i: m.id}", mapOf("a" to account)).map { it["i"] as String }.sorted()

    /** Bodies for [ids], some with a file. */
    private fun MailStore.content(ids: List<String>) = saveContent(messages(ids).map { m ->
        val files = if (rnd.nextInt(3) == 0) listOf(AttachmentNode("${m.id}:a", m.id, m.account, m.threadId, m.at, "1", null, "f.pdf", "application/pdf", 3, inline = false, listed = true)) else emptyList()
        MailStore.Content(m.id, m.threadId, BodyNode(m.id, m.threadId, m.account, m.at ?: 0, m.subject, "from", "text ${m.id}", true, null), files)
    })

    /** A store whose people, reads and spans are kept, then changed as a Mail from before them changes it, and closed. */
    private fun drifted(file: Path) = MailStore(file).use { s ->
        for (a in accounts) s.saveAccount(AccountNode(id = a, provider = Ids.providerOf(a), email = Ids.emailOf(a)))
        for (a in accounts) repeat(3) { s.saveFetched(a, mail(a, 60)) }
        for (a in accounts) s.content(s.ids(a).shuffled(rnd).take(70))
        assertEquals(StartChecks(0, 0, 0), s.checkAtStart().let { StartChecks(it) }, "nothing to put right, kept as stored")
        // A Mail from before them: mail changed, its people and reads left.
        s.peopleUnkeptForTest = true
        s.readsUnkeptForTest = true
        for (a in accounts) {
            s.saveFetched(a, mail(a, 30))
            s.content(s.ids(a).shuffled(rnd).take(20))
            s.setLabels(a, s.ids(a).shuffled(rnd).take(25).associateWith { setOf(listOf("INBOX", "SENT", "DRAFT", "TRASH", "SPAM").random(rnd)) })
            s.deleteMessages(s.ids(a).shuffled(rnd).take(15))
        }
        s.peopleUnkeptForTest = false
        s.readsUnkeptForTest = false
        s.execForTest("MATCH (t:Thread {account: \$a}) WHERE t.mailbox IS NOT NULL SET t.inSent = null", mapOf("a" to imap))
        // And spans: none, or another, on messages and files.
        for (a in accounts) {
            val ids = s.ids(a).shuffled(rnd)
            s.execForTest("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.timeSpan = null", mapOf("ids" to ids.take(12)))
            s.execForTest("UNWIND \$ids AS id MATCH (m:Message {id: id}) SET m.timeSpan = 3", mapOf("ids" to ids.drop(12).take(8)))
        }
        s.execForTest("MATCH (f:Attachment) WITH f LIMIT 6 SET f.timeSpan = 2")
        // And a correspondent counted wrong.
        val bo = s.rowsForTest("MATCH (c:Correspondent {account: \$a}) WHERE c.written > 0 RETURN {id: c.id}", mapOf("a" to gmail)).first()["id"] as String
        s.execForTest("MATCH (c:Correspondent {id: \$id}) SET c.written = c.written + 5", mapOf("id" to bo))
    }

    /** How many each check put right. */
    private data class StartChecks(val people: Int?, val reads: Int?, val spans: Int) {
        constructor(c: MailStore.StartChecks) : this(c.people?.getOrThrow(), c.reads?.getOrThrow(), c.timeSpans.getOrThrow())
    }

    /** Everything the checks keep, as stored. */
    private fun MailStore.kept(): Map<String, List<String>> = listOf(
        "ThreadPeople" to "properties(n)", "Correspondent" to "properties(n)", "ThreadReads" to "properties(n)", "AccountReads" to "properties(n)",
        "DmarcDomain" to "properties(n)", "UnbodiedSpan" to "properties(n)", "TimeSpansKept" to "properties(n)",
        "Message" to "{id: n.id, us: n.unbodiedSpan, tu: n.threadingUnread, s: n.timeSpan}", "Attachment" to "{id: n.id, s: n.timeSpan}",
        "Thread" to "{id: n.id, k: n.inConversation, s: n.inSent}",
    ).associate { (label, what) -> label to rowsForTest("MATCH (n:$label) RETURN $what").map { r ->
        // Drivine's own stamp aside: it differs from one write to the next of the same.
        r.filterKeys { !it.toString().startsWith("__") }.toSortedMap(compareBy { k -> k.toString() }).toString()
    }.sorted() }

    private fun copy(from: Path, to: Path): Path {
        Files.createDirectories(to)
        for (f in from.listDirectoryEntries("mail.db*")) Files.copy(f, to.resolve(f.fileName))
        return to.resolve("mail.db")
    }

    @Test
    fun `the start's one read gives each check what its own read gives, and the checks from it do what each does alone`() {
        val file = dir.resolve("a/mail.db").also { Files.createDirectories(it.parent) }
        drifted(file)
        val other = copy(file.parent, dir.resolve("b"))

        // Each check from its own read, one after the other.
        val (alone, toldAlone, keptAlone) = MailStore(file).use { s ->
            for (a in accounts) {
                val own = s.startReadAloneForTest(a)
                val shared = s.startRead(a, people = true, reads = true)
                assertEquals(own.people!!.getOrThrow().sortedBy { it.id }, shared.people!!.getOrThrow().sortedBy { it.id }, "$a: people's messages")
                assertEquals(own.reads!!.getOrThrow().sortedBy { it.id }, shared.reads!!.getOrThrow().sortedBy { it.id }, "$a: reads' messages")
                assertEquals(own.spansOff.getOrThrow().sorted(), shared.spansOff.getOrThrow().sorted(), "$a: messages whose span is off")
                assertEquals(own.spansOff.getOrThrow().sorted(), s.startRead(a, people = false, reads = false).spansOff.getOrThrow().sorted(), "$a: spans alone")
                assertTrue(own.spansOff.getOrThrow().isNotEmpty(), "$a: drifted spans")
            }
            val told = HashSet<String>()
            val n = s.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) told += ids }.use {
                StartChecks(s.keepPeople(), s.keepReads(), s.keepTimeSpans())
            }
            Triple(n, told, s.kept())
        }
        assertTrue(alone.people!! > 0 && alone.reads!! > 0 && alone.spans > 0, "each had something to put right: $alone")

        // All from the one read.
        MailStore(other).use { s ->
            val told = HashSet<String>()
            val n = s.changes.listen { kind, ids -> if (kind == Changes.Kind.MAIL) told += ids }.use { StartChecks(s.checkAtStart()) }
            assertEquals(alone, n, "each put right as many")
            assertEquals(toldAlone, told, "and told the same")
            assertEquals(keptAlone, s.kept(), "and left the same store")
            assertEquals(StartChecks(0, 0, 0), StartChecks(s.checkAtStart()), "nothing the next time")
        }
    }

    @Test
    fun `before people and reads are kept, the start checks only the spans, from their own read, and makes them once`() {
        val file = dir.resolve("mail.db")
        drifted(file)
        MailStore(file).use { s ->
            for (label in listOf("PeopleKept", "ReadsKept", "TimeSpansKept")) s.execForTest("MATCH (n:$label) DETACH DELETE n")
        }
        MailStore(file).use { s ->
            val c = s.checkAtStart()
            assertNull(c.people)
            assertNull(c.reads)
            assertTrue(c.timeSpans.getOrThrow() > 0)
            assertEquals(1, s.rowsForTest("MATCH (k:TimeSpansKept) RETURN {i: k.id}").size, "made once")
            for (a in accounts) assertEquals(emptyList(), s.startReadAloneForTest(a).spansOff.getOrThrow())
        }
    }

    @Test
    fun `stopped part way, the start's checks end between batches and the spans are made at the next start`() {
        val file = dir.resolve("mail.db")
        drifted(file)
        MailStore(file).use { s ->
            s.execForTest("MATCH (n:TimeSpansKept) DETACH DELETE n")
        }
        MailStore(file).use { s ->
            var asked = 0
            s.checkAtStart(batch = 5) { asked++ > 2 }
            assertEquals(0, s.rowsForTest("MATCH (k:TimeSpansKept) RETURN {i: k.id}").size, "not made, stopped")
        }
        MailStore(file).use { s ->
            s.checkAtStart()
            assertEquals(1, s.rowsForTest("MATCH (k:TimeSpansKept) RETURN {i: k.id}").size)
            assertEquals(StartChecks(0, 0, 0), StartChecks(s.checkAtStart()))
        }
    }
}
