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

/**
 * Signing out of one account leaves the other's own: its drafts as they were, the conversations they name found still,
 * a name its own mail gave, its logos.
 */
class SignOutKeepsOthersTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    private val gone = Ids.account("bob@example.com")
    private val kept = Ids.account("jimbob@example.com")

    @BeforeTest
    fun open() {
        dir = Files.createTempDirectory("sign-out-keeps-others-test")
        store = MailStore(dir.resolve("mail.db"))
        for (acct in listOf(gone, kept)) store.saveAccount(AccountNode(id = acct, provider = "gmail", email = Ids.emailOf(acct)))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        store.close()
        dir.deleteRecursively()
    }

    private fun receive(acct: String, id: String, thread: String, headers: Map<String, String>) =
        store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(id, thread, listOf("INBOX"), "hello", 1000, 100, "text/plain", mapOf("to" to Ids.emailOf(acct), "subject" to "Plans") + headers))))

    private fun reply(threadId: String, route: String, inReplyTo: String) =
        DraftNode(id = "reply", rev = 1, account = kept, kind = "reply", route = route, threadId = threadId, inReplyTo = inReplyTo, html = "<p>Yes</p>", sendId = "send-1", modifiedAt = 1)

    /** The threads, the one signed out of's and the other's, of a conversation of both. */
    private fun oneToBoth(): Pair<String, String> {
        // One message came to both: one conversation, named by the smaller thread id, the one signed out of's.
        for (acct in listOf(gone, kept)) receive(acct, "m1", "t1", mapOf("from" to "Pat <pat@example.org>", "message-id" to "<both@example.org>"))
        val tGone = Ids.thread(gone, "t1")
        val tKept = Ids.thread(kept, "t1")
        assertEquals(tGone, store.thread(tKept)!!.conversationOf)
        return tGone to tKept
    }

    @Test
    fun `the other's conversation a thread of the one signed out of named is named by its own again`() {
        val (_, tKept) = oneToBoth()
        store.removeAccount(gone)
        assertNull(store.thread(tKept)!!.conversation)
    }

    @Test
    fun `a draft of the other's naming its conversation by the one signed out of's thread still finds it`() {
        val (tGone, tKept) = oneToBoth()
        // As Compose keeps a reply begun in the conversation: named by its id, the one signed out of's thread.
        store.saveDraftIfNewer(reply(tGone, "reply:$tGone", Ids.message(kept, "m1")))
        val before = store.draft("reply")
        store.removeAccount(gone)
        assertEquals(before, store.draft("reply"))
        // Compose finds the conversation by the id the draft names (conversationById): the other's thread still has it.
        assertEquals(tGone, store.thread(tKept)!!.conversationOf)
    }

    @Test
    fun `a draft naming the conversation in its route only still finds it`() {
        val (tGone, tKept) = oneToBoth()
        store.saveDraftIfNewer(reply(tKept, "forward:$tGone", Ids.message(kept, "m1")).copy(kind = "forward"))
        store.removeAccount(gone)
        assertEquals(tGone, store.thread(tKept)!!.conversationOf)
    }

    @Test
    fun `a name the other account's mail gave, in mail kept before Mail kept To names, stays`() {
        receive(kept, "m1", "t1", mapOf("from" to "Ann <ann@example.org>", "to" to "Pat Smith <pat@example.org>"))
        store.execForTest("MATCH (m:Message {id: \$id}) SET m.toNames = null, m.ccNames = null", mapOf("id" to Ids.message(kept, "m1")))
        store.removeAccount(gone)
        store.forgetUnnamedPeople()
        assertEquals("Pat Smith", store.people(listOf("pat@example.org")).values.single().name)
    }

    @Test
    fun `the same logo for both accounts is a file of each, and the other's stays`() {
        val files = ContentFiles(dir)
        val paths = listOf(gone, kept).associateWith { acct ->
            files.savePicture(acct, "example.org", "<svg/>".toByteArray()).also { path ->
                store.savePicture(PictureNode("$acct|example.org", acct, "example.org", hash = "same", file = path, checkedAt = 1, expiresAt = Long.MAX_VALUE))
            }
        }
        assertEquals(listOf(paths.getValue(gone)), store.removeAccount(gone).filter { it.startsWith(ContentFiles.PICTURES) })
        assertEquals(paths.getValue(kept), store.pictures(kept).single().file)
    }
}
