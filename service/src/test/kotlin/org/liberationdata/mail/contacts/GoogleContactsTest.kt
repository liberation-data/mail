package org.liberationdata.mail.contacts

import com.fasterxml.jackson.databind.node.ObjectNode
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.gmail.TokenStore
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
            assertEquals("metadata,names,emailAddresses,organizations,photos", a.params["personFields"])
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
    fun `without the permission nothing is asked`() {
        kept = google.signIn(me, FakeGoogle.MAIL)
        val mailOnly = GoogleContacts(OAuthToken(store), google.http())
        assertEquals(ContactsException.Kind.REFUSED, assertFailsWith<ContactsException> { mailOnly.read(emptyMap(), { false }, {}) }.kind)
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

    /** Photos kept as a reading keeps them, by the hash of what was given, as if made safe. */
    private class Keeper : PhotoKeeper {
        val kept = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun keep(bytes: ByteArray): PhotoKept = PhotoKept.As(photoHash(bytes)).also { kept += it.hash }
        override fun has(hash: String) = hash in kept
    }

    private fun readPhotos(keeper: PhotoKeeper, from: Map<String, KeptBook> = emptyMap()) = contacts.read(from, { false }, {}, keeper)
    private fun photos(of: Map<String, KeptBook>) = cards(of).values.associate { it.card!!.name to it.card!!.photo }

    @Test
    fun `the photo each saved, from Google's photo host alone, at the size drawn, with nothing of the account`() {
        val face = org.liberationdata.mail.store.Samples.picture(100, 100)
        google.photos["/contacts/ada"] = face
        google.photos["/contacts/initials"] = org.liberationdata.mail.store.Samples.picture(10, 10)
        google.put(me, "1", "Bo", "bo@example.org", photo = "https://lh3.googleusercontent.com/contacts/ada", initials = "https://lh3.googleusercontent.com/contacts/initials")
        google.put(me, "2", "Cy", "cy@example.org", initials = "https://lh3.googleusercontent.com/contacts/initials")
        google.put(me, "3", "Di", "di@example.org", photo = "https://evil.example/contacts/ada")
        google.put(me, "4", "Ed", "ed@example.org", photo = "http://lh3.googleusercontent.com/contacts/ada")
        val keeper = Keeper()
        val book = readPhotos(keeper)
        assertEquals(mapOf<String?, String?>("Bo" to photoHash(face), "Cy" to null, "Di" to null, "Ed" to null), photos(book))
        assertEquals(listOf("/contacts/ada?sz=128"), google.photosAsked)
        assertEquals(setOf("https://people.googleapis.com:-1", "https://lh3.googleusercontent.com:-1"), google.hosts.toSet())
        // Read again as nothing changed: none fetched again. Everyone read again (the token gone): the same photo isn't either.
        google.photosAsked.clear()
        assertEquals(photos(book), photos(readPhotos(keeper, book)))
        assertEquals(photos(book), photos(readPhotos(keeper, book.mapValues { it.value.copy(token = null) })))
        assertEquals(emptyList(), google.photosAsked)
        // A new photo is.
        google.photos["/contacts/ada2"] = org.liberationdata.mail.store.Samples.picture(90, 90)
        google.put(me, "1", "Bo", "bo@example.org", photo = "https://lh3.googleusercontent.com/contacts/ada2")
        assertEquals(photoHash(google.photos.getValue("/contacts/ada2")), photos(readPhotos(keeper, book))["Bo"])
    }

    @Test
    fun `a photo Google doesn't give now is asked for again at the next reading`() {
        google.photos["/contacts/ada"] = org.liberationdata.mail.store.Samples.picture(100, 100)
        google.put(me, "1", "Bo", "bo@example.org", photo = "https://lh3.googleusercontent.com/contacts/ada")
        google.photoStatus = 503
        val keeper = Keeper()
        val first = readPhotos(keeper)
        assertEquals(mapOf<String?, String?>("Bo" to null), photos(first))
        google.photoStatus = 200
        assertEquals(mapOf<String?, String?>("Bo" to photoHash(google.photos.getValue("/contacts/ada"))), photos(readPhotos(keeper, first)))
        assertEquals(2, google.photosAsked.size)
    }

    @Test
    fun `told to wait for photos, no more are asked for in that reading`() {
        for (i in 1..5) {
            google.photos["/contacts/$i"] = org.liberationdata.mail.store.Samples.picture(20 + i, 20)
            google.put(me, "$i", "P$i", "p$i@example.org", photo = "https://lh3.googleusercontent.com/contacts/$i")
        }
        google.photoStatus = 429
        val keeper = Keeper()
        val first = readPhotos(keeper)
        assertEquals(1, google.photosAsked.size)
        assertTrue(cards(first).values.all { it.photoLater })
        google.photoStatus = 200
        assertTrue(photos(readPhotos(keeper, first)).values.all { it != null })
    }
}
