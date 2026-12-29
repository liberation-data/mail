package org.liberationdata.mail.imap

import com.icegreen.greenmail.util.GreenMail
import com.icegreen.greenmail.util.ServerSetup
import jakarta.mail.Flags
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.Keyring
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.accounts.KeyringState
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.Secrets
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Place
import org.liberationdata.mail.sync.SyncProblem
import java.nio.file.Files
import java.time.Duration
import java.util.Date
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** An IMAP account whose password is in a keyring that is locked as Mail starts: against GreenMail, with a keyring in memory. */
class ImapKeyringTest {
    private val green = GreenMail(ServerSetup(0, "127.0.0.1", ServerSetup.PROTOCOL_IMAP).dynamicPort()).apply { start() }
    private val email = "ada@example.org"
    private val password = "made-up-app-password"
    private val user = green.setUser(email, email, password)
    private val dir = Files.createTempDirectory("imap-keyring-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val acct = Ids.account(email, "imap")
    private val runs = mutableListOf<Accounts>()

    /** Locked as [locked] says; asked to unlock, it stays as it is, and counts the question. */
    private class Locking : Secrets {
        val kept = MemorySecrets()
        @Volatile var locked = false
        val asked = AtomicInteger()
        override fun get(name: String) = if (locked) throw KeyringNotOpenException(KeyringState.LOCKED) else kept.get(name)
        override fun put(name: String, value: String) = kept.put(name, value)
        override fun delete(name: String, ask: Boolean) = kept.delete(name)
        override fun state() = if (locked) KeyringState.LOCKED else KeyringState.OPEN
        override fun unlock() {
            asked.incrementAndGet()
        }
    }
    private val secrets = Locking()
    /** The keyring of each Accounts made, as it would make one itself ([Keyring.of]): stopped looking after each test (#731). */
    private val keyrings = java.util.concurrent.CopyOnWriteArrayList<Keyring>()

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        runs.forEach { a -> a.runs().forEach { it.stop() } }
        keyrings.forEach { it.close() }
        green.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun accounts(keyring: Secrets) = Accounts(
        store, Keyring.of(keyring).also { keyrings += it }, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, everyMillis = 600_000, log = {},
    ).also { runs += it; it.migrate(dir.resolve("no-token.json")) }

    private fun arrive(subject: String) {
        val m = MimeMessage(Session.getInstance(Properties())).apply {
            setFrom(InternetAddress("Tess <tess@example.com>"))
            setRecipients(Message.RecipientType.TO, email)
            this.subject = subject
            setText("Hi Ada.")
            saveChanges()
        }
        green.managers.imapHostManager.getInbox(user).appendMessage(m, Flags(), Date(1_700_000_000_000))
    }

    private fun until(what: String, done: () -> Boolean) {
        val end = System.nanoTime() + 20_000_000_000
        while (!done()) {
            check(System.nanoTime() < end) { what }
            Thread.sleep(20)
        }
    }

    private fun subjects() = store.threads(acct, Place.INBOX, 10, null).map { it.subject }

    @Test
    fun `started locked, it asks once, waits, says so once for Get new mail, and gets the mail by itself once unlocked`() {
        accounts(secrets).addImap(ImapRequest(email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE), password)
        runs.forEach { a -> a.runs().forEach { it.stop() } }
        arrive("Hello")
        // The next start, locked.
        secrets.locked = true
        val keyring = Keyring({ secrets }, Duration.ofMillis(20), Duration.ofMillis(100))
        val accounts = accounts(keyring)
        accounts.startAll()
        until("not asked") { secrets.asked.get() == 1 && accounts.keyringState == KeyringState.LOCKED }
        assertNull(accounts.run(acct))
        assertEquals("signed-in", accounts.all().single().state)
        assertEquals(mapOf(email to SyncProblem.LOCKED), accounts.checkNow(Duration.ofSeconds(5)))
        assertEquals(2, secrets.asked.get())
        assertEquals(emptyList(), subjects())
        // Unlocked elsewhere: no press.
        secrets.locked = false
        until("its mail never came") { subjects() == listOf("Hello") }
        assertEquals(KeyringState.OPEN, accounts.keyringState)
        // Locked again: what it holds goes on, and asks nobody.
        secrets.locked = true
        arrive("Again")
        accounts.checkNow(Duration.ofSeconds(10))
        until("the next round never came") { "Again" in subjects() }
        assertEquals(2, secrets.asked.get())
    }

    @Test
    fun `with no keyring answering, the IMAP sheet says how to bring it back, and nothing is kept`() {
        accounts(secrets).addImap(ImapRequest(email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE), password)
        runs.forEach { a -> a.runs().forEach { it.stop() } }
        // The next start: the keyring with its password never answers.
        val accounts = accounts(Keyring({ null }, Duration.ofMillis(20), Duration.ofMillis(100)))
        accounts.startAll()
        until("not missing") { accounts.keyringState == KeyringState.MISSING }
        val refused = assertFailsWith<ImapSettingsException> {
            accounts.addImap(ImapRequest(email = email, service = Presets.OTHER, imapHost = "127.0.0.1", imapPort = green.imap.port, imapSecurity = Security.NONE), password)
        }
        assertEquals(Accounts.KEYRING_NOT_ANSWERING, refused.message)
        assertEquals(listOf(email), AccountList(dir.resolve("accounts.json")).all().map { it.email })
    }
}
