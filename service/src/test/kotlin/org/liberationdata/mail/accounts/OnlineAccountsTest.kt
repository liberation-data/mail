package org.liberationdata.mail.accounts

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIf
import org.junit.jupiter.api.io.TempDir
import org.liberationdata.mail.imap.ImapSettings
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
                OnlineAccount("i1", "imap_smtp", "bo@example.net", ImapSettings(
                    service = "other", imapHost = "imap.example.org", imapPort = 993, imapSecurity = "ssl",
                    smtpHost = "smtp.example.org", smtpPort = 2587, smtpSecurity = "starttls", username = "bo@example.net",
                )),
            ),
            accounts.list().toSet(),
        )
    }

    @Test
    fun `a server reached with no encryption isn't used`() {
        gnome.addImap("i1", "bo@example.net", "made-up", "ImapUseSsl" to false)
        assertNull(imapOf("i1"))
        gnome.addImap("i2", "cy@example.net", "made-up", "ImapHost" to "imap.example.org:1143", "ImapUseSsl" to false, "ImapUseTls" to true, "SmtpUseTls" to false)
        val imap = imapOf("i2")!!
        assertEquals(listOf("imap.example.org", 1143, "starttls", null, null), listOf(imap.imapHost, imap.imapPort, imap.imapSecurity, imap.smtpHost, imap.smtpPort))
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
        assertThrows(Exception::class.java) { accounts.password("i1") }
    }

    companion object {
        @JvmStatic fun canRun() = FakeSecretService.canRun
    }
}
