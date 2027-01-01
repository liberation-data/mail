package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Did
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Steps
import org.liberationdata.mail.gmail.ThreadChanger
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.RateLimiter
import org.liberationdata.mail.gmail.ThreadChanges
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Splits
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Collections
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * POST /api/threads/change: behind the secret, each thread changed in its own account's Gmail (a made-up one on
 * localhost), and every thread that couldn't be named with why, never with what Gmail answered.
 */
class ApiChangesTest {
    private val dir = Files.createTempDirectory("api-changes-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val secret = "s".repeat(64)
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val accounts = Accounts(
        store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {},
    )
    private val ada = Ids.account("ada@example.org")
    private val bob = Ids.account("bob@example.org")
    private val eve = Ids.account("eve@example.org")
    private val gmail = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(
        store, null, port, secret = secret, accounts = accounts,
        // Ada's changes go to the made-up Gmail; Bob is signed in, but has no Gmail to change.
        changesOf = { a -> if (a == ada) ThreadChanges(store, adaGmail()) else null },
    )

    private fun adaGmail(): GmailClient {
        val token = dir.resolve("token.json")
        Files.writeString(token, """{"token":"t","refresh_token":"r","token_uri":"http://127.0.0.1:1/none","client_id":"c","client_secret":"s","expiry":"2999-01-01T00:00:00Z"}""")
        return GmailClient(OAuthToken(token), RateLimiter(1e6, burst = 1e6), base = "http://127.0.0.1:${gmail.address.port}/gmail")
    }

    init {
        gmail.createContext("/gmail") { ex ->
            ex.use {
                val call = "${it.requestMethod} ${it.requestURI.path.removePrefix("/gmail")}"
                calls += call
                // t2's answer isn't JSON, and holds what an error must never repeat.
                val body = when (call) {
                    "POST /threads/t2/modify" -> "token=at-secret Dear Ada"
                    "GET /threads/t1" -> """{"messages":[{"id":"mt1","labelIds":["INBOX"]}]}"""
                    else -> "{}"
                }
                val bytes = body.toByteArray()
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.write(bytes)
            }
        }
        gmail.start()
        accounts.migrate(dir.resolve("no-token.json"))
        for (email in listOf("ada@example.org", "bob@example.org")) {
            accounts.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt").put("token", "at")))
        }
        for ((acct, t) in listOf(ada to "t1", ada to "t2", bob to "t1", eve to "t1")) {
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m$t", t, listOf("INBOX", "UNREAD"), "hi", 1000, 100, "text/plain", mapOf("from" to "Tess <tess@example.com>", "to" to Ids.emailOf(acct), "subject" to "Hi")))))
        }
        server.start()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop()
        gmail.stop(0)
        store.close()
        dir.deleteRecursively()
    }

    private fun change(body: String, withSecret: Boolean = true, type: String = "application/json", at: Int = port): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$at/api/threads/change"))
            .POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", type)
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Test
    fun `only the app changes mail, with JSON that names 1 to 500 threads and a change Mail can make`() {
        val one = """{"threads":["${Ids.thread(ada, "t1")}"],"unread":false}"""
        assertEquals(403, change(one, withSecret = false).first)
        assertEquals(415, change(one, type = "text/plain").first)
        assertEquals(400, change("not json").first)
        assertEquals(400, change("""{"threads":[],"unread":false}""").first)
        assertEquals(400, change("""{"threads":${(1..501).map { "\"x$it\"" }},"unread":false}""").first)
        assertEquals(400, change("""{"threads":["${Ids.thread(ada, "t1")}"],"mailbox":"elsewhere"}""").first)
        assertTrue(calls.isEmpty())
    }

    private fun post(path: String, body: String, withSecret: Boolean = true): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Test
    fun `Move to a new conversation and its Undo, only by the app, only for the accounts shown, and nothing at Gmail`() {
        for ((acct, id, at) in listOf(Triple(ada, "a1", 1000L), Triple(ada, "a2", 2000L), Triple(eve, "e1", 1000L), Triple(eve, "e2", 2000L))) {
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage(id, "t3", listOf("INBOX"), "hi", at, 100, "text/plain", mapOf("from" to "Tess <tess@example.com>", "to" to Ids.emailOf(acct), "subject" to "Hi")))))
        }
        val a2 = """{"message":"${Ids.message(ada, "a2")}"}"""
        assertEquals(403, post("/api/conversations/split", a2, withSecret = false).first)
        assertEquals(400, post("/api/conversations/split", """{"message":7}""").first)
        // Eve's mail isn't shown (no account): neither split nor joined from here.
        assertEquals(404, post("/api/conversations/split", """{"message":"${Ids.message(eve, "e2")}"}""").first)
        assertTrue(store.splitsOf(listOf(eve)).isEmpty())
        assertEquals(409, post("/api/conversations/split", """{"message":"${Ids.message(ada, "a1")}"}""").first)
        val (status, done) = post("/api/conversations/split", a2)
        assertEquals(200, status)
        assertEquals(Ids.message(ada, "a2"), done["split"])
        // The split-off part says so, for the window to offer Move back after it loads again; the rest doesn't.
        val parts = server.render(store.threadsById((done["threads"] as List<*>).map { it as String }.toSet()))
        assertEquals(mapOf(Ids.thread(ada, "t3") to null, Splits.part(Ids.thread(ada, "t3"), Ids.message(ada, "a2")) to Ids.message(ada, "a2")), parts.associate { it.id to it.split })
        assertEquals(403, post("/api/conversations/rejoin", """{"split":"${done["split"]}"}""", withSecret = false).first)
        assertEquals(1, store.splitsOf(listOf(ada)).size)
        assertEquals(200, post("/api/conversations/rejoin", """{"split":"${done["split"]}"}""").first)
        assertTrue(store.splitsOf(listOf(ada)).isEmpty())
        assertTrue(calls.isEmpty(), "nothing at Gmail: $calls")
    }

    @Test
    fun `a thread's JSON marks the message that starts its conversation, by the reply graph, not the date`() {
        // The reply's clock ran slow: it is dated before the message it answers.
        val headers = mapOf("from" to "Tess <tess@example.com>", "to" to "ada@example.org", "subject" to "Hi", "message-id" to "<r@x>")
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("r", "t4", listOf("INBOX"), "hi", 5000L, 100, "text/plain", headers))))
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("k", "t4", listOf("INBOX"), "re", 1000L, 100, "text/plain",
            headers + mapOf("subject" to "Re: Hi", "message-id" to "<k@x>", "in-reply-to" to "<r@x>", "references" to "<r@x>")))))
        val rendered = server.render(store.threadsById(setOf(Ids.thread(ada, "t4"))), starts = true).single()
        assertEquals(mapOf(Ids.message(ada, "k") to false, Ids.message(ada, "r") to true), rendered.messages.associate { it.id to it.first })
        assertEquals(409, post("/api/conversations/split", """{"message":"${Ids.message(ada, "r")}"}""").first)
    }

    @Test
    fun `the mark is worked out only for threads fetched by id or alone, not for list pages, which leave it out`() {
        val headers = mapOf("from" to "Tess <tess@example.com>", "to" to "ada@example.org", "subject" to "Hi", "message-id" to "<r@x>")
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("r", "t4", listOf("INBOX"), "hi", 1000L, 100, "text/plain", headers))))
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("k", "t4", listOf("INBOX"), "re", 2000L, 100, "text/plain",
            headers + mapOf("subject" to "Re: Hi", "message-id" to "<k@x>", "in-reply-to" to "<r@x>", "references" to "<r@x>")))))
        fun get(path: String): Map<String, Any?> = json.readValue(http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).GET().build(), HttpResponse.BodyHandlers.ofString()).body())
        @Suppress("UNCHECKED_CAST")
        fun marks(thread: Map<String, Any?>) = (thread["messages"] as List<Map<String, Any?>>).associate { it["id"] to if ("first" in it) it["first"] else "absent" }
        @Suppress("UNCHECKED_CAST")
        fun threads(page: Map<String, Any?>) = (page["threads"] as List<Map<String, Any?>>).filter { it["id"] == Ids.thread(ada, "t4") }
        val (r, k) = Ids.message(ada, "r") to Ids.message(ada, "k")
        assertEquals<Map<Any?, Any?>>(mapOf(r to "absent", k to "absent"), marks(threads(get("/api/threads?place=inbox")).single()))
        assertEquals<Map<Any?, Any?>>(mapOf(r to true, k to false), marks(threads(get("/api/threads?ids=${Ids.thread(ada, "t4")}")).single()))
        assertEquals<Map<Any?, Any?>>(mapOf(r to true, k to false), marks(get("/api/threads/${Ids.thread(ada, "t4")}")))
    }

    @Test
    fun `a change that finds the sign-in withdrawn says to sign in again, and a passing failure to try again, with no class names`() {
        val logged = Collections.synchronizedList(mutableListOf<String>())
        fun said(e: Exception): String {
            val at = ServerSocket(0).use { it.localPort }
            val changer = object : ThreadChanger { override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (org.liberationdata.mail.gmail.Did) -> Unit) = throw e
                override fun undo(did: List<org.liberationdata.mail.gmail.Did>, deadline: Long?) = throw e
            }
            val failing = ApiServer(store, null, at, secret = secret, accounts = accounts, changesOf = { changer }, log = { logged += it })
            failing.start()
            try {
                val (status, body) = change("""{"threads":["${Ids.thread(ada, "t1")}"],"unread":false}""", at = at)
                assertEquals(200, status)
                @Suppress("UNCHECKED_CAST") return (body["failed"] as List<Map<String, String>>).single().getValue("error")
            } finally {
                failing.stop()
            }
        }
        val ended = "Gmail no longer accepts Mail's sign-in. Sign in to ada@example.org again in Settings › Accounts."
        assertEquals(ended, said(SignInEndedException("Refreshing the OAuth token failed: HTTP 400 invalid_grant")))
        assertEquals(ended, said(GmailException(401, "Gmail HTTP 401: authError")))
        assertEquals("Mail couldn't reach Gmail. Try again in a moment.", said(java.net.ConnectException("secret")))
        assertEquals("Mail couldn't make the change. Try again in a moment.", said(IllegalStateException("Refreshing the OAuth token failed: HTTP 503 ")))
        // The kind of failure is in the log, without its words.
        assertEquals(listOf("SignInEndedException", "GmailException", "ConnectException", "IllegalStateException").map { "A change to ada@example.org failed ($it)" }, logged.toList())
    }

    @Test
    fun `changes each thread in its account's Gmail, and names those it couldn't, with why`() {
        val ids = listOf(Ids.thread(ada, "t1"), Ids.thread(ada, "t2"), Ids.thread(bob, "t1"), Ids.thread(eve, "t1"), "gmail:nobody")
        val (status, body) = change(json.writeValueAsString(mapOf("threads" to ids, "unread" to false)))
        assertEquals(200, status)
        assertTrue("POST /threads/t1/modify" in calls)
        @Suppress("UNCHECKED_CAST") val failed = (body["failed"] as List<Map<String, String>>).associate { it["id"] to it["error"] }
        assertEquals<Map<String?, String?>>(
            mapOf(
                ids[1] to "Mail couldn't reach Gmail. Try again in a moment.",
                ids[2] to "Mail isn't signed in to bob@example.org.",
                // Eve's mail isn't shown (no account): as good as gone.
                ids[3] to "That conversation is gone.",
                ids[4] to "That conversation is gone.",
            ),
            failed,
        )
        assertFalse(failed.values.any { "secret" in it!! || "Dear" in it })
    }

    @Test
    fun `threads not reached in time fail untouched, so nothing changes after the window has put them back`() {
        val late = ServerSocket(0).use { it.localPort }
        val slow = ApiServer(store, null, late, secret = secret, accounts = accounts, changesOf = { ThreadChanges(store, adaGmail()) }, changeWithin = java.time.Duration.ZERO)
        slow.start()
        try {
            val ids = listOf(Ids.thread(ada, "t1"), Ids.thread(ada, "t2"))
            val (status, body) = change(json.writeValueAsString(mapOf("threads" to ids, "mailbox" to "archive")), at = late)
            assertEquals(200, status)
            assertEquals(listOf(ids[0] to ThreadChanges.TOO_SLOW, ids[1] to ThreadChanges.TOO_SLOW), (body["failed"] as List<*>).map { (it as Map<*, *>)["id"] to it["error"] })
            assertTrue(calls.isEmpty())
        } finally {
            slow.stop()
        }
    }

    @Test
    fun `Undo names a step and takes back only what it did, once, and one Mail doesn't know is said to be forgotten`() {
        val t = Ids.thread(ada, "t1")
        assertEquals(emptyList<Any>(), change("""{"threads":["$t"],"unread":false,"step":"s1"}""").second["failed"])
        calls.clear()
        assertEquals(200 to mapOf<String, Any?>("failed" to emptyList<Any>()), change("""{"threads":["$t"],"undo":"s1"}"""))
        assertEquals(listOf("POST /messages/mt1/modify"), calls.filter { !it.startsWith("GET ") })
        calls.clear()
        assertEquals(emptyList<Any>(), change("""{"threads":["$t"],"undo":"s1"}""").second["failed"])
        assertEquals(emptyList(), calls.toList())
        assertEquals(listOf(mapOf("id" to t, "error" to "Can’t undo this now: Mail restarted since.", "forgotten" to true)), change("""{"threads":["$t"],"undo":"s2"}""").second["failed"])
        assertEquals(emptyList(), calls.toList())
    }

    @Test
    fun `Undo of a step refused as the conversation was gone has nothing to take back, and isn't said to have failed (#859)`() {
        val gone = Ids.thread(ada, "nowhere")
        assertEquals(listOf(mapOf("id" to gone, "error" to "That conversation is gone.", "gone" to true)), change("""{"threads":["$gone"],"mailbox":"archive","step":"s1"}""").second["failed"])
        assertEquals(emptyList<Any>(), change("""{"threads":["$gone"],"undo":"s1"}""").second["failed"])
        assertEquals(emptyList(), calls.toList())
    }

    @Test
    fun `Undo of a step refused as it was too slow, or its account isn't signed in, has nothing to take back either (#859)`() {
        val late = ServerSocket(0).use { it.localPort }
        val slow = ApiServer(store, null, late, secret = secret, accounts = accounts, changesOf = { ThreadChanges(store, adaGmail()) }, changeWithin = java.time.Duration.ZERO)
        slow.start()
        try {
            for ((id, at, why) in listOf(Triple(Ids.thread(ada, "t1"), late, ThreadChanges.TOO_SLOW), Triple(Ids.thread(bob, "t1"), port, "Mail isn't signed in to bob@example.org."))) {
                assertEquals(listOf(mapOf("id" to id, "error" to why)), change("""{"threads":["$id"],"mailbox":"archive","step":"s1"}""", at = at).second["failed"])
                assertEquals(emptyList<Any>(), change("""{"threads":["$id"],"undo":"s1"}""", at = at).second["failed"])
            }
            assertEquals(emptyList(), calls.toList())
        } finally {
            slow.stop()
        }
    }

    @Test
    fun `Undo of Not junk finds the message in the conversation it went back to, once, and only for an account shown (#856)`() {
        val message = Ids.message(ada, "j1")
        fun junkOf(acct: String) = Splits.junk(Ids.thread(acct, "t1"))
        for (acct in listOf(ada, eve)) store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("j1", "t1", listOf("SPAM"), "win", 2000, 100, "text/plain", mapOf("from" to "Win <win@example.net>", "subject" to "Hi")))))
        val undone = Collections.synchronizedList(mutableListOf<String>())
        var fails: Exception? = null
        val changer = object : ThreadChanger {
            override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) {
                did(Did(message, "j1", setOf("INBOX"), setOf("SPAM")))
                store.setLabels(ada, mapOf(message to setOf("INBOX")))
            }
            override fun undo(did: List<Did>, deadline: Long?) {
                fails?.let { throw it }
                undone += did.map { it.message }
            }
        }
        val at = ServerSocket(0).use { it.localPort }
        var shown = setOf(ada)
        val api = ApiServer(store, null, at, secret = secret, accounts = accounts, changesOf = { a -> changer.takeIf { a in shown } })
        api.start()
        try {
            val junk = junkOf(ada)
            assertEquals(emptyList<Any>(), change("""{"threads":["$junk"],"mailbox":"inbox","step":"s1"}""", at = at).second["failed"])
            assertEquals(null, store.thread(junk))
            // Signed out of for now: said so, and still to be undone.
            shown = emptySet()
            assertEquals("Mail isn't signed in to ada@example.org.", ((change("""{"threads":["$junk"],"undo":"s1"}""", at = at).second["failed"] as List<*>).single() as Map<*, *>)["error"])
            shown = setOf(ada)
            // Offline: said so, not that it is gone (#859), and still to be undone.
            fails = java.net.ConnectException()
            assertEquals(listOf(mapOf("id" to junk, "error" to "Mail couldn't reach Gmail. Try again in a moment.")), change("""{"threads":["$junk"],"undo":"s1"}""", at = at).second["failed"])
            // Found gone as it was asked of the provider: marked so.
            fails = ChangeFailedException("Gone from there.", gone = true)
            assertEquals(listOf(mapOf("id" to junk, "error" to "Gone from there.", "gone" to true)), change("""{"threads":["$junk"],"undo":"s1"}""", at = at).second["failed"])
            fails = null
            // Asked twice (the answer was lost): nothing more to do, and not said to have failed.
            repeat(2) { assertEquals(emptyList<Any>(), change("""{"threads":["$junk"],"undo":"s1"}""", at = at).second["failed"]) }
            assertEquals(listOf(message), undone.toList())
            // A step Mail doesn't know, of a thread that is no more: not said to be gone, as Mail can't tell (#859). An account not shown is.
            for ((id, step, why) in listOf(
                Triple(junk, "s2", mapOf("error" to Steps.FORGOTTEN, "forgotten" to true)),
                Triple(junkOf(eve), "s1", mapOf("error" to "That conversation is gone.", "gone" to true)),
            )) {
                assertEquals(listOf(mapOf("id" to id) + why), change("""{"threads":["$id"],"undo":"$step"}""", at = at).second["failed"])
            }
        } finally {
            api.stop()
        }
    }

    @Test
    fun `Undo that left a message moved since says so, marked as taken back for the rest, once (#353)`() {
        val t = Ids.thread(ada, "t1")
        val at = ServerSocket(0).use { it.localPort }
        val changer = object : ThreadChanger {
            override fun apply(threadId: String, change: ThreadChange, deadline: Long?, did: (Did) -> Unit) = did(Did("m", "p"))
            override fun undo(did: List<Did>, deadline: Long?) = throw ChangeFailedException(Steps.MOVED_SINCE)
        }
        val left = ApiServer(store, null, at, secret = secret, accounts = accounts, changesOf = { changer })
        left.start()
        try {
            change("""{"threads":["$t"],"mailbox":"archive","step":"s1"}""", at = at)
            assertEquals(listOf(mapOf("id" to t, "error" to Steps.MOVED_SINCE, "left" to true)), change("""{"threads":["$t"],"undo":"s1"}""", at = at).second["failed"])
            // Asked again (the answer was lost), the rest isn't taken back a second time.
            assertEquals(emptyList<Any>(), change("""{"threads":["$t"],"undo":"s1"}""", at = at).second["failed"])
        } finally {
            left.stop()
        }
    }

    @Test
    fun `a thread's JSON gives what each message calls those it went to, apart from the name last seen for them (#104)`() {
        fun said(id: String, to: String, cc: String, at: Long) = store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage(id, "t5", listOf("INBOX"), "hi", at, 100, "text/plain",
            mapOf("from" to "Tess <tess@example.com>", "to" to to, "cc" to cc, "subject" to "Hi")))))
        said("n1", "Kimmy <kim@example.com>, bo@example.com", "Lee <lee@example.com>", 1000L)
        said("n2", "Kim Park <kim@example.com>", "", 2000L)
        val (one, two) = server.render(store.threadsById(setOf(Ids.thread(ada, "t5")))).single().messages
        assertEquals(listOf(PersonJson("kim@example.com", "Kim Park", "Kimmy"), PersonJson("bo@example.com", null, null)), one.to)
        assertEquals(listOf(PersonJson("lee@example.com", "Lee", "Lee")), one.cc)
        assertEquals(listOf(PersonJson("kim@example.com", "Kim Park", "Kim Park")), two.to)
        assertEquals("""{"email":"bo@example.com","name":null}""", json.writeValueAsString(one.to[1]))
    }
}
