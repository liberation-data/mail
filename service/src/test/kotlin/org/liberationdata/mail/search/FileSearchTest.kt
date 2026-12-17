package org.liberationdata.mail.search

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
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
}
