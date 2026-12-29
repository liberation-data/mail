package org.liberationdata.mail.search

import org.liberationdata.mail.store.BodyNode
import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FileSearchTest {
    private fun index() = SearchIndex(Files.createTempDirectory("files").resolve("search.db"))

    @Test
    fun `a file is found by a word of its name, split at underscores, dashes and dots`() = index().use { idx ->
        idx.indexFiles(
            listOf(
                FileDoc("a1", "m1", "t1", "Invoice_2026-03.pdf", "March", "Acme"),
                FileDoc("a2", "m2", "t2", "holiday.jpg", "Photos", "Lena"),
            ),
        )
        assertEquals(listOf("a1"), idx.searchFiles("invoice", 10).map { it.attachmentId })
        assertEquals(listOf("a1"), idx.searchFiles("2026", 10).map { it.attachmentId })
        assertEquals(listOf("a2"), idx.searchFiles("holi", 10).map { it.attachmentId }) // typed so far
    }

    @Test
    fun `a file whose message isn't indexed is found whatever dates are asked for`() = index().use { idx ->
        // Files are indexed before their messages when built again: with no message to date it.
        idx.indexFiles(listOf(FileDoc("a1", "m1", "t1", "invoice.pdf", null, null)))
        assertEquals(listOf("a1"), idx.searchFiles("invoice", 10, since = 5000).map { it.attachmentId })
    }

    @Test
    fun `a match in the name ranks above one in the subject`() = index().use { idx ->
        idx.indexFiles(
            listOf(
                FileDoc("byName", "m1", "t1", "invoice-0412.pdf", "Hello", "Bob"),
                FileDoc("bySubject", "m2", "t2", "scan.pdf", "Your invoice", "Carol"),
            ),
        )
        assertEquals(listOf("byName", "bySubject"), idx.searchFiles("invoice", 10).map { it.attachmentId })
    }

    @Test
    fun `indexing a file again replaces it`() = index().use { idx ->
        idx.indexFiles(listOf(FileDoc("a1", "m1", "t1", "old.pdf", null, null)))
        idx.indexFiles(listOf(FileDoc("a1", "m1", "t1", "receipt.pdf", null, null)))
        assertEquals(1L, idx.fileCount())
        assertTrue(idx.searchFiles("old", 10).isEmpty())
        assertEquals(listOf("a1"), idx.searchFiles("receipt", 10).map { it.attachmentId })
    }

    @Test
    fun `typed syntax is only words`() = index().use { idx ->
        idx.indexFiles(listOf(FileDoc("a1", "m1", "t1", "notes.txt", null, null)))
        assertTrue(idx.searchFiles("\" OR NEAR(", 10).isEmpty())
    }

    @Test
    fun `the best few of many, each with its own message and thread, best first and the first indexed of those alike (#421)`() = index().use { idx ->
        idx.index((1..9).map { BodyNode("m$it", "t$it", "a", 1000L * it, "Hello", "Ada", "kiwi " + "plum ".repeat(if (it == 7) 1 else 20), true) })
        // Rows no longer follow on from each other, and one is indexed anew.
        idx.removeMessages(listOf("m1", "m4"))
        idx.index(listOf(BodyNode("m2", "t2", "a", 9500, "Hello", "Ada", "kiwi " + "plum ".repeat(20), true)))
        assertEquals(listOf("m7" to "t7", "m2" to "t2", "m3" to "t3"), idx.best("kiwi", 3).map { it.messageId to it.threadId })
        assertEquals(listOf("m7", "m2", "m8", "m9"), idx.best("kiwi", 10, since = 7000).map { it.messageId })
        assertEquals(listOf("m3", "m5"), idx.best("kiwi", 2, until = 7000).map { it.messageId })
    }

    @Test
    fun `where the index of times can't be made, it is searched all the same (#421)`() {
        val file = Files.createTempDirectory("held").resolve("search.db")
        SearchIndex(file).use { idx -> idx.index((1..3).map { BodyNode("m$it", "t$it", "a", 1000L * it, "Hello", "Ada", "kiwi", true) }) }
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                st.execute("DROP INDEX doc_time")
                // Held by another, so it can't be written.
                st.execute("BEGIN IMMEDIATE")
                SearchIndex(file).use { idx ->
                    assertEquals(listOf("m3", "m2", "m1"), idx.ranking("kiwi", 5000).next(10)!!.map { it.messageId })
                    assertEquals(listOf("m1", "m2"), idx.best("kiwi", 2).map { it.messageId })
                }
                st.execute("ROLLBACK")
            }
        }
        SearchIndex(file).use { idx -> assertEquals(listOf("m2", "m3"), idx.best("kiwi", 5, since = 2000).map { it.messageId }) }
    }

    @Test
    fun `an index from before messages' times were kept is searched as it is until built again, its files kept`() {
        val file = Files.createTempDirectory("old").resolve("search.db")
        SearchIndex(file).use { idx ->
            idx.index(listOf(BodyNode("m1", "t1", "a", 1000, "Hello", "Ada", "kiwi", true)))
            idx.indexFiles(listOf(FileDoc("a1", "m1", "t1", "kiwi.pdf", "Hello", "Ada")))
        }
        // As the index was: no `at`.
        DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
            c.createStatement().use { st ->
                st.execute("CREATE TABLE old AS SELECT rowid, mid, tid FROM doc")
                st.execute("DROP TABLE doc")
                st.execute("CREATE TABLE doc (rowid INTEGER PRIMARY KEY, mid TEXT NOT NULL UNIQUE, tid TEXT NOT NULL)")
                st.execute("INSERT INTO doc SELECT * FROM old")
                st.execute("DROP TABLE old")
            }
        }
        SearchIndex(file).use { idx ->
            // It has the index of times from its first opening (#421).
            DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
                assertTrue(c.createStatement().use { it.executeQuery("SELECT 1 FROM sqlite_master WHERE name = 'doc_time'").next() })
            }
            assertEquals(1, idx.count())
            assertFalse(idx.built())
            assertEquals(listOf("m1"), idx.search("kiwi", 10).map { it.messageId })
            assertEquals(listOf("m1"), idx.ranking("kiwi", 2000).next(10)!!.map { it.messageId })
            assertEquals(listOf("a1"), idx.searchFiles("kiwi", 10).map { it.attachmentId })
            // With no time kept, whatever is asked for: who asks looks at the message's own.
            assertEquals(listOf("m1"), idx.ranking("kiwi", 2000, since = 5000).next(10)!!.map { it.messageId })
            assertEquals(listOf("m1"), idx.best("kiwi", 10, until = 5).map { it.messageId })
            assertEquals(listOf("a1"), idx.searchFiles("kiwi", 10, since = 5000).map { it.attachmentId })
            idx.index(listOf(BodyNode("m1", "t1", "a", 1000, "Hello", "Ada", "kiwi", true)))
            idx.builtInFull()
            // From the start given, up to the end and not it.
            for ((since, until, found) in listOf(Triple(1000L, 1001L, true), Triple(1001L, null, false), Triple(null, 1000L, false))) {
                assertEquals(found, idx.ranking("kiwi", 2000, since, until).next(10) != null)
                assertEquals(found, idx.best("kiwi", 10, since, until).isNotEmpty())
                assertEquals(found, idx.searchFiles("kiwi", 10, since, until).isNotEmpty())
            }
        }
        // Opened again, it is kept, and known to be built.
        SearchIndex(file).use {
            assertEquals(1, it.count())
            assertTrue(it.built())
        }
    }
}
