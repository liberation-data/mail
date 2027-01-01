package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.sun.net.httpserver.HttpServer
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.QuietRuleList
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Signing out withdraws Mail's access at a made-up Google on localhost; nothing here reaches Google. */
class RevokeTest {
    private val json = jacksonObjectMapper()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val dir = Files.createTempDirectory("revoke-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val secrets = MemorySecrets()
    /** Each revoke's form, decoded. */
    private val revoked = Collections.synchronizedList(mutableListOf<String>())
    @Volatile private var answer = 200 to "{}"

    init {
        server.createContext("/revoke") { ex ->
            ex.use {
                revoked += URLDecoder.decode(String(ex.requestBody.readAllBytes()), StandardCharsets.UTF_8)
                val bytes = answer.second.toByteArray()
                ex.sendResponseHeaders(answer.first, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        store.close()
    }

    @Volatile private var rules: () -> QuietRuleList = { QuietRuleList(1) }
    private val revoke get() = GoogleRevoke("http://127.0.0.1:${server.address.port}/revoke")

    private fun accounts(revoke: ((String) -> Boolean)? = this.revoke) = Accounts(
        store, secrets, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, revoke = revoke, quietRules = { rules() },
    )

    private fun token(email: String) = json.createObjectNode().put("refresh_token", "rt-$email").put("token", "at").put("account", email)

    @Test
    fun `signing out revokes the account's refresh token, and says so`() {
        val a = accounts()
        a.migrate(dir.resolve("none.json"))
        val ada = a.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        // What a rule moved in its Gmail is noted here (#428): it goes too.
        val bob = a.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        for (id in listOf(ada, bob)) a.quietMoved.done(id, "$id:t:1", "$id:m:1")
        assertEquals(Accounts.SignedOut(revoked = true), a.signOut(ada)?.copy(at = null))
        assertEquals(listOf(bob), a.quietMoved.all().map { it.account })
        // Still in the list, though its mail isn't here for now (a new store): what was moved can still be put back.
        store.removeAccount(bob)
        a.forgetQuietMoves()
        assertEquals(listOf(bob), a.quietMoved.all().map { it.account })
        // The rules can't be read: they aren't lost.
        rules = { throw java.io.UncheckedIOException(java.io.IOException("no disk")) }
        a.forgetQuietMoves()
        assertEquals(listOf(bob), a.quietMoved.all().map { it.account })
        // Their file is gone or damaged: nobody removed them, so nothing is to be put back, now or once one is made.
        rules = { QuietRuleList() }
        a.forgetQuietMoves()
        assertEquals(emptyList(), a.quietMoved.all())
        assertEquals(listOf("token=rt-ada@example.org"), revoked)
        assertNull(secrets.get("ada@example.org"))
    }

    @Test
    fun `a token Google no longer knows counts as revoked, any other refusal does not, and it still signs out`() {
        val a = accounts()
        a.migrate(dir.resolve("none.json"))
        val ada = a.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = a.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        answer = 400 to """{"error":"invalid_token"}"""
        assertEquals(true, a.signOut(ada)?.revoked)
        answer = 503 to "{}"
        assertEquals(false, a.signOut(bob)?.revoked)
        assertNull(secrets.get("bob@example.org"))
        assertTrue(a.ids().isEmpty())
    }

    @Test
    fun `Google out of reach still signs out, and no such account is null`() {
        val a = accounts(GoogleRevoke("http://127.0.0.1:1/revoke"))
        a.migrate(dir.resolve("none.json"))
        val ada = a.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        assertEquals(false, a.signOut(ada)?.revoked)
        assertNull(a.signOut(ada))
        assertFalse(a.remove(ada))
    }

    @Test
    fun `a sign-in to the address while its access is withdrawn waits, so the revoke can't end the new sign-in`() {
        lateinit var a: Accounts
        var landedDuring: Boolean? = null
        var again: Thread? = null
        a = accounts(revoke = {
            // Signed in again while Google is still withdrawing the old sign-in's access.
            again = Thread { a.add(SignedIn("ada@example.org", token("ada@example.org"))) }.apply { start() }
            val until = System.currentTimeMillis() + 1_000
            while (secrets.get("ada@example.org") == null && System.currentTimeMillis() < until) Thread.sleep(10)
            landedDuring = secrets.get("ada@example.org") != null
            true
        })
        a.migrate(dir.resolve("none.json"))
        val ada = a.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        assertEquals(true, a.signOut(ada)?.revoked)
        again!!.join(10_000)
        assertEquals(false, landedDuring)
        assertEquals(listOf(ada), a.ids())
        assertTrue(secrets.get("ada@example.org") != null)
    }

    @Test
    fun `a sign-out that fails before its revoke doesn't leave a sign-in to the address waiting`() {
        // The keyring turns the delete down once (locked, say): the sign-out fails, and nothing is withdrawing.
        var refuse = true
        val flaky = object : Secrets by secrets {
            override fun delete(name: String, ask: Boolean) {
                if (refuse) { refuse = false; throw IllegalStateException("keyring locked") }
                secrets.delete(name)
            }
        }
        val a = Accounts(
            store, flaky, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, revoke = { true },
        )
        a.migrate(dir.resolve("none.json"))
        a.add(SignedIn("ada@example.org", token("ada@example.org")))
        assertFailsWith<IllegalStateException> { a.signOut(Ids.account("ada@example.org")) }
        val started = System.nanoTime()
        a.add(SignedIn("ada@example.org", token("ada@example.org")))
        // Were it left marked, this sign-in would wait out the full 30 s.
        assertTrue(System.nanoTime() - started < 10_000_000_000L)
    }

    @Test
    fun `without a revoke (tests, and services with no Google), nothing is sent`() {
        val a = accounts(revoke = null)
        a.migrate(dir.resolve("none.json"))
        val ada = a.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        assertEquals(false, a.signOut(ada)?.revoked)
        assertTrue(revoked.isEmpty())
    }
}
