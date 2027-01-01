package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.graph.FakeMicrosoft
import org.liberationdata.mail.graph.GraphClient
import org.liberationdata.mail.graph.GraphOutbox
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Microsoft account added, read, and signed out of, against a made-up Microsoft: nothing here reaches it, or the real keyring. */
class MicrosoftAccountsTest {
    private val ms = FakeMicrosoft()
    private val dir = Files.createTempDirectory("microsoft-accounts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val secrets = MemorySecrets()
    private val logged = mutableListOf<String>()
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val client = MicrosoftClient("00000000-0000-0000-0000-000000000001", authority = ms.root)

    /** Every Accounts a test makes: their runs are stopped before the fake goes, so none goes on asking for it (#722). */
    private val made = mutableListOf<Accounts>()

    private fun accounts(microsoft: MicrosoftSignIn? = MicrosoftSignIn(client, graph = ms.base), sync: Boolean = true) = Accounts(
        store, secrets, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = sync, everyMillis = 600_000, log = { logged += it },
        microsoft = microsoft, graphFor = { GraphClient(OAuthToken(it, keepAccess = false), base = ms.base) },
    ).also { made += it }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        for (accounts in made) accounts.runs().toList().forEach { it.stop() }
        ms.close()
        store.close()
        dir.deleteRecursively()
    }

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.nanoTime() + 20_000_000_000L
        while (!check()) {
            if (System.nanoTime() > until) throw AssertionError("never: $what")
            Thread.sleep(20)
        }
    }

    /** Through Microsoft's page, as the browser would: the code back to Mail's listener. */
    private fun signIn(accounts: Accounts, again: String? = null) {
        val asked = BrowserSignIn.query(URI.create(accounts.signInMicrosoft(again)).rawQuery)
        val redirect = asked.getValue("redirect_uri").replace("//localhost:", "//127.0.0.1:")
        http.send(HttpRequest.newBuilder(URI.create(redirect + "?" + BrowserSignIn.form("state" to asked.getValue("state"), "code" to "code-1"))).GET().build(), HttpResponse.BodyHandlers.ofString())
        eventually("signed in") { accounts.signInState?.state != "waiting" }
    }

    @Test
    fun `its other mail addresses are learned after a sync, and are the person's own (#275)`() {
        ms.proxyAddresses = listOf("SMTP:${ms.email.uppercase()}", "smtp:Sales@Example.org", "SIP:${ms.email}", "x500:/o=example")
        val accounts = accounts()
        signIn(accounts)
        eventually("its aliases") { accounts.all().single().aliases == listOf("sales@example.org") }
        // Mail from one is from the person: it has no sound, where Tess's beside it does.
        val id = Ids.account(ms.email, "microsoft")
        val arrived = CopyOnWriteArrayList<String>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.ARRIVED) arrived += ids }
        ms.deliver(FakeMicrosoft.Msg("own", "F-INBOX", "Note to self", Instant.now(), from = "Sales@Example.org"))
        ms.deliver(FakeMicrosoft.Msg("tess", "F-INBOX", "Hello", Instant.now()))
        accounts.run(id)!!.syncSoon()
        eventually("the new mail told") { arrived.isNotEmpty() }
        assertEquals(setOf("own", "tess"), store.held(id).map { it.providerId }.toSet())
        assertEquals(listOf(store.messages(listOf(Ids.message(id, "tess"))).single().threadId), arrived.toList())
    }

    @Test
    fun `without Mail's Microsoft client none can be added`() {
        val accounts = accounts(microsoft = null)
        assertFalse(accounts.canSignInMicrosoft)
        assertFailsWith<IllegalStateException> { accounts.signInMicrosoft() }
    }

    @Test
    fun `signed in, its refresh token alone is in the keyring, its mail comes in, can be changed, and mail goes from it once`() {
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Hello", Instant.parse("2026-12-01T00:00:00Z")))
        val accounts = accounts()
        assertTrue(accounts.canSignInMicrosoft)
        signIn(accounts)
        assertEquals("signed-in", accounts.signInState?.state)
        val id = Ids.account(ms.email, "microsoft")
        val view = accounts.all().single()
        assertEquals(id, view.id)
        assertEquals("microsoft", view.provider)
        assertNull(view.contacts)
        assertEquals("Outlook", accounts.serviceOf(id))
        val kept = json.readTree(secrets.get("microsoft:${ms.email}"))
        assertTrue(kept.hasNonNull("refresh_token"))
        assertFalse(kept.has("token"))
        assertNull(secrets.get(ms.email))
        eventually("its mail") { store.held(id).any { it.providerId == "m1" } }

        val run = accounts.run(id)!!
        val thread = store.messages(listOf(Ids.message(id, "m1"))).single().threadId
        run.changes.apply(thread, ThreadChange(unread = false, mailbox = "archive"))
        assertTrue(ms.messages.getValue("m1").isRead)
        assertEquals("F-ARCHIVE", ms.messages.getValue("m1").folder)
        assertFailsWith<ChangeFailedException> { run.changes.apply(thread, ThreadChange(quiet = "newsletter")) }
        val request = SendRequest(to = "tess@example.com", subject = "Hi", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-microsoft-01")
        run.outbox.deliver(id, request)
        assertTrue(run.outbox.deliver(id, request).already)
        assertEquals(1, ms.sent.size)
        assertEquals(GraphOutbox.FILES_LIMIT, run.outbox.filesLimit(id))
        assertNotNull(run.drafts)
        // Nothing without a recipient goes: refused in words before Graph is asked.
        assertFailsWith<SendRefusedException> { run.outbox.send(id, SendRequest(to = "", subject = "Hi", text = "Hi", html = "<p>Hi</p>", sendId = "send-id-microsoft-02")) }
    }

    @Test
    fun `a message with large pictures in its words has each once, its HTML fetched again (#240)`() {
        val pictures = (0..3).joinToString("") { "--b\r\nContent-Type: image/png; name=\"p$it.png\"\r\nContent-ID: <p$it@x>\r\nContent-Transfer-Encoding: base64\r\n\r\n${java.util.Base64.getMimeEncoder().encodeToString(ByteArray(80_000))}\r\n" }
        val html = (0..3).joinToString("") { "<img src=\"cid:p$it@x\">" }
        val mime = "Subject: Plans\r\nMIME-Version: 1.0\r\nContent-Type: multipart/related; boundary=\"b\"\r\n\r\n--b\r\nContent-Type: text/html\r\n\r\n$html\r\n$pictures--b--\r\n"
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Plans", Instant.parse("2026-12-01T00:00:00Z"), mime = mime.toByteArray(), hasAttachments = true))
        val accounts = accounts()
        signIn(accounts)
        val id = Ids.account(ms.email, "microsoft")
        val m1 = Ids.message(id, "m1")
        fun parts() = store.attachmentsOf(listOf(m1))[m1].orEmpty().map { it.partId }
        eventually("its body") { store.messages(listOf(m1)).singleOrNull()?.bodyFetched == true }
        assertEquals(listOf("f.0", "f.1", "f.2", "f.3"), parts())
        store.forgetHtml(listOf(m1))
        accounts.run(id)!!.content.bodiesNow(listOf(m1))
        assertEquals(true, store.messages(listOf(m1)).single().bodyFetched)
        assertEquals(listOf("f.0", "f.1", "f.2", "f.3"), parts())
    }

    @Test
    fun `signing out forgets the sign-in and the mail here, and says Microsoft still lists Mail's access`() {
        ms.deliver(FakeMicrosoft.Msg("m1", "F-INBOX", "Hello", Instant.parse("2026-12-01T00:00:00Z")))
        val accounts = accounts()
        signIn(accounts)
        val id = Ids.account(ms.email, "microsoft")
        eventually("its mail") { store.held(id).isNotEmpty() }
        val out = accounts.signOut(id)!!
        assertFalse(out.revoked)
        assertNull(secrets.get("microsoft:${ms.email}"))
        assertTrue(store.held(id).isEmpty())
        assertTrue(accounts.all().isEmpty())
    }

    @Test
    fun `an address Mail has as another kind of account is added as Microsoft's too, beside it (#840)`() {
        // No sync: the Gmail account's would reach for Google.
        val accounts = accounts(sync = false)
        accounts.add(SignedIn(ms.email, json.createObjectNode().put("refresh_token", "rt-g").put("token", "at").put("account", ms.email)))
        signIn(accounts)
        assertEquals("signed-in", accounts.signInState?.state)
        assertEquals(listOf("gmail" to ms.email, "microsoft" to "${ms.email}/microsoft"), accounts.all().map { it.provider to it.handle })
        assertEquals("microsoft:${ms.email}", accounts.idOf("${ms.email}/microsoft"))
    }
}
