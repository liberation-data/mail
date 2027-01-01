package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.accounts.with
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.imap.ImapFolders
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.invites.MadeUpInvites
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.FolderNode
import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.search.SmartMailboxes
import org.liberationdata.mail.store.QuietRules
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MessageNode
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The API over two accounts: every account's mail together, the account writes behind the secret, sends from the right one. */
class ApiAccountsTest {
    private val dir = Files.createTempDirectory("api-accounts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val secret = "s".repeat(64)
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, SendRequest>>())
    private val files = ContentFiles(dir)
    private val secrets = MemorySecrets()
    private val accounts = Accounts(
        store, secrets, AccountList(dir.resolve("accounts.json")), files, null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, quietRules = { rules.get() },
        pictureSources = listOf(org.liberationdata.mail.pictures.Gravatar(connect = { _, _ -> error("never asked") }), org.liberationdata.mail.pictures.DomainIcons(connect = { _, _ -> error("never asked") })),
        outboxFor = { _, _, _ ->
            object : Outbox {
                override fun send(account: String, request: SendRequest): String { sent += account to request; return "sent1" }
                // Someone else's that Ada may send as, among what Gmail sends as for her.
                override fun addresses(account: String) = super.addresses(account) + if (account == ada) setOf("manager@example.org") else emptySet()
            }
        },
    )
    private val ada = Ids.account("ada@example.org")
    private val bob = Ids.account("bob@example.org")
    private val port = ServerSocket(0).use { it.localPort }
    /** How often the service was asked to stop. */
    private val stops = java.util.concurrent.atomic.AtomicInteger()
    private val rules = QuietRules(null).also { r -> store.quietRules = { r.get().rules } }
    private val server = ApiServer(store, null, port, files = files, secret = secret, accounts = accounts, smartMailboxes = SmartMailboxes(null), quietRules = rules, stopService = { stops.incrementAndGet() })

    init {
        accounts.migrate(dir.resolve("no-token.json"))
        for ((acct, email, at) in listOf(Triple(ada, "ada@example.org", 1000L), Triple(bob, "bob@example.org", 2000L))) {
            accounts.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt").put("token", "at")))
            store.saveFetched(acct, listOf(Mapping.parse(acct, GmailMessage("m1", "t1", listOf("INBOX"), "hi", at, 100, "text/plain", mapOf("from" to "Tess <tess@example.com>", "to" to email, "subject" to "To $email")))))
        }
        server.start()
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8)

