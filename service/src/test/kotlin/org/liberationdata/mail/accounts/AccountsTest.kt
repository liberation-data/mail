package org.liberationdata.mail.accounts

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.github.javakeyring.PasswordAccessException
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.BodyNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.conversationOf
import org.liberationdata.mail.sync.SyncProblem
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Accounts signed in and out, with made-up sign-ins: nothing here reaches Google or the real keyring. */
class AccountsTest {
    private val dir = Files.createTempDirectory("accounts-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val secrets = MemorySecrets()
    private val json = jacksonObjectMapper()
    private val logged = mutableListOf<String>()
    /** The keyring of each Accounts made, as it would make one itself ([Keyring.of]): stopped looking after each test (#731). */
    private val keyrings = java.util.concurrent.CopyOnWriteArrayList<Keyring>()
    private fun keyringOf(secrets: Secrets) = Keyring.of(secrets).also { keyrings += it }

    private fun accounts() = Accounts(
        store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
    )

    private fun token(email: String) = json.createObjectNode().put("refresh_token", "rt-$email").put("token", "at").put("account", email)

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun close() {
        keyrings.forEach { it.close() }
        store.close()
        dir.deleteRecursively()
    }

    @Test
    fun `the list's known ids follow what was last read or saved, in order`() {
        val list = AccountList(dir.resolve("accounts.json"))
        assertEquals(emptyList(), list.known)
        list.expected = listOf(AccountEntry("old@example.org"))
        list.all()
        assertEquals(listOf("gmail:old@example.org"), list.known, "what is found before there is a list")
        list.save(listOf(AccountEntry("ada@example.org"), AccountEntry("bea@example.com", provider = "imap")))
        assertEquals(listOf("gmail:ada@example.org", "imap:bea@example.com"), list.known)
        val again = AccountList(dir.resolve("accounts.json"))
        again.all()
        assertEquals(listOf("gmail:ada@example.org", "imap:bea@example.com"), again.known, "read from the file")
        again.update { it.drop(1) }
        assertEquals(listOf("imap:bea@example.com"), again.known)
    }

    @Test
    fun `a source of pictures on the web is asked only once that is set, and turned off either way its pictures go`() {
        val asked = mutableListOf<String>()
        val source = object : org.liberationdata.mail.pictures.PictureSource {
            override val name = "test"
            override fun keyOf(sender: MailStore.Sender) = sender.email
            override fun fetch(key: String): org.liberationdata.mail.pictures.Fetched {
                asked += key
                val png = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it) }
                return org.liberationdata.mail.pictures.Fetched.Got(png.toByteArray())
            }
        }
        val files = ContentFiles(dir)
        val list = AccountList(dir.resolve("accounts.json"))
        val accounts = Accounts(
            store, keyringOf(secrets), list, files, null, gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:1/gmail") }, signIn = null, sync = false, log = {},
            pictureDns = { org.liberationdata.mail.pictures.TxtAnswer.None }, pictureMarks = { error("never fetched") }, pictureCrls = { error("never fetched") }, pictureSources = listOf(source),
        )
        accounts.migrate(dir.resolve("no-token.json"))
        accounts.add(SignedIn("ada@example.org", token("ada@example.org").put("token_uri", "http://127.0.0.1:1/none")))
        val ada = Ids.account("ada@example.org")
        store.saveFetched(ada, listOf(org.liberationdata.mail.gmail.Mapping.parse(ada, org.liberationdata.mail.gmail.GmailMessage("m1", "t1", listOf("INBOX"), "s", System.currentTimeMillis(), 1, "text/plain", mapOf("from" to "cy@example.net"), authResults = "mx.google.com; dmarc=pass header.from=example.net"))))
        fun round() = accounts.run(ada)!!.afterSync!!.invoke { false }
        fun kept() = store.webPictures(ada).mapNotNull { it.file }.filter { files.file(it) != null }

        // The person's other addresses read, so that nothing but the switch keeps it from being asked.
        accounts.preferences.update { it.copy(aliasesRead = setOf(ada)) }
        round()
        assertEquals(emptyList(), asked, "nobody has turned it on")
        accounts.setPictureLookups(true)
        round()
        assertEquals(emptyList(), asked, "nor does looking up logos")
        accounts.preferences.update { it.copy(aliasesRead = emptySet()) }
        accounts.setPictureServices(true)
        round()
        assertEquals(emptyList(), asked, "the person's other addresses couldn't be read yet, so one could be asked about")
        accounts.preferences.update { it.copy(aliasesRead = setOf(ada)) }
        accounts.add(SignedIn("bea@example.org", token("bea@example.org").put("token_uri", "http://127.0.0.1:1/none")))
        round()
        assertEquals(emptyList(), asked, "nor another account's")
        val bea = Ids.account("bea@example.org")
        list.update { now -> now.map { if (it.id == bea) it.copy(aliases = listOf("bea.b@example.net")) else it } }
        round()
        assertEquals(listOf("cy@example.net"), asked)
        val file = kept().single()

        accounts.setPictureServices(false)
        assertEquals(emptyList(), store.webPictures(ada))
        assertNull(files.file(file))
        round()
        assertEquals(1, asked.size)

        accounts.setPictureServices(true)
        round()
        assertEquals(2, asked.size)
        assertEquals(1, kept().size)
        accounts.setPictureLookups(false)
        assertEquals(emptyList(), store.webPictures(ada))
        assertNull(files.file(file))
        round()
        assertEquals(2, asked.size)

        // Mail stopped as it was being turned off: what was left goes, though the person's other addresses aren't known.
        accounts.setPictureLookups(true)
        round()
        assertEquals(1, kept().size)
        accounts.preferences.update { it.copy(pictureServices = false, aliasesRead = emptySet()) }
        round()
        assertEquals(emptyList(), store.webPictures(ada))

