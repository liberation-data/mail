package org.liberationdata.mail.contacts

import com.fasterxml.jackson.databind.node.ObjectNode
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.TokenStore
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A Google account's contacts read from a made-up People API: pages, changes, and what it can say no with. */
class GoogleContactsTest {
    private val google = FakeGoogle()
    private val me = "ada@gmail.example"
    private var kept: ObjectNode = google.signIn(me, FakeGoogle.MAIL, GoogleContacts.SCOPE)
    private val store = object : TokenStore {
        override fun read() = kept
        override fun write(node: ObjectNode) { kept = node }
        override fun describe() = "a test's"
    }
    private val contacts = GoogleContacts(OAuthToken(store), google.http())

    @AfterTest
    fun stop() = google.close()

    private fun read(from: Map<String, KeptBook> = emptyMap(), save: (Map<String, KeptBook>) -> Unit = {}) = contacts.read(from, { false }, save)
    private fun cards(of: Map<String, KeptBook>) = of.values.single().cards
    private fun names(of: Map<String, KeptBook>) = cards(of).values.map { it.card!!.name }
    private fun fails(kind: ContactsException.Kind, from: Map<String, KeptBook> = emptyMap()) = assertFailsWith<ContactsException> { read(from) }.also { assertEquals(kind, it.kind, it.message) }
    private fun asked() = google.asked.map { a -> a.params.keys.filter { it.endsWith("Token") && it != "requestSyncToken" } }.also { google.asked.clear() }

    @Test
    fun `everyone with an address, over pages, and only names, addresses and organisations`() {
        google.put(me, "1", "Bo Tarn", "Bo@Home.Example", "bo@work.example", organization = "Harbour Bank")
        google.put(me, "2", null, "info@ferry.example", organization = "Ferries")
        google.put(me, "3", "No Address")
        google.put(me, "4", "Cy", "not an address", "cy@example.org")
        google.page = 2
        val book = read()
        assertEquals(
            mapOf(
                "people/1" to Card("Bo Tarn", listOf("Not Bo Tarn", "Harbour Bank"), listOf("bo@home.example", "bo@work.example")),
                "people/2" to Card("Ferries", emptyList(), listOf("info@ferry.example")),
                "people/4" to Card("Cy", listOf("Not Cy"), listOf("cy@example.org")),
            ),
            cards(book).mapValues { it.value.card },
        )
        for (a in google.asked) {
            assertEquals("metadata,names,emailAddresses,organizations", a.params["personFields"])
            assertEquals("READ_SOURCE_TYPE_CONTACT", a.params["sources"])
            assertEquals("1000", a.params["pageSize"])
        }
        assertEquals(setOf("https://people.googleapis.com:-1"), google.hosts.toSet())
        assertEquals(listOf(emptyList(), listOf("pageToken")), asked())
    }

    @Test
    fun `then only what changed, over pages too, someone deleted or renamed by Google gone`() {
        (1..5).forEach { google.put(me, "$it", "P$it", "p$it@example.org") }
        val first = read()
        asked()
        val same = read(first)
        assertEquals(first, same)
        assertEquals(listOf(listOf("syncToken")), asked())
        google.remove(me, "2")
        google.put(me, "3", "P3", "new3@example.org")
        google.put(me, "4", "P4")
        google.put(me, "55", "P5", "p5@example.org", before = "5")
        google.put(me, "6", "P6", "p6@example.org")
        google.page = 2
        val then = read(same)
        assertEquals(listOf(listOf("syncToken"), listOf("syncToken", "pageToken"), listOf("syncToken", "pageToken")), asked().map { it.sortedDescending() })
        assertEquals(mapOf("people/1" to "p1@example.org", "people/3" to "new3@example.org", "people/55" to "p5@example.org", "people/6" to "p6@example.org"), cards(then).mapValues { it.value.card!!.emails.single() })
        assertEquals(then, read(then))
    }

