package org.liberationdata.mail.graph

import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.gmail.TokenStore
import org.liberationdata.mail.store.Gmail
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.sync.ForgetMessages
import org.liberationdata.mail.sync.Looks
import org.liberationdata.mail.sync.NamesAgain
import org.liberationdata.mail.sync.SyncProblem
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Microsoft account's sync and its token against a made-up Graph and identity platform: nothing here reaches Microsoft. */
class GraphSyncTest {
    private val ms = FakeMicrosoft()
    private val dir = Files.createTempDirectory("graph-sync-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val email = ms.email
    private val acct = Ids.account(email, "microsoft")
    private val json = jacksonObjectMapper()

    /** What is kept between runs, as the keyring's holder keeps it. */
    private class Kept(var node: ObjectNode?) : TokenStore {
        val writes = mutableListOf<ObjectNode>()
        override fun read() = node?.deepCopy()
        override fun write(node: ObjectNode) {
            writes += node.deepCopy()
            this.node = node.deepCopy()
        }
        override fun describe() = "the test's token"
    }

    private val kept = Kept(
        json.createObjectNode().put("refresh_token", ms.firstRefreshToken).put("token_uri", "${ms.root}/common/oauth2/v2.0/token").put("client_id", "00000000-0000-0000-0000-000000000001").put("account", email),
    )
    private val token = OAuthToken(kept, keepAccess = false)
    private val logged = mutableListOf<String>()
    private val graph = GraphClient(token, base = ms.base, pageSize = 3, log = { logged += it })

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        ms.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun sync(looks: Looks = Looks.NONE) = GraphSync(graph, store, email, log = { logged += it }, forget = org.liberationdata.mail.sync.ForgetsBeside(store)).run(looks)

    private fun msg(id: String, folder: String = "F-INBOX", minute: Long = id.filter(Char::isDigit).toLong(), read: Boolean = false, conversation: String = "conv-$id") =
        FakeMicrosoft.Msg(id, folder, "Subject $id", Instant.parse("2026-12-01T00:00:00Z").plusSeconds(minute * 60), isRead = read, conversation = conversation)

    private fun labels(id: String): Set<String>? = store.held(acct).firstOrNull { it.providerId == id }?.labelIds
    private fun held(): Set<String> = store.held(acct).map { it.providerId }.toSet()

    @Test
    fun `a first sync of a big mailbox pages newest first, each page stored as it comes, folders as Gmail's labels`() {
        for (i in 1..10) ms.deliver(msg("m$i", read = i % 2 == 0))
        ms.deliver(msg("s1", "F-SENT", read = true))
        ms.deliver(msg("t1", "F-TRASH"))
        ms.deliver(msg("j1", "F-JUNK"))
        ms.deliver(msg("a1", "F-ARCHIVE"))
        ms.messages["m10"]!!.flagged = true
        val seenAtPage = mutableListOf<Set<String>>()
        ms.onLaterPage = { seenAtPage += held() }
        sync()
        // Asked for newest first, three at a time: the first page (the newest Inbox mail) is stored before the next is asked for.
        assertEquals(setOf("m10", "m9", "m8"), seenAtPage.first())
        assertEquals((1..10).map { "m$it" }.toSet() + setOf("s1", "t1", "j1", "a1"), held())
        assertEquals(setOf(Gmail.INBOX, Gmail.STARRED), labels("m10"))
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m9"))
        assertEquals(setOf(Gmail.SENT), labels("s1"))
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("t1"))
        assertEquals(setOf(Gmail.SPAM, Gmail.UNREAD), labels("j1"))
        assertEquals(setOf(Gmail.UNREAD), labels("a1"))
        assertEquals(listOf("j1"), store.threads(acct, Place.JUNK, 10, null).flatMap { t -> store.messagesOf(listOf(t.id)).map { it.providerId } })
        val account = store.account(acct)!!
        assertEquals("microsoft", account.provider)
        assertEquals("ready", account.phase)
        // Every request asked for immutable ids (the fake turns away any that doesn't), and was a GET.
        assertTrue(ms.requests.all { it.startsWith("GET ") })
        // Only the refresh token was ever kept: never an access token.
        assertTrue(kept.writes.isNotEmpty() && kept.writes.all { !it.has("token") && !it.has("expiry") })
    }

    @Test
    fun `a round with nothing new, or only flags changed, doesn't wait for an erase of the search index (#815)`() {
        ms.deliver(msg("m1"))
        sync()
        val waits = object : ForgetMessages {
            override fun invoke(messageIds: Collection<String>, files: List<String>) = throw AssertionError("nothing is deleted")
            override fun <T> beside(block: () -> T): T = throw AssertionError("waited with nothing to delete")
        }
        GraphSync(graph, store, email, log = { logged += it }, forget = waits).run()
        ms.read("m1")
        GraphSync(graph, store, email, log = { logged += it }, forget = waits).run()
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
    }

    @Test
    fun `messages and their conversation, one thread by conversationId, with the From, subject and dates Graph gives`() {
        ms.deliver(msg("m1", conversation = "c-1"))
        ms.deliver(msg("m2", conversation = "c-1"))
        ms.deliver(msg("m3"))
        sync()
        val nodes = store.messages(listOf("m1", "m2", "m3").map { Ids.message(acct, it) }).associateBy { it.providerId }
        assertEquals(nodes["m1"]!!.threadId, nodes["m2"]!!.threadId)
        assertTrue(nodes["m3"]!!.threadId != nodes["m1"]!!.threadId)
        assertEquals("tess@example.com", nodes["m1"]!!.fromEmail)
        assertEquals("Subject m1", nodes["m1"]!!.subject)
        assertEquals(Instant.parse("2026-12-01T00:01:00Z").toEpochMilli(), nodes["m1"]!!.at)
        assertEquals("m1@example.com", nodes["m1"]!!.messageId)
    }

    @Test
    fun `a message's replyTo is its Reply-To, as Mail reads the header (#272)`() {
        val n = jacksonObjectMapper().readTree("""{"id":"x","conversationId":"c","from":{"emailAddress":{"name":"Ada","address":"ada@example.org"}},
            "replyTo":[{"emailAddress":{"name":"List","address":"list@example.org"}}]}""")
        val m = GraphSync.message(n, org.liberationdata.mail.store.FolderRole.INBOX)
        assertEquals(listOf("list@example.org"), org.liberationdata.mail.gmail.Mapping.parse(acct, m).node.replyToEmails)
        assertNull(GraphSync.message(jacksonObjectMapper().readTree("""{"id":"x","replyTo":[]}"""), org.liberationdata.mail.store.FolderRole.INBOX).headers["reply-to"])
    }

    @Test
    fun `the next round brings what changed, new mail, a move seen as a move, a deletion, a message read`() {
        for (i in 1..4) ms.deliver(msg("m$i"))
        sync()
        val before = store.messages(listOf(Ids.message(acct, "m2"))).single()
        ms.deliver(msg("m5"))
        ms.move("m2", "F-ARCHIVE")
        ms.move("m3", "F-TRASH")
        ms.delete("m4")
        ms.read("m1")
        sync()
        assertEquals(setOf("m1", "m2", "m3", "m5"), held())
        assertEquals(setOf(Gmail.INBOX), labels("m1"))
        assertEquals(setOf(Gmail.UNREAD), labels("m2"))
        assertEquals(setOf(Gmail.TRASH, Gmail.UNREAD), labels("m3"))
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m5"))
        // Moved, not deleted and read again: the same message, its id and thread as they were.
        val after = store.messages(listOf(Ids.message(acct, "m2"))).single()
        assertEquals(before.threadId, after.threadId)
        // A move into a folder Mail doesn't sync takes it off this computer.
        ms.folders["projects"] = "F-PROJECTS"
        ms.move("m5", "F-PROJECTS")
        sync()
        assertFalse("m5" in held())
    }