        // Signed in to again, its other addresses are to be read again first.
        accounts.preferences.update { it.copy(aliasesRead = setOf(ada)) }
        accounts.remove(ada)
        assertEquals(emptySet(), accounts.preferences.get().aliasesRead)
    }

    @Test
    fun `sender pictures turned off are off though those kept can't be removed`() {
        fun source(called: String) = object : org.liberationdata.mail.pictures.PictureSource {
            override val name = called
            override fun keyOf(sender: MailStore.Sender) = sender.email
            override fun fetch(key: String): org.liberationdata.mail.pictures.Fetched = error("never fetched")
        }
        val accounts = Accounts(
            store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
            pictureDns = { error("never asked") }, pictureMarks = { error("never fetched") }, pictureCrls = { error("never fetched") }, pictureSources = listOf(source("one"), source("two")),
        )
        accounts.setPictureServices(true)
        store.close()
        // Each is tried, whatever became of the one before.
        assertFalse(accounts.setPictureServices(false).asksPictureServices())
        assertEquals(2, logged.count { "couldn't be removed" in it })
        assertFalse(accounts.setPictureLookups(false).pictureLookups)
        assertEquals(5, logged.count { "couldn't be removed" in it })
    }

    @Test
    fun `a sender-picture lookup that throws, an Error included, is logged and never ends the sync round`() {
        val accounts = Accounts(
            store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
            pictureDns = { throw NoClassDefFoundError("made up") }, pictureMarks = { error("never fetched") }, pictureCrls = { error("never fetched") },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        // Its aliases are asked for after a round too: nowhere, never Google.
        accounts.add(SignedIn("ada@example.org", token("ada@example.org").put("token_uri", "http://127.0.0.1:1/none")))
        val ada = Ids.account("ada@example.org")
        val m = org.liberationdata.mail.gmail.GmailMessage("p1", "t1", listOf("INBOX"), "s", 5000, 1, "text/plain", mapOf("from" to "News <news@example.com>", "to" to "ada@example.org", "subject" to "Hi"), authResults = "mx.google.com; dmarc=pass header.from=example.com")
        store.saveFetched(ada, listOf(org.liberationdata.mail.gmail.Mapping.parse(ada, m)))
        accounts.run(ada)!!.afterSync!!.invoke { false }
        assertTrue(logged.any { it.startsWith("Sender pictures failed for $ada") }, logged.toString())
    }

    @Test
    fun `an address two accounts have goes out under the name of the one it is sent from (#275)`() {
        val names = mutableListOf<(String) -> String?>()
        val list = AccountList(dir.resolve("accounts.json"))
        val accounts = Accounts(
            store, keyringOf(secrets), list, ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:1") }, signIn = null, sync = false, log = { logged += it },
            outboxFor = { _, _, nameFor -> names += nameFor; org.liberationdata.mail.gmail.Outbox { _, _ -> "sent" } },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        for ((email, name) in listOf("ada@example.org" to "Ada at work", "ada@example.net" to "Ada")) {
            val id = accounts.add(SignedIn(email, token(email).put("expiry", "2999-01-01T00:00:00Z").put("token_uri", "http://127.0.0.1:1/none"))).id
            accounts.rename(id, name)
        }
        list.update { all -> all.map { it.copy(aliases = listOf("shop@example.com") + if (it.email == "ada@example.net") listOf("ada@example.org") else emptyList()) } }
        val (work, home) = names
        assertEquals(listOf("Ada at work", "Ada"), listOf(work("shop@example.com"), home("shop@example.com")))
        assertEquals(listOf("Ada at work", "Ada"), listOf(work("ada@example.org"), home("ada@example.org")))
    }

    @Test
    fun `an account's aliases are learned after a sync round, kept, and asked for once an hour (#275)`() {
        var asked = 0
        var status = 200
        val sendAs = mutableListOf(
            mapOf("sendAsEmail" to "ada@example.org", "isPrimary" to true, "treatAsAlias" to false),
            mapOf("sendAsEmail" to "Ada.L@Example.net", "treatAsAlias" to true, "verificationStatus" to "accepted"),
            mapOf("sendAsEmail" to "unproven@example.net", "treatAsAlias" to true, "verificationStatus" to "pending"),
            mapOf("sendAsEmail" to "manager@example.org", "treatAsAlias" to false, "verificationStatus" to "accepted"),
            // Its false left out, as JSON from Google may have it.
            mapOf("sendAsEmail" to "team@example.org", "verificationStatus" to "accepted"),
        )
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            asked++
            val body = json.writeValueAsBytes(if (status == 200) mapOf("sendAs" to sendAs) else mapOf("error" to mapOf("code" to status)))
            ex.sendResponseHeaders(status, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            fun service() = Accounts(
                store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
                gmailFor = { GmailClient(OAuthToken(it), base = "http://127.0.0.1:${server.address.port}") }, signIn = null, sync = false, log = { logged += it },
            )
            val accounts = service()
            accounts.migrate(dir.resolve("no-token.json"))
            val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org").put("expiry", "2999-01-01T00:00:00Z").put("token_uri", "http://127.0.0.1:1/none"))).id
            val told = mutableListOf<Set<String>>()
            store.changes.listen { kind, ids -> if (kind == Changes.Kind.ACCOUNTS) told += ids }
            // Mail waiting to be fetched goes first.
            accounts.run(ada)!!.afterSync!!.invoke { true }
            assertEquals(0, asked)
            // Asked to look for more while they are read (#556): read again after the next round, then not for an hour.
            accounts.run(ada)!!.afterSync!!.invoke { asked > 0 }
            assertEquals(1, asked)
            assertEquals(emptySet(), accounts.preferences.get().aliasesRead)
            repeat(2) { accounts.run(ada)!!.afterSync!!.invoke { false } }
            assertEquals(setOf(ada), accounts.preferences.get().aliasesRead)
            // Neither one not verified, nor one Gmail is told is someone else's.
            assertEquals(listOf("ada.l@example.net"), accounts.all().single().aliases, logged.toString())
            // Those are someone else's that Ada may send as: offered in From, and not under Ada's name.
            assertEquals(listOf("manager@example.org", "team@example.org"), accounts.all().single().sendsAs)
            assertEquals(setOf("ada.l@example.net", "manager@example.org", "team@example.org"), accounts.sendsFrom(ada))
            accounts.setName("Ada Lovelace")
            assertEquals(listOf("Ada Lovelace", "Ada Lovelace", null), listOf("ada@example.org", "Ada.L@example.net", "team@example.org").map(accounts::nameOf))
            accounts.rename(ada, "Ada at work")
            assertEquals("Ada at work", accounts.nameOf("ada.l@example.net"))
            assertEquals(2, asked)
            assertEquals(listOf(setOf(ada)), told)
            // Known at the next start before any sync, and kept when they can't be read.
            status = 403
            val next = service()
            next.migrate(dir.resolve("no-token.json"))
            next.startAll()
            assertEquals(listOf("ada.l@example.net"), next.aliasesOf(ada))
            next.run(ada)!!.afterSync!!.invoke { false }
            assertEquals(3, asked)
            assertEquals(listOf("ada.l@example.net"), next.aliasesOf(ada))
            assertEquals(1, told.size)
            // Taken away at Gmail, it is no longer the person's own.
            status = 200
            sendAs.removeAt(1)
            val later = service()
            later.startAll()
            later.run(ada)!!.afterSync!!.invoke { false }
            assertEquals(emptyList(), later.aliasesOf(ada))
            assertEquals(2, told.size)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an alias, as the account's own address, makes no one the same people (#275)`() {
        AccountList(dir.resolve("accounts.json")).save(listOf(AccountEntry("ada@example.org", aliases = listOf("ada.l@example.net"))))
        val ada = Ids.account("ada@example.org")
        store.saveAccount(AccountNode(ada, "gmail", "ada@example.org"))
        accounts()
        fun save(id: String, subject: String, at: Long, from: String, to: String) = store.saveFetched(ada, listOf(org.liberationdata.mail.gmail.Mapping.parse(ada, org.liberationdata.mail.gmail.GmailMessage(
            id, "t-$id", listOf("INBOX"), "s", at, 1, "text/plain", mapOf("from" to from, "to" to to, "subject" to subject, "message-id" to "<$id@x>"),
        ))))
        fun conversation(id: String) = store.thread(Ids.thread(ada, "t-$id"))!!.conversationOf
        // One subject sent from the alias to two people apart: Tess's header-less reply answers hers, not Bo's, sent later.
        save("toTess", "Invoice December 2026", 1000, "ada.l@example.net", "tess@example.com")
        save("toBo", "Invoice December 2026", 2000, "ada.l@example.net", "bo@example.com")
        save("fromTess", "Re: Invoice December 2026", 3000, "tess@example.com", "ada.l@example.net")
        assertEquals(conversation("toTess"), conversation("fromTess"))
        assertNotEquals(conversation("toBo"), conversation("fromTess"))
    }

    @Test
    fun `a sign-in from before moves into the keyring once, the file left, and the list starts from the store`() {
        store.saveAccount(AccountNode(Ids.account("me@example.com"), "gmail", "me@example.com"))
        val file = dir.resolve("token.json")
        Files.writeString(file, json.writeValueAsString(token("Me@Example.com")))
        val accounts = accounts()
        accounts.migrate(file)
        assertEquals("rt-Me@Example.com", json.readTree(secrets.get("me@example.com")).path("refresh_token").asText())
        assertTrue(Files.exists(file))
        assertEquals(listOf(AccountView(Ids.account("me@example.com"), "me@example.com", null, "signed-in")), accounts.all().map { it.copy(signedInAt = null) })
        // Once: a later run with a different file changes nothing.
        Files.writeString(file, json.writeValueAsString(token("other@example.com")))
        accounts.migrate(file)
        assertEquals(1, accounts.all().size)
        assertNull(secrets.get("other@example.com"))
    }

    /** The list lost (#837): made again from the store, which says whose each account is, but not an IMAP account's servers. */
    @Test
    fun `a list made again from the store keeps each account's kind, and one whose servers were in the list is to be signed in to again`() {
        val gmail = Ids.account("ada@example.org")
        val imap = Ids.account("bo@example.net", "imap")
        val microsoft = Ids.account("cy@example.com", "microsoft")
        for (id in listOf(gmail, imap, microsoft)) store.saveAccount(AccountNode(id, Ids.providerOf(id), Ids.emailOf(id)))
        // The keyring still has each one's sign-in, under its kind.
        secrets.put("ada@example.org", json.writeValueAsString(token("ada@example.org")))
        secrets.put(imap, "a password")
        secrets.put(microsoft, json.writeValueAsString(token("cy@example.com")))
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        accounts.startAll()
        assertEquals(listOf(gmail to "signed-in", imap to "signed-out", microsoft to "signed-in"), accounts.all().map { it.id to it.state })
        assertEquals("the mail server", accounts.serviceOf(imap))
        assertNull(accounts.run(imap), "nothing to connect to")
        assertEquals(emptyList(), logged.filter { "bo@example.net" in it }, "nor tried")
        // Signing out reaches the account's own mail and sign-in.
        for (id in listOf(imap, microsoft)) {
            assertTrue(accounts.remove(id))
            assertNull(store.account(id))
            assertNull(secrets.get(id))
        }
        assertEquals(listOf(gmail), accounts.ids())
    }

    @Test
    fun `a list an older Mail made again as Gmail's is put right, its names kept, and an account with mail of its own as listed is left alone`() {
        val node = { id: String -> store.saveAccount(AccountNode(id, Ids.providerOf(id), Ids.emailOf(id))) }
        listOf("imap:bo@example.net", "microsoft:cy@example.com", "gmail:ada@example.org").forEach(node)
        val file = AccountList(dir.resolve("accounts.json"))
        // Di's is in the store as nothing: signed in to, its account not yet written there.
        file.save(listOf(AccountEntry("di@example.org"), AccountEntry("bo@example.net", name = "Bo"), AccountEntry("ada@example.org"), AccountEntry("cy@example.com")))
        accounts().migrate(dir.resolve("no-token.json"))
        assertEquals(
            listOf(AccountEntry("di@example.org"), AccountEntry("bo@example.net", name = "Bo", provider = "imap"), AccountEntry("ada@example.org"), AccountEntry("cy@example.com", provider = "microsoft")),
            file.all(),
        )
    }

    @Test
    fun `with a Gmail and an IMAP account at one address in the store, both are listed, the Gmail one by the address (#840)`() {
        for (id in listOf("imap:bo@example.net", "gmail:bo@example.net")) store.saveAccount(AccountNode(id, Ids.providerOf(id), Ids.emailOf(id)))
        val file = AccountList(dir.resolve("accounts.json"))
        repeat(2) {
            // Made again first, then as it was listed.
            accounts().migrate(dir.resolve("no-token.json"))
            assertEquals(listOf(AccountEntry("bo@example.net"), AccountEntry("bo@example.net", provider = "imap", handle = "bo@example.net/imap")), file.all())
        }
    }

    /** Signed out of while a list made wrongly had it as Gmail's: its mail and sign-in stayed, with nothing to reach them by (#839). */
    @Test
    fun `an account in the store and not on the list is listed again, signed out, and can be signed out of`() {
        val stray = listOf("imap:bo@example.net", "microsoft:cy@example.com")
        for (id in stray + "gmail:ada@example.org") store.saveAccount(AccountNode(id, Ids.providerOf(id), Ids.emailOf(id)))
        AccountList(dir.resolve("accounts.json")).save(listOf(AccountEntry("ada@example.org", name = "Ada")))
        secrets.put("ada@example.org", json.writeValueAsString(token("ada@example.org")))
        secrets.put(stray[0], "a password")
        secrets.put(stray[1], json.writeValueAsString(token("cy@example.com")))
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        accounts.startAll()
        assertEquals(mapOf("gmail:ada@example.org" to "signed-in", stray[0] to "signed-out", stray[1] to "signed-out"), accounts.all().associate { it.id to it.state })
        assertEquals("Ada", accounts.all().first().name)
        assertEquals(listOf("gmail:ada@example.org"), accounts.runs().map { it.id })
        for (id in stray) {
            assertNull(secrets.get(id), "it would be signed in to again by itself")
            assertNotNull(store.account(id), "never erased")
            assertTrue(accounts.remove(id))
            assertNull(store.account(id))
        }
        assertEquals(listOf("gmail:ada@example.org"), accounts.ids())
    }

    /** #840's own words: each opens, is named, and is signed out of as itself. */
    @Test
    fun `one not on the list whose address is there as another kind is listed again too, and signing out of either leaves the other whole`() {
        val gmail = "gmail:bo@example.net"
        val imap = "imap:bo@example.net"
        for (first in listOf(gmail, imap)) {
            for (id in listOf(imap, gmail)) store.saveAccount(AccountNode(id, Ids.providerOf(id), Ids.emailOf(id)))
            val file = AccountList(dir.resolve("accounts.json"))
            file.save(listOf(AccountEntry("bo@example.net", name = "Bo")))
            secrets.put("bo@example.net", json.writeValueAsString(token("bo@example.net")))
            val accounts = accounts()
            accounts.migrate(dir.resolve("no-token.json"))
            accounts.startAll()
            assertEquals(listOf(AccountEntry("bo@example.net", name = "Bo"), AccountEntry("bo@example.net", provider = "imap", handle = "bo@example.net/imap")), file.all())
            assertEquals(mapOf(gmail to "signed-in", imap to "signed-out"), accounts.all().associate { it.id to it.state })
            assertEquals(mapOf(gmail to "bo@example.net", imap to "bo@example.net/imap"), accounts.all().associate { it.id to it.handle })
            // By what each is called, by its id, and any case.
            assertEquals(listOf(gmail, imap, gmail, imap), listOf("Bo@example.net", "bo@example.net/IMAP", gmail, imap).map(accounts::idOf))
            val other = if (first == gmail) imap else gmail
            assertTrue(accounts.remove(first))
            assertNull(store.account(first))
            assertNotNull(store.account(other))
            assertEquals(listOf(other), accounts.ids())
            // Its name stays, whoever has gone: a draft that names it still does. What names the other finds none, never the one left.
            assertEquals(if (other == imap) "bo@example.net/imap" else "bo@example.net", accounts.handles()[other])
            assertEquals(listOf(other, other, null), listOf(accounts.handleOf(other), other, if (first == imap) "bo@example.net/imap" else "bo@example.net").map(accounts::idOf))
            // Something of the one gone still on its way to the app is never said to be the other's.
            assertEquals(if (first == imap) "bo@example.net/imap" else "bo@example.net", accounts.handleOf(first))
            if (other == gmail) assertNotNull(secrets.get("bo@example.net"))
            assertTrue(accounts.remove(other))
            assertEquals(emptyList(), accounts.ids())
        }
    }

    @Test
    fun `one listed wrongly as Gmail's is put right with its name, so none added since is called the same (#840)`() {
        store.saveAccount(AccountNode("microsoft:bo@example.net", "microsoft", "bo@example.net"))
        val file = AccountList(dir.resolve("accounts.json"))
        file.save(listOf(AccountEntry("bo@example.net", provider = "imap"), AccountEntry("bo@example.net", handle = "bo@example.net/gmail")))
        accounts().migrate(dir.resolve("no-token.json"))
        assertEquals(listOf("bo@example.net", "bo@example.net/microsoft"), file.all().map { it.named })
        assertEquals(3, file.all().with(AccountEntry("bo@example.net")).map { it.named }.toSet().size)
    }

    @Test
    fun `three at one address, of which the list has one, wrongly or not, are all listed under names of their own, the same at each start (#840)`() {
        val file = AccountList(dir.resolve("accounts.json"))
        for (id in listOf("microsoft:bo@example.net", "imap:bo@example.net")) store.saveAccount(AccountNode(id, Ids.providerOf(id), Ids.emailOf(id)))
        for (first in listOf("gmail", "microsoft", "imap")) {
            // The first is the one put right: the store has no Gmail account then.
            if (first == "microsoft") store.saveAccount(AccountNode("gmail:bo@example.net", "gmail", "bo@example.net"))
            file.save(listOf(AccountEntry("bo@example.net", name = "Bo", provider = first)))
            val seen = (1..2).map { _ ->
                accounts().run { migrate(dir.resolve("no-token.json")); startAll() }
                file.all()
            }
            assertEquals(seen[0], seen[1])
            val its = seen[0]
            assertEquals(store.accounts().map { it.id }.toSet(), its.map { it.id }.toSet())
            assertEquals("bo@example.net" to "Bo", its[0].let { it.named to it.name })
            assertEquals(its.drop(1).map { "bo@example.net/${it.provider}" }, its.drop(1).map { it.named })
        }
    }

    @Test
    fun `an account's name is its address but where another has it, stays as others come and go, and is never given twice (#840)`() {
        val a = emptyList<AccountEntry>().with(AccountEntry("bo@example.net", provider = "imap"))
        assertEquals(listOf("bo@example.net"), a.map { it.named })
        val b = a.with(AccountEntry("bo@example.net", provider = "microsoft")).with(AccountEntry("bo@example.net", provider = "microsoft"))
        assertEquals(listOf("bo@example.net", "bo@example.net/microsoft"), b.map { it.named })
        // The first signs out, and a third comes: the address is free again, and the one left keeps its name.
        val c = b.drop(1).with(AccountEntry("bo@example.net"))
        assertEquals(listOf("bo@example.net/microsoft", "bo@example.net"), c.map { it.named })
        assertEquals(listOf("microsoft:bo@example.net", "gmail:bo@example.net"), c.map { it.id })
        // Written only where it is set, as an older Mail can't read a field it doesn't know.
        val file = AccountList(dir.resolve("accounts.json"))
        file.save(listOf(AccountEntry("bo@example.net")))
        assertFalse("handle" in Files.readString(dir.resolve("accounts.json")))
        file.save(c)
        assertEquals(c, AccountList(dir.resolve("accounts.json")).all())
    }

    /** A Mac's Keychain asks the person before it lets a newer Mail read or delete an entry; their no looks like no entry (#839). */
    @Test
    fun `one whose sign-in the keyring still gives after its delete said nothing isn't listed, nor asked about at each start, and is once the person has it removed (#843)`() {
        val cy = "microsoft:cy@example.com"
        store.saveAccount(AccountNode(cy, Ids.providerOf(cy), Ids.emailOf(cy)))
        AccountList(dir.resolve("accounts.json")).save(emptyList())
        val kept = HashMap(mapOf(cy to json.writeValueAsString(token("cy@example.com"))))
        var refuses = true
        var asked = 0
        val entries = object : Entries {
            override fun get(name: String) = kept[name].also { asked++ }
            override fun set(name: String, value: String) { kept[name] = value }
            override fun delete(name: String): Boolean { asked++; return !refuses && kept.remove(name) != null }
        }
        fun start() = Accounts(
            store, keyringOf(KeyringSecrets("Mail (test)", null, other = { entries }) { null }), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        ).also {
            asked = 0
            it.migrate(dir.resolve("no-token.json"))
            assertEquals(0, asked, "the service doesn't answer yet, and the app waits a minute for it")
            it.startAll()
        }
        start().let { assertEquals(emptyList(), it.runs().map { r -> r.id }, "started by itself"); assertEquals(emptyList(), it.ids()) }
        val next = start()
        assertEquals(0, asked, "the keyring may ask the person: once was enough")
        assertEquals(listOf("Liberation Data Mail|$cy"), next.leftSignIns())
        assertEquals(listOf("Liberation Data Mail|$cy"), next.removeLeftNow())
        assertEquals(emptyList(), next.ids())
        refuses = false
        assertEquals(emptyList(), next.removeLeftNow())
        assertEquals(listOf("signed-out"), next.all().map { it.state })
        assertEquals(emptyList(), next.runs().map { it.id })
        assertTrue(kept.isEmpty())
    }

    /** Nothing tells of the keyring opening off Linux, where it is open from the start: what was left was never tried again (#843). */
    @Test
    fun `a sign-in signing out left is removed at the next start where that asks nobody, and only as the person asks where it may`() {
        for (windows in listOf(true, false)) {
            val kept = HashMap<String, String>()
            var refuses = false
            var deletes = 0
            val entries = object : Entries {
                override fun get(name: String) = kept[name]
                override fun set(name: String, value: String) { kept[name] = value }
                override fun delete(name: String): Boolean {
                    deletes++
                    if (refuses) throw com.github.javakeyring.PasswordAccessException("refused")
                    return kept.remove(name) != null
                }
            }
            fun start() = Accounts(
                store, keyringOf(KeyringSecrets("Mail (test)", if (windows) KeyringSecrets.WINDOWS_MAX_BYTES else null, other = { entries }) { null }), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
                gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
            ).also { it.migrate(dir.resolve("no-token.json")); it.startAll() }
            val first = start()
            first.add(SignedIn("ada@example.org", token("ada@example.org")))
            assertEquals(emptyList(), first.leftSignIns())
            refuses = true
            val left = "Liberation Data Mail|ada@example.org"
            assertEquals(left, first.signOut(Ids.account("ada@example.org"))?.left)
            assertEquals(listOf(left), first.leftSignIns())
            refuses = false
            deletes = 0
            val next = start()
            if (windows) assertTrue(kept.isEmpty(), "$kept") else {
                assertEquals(0, deletes, "the Keychain may ask at every start")
                assertEquals(listOf(left), next.leftSignIns())
                // Signed in to again, it isn't an old one, and isn't removed.
                next.add(SignedIn("ada@example.org", token("ada@example.org")))
                assertEquals(emptyList(), next.leftSignIns())
                assertEquals(emptyList(), next.removeLeftNow())
                assertTrue("ada@example.org" in kept)
                refuses = true
                assertEquals(left, next.signOut(Ids.account("ada@example.org"))?.left)
                refuses = false
                assertEquals(emptyList(), next.removeLeftNow())
                // Signed in to again and out of, its sign-in gone this time: none is left from the time before.
                next.add(SignedIn("ada@example.org", token("ada@example.org")))
                refuses = true
                assertEquals(left, next.signOut(Ids.account("ada@example.org"))?.left)
                refuses = false
                next.add(SignedIn("ada@example.org", token("ada@example.org")))
                assertNull(next.signOut(Ids.account("ada@example.org"))?.left)
            }
            assertTrue(kept.isEmpty(), "$kept")
            assertEquals(emptyList(), next.leftSignIns())
            assertFalse(Files.exists(dir.resolve(Accounts.LEFT_IN_KEYRING)))
        }
    }

    @Test
    fun `of several sign-ins left, those the keyring lets go of are removed, and the others stay left (#843)`() {
        val (ada, cy) = listOf("ada@example.org", "cy@example.com")
        val kept = HashMap<String, String>()
        var refused = setOf(ada, cy)
        val entries = object : Entries {
            override fun get(name: String) = kept[name]
            override fun set(name: String, value: String) { kept[name] = value }
            override fun delete(name: String): Boolean = if (name in refused) throw com.github.javakeyring.PasswordAccessException("refused") else kept.remove(name) != null
        }
        val accounts = Accounts(
            store, keyringOf(KeyringSecrets("Mail (test)", null, other = { entries }) { null }), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        for (email in listOf(ada, cy)) {
            accounts.add(SignedIn(email, token(email)))
            accounts.signOut(Ids.account(email))
        }
        assertEquals(listOf("Liberation Data Mail|$ada", "Liberation Data Mail|$cy"), accounts.leftSignIns())
        refused = setOf(cy)
        assertEquals(listOf("Liberation Data Mail|$cy"), accounts.removeLeftNow())
        assertEquals(setOf(cy), kept.keys.toSet())
        assertEquals(listOf("Liberation Data Mail|$cy"), accounts.leftSignIns())
    }

    @Test
    fun `a list that can't be written keeps Mail from starting no more than one that can't be read, and it is listed at the next start`() {
        store.saveAccount(AccountNode("imap:bo@example.net", "imap", "bo@example.net"))
        val file = dir.resolve("accounts.json")
        AccountList(file).save(emptyList())
        // As it is to be listed, a folder is in the list's way.
        val full = object : Secrets by secrets {
            override fun delete(name: String, ask: Boolean) {
                Files.delete(file)
                Files.createFile(Files.createDirectory(file).resolve("full"))
            }
        }
        Accounts(
            store, keyringOf(full), AccountList(file), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        ).also { it.migrate(dir.resolve("no-token.json")) }.startAll()
        assertEquals(1, logged.size, "$logged")
        file.toFile().deleteRecursively()
        AccountList(file).save(emptyList())
        accounts().also { it.migrate(dir.resolve("no-token.json")); it.startAll() }.let { assertEquals(listOf("imap:bo@example.net"), it.ids()) }
    }

    @Test
    fun `a list that can't be read is left as it is`() {
        store.saveAccount(AccountNode("imap:bo@example.net", "imap", "bo@example.net"))
        Files.writeString(dir.resolve("accounts.json"), "[{")
        accounts().migrate(dir.resolve("no-token.json"))
        assertEquals("[{", Files.readString(dir.resolve("accounts.json")))
    }

    @Test
    fun `a token from before is a Gmail account's, never another kind's in the store`() {
        val imap = Ids.account("bo@example.net", "imap")
        store.saveAccount(AccountNode(imap, "imap", "bo@example.net"))
        val file = dir.resolve("token.json")
        Files.writeString(file, json.writeValueAsString(token("bo@example.net").apply { remove("account") }))
        val accounts = accounts()
        accounts.migrate(file)
        assertEquals(listOf(imap), accounts.ids())
        assertNull(secrets.get("bo@example.net"))
        // Nor when it names that address itself.
        Files.delete(dir.resolve("accounts.json"))
        Files.writeString(file, json.writeValueAsString(token("bo@example.net")))
        accounts.migrate(file)
        assertEquals(listOf(imap), accounts.ids())
        assertNull(secrets.get("bo@example.net"))
    }

    @Test
    fun `with no sign-in kept, an account from the store shows as signed out`() {
        store.saveAccount(AccountNode(Ids.account("me@example.com"), "gmail", "me@example.com"))
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        assertEquals("signed-out", accounts.all().single().state)
    }

    @Test
    fun `signing in keeps the sign-in, lists the account, makes it in the store, and gives it an outbox`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val view = accounts.add(SignedIn("Ada@Example.org", token("ada@example.org")))
        assertEquals(AccountView(Ids.account("ada@example.org"), "ada@example.org", null, "signed-in"), view.copy(signedInAt = null))
        assertNotNull(secrets.get("ada@example.org"))
        assertNotNull(store.account(Ids.account("ada@example.org")))
        assertNotNull(accounts.run(Ids.account("ada@example.org"))?.outbox)
        // Signing in again as the same account doesn't list it twice.
        accounts.add(SignedIn("ada@example.org", token("ada@example.org")))
        assertEquals(1, accounts.all().size)
    }

    @Test
    fun `a name is kept on one line, and blank clears it`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val id = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        assertEquals("Ada Lovelace Bcc: x", accounts.rename(id, "  Ada Lovelace\r\nBcc: x ")?.name)
        assertEquals("Ada Lovelace Bcc: x", accounts.nameOf("ADA@example.org"))
        assertNull(accounts.rename(id, "   ")?.name)
        assertNull(accounts.rename("gmail:nobody@example.org", "X"))
    }

    @Test
    fun `an account sends as its own name, else the one name, else none`() {
        val prefs = Preferences(null)
        val accounts = Accounts(
            store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, preferences = prefs,
        )
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        accounts.add(SignedIn("bob@example.org", token("bob@example.org")))
        assertNull(accounts.nameOf("ada@example.org"))
        assertEquals("Robin Example", accounts.setName("  Robin\n Example ").name)
        assertEquals("Robin Example", accounts.nameOf("ada@example.org"))
        assertEquals("Robin Example", accounts.nameOf("bob@example.org"))
        accounts.rename(ada, "Robin at work")
        assertEquals("Robin at work", accounts.nameOf("Ada@example.org"))
        assertEquals("Robin Example", accounts.nameOf("bob@example.org"))
        // The account's own name stays when the one name goes.
        assertNull(accounts.setName("   ").name)
        assertEquals("Robin at work", accounts.nameOf("ada@example.org"))
        assertNull(accounts.nameOf("bob@example.org"))
    }

    private fun named(vararg names: String?): Pair<Accounts, Preferences> {
        AccountList(dir.resolve("accounts.json")).save(names.mapIndexed { i, n -> AccountEntry("a$i@example.org", n) })
        val prefs = Preferences(dir.resolve("preferences.json"))
        return Accounts(
            store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, preferences = prefs,
        ) to prefs
    }

    @Test
    fun `the same name on every named account becomes the one name, which accounts without a name now send as too`() {
        val (accounts, prefs) = named("Robin Example", null, "Robin Example")
        accounts.adoptOneName()
        assertEquals("Robin Example", prefs.get().name)
        assertEquals(listOf(null, null, null), accounts.all().map { it.name })
        assertEquals(listOf("Robin Example", "Robin Example", "Robin Example"), (0..2).map { accounts.nameOf("a$it@example.org") })
        // Kept for the next start, which looks no more: an override set since stays one.
        assertEquals("Robin Example", Preferences(dir.resolve("preferences.json")).get().name)
        accounts.setName(null)
        accounts.rename(Ids.account("a1@example.org"), "Robin at work")
        accounts.adoptOneName()
        assertNull(prefs.get().name)
        assertEquals("Robin at work", accounts.all()[1].name)
    }

    @Test
    fun `names that differ stay each account's own`() {
        val (accounts, prefs) = named("Robin Example", "Robin at work", null)
        accounts.adoptOneName()
        assertNull(prefs.get().name)
        assertEquals(listOf("Robin Example", "Robin at work", null), accounts.all().map { it.name })
    }

    @Test
    fun `with no names, nothing moves`() {
        val (accounts, prefs) = named(null, null)
        accounts.adoptOneName()
        assertNull(prefs.get().name)
        assertEquals(listOf(null, null), accounts.all().map { it.name })
        assertTrue(prefs.get().oneNameAdopted)
    }

    /** What the app tells a sign-in after a sign-out from one before it by, however late it hears of either (#844). */
    @Test
    fun `a sign-out is later than every list with the account before it, and a sign-in to it after is later again`() {
        fun later(a: RunTime?, b: RunTime?) = a!!.run == b!!.run && a.n > b.n
        fun at(a: Accounts) = a.all().single().signedInAt
        val ada = Ids.account("ada@example.org")
        val accounts = accounts()
        val told = mutableListOf<Pair<Set<String>, Boolean>>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.ACCOUNTS) told += ids to (accounts.run(ada) != null) }
        accounts.add(SignedIn("ada@example.org", token("ada@example.org")))
        val first = at(accounts)
        assertEquals(listOf(setOf(ada) to true), told, "a window that gave up waiting for it asks again, and is told how its new work is")
        told.clear()
        val out = accounts.signOut(ada)!!.at
        assertEquals(listOf(setOf(ada) to false), told, "a window that had no answer, or is a new one, asks who is listed once it is done")
        assertTrue(later(out, first))
        assertEquals(out, accounts.now(), "a list without it is no earlier than its sign-out")
        accounts.add(SignedIn("ada@example.org", token("ada@example.org")))
        assertTrue(later(at(accounts), out))
        // Mail started again: signed in to since that run's start, which is another.
        val next = accounts().also { it.startAll() }
        assertEquals(0, at(next)!!.n)
        assertTrue(at(next)!!.run != out!!.run && at(next)!!.started >= out.started)
        // Signed out, as its sign-in is gone: none.
        secrets.delete("ada@example.org")
        assertEquals(null, at(next))
    }

    /** Listed again signed out (#839), say, in a run after its sign-out: a locked keyring is no word of a sign-in since. */
    @Test
    fun `an account whose sign-in can't be read says no time it was signed in to, but that of a sign-in in this run (#844)`() {
        val locked = object : Secrets by secrets {
            @Volatile var on = true
            override fun get(name: String) = if (on) throw KeyringNotOpenException(KeyringState.LOCKED) else secrets.get(name)
            override fun peek(name: String) = get(name)
        }
        AccountList(dir.resolve("accounts.json")).save(listOf(AccountEntry("ada@example.org")))
        val accounts = Accounts(
            store, keyringOf(locked), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        fun ada() = accounts.all().single().let { it.state to it.signedInAt?.n }
        assertEquals("signed-in" to null, ada())
        locked.on = false
        assertEquals("signed-out" to null, ada())
        accounts.add(SignedIn("ada@example.org", token("ada@example.org")))
        assertEquals("signed-in" to 1L, ada())
        locked.on = true
        assertEquals("signed-in" to 1L, ada())
    }

    @Test
    fun `signing out stops its work, and its sign-in and mail go, while another account stays`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = accounts.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        assertTrue(accounts.remove(ada))
        assertNull(secrets.get("ada@example.org"))
        assertNull(store.account(ada))
        assertNull(accounts.run(ada))
        assertEquals(listOf(bob), accounts.ids())
        assertFalse(accounts.remove(ada))
    }

    /** What isn't in the store (the AI's passages) is told to go, once the account is off the list; one that fails is logged, and the sign-out stands. */
    @Test
    fun `signing out tells what else keeps an account's mail, once it is off the list`() {
        val told = mutableListOf<Pair<String, List<String>>>()
        lateinit var accounts: Accounts
        accounts = Accounts(
            store, secrets, AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
            signedOut = { told += it to accounts.ids(); if (it.startsWith("gmail:bob")) error("a damaged file") },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = accounts.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        assertTrue(accounts.remove(ada))
        assertEquals(listOf(ada to listOf(bob)), told)
        assertTrue(accounts.remove(bob))
        assertEquals(bob to emptyList<String>(), told.last())
        assertTrue(accounts.ids().isEmpty())
        assertTrue(logged.any { "What Mail's AI kept of an account couldn't be removed (IllegalStateException)" in it }, "$logged")
    }

    @Test
    fun `a file that can't be deleted doesn't stop signing out, nor keep the others`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val files = ContentFiles(dir)
        val paths = List(150) { files.saveHtml("$ada:m$it", "<p>$it</p>") }
        store.saveContent(paths.mapIndexed { i, p -> MailStore.Content("$ada:m$i", "t", BodyNode(id = "$ada:m$i", threadId = "t", account = ada, htmlFile = p), emptyList()) })
        // A folder that isn't empty, in the first one's place.
        val stuck = dir.resolve(paths.first()).also { Files.delete(it) }
        Files.createFile(Files.createDirectory(stuck).resolve("x"))
        assertTrue(accounts.remove(ada))
        assertTrue(accounts.ids().isEmpty())
        assertTrue(paths.drop(1).none { Files.exists(dir.resolve(it)) })
        // For the next start to look again.
        assertTrue(Files.exists(dir.resolve(Accounts.SIGNING_OUT)))
    }

    @Test
    fun `signing out that stops partway leaves the account listed, its files gone or named, and what is left goes the next time (#678)`() {
        val index = org.liberationdata.mail.search.SearchIndex(dir.resolve("search.db"))
        val accounts = Accounts(store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), index, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {})
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val messages = (1..120).map { n -> Mapping.parse(ada, GmailMessage("m$n", "t$n", listOf("INBOX"), "", 1000L * n, 100, "text/plain", mapOf("from" to "Bo <bo@example.org>", "subject" to "Kiwi"))) }
        store.saveFetched(ada, messages)
        val bodies = messages.map { BodyNode(id = it.node.id, threadId = it.node.threadId, account = ada, subject = "Kiwi", text = "kiwi", htmlFile = ContentFiles(dir).saveHtml(it.node.id, "<p>kiwi</p>")) }
        store.saveContent(bodies.map { MailStore.Content(it.id, it.threadId, it, emptyList()) })
        index.index(bodies)
        val there = { bodies.count { Files.exists(dir.resolve(it.htmlFile!!)) } }
        // The second write of messages fails.
        var writes = 0
        store.arriving = { if (secrets.get("ada@example.org") == null && store.messages(bodies.map { it.id }).size < 120 && writes++ == 0) error("no room") }
        assertTrue(runCatching { accounts.remove(ada) }.isFailure)
        assertEquals(listOf(ada to "signed-out"), accounts.all().map { it.id to it.state })
        val left = store.messages(bodies.map { it.id }).size
        assertTrue(left in 1..119, "$left")
        assertEquals(left, there())
        assertEquals(left, index.search("kiwi", 200).size)
        store.arriving = null
        assertTrue(accounts.remove(ada))
        assertEquals(listOf(0, 0, 0), listOf(there(), index.search("kiwi", 200).size, store.messages(bodies.map { it.id }).size))
        assertTrue(accounts.ids().isEmpty())
        index.close()
    }

    @Test
    fun `while an account is signed out of, Get new mail neither waits for that nor says it needs signing in (#678)`() {
        val before = accounts()
        before.migrate(dir.resolve("no-token.json"))
        val ada = before.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        before.add(SignedIn("bob@example.org", token("bob@example.org")))
        // One with no work, as its sign-in has gone: what would start it isn't waited for either.
        before.add(SignedIn("cy@example.org", token("cy@example.org")))
        secrets.delete("cy@example.org")
        val accounts = accounts()
        accounts.startAll()
        store.saveFetched(ada, listOf(Mapping.parse(ada, GmailMessage("m1", "t1", listOf("INBOX"), "", 1000L, 100, "text/plain", mapOf("from" to "Bo <bo@example.org>")))))
        val asked = mutableListOf<Set<String>>()
        // Looked at as its work is stopped, and again as its messages go.
        val leaving = Thread.currentThread()
        store.arriving = {
            if (Thread.currentThread() === leaving) asked += java.util.concurrent.CompletableFuture.supplyAsync { accounts.checkNow(java.time.Duration.ofMillis(100)).keys }.get(20, java.util.concurrent.TimeUnit.SECONDS)
        }
        assertTrue(accounts.remove(ada))
        store.arriving = null
        assertTrue(asked.size >= 2 && asked.all { it == setOf("cy@example.org") }, "$asked")
    }

    @Test
    fun `files that couldn't be deleted are said so when signing out stops partway too (#678)`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val messages = (1..120).map { n -> Mapping.parse(ada, GmailMessage("m$n", "t$n", listOf("INBOX"), "", 1000L * n, 100, "text/plain", mapOf("from" to "Bo <bo@example.org>"))) }
        store.saveFetched(ada, messages)
        val bodies = messages.map { BodyNode(id = it.node.id, threadId = it.node.threadId, account = ada, htmlFile = ContentFiles(dir).saveHtml(it.node.id, "<p>kiwi</p>")) }
        store.saveContent(bodies.map { MailStore.Content(it.id, it.threadId, it, emptyList()) })
        // A folder that isn't empty, in each one's place.
        for (b in bodies) dir.resolve(b.htmlFile!!).let { Files.delete(it); Files.createFile(Files.createDirectory(it).resolve("x")) }
        store.arriving = { if (secrets.get("ada@example.org") == null && store.messages(bodies.map { it.id }).size < 120) error("no room") }
        assertTrue(runCatching { accounts.remove(ada) }.isFailure)
        store.arriving = null
        assertEquals(1, logged.count { "files of ada@example.org couldn't be deleted" in it }, "$logged")
    }

    @Test
    fun `a search index that can't be written keeps none of an account's files on the disk`() {
        val index = org.liberationdata.mail.search.SearchIndex(dir.resolve("search.db")).also { it.close() }
        val accounts = Accounts(store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), index, gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {})
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val adas = bodiesOf(ada, 3)
        val told = mutableListOf<Set<String>>()
        store.changes.listen { kind, ids -> if (kind == Changes.Kind.ACCOUNTS) told += ids }
        assertTrue(runCatching { accounts.remove(ada) }.isFailure)
        assertEquals(listOf(setOf(ada)), told, "a window told it was on its way out asks again (#844)")
        assertTrue(adas.none(Files::exists))
        // Its words may be in the index still: it stays in the list, to sign out of again.
        assertEquals(listOf(ada), accounts.ids())
        // Shown so too, as needing signing in again, its sign-in gone (#252): not hidden as though still on its way out.
        assertEquals(listOf(ada to "signed-out"), accounts.all().map { it.id to it.state })
    }

    @Test
    fun `an account being signed out of, its sign-in gone but not yet off the list, isn't listed as signed out`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = accounts.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        // Asked as its mail is about to be removed, its sign-in gone and the list still with it: what a window asking then is told (#252).
        var asked = false
        var listed: List<String>? = null
        var between: List<Pair<String, String>>? = null
        var leaving: Set<String>? = null
        store.arriving = {
            if (!asked && secrets.get("ada@example.org") == null) {
                asked = true
                listed = accounts.ids()
                between = accounts.all().map { it.id to it.state }
                leaving = accounts.listed().leaving
            }
        }
        assertTrue(accounts.remove(ada))
        assertEquals(listOf(ada, bob), listed)
        assertEquals(listOf(bob to "signed-in"), between)
        assertEquals(setOf(ada), leaving, "the app is told it may still be listed again (#844)")
        assertEquals(emptySet(), accounts.listed().leaving)
        assertEquals(listOf(bob to "signed-in"), accounts.all().map { it.id to it.state })
    }

    /** An account's bodies, each with its HTML on the disk, long ago: the files. */
    private fun bodiesOf(account: String, n: Int): List<java.nio.file.Path> {
        val files = ContentFiles(dir)
        val ids = List(n) { "$account:m$it" }
        val paths = ids.map { files.saveHtml(it, "") }
        store.saveContent(ids.zip(paths) { id, p -> MailStore.Content(id, "t", BodyNode(id = id, threadId = "t", account = account, htmlFile = p), emptyList()) })
        return paths.map(dir::resolve).onEach(::old)
    }

    private fun old(file: java.nio.file.Path) {
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(0))
    }

    /** As after Mail was killed while [account]'s files were going: it is signed out of, and every one is there still. */
    private fun killed(accounts: Accounts, account: String, paths: List<java.nio.file.Path>) {
        for (p in paths) {
            // A folder that isn't empty, in its place: not to be deleted.
            Files.delete(p)
            Files.createFile(Files.createDirectory(p).resolve("x"))
        }
        assertTrue(accounts.remove(account))
        for (p in paths) {
            p.toFile().deleteRecursively()
            Files.createFile(p).also(::old)
        }
    }

    @Test
    fun `files left as Mail stopped partway through signing out go after the next start, however many, and no other account's`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        accounts.add(SignedIn("bob@example.org", token("bob@example.org")))
        val adas = bodiesOf(ada, 150)
        killed(accounts, ada, adas)
        // Not the store's, and nothing says they were signed out of: a lost store's, put back later.
        val others = List(150) { dir.resolve(ContentFiles(dir).saveHtml("other$it", "")).also(::old) }
        accounts().sweepFiles(atStart = true)
        assertTrue(adas.none(Files::exists))
        assertTrue(others.all(Files::exists))
        assertFalse(Files.exists(dir.resolve(Accounts.SIGNING_OUT)))
    }

    @Test
    fun `a damaged list of what signing out left keeps nothing from going, then or later`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        accounts.add(SignedIn("bob@example.org", token("bob@example.org")))
        val mark = dir.resolve(Accounts.SIGNING_OUT)
        for (damaged in listOf(byteArrayOf(-1, -2, 10), ByteArray(8))) {
            Files.write(mark, damaged)
            val left = dir.resolve(ContentFiles(dir).saveHtml("left", "")).also(::old)
            accounts().sweepFiles(atStart = true)
            assertFalse(Files.exists(left))
            assertFalse(Files.exists(mark))
        }
        Files.write(mark, byteArrayOf(-1, -2, 10))
        val adas = bodiesOf(ada, 150)
        killed(accounts, ada, adas)
        accounts().sweepFiles(atStart = true)
        assertTrue(adas.none(Files::exists))
    }

    @Test
    fun `signed out of again, or of another account, before the next start has looked, the files the first left still go`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = accounts.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        accounts.add(SignedIn("cy@example.org", token("cy@example.org")))
        val adas = bodiesOf(ada, 150)
        killed(accounts, ada, adas)
        // Too new to be taken for left over as Bob is signed out of.
        val now = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis())
        adas.forEach { Files.setLastModifiedTime(it, now) }
        assertTrue(accounts.remove(bob))
        assertTrue(adas.all(Files::exists))
        adas.forEach(::old)
        accounts().sweepFiles(atStart = true)
        assertTrue(adas.none(Files::exists))
    }

    @Test
    fun `signing out of the only account leaves none of its files, however many the store didn't know`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val files = List(150) { i -> dir.resolve(ContentFiles(dir).saveHtml("left$i", "")).also { Files.setLastModifiedTime(it, java.nio.file.attribute.FileTime.fromMillis(0)) } }
        assertTrue(accounts.remove(ada))
        assertTrue(files.none(Files::exists))
        assertFalse(Files.exists(dir.resolve(Accounts.SIGNING_OUT)))
    }

    @Test
    fun `a token refreshed after signing out doesn't bring its sign-in back`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        // What a refresh still running in a stopped account's Gmail client writes.
        val running = accounts.signIns.holder("ada@example.org")
        assertTrue(accounts.remove(ada))
        running.write(token("ada@example.org"))
        assertNull(secrets.get("ada@example.org"))
    }

    /** [MemorySecrets] that holds up a chosen call: it says it has started, then waits for [go]. */
    private class HeldSecrets(private val hold: (call: String) -> Boolean) : Secrets {
        val inner = MemorySecrets()
        val entered = java.util.concurrent.CountDownLatch(1)
        val go = java.util.concurrent.CountDownLatch(1)
        private fun maybeHold(call: String) {
            if (hold(call)) {
                entered.countDown()
                go.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        override fun get(name: String): String? = inner.get(name).also { maybeHold("get") }
        override fun put(name: String, value: String) = inner.put(name, value)
        override fun delete(name: String, ask: Boolean) {
            maybeHold("delete")
            inner.delete(name)
        }
    }

    @Test
    fun `a refresh written as the account is signed out doesn't bring its sign-in back`() {
        val refresher = "refresh-test"
        val held = HeldSecrets { it == "get" && Thread.currentThread().name == refresher }
        val accounts = Accounts(
            store, keyringOf(held), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        // The refresh has seen the sign-in there and is about to put the new token when the sign-out comes.
        val holder = accounts.signIns.holder("ada@example.org")
        val refresh = Thread({ holder.write(token("ada@example.org")) }, refresher).apply { start() }
        assertTrue(held.entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val out = Thread { accounts.remove(ada) }.apply { start() }
        Thread.sleep(200)
        held.go.countDown()
        refresh.join(5000)
        out.join(5000)
        assertNull(held.inner.get("ada@example.org"))
    }

    /** A keyring that doesn't take a write while it is [locked], as [KeyringSecrets] says it. */
    private class LockedSecrets(val inner: MemorySecrets = MemorySecrets()) : Secrets by inner {
        @Volatile var locked = false
        override fun put(name: String, value: String) = if (locked) throw SecretNotKeptException(IllegalStateException()) else inner.put(name, value)
    }

    @Test
    fun `a sign-in the keyring doesn't keep fails with what to do, and the account's work goes on with the one before`() {
        val keyring = LockedSecrets()
        val accounts = Accounts(
            store, keyringOf(keyring), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val run = accounts.run(ada)!!
        val renewing = accounts.signIns.holder("ada@example.org")
        val before = keyring.get("ada@example.org")
        keyring.locked = true
        for (email in listOf("ada@example.org", "bo@example.org")) {
            val e = assertFailsWith<SignInFailed> { accounts.add(SignedIn(email, token(email).put("token", "fresh"))) }
            assertEquals("Mail couldn't keep this sign-in: the system keyring didn't take it. If it is locked, unlock it and try again.", e.message)
        }
        assertTrue(accounts.run(ada) === run && !run.stopped)
        assertEquals(before, keyring.get("ada@example.org"))
        assertEquals(listOf(ada), accounts.all().map { it.id })
        // Its own refresh may still be written: no other sign-in has come.
        keyring.locked = false
        renewing.write(token("ada@example.org").put("token", "renewed"))
        assertTrue("renewed" in keyring.get("ada@example.org")!!)
        // Unlocked, it goes through, and only then does the work before stop.
        accounts.add(SignedIn("ada@example.org", token("ada@example.org").put("token", "fresh")))
        assertTrue(run.stopped && accounts.run(ada)!!.let { it !== run && !it.stopped })
    }

    @Test
    fun `a sign-in kept, and the list that can't be written then, leaves the account's work going on`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val run = accounts.run(ada)!!
        // A folder with something in it where the list is: nothing can be moved over that.
        Files.delete(dir.resolve("accounts.json"))
        Files.createDirectories(dir.resolve("accounts.json/x"))
        assertTrue(runCatching { accounts.add(SignedIn("ada@example.org", token("ada@example.org").put("token", "fresh"))) }.isFailure)
        assertTrue(accounts.run(ada) === run && !run.stopped)
    }

    @Test
    fun `a sign-in from before that the keyring doesn't keep is said, and its account shows as signed out`() {
        val file = dir.resolve("token.json")
        Files.writeString(file, token("ada@example.org").toString())
        val accounts = Accounts(
            store, keyringOf(LockedSecrets().apply { locked = true }), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        accounts.migrate(file)
        assertEquals(listOf("ada@example.org" to "signed-out"), accounts.all().map { it.email to it.state })
        assertTrue(logged.any { "couldn't be moved into the keyring (SecretNotKeptException)" in it }, logged.toString())
        assertTrue(logged.none { "rt-" in it })
    }

    @Test
    fun `a sign-in the keyring doesn't give takes no other account with it, isn't signed out, and is back with Get new mail`() {
        var locked = emptySet<String>()
        val keyring = object : Secrets by secrets {
            override fun get(name: String) = if (name in locked) throw PasswordAccessException("The keyring didn't give the entry") else secrets.get(name)
        }
        val made = { Accounts(
            store, keyringOf(keyring), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        ) }
        made().apply { migrate(dir.resolve("no-token.json")) }.add(SignedIn("ada@example.org", token("ada@example.org")))
        // Started again, its keyring left locked.
        val accounts = made()
        locked = setOf("ada@example.org")
        accounts.startAll()
        val ada = Ids.account("ada@example.org")
        assertNull(accounts.run(ada))
        // Signing in to another is done, and says so.
        assertEquals("bo@example.org" to "signed-in", accounts.add(SignedIn("bo@example.org", token("bo@example.org"))).let { it.email to it.state })
        assertEquals(listOf("ada@example.org" to "signed-in", "bo@example.org" to "signed-in"), accounts.all().map { it.email to it.state })
        assertEquals("Ada", accounts.rename(ada, "Ada")?.name)
        assertEquals(SyncProblem.SIGN_IN, accounts.checkNow()["ada@example.org"])
        locked = emptySet()
        accounts.checkNow()
        assertNotNull(accounts.run(ada))
    }

    @Test
    fun `with the keyring locked, listing five accounts asks nobody, and says none is signed out`() {
        assumeTrue(FakeSecretService.canRun, "needs dbus-daemon")
        FakeSecretService(dir).use { fake ->
            val names = listOf("ada", "bo", "cy", "di", "ed").map { "$it@example.org" }
            val list = AccountList(dir.resolve("accounts.json")).apply { save((names + "gone@example.org").map { AccountEntry(it) }) }
            names.forEach { fake.add(mapOf("service" to "Mail (test)", "account" to it), token(it).toString()) }
            val accounts = Accounts(
                store, keyringOf(KeyringSecrets("Mail (test)", null) { SecretService(fake.connect(), Duration.ofSeconds(1)) }), list, ContentFiles(dir), null,
                gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
            )
            // Opened, and unlocked then.
            assertEquals("signed-out", accounts.all().last().state)
            fake.locked = true
            assertEquals((names + "gone@example.org").map { it to "signed-in" }, accounts.all().map { it.email to it.state })
            assertEquals(0, fake.asked.get())
            // Nobody waits for a sign-in yet: nothing to say.
            assertEquals(KeyringState.OPEN, accounts.keyringState)
        }
    }

    @Test
    fun `an old run's refresh doesn't overwrite a fresh sign-in to the same account`() {
        val signIns = SignIns(MemorySecrets())
        signIns.put("ada@example.org", """{"token":"old"}""")
        val oldRun = signIns.holder("ada@example.org")
        signIns.put("ada@example.org", """{"token":"fresh"}""") // signed in again meanwhile
        oldRun.write(token("ada@example.org"))
        assertEquals("""{"token":"fresh"}""", signIns.get("ada@example.org"))
        // The new run's holder refreshes it as usual, again and again.
        val newRun = signIns.holder("ada@example.org")
        newRun.write(token("ada@example.org").put("token", "r1"))
        newRun.write(token("ada@example.org").put("token", "r2"))
        assertEquals("r2", newRun.read()?.path("token")?.asText())
    }

    @Test
    fun `signing in again while an old run's refresh is being written leaves the fresh sign-in`() {
        val refresher = "refresh-test"
        val held = HeldSecrets { it == "get" && Thread.currentThread().name == refresher }
        val accounts = Accounts(
            store, keyringOf(held), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        accounts.add(SignedIn("ada@example.org", token("ada@example.org")))
        // An old run (its stop timed out) has checked the sign-in is the one it read, and is about to put its refresh.
        val oldRun = accounts.signIns.holder("ada@example.org")
        val refresh = Thread({ oldRun.write(token("ada@example.org").put("token", "refreshed")) }, refresher).apply { start() }
        assertTrue(held.entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val fresh = token("ada@example.org").put("token", "fresh")
        val signIn = Thread { accounts.add(SignedIn("ada@example.org", fresh)) }.apply { start() }
        Thread.sleep(200)
        held.go.countDown()
        refresh.join(5000)
        signIn.join(5000)
        assertEquals(fresh.toString(), held.inner.get("ada@example.org"))
    }

    @Test
    fun `signing in again while the account is being signed out leaves it signed in`() {
        val held = HeldSecrets { it == "delete" }
        val accounts = Accounts(
            store, keyringOf(held), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val out = Thread { accounts.remove(ada) }.apply { start() }
        assertTrue(held.entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val again = Thread { accounts.add(SignedIn("ada@example.org", token("ada@example.org"))) }.apply { start() }
        Thread.sleep(200)
        held.go.countDown()
        out.join(5000)
        again.join(5000)
        assertEquals(listOf(AccountView(ada, "ada@example.org", null, "signed-in")), accounts.all().map { it.copy(signedInAt = null) })
        assertNotNull(store.account(ada))
        assertNotNull(accounts.run(ada))
    }

    @Test
    fun `signing out while the accounts start leaves no run of it, and the others start`() {
        val starter = "start-all-test"
        val held = HeldSecrets { it == "get" && Thread.currentThread().name == starter }
        val accounts = Accounts(
            store, keyringOf(held), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = { logged += it },
        )
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = accounts.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        accounts.runs().toList().forEach { it.stop() }
        // startAll has seen Ada signed in, and is about to start her run, when she signs out.
        var failed: Throwable? = null
        val start = Thread({ runCatching { accounts.startAll() }.onFailure { failed = it } }, starter).apply { start() }
        assertTrue(held.entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val out = Thread { accounts.remove(ada) }.apply { start() }
        Thread.sleep(200)
        held.go.countDown()
        start.join(5000)
        out.join(5000)
        assertNull(failed)
        assertNull(accounts.run(ada))
        assertNull(held.inner.get("ada@example.org"))
        assertNotNull(accounts.run(bob))
    }

    @Test
    fun `an account whose sign-in couldn't be read at the start (a locked keyring) is started by Get new mail once it can be`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val kept = secrets.get("ada@example.org")!!
        secrets.delete("ada@example.org")
        // The next start, with the keyring locked.
        val next = accounts()
        next.startAll()
        assertNull(next.run(ada))
        assertEquals(mapOf("ada@example.org" to SyncProblem.SIGN_IN), next.checkNow())
        secrets.put("ada@example.org", kept)
        next.checkNow()
        val run = assertNotNull(next.run(ada))
        next.checkNow()
        assertTrue(run === next.run(ada))
    }

    @Test
    fun `one damaged sign-in doesn't stop the other accounts starting, and its contents aren't logged`() {
        val accounts = accounts()
        accounts.migrate(dir.resolve("no-token.json"))
        val ada = accounts.add(SignedIn("ada@example.org", token("ada@example.org"))).id
        val bob = accounts.add(SignedIn("bob@example.org", token("bob@example.org"))).id
        accounts.runs().toList().forEach { it.stop() }
        // Ada's keyring entry, edited by hand into something that isn't a sign-in.
        secrets.put("ada@example.org", "ya29-secret-fragment")
        accounts.startAll()
        assertNull(accounts.run(ada))
        assertNotNull(accounts.run(bob))
        assertTrue(logged.any { "ada@example.org" in it })
        assertTrue(logged.none { "ya29" in it })
    }

    @Test
    fun `a run's holder taken before a new sign-in doesn't read it`() {
        val signIns = SignIns(MemorySecrets())
        signIns.put("ada@example.org", """{"token":"old"}""")
        val oldRun = signIns.holder("ada@example.org")
        signIns.put("ada@example.org", """{"token":"fresh"}""")
        assertNull(oldRun.read())
        assertEquals("fresh", signIns.holder("ada@example.org").read()?.path("token")?.asText())
    }

    @Test
    fun `a sign-in that replaces an earlier one is waiting, not failed by the one it ended`() {
        val google = GoogleSignIn(OAuthClient("client-1", "secret-1", authUri = "http://127.0.0.1:1/auth", tokenUri = "http://127.0.0.1:1/token"))
        val accounts = Accounts(
            store, keyringOf(secrets), AccountList(dir.resolve("accounts.json")), ContentFiles(dir), null,
            gmailFor = { GmailClient(OAuthToken(it)) }, signIn = google, sync = false, log = { logged += it },
        )
        val ended = mutableListOf<Result<AccountView>>()
        accounts.signIn { ended += it }
        accounts.signIn()
        assertTrue(ended.single().isFailure)
        assertEquals(SignInState("waiting"), accounts.signInState)
    }

    @Test
    fun `can't start a sign-in without an OAuth client`() {
        val accounts = accounts()
        assertFalse(accounts.canSignIn)
        assertFailsWith<IllegalStateException> { accounts.signIn() }
    }

    @Test
    fun `secrets in a file are the owner's alone, and survive a new reader`() {
        val file = dir.resolve("sign-ins.json")
        FileSecrets(file).put("ada@example.org", "x")
        assertEquals("x", FileSecrets(file).get("ada@example.org"))
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        FileSecrets(file).delete("ada@example.org")
        assertNull(FileSecrets(file).get("ada@example.org"))
    }
}