    @Test
    fun `an expired token, however it is said, reads everyone again`() {
        google.put(me, "1", "Bo", "bo@example.org")
        google.put(me, "2", "Cy", "cy@example.org")
        val first = read()
        google.remove(me, "2")
        google.put(me, "3", "Di", "di@example.org")
        google.expiredBefore = 100
        asked()
        val saved = ArrayList<Map<String, KeptBook>>()
        val again = read(first, saved::add)
        assertEquals(listOf("Bo", "Di"), names(again))
        assertEquals(listOf(listOf("syncToken"), emptyList()), asked())
        // Everyone stays meanwhile, and the old token isn't offered again.
        assertEquals(listOf("Bo", "Cy"), names(saved.single()))
        assertNull(saved.single().values.single().token)
        for (status in listOf(400, 410)) {
            google.answer = { a -> if ("syncToken" in a.params) FakeGoogle.Reply(status) else null }
            assertEquals(listOf("Bo", "Di"), names(read(first)))
        }
    }

    @Test
    fun `cut off between pages, nothing is taken, and nobody is forgotten`() {
        (1..3).forEach { google.put(me, "$it", "P$it", "p$it@example.org") }
        google.page = 1
        google.answer = { a -> if (a.params["pageToken"]?.endsWith(":2") == true) FakeGoogle.Reply(500) else null }
        fails(ContactsException.Kind.TROUBLE)
        google.answer = null
        val all = read()
        // An answer that says nothing at all, when everyone is asked for.
        google.answer = { a -> if ("syncToken" in a.params) FakeGoogle.Reply(410) else FakeGoogle.Reply(200) }
        fails(ContactsException.Kind.TROUBLE, all)
        // A changes' answer without a next token: the one before still holds.
        google.answer = { FakeGoogle.Reply(200) }
        assertEquals(all, read(all))
        // With the same page for ever, garbage, or a list that isn't one.
        for (body in listOf("""{"nextPageToken":"x"}""", "<html>", """{"connections":3}""", "[]", "")) {
            google.answer = { FakeGoogle.Reply(200, body) }
            fails(ContactsException.Kind.TROUBLE, all)
        }
        // Deleted all of them is not that: Google says so.
        google.answer = null
        (1..3).forEach { google.remove(me, "$it") }
        assertEquals(emptyMap(), cards(read(all)))
    }

    @Test
    fun `another question than the kept one's reads everyone again`() {
        google.put(me, "1", "Bo", "bo@example.org")
        val old = mapOf("personFields=names" to KeptBook(token = "sync:1:1", cards = mapOf("people/9" to KeptCard(card = Card("Old", emails = listOf("old@example.org"))))))
        assertEquals(listOf("Bo"), names(read(old)))
        assertEquals(listOf(emptyList()), asked())
    }

    @Test
    fun `permission refused, an API that isn't on, and a limit are told apart`() {
        google.answer = { FakeGoogle.error(403, "PERMISSION_DENIED", "ACCESS_TOKEN_SCOPE_INSUFFICIENT") }
        fails(ContactsException.Kind.REFUSED)
        google.answer = { FakeGoogle.error(403, "PERMISSION_DENIED", "SERVICE_DISABLED") }
        fails(ContactsException.Kind.UNAVAILABLE)
        google.answer = { FakeGoogle.Reply(429, headers = mapOf("Retry-After" to "120")) }
        assertEquals(120_000, fails(ContactsException.Kind.TROUBLE).retryAfterMillis)
        for (r in listOf(FakeGoogle.error(403, "PERMISSION_DENIED", "RATE_LIMIT_EXCEEDED"), FakeGoogle.error(403, "RESOURCE_EXHAUSTED", ""), FakeGoogle.Reply(403, "<html>a hotel's page</html>"), FakeGoogle.Reply(500), FakeGoogle.Reply(302, headers = mapOf("Location" to "https://evil.example/")))) {
            google.answer = { r }
            fails(ContactsException.Kind.TROUBLE)
        }
        assertEquals(1, google.hosts.toSet().size)
    }

