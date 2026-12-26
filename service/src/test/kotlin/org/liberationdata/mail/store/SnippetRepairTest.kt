package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.search.SearchIndex
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Snippets stored with markup before #27, made again at start, from made-up messages in a temp store. */
class SnippetRepairTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private lateinit var files: ContentFiles
    private lateinit var index: SearchIndex
    private val acct = Ids.account("me@example.com")
    private val logs = mutableListOf<String>()

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("snippet-repair-test")
        store = MailStore(dir.resolve("mail.db"))
        files = ContentFiles(dir.resolve("data"))
        index = SearchIndex(dir.resolve("search.db"))
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        index.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun mid(id: String) = Ids.message(acct, id)
    private fun tid(id: String) = Ids.thread(acct, id)

    /** A message stored with [snippet] as it is (as one stored before snippets were cleaned would be). */
    private fun stored(id: String, snippet: String, at: Long) {
        val node = Mapping.parse(acct, GmailMessage(id, "t$id", listOf("INBOX"), "x", at, 100, "text/html", mapOf("from" to "Ada <ada@example.org>", "subject" to "S $id")))
        store.saveFetched(acct, listOf(node.copy(node = node.node.copy(snippet = snippet))))
    }

    private fun body(id: String, at: Long, text: String?, plain: Boolean, html: String?) =
        MailStore.Content(mid(id), tid("t$id"), BodyNode(mid(id), tid("t$id"), acct, at, "S $id", "Ada", text, plain, html?.let { files.saveHtml(mid(id), it) }), emptyList())

    @Test
    fun `snippets with markup are made again from the body, else from themselves, and text with a bracket is left`() {
        val tagged = """<div class="x-fragment is-locked" data"""
        // An HTML body kept: its visible words.
        stored("m1", tagged, 1000)
        // A text/plain body that is HTML.
        stored("m2", tagged, 2000)
        // No body yet, some words in the snippet.
        stored("m3", "<p>Your receipt</p><div data", 3000)
        // No body yet, nothing but markup: cleared, for the body to fill.
        stored("m4", tagged, 4000)
        // Not markup: as it was.
        stored("m5", "Ada <ada@example.org> says 1 < 2", 5000)
        store.saveContent(listOf(
            body("m1", 1000, "Preheader Sale today", false, """<div style="display:none">Preheader</div><p>Sale today</p>"""),
            body("m2", 2000, """<div class="a"><p>Shipped&nbsp;today</p></div>""", true, null),
        ))
        // saveContent leaves a snippet the message already had.
        assertEquals(tagged, store.messages(listOf(mid("m1"))).single().snippet)

        assertEquals(5, SnippetRepair(store, files, index, logs::add).run(batch = 2))
        val snippets = store.messages((1..5).map { mid("m$it") }).associate { it.providerId to it.snippet }
        assertEquals("Preheader Sale today", snippets["m1"])
        assertEquals("Shipped today", snippets["m2"])
        assertEquals("Your receipt", snippets["m3"])
        assertNull(snippets["m4"])
        assertEquals("Ada <ada@example.org> says 1 < 2", snippets["m5"])
        // The list shows them: the threads are summarised again.
        assertEquals("Preheader Sale today", store.thread(tid("tm1"))!!.latestSnippet)
        assertEquals(listOf("Snippets made again without markup: 4", "Bodies kept as markup made text again: 1"), logs)
        // The text/plain body that was HTML is kept, and searched, as its words.
        assertEquals("Shipped today", store.bodies(listOf(mid("m2"))).values.single().text)
        assertEquals(listOf(mid("m2")), index.search("shipped", 10).map { it.messageId })
        assertEquals(emptyList(), index.search("class", 10))

        // Once done, it finds nothing more.
        assertEquals(0, SnippetRepair(store, files, index, logs::add).run())
        assertEquals(2, logs.size)
    }

    @Test
    fun `snippets with a preview's padding left as codes are made again, and ones with an ampersand and a semicolon but no code are left (#644)`() {
        stored("m1", "20% off &zwnj; &#8199;&zwnj; Shop now", 1000)
        stored("m2", "Tom & Jerry; R&D; today", 2000)
        stored("m3", "Write &amp; or &lt;b&gt; &mdash; as text", 3000)
        // A text/plain body kept, holding the codes too: its preview, decoded.
        stored("m4", "Sale &zwnj; &#8199;&zwnj; today", 4000)
        store.saveContent(listOf(body("m4", 4000, "Sale on &zwnj; &#8199;&zwnj; today only", true, null)))
        assertEquals(2, SnippetRepair(store, files, index, logs::add).run())
        val snippets = store.messages(listOf(mid("m1"), mid("m2"), mid("m3"), mid("m4"))).associate { it.providerId to it.snippet }
        assertEquals("20% off Shop now", snippets["m1"])
        assertEquals("Tom & Jerry; R&D; today", snippets["m2"])
        assertEquals("Write &amp; or &lt;b&gt; &mdash; as text", snippets["m3"])
        assertEquals("Sale on today only", snippets["m4"])
        assertEquals("20% off Shop now", store.thread(tid("tm1"))!!.latestSnippet)
    }

    @Test
    fun `once a run has finished, later starts read nothing`() {
        stored("m1", "<p>Words</p><div", 1000)
        assertEquals(1, SnippetRepair(store, files, index, logs::add).run())
        // Stored as before #27 after the repair finished: only new code stores mail now, so it is never looked at.
        stored("m2", "<p>Later</p><div", 2000)
        assertEquals(0, SnippetRepair(store, files, index, logs::add).run())
        assertEquals("<p>Later</p><div", store.messages(listOf(mid("m2"))).single().snippet)
    }

    @Test
    fun `the done-marker names the rules' version, so a marker from older rules doesn't stop a run`() {
        Files.writeString(files.root.resolve("snippets-repaired"), "#27\n")
        stored("m1", "<p>Words</p><div", 1000)
        assertEquals(1, SnippetRepair(store, files, index, logs::add).run())
        assertTrue(Files.exists(files.root.resolve(SnippetRepair.DONE)))
        assertTrue(SnippetRepair.DONE.endsWith("-${org.liberationdata.mail.html.Snippets.RULES}"))
    }

    @Test
    fun `a run is bounded, and the next start carries on`() {
        for (i in 1..5) stored("m$i", "<p>Words $i</p><div", i * 1000L)
        assertEquals(2, SnippetRepair(store, files, index, logs::add).run(batch = 2, maxBatches = 1))
        assertEquals(3, SnippetRepair(store, files, index, logs::add).run(batch = 2, maxBatches = 5))
        assertEquals((1..5).map { "Words $it" }, store.messages((1..5).map { mid("m$it") }).sortedBy { it.at }.map { it.snippet })
    }

    @Test
    fun `snippets with a bracket but no markup, however many, don't stop the rest being made again, and nothing unchanged is written`() {
        // More bracketed text than one run's bound, before (by id) the one with markup.
        for (i in 1..5) stored("a$i", "Ada <ada@example.org> wrote $i", i * 1000L)
        stored("b1", "<p>Words</p><div", 9000)
        // A snippet whose words hold markup as text: made again once, then left.
        stored("c1", "<p>x</p>", 9500)
        store.saveContent(listOf(body("c1", 9500, null, false, "<p>Type &lt;div class=&quot;x&quot;&gt; here</p>")))
        val events = mutableListOf<Set<String>>()
        store.changes.listen { _, ids -> events += ids }
        assertEquals(2, SnippetRepair(store, files, index, logs::add).run(batch = 2, maxBatches = 2))
        assertEquals("Words", store.messages(listOf(mid("b1"))).single().snippet)
        assertEquals("Type <div class=\"x\"> here", store.messages(listOf(mid("c1"))).single().snippet)
        events.clear()
        assertEquals(0, SnippetRepair(store, files, index, logs::add).run(batch = 2, maxBatches = 2))
        assertEquals(emptyList(), events)
    }

    @Test
    fun `plain bodies that are HTML after a blank line are made words too, and plain text starting with a bracket is left`() {
        stored("p1", "x", 1000)
        stored("p2", "x", 2000)
        stored("p3", "x", 3000)
        store.saveContent(listOf(
            body("p1", 1000, "\r\n  <html><body><p>Shipped today</p></body></html>", true, null),
            body("p2", 2000, "<https://example.org/x>\nSee this", true, null),
            body("p3", 3000, "<ada@example.org> wrote:\n> hi", true, null),
        ))
        assertEquals(1, SnippetRepair(store, files, index, logs::add).run())
        val bodies = store.bodies((1..3).map { mid("p$it") })
        assertEquals("Shipped today", bodies.getValue(mid("p1")).text)
        assertEquals(false, bodies.getValue(mid("p1")).plain)
        assertEquals("<https://example.org/x>\nSee this", bodies.getValue(mid("p2")).text)
        assertEquals("<ada@example.org> wrote:\n> hi", bodies.getValue(mid("p3")).text)
    }

    @Test
    fun `a body is kept as words only once it is searched as them, so a failed run is done again`() {
        stored("m1", "x", 1000)
        store.saveContent(listOf(body("m1", 1000, "<div class=\"a\"><p>Shipped today</p></div>", true, null)))
        val broken = SearchIndex(dir.resolve("broken.db")).also { it.close() }
        assertFails { SnippetRepair(store, files, broken, logs::add).run() }
        assertEquals(1, SnippetRepair(store, files, index, logs::add).run())
        assertEquals("Shipped today", store.bodies(listOf(mid("m1"))).values.single().text)
        assertEquals(listOf(mid("m1")), index.search("shipped", 10).map { it.messageId })
    }

    @Test
    fun `a body whose message's sender and subject are put right as its words are made keeps those (#601)`() {
        stored("m1", "x", 1000)
        store.saveContent(listOf(body("m1", 1000, "<div class=\"a\"><p>Shipped today</p></div>", true, null)))
        store.arriving = {
            store.arriving = null
            store.saveAddresses(acct, mapOf(mid("m1") to mapOf("from" to "Zoë <zoe@example.org>", "subject" to "Grüße")), index::index)
        }
        assertEquals(1, SnippetRepair(store, files, index, logs::add).run())
        assertEquals(listOf("Grüße", "Zoë zoe@example.org", "Shipped today"), store.bodies(listOf(mid("m1"))).values.single().let { listOf(it.subject, it.sender, it.text) })
        assertEquals(listOf(1, 1, 1, 0), listOf("Grüße", "Zoë", "shipped", "Ada").map { index.search(it, 10).size })
    }
}
