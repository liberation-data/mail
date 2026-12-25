package org.liberationdata.mail.accounts

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The service's settings in preferences.json: defaults when missing or damaged, kept whole and owner-only. */
class PreferencesTest {
    private val dir = Files.createTempDirectory("preferences-test")
    private val file = dir.resolve("preferences.json")

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `missing or damaged reads as the defaults, and a change is kept for the next start, readable only by the user`() {
        assertTrue(Preferences(file).get().ownRepliesRead)
        Files.writeString(file, "{not json")
        assertTrue(Preferences(file).get().ownRepliesRead)
        Files.writeString(file, """{"ownRepliesRead": "no"}""")
        assertTrue(Preferences(file).get().ownRepliesRead)

        assertFalse(Preferences(file).update { it.copy(ownRepliesRead = false) }.ownRepliesRead)
        assertFalse(Preferences(file).get().ownRepliesRead)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals(listOf("preferences.json"), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `a setting it doesn't know, from a later Mail, is no harm`() {
        Files.writeString(file, """{"ownRepliesRead": false, "later": 1}""")
        assertFalse(Preferences(file).get().ownRepliesRead)
    }

    @Test
    fun `Gravatar and DuckDuckGo are asked only where the file says someone turned that on, not with none, one from before or a damaged one`() {
        assertFalse(Preferences(file).get().asksPictureServices())
        for (kept in listOf("""{"pictureLookups": true}""", """{"pictureServices": null}""", """{"pictureServices": false}""", """{"pictureServices": true""")) {
            Files.writeString(file, kept)
            assertFalse(Preferences(file).get().asksPictureServices(), kept)
        }
        Files.writeString(file, """{"pictureServices": true}""")
        assertTrue(Preferences(file).get().asksPictureServices())
    }
}
