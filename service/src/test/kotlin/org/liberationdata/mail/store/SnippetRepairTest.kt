package org.liberationdata.mail.store

import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Snippets stored with markup before #27, made again at start, from made-up messages in a temp store. */
class SnippetRepairTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private lateinit var files: ContentFiles
    private val acct = Ids.account("me@example.com")
    private val logs = mutableListOf<String>()

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("snippet-repair-test")
        store = MailStore(dir.resolve("mail.db"))
        files = ContentFiles(dir.resolve("data"))
        store.saveAccount(AccountNode(id = acct, provider = "gmail", email = "me@example.com"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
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

        assertEquals(4, SnippetRepair(store, files, logs::add).run(batch = 2))
        val snippets = store.messages((1..5).map { mid("m$it") }).associate { it.providerId to it.snippet }
        assertEquals("Sale today", snippets["m1"])
        assertEquals("Shipped today", snippets["m2"])
        assertEquals("Your receipt", snippets["m3"])
        assertNull(snippets["m4"])
        assertEquals("Ada <ada@example.org> says 1 < 2", snippets["m5"])
        // The list shows them: the threads are summarised again.
        assertEquals("Sale today", store.thread(tid("tm1"))!!.latestSnippet)
        assertEquals(listOf("Snippets made again without markup: 4"), logs)

        // Once done, it finds nothing more.
        assertEquals(0, SnippetRepair(store, files, logs::add).run())
        assertEquals(1, logs.size)
    }

    @Test
    fun `a run is bounded, and the next start carries on`() {
        for (i in 1..5) stored("m$i", "<p>Words $i</p><div", i * 1000L)
        assertEquals(2, SnippetRepair(store, files, logs::add).run(batch = 2, maxBatches = 1))
        assertEquals(3, SnippetRepair(store, files, logs::add).run(batch = 2, maxBatches = 5))
        assertEquals((1..5).map { "Words $it" }, store.messages((1..5).map { mid("m$it") }).sortedBy { it.at }.map { it.snippet })
    }
}
