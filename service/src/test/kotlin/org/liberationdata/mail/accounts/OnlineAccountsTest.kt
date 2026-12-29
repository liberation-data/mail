package org.liberationdata.mail.accounts

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.liberationdata.mail.imap.ImapRequest
import org.liberationdata.mail.imap.ImapSettingsException
import org.liberationdata.mail.imap.Presets
import java.nio.file.Path

/** GNOME's accounts as Mail reads them (#308), against a made-up GNOME Online Accounts on a bus of the test's own. */
@EnabledIf("canRun")
class OnlineAccountsTest {
    @TempDir lateinit var dir: Path
    private lateinit var bus: FakeSecretService
    private lateinit var gnome: FakeOnlineAccounts
    private val accounts by lazy { OnlineAccounts(bus::connect) }

    @BeforeEach fun start() {
        bus = FakeSecretService(dir)
        gnome = FakeOnlineAccounts(bus.connect())
    }

    @AfterEach fun stop() {
        gnome.close()
        bus.close()
    }

    private fun imapOf(id: String) = accounts.list().single { it.id == id }.imap

    @Test
    fun `lists those with mail switched on, an IMAP one with its servers`() {
        gnome.addGoogle("g1", "Ada@example.org")
        gnome.addImap("i1", "bo@example.net", "made-up")
        gnome.addImap("i2", "cy@example.net", "made-up")
        gnome.switchOff("i2")
        assertEquals(
            setOf(
                OnlineAccount("g1", "google", "ada@example.org"),
                OnlineAccount("i1", "imap_smtp", "bo@example.net", ImapRequest(
                    email = "bo@example.net", service = "other", imapHost = "imap.example.org", imapSecurity = "ssl",
                    smtpHost = "smtp.example.org", smtpPort = 2587, smtpSecurity = "starttls", username = "bo@example.net",
                )),
            ),
            accounts.list().toSet(),
        )
    }

    @Test
    fun `its servers are known for whose they are, and one reached with no encryption isn't used`() {
        fun found(host: String, vararg more: Pair<String, Any>) = gnome.addImap("i1", "bo@example.net", "made-up", "ImapHost" to host, *more).let { Presets.found(imapOf("i1")!!) }
        assertEquals(listOf("icloud", null, 993), found("imap.mail.me.com").run { listOf(service, region, imapPort) })
        assertEquals(listOf("zoho", "com.au", 993), found("imappro.zoho.com.au:993").run { listOf(service, region, imapPort) })
        assertEquals(listOf("zoho", "ca"), found("imap.zohocloud.ca").run { listOf(service, region) })
        assertEquals(listOf("other", null), found("imap.zoho.ca").run { listOf(service, region) })
        assertEquals(listOf("other", 1143, "starttls"), found("imap.zoho.example:1143", "ImapUseSsl" to false, "ImapUseTls" to true).run { listOf(service, imapPort, imapSecurity) })
        assertThrows(ImapSettingsException::class.java) { found("imap.example.org", "ImapUseSsl" to false) }
    }

    @Test
    fun `an SMTP server with a name and password of its own has them, and one that takes no sign-in is left out`() {
        gnome.addImap("i1", "bo@example.net", "made-up", "SmtpUseAuth" to true, "SmtpUserName" to "bo-sends")
        gnome.setSmtpPassword("i1", "made-up-too")
        assertEquals(listOf("bo@example.net", "bo-sends"), Presets.found(imapOf("i1")!!).run { listOf(username, smtpUsername) })
        assertEquals(listOf("made-up", "made-up-too"), listOf(accounts.password("i1"), accounts.password("i1", smtp = true)))
        gnome.addImap("i1", "bo@example.net", "made-up", "SmtpUseAuth" to false)
        assertNull(Presets.found(imapOf("i1")!!).smtpHost)
    }

    @Test
    fun `gives an account's password while its mail is on, and doesn't take a refusal for its end`() {
        gnome.addImap("i1", "bo@example.net", "made-up")
        assertEquals("made-up", accounts.password("i1"))
        gnome.locked = true
        assertThrows(Exception::class.java) { accounts.password("i1") }
        gnome.locked = false
        gnome.switchOff("i1")
        assertNull(accounts.password("i1"))
        assertNull(accounts.password("nobody"))
    }

    @Test
    fun `none where GNOME Online Accounts isn't there`() {
        gnome.close()
        assertEquals(emptyList<OnlineAccount>(), accounts.list())
        assertThrows(Exception::class.java) { accounts.ask() }
        assertThrows(Exception::class.java) { accounts.password("i1") }
    }

    companion object {
        @JvmStatic fun canRun() = FakeSecretService.canRun
    }
}