    @Test
    fun `a folder the account doesn't have is left out, and one that goes takes its mail with it`() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("a1", "F-ARCHIVE"))
        sync()
        assertEquals(setOf("m1", "a1"), held())
        ms.folders.remove("archive")
        sync()
        assertEquals(setOf("m1"), held())
        assertTrue(store.folders(acct).none { it.role == "archive" })
    }

    @Test
    fun `a folder that goes with its mail moved to another Mail syncs keeps that mail, moved (#209)`() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("a1", "F-ARCHIVE"))
        sync()
        ms.folders.remove("archive")
        ms.messages["a1"]!!.folder = "F-TRASH"
        sync()
        assertEquals(setOf("m1", "a1"), held())
        assertTrue(Gmail.TRASH in labels("a1")!!)
    }

    @Test
    fun `a folder whose Graph id changed, its round stopped before its listing, is listed from the start and what it lacks asked for (#258)`() {
        for (i in 1..4) ms.deliver(msg("m$i"))
        ms.deliver(msg("a1", "F-ARCHIVE"))
        ms.deliver(msg("a2", "F-ARCHIVE"))
        sync()
        // Archive made again in Outlook: a new id, a1 in it, a2 moved to a folder Mail doesn't sync, neither said by a delta.
        ms.folders["archive"] = "F-ARCHIVE2"
        ms.folders["projects"] = "F-PROJECTS"
        ms.quietly {
            ms.move("a1", "F-ARCHIVE2")
            ms.move("a2", "F-PROJECTS")
        }
        ms.expireDeltas()
        // Stopped during the Inbox's listing: Archive is known by its new id, never listed.
        val stopped = AtomicBoolean()
        ms.onLaterPage = { stopped.set(true) }
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, log = {}, stop = { stopped.get() }).run() }
        val known = store.folders(acct).single { it.role == "archive" }
        assertEquals("F-ARCHIVE2", known.name)
        assertNull(known.delta)
        ms.onLaterPage = {}
        ms.requests.clear()
        sync()
        assertTrue("GET /me/messages/a2" in ms.requests)
        assertEquals(setOf("m1", "m2", "m3", "m4", "a1"), held())
        assertTrue(Gmail.INBOX !in labels("a1")!!)
    }

    @Test
    fun `a mailbox whose folders all give 404 loses nothing here, and the round fails`() {
        ms.deliver(msg("m1"))
        ms.deliver(msg("a1", "F-ARCHIVE"))
        sync()
        ms.folders.clear()
        assertFailsWith<GraphException> { sync() }
        assertEquals(setOf("m1", "a1"), held())
    }

    @Test
    fun `a 429 is waited out as Retry-After says, the whole pool paused, and the round goes on`() {
        ms.deliver(msg("m1"))
        ms.throttle.set(1)
        ms.retryAfter = "1"
        val began = System.nanoTime()
        sync()
        assertTrue(System.nanoTime() - began >= 900_000_000L, "waited the second asked for")
        assertEquals(setOf("m1"), held())
    }

    @Test
    fun `a 429 without Retry-After backs off and tries again, one that goes on is a rate limit in words`() {
        ms.deliver(msg("m1"))
        ms.throttle.set(1)
        ms.retryAfter = null
        sync()
        assertEquals(setOf("m1"), held())
        ms.throttle.set(100)
        ms.retryAfter = "1"
        val quick = GraphClient(OAuthToken(kept, keepAccess = false), base = ms.base, log = {}, maxAttempts = 2)
        val e = assertFailsWith<GraphException> { quick.folder(org.liberationdata.mail.store.FolderRole.INBOX) }
        assertEquals(SyncProblem.LIMITED, SyncProblem.of(e))
    }

    @Test
    fun `an expired delta link lists the folder again, and what it doesn't list is asked for before anything is deleted (#209)`() {
        for (i in 1..5) ms.deliver(msg("m$i"))
        ms.deliver(msg("a1", "F-ARCHIVE"))
        sync()
        // Changes the delta would have said, lost with its link: m2 deleted, m3 moved to the Archive, m4 to a folder Mail doesn't sync.
        ms.folders["projects"] = "F-PROJECTS"
        ms.quietly {
            ms.delete("m2")
            ms.move("m3", "F-ARCHIVE")
            ms.move("m4", "F-PROJECTS")
        }
        ms.deliver(msg("m6"))
        ms.expireDeltas()
        ms.requests.clear()
        sync()
        assertTrue(logged.any { "listed again" in it })
        assertEquals(setOf("m1", "m3", "m5", "m6", "a1"), held())
        assertEquals(setOf(Gmail.UNREAD), labels("m3"))
        // Each one not listed was asked for by itself before it went.
        assertTrue("GET /me/messages/m2" in ms.requests)
        assertTrue("GET /me/messages/m4" in ms.requests)
        // m3 moved to the Archive was asked for once in the Inbox (not listed) and stays, moved.
        assertTrue("GET /me/messages/m3" in ms.requests)
    }

    @Test
    fun `one not listed again but still in its folder is kept, a listing alone never deletes`() {
        for (i in 1..3) ms.deliver(msg("m$i"))
        sync()
        ms.expireDeltas()
        // The listing again leaves m2 out (as a short or replayed listing might); asked for by itself, it is there.
        ms.unlisted += "m2"
        sync()
        assertTrue("GET /me/messages/m2" in ms.requests)
        assertEquals(setOf("m1", "m2", "m3"), held())
    }

    @Test
    fun `a first listing stopped part way writes nothing after, and the next round carries on from where it got to`() {
        for (i in 1..8) ms.deliver(msg("m$i"))
        val stopped = AtomicBoolean()
        // Signed out (or Mail quit) as the second page is on its way: that page isn't stored.
        ms.onLaterPage = { stopped.set(true) }
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, log = {}, stop = { stopped.get() }).run() }
        assertEquals(setOf("m8", "m7", "m6"), held())
        val saved = store.folders(acct).single { it.role == "inbox" }
        assertTrue(saved.delta!!.contains("skiptoken"), "the next link kept, not the start")
        ms.onLaterPage = {}
        ms.requests.clear()
        sync()
        assertEquals((1..8).map { "m$it" }.toSet(), held())
        // Carried on from its next link: the two pages left (from the 4th message, then the 7th), not the three of a
        // listing from the start, and nothing was asked for by itself.
        assertEquals(2, ms.requests.count { it == "GET /me/mailFolders/F-INBOX/messages/delta" })
        assertTrue(ms.requests.none { it.startsWith("GET /me/messages/") })
        assertEquals("ready", store.account(acct)!!.phase)
    }

    @Test
    fun `a first listing whose next link has expired meanwhile is listed again, nothing lost and nothing deleted (#209)`() {
        for (i in 1..8) ms.deliver(msg("m$i"))
        val stopped = AtomicBoolean()
        ms.onLaterPage = { stopped.set(true) }
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(graph, store, email, log = {}, stop = { stopped.get() }).run() }
        ms.onLaterPage = {}
        ms.expireNextLinks()
        ms.delete("m7")
        sync()
        assertTrue(logged.any { "listed again" in it })
        assertEquals(setOf("m1", "m2", "m3", "m4", "m5", "m6", "m8"), held())
        // m7, stored on the first page and gone since, went only once asked for by itself.
        assertTrue("GET /me/messages/m7" in ms.requests)
        assertEquals("ready", store.account(acct)!!.phase)
    }

    @Test
    fun `a folder Graph won't list even from the start fails the round, rather than asking again for ever`() {
        ms.deliver(msg("m1"))
        sync()
        ms.expireDeltas()
        ms.freshGone = true
        val stopped = AtomicBoolean()
        var failed: Throwable? = null
        val round = Thread { failed = runCatching { GraphSync(graph, store, email, log = {}, stop = { stopped.get() }).run() }.exceptionOrNull() }
        round.start()
        round.join(20_000)
        stopped.set(true)
        round.join(5_000)
        assertTrue(failed is GraphException, "the round failed by itself, with Graph's answer: $failed")
        assertEquals(setOf("m1"), held())
    }

    @Test
    fun `a lookup Graph keeps turning away deletes nothing, and the next round finishes the job (#209)`() {
        for (i in 1..4) ms.deliver(msg("m$i"))
        sync()
        ms.quietly { ms.delete("m2") }
        ms.expireDeltas()
        ms.throttleLookups = true
        ms.retryAfter = "1"
        val quick = GraphClient(token, base = ms.base, pageSize = 3, log = {}, maxAttempts = 2)
        val e = assertFailsWith<GraphException> { GraphSync(quick, store, email, log = {}).run() }
        assertEquals(SyncProblem.LIMITED, SyncProblem.of(e))
        assertEquals(setOf("m1", "m2", "m3", "m4"), held())
        ms.throttleLookups = false
        sync()
        assertEquals(setOf("m1", "m3", "m4"), held())
    }

    @Test
    fun `many messages asked for by themselves are stored a hundred at a time, so a stop partway keeps what was read (#369)`() {
        val quick = GraphClient(token, limiter = org.liberationdata.mail.gmail.RateLimiter(10_000.0), base = ms.base, log = {})
        for (i in 1..101) ms.deliver(msg("m$i"))
        GraphSync(quick, store, email, log = {}).run()
        assertEquals(101, held().size)
        // All moved to a folder Mail doesn't sync; signed out (or Mail quit) as the last of them is asked for.
        for (i in 1..101) ms.move("m$i", "F-ELSEWHERE")
        // Counted on the fake's threads and looked at on the round's: atomics, so each read counts and the stop is seen (#722).
        val asked = AtomicInteger()
        val stopped = AtomicBoolean()
        val read = CopyOnWriteArrayList<String>()
        ms.requests.clear()
        ms.afterRead = { read += it; if (asked.incrementAndGet() == 101) stopped.set(true) }
        assertFailsWith<org.liberationdata.mail.sync.SyncStoppedException> { GraphSync(quick, store, email, log = { logged += it }, stop = { stopped.get() }).run() }
        // Should it fail again (#722): whether a message was read twice, how many lookups came in, and what the round logged.
        val twice = read.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        val lookups = ms.requests.count { it.startsWith("GET /me/messages/") }
        assertEquals(1, held().size, "${read.size} read (twice: $twice), $lookups asked for, ${held().size} held; $logged")
        // The page is given again to the next round, which asks only for the one left.
        ms.afterRead = { asked.incrementAndGet() }
        GraphSync(quick, store, email, log = {}).run()
        assertEquals(emptySet(), held())
        assertEquals(102, asked.get())
    }

    @Test
    fun `new mail during a long first listing comes in at each look, not only at its end`() {
        for (i in 1..9) ms.deliver(msg("a$i", "F-ARCHIVE"))
        ms.deliver(msg("m1"))
        var due = false
        val looked = mutableListOf<String>()
        val looks = object : Looks {
            override fun due() = due
            override fun began() { looked += "began"; due = false }
            override fun worked() { looked += "worked" }
        }
        ms.onLaterPage = { offset ->
            // The Archive's listing under way: new mail arrives, and it is time to look.
            if (offset == 3 && ms.messages["m2"] == null) {
                ms.deliver(msg("m2", minute = 100))
                due = true
            }
        }
        val seen = mutableListOf<Boolean>()
        val sync = GraphSync(graph, store, email, log = {}, arrived = { m -> seen += m.any { it.node.providerId == "m2" } })
        sync.run(looks)
        assertEquals(listOf("began", "worked"), looked)
        assertTrue("m2" in held())
        // Told as it came in (a notification), before the Archive's last pages.
        assertTrue(seen.contains(true))
    }

    @Test
    fun `mail deleted or moved in Outlook after a page of a listing brought it, and said to be gone by a later page, goes, in every folder (#348)`() {
        val folders = listOf("F-INBOX", "F-SENT", "F-ARCHIVE", "F-TRASH", "F-JUNK")
        for (folder in folders) for (i in 1..6) ms.deliver(msg("$folder-$i", folder, minute = i.toLong()))
        fun elsewhere(folder: String) = if (folder == "F-ARCHIVE") "F-INBOX" else "F-ARCHIVE"
        // An early page of each brings its newest two; a later one says they are gone.
        val told = mutableSetOf<String>()
        ms.onLaterPage = {
            for (folder in folders) if (folder !in told && held().containsAll(listOf("$folder-6", "$folder-5"))) {
                told += folder
                ms.givenAgain += setOf("$folder-6", "$folder-5")
                // Not said by the folder it goes to: only this one's listing tells.
                ms.quietly {
                    ms.delete("$folder-6")
                    ms.move("$folder-5", elsewhere(folder))
                }
            }
        }
        sync()
        assertEquals(folders.toSet(), told)
        assertEquals(folders.flatMap { f -> (1..5).map { "$f-$it" } }.toSet(), held())
        for (folder in folders) assertEquals(if (folder == "F-ARCHIVE") setOf(Gmail.INBOX, Gmail.UNREAD) else setOf(Gmail.UNREAD), labels("$folder-5"), folder)
    }

    @Test
    fun `a message changed in Outlook and changed back, each said by a page of one listing, is as the later page says (#348)`() {
        for (i in 1..6) ms.deliver(msg("m$i"))
        sync()
        // The first page of what changed says m1 is flagged and m2 read; a later one, neither any more.
        for (i in 1..6) if (i == 2) ms.read("m2") else ms.flag("m$i")
        var changedBack = false
        ms.onLaterPage = {
            if (!changedBack) {
                assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD, Gmail.STARRED), labels("m1"))
                assertEquals(setOf(Gmail.INBOX), labels("m2"))
                changedBack = true
                ms.givenAgain += setOf("m1", "m2")
                ms.flag("m1", false)
                ms.read("m2", false)
            }
        }
        sync()
        assertTrue(changedBack)
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m1"))
        assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD), labels("m2"))
    }

    @Test
    fun `mail taken out of a folder in Outlook and put back, each said by a page of one listing, is here still (#348)`() {
        for (i in 1..9) ms.deliver(msg("m$i"))
        sync()
        // Three pages of what changed: the second says m1 and m2 are gone (to a folder Mail doesn't sync, and Archive), the third that they are back.
        for (i in 1..9) ms.flag("m$i")
        ms.givenAgain += setOf("m1", "m2")
        var back = false
        ms.onLaterPage = { offset ->
            // Not said by Archive: only the Inbox's listing tells.
            if (offset == 3) ms.quietly {
                ms.move("m1", "F-OWN")
                ms.move("m2", "F-ARCHIVE")
            } else if (offset == 6) {
                assertNull(labels("m1"))
                assertEquals(setOf(Gmail.UNREAD, Gmail.STARRED), labels("m2"))
                back = true
                ms.quietly { for (id in listOf("m1", "m2")) ms.move(id, "F-INBOX") }
            }
        }
        sync()
        assertTrue(back)
        for (id in listOf("m1", "m2")) assertEquals(setOf(Gmail.INBOX, Gmail.UNREAD, Gmail.STARRED), labels(id), id)
    }

    @Test
    fun `a client of another made-up Microsoft, such as one a test left running, is turned away here and reads nothing (#722)`() {
        ms.deliver(msg("m1"))
        sync()
        // Another test's Microsoft, and this test's client asking it, as one left running would once its own was gone.
        FakeMicrosoft().use { other ->
            other.deliver(msg("m1"))
            val read = AtomicInteger()
            other.afterRead = { read.incrementAndGet() }
            fun atOther(refresh: String) = OAuthToken(Kept(json.createObjectNode().put("refresh_token", refresh).put("token_uri", "${other.root}/common/oauth2/v2.0/token").put("client_id", "00000000-0000-0000-0000-000000000001").put("account", email)), keepAccess = false)
            // Nor does it take a refresh token this one gave.
            assertFailsWith<SignInEndedException> { atOther(ms.firstRefreshToken).accessToken() }
            // It has handed out an access token of its own, as many as this one has: tokens merely numbered would match.
            atOther(other.firstRefreshToken).accessToken()
            val stray = GraphClient(token, base = other.base, log = {}, maxAttempts = 1)
            assertEquals(401, assertFailsWith<GraphException> { stray.message("m1") }.status)
            assertEquals(0, read.get())
            // Nor is it counted as asked of it, nor its refresh token as one taken: each is with those refused (#731).
            // (Asked twice: once more after renewing its own sign-in, at this test's Microsoft.)
            assertEquals(listOf("GET /me/messages/m1"), other.refusedRequests.distinct())
            assertTrue(other.requests.none { it.startsWith("GET /me/messages/") }, "${other.requests}")
            assertEquals(listOf(ms.firstRefreshToken), other.refusedTokenRequests.map { it["refresh_token"] })
            assertEquals(listOf(other.firstRefreshToken), other.tokenRequests.map { it["refresh_token"] })
        }
        assertEquals(setOf("m1"), held())
    }

    @Test
    fun `an access token that stops working is renewed once, and Microsoft's new refresh token replaces the old`() {
        ms.deliver(msg("m1"))
        sync()
        val first = kept.node!!.path("refresh_token").asText()
        assertTrue(first != ms.firstRefreshToken && first in ms.refreshTokens)
        assertFalse(ms.firstRefreshToken in ms.refreshTokens)
        ms.expireAccess()
        ms.deliver(msg("m2"))
        sync()
        assertEquals(setOf("m1", "m2"), held())
        val second = kept.node!!.path("refresh_token").asText()
        assertTrue(second != first)
        // A public client: no secret ever sent.
        val asked = ms.tokenRequests + ms.refusedTokenRequests
        assertTrue(asked.none { it.containsKey("client_secret") })
        assertTrue(asked.all { it["client_id"] == "00000000-0000-0000-0000-000000000001" })
    }

    @Test
    fun `an expired refresh token ends the sign-in, signing in again is asked for, and nothing is deleted`() {
        ms.deliver(msg("m1"))
        sync()
        ms.expireAccess()
        ms.refreshError = "invalid_grant"
        val e = assertFailsWith<SignInEndedException> { sync() }
        assertEquals(SyncProblem.SIGN_IN, SyncProblem.of(e))
        assertEquals(setOf("m1"), held())
        // Microsoft's word for "sign in again" (another step, or consent), too.
        ms.refreshError = "interaction_required"
        assertEquals(SyncProblem.SIGN_IN, SyncProblem.of(assertFailsWith<SignInEndedException> { OAuthToken(kept, keepAccess = false).accessToken() }))
    }

    @Test
    fun `bodies and files come from the message's MIME, a file fetched only when wanted`() {
        val mime = (
            "Subject: Plans\r\nFrom: tess@example.com\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=\"b\"\r\n\r\n" +
                "--b\r\nContent-Type: text/plain; charset=utf-8\r\n\r\nThe plans are attached.\r\n" +
                "--b\r\nContent-Type: application/pdf; name=\"plans.pdf\"\r\nContent-Disposition: attachment; filename=\"plans.pdf\"\r\nContent-Transfer-Encoding: base64\r\n\r\n" +
                java.util.Base64.getMimeEncoder().encodeToString("%PDF-made-up".toByteArray()) + "\r\n--b--\r\n"
            ).toByteArray()
        ms.deliver(msg("m1").copy(mime = mime, hasAttachments = true))
        sync()
        val m = store.messages(listOf(Ids.message(acct, "m1"))).single()
        assertTrue(m.hasAttachments == true)
        val content = GraphContent(graph)
        val walked = content.fetch(m) { false }!!
        assertEquals("The plans are attached.", walked.text?.trim())
        val file = walked.attachments.single()
        assertEquals("plans.pdf", file.name)
        assertNull(file.data)
        val a = org.liberationdata.mail.store.AttachmentNode(id = "x", messageId = m.id, partId = file.partId, name = file.name, mimeType = file.mimeType, size = file.size)
        assertEquals("%PDF-made-up", String(content.download(m, a) { true }!!))
        // Gone from the mailbox: nothing, so the fetcher marks it.
        ms.delete("m1")
        assertNull(content.fetch(m) { false })
    }

    private val big = 300 * 1024

    /** A part of a message: [headers], and [bytes] made-up bytes of [fill], base64. */
    private fun part(headers: String, bytes: Int = big, fill: Char = 'x') =
        "$headers\r\nContent-Transfer-Encoding: base64\r\n\r\n${java.util.Base64.getMimeEncoder().encodeToString(ByteArray(bytes) { fill.code.toByte() })}\r\n"
    private fun file(name: String, bytes: Int = big, fill: Char = 'x') = part("Content-Type: application/pdf; name=\"$name\"\r\nContent-Disposition: attachment; filename=\"$name\"", bytes, fill)
    private val picture = part("Content-Type: image/png; name=\"plan.png\"\r\nContent-ID: <Plan@x>\r\nContent-Disposition: inline; filename=\"plan.png\"", fill = 'p')
    private val words = "Content-Type: text/html; charset=utf-8\r\n\r\n<p>The plans.</p><script>1</script><img src=\"cid:plan@x\">\r\n"
    private fun mixed(vararg parts: String) =
        ("Subject: Plans\r\nFrom: tess@example.com\r\nMIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=\"b\"\r\n\r\n" + parts.joinToString("") { "--b\r\n$it" } + "--b--\r\n").toByteArray()

    private fun stored(id: String) = store.messages(listOf(Ids.message(acct, id))).single()
    private fun node(m: org.liberationdata.mail.store.MessageNode, f: org.liberationdata.mail.gmail.MimeAttachment) =
        org.liberationdata.mail.store.AttachmentNode(id = "${m.id}:a:${f.partId}", messageId = m.id, partId = f.partId, providerAttachmentId = f.attachmentId, name = f.name, mimeType = f.mimeType, size = f.size, contentId = f.contentId)

    @Test
    fun `a message with large files gives its body without them, and each by its id, once (#240)`() {
        ms.attachmentPage = 2
        ms.deliver(msg("m1").copy(mime = mixed(words, picture, file("a.pdf", fill = 'a'), file("b.pdf", fill = 'b')), hasAttachments = true))
        sync()
        val m = stored("m1")
        val content = GraphContent(graph)
        val walked = content.fetch(m) { false }!!
        assertEquals(0, ms.served.get(), "no file's bytes with the body")
        assertTrue("<script>" in walked.html!!, "as it was sent: Mail makes it safe itself")
        assertNull(walked.text)
        assertEquals(listOf(Triple("plan.png", "image/png", true), Triple("a.pdf", "application/pdf", false), Triple("b.pdf", "application/pdf", false)), walked.attachments.map { Triple(it.name, it.mimeType, it.inline) })
        assertEquals(listOf('p', 'a', 'b'), walked.attachments.map { f -> content.download(m, node(m, f)) { true }!!.also { assertEquals(big, it.size) }.first().toInt().toChar() })
        assertEquals(3L * big, ms.served.get())
        assertEquals(0, ms.requests.count { it.endsWith("m1/\$value") })
        ms.delete("m1")
        assertNull(content.download(m, node(m, walked.attachments[1])) { true })
        assertNull(content.fetch(m) { false })
    }

    @Test
    fun `a message whose files are small, or that has more than a body and files, is read whole (#240)`() {
        val calendar = "Content-Type: text/calendar; charset=utf-8; method=REQUEST\r\n\r\nBEGIN:VCALENDAR\r\nEND:VCALENDAR\r\n"
        val large = file("a.pdf")
        val cases = mapOf(
            "small" to msg("m11").copy(mime = mixed(words, file("a.pdf", 1000))),
            "ics" to msg("m12").copy(mime = mixed(words, large, part("Content-Type: application/octet-stream; name=\"Meeting.ICS\"\r\nContent-Disposition: attachment", 100))),
            "message" to msg("m13").copy(mime = mixed(words, large, "Content-Type: message/rfc822\r\n\r\nSubject: Inside\r\n\r\nHello\r\n")),
            "signed" to msg("m14").copy(mime = mixed(words, large, part("Content-Type: application/pkcs7-signature; name=\"smime.p7s\"\r\nContent-Disposition: attachment", 100))),
            "meeting" to msg("m15").copy(mime = mixed(words.replace("<img src=\"cid:plan@x\">", ""), calendar, large), meeting = true),
            "draft" to msg("m16").copy(mime = mixed(words.replace("<img src=\"cid:plan@x\">", ""), large), isDraft = true),
            // A picture no file is said to be.
            "picture" to msg("m17").copy(mime = mixed(words, large)),
            "picture, unquoted" to msg("m18").copy(mime = mixed(words.replace("\"cid:plan@x\"", "cid:plan@x"), large)),
            "signed, by its name" to msg("m19").copy(mime = mixed(large, part("Content-Type: application/octet-stream; name=\"smime.p7s\"\r\nContent-Disposition: attachment", 100))),
            "PGP" to msg("m20").copy(mime = mixed(part("Content-Type: application/pgp-encrypted\r\nContent-Disposition: attachment", 10), large)),
            "words beside" to msg("m21").copy(mime = mixed(large, part("Content-Type: text/plain; name=\"ATT00001.txt\"\r\nContent-Disposition: attachment", 100))),
            "words beside, as Outlook names them" to msg("m22").copy(mime = mixed(large, part("Content-Type: text/plain; name=\"Untitled attachment 00012.txt\"\r\nContent-Disposition: attachment", 100))),
            "words beside, two dots" to msg("m24").copy(mime = mixed(large, part("Content-Type: text/plain; name=\"ATT00001..txt\"\r\nContent-Disposition: attachment", 100))),
            "calendar, by its type alone" to msg("m23").copy(mime = mixed(large, part("Content-Type: application/x-ics; name=\"event\"\r\nContent-Disposition: attachment", 100))),
        )
        cases.values.forEach { ms.deliver(it.copy(hasAttachments = true)) }
        sync()
        val content = GraphContent(graph)
        for ((what, given) in cases) {
            ms.served.set(0)
            val walked = content.fetch(stored(given.id)) { false }!!
            assertEquals(given.mime!!.size.toLong(), ms.served.get(), what)
            assertTrue(walked.attachments.none { it.partId.startsWith("f") }, what)
        }
        assertEquals(listOf("text/calendar", "application/pdf"), content.fetch(stored("m15")) { false }!!.attachments.map { it.mimeType })
        // Nor where Graph won't list them.
        ms.deliver(msg("m1").copy(mime = mixed(large), hasAttachments = true))
        sync()
        for (status in listOf(400, 403)) {
            ms.refuseAttachments = status
            assertEquals("a.pdf", GraphContent(graph).fetch(stored("m1")) { false }!!.attachments.single().name)
            assertTrue(ms.requests.last().endsWith("m1/\$value"))
        }
        // But not where Graph won't answer anything now: asked again later, not read whole for it.
        val m1 = stored("m1")
        val quick = GraphContent(GraphClient(token, base = ms.base, log = {}, maxAttempts = 1))
        val before = ms.requests.count { it.endsWith("m1/\$value") }
        for (status in listOf(401, 408, 429, 502, 503, 504)) {
            ms.refuseAttachments = status
            assertEquals(status, assertFailsWith<GraphException> { quick.fetch(m1) { false } }.status)
        }
        assertEquals(before, ms.requests.count { it.endsWith("m1/\$value") })
        // Failing at the list alone, it is read whole.
        ms.refuseAttachments = 500
        assertEquals("a.pdf", quick.fetch(m1) { false }!!.attachments.single().name)
    }

    @Test
    fun `a large file of a message read whole comes by its id, where Graph's list is sure which it is (#240)`() {
        // Only a picture in its words: Graph says it has no attachments, so it is read whole.
        ms.deliver(msg("m1").copy(mime = mixed(words, picture)))
        ms.deliver(msg("m2").copy(mime = mixed(file("a.pdf", fill = 'a'), file("a.pdf", fill = 'b')), hasAttachments = true, isDraft = true))
        sync()
        val content = GraphContent(graph)
        val m1 = stored("m1")
        val shown = content.fetch(m1) { false }!!.attachments.single()
        ms.served.set(0)
        assertEquals(big, content.download(m1, node(m1, shown)) { true }!!.size)
        assertEquals(big.toLong(), ms.served.get(), "the picture alone")
        for (status in listOf(403, 404)) {
            ms.refuseFiles = status
            assertEquals(big, content.download(m1, node(m1, shown)) { true }!!.size, "from the whole message, the file refused ($status)")
        }
        ms.refuseFiles = 0
        ms.hideContentIds = true
        assertEquals(big, content.download(m1, node(m1, shown)) { true }!!.size, "from the whole message")
        // Two of one name: whichever it was, by its part.
        val m2 = stored("m2")
        assertEquals(listOf('a', 'b'), content.fetch(m2) { false }!!.attachments.map { content.download(m2, node(m2, it)) { true }!!.first().toInt().toChar() })
        // Two called the same here, of which Graph lists one so: the one that isn't what is at its part is never the other (#594).
        ms.deliver(msg("m3").copy(mime = mixed(file("other.pdf", fill = 'a'), file("a.pdf", fill = 'b')), hasAttachments = true, isDraft = true))
        sync()
        val m3 = stored("m3")
        val same = content.fetch(m3) { false }!!.attachments.map { node(m3, it).copy(name = "a.pdf") }
        assertEquals(listOf(null, 'b'), same.map { a -> GraphContent(graph) { same }.download(m3, a) { true }?.first()?.toInt()?.toChar() })
    }

    @Test
    fun `a message whose files are all pictures in its words keeps the same ones in the store when its HTML is fetched again (#240)`() {
        val pictures = (0..3).map { part("Content-Type: image/png; name=\"p$it.png\"\r\nContent-ID: <p$it@x>\r\nContent-Disposition: inline; filename=\"p$it.png\"", 80_000) }
        ms.deliver(msg("m1").copy(mime = mixed("Content-Type: text/html\r\n\r\n" + (0..3).joinToString("") { "<img src=\"cid:p$it@x\">" } + "\r\n", *pictures.toTypedArray()), hasAttachments = true))
        sync()
        val id = Ids.message(acct, "m1")
        val source = GraphContent(graph) { store.attachmentsOf(listOf(it))[it].orEmpty() }
        org.liberationdata.mail.sync.ContentFetcher(source, store, org.liberationdata.mail.store.ContentFiles(dir.resolve("data")), null, concurrency = 1, log = {}).use { content ->
            content.bodiesNow(listOf(id))
            assertEquals(false, stored("m1").hasAttachments, "none listed")
            store.forgetHtml(listOf(id))
            content.bodiesNow(listOf(id))
            assertEquals(listOf("f.0", "f.1", "f.2", "f.3"), store.attachmentsOf(listOf(id))[id]!!.map { it.partId })
            assertEquals(80_000, content.fileNow(store.attachmentsOf(listOf(id))[id]!!.first().id)!!.second.toFile().length().toInt())
        }
    }

    @Test
    fun `a message of large files alone has no body, read apart as whole, and one of text its text (#240)`() {
        ms.deliver(msg("m1").copy(mime = mixed(file("a.pdf")), hasAttachments = true))
        ms.deliver(msg("m2").copy(mime = mixed("Content-Type: text/plain\r\n\r\nHello\r\n", file("a.pdf")), hasAttachments = true))
        sync()
        for ((id, text) in listOf("m1" to null, "m2" to "Hello")) {
            val apart = GraphContent(graph).fetch(stored(id)) { false }!!
            val whole = GraphContent(graph).fetch(stored(id).copy(hasAttachments = false)) { false }!!
            assertEquals(listOf("f.0"), apart.attachments.map { it.partId })
            assertEquals(text, apart.text?.trim())
            assertEquals(listOf(whole.text, whole.html, whole.textApart), listOf(apart.text, apart.html, apart.textApart))
        }
    }

    @Test
    fun `a file Graph won't give by its id comes from the message's MIME, where it is sure which it is (#240)`() {
        ms.deliver(msg("m1").copy(mime = mixed(words, picture, file("a.pdf", fill = 'a'), file("b.pdf", fill = 'b'), file("b.pdf", fill = 'c')), hasAttachments = true))
        sync()
        val m = stored("m1")
        val nodes = GraphContent(graph).fetch(m) { false }!!.attachments.map { node(m, it) }
        val content = GraphContent(graph) { nodes }
        ms.refuseFiles = 403
        assertEquals(listOf('p', 'a', null, null), nodes.map { content.download(m, it) { true }?.first()?.toInt()?.toChar() })
        ms.refuseFiles = 404
        assertEquals('a', content.download(m, nodes[1]) { true }!!.first().toInt().toChar())
        // Graph failing at one there is no telling in the MIME: to be tried again, not gone.
        ms.refuseFiles = 500
        val quick = GraphContent(GraphClient(token, base = ms.base, log = {}, maxAttempts = 1)) { nodes }
        assertEquals(500, assertFailsWith<GraphException> { quick.download(m, nodes[2]) { true } }.status)
        assertEquals('a', quick.download(m, nodes[1]) { true }!!.first().toInt().toChar())
        assertEquals(500, assertFailsWith<GraphException> { quick.download(m, nodes[1].copy(name = "called otherwise there.pdf")) { true } }.status)
        // Taken off the message since: not what is left there called the same, nor a picture with no name, called so here.
        ms.refuseFiles = 404
        ms.deliver(msg("m1").copy(mime = mixed(words, part("Content-Type: image/png\r\nContent-Disposition: attachment", fill = 'u'), file("b.pdf", fill = 'c')), hasAttachments = true))
        assertEquals(listOf(null, null), nodes.drop(2).map { content.download(m, it) { true } })
        assertNull(content.download(m, nodes[1].copy(name = "image.png", mimeType = "image/png")) { true })
    }

    @Test
    fun `a file of a message read whole is still that file when another has been removed from it (#594)`() {
        val nameless = { fill: Char, bytes: Int -> part("Content-Type: image/png\r\nContent-Disposition: attachment", bytes, fill) }
        val parts = listOf(file("a.pdf", 1000, 'a'), file("b.pdf", 1100, 'b'), nameless('c', 900), nameless('d', 950))
        ms.deliver(msg("m1").copy(mime = mixed(*parts.toTypedArray()), hasAttachments = true))
        sync()
        val m = stored("m1")
        val nodes = GraphContent(graph).fetch(m) { false }!!.attachments.map { node(m, it) }
        val content = GraphContent(graph) { nodes }
        fun got() = nodes.map { content.download(m, it) { true }?.first()?.toInt()?.toChar() }
        assertEquals(listOf<Char?>('a', 'b', 'c', 'd'), got())
        // Removed in Outlook: those after it move up, under the same message id.
        ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mixed(*parts.drop(1).toTypedArray()))
        assertEquals(listOf(null, 'b', null, null), got(), "the nameless ones can't be told apart by name")
        ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mixed(parts[0], parts[1], parts[3]))
        assertEquals(listOf('a', 'b', null, null), got(), "never one for another")
    }

    @Test
    fun `a file the only one of its name is still that file where the MIME is written a little differently the next time (#594)`() {
        fun mime(more: Int, id: String) = mixed(
            part("Content-Type: text/calendar; method=REQUEST", 900 + more, 'i'),
            part("Content-Type: application/pdf; name=\"a.pdf\"\r\nContent-ID: <$id@x>\r\nContent-Disposition: attachment", 1000, 'a'),
            part("Content-Type: image/png\r\nContent-ID: <c$id@x>\r\nContent-Disposition: attachment", 1000, 'c'),
            part("Content-Type: image/png\r\nContent-ID: <d$id@x>\r\nContent-Disposition: attachment", 1000, 'd'),
        )
        ms.deliver(msg("m1").copy(mime = mime(0, "1"), hasAttachments = true))
        sync()
        val m = stored("m1")
        val nodes = GraphContent(graph).fetch(m) { false }!!.attachments.map { node(m, it) }
        ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mime(60, "2"))
        val content = GraphContent(graph) { nodes }
        assertEquals(listOf('i', 'a', null, null), nodes.map { content.download(m, it) { true }?.first()?.toInt()?.toChar() }, "two of one name must be alike in all")
    }

    @Test
    fun `a message read again after a file was removed has the files it has now, each opening as itself (#600)`() {
        val nameless = { fill: Char -> part("Content-Type: image/png\r\nContent-Disposition: attachment", 900 + (fill - 'a') * 10, fill) }
        val html = "Content-Type: text/html\r\n\r\n<p>Hi</p>\r\n"
        val parts = listOf(file("a.pdf", 1000, 'a'), file("b.pdf", 1100, 'b'), nameless('c'), nameless('d'))
        ms.deliver(msg("m1").copy(mime = mixed(html, *parts.toTypedArray()), hasAttachments = true))
        sync()
        val id = Ids.message(acct, "m1")
        val source = GraphContent(graph) { store.attachmentsOf(listOf(it))[it].orEmpty() }
        val files = org.liberationdata.mail.store.ContentFiles(dir.resolve("data"))
        org.liberationdata.mail.sync.ContentFetcher(source, store, files, null, concurrency = 1, log = {}).use { content ->
            fun listed() = store.attachmentsOf(listOf(id))[id].orEmpty()
            fun opened() = listed().map { a -> content.fileNow(a.id)?.second?.toFile()?.readBytes()?.first()?.toInt()?.toChar() }
            content.bodiesNow(listOf(id))
            assertEquals(listOf<Char?>('a', 'b', 'c', 'd'), opened())
            val had = listed()
            // Removed in Outlook, and the message read again.
            ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mixed(html, *parts.drop(1).toTypedArray()))
            store.forgetHtml(listOf(id))
            content.bodiesNow(listOf(id))
            // Each under the id it had, with what was fetched of it, though at another part.
            assertEquals(had.drop(1).map { it.id to it.localPath }, listed().map { it.id to it.localPath })
            assertEquals(had.dropLast(1).map { it.partId }, listed().map { it.partId })
            assertEquals(null, store.attachment(had[0].id))
            assertEquals(listOf<Char?>('b', 'c', 'd'), opened())
            // One removed before the others were fetched: the first that isn't there has the message read again.
            listed().forEach { store.forgetFile(it.id) }
            ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mixed(html, parts[1], parts[3]))
            assertEquals(null, content.fileNow(listed()[1].id))
            content.bodiesNow(listOf(id))
            assertEquals(listOf<Char?>('b', 'd'), opened())
            // Another put in: never under an id one had, whose contents a window may still show.
            ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mixed(html, file("e.pdf", 1200, 'e'), parts[1]))
            store.forgetHtml(listOf(id))
            content.bodiesNow(listOf(id))
            assertEquals(listOf<Char?>('e', 'b'), opened())
            assertTrue(listed()[0].id !in had.map { it.id })
            assertEquals(had[1].id, listed()[1].id)
        }
    }

    @Test
    fun `a file waited for while its message is read again isn't the one that has its place then (#600)`() {
        val html = "Content-Type: text/html\r\n\r\n<p>Hi</p>\r\n"
        val (one, two) = listOf(file("a.pdf", 1000, 'a'), file("b.pdf", 1100, 'b'))
        ms.deliver(msg("m1").copy(mime = mixed(html, one, two), hasAttachments = true))
        sync()
        val id = Ids.message(acct, "m1")
        val graphs = GraphContent(graph) { store.attachmentsOf(listOf(it))[it].orEmpty() }
        var asked: () -> Unit = {}
        val source = object : org.liberationdata.mail.sync.ContentSource by graphs {
            override fun download(m: org.liberationdata.mail.store.MessageNode, a: org.liberationdata.mail.store.AttachmentNode, urgent: () -> Boolean): ByteArray? {
                asked.also { asked = {} }()
                return graphs.download(m, a, urgent)
            }
        }
        val files = org.liberationdata.mail.store.ContentFiles(dir.resolve("data"))
        org.liberationdata.mail.sync.ContentFetcher(source, store, files, null, concurrency = 1, log = {}).use { content ->
            content.bodiesNow(listOf(id))
            val first = store.attachmentsOf(listOf(id))[id].orEmpty().first()
            var second: Any? = "not asked"
            val other = Thread { second = content.fileNow(first.id) }
            asked = {
                // Asked for twice at once: the second waits for the first, and the message is read again meanwhile.
                other.start()
                val until = System.currentTimeMillis() + 10_000
                while (other.state != Thread.State.BLOCKED && System.currentTimeMillis() < until) Thread.sleep(5)
                assertEquals(Thread.State.BLOCKED, other.state)
                ms.messages["m1"] = ms.messages.getValue("m1").copy(mime = mixed(html, two))
                store.forgetHtml(listOf(id))
                content.bodiesNow(listOf(id))
            }
            content.fileNow(first.id)
            other.join(10_000)
            assertEquals(null, second)
            assertEquals(null, store.attachment(first.id))
            assertEquals(listOf("b.pdf"), store.attachmentsOf(listOf(id))[id].orEmpty().map { it.name })
        }
    }

    @Test
    fun `files just alike, one with no Content-ID now, and one of a message read apart, are right after a file was removed (#600)`() {
        val html = "Content-Type: text/html\r\n\r\n<p>Hi</p>\r\n"
        val source = GraphContent(graph) { store.attachmentsOf(listOf(it))[it].orEmpty() }
        val files = org.liberationdata.mail.store.ContentFiles(dir.resolve("data"))
        org.liberationdata.mail.sync.ContentFetcher(source, store, files, null, concurrency = 1, log = {}).use { content ->
            fun listed(m: String) = Ids.message(acct, m).let { store.attachmentsOf(listOf(it))[it].orEmpty() }
            fun opened(m: String) = listed(m).map { a -> content.fileNow(a.id)?.second?.toFile()?.readBytes()?.first()?.toInt()?.toChar() }
            fun read(m: String, vararg parts: String) {
                if (ms.messages.containsKey(m)) ms.messages[m] = ms.messages.getValue(m).copy(mime = mixed(html, *parts))
                else ms.deliver(msg(m).copy(mime = mixed(html, *parts), hasAttachments = true)).also { sync() }
                store.forgetHtml(listOf(Ids.message(acct, m)))
                content.bodiesNow(listOf(Ids.message(acct, m)))
            }
            // Two alike in all, the first removed, with another after them: the last to go from the list isn't one of them.
            val (one, two, last) = listOf(file("a.pdf", 1000, 'a'), file("a.pdf", 1000, 'b'), file("c.pdf", 1100, 'c'))
            read("m1", one, two, last)
            assertEquals(listOf<Char?>('a', 'b', 'c'), opened("m1"))
            val had = listed("m1").map { it.id }
            read("m1", two, last)
            assertEquals(listOf<Char?>('b', 'c'), opened("m1"))
            assertTrue(listed("m1")[0].id !in had, "which of the two it is can't be told")
            assertEquals(had[2], listed("m1")[1].id)
            // One with a Content-ID, and after it one with none.
            val withId = part("Content-Type: application/pdf; name=\"i.pdf\"\r\nContent-ID: <i@x>\r\nContent-Disposition: attachment", 1000, 'i')
            read("m2", withId, last)
            read("m2", last)
            assertEquals(listOf<String?>(null), listed("m2").map { it.contentId })
            // Read apart, and whole once its large file is gone.
            read("m3", one, file("large.pdf", fill = 'l'))
            assertEquals(listOf("f.0" to "a.pdf", "f.1" to "large.pdf"), listed("m3").map { it.partId to it.name })
            assertEquals('a', opened("m3").first())
            read("m3", one)
            assertEquals(listOf("a.pdf"), listed("m3").map { it.name })
            assertEquals(listOf<Char?>('a'), opened("m3"))
        }
    }

    @Test
    fun `no file has the id of one before it, all of them gone since or the message synced again, and none is fetched ahead for ever (#600)`() {
        val html = "Content-Type: text/html\r\n\r\n<p>Hi</p>\r\n"
        val source = GraphContent(graph) { store.attachmentsOf(listOf(it))[it].orEmpty() }
        val files = org.liberationdata.mail.store.ContentFiles(dir.resolve("data"))
        org.liberationdata.mail.sync.ContentFetcher(source, store, files, null, concurrency = 1, log = {}).use { content ->
            fun listed(m: String) = Ids.message(acct, m).let { store.attachmentsOf(listOf(it))[it].orEmpty() }
            fun opened(m: String) = listed(m).map { a -> content.fileNow(a.id)?.second?.toFile()?.readBytes()?.first()?.toInt()?.toChar() }
            fun read(m: String, vararg parts: String) {
                if (ms.messages.containsKey(m)) ms.messages[m] = ms.messages.getValue(m).copy(mime = mixed(html, *parts))
                else ms.deliver(msg(m).copy(mime = mixed(html, *parts), hasAttachments = true)).also { sync() }
                store.forgetHtml(listOf(Ids.message(acct, m)))
                content.bodiesNow(listOf(Ids.message(acct, m)))
            }
            // Its only file removed, then another put in where that was.
            read("m1", file("a.pdf", 1000, 'a'))
            val a = listed("m1").single()
            read("m1")
            assertEquals(emptyList(), listed("m1"))
            read("m1", file("b.pdf", 1100, 'b'))
            val b = listed("m1").single()
            assertEquals("b.pdf" to a.partId, b.name to b.partId)
            assertTrue(b.id != a.id)
            // The message gone from here and come again, with another file.
            store.deleteMessages(listOf(Ids.message(acct, "m1")))
            ms.deliver(ms.messages.getValue("m1").copy(mime = mixed(html, file("c.pdf", 1200, 'c'))))
            sync()
            content.bodiesNow(listOf(Ids.message(acct, "m1")))
            assertEquals("c.pdf", listed("m1").single().name)
            assertTrue(listed("m1").single().id !in setOf(a.id, b.id))
            // Not to be had where they were, as one before them went: had where they are, so fetched ahead again.
            val nameless = { fill: Char, bytes: Int -> part("Content-Type: image/png\r\nContent-Disposition: attachment", bytes, fill) }
            read("m2", file("a.pdf", 1000, 'a'), nameless('c', 900), nameless('d', 950))
            ms.messages["m2"] = ms.messages.getValue("m2").copy(mime = mixed(html, nameless('c', 900), nameless('d', 950)))
            assertEquals(listOf<Char?>(null, null, null), opened("m2"))
            assertEquals(listOf<Boolean?>(true, true, true), listed("m2").map { it.failed })
            content.bodiesNow(listOf(Ids.message(acct, "m2")))
            assertEquals(listOf<Boolean?>(null, null), listed("m2").map { it.failed })
            assertEquals(listOf<Char?>('c', 'd'), opened("m2"))
            // Two of one name whose Content-IDs are others each time they are read: new ones each time, but asked for ahead once.
            fun named(n: Int) = listOf('e', 'f').map { part("Content-Type: image/png\r\nContent-ID: <$it$n@x>\r\nContent-Disposition: attachment", 1000, it) }.toTypedArray()
            read("m3", *named(1))
            ms.messages["m3"] = ms.messages.getValue("m3").copy(mime = mixed(html, *named(2)))
            assertEquals(listOf<Char?>(null, null), opened("m3"))
            content.bodiesNow(listOf(Ids.message(acct, "m3")))
            assertEquals(listOf<String?>("e2@x", "f2@x"), listed("m3").map { it.contentId })
            assertEquals(listOf<Boolean?>(true, true), listed("m3").map { it.failed })
        }
    }

    @Test
    fun `a message read again is read the way it was, its files where they were (#240)`() {
        ms.deliver(msg("m1").copy(mime = mixed(words, picture, file("a.pdf", fill = 'a'), file("b.pdf", fill = 'b')), hasAttachments = true))
        sync()
        val m = stored("m1")
        val first = GraphContent(graph).fetch(m) { false }!!.attachments
        // Kept in another order than Graph lists them, and one it lists now that wasn't there.
        val held = listOf(node(m, first[2]).copy(partId = "f.0"), node(m, first[0]).copy(partId = "f.4"))
        assertEquals(listOf("plan.png" to "f.4", "a.pdf" to "f.5", "b.pdf" to "f.0"), GraphContent(graph) { held }.fetch(m) { false }!!.attachments.map { it.name to it.partId })
        // The store may have it without files, as all are small pictures in its words: apart again.
        val had = first.map { node(m, it) }
        fun again(m: org.liberationdata.mail.store.MessageNode) = GraphContent(graph) { had }.fetch(m) { false }!!
        assertEquals(first, again(m.copy(hasAttachments = false)).attachments)
        // Graph won't list them: whole, with the files as the MIME has them.
        ms.refuseAttachments = 400
        assertEquals(listOf("plan.png" to "1", "a.pdf" to "2", "b.pdf" to "3"), again(m).attachments.map { it.name to it.partId })
        assertTrue("The plans." in again(m).html!!)
        ms.refuseAttachments = 0
        // Read whole before this Mail: whole again, so its files aren't listed twice.
        val whole = listOf(node(m, first[1]).copy(partId = "2", providerAttachmentId = "2"))
        assertEquals(listOf("1", "2", "3"), GraphContent(graph) { whole }.fetch(m) { false }!!.attachments.map { it.partId })
    }

    @Test
    fun `what a message calls those it went to is kept, and asked for again once for mail stored before that, newest first (#104)`() {
        for (i in 1..3) ms.deliver(msg("m$i").apply { to = listOf(email to "Me at work", "bo@example.com" to null); cc = listOf("kim@example.com" to "Kim, of m$i") })
        sync()
        fun names() = listOf("m1", "m2", "m3").map { id -> store.messages(listOf(Ids.message(acct, id))).single().let { it.toNames to it.ccNames } }
        val given = (1..3).map { listOf("Me at work", "") to listOf("Kim, of m$it") }
        assertEquals(given, names())
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        ms.messages.remove("m2")
        val before = ms.requests.size
        fun asked() = ms.requests.drop(before).map { it.substringAfterLast('/') }
        sync()
        assertEquals(emptyList(), asked().filter { it in setOf("m1", "m2", "m3") }, "never in a round")
        fun read() = NamesAgain(store, acct, GraphNames(graph), retryMillis = 1).run({ false }) {}
        read()
        read()
        assertEquals(listOf("m3", "m2", "m1"), asked().filter { it in setOf("m1", "m2", "m3") })
        assertEquals(listOf(given[0], listOf("", "") to listOf(""), given[2]), names(), "one gone gives none, and isn't asked for again")
    }

    @Test
    fun `a message Graph refuses for good gives no names, and one it can't give now is asked for twice, then passed over until the next start (#376)`() {
        for (i in 1..3) ms.deliver(msg("m$i").apply { to = listOf("bo@example.com" to "Bobby") })
        sync()
        fun names() = listOf("m1", "m2", "m3").map { store.messages(listOf(Ids.message(acct, it))).single().toNames }
        store.execForTest("MATCH (m:Message) SET m.toNames = null, m.ccNames = null", emptyMap())
        ms.refused["m3"] = 409
        ms.refused["m2"] = 400
        fun read() = NamesAgain(store, acct, GraphNames(graph), retryMillis = 1, log = { logged += it }).run({ false }) {}
        read()
        assertEquals(listOf(listOf("Bobby"), listOf(""), null), names())
        assertEquals(2, logged.count { "To and Cc" in it })
        ms.refused.clear()
        read()
        assertEquals(listOf("Bobby"), names()[2])
    }

    @Test
    fun `Graph failing is asked three times for a message's names, not on into the next round (#376)`() {
        ms.refused["m1"] = 503
        assertEquals(503, assertFailsWith<GraphException> { graph.recipients("m1") }.status)
        assertEquals(3, ms.requests.count { it.substringAfterLast('/') == "m1" })
    }

    @Test
    fun `signing out that stopped partway, wherever, and signed in to again, ends with exactly Outlook's mail (#678)`() {
        for (i in 1..7) ms.deliver(msg("m$i"))
        ms.deliver(msg("a8", "F-ARCHIVE"))
        ms.deliver(msg("d9", "F-DRAFTS"))
        for ((round, parts) in listOf(0, 1, 3).withIndex()) {
            sync()
            var n = 0
            assertFailsWith<IllegalStateException> {
                store.removeMessages(acct, batch = 2, named = { if (parts == 0) error("stopped") }) { _, _ -> if (++n == parts) error("stopped") }
            }
            // Meanwhile, in a listing Mail no longer has the link of: one read, one deleted, one come.
            ms.messages["m${round + 1}"]!!.isRead = true
            ms.delete("m${7 - round}")
            ms.deliver(msg("n${20 + round}"))
            sync()
            assertEquals(ms.messages.keys.toSet(), held(), "$parts")
            assertEquals(ms.messages.size, store.held(acct).size, "$parts")
            for ((id, m) in ms.messages) if (m.folder != "F-DRAFTS") assertEquals(!m.isRead, Gmail.UNREAD in labels(id)!!, "$parts: $id")
            store.keepListings()
            assertEquals(ms.messages.values.count { it.folder == "F-INBOX" }.toLong(), store.placeCount(acct, Place.INBOX))
            assertTrue(store.folders(acct).all { it.delta != null && it.relisting == null && it.complete == true })
        }
    }
}
