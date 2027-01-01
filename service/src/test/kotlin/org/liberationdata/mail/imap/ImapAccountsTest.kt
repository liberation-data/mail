package org.liberationdata.mail.imap

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.AccountView
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.SecretNotKeptException
import org.liberationdata.mail.accounts.Secrets
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.api.ApiServer
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.Outgoing
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.DraftNode
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.sync.SyncProblem
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Date
import java.util.Properties
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Signing in and out of an IMAP account, and the API over it, against GreenMail: never a real mailbox or keyring. */
class ImapAccountsTest {
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-accounts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val kept = MemorySecrets()
    /** A keyring that doesn't take a write while it is locked. */
    @Volatile private var locked = false
    private val secrets = object : Secrets by kept {
        override fun put(name: String, value: String) = if (locked) throw SecretNotKeptException(IllegalStateException()) else kept.put(name, value)
    }
    private val logged = mutableListOf<String>()
    private val accounts = Accounts(
        store, secrets, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
    )
    private val acct = Ids.account(email, "imap")
    private val json = jacksonObjectMapper()
    private val secret = "s".repeat(64)
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, secret = secret, accounts = accounts)
    private val http = HttpClient.newHttpClient()

    init {
        accounts.migrate(dir.resolve("no-token.json"))
        server.start()
        val m = MimeMessage(Session.getInstance(Properties())).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            subject = "Hello"
            sentDate = Date(1_700_000_000_000)
            setText("Hi Ada.")
            saveChanges()
        }
        green.managers.imapHostManager.getInbox(user).appendMessage(m, Flags(), Date(1_700_000_000_000))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        server.stop()
        accounts.runs().forEach { it.stop() }
        green.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun request() = ImapRequest(email = "Ada@Example.org", service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE)

    private fun call(method: String, path: String, body: Any? = null, withSecret: Boolean = true): Pair<Int, Map<String, Any?>> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody())
        if (body != null) req.header("Content-Type", "application/json")
        if (withSecret) req.header("X-Mail-Secret", secret)
        val res = http.send(req.build(), HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    @Test
    fun `signing in checks the password, keeps it in the keyring only, and syncs the account`() {
        val view = accounts.addImap(request(), password)
        assertEquals(AccountView(acct, email, null, "signed-in", "imap", "other"), view.copy(server = null, signedInAt = null))
        assertEquals(1, view.signedInAt?.n, "signed in to in this run (#844)")
        assertEquals("127.0.0.1", view.server?.imapHost)
        assertEquals(password, secrets.get("imap:$email"))
        // Never under the address alone, where a Gmail sign-in is kept.
        assertNull(secrets.get(email))
        val file = Files.readString(dir.resolve("accounts.json"))
        assertFalse(password in file)
        assertTrue("\"provider\" : \"imap\"" in file)
        assertFalse(logged.any { password in it })
        accounts.run(acct)!!.engine.run()
        assertEquals(listOf("Hello"), store.threads(acct, Place.INBOX, 10, null).map { it.subject })
        assertEquals(listOf(acct), accounts.ids())
        assertEquals(acct, accounts.idOf("ADA@example.org"))
    }

    @Test
    fun `Get new mail brings in what came since, and names an account that has no sign-in or can't be reached`() {
        val syncing = Accounts(
            store, secrets, AccountList(dir.resolve("syncing.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, everyMillis = 600_000, log = {},
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, secret = secret, accounts = syncing)
        server.start()
        fun ask(): Any? {
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/sync")).header("X-Mail-Secret", secret).POST(HttpRequest.BodyPublishers.noBody()).build()
            return json.readValue<Map<String, Any?>>(http.send(req, HttpResponse.BodyHandlers.ofString()).body())["failed"]
        }
        try {
            syncing.addImap(request(), password)
            assertEquals(emptyList<Any>(), ask())
            val inbox = green.managers.imapHostManager.getInbox(user)
            val m = MimeMessage(Session.getInstance(Properties())).apply {
                setFrom(InternetAddress("tess@example.com"))
                subject = "Since"
                setText("New.")
                saveChanges()
            }
            inbox.appendMessage(m, Flags(), Date(1_700_000_001_000))
            assertEquals(emptyList<Any>(), ask())
            assertTrue("Since" in store.threads(acct, Place.INBOX, 10, null).map { it.subject })
            // Listed with no sign-in (the keyring lost it): named, as it can't be checked.
            AccountList(dir.resolve("syncing.json")).update { it + AccountEntry("bob@example.org") }
            assertEquals(listOf(mapOf("account" to "bob@example.org", "problem" to "sign-in")), ask())
            green.stop()
            assertEquals(listOf(mapOf("account" to email, "problem" to "unreachable"), mapOf("account" to "bob@example.org", "problem" to "sign-in")), ask())
        } finally {
            server.stop()
            syncing.runs().forEach { it.stop() }
        }
    }

    @Test
    fun `mail whose subject was read wrongly is read again beside the sync, recent mail by itself, older mail as it is opened (#599)`() {
        val m = MimeMessage(Session.getInstance(Properties())).apply { setFrom(InternetAddress("tess@example.com")); subject = "Recent"; setText("New."); saveChanges() }
        green.managers.imapHostManager.getInbox(user).appendMessage(m, Flags(), Date())
        accounts.addImap(request(), password)
        accounts.run(acct)!!.engine.run()
        fun subjects() = store.messages(store.held(acct).map { it.id }).map { it.subject }.toSet()
        val old = store.messages(store.held(acct).map { it.id }).single { it.subject == "Hello" }
        accounts.run(acct)!!.content.bodiesNow(listOf(old.id))
        store.execForTest("MATCH (m:Message {account: \$a}) SET m.subject = \$s", mapOf("a" to acct, "s" to String("Grüße".toByteArray(), Charsets.ISO_8859_1)))
        val index = org.liberationdata.mail.search.SearchIndex(dir.resolve("search.db"))
        val syncing = Accounts(
            store, secrets, AccountList(dir.resolve("syncing.json")), ContentFiles(dir), index,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, everyMillis = 600_000, log = {},
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, secret = secret, accounts = syncing)
        server.start()
        fun until(what: String, test: () -> Boolean) {
            val end = System.nanoTime() + 20_000_000_000
            while (!test() && System.nanoTime() < end) Thread.sleep(20)
            assertTrue(test(), what)
        }
        try {
            syncing.addImap(request(), password)
            until("recent mail") { "Recent" in subjects() }
            assertFalse("Hello" in subjects())
            until("the search index built") { index.built() }
            store.execForTest("MATCH (b:Body {id: \$id}) SET b.subject = 'As misread'", mapOf("id" to old.id))
            index.index(store.bodies(listOf(old.id)).values)
            val path = "/api/threads/${java.net.URLEncoder.encode(old.threadId, Charsets.UTF_8)}/bodies"
            http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).header("X-Mail-Secret", secret).build(), HttpResponse.BodyHandlers.ofString())
            until("older mail, opened") { "Hello" in subjects() }
            assertEquals(listOf(listOf(old.id), emptyList()), listOf("Hello", "misread").map { w -> index.search(w, 5).map { it.messageId } }, "searched by it as it is now (#601)")
        } finally {
            server.stop()
            syncing.runs().forEach { it.stop() }
            index.close()
        }
    }

    @Test
    fun `a wrong password is turned down with what to do, and nothing is kept`() {
        val e = assertFailsWith<ImapSignInException> { accounts.addImap(request(), "not-the-password") }
        assertTrue(e.refused)
        assertFalse("not-the-password" in e.message!!)
        assertTrue("app password" in e.message!!)
        assertTrue(accounts.all().isEmpty())
        assertNull(secrets.get("imap:$email"))
        assertNull(store.account(acct))
    }

    @Test
    fun `a password the server stops taking isn't tried again each round`() {
        accounts.addImap(request(), password)
        user.setPassword("changed-at-the-provider")
        val engine = accounts.run(acct)!!.engine
        val first = assertFailsWith<ImapSignInException> { engine.run() }
        assertTrue("turned down" in first.message!!)
        val again = assertFailsWith<ImapSignInException> { engine.run() }
        assertTrue("Sign in to it again" in again.message!!)
        assertEquals(again.message, engine.progress.lastError?.substringAfter(": "))
    }

    @Test
    fun `a sign-in the IMAP server can't check for now isn't the password turned down, and is tried again`() {
        var answer = "[UNAVAILABLE] Temporary authentication failure"
        val asked = java.util.concurrent.atomic.AtomicInteger()
        ServerSocket(0).use { socket ->
            Thread {
                while (true) {
                    val c = runCatching { socket.accept() }.getOrNull() ?: break
                    c.use {
                        val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val out = c.getOutputStream()
                        fun say(line: String) { out.write("$line\r\n".toByteArray()); out.flush() }
                        say("* OK fake")
                        while (true) {
                            val (tag, command) = (input.readLine() ?: break).split(' ').let { it[0] to it.getOrElse(1) { "" }.uppercase() }
                            when (command) {
                                "CAPABILITY" -> { say("* CAPABILITY IMAP4rev1"); say("$tag OK") }
                                "LOGIN" -> { asked.incrementAndGet(); say("$tag NO $answer") }
                                else -> say("$tag OK")
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val settings = ImapSettings(Presets.OTHER, null, "127.0.0.1", socket.localPort, Security.NONE, username = email)
            ImapConnection(settings, { password }, putOffMillis = 0).use { c ->
                for (forNow in listOf(answer, "[ALERT] Too many simultaneous connections. (Failure)", "[LIMIT] Maximum number of connections from user+IP exceeded",
                    // Zoho Mail's own words.
                    "Your account is temporarily blocked for IMAP use. This may happen if you exceed the maximum number of simultaneous IMAP connections allowed. Kindly try after some time.")) {
                    answer = forNow
                    val e = assertFailsWith<ImapSignInException> { c.store() }
                    assertEquals("127.0.0.1 couldn't check Mail's sign-in just now. Try again in a moment.", e.message)
                    assertFalse(e.refused || c.refused)
                    // Get new mail doesn't say to check the internet connection: the server answered.
                    assertEquals(SyncProblem.FAILED, SyncProblem.of(e))
                }
                answer = "[AUTHENTICATIONFAILED] Invalid credentials"
                assertTrue(assertFailsWith<ImapSignInException> { c.store() }.refused)
                assertTrue(c.refused)
            }
            // Many asking at once (a batch of bodies): one sign-in, not one each.
            answer = "[UNAVAILABLE] Temporary authentication failure"
            for (use in listOf<(ImapConnection) -> Unit>({ it.store() }, { c -> c.withFolder("INBOX") { } }, { c -> c.upload("INBOX") { } })) {
                asked.set(0)
                ImapConnection(settings, { password }).use { c -> repeat(20) { assertFalse(assertFailsWith<ImapSignInException> { use(c) }.refused) } }
                assertEquals(1, asked.get())
            }
        }
    }

    @Test
    fun `a refused password shows as refused, and signing in again with a new one replaces it and syncs again`() {
        accounts.addImap(request(), password)
        assertEquals("signed-in", accounts.all().single().state)
        user.setPassword("changed-at-the-provider")
        assertFailsWith<ImapSignInException> { accounts.run(acct)!!.engine.run() }
        assertEquals("refused", accounts.all().single().state)
        // Another server's names come with it, so signing in again asks only for the password.
        val names = accounts.all().single().server!!
        assertEquals(listOf("127.0.0.1", green.imap.port.toString(), Security.NONE, "ada@example.org"), listOf(names.imapHost, names.imapPort.toString(), names.imapSecurity, names.username))
        // The old password is turned down again, and changes nothing.
        assertFailsWith<ImapSignInException> { accounts.addImap(request(), password) }
        assertEquals(password, secrets.get("imap:$email"))
        val view = accounts.addImap(request(), "changed-at-the-provider")
        assertEquals("signed-in", view.state)
        assertEquals("changed-at-the-provider", secrets.get("imap:$email"))
        accounts.run(acct)!!.engine.run()
        assertEquals(listOf("Hello"), store.threads(acct, Place.INBOX, 10, null).map { it.subject })
        assertFalse(logged.any { "changed-at-the-provider" in it })
    }

    @Test
    fun `a password the keyring doesn't keep fails with what to do, and the account's work goes on with the one before`() {
        accounts.addImap(request(), password)
        val run = accounts.run(acct)!!
        user.setPassword("a-new-one")
        locked = true
        val body = mapOf("email" to email, "provider" to "other", "imapHost" to "127.0.0.1", "imapPort" to green.imap.port, "imapSecurity" to "none", "password" to "a-new-one")
        val (status, said) = call("POST", "/api/accounts/imap", body)
        assertEquals(400 to "Mail couldn't keep this password: the system keyring didn't take it. If it is locked, unlock it and try again.", status to said["error"])
        assertTrue(accounts.run(acct) === run && !run.stopped)
        assertEquals(password, secrets.get("imap:$email"))
        locked = false
        assertEquals(200, call("POST", "/api/accounts/imap", body).first)
        assertTrue(run.stopped && accounts.run(acct) !== run)
    }

    @Test
    fun `a send whose answer was lost isn't sent again after signing in again - an IMAP account's, and a Gmail one's`() {
        val handed = java.util.concurrent.atomic.AtomicInteger()
        fun lostThenSignedIn(id: String, to: Accounts, signIn: () -> Unit) {
            // A message of its own for each account: the same one would be known to have been tried from the other.
            val request = SendRequest(to = "tess@example.com", subject = "Hi", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-lost-from-${id.substringBefore(':')}")
            handed.set(0)
            signIn()
            assertFailsWith<SendUncertainException> { to.run(id)!!.outbox.send(id, request) }
            signIn()
            // Not in Sent, which on some servers (iCloud Mail) says nothing: it may still have gone.
            assertFailsWith<SendUncertainException> { to.run(id)!!.outbox.send(id, request.copy(retry = true)) }
            assertEquals(1, handed.get())
        }
        // Takes the message, then closes the connection without a word.
        ServerSocket(0).use { smtp ->
            Thread {
                while (true) (runCatching { smtp.accept() }.getOrNull() ?: break).use { c ->
                    val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                    fun say(line: String) { c.getOutputStream().write("$line\r\n".toByteArray()); c.getOutputStream().flush() }
                    say("220 fake ESMTP")
                    while (true) {
                        if (!(input.readLine() ?: break).startsWith("DATA")) { say("250 ok"); continue }
                        say("354 go ahead")
                        while (input.readLine().let { it != null && it != "." }) Unit
                        handed.incrementAndGet()
                        break
                    }
                }
            }.apply { isDaemon = true; start() }
            green.managers.imapHostManager.createMailbox(user, "Sent")
            lostThenSignedIn(acct, accounts) { accounts.addImap(request().copy(smtpHost = "127.0.0.1", smtpPort = smtp.localPort, smtpSecurity = Security.NONE), password) }
        }
        val gmail = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        gmail.createContext("/") { ex ->
            val send = ex.requestURI.path.endsWith("/messages/send")
            if (send) handed.incrementAndGet()
            ex.sendResponseHeaders(if (send) 500 else 200, 2)
            ex.responseBody.use { it.write("{}".toByteArray()) }
        }
        gmail.start()
        try {
            val other = Accounts(
                store, MemorySecrets(), AccountList(dir.resolve("other.json")), ContentFiles(dir), null,
                gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:${gmail.address.port}") }, signIn = null, sync = false, log = {},
            )
            other.migrate(dir.resolve("no-token.json"))
            val token = json.createObjectNode().put("token", "t").put("refresh_token", "rt").put("expiry", "2999-01-01T00:00:00Z")
            lostThenSignedIn(Ids.account("bob@example.org"), other) { other.add(SignedIn("bob@example.org", token)) }
        } finally {
            gmail.stop(0)
        }
    }

    @Test
    fun `a draft whose send's answer was lost goes from here and from Drafts, once found in Sent after signing in again`() {
        for (name in listOf("Sent", "Drafts")) green.managers.imapHostManager.createMailbox(user, name)
        val onServer = green.managers.imapHostManager.getFolder(user, "Drafts")
        val id = "d0000000-0000-4000-8000-000000000001"
        val sendId = "send-id-lost-with-a-draft"
        val syncing = Accounts(
            store, secrets, AccountList(dir.resolve("drafting.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, everyMillis = 600_000, log = {},
        )
        val port = ServerSocket(0).use { it.localPort }
        val server = ApiServer(store, null, port, secret = secret, accounts = syncing)
        server.start()
        fun send(retry: Boolean): Pair<Int, Map<String, Any?>> {
            val body = mapOf("to" to "tess@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to sendId, "account" to email, "draft" to id, "retry" to retry)
            val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).header("X-Mail-Secret", secret).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build()
            return http.send(req, HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readValue(it.body()) }
        }
        fun until(what: String, test: () -> Boolean) {
            val end = System.nanoTime() + 10_000_000_000
            while (!test() && System.nanoTime() < end) Thread.sleep(20)
            assertTrue(test(), what)
        }
        // Takes the message, then closes the connection without a word.
        ServerSocket(0).use { smtp ->
            Thread {
                while (true) (runCatching { smtp.accept() }.getOrNull() ?: break).use { c ->
                    val input = c.getInputStream().bufferedReader(Charsets.US_ASCII)
                    fun say(line: String) { c.getOutputStream().write("$line\r\n".toByteArray()); c.getOutputStream().flush() }
                    say("220 fake ESMTP")
                    while (true) {
                        if (!(input.readLine() ?: break).startsWith("DATA")) { say("250 ok"); continue }
                        say("354 go ahead")
                        while (input.readLine().let { it != null && it != "." }) Unit
                        break
                    }
                }
            }.apply { isDaemon = true; start() }
            val request = request().copy(smtpHost = "127.0.0.1", smtpPort = smtp.localPort, smtpSecurity = Security.NONE)
            try {
                syncing.addImap(request, password)
                store.saveDraftIfNewer(DraftNode(id = id, rev = 1, account = acct, kind = "new", route = "new", to = "tess@example.com", subject = "Hi", html = "<p>Hi</p>", open = false, modifiedAt = 0, sendId = sendId))
                syncing.draftsChanged()
                until("the draft copied to Drafts") { onServer.messages.size == 1 }
                val (status, lost) = send(retry = false)
                assertEquals(502, status)
                assertEquals(true, lost["uncertain"])
                assertNotNull(store.draft(id))
                syncing.addImap(request, password)
                // It had gone, and the server files it in Sent.
                green.managers.imapHostManager.getFolder(user, "Sent").appendMessage(MimeMessage(Session.getInstance(Properties())).apply {
                    setFrom(InternetAddress(email))
                    subject = "Hi"
                    setText("Hi")
                    saveChanges()
                    setHeader("Message-ID", Outgoing.messageIdFor(sendId, email))
                }, Flags(), Date(1_700_000_002_000))
                val (found, answer) = send(retry = true)
                assertEquals(200, found)
                assertEquals(true, answer["already"])
                assertNull(store.draft(id))
                until("its copy gone from Drafts") { onServer.messages.isEmpty() }
            } finally {
                server.stop()
                syncing.runs().forEach { it.stop() }
            }
        }
    }

    @Test
    fun `a server that isn't there is said so`() {
        val closed = ServerSocket(0).use { it.localPort }
        val e = assertFailsWith<ImapSignInException> { accounts.addImap(request().copy(imapPort = closed), password) }
        assertFalse(e.refused)
        assertTrue("couldn't connect to 127.0.0.1" in e.message!!, e.message)
    }

    @Test
    fun `signing out removes its mail, its files' records, its folders and its password`() {
        accounts.addImap(request(), password)
        accounts.run(acct)!!.engine.run()
        assertTrue(store.held(acct).isNotEmpty())
        // Nothing to withdraw at the provider, so the app says nothing about it.
        assertEquals(true, accounts.signOut(acct)!!.revoked)
        assertTrue(store.held(acct).isEmpty())
        assertTrue(store.folders(acct).isEmpty())
        assertNull(store.account(acct))
        assertNull(secrets.get("imap:$email"))
        assertTrue(accounts.all().isEmpty())
    }

    @Test
    fun `one address is a Gmail account and an IMAP one, whichever came first, each found by its own name (#840)`() {
        accounts.addImap(request(), password)
        accounts.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt")))
        assertEquals(listOf(acct to email, "gmail:$email" to "$email/gmail"), accounts.all().map { it.id to it.handle })
        assertEquals(listOf(acct, "gmail:$email"), listOf(email, "$email/gmail").map(accounts::idOf))
        // Signed in to again, neither is added twice, nor takes the other's place.
        accounts.addImap(request(), password)
        accounts.add(SignedIn(email, json.createObjectNode().put("refresh_token", "rt2")))
        assertEquals(listOf(acct, "gmail:$email"), accounts.ids())
        accounts.remove("gmail:$email")
        assertEquals(listOf(acct), accounts.ids())
        // The other's mail and password are left: it goes on as it was.
        assertEquals("signed-in", accounts.all().single().state)
        accounts.run(acct)!!.engine.run()
    }

    @Test
    fun `the API adds an IMAP account behind the secret, makes changes on its server, and refuses sends with no SMTP server in words`() {
        val body = mapOf("email" to email, "password" to password, "provider" to "other", "imapHost" to "127.0.0.1", "imapPort" to green.imap.port, "imapSecurity" to "none")
        assertEquals(403, call("POST", "/api/accounts/imap", body, withSecret = false).first)
        val (bad, badBody) = call("POST", "/api/accounts/imap", body + ("password" to "wrong-one"))
        assertEquals(401, bad)
        assertFalse("wrong-one" in badBody["error"].toString())
        val (noTls, noTlsBody) = call("POST", "/api/accounts/imap", body + ("imapHost" to "mail.example.com"))
        assertEquals(400, noTls)
        assertTrue("SSL/TLS" in noTlsBody["error"].toString())
        val (ok, added) = call("POST", "/api/accounts/imap", body)
        assertEquals(200, ok)
        assertEquals(acct, added["id"])
        assertEquals("imap", added["provider"])
        // The answer to the add, as the list after it, never carries the password.
        assertFalse(password in json.writeValueAsString(added))
        accounts.run(acct)!!.engine.run()

        val (_, listed) = call("GET", "/api/accounts", withSecret = false)
        @Suppress("UNCHECKED_CAST") val list = listed["accounts"] as List<Map<String, Any?>>
        assertEquals(listOf("imap"), list.map { it["provider"] })
        // Another server's names, for Sign in again; never its password.
        @Suppress("UNCHECKED_CAST") val names = list.single()["server"] as Map<String, Any?>
        assertEquals("127.0.0.1", names["imapHost"])
        assertFalse(password in json.writeValueAsString(listed))

        val (_, inbox) = call("GET", "/api/threads?place=inbox")
        @Suppress("UNCHECKED_CAST") val threads = inbox["threads"] as List<Map<String, Any?>>
        val thread = threads.single()
        assertEquals(email, thread["account"])
        val (_, changed) = call("POST", "/api/threads/change", mapOf("threads" to listOf(thread["id"]), "unread" to false))
        assertEquals(emptyList<Any>(), changed["failed"])
        // Made on the server: the message is \Seen there, and the thread read here.
        assertTrue(green.managers.imapHostManager.getInbox(green.managers.userManager.getUser(email)).messages.single().isSet(jakarta.mail.Flags.Flag.SEEN))
        val (_, after) = call("GET", "/api/threads/${java.net.URLEncoder.encode(thread["id"] as String, Charsets.UTF_8)}")
        assertEquals(false, after["unread"])

        val (sent, sentBody) = call("POST", "/api/send", mapOf("to" to "tess@example.com", "subject" to "Hi", "text" to "Hi", "html" to "<p>Hi</p>", "sendId" to "a".repeat(20), "account" to email))
        assertEquals(400, sent)
        // Added with no SMTP server: sending says what to do.
        assertTrue("no SMTP server" in sentBody["error"].toString())

        // Bodies come from the server when a thread is opened.
        val (_, bodies) = call("GET", "/api/threads/${java.net.URLEncoder.encode(thread["id"] as String, Charsets.UTF_8)}/bodies")
        @Suppress("UNCHECKED_CAST") val messages = bodies["messages"] as List<Map<String, Any?>>
        assertEquals("Hi Ada.", messages.single()["text"].toString().trim())

        val (out, _) = call("DELETE", "/api/accounts/${java.net.URLEncoder.encode(acct, Charsets.UTF_8)}")
        assertEquals(200, out)
        assertNotNull(accounts.all())
        assertTrue(accounts.all().isEmpty())
    }
}
