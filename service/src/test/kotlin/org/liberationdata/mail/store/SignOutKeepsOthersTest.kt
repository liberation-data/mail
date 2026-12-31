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

/**
 * Signing out of one account forgets what the other's drafts and people kept of its mail, and nothing of the other's
 * own: a reply to its own mail stays one, and a name its own mail gave stays.
 */
class SignOutKeepsOthersTest {
    private lateinit var dir: Path
    private lateinit var store: MailStore
    // The address of the one signed out of is the end of the other's.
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

    private fun DraftNode.link() = listOf(kind, route, threadId, inReplyTo, sendId)

    @Test
    fun `a reply to the other account's own mail stays one, though the address signed out of ends its address`() {
        receive(kept, "m1", "t1", mapOf("from" to "Pat <pat@example.org>"))
        val t = Ids.thread(kept, "t1")
        store.saveDraftIfNewer(reply(t, "reply@jimbob@example.com:$t", Ids.message(kept, "m1")))
        val before = store.draft("reply")!!.link()
        store.removeAccount(gone)
        assertEquals(before, store.draft("reply")!!.link())
    }

    @Test
    fun `a reply to the other account's own message in a conversation the one signed out of named stays one, named by the other's thread`() {
        // One message came to both: one conversation, named by the smaller thread id, the one signed out of's.
        for (acct in listOf(gone, kept)) receive(acct, "m1", "t1", mapOf("from" to "Pat <pat@example.org>", "message-id" to "<both@example.org>"))
        val tGone = Ids.thread(gone, "t1")
        val tKept = Ids.thread(kept, "t1")
        assertEquals(tGone, store.thread(tKept)!!.conversationOf)
        val answers = Ids.message(kept, "m1")
        store.saveDraftIfNewer(reply(tGone, "reply:$tGone", answers))
        store.removeAccount(gone)
        assertEquals(listOf("reply", "reply:$tKept", tKept, answers, "send-1"), store.draft("reply")!!.link())
        // Saved again as a window open through the sign-out had it: the same.
        store.saveDraftIfNewer(reply(tGone, "reply:$tGone", answers).copy(rev = 2))
        assertEquals(listOf("reply", "reply:$tKept", tKept, answers, "send-1"), store.draft("reply")!!.link())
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