    private fun call(method: String, path: String, body: String? = null, withSecret: Boolean = true): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) req.header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Test
    fun `smart mailboxes are kept as put, by the app alone, and not over another window's change (#7)`() {
        val path = "/api/smart-mailboxes"
        assertEquals(200 to mapOf<String, Any?>("rev" to 0, "mailboxes" to emptyList<Any>()), call("GET", path, withSecret = false))
        val one = """{"rev":0,"mailboxes":[{"id":"a","name":"Receipts","words":"receipts from this year"}]}"""
        assertEquals(403, call("PUT", path, one, withSecret = false).first)
        for (bad in listOf("[]", "{}", """{"rev":0}""", """{"rev":0,"mailboxes":[{"id":"a"}]}""", """{"rev":0,"mailboxes":[null]}""", """{"rev":0,"mailboxes":[{"id":"a","name":null,"words":"x"}]}""", """{"rev":"0","mailboxes":[]}""", one.replace("Receipts", " "))) assertEquals(400, call("PUT", path, bad).first, bad)
        val kept = mapOf<String, Any?>("rev" to 1, "mailboxes" to listOf(mapOf("id" to "a", "name" to "Receipts", "words" to "receipts from this year", "trash" to false)))
        assertEquals(200 to kept, call("PUT", path, one))
        assertEquals(409 to kept, call("PUT", path, """{"rev":0,"mailboxes":[]}"""))
        assertEquals(200 to kept, call("GET", path))
        val too = call("PUT", path, one.replace("\"rev\":0", "\"rev\":1").replace("}]", ",\"trash\":true}]")).second
        @Suppress("UNCHECKED_CAST") assertEquals(listOf(true), (too["mailboxes"] as List<Map<String, Any?>>).map { it["trash"] })
    }

    @Test
    fun `a rule made or removed has each Gmail account's filing look at once, with no sync between (#428)`() {
        val looked = java.util.concurrent.LinkedBlockingQueue<String>()
        val workers = listOf(ada, bob).map { id ->
            // Stopped before it asks Gmail anything.
            Thread.ofPlatform().daemon().start {
                runCatching { accounts.run(id)!!.quiet!!.run { looked += id; throw org.liberationdata.mail.sync.SyncStoppedException() } }
            }
        }
        assertEquals(200, call("POST", "/api/quiet-rules/change", "{\"rules\":[]}").first)
        assertNull(looked.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS), "asking what a change would do starts nothing")
        assertEquals(200, call("PUT", "/api/quiet-rules", "{\"rev\":0,\"rules\":[{\"id\":\"a\",\"from\":\"tess@example.org\",\"gmail\":true}]}").first)
        assertEquals(setOf(ada, bob), List(2) { looked.poll(10, java.util.concurrent.TimeUnit.SECONDS) }.toSet())
        workers.forEach { it.join(10_000) }
    }

    @Test
    fun `a rule made after the others were lost doesn't have what they moved put back (#428)`() {
        // Moved by a rule, whose file was found damaged only after the start: none were ever made, by what there is.
        accounts.quietMoved.done(ada, Ids.thread(ada, "t1"), Ids.message(ada, "m1"))
        assertEquals(200, call("PUT", "/api/quiet-rules", "{\"rev\":0,\"rules\":[{\"id\":\"a\",\"from\":\"@shop.example\",\"gmail\":true}]}").first)
        assertEquals(emptyList(), accounts.quietMoved.all())
        // Made by a rule there is, it stays.
        accounts.quietMoved.done(ada, Ids.thread(ada, "t1"), Ids.message(ada, "m1"))
        assertEquals(200, call("PUT", "/api/quiet-rules", "{\"rev\":1,\"rules\":[]}").first)
        assertEquals(1, accounts.quietMoved.all().size)
    }

    @Test
    fun `rules over Quiet are kept as put, by the app alone, and the lists sorted by them as it answers (#428)`() {
        val path = "/api/quiet-rules"
        val tess = "tess@example.org"
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("q1", "tq", listOf("INBOX", "CATEGORY_UPDATES"), "hi", 3000L, 100, "text/plain", mapOf("from" to tess, "to" to "ada@example.org", "subject" to "Accounts", "message-id" to "<q1@example.org>")))))
        @Suppress("UNCHECKED_CAST") fun inbox() = (call("GET", "/api/threads?place=inbox").second["threads"] as List<Map<String, Any?>>).map { it["id"] }
        assertEquals(200 to mapOf<String, Any?>("rev" to 0, "back" to 0, "rules" to emptyList<Any>()), call("GET", path, withSecret = false))
        val one = "{\"rev\":0,\"rules\":[{\"id\":\"a\",\"from\":\"$tess\",\"madeAt\":7,\"gmail\":true}]}"
        // Asked about before it is kept: that changes nothing.
        assertEquals(403, call("POST", "$path/change", one, withSecret = false).first)
        for (bad in listOf("{}", "{\"rules\":[{\"id\":\"a\"}]}", "{\"rules\":[null]}")) assertEquals(400, call("POST", "$path/change", bad).first, bad)
        assertEquals(200 to mapOf<String, Any?>("moves" to 1, "back" to 0, "kept" to 0), call("POST", "$path/change", one))
        assertEquals(200 to mapOf<String, Any?>("moves" to 0, "back" to 0, "kept" to 0), call("POST", "$path/change", one.replace(tess, "@shop.example")))
        // As many and as long as may be kept.
        val most = (1..500).joinToString(",") { "{\"id\":\"$it\",\"from\":\"n$it@shop.example\",\"subject\":\"${"x".repeat(200)}\",\"madeAt\":7,\"gmail\":true}" }
        assertEquals(200, call("POST", "$path/change", "{\"rules\":[$most]}").first)
        assertEquals(0, call("GET", path).second["rev"])
        assertEquals(403, call("PUT", path, one, withSecret = false).first)
        for (bad in listOf("{}", "{\"rev\":0}", "{\"rev\":0,\"rules\":[{\"id\":\"a\"}]}", one.replace(tess, "tess"))) assertEquals(400, call("PUT", path, bad).first, bad)
        assertEquals(false, Ids.thread(ada, "tq") in inbox())
        val kept = mapOf<String, Any?>("rev" to 1, "back" to 0, "rules" to listOf(mapOf("id" to "a", "from" to tess, "subject" to "", "madeAt" to 7, "gmail" to true, "keeps" to 1, "waiting" to 1)))
        assertEquals(200 to kept, call("PUT", path, one))
        assertEquals(true, Ids.thread(ada, "tq") in inbox())
        assertEquals(409 to kept, call("PUT", path, "{\"rev\":0,\"rules\":[]}"))
        assertEquals(200 to kept, call("GET", path))
        assertEquals(200 to mapOf<String, Any?>("rev" to 2, "back" to 0, "rules" to emptyList<Any>()), call("PUT", path, "{\"rev\":1,\"rules\":[]}"))
        assertEquals(false, Ids.thread(ada, "tq") in inbox())
    }

    @Test
    fun `rules kept that the mail couldn't be sorted by are said to be, and a later change sorts it (#428)`() {
        val path = "/api/quiet-rules"
        fun mail(id: String, from: String, at: Long, vararg labels: String) = Mapping.parse(ada, GmailMessage(id, "tq", labels.toList(), "hi", at, 100, "text/plain", mapOf("from" to from, "to" to "ada@example.org", "subject" to "Accounts", "message-id" to "<$id@example.org>")))
        // The newest is archived: the one in the Inbox says it is in Quiet, and is who a rule is about.
        store.saveFetched(ada, listOf(mail("q1", "tess@example.org", 3000L, "INBOX", "CATEGORY_UPDATES"), mail("q2", "bob@example.org", 4000L, "CATEGORY_UPDATES")))
        @Suppress("UNCHECKED_CAST") fun thread() = (call("GET", "/api/threads?ids=${Ids.thread(ada, "tq")}").second["threads"] as List<Map<String, Any?>>).single()
        assertEquals("tess@example.org", (thread()["quietFrom"] as Map<*, *>)["email"])
        store.quietRules = { error("no room") }
        val (status, said) = call("PUT", path, "{\"rev\":0,\"rules\":[{\"id\":\"a\",\"from\":\"tess@example.org\"}]}")
        assertEquals(500, status)
        assertTrue("Your rules are saved" in said["error"].toString(), "$said")
        store.quietRules = { rules.get().rules }
        assertEquals(1, call("GET", path).second["rev"])
        assertEquals(200, call("PUT", path, "{\"rev\":1,\"rules\":[{\"id\":\"a\",\"from\":\"tess@example.org\"}]}").first)
        assertEquals(null, thread()["quiet"])
        assertEquals(false, "quietFrom" in thread())
    }

    @Test
    fun `the lists hold every account's mail, newest first, each thread naming its account`() {
        val (status, body) = call("GET", "/api/threads?place=inbox")
        assertEquals(200, status)
        @Suppress("UNCHECKED_CAST") val threads = body["threads"] as List<Map<String, Any?>>
        assertEquals(listOf("bob@example.org", "ada@example.org"), threads.map { it["account"] })
        assertEquals(listOf("ada@example.org", "bob@example.org"), body["mine"])
        assertEquals(2, body["total"])
        assertEquals(mapOf("ada@example.org" to 1, "bob@example.org" to 1), body["totals"])
        // Through a thread of one account: every account's newer mail above it too.
        @Suppress("UNCHECKED_CAST") val through = call("GET", "/api/threads?place=inbox&limit=1&through=${Ids.thread(ada, "t1")}").second["threads"] as List<Map<String, Any?>>
        assertEquals(threads.map { it["id"] }, through.map { it["id"] })
        assertEquals(200, call("GET", "/api/threads/${Ids.thread(ada, "t1")}").first)
    }

    @Test
    fun `a Gmail draft can't be asked about - to sign in again only when Google ended the sign-in, not when it is down (#364)`() {
        var answer = 400 to "invalid_grant"
        val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/token") { ex ->
                val bytes = """{"error":"${answer.second}"}""".toByteArray()
                ex.sendResponseHeaders(answer.first, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val email = "cleo@example.org"
            val cleo = Ids.account(email)
            accounts.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt").put("token", "at").put("client_id", "c").put("token_uri", "http://127.0.0.1:${google.address.port}/token").put("expiry", "2020-01-01T00:00:00Z")))
            store.saveFetched(cleo, listOf(Mapping.parse(cleo, GmailMessage("m9", "t9", listOf("DRAFT"), "hi", 3000L, 100, "text/plain", mapOf("from" to email, "to" to "tess@example.com", "subject" to "Plans", "message-id" to "<m9@example.org>")))))
            val id = enc(Ids.message(cleo, "m9"))
            fun both() = listOf(call("GET", "/api/messages/$id/bcc"), call("GET", "/api/drafts/d0000000-0000-4000-8000-000000000364/opened?from=$id"))
            // By a version Mail has flagged since, too (#379): the one it is now is asked about.
            store.noteDraftVersion(cleo, Ids.message(cleo, "m8"), Ids.message(cleo, "m9"))
            assertEquals(502, call("GET", "/api/messages/${enc(Ids.message(cleo, "m8"))}/bcc").first)
            // Not synced since: what is said comes of the asking itself.
            assertEquals("signed-in", accounts.all().single { it.id == cleo }.state)
            for (said in both()) assertEquals(502 to mapOf("error" to "Gmail no longer accepts Mail's sign-in. Sign in to $email again in Settings › Accounts.", "signIn" to true), said)
            answer = 503 to "backend_error"
            for (said in both()) assertEquals(502 to mapOf("error" to "Mail couldn't ask Gmail just now."), said)
        } finally {
            google.stop(0)
        }
    }

    @Test
    fun `a draft Mail can no longer copy, its sign-in turned down in the background, isn't asked about - it says to sign in again (#364)`() {
        val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/token") { ex ->
                val bytes = """{"error":"invalid_grant"}""".toByteArray()
                ex.sendResponseHeaders(400, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val email = "cleo@example.org"
        val cleo = Ids.account(email)
        // Syncing, as the app does, so its uploader stops at the refusal and asks its server nothing more.
        val syncing = Accounts(
            store, MemorySecrets(), AccountList(dir.resolve("syncing.json")), files, null,
            gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:1/gmail") }, signIn = null, everyMillis = 600_000, log = {},
        )
        val itsPort = ServerSocket(0).use { it.localPort }
        val its = ApiServer(store, null, itsPort, files = files, secret = secret, accounts = syncing).apply { start() }
        try {
            store.saveFetched(cleo, listOf(Mapping.parse(cleo, GmailMessage("m9", "t9", listOf("DRAFT"), "hi", 3000L, 100, "text/plain", mapOf("from" to email, "to" to "tess@example.com", "subject" to "Plans", "message-id" to "<m9@example.org>")))))
            val from = Ids.message(cleo, "m9")
            val id = "d0000000-0000-4000-8000-000000000365"
            store.saveDraftIfNewer(DraftNode(id, rev = 1, account = cleo, kind = "new", route = "new", to = "tess@example.com", subject = "Plans", html = "<p>hi</p>", modifiedAt = 1L, adopt = from))
            syncing.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt").put("client_id", "c").put("token_uri", "http://127.0.0.1:${google.address.port}/token")))
            val run = syncing.run(cleo)!!
            val end = System.nanoTime() + 30_000_000_000
            while (!(run.drafts!!.refused && run.state == "refused")) {
                assertTrue(System.nanoTime() < end, "the sign-in wasn't found turned down")
                Thread.sleep(20)
            }
            val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$itsPort/api/drafts/$id/opened?from=${enc(from)}")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(502, res.statusCode())
            assertEquals(mapOf("error" to "Gmail no longer accepts Mail's sign-in. Sign in to $email again in Settings › Accounts.", "signIn" to true), json.readValue<Map<String, Any?>>(res.body()))
        } finally {
            its.stop()
            syncing.runs().forEach { it.stop() }
            google.stop(0)
        }
    }

    @Test
    fun `mail from before has its sender's picture once its From is read again, recent mail by itself, older mail opened before its account's work is up (#551)`() {
        val now = System.currentTimeMillis()
        val google = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val path = ex.requestURI.path
                val id = path.substringAfterLast('/')
                val wanted = ex.requestURI.query.orEmpty().split('&').filter { it.startsWith("metadataHeaders=") }.map { it.substringAfter('=').lowercase() }
                val headers = mapOf("From" to "News <news@example.com>", "Authentication-Results" to "mx.google.com; dmarc=pass header.from=example.com").filterKeys { it.lowercase() in wanted }
                val (status, body) = when {
                    path == "/token" -> 200 to mapOf("access_token" to "at", "expires_in" to 3600)
                    path.endsWith("/profile") -> 200 to mapOf("emailAddress" to "cleo@example.org", "historyId" to "7", "messagesTotal" to 2)
                    path.endsWith("/messages") -> 200 to mapOf("messages" to listOf(mapOf("id" to "m9", "threadId" to "t9"), mapOf("id" to "m10", "threadId" to "t10")))
                    path.endsWith("/labels") || path.endsWith("/history") || path.endsWith("/sendAs") || path.endsWith("/drafts") -> 200 to mapOf("historyId" to "7")
                    path.endsWith("/messages/$id") -> 200 to mapOf("id" to id, "threadId" to id.replace('m', 't'), "payload" to mapOf("headers" to headers.map { (n, v) -> mapOf("name" to n, "value" to v) }))
                    else -> 404 to mapOf("error" to mapOf("code" to 404))
                }
                val bytes = json.writeValueAsBytes(body)
                ex.sendResponseHeaders(status, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val base = "http://127.0.0.1:${google.address.port}"
        val email = "cleo@example.org"
        val cleo = Ids.account(email)
        val list = AccountList(dir.resolve("syncing.json")).apply { save(listOf(AccountEntry(email))) }
        val syncing = Accounts(store, MemorySecrets(), list, files, null, gmailFor = { GmailClient(OAuthToken(it), base = base) }, signIn = null, everyMillis = 600_000, log = {})
        val itsPort = ServerSocket(0).use { it.localPort }
        val its = ApiServer(store, null, itsPort, files = files, secret = secret, accounts = syncing).apply { start() }
        fun get(path: String) = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$itsPort$path")).build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readValue<Map<String, Any?>>(it.body()) }
        try {
            for ((n, at) in mapOf(9 to 3000L, 10 to now)) store.saveFetched(cleo, listOf(Mapping.parse(cleo, GmailMessage("m$n", "t$n", listOf("INBOX"), "hi", at, 100, "text/plain", mapOf("from" to "News <news@example.com>", "to" to email), authResults = "mx.google.com; dmarc=pass header.from=example.com"))))
            store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = null", mapOf("id" to Ids.message(cleo, "m9")))
            store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = null", mapOf("id" to Ids.message(cleo, "m10")))
            fun proven() = store.messages(listOf("m9", "m10").map { Ids.message(cleo, it) }).mapNotNull { m -> m.provenDomain()?.let { m.providerId } }.toSet()
            assertEquals(200, get("/api/threads/${enc(Ids.thread(cleo, "t9"))}/bodies").first)
            assertEquals(emptySet(), proven())
            syncing.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt").put("client_id", "c").put("token_uri", "$base/token")))
            val end = System.nanoTime() + 30_000_000_000
            while (proven().size < 2) {
                assertTrue(System.nanoTime() < end, "read again: ${proven()}")
                Thread.sleep(20)
            }
        } finally {
            its.stop()
            syncing.runs().forEach { it.stop() }
            google.stop(0)
        }
    }

    @Test
    fun `an account's aliases are the person's own, in the lists and among guests, but no other account's (#275)`() {
        AccountList(dir.resolve("accounts.json")).update { all -> all.map { if (it.email == "ada@example.org") it.copy(aliases = listOf("ada.l@example.net")) else it } }
        assertEquals(listOf("ada@example.org", "bob@example.org", "ada.l@example.net"), call("GET", "/api/threads?place=inbox").second["mine"])
        @Suppress("UNCHECKED_CAST") val views = call("GET", "/api/accounts").second["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf(listOf("ada.l@example.net"), emptyList<String>()), views.map { it["aliases"] })
        fun invite(sendId: String, from: String, to: String) = call("POST", "/api/send", json.writeValueAsString(mapOf(
            "to" to to, "subject" to "", "text" to "", "html" to "", "sendId" to sendId, "account" to from,
            "event" to mapOf("summary" to "Planning", "date" to "2026-12-22", "start" to "08:00", "end" to "09:00", "zone" to "Australia/Sydney"),
        )))
        val (status, body) = invite("aliases-000000-1", "ada@example.org", "Ada <Ada.L@example.net>")
        assertEquals(400, status)
        assertTrue("invite" in body["error"].toString(), body.toString())
        assertTrue(sent.isEmpty())
        assertEquals(200, invite("aliases-000000-2", "bob@example.org", "Ada <Ada.L@example.net>").first)
        assertEquals("bob@example.org", Ids.emailOf(sent.single().first))
        // Someone else's that Ada may send as is a guest.
        assertEquals(200, invite("aliases-000000-3", "ada@example.org", "manager@example.org").first)
    }

    @Test
    fun `an invitation to an account's alias is answered as the account's, where its provider's sending names no aliases (#275)`() {
        val mid = Ids.message(ada, "m1")
        val file = "$mid:a:0"
        val text = MadeUpInvites.google.toByteArray()
        store.saveContent(listOf(MailStore.Content(mid, Ids.thread(ada, "t1"), null, listOf(
            AttachmentNode(file, mid, ada, Ids.thread(ada, "t1"), 1000, "0", null, "invite.ics", "text/calendar", text.size.toLong(), inline = false, listed = true, localPath = files.saveFile(file, text)),
        ))))
        @Suppress("UNCHECKED_CAST") fun invite() = call("GET", "/api/invites/${enc(mid)}").second["invite"] as Map<String, Any?>
        assertEquals(false, invite()["answerable"])
        AccountList(dir.resolve("accounts.json")).update { all -> all.map { if (it.email == "ada@example.org") it.copy(aliases = listOf("ada.lovelace@example.org")) else it } }
        assertEquals(true, invite()["answerable"])
        assertEquals("ada.lovelace@example.org", (invite()["me"] as Map<*, *>)["email"])
    }

    @Test
    fun `an IMAP account's other addresses are set by the person, the window told, and no other account's are (#275)`() {
        val cy = "imap:cy@example.net"
        AccountList(dir.resolve("accounts.json")).update { it + AccountEntry("cy@example.net", provider = "imap", imap = ImapSettings("other", null, "127.0.0.1", 1, "ssl", "127.0.0.1", 1, "ssl", "cy")) }
        val told = Collections.synchronizedList(mutableListOf<Set<String>>())
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.ACCOUNTS) told += ids }
        assertEquals(403, call("PUT", "/api/accounts/${enc(cy)}", """{"aliases":["cy.b@example.net"]}""", withSecret = false).first)
        val (status, view) = call("PUT", "/api/accounts/${enc(cy)}", """{"aliases":[" Shop@Example.net","cy.b@example.net","CY@example.net","shop@example.net"]}""")
        assertEquals(200, status)
        // In their order, lower case, each once, its own left out.
        assertEquals(listOf("shop@example.net", "cy.b@example.net"), view["aliases"])
        assertEquals(listOf(setOf(cy)), told)
        assertEquals(200, call("PUT", "/api/accounts/${enc(cy)}", """{"aliases":["shop@example.net","cy.b@example.net"]}""").first)
        assertEquals(1, told.size, "nothing changed")
        assertTrue("shop@example.net" in call("GET", "/api/threads?place=inbox").second["mine"] as List<*>)
        for (bad in listOf("""{"aliases":"shop@example.net"}""", """{"aliases":[1]}""", """{"aliases":["shop"]}""", """{"aliases":["sh\u0085op@example.net"]}""", """{"aliases":["sh\ud83dop@example.net"]}""", """{"aliases":[${(1..51).joinToString(",") { "\"a$it@example.net\"" }}]}""")) {
            assertEquals(400, call("PUT", "/api/accounts/${enc(cy)}", bad).first, bad.take(40))
        }
        assertEquals("“shop” isn’t an email address.", call("PUT", "/api/accounts/${enc(cy)}", """{"aliases":["shop"]}""").second["error"])
        assertEquals("“sh\uE000op@example.net” ${Addresses.whyNot("sh\uE000op@example.net")}", call("PUT", "/api/accounts/${enc(cy)}", """{"aliases":["sh\ue000op@example.net"]}""").second["error"])
        assertEquals(listOf("shop@example.net", "cy.b@example.net"), accounts.aliasesOf(cy))
        // Gmail says its own.
        assertEquals(404, call("PUT", "/api/accounts/${enc(ada)}", """{"aliases":["ada.l@example.net"]}""").first)
        assertEquals(emptyList<String>(), call("PUT", "/api/accounts/${enc(cy)}", """{"aliases":[]}""").second["aliases"])
        assertEquals(2, told.size)
    }

    @Test
    fun `a file whose IMAP server doesn't answer is said so, naming the server, as one gone from it is (#662)`() {
        // Nothing listens there: refused at once, on this computer.
        val cy = "imap:cy@example.net"
        AccountList(dir.resolve("accounts.json")).update { it + AccountEntry("cy@example.net", provider = "imap", imap = ImapSettings("other", null, "127.0.0.1", 1, "ssl", "127.0.0.1", 1, "ssl", "cy")) }
        secrets.put("imap:cy@example.net", "made up")
        accounts.startAll(idle = true)
        val mid = Ids.message(cy, "m1")
        val thread = Ids.thread(cy, "t1")
        store.saveStubs(cy, listOf(MessageNode(id = mid, account = cy, providerId = ImapFolders.providerId(FolderRole.INBOX, 7, 1), threadId = thread)))
        store.saveContent(listOf(MailStore.Content(mid, thread, null, listOf(0, 1).map { i ->
            AttachmentNode("$mid:a:$i", mid, cy, thread, 1000, "$i", null, "plan$i.pdf", "application/pdf", 100, inline = false, listed = true)
        })))
        // No folder of its kind any more: the message is nowhere there.
        assertEquals(404 to mapOf<String, Any?>("error" to "gone from 127.0.0.1"), call("GET", "/api/attachments/${enc("$mid:a:0")}/content"))
        store.saveFolder(FolderNode("$cy:f:inbox", cy, "inbox", "INBOX", 7))
        for (path in listOf("/content", "/pages", "/pages/1")) {
            assertEquals(502 to mapOf<String, Any?>("error" to "127.0.0.1 didn't give Mail the file just now. Try again in a moment."), call("GET", "/api/attachments/${enc("$mid:a:1")}$path"), path)
        }
    }

    @Test
    fun `signing out of an account takes its people from who to write to`() {
        store.saveFetched(bob, listOf(Mapping.parse(bob, GmailMessage("m2", "t2", listOf("INBOX"), "hi", 3000, 100, "text/plain", mapOf("from" to "Teo <teo@example.com>", "to" to "bob@example.org", "subject" to "Hi")))))
        @Suppress("UNCHECKED_CAST") fun people() = (call("GET", "/api/people?q=te").second["people"] as List<Map<String, Any?>>).map { it["name"] }.toSet()
        assertEquals(setOf<Any?>("Tess", "Teo"), people())
        assertEquals(200, call("DELETE", "/api/accounts/$bob").first)
        assertEquals(setOf<Any?>("Tess"), people())
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `threads of one time across a page's end are each listed once, in one order, every account's together`() {
        for (a in listOf(ada, bob)) store.saveFetched(a, (1..7).map { i ->
            Mapping.parse(a, GmailMessage("s$i", "s$i", listOf("INBOX", "STARRED"), "s", if (i < 7) 9000L else 8999L, 100, "text/plain", mapOf("from" to "news@example.org", "to" to "x@example.com", "subject" to "S $i")))
        })
        fun ids(body: Map<String, Any?>) = (body["threads"] as List<Map<String, Any?>>).map { it["id"] as String }
        for (place in listOf("inbox", "flagged")) {
            val whole = ids(call("GET", "/api/threads?place=$place").second)
            // Of one time, the greatest id first.
            assertEquals(listOf(ada, bob).flatMap { a -> (1..6).map { Ids.thread(a, "s$it") } }.sortedDescending(), whole.take(12))
            for (limit in 1..5) {
                val seen = mutableListOf<String>()
                var next: String? = null
                do {
                    val body = call("GET", "/api/threads?place=$place&limit=$limit" + (next?.let { "&before=${enc(it)}" } ?: "")).second
                    seen += ids(body)
                    next = body["next"]?.toString()
                } while (next != null)
                assertEquals(whole, seen, "$place, $limit at a time")
            }
        }
        // A time alone, as before: every thread older than it. Anything else is turned down.
        assertEquals(setOf(Ids.thread(ada, "s7"), Ids.thread(bob, "s7")), ids(call("GET", "/api/threads?place=flagged&before=9000").second).toSet())
        for (bad in listOf("soon", "soon:x", "9000:")) assertEquals(400, call("GET", "/api/threads?place=inbox&before=$bad").first, bad)
    }

    @Test
    fun `lists the accounts, and says it can't sign in without a client`() {
        val (status, body) = call("GET", "/api/accounts", withSecret = false)
        assertEquals(200, status)
        @Suppress("UNCHECKED_CAST") val list = body["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf("ada@example.org", "bob@example.org"), list.map { it["email"] })
        assertEquals(false, body["canSignIn"])
        assertEquals(503, call("POST", "/api/accounts/sign-in").first)
    }

    @Test
    fun `the accounts say when each was signed in to and when they were listed, and a sign-out when it was (#844)`() {
        fun n(time: Any?) = ((time as Map<*, *>)["n"] as Number).toLong()
        @Suppress("UNCHECKED_CAST") fun listed() = call("GET", "/api/accounts").second.let { b -> b["now"] to (b["accounts"] as List<Map<String, Any?>>).associate { it["id"] to it["signedInAt"] } }
        val (before, each) = listed()
        assertTrue(each.values.all { n(it) <= n(before) }, "$each")
        val out = call("DELETE", "/api/accounts/$ada").second["at"]
        assertTrue(n(out) > n(each[ada]) && n(out) > n(before))
        val (after, left) = listed()
        assertEquals(setOf<Any?>(bob), left.keys)
        assertEquals(out, after)
        assertEquals(setOf("started", "run", "n"), (out as Map<*, *>).keys)
    }

    @Test
    fun `a sign-in the keyring kept of an account signed out of is given, and removed as the app asks (#843)`() {
        assertEquals(emptyList<String>(), call("GET", "/api/accounts").second["left"])
        secrets.put("imap:bo@example.net", "a password")
        Files.writeString(dir.resolve(Accounts.LEFT_IN_KEYRING), "imap:bo@example.net")
        assertEquals(listOf("Liberation Data Mail|imap:bo@example.net"), call("GET", "/api/accounts").second["left"])
        assertEquals(403, call("POST", "/api/keyring/remove", withSecret = false).first)
        assertEquals("a password", secrets.get("imap:bo@example.net"))
        assertEquals(200 to mapOf("left" to emptyList<String>()), call("POST", "/api/keyring/remove"))
        assertNull(secrets.get("imap:bo@example.net"))
        assertEquals(emptyList<String>(), call("GET", "/api/accounts").second["left"])
    }

    @Test
    fun `the light status says each account's sign-in, as the list does, for the app to read rather than an error's words`() {
        @Suppress("UNCHECKED_CAST")
        val each = call("GET", "/api/sync/status?light=1").second["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf("ada@example.org" to "signed-in", "bob@example.org" to "signed-in"), each.map { it["account"] to it["state"] })
    }

    @Test
    fun `changing accounts needs the app's secret`() {
        assertEquals(403, call("POST", "/api/accounts/sign-in", withSecret = false).first)
        assertEquals(403, call("PUT", "/api/accounts/$ada", """{"name":"Ada"}""", withSecret = false).first)
        assertEquals(403, call("DELETE", "/api/accounts/$ada", withSecret = false).first)
        assertEquals(2, accounts.all().size)
        assertNull(accounts.nameOf("ada@example.org"))
    }

    @Test
    fun `Get new mail needs the app's secret, and says nothing failed when none is syncing`() {
        assertEquals(403, call("POST", "/api/sync", withSecret = false).first)
        assertEquals(200 to mapOf<String, Any?>("failed" to emptyList<Any>()), call("POST", "/api/sync"))
        assertEquals(404, call("GET", "/api/sync").first)
    }

    @Test
    fun `the service stops when the app asks, with its secret (#483)`() {
        assertEquals(403, call("POST", "/api/stop", withSecret = false).first)
        assertEquals(0, stops.get())
        assertEquals(202, call("POST", "/api/stop").first)
        // Answered first, stopped after.
        val until = System.nanoTime() + 5_000_000_000
        while (stops.get() == 0 && System.nanoTime() < until) Thread.sleep(5)
        assertEquals(1, stops.get())
        assertEquals(404, call("GET", "/api/stop").first)
    }

    @Test
    fun `names an account, and signs out of one, whose mail then goes from the lists`() {
        val (status, renamed) = call("PUT", "/api/accounts/$ada", """{"name":"Ada Lovelace"}""")
        assertEquals(200, status)
        assertEquals("Ada Lovelace", renamed["name"])
        assertEquals(415, call("PUT", "/api/accounts/$ada", null).first)
        assertEquals(404, call("PUT", "/api/accounts/gmail:nobody@example.org", """{"name":"X"}""").first)

        // No revoke in tests: the answer says Mail's access at Google wasn't withdrawn, and gives nothing of the sign-in.
        assertEquals(200 to mapOf("removed" to ada, "revoked" to false), call("DELETE", "/api/accounts/$ada").let { (s, b) -> s to b - "at" })
        assertEquals(404, call("DELETE", "/api/accounts/$ada").first)
        @Suppress("UNCHECKED_CAST") val threads = call("GET", "/api/threads?place=inbox").second["threads"] as List<Map<String, Any?>>
        assertEquals(listOf("bob@example.org"), threads.map { it["account"] })
        assertEquals(404, call("GET", "/api/threads/${Ids.thread(ada, "t1")}").first)
    }

    @Test
    fun `sends from the account asked for, a reply from its message's account, and refuses one not signed in`() {
        val message = """{"to":"tess@example.com","subject":"Hi","text":"Hi","html":"<p>Hi</p>","sendId":"0b5b1a52-6c6e-4c1f"""
        assertEquals(200, call("POST", "/api/send", "$message\",\"account\":\"bob@example.org\"}").first)
        assertEquals(bob, sent.last().first)
        assertEquals(200, call("POST", "/api/send", "$message\",\"inReplyTo\":\"${Ids.message(ada, "m1")}\"}").first)
        assertEquals(ada, sent.last().first)
        val (status, body) = call("POST", "/api/send", "$message\",\"account\":\"eve@example.org\"}")
        assertEquals(400, status)
        assertTrue("isn't signed in to eve@example.org" in body["error"] as String)
        assertEquals(2, sent.size)
    }

    @Test
    fun `sends from an alias, or someone else's address the account may send as, and from no other (#275)`() {
        AccountList(dir.resolve("accounts.json")).update { all ->
            all.map { if (it.email == "ada@example.org") it.copy(aliases = listOf("ada.l@example.net"), sendsAs = listOf("manager@example.org")) else it } +
                AccountEntry("mo@example.net", provider = "microsoft", aliases = listOf("mo.b@example.net"))
        }
        @Suppress("UNCHECKED_CAST") val views = call("GET", "/api/accounts").second["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf("manager@example.org"), views.first()["sendsAs"])
        fun send(account: String, from: String?) = call("POST", "/api/send", json.writeValueAsString(mapOf("to" to "tess@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to "0b5b1a52-6c6e-4c1f", "account" to account, "fromAddress" to from)))
        for ((from, goes) in listOf("Ada.L@example.net" to "ada.l@example.net", "manager@example.org" to "manager@example.org", "Ada@example.org" to null, "" to null, null to null)) {
            assertEquals(200, send("ada@example.org", from).first, from)
            assertEquals(ada to goes, sent.last().let { it.first to it.second.fromAddress })
        }
        val before = sent.size
        for ((account, from) in listOf("bob@example.org" to "ada.l@example.net", "ada@example.org" to "eve@example.org", "ada@example.org" to "bob@example.org")) {
            val (status, body) = send(account, from)
            assertEquals(400, status)
            assertEquals("$account doesn’t have $from as another address to send from now. Choose another in From.", body["error"])
        }
        assertEquals(before, sent.size)
        // An earlier try may have gone, before the alias was taken away: not said to be unsent.
        val (status, body) = call("POST", "/api/send", json.writeValueAsString(mapOf("to" to "tess@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to "0b5b1a52-6c6e-4c20", "account" to "ada@example.org", "fromAddress" to "gone@example.net", "retry" to true)))
        assertEquals(400 to true, status to body["uncertain"])
        assertTrue("nothing was sent" !in body["error"].toString(), body.toString())
        // Exchange may put the main address in its place (#317).
        assertEquals(emptySet(), accounts.sendsFrom("microsoft:mo@example.net"))
    }

    @Test
    fun `of two accounts at one address, each thread, count, draft and send is its own account's, by what each is called (#840)`() {
        val imap = "imap:ada@example.org"
        AccountList(dir.resolve("accounts.json")).update { it.with(AccountEntry("ada@example.org", provider = "imap")) }
        store.saveAccount(AccountNode(id = imap, provider = "imap", email = "ada@example.org"))
        for (n in 1..2) store.saveFetched(imap, listOf(Mapping.parse(imap, GmailMessage("i$n", "it$n", listOf("INBOX"), "hi", 3000L + n, 100, "text/plain", mapOf("from" to "Kai <kai@example.com>", "to" to "ada@example.org", "subject" to "Plans $n")))))
        val name = "ada@example.org/imap"
        @Suppress("UNCHECKED_CAST") val listed = call("GET", "/api/accounts").second["accounts"] as List<Map<String, Any?>>
        assertEquals(mapOf<Any?, Any?>(ada to "ada@example.org", bob to "bob@example.org", imap to name), listed.associate { it["id"] to it["handle"] })
        assertEquals("ada@example.org", listed.first { it["id"] == imap }["email"])
        val page = call("GET", "/api/threads?place=inbox&limit=10").second
        assertEquals<Any?>(mapOf("ada@example.org" to 1, "bob@example.org" to 1, name to 2), page["totals"])
        @Suppress("UNCHECKED_CAST") val threads = page["threads"] as List<Map<String, Any?>>
        assertEquals(listOf(name, name), threads.filter { it["id"].toString().startsWith(imap) }.map { it["account"] })
        // A draft is kept in the account it names, and says so again.
        val id = "d0000000-0000-4000-8000-000000000001"
        fun keep(rev: Int, account: String) = call("PUT", "/api/drafts/$id", json.writeValueAsString(mapOf("id" to id, "rev" to rev, "kind" to "new", "route" to "new", "account" to account, "to" to "", "cc" to "", "bcc" to "", "subject" to "Plans", "html" to "", "open" to true, "modifiedAt" to 1)))
        assertEquals(name, keep(1, name).second["account"])
        assertEquals(imap, store.draft(id)!!.account)
        assertEquals("ada@example.org", keep(2, "ada@example.org").second["account"])
        assertEquals(ada, store.draft(id)!!.account)
        // Sent from the one named: never from the other at the address, here as that one has no work to send with.
        fun send(account: String, sendId: String) = call("POST", "/api/send", json.writeValueAsString(mapOf("account" to account, "to" to "tess@example.com", "subject" to "Plans", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to sendId)))
        assertEquals(503, send(name, "0b5b1a52-6c6e-4c1f-imap").first)
        assertEquals(emptyList(), sent.map { it.first })
        assertEquals(200, send("ada@example.org", "0b5b1a52-6c6e-4c1f-gmail").first)
        assertEquals(listOf(ada), sent.map { it.first })
        // The one called by the address is gone, and the one left can send: what names the one gone isn't sent from it, nor kept in it.
        AccountList(dir.resolve("accounts.json")).update { all -> all.filter { it.provider != "imap" }.map { if (it.email == "ada@example.org") it.copy(handle = "ada@example.org/gmail") else it } }
        assertEquals(400 to "Mail is no longer signed in to the ada@example.org account this was written from.", send("ada@example.org", "0b5b1a52-6c6e-4c1f-gone").let { it.first to it.second["error"] })
        assertEquals(400 to "Mail is no longer signed in to the ada@example.org account this was written from.", send(name, "0b5b1a52-6c6e-4c1f-gone2").let { it.first to it.second["error"] })
        assertEquals(400 to "Mail isn't signed in to di@example.org.", send("di@example.org/imap", "0b5b1a52-6c6e-4c1f-none").let { it.first to it.second["error"] })
        assertEquals(1, sent.size)
        assertEquals(422, call("PUT", "/api/drafts/d0000000-0000-4000-8000-000000000002", json.writeValueAsString(mapOf("id" to "d0000000-0000-4000-8000-000000000002", "rev" to 1, "kind" to "new", "route" to "new", "account" to "ada@example.org/microsoft", "to" to "", "cc" to "", "bcc" to "", "subject" to "Plans", "html" to "", "open" to true, "modifiedAt" to 1))).first)
        assertEquals("Mail isn't signed in to di@example.org.", call("GET", "/api/outgoing/limit?account=di%40example.org%2Fimap").second["error"])
        assertEquals(200, send("ada@example.org/gmail", "0b5b1a52-6c6e-4c1f-left").first)
    }

    @Test
    fun `a draft keeps the address it goes from, and one from the account's own keeps none (#275)`() {
        fun keep(rev: Int, from: String?) = call("PUT", "/api/drafts/d0000000-0000-4000-8000-000000000001", json.writeValueAsString(mapOf("id" to "d0000000-0000-4000-8000-000000000001", "rev" to rev, "kind" to "new", "route" to "new", "account" to "ada@example.org", "subject" to "Hi", "fromAddress" to from))).second["fromAddress"]
        assertEquals("ada.l@example.net", keep(1, "Ada.L@example.net"))
        assertEquals(null, keep(2, "ada@example.org"))
        assertEquals(null, keep(3, null))
    }

    @Test
    fun `the settings - anyone on this machine reads them, only the app changes them, and only to true or false`() {
        assertEquals(200 to mapOf<String, Any?>("ownRepliesRead" to true, "name" to null, "downloadAttachments" to "recent", "pictureLookups" to true, "pictureServices" to false, "summaries" to false), call("GET", "/api/preferences", withSecret = false))
        assertEquals(403, call("PUT", "/api/preferences", """{"ownRepliesRead":false}""", withSecret = false).first)
        for (bad in listOf("""{"ownRepliesRead":"false"}""", """{"ownRepliesRead":null}""", "{oops")) {
            assertEquals(400, call("PUT", "/api/preferences", bad).first, bad)
        }
        assertEquals(true, accounts.preferences.get().ownRepliesRead)
        assertEquals(200 to mapOf<String, Any?>("ownRepliesRead" to false, "name" to null, "downloadAttachments" to "recent", "pictureLookups" to true, "pictureServices" to false, "summaries" to false), call("PUT", "/api/preferences", """{"ownRepliesRead":false}"""))
        assertEquals(200 to mapOf<String, Any?>("ownRepliesRead" to false, "name" to null, "downloadAttachments" to "recent", "pictureLookups" to true, "pictureServices" to false, "summaries" to false), call("PUT", "/api/preferences", "{}"))
        assertEquals(false, accounts.preferences.get().ownRepliesRead)
    }

    @Test
    fun `the one name - set by the app alone, on one line, and sent from every account without its own`() {
        assertEquals(403, call("PUT", "/api/preferences", """{"name":"Robin"}""", withSecret = false).first)
        for (bad in listOf("""{"name":1}""", """{"name":["Robin"]}""")) assertEquals(400, call("PUT", "/api/preferences", bad).first, bad)
        assertNull(accounts.nameOf("ada@example.org"))
        assertEquals(200 to mapOf<String, Any?>("ownRepliesRead" to true, "name" to "Robin Example", "downloadAttachments" to "recent", "pictureLookups" to true, "pictureServices" to false, "summaries" to false), call("PUT", "/api/preferences", """{"name":" Robin\r\nExample "}"""))
        assertEquals("Robin Example", call("GET", "/api/preferences", withSecret = false).second["name"])
        call("PUT", "/api/accounts/$ada", """{"name":"Robin at work"}""")
        assertEquals("Robin at work", accounts.nameOf("ada@example.org"))
        assertEquals("Robin Example", accounts.nameOf("bob@example.org"))
        // The account list shows each account's own name only.
        @Suppress("UNCHECKED_CAST") val list = call("GET", "/api/accounts").second["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf("Robin at work", null), list.map { it["name"] })
        assertEquals(200 to mapOf<String, Any?>("ownRepliesRead" to true, "name" to null, "downloadAttachments" to "recent", "pictureLookups" to true, "pictureServices" to false, "summaries" to false), call("PUT", "/api/preferences", """{"name":null}"""))
        assertNull(accounts.nameOf("bob@example.org"))
    }

    @Test
    fun `Download attachments - all, recent or only when opened, set by the app alone, kept, and read by each account's fetch`() {
        assertEquals("recent", call("GET", "/api/preferences", withSecret = false).second["downloadAttachments"])
        assertEquals(403, call("PUT", "/api/preferences", """{"downloadAttachments":"all"}""", withSecret = false).first)
        for (bad in listOf("""{"downloadAttachments":"everything"}""", """{"downloadAttachments":null}""", """{"downloadAttachments":1}""")) {
            assertEquals(400, call("PUT", "/api/preferences", bad).first, bad)
        }
        assertEquals("opened", call("PUT", "/api/preferences", """{"downloadAttachments":"opened"}""").second["downloadAttachments"])
        assertEquals(org.liberationdata.mail.sync.Download.OPENED, accounts.preferences.get().download())
        assertEquals("all", call("PUT", "/api/preferences", """{"downloadAttachments":"all"}""").second["downloadAttachments"])
        assertEquals("all", call("GET", "/api/preferences", withSecret = false).second["downloadAttachments"])
    }

    @Test
    fun `a sender's picture shows only on mail that passed DMARC, is served as a picture alone, and goes when lookups are turned off`() {
        // Ada has two messages from example.com: one that passed DMARC, one that didn't (a spoof, say).
        fun gm(id: String, auth: String?) = GmailMessage(id, "t$id", listOf("INBOX"), "s", 5000, 1, "text/plain", mapOf("from" to "News <news@example.com>", "to" to "ada@example.org", "subject" to "Hi"), authResults = auth)
        store.saveFetched(ada, listOf(
            Mapping.parse(ada, gm("p1", "mx.google.com; dmarc=pass header.from=example.com")),
            Mapping.parse(ada, gm("p2", "mx.google.com; dmarc=fail header.from=example.com")),
        ))
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"><rect width="1" height="1"/></svg>""".toByteArray()
        val hash = org.liberationdata.mail.pictures.SenderPictures.hash(svg)
        store.savePicture(org.liberationdata.mail.store.PictureNode("$ada|example.com", ada, "example.com", hash, files.savePicture(ada, "example.com", svg), 1, Long.MAX_VALUE))

        fun pictureOf(message: String): Any? {
            @Suppress("UNCHECKED_CAST") val threads = call("GET", "/api/threads?place=inbox").second["threads"] as List<Map<String, Any?>>
            @Suppress("UNCHECKED_CAST") val messages = threads.flatMap { it["messages"] as List<Map<String, Any?>> }
            return messages.single { it["id"] == Ids.message(ada, message) }["picture"]
        }
        assertEquals(hash, pictureOf("p1"))
        assertNull(pictureOf("p2"))
        // Nor on any stored before From was read strictly, until it is read again (#551).
        fun read(how: String?) = store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = \$how", mapOf("id" to Ids.message(ada, "p1"), "how" to how))
        read(null)
        assertNull(pictureOf("p1"))
        read("strictly")

        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pictures/$hash")).build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode())
        assertEquals("image/svg+xml", res.headers().firstValue("Content-Type").get())
        assertEquals("nosniff", res.headers().firstValue("X-Content-Type-Options").get())
        val csp = res.headers().firstValue("Content-Security-Policy").get()
        assertTrue("default-src 'none'" in csp && "sandbox" in csp, csp)
        assertTrue(res.body().startsWith("<svg xmlns=\"http://www.w3.org/2000/svg\""), res.body())
        for (bad in listOf("0".repeat(64), "../../mail.db", hash.uppercase(), "x")) {
            assertEquals(404, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pictures/${java.net.URLEncoder.encode(bad, Charsets.UTF_8)}")).build(), HttpResponse.BodyHandlers.ofString()).statusCode(), bad)
        }

        // Only the app turns lookups off; off, the pictures kept are forgotten, files and all.
        assertEquals(403, call("PUT", "/api/preferences", """{"pictureLookups":false}""", withSecret = false).first)
        assertEquals(400, call("PUT", "/api/preferences", """{"pictureLookups":"no"}""").first)
        assertEquals(false, call("PUT", "/api/preferences", """{"pictureLookups":false}""").second["pictureLookups"])
        assertEquals(false, accounts.preferences.get().pictureLookups)
        assertTrue(store.pictures(ada).isEmpty())
        assertNull(pictureOf("p1"))
        assertEquals(404, http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pictures/$hash")).build(), HttpResponse.BodyHandlers.ofString()).statusCode())
        assertEquals(true, call("PUT", "/api/preferences", """{"pictureLookups":true}""").second["pictureLookups"])
    }

    @Test
    fun `a picture from the web shows where there is no logo, is served as a JPEG, and only once the app has said so`() {
        fun gm(id: String, from: String, auth: String = "pass") = GmailMessage(id, "t$id", listOf("INBOX"), "s", 5000, 1, "text/plain", mapOf("from" to from, "to" to "ada@example.org", "subject" to "Hi"), authResults = "mx.google.com; dmarc=$auth header.from=${from.substringAfter('@')}")
        store.saveFetched(ada, listOf(gm("w1", "cy@example.net"), gm("w2", "cy@example.net", "fail"), gm("w3", "news@example.com"), gm("w4", "jo@post.example.info")).map { Mapping.parse(ada, it) })
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"><rect width="1" height="1"/></svg>""".toByteArray()
        val logo = org.liberationdata.mail.pictures.SenderPictures.hash(svg)
        store.savePicture(org.liberationdata.mail.store.PictureNode("$ada|example.com", ada, "example.com", logo, files.savePicture(ada, "example.com", svg), 1, Long.MAX_VALUE))
        for (who in listOf("cy@example.net", "news@example.com")) {
            val id = org.liberationdata.mail.store.WebPictureNode.idOf(ada, "gravatar", who)
            store.saveWebPicture(org.liberationdata.mail.store.WebPictureNode(id, ada, "gravatar", who, who.first().toString().repeat(64).replace('n', 'a'), files.saveWebPicture(id, byteArrayOf(1, 2, 3)), 1, Long.MAX_VALUE))
        }
        // Their domain's icon, where there is no picture of them; not beside one, or a logo.
        for (domain in listOf("example.info", "example.net", "example.com")) {
            val id = org.liberationdata.mail.store.WebPictureNode.idOf(ada, "duckduckgo", domain)
            store.saveWebPicture(org.liberationdata.mail.store.WebPictureNode(id, ada, "duckduckgo", domain, "d".repeat(64), files.saveWebPicture(id, byteArrayOf(4)), 1, Long.MAX_VALUE))
        }
        val hash = "c".repeat(64)

        fun shown(message: String): Map<String, Any?> {
            @Suppress("UNCHECKED_CAST") val threads = call("GET", "/api/threads?place=inbox").second["threads"] as List<Map<String, Any?>>
            @Suppress("UNCHECKED_CAST") val messages = threads.flatMap { it["messages"] as List<Map<String, Any?>> }
            return messages.single { it["id"] == Ids.message(ada, message) }
        }
        fun pictureOf(message: String) = shown(message)["picture"]
        fun served() = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pictures/$hash")).build(), HttpResponse.BodyHandlers.ofByteArray())

        // Not set yet: not used, though some are here.
        assertEquals(false, call("GET", "/api/preferences", withSecret = false).second["pictureServices"])
        assertNull(pictureOf("w1"))
        assertEquals(404, served().statusCode())
        assertEquals(403, call("PUT", "/api/preferences", """{"pictureServices":true}""", withSecret = false).first)
        assertEquals(400, call("PUT", "/api/preferences", """{"pictureServices":null}""").first)

        assertEquals(true, call("PUT", "/api/preferences", """{"pictureServices":true}""").second["pictureServices"])
        assertEquals(hash, pictureOf("w1"))
        assertTrue("icon" !in shown("w1"))
        assertEquals("d".repeat(64) to true, shown("w4").let { it["picture"] to it["icon"] })
        assertNull(pictureOf("w2"))
        assertEquals(logo, pictureOf("w3"))
        // From not read strictly yet: nobody's (#551).
        for ((read, shown) in listOf(null to listOf(null, null), "strictly" to listOf(hash, logo))) {
            for (m in listOf("w1", "w3")) store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = \$r", mapOf("id" to Ids.message(ada, m), "r" to read))
            assertEquals(shown, listOf("w1", "w3").map(::pictureOf))
        }
        val res = served()
        assertEquals("image/jpeg", res.headers().firstValue("Content-Type").get())
        assertEquals("nosniff", res.headers().firstValue("X-Content-Type-Options").get())
        assertEquals(listOf<Byte>(1, 2, 3), res.body().toList())

        assertEquals(false, call("PUT", "/api/preferences", """{"pictureServices":false}""").second["pictureServices"])
        assertNull(pictureOf("w1"))
        assertNull(pictureOf("w4"))
        assertEquals(logo, pictureOf("w3"))
        assertEquals(404, served().statusCode())
    }
}
