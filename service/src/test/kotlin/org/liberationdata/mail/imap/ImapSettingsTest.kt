package org.liberationdata.mail.imap

import org.liberationdata.mail.store.FolderRole
import org.liberationdata.mail.store.Folders
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.accounts.AccountEntry
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.id
import org.liberationdata.mail.accounts.secretName
import org.liberationdata.mail.gmail.Ids
import jakarta.mail.AuthenticationFailedException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Server names filled in for Zoho and iCloud, the folders chosen, and ids and accounts.json from before IMAP. */
class ImapSettingsTest {

    @Test
    fun `Zoho's servers by data centre, an organisation's address trying imappro first`() {
        val personal = Presets.candidates(ImapRequest("ada@zohomail.eu", Presets.ZOHO, region = "eu"))
        assertEquals(listOf("imap.zoho.eu"), personal.map { it.imapHost })
        assertEquals(993, personal.single().imapPort)
        assertEquals(Security.SSL, personal.single().imapSecurity)
        assertEquals("smtp.zoho.eu", personal.single().smtpHost)
        assertEquals(465, personal.single().smtpPort)
        assertEquals("ada@zohomail.eu", personal.single().username)
        val org = Presets.candidates(ImapRequest("Ada@Northwind.example", Presets.ZOHO, region = "com.au"))
        assertEquals(listOf("imappro.zoho.com.au", "imap.zoho.com.au"), org.map { it.imapHost })
        assertEquals(listOf("smtppro.zoho.com.au", "smtp.zoho.com.au"), org.map { it.smtpHost })
        assertEquals("ada@northwind.example", org.first().username)
        assertEquals(listOf("imap.zoho.com"), Presets.candidates(ImapRequest("ada@zoho.com", Presets.ZOHO)).map { it.imapHost })
        val canada = Presets.candidates(ImapRequest("ada@northwind.example", Presets.ZOHO, region = "ca"))
        assertEquals(listOf("imappro.zohocloud.ca", "imap.zohocloud.ca"), canada.map { it.imapHost })
        assertEquals(listOf("smtppro.zohocloud.ca", "smtp.zohocloud.ca"), canada.map { it.smtpHost })
        assertEquals(listOf("zoho.jp", "zoho.sa", "zoho.ae", "zoho.com.cn").map { "imap.$it" }, listOf("jp", "sa", "ae", "com.cn").map { Presets.candidates(ImapRequest("ada@northwind.example", Presets.ZOHO, region = it)).last().imapHost })
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("ada@zoho.com", Presets.ZOHO, region = "mars")) }
    }

    @Test
    fun `a password Zoho turns down sends to the App passwords of the account's own data centre`() {
        for ((region, page) in mapOf("eu" to "accounts.zoho.eu", "ca" to "accounts.zohocloud.ca", null to "accounts.zoho.com")) {
            val s = Presets.candidates(ImapRequest("ada@northwind.example", Presets.ZOHO, region)).first()
            val said = ImapConnection.explain(AuthenticationFailedException("no"), s.copy(region = region)).message.orEmpty()
            assertTrue(" $page (" in said, said)
        }
    }

    @Test
    fun `iCloud's servers, the username the address's own part first for Apple's domains`() {
        val apple = Presets.candidates(ImapRequest("ada@icloud.com", Presets.ICLOUD))
        assertEquals(listOf("ada", "ada@icloud.com"), apple.map { it.username })
        assertTrue(apple.all { it.imapHost == "imap.mail.me.com" && it.imapPort == 993 && it.imapSecurity == Security.SSL })
        assertTrue(apple.all { it.smtpHost == "smtp.mail.me.com" && it.smtpPort == 587 && it.smtpSecurity == Security.STARTTLS })
        assertEquals(listOf("ada@northwind.example"), Presets.candidates(ImapRequest("ada@northwind.example", Presets.ICLOUD)).map { it.username })
    }

    @Test
    fun `another server by its names, never without TLS beyond this computer`() {
        val s = Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = " Mail.Example.org ", smtpHost = "smtp.example.org", smtpSecurity = Security.STARTTLS)).single()
        assertEquals("mail.example.org", s.imapHost)
        assertEquals(993, s.imapPort)
        assertEquals(587, s.smtpPort)
        assertEquals("ada@example.org", s.username)
        assertEquals(143, Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "mail.example.org", imapSecurity = Security.STARTTLS)).single().imapPort)
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "mail.example.org", imapSecurity = Security.NONE)) }
        assertEquals(Security.NONE, Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "localhost", imapPort = 1143, imapSecurity = Security.NONE)).single().imapSecurity)
        // SMTP is kept for sending with the same password: no TLS only on this computer too.
        assertFailsWith<ImapSettingsException> {
            Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "mail.example.org", smtpHost = "smtp.example.org", smtpSecurity = Security.NONE))
        }
        assertEquals(Security.NONE, Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "mail.example.org", smtpHost = "localhost", smtpSecurity = Security.NONE)).single().smtpSecurity)
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER)) }
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "mail example")) }
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("ada@example.org", Presets.OTHER, imapHost = "mail.example.org", imapPort = 70000)) }
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("not an address", Presets.ZOHO)) }
        assertFailsWith<ImapSettingsException> { Presets.candidates(ImapRequest("ada@example.org", "aol")) }
    }

    @Test
    fun `folders by SPECIAL-USE first, then by their usual names, nested or not`() {
        val marked = ImapFolders.choose(listOf(
            ListedFolder("INBOX", '/', emptySet()),
            ListedFolder("Sent", '/', emptySet()),
            ListedFolder("Gesendet", '/', setOf("\\Sent", "\\HasNoChildren")),
            ListedFolder("Papierkorb", '/', setOf("\\Trash")),
            ListedFolder("Archive", '/', setOf("\\Noselect")),
        ))
        assertEquals(mapOf(FolderRole.INBOX to "INBOX", FolderRole.SENT to "Gesendet", FolderRole.TRASH to "Papierkorb"), marked)
        val apple = ImapFolders.choose(listOf(
            ListedFolder("INBOX", '.', emptySet()),
            ListedFolder("INBOX.Sent Messages", '.', emptySet()),
            ListedFolder("Deleted Messages", '.', emptySet()),
            ListedFolder("Junk", '.', emptySet()),
            ListedFolder("Drafts", '.', emptySet()),
            ListedFolder("Archive", '.', emptySet()),
            ListedFolder("Spam", '.', emptySet()),
        ))
        assertEquals(mapOf(FolderRole.INBOX to "INBOX", FolderRole.SENT to "INBOX.Sent Messages", FolderRole.DRAFTS to "Drafts", FolderRole.ARCHIVE to "Archive", FolderRole.TRASH to "Deleted Messages", FolderRole.JUNK to "Junk"), apple)
    }

    @Test
    fun `labels from the folder and flags, as Gmail's would be`() {
        assertEquals(listOf("INBOX", "UNREAD"), Folders.labels(FolderRole.INBOX, seen = false, flagged = false))
        assertEquals(listOf("INBOX", "STARRED"), Folders.labels(FolderRole.INBOX, seen = true, flagged = true))
        assertEquals(listOf("SENT"), Folders.labels(FolderRole.SENT, seen = false, flagged = false))
        assertEquals(listOf("DRAFT"), Folders.labels(FolderRole.DRAFTS, seen = false, flagged = false))
        assertEquals(emptyList(), Folders.labels(FolderRole.ARCHIVE, seen = true, flagged = false))
        assertEquals(listOf("TRASH"), Folders.labels(FolderRole.TRASH, seen = true, flagged = false))
        assertEquals(listOf("SPAM", "UNREAD"), Folders.labels(FolderRole.JUNK, seen = false, flagged = false))
        assertEquals(Triple(FolderRole.SENT, 7L, 42L), ImapFolders.parse(ImapFolders.providerId(FolderRole.SENT, 7, 42)))
        assertNull(ImapFolders.parse("18c2f0a9b1e"))
    }

    @Test
    fun `ids name their provider, and an IMAP account's ids are found by their account`() {
        assertEquals("gmail:ada@example.org", Ids.account("Ada@Example.org"))
        assertEquals("imap:ada@example.org", Ids.account("Ada@Example.org", "imap"))
        assertEquals("imap:ada@example.org", Ids.accountOf("imap:ada@example.org:m:inbox.7.42"))
        assertEquals("gmail:ada@example.org", Ids.accountOf("gmail:ada@example.org:t:abc"))
        assertNull(Ids.accountOf("pop:ada@example.org:m:1"))
        assertEquals("imap", Ids.providerOf("imap:ada@example.org"))
        assertFailsWith<IllegalArgumentException> { Ids.account("ada@example.org", "pop") }
    }

    @Test
    fun `an accounts list from before IMAP still reads, as Gmail's`() {
        val dir = Files.createTempDirectory("account-list-test")
        val file = dir.resolve("accounts.json")
        Files.writeString(file, """[{"email":"ada@example.org","name":"Ada"},{"email":"bob@example.org"}]""")
        val list = AccountList(file)
        val all = list.all()
        assertEquals(listOf("gmail", "gmail"), all.map { it.provider })
        assertEquals(listOf("gmail:ada@example.org", "gmail:bob@example.org"), all.map { it.id })
        assertEquals("ada@example.org", all.first().secretName)
        assertNull(all.first().imap)
        // An IMAP account written and read back keeps its servers.
        val imap = AccountEntry("cy@icloud.com", provider = "imap", imap = Presets.candidates(ImapRequest("cy@icloud.com", Presets.ICLOUD)).first())
        list.save(all + imap)
        assertEquals(imap, list.all().last())
        assertEquals("imap:cy@icloud.com", list.all().last().secretName)
        assertTrue("password" !in jacksonObjectMapper().writeValueAsString(list.all()).lowercase())
        Files.delete(file)
        Files.delete(dir)
    }
}