    @Test
    fun `only a no to the permission itself is one, not an administrator's, a policy's or one with no reason`() {
        google.put(me, "1", "Bo", "bo@example.org")
        val all = read()
        for (reason in listOf("", "LOCATION_POLICY_VIOLATED", "ORG_RESTRICTION_VIOLATION", "BILLING_DISABLED", "dailyLimitExceeded")) {
            google.answer = { FakeGoogle.error(403, "PERMISSION_DENIED", reason) }
            fails(ContactsException.Kind.TROUBLE, all)
        }
        // Google's older way to say it.
        google.answer = { FakeGoogle.Reply(403, """{"error":{"code":403,"status":"PERMISSION_DENIED","errors":[{"reason":"insufficientPermissions"}]}}""") }
        fails(ContactsException.Kind.REFUSED, all)
    }

    @Test
    fun `a next page Mail can't ask for isn't the end of the list`() {
        google.put(me, "1", "Bo", "bo@example.org")
        for (next in listOf("\"${"x".repeat(9_000)}\"", "7")) {
            google.answer = { FakeGoogle.Reply(200, """{"connections":[],"nextPageToken":$next,"nextSyncToken":"s"}""") }
            fails(ContactsException.Kind.TROUBLE)
        }
        google.answer = { FakeGoogle.Reply(200, """{"nextPageToken":"","nextSyncToken":"s"}""") }
        assertEquals("s", read().values.single().token)
    }

    @Test
    fun `turned off as a new token is being kept, the keyring's write isn't cut off`() {
        val dir = Files.createTempDirectory("google-contacts-test")
        val writing = CountDownLatch(1)
        val written = CompletableFuture<Boolean>()
        val slow = object : TokenStore {
            override fun read() = kept
            // As java-keyring over D-Bus: several calls, each waited for; interrupted, it takes none for an answer and makes a second entry.
            override fun write(node: ObjectNode) {
                writing.countDown()
                written.complete(runCatching { Thread.sleep(300) }.isSuccess)
            }
            override fun describe() = "a test's"
        }
        google.end(kept["token"].asText())
        val books = AddressBooks(dir)
        try {
            books.start(me, GoogleContacts(OAuthToken(slow), google.http()))
            assertTrue(writing.await(10, TimeUnit.SECONDS))
            books.forget(me)
            assertTrue(written.get(10, TimeUnit.SECONDS), "the write was interrupted")
        } finally {
            books.stop(me)
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `without the permission nothing is asked`() {
        kept = google.signIn(me, FakeGoogle.MAIL)
        val mailOnly = GoogleContacts(OAuthToken(store), google.http())
        assertEquals(ContactsException.Kind.REFUSED, assertFailsWith<ContactsException> { mailOnly.read(emptyMap(), { false }) {} }.kind)
        assertEquals(0, google.asked.size)
    }

    @Test
    fun `an access token ended early is replaced once, and a sign-in that ended says so without Google's words`() {
        google.put(me, "1", "Bo", "bo@example.org")
        google.end(kept["token"].asText())
        assertEquals(listOf("Bo"), names(read()))
        assertEquals(2, google.asked.size)
        assertEquals(setOf(FakeGoogle.MAIL, GoogleContacts.SCOPE), kept["scopes"].map { it.asText() }.toSet())
        google.asked.clear()
        google.answer = { FakeGoogle.Reply(401) }
        fails(ContactsException.Kind.TROUBLE)
        assertEquals(2, google.asked.size)
        google.end(kept["refresh_token"].asText())
        assertFalse("invalid_grant" in fails(ContactsException.Kind.TROUBLE).message!!)
    }

    @Test
    fun `what went wrong says no name, address or token`() {
        val said = ArrayList<String>()
        for (r in listOf(FakeGoogle.error(403, "PERMISSION_DENIED", "X"), FakeGoogle.error(400, "X", "Ada"), FakeGoogle.Reply(200, "Ada ada@home.example"), FakeGoogle.error(403, "PERMISSION_DENIED", "SERVICE_DISABLED"))) {
            google.answer = { r }
            said += assertFailsWith<ContactsException> { read() }.toString()
        }
        for (secret in listOf("Ada", "ada", "at-", "rt-", "https")) assertTrue(said.none { secret in it }, "$secret in $said")
    }
}
