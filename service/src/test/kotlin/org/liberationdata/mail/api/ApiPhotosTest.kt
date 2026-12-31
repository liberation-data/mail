package org.liberationdata.mail.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.accounts.AccountList
import org.liberationdata.mail.accounts.Accounts
import org.liberationdata.mail.accounts.MemorySecrets
import org.liberationdata.mail.accounts.Preferences
import org.liberationdata.mail.accounts.SignedIn
import org.liberationdata.mail.contacts.Card
import org.liberationdata.mail.contacts.ComputerBooks
import org.liberationdata.mail.contacts.ComputerContacts
import org.liberationdata.mail.contacts.PhotoKeeper
import org.liberationdata.mail.contacts.PhotoKept
import org.liberationdata.mail.gmail.GmailClient
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OAuthToken
import org.liberationdata.mail.pictures.DomainIcons
import org.liberationdata.mail.pictures.Gravatar
import org.liberationdata.mail.pictures.SenderPictures
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.PictureNode
import org.liberationdata.mail.store.WebPictureNode
import org.liberationdata.mail.store.Samples
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Photos from the address books (#481) as the API gives them: on mail only where it proves it is from the address the
 * photo is chosen by (DMARC, as a logo's), and wherever the address book itself is asked (suggestions, its people).
 * This computer's contacts stand in for every address book; the people and their photos are made up.
 */
class ApiPhotosTest {
    private val dir = Files.createTempDirectory("api-photos-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val json = jacksonObjectMapper()
    private val http = HttpClient.newHttpClient()
    private val files = ContentFiles(dir)
    private val face = Samples.picture(200, 200)
    @Volatile private var hash: String? = null
    private val computer = ComputerContacts(object : ComputerBooks {
        override fun available() = true
        override fun read(before: Map<String, List<Card>>, stop: () -> Boolean, photos: PhotoKeeper): ComputerBooks.Reading {
            hash = (photos.keep(face) as PhotoKept.As).hash
            return ComputerBooks.Reading(mapOf("a" to listOf(Card("Tess Example", listOf("Tessie"), listOf("tess@example.com"), photo = hash), Card("Uma", emails = listOf("uma@example.com")))), 0)
        }
    }, every = 600_000)
    private val accounts = Accounts(
        store, MemorySecrets(), AccountList(dir.resolve("accounts.json")), files, null,
        gmailFor = { GmailClient(OAuthToken(it)) }, signIn = null, sync = false, log = {}, preferences = Preferences(dir.resolve("preferences.json")), computerContacts = computer,
        // The sources Mail asks on the web, never reached here: what they gave is put in the store by hand.
        pictureSources = listOf(Gravatar(connect = { _, _ -> error("never asked") }), DomainIcons(connect = { _, _ -> error("never asked") })),
    )
    private val ada = Ids.account("ada@example.org")
    private val port = ServerSocket(0).use { it.localPort }
    private val secret = "s".repeat(64)
    private val server = ApiServer(store, null, port, files = files, secret = secret, accounts = accounts)

    init {
        accounts.add(SignedIn("ada@example.org", json.createObjectNode().put("refresh_token", "rt").put("token", "at")))
        fun gm(id: String, from: String, auth: String?) = GmailMessage(id, "t$id", listOf("INBOX"), "s", 5000, 1, "text/plain", mapOf("from" to from, "to" to "ada@example.org", "subject" to "Hi"), authResults = auth)
        store.saveFetched(ada, listOf(
            // Tess's own: Gmail says it passed DMARC for her domain.
            Mapping.parse(ada, gm("real", "Tess <tess@example.com>", "mx.google.com; dmarc=pass header.from=example.com")),
            // Anyone can write her address in From: one that failed, one with no result, one whose result is another's or written lower down.
            Mapping.parse(ada, gm("forged", "Tess <tess@example.com>", "mx.google.com; dmarc=fail header.from=example.com")),
            Mapping.parse(ada, gm("unsaid", "Tess <tess@example.com>", null)),
            Mapping.parse(ada, gm("other", "Tess <tess@example.com>", "mx.google.com; dmarc=pass header.from=evil.example")),
            Mapping.parse(ada, gm("lower", "Tess <tess@example.com>", "evil.example; dmarc=pass header.from=example.com")),
            // Proven, but no photo of theirs.
            Mapping.parse(ada, gm("uma", "Uma <uma@example.com>", "mx.google.com; dmarc=pass header.from=example.com")),
        ))
        server.start()
        computer.start()
        val end = System.nanoTime() + 20_000_000_000
        while (computer.photos(emptySet()).isEmpty()) {
            check(System.nanoTime() < end) { "never read" }
            Thread.sleep(5)
        }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        computer.stop()
        server.stop()
        store.close()
        dir.deleteRecursively()
    }

    private fun call(method: String, path: String, body: String? = null): Pair<Int, JsonNode> {
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).method(method, body?.let(HttpRequest.BodyPublishers::ofString) ?: HttpRequest.BodyPublishers.noBody())
            .header("Content-Type", "application/json").header("X-Mail-Secret", secret)
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to json.readTree(it.body()) }
    }

    private fun raw(path: String) = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path")).build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun messages(): Map<String, JsonNode> =
        call("GET", "/api/threads?place=inbox").second["threads"].flatMap { it["messages"] }.associateBy { it["id"].asText().substringAfterLast(':') }

    private fun JsonNode.text(field: String): String? = get(field)?.takeIf { !it.isNull }?.asText()

    @Test
    fun `a photo shows on mail only where it proves it is from the address - a forged From gets initials`() {
        val all = messages()
        assertEquals(hash, all.getValue("real").text("photo"))
        for (id in listOf("forged", "unsaid", "other", "lower", "uma")) assertNull(all.getValue(id).text("photo"), id)
        // No logo was looked up for example.com, so the photo is the only picture.
        assertNull(all.getValue("real").text("picture"))
    }

    @Test
    fun `turned on after the mail came, contacts are told of by an event, naming whose photos are new (#828)`() {
        computer.stop()
        assertNull(messages().getValue("real").text("photo"))
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/events")).build(), HttpResponse.BodyHandlers.ofLines()).body().use { stream ->
            val lines = stream.iterator()
            assertEquals("retry: 3000", lines.next())
            computer.start()
            var line = lines.next()
            while (!line.startsWith("event:")) line = lines.next()
            assertEquals("event: photos", line)
            // Uma is in the book too, without one.
            assertEquals(listOf("tess@example.com"), json.readTree(lines.next().removePrefix("data: ")).path("ids").map { it.asText() })
        }
        assertEquals(hash, messages().getValue("real").text("photo"))
    }

    @Test
    fun `a whole address book's photos are told in one event, as the page asks for its people again at each (#828)`() {
        val all = (1000..1500).map { "p$it@example.com" }
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/events")).build(), HttpResponse.BodyHandlers.ofLines()).body().use { stream ->
            val lines = stream.iterator()
            assertEquals("retry: 3000", lines.next())
            store.changes.publish(Changes.Kind.PHOTOS, all.toSet())
            var line = lines.next()
            while (!line.startsWith("data:")) line = lines.next()
            assertEquals(all, json.readTree(line.removePrefix("data: ")).path("ids").map { it.asText() })
        }
    }

    @Test
    fun `beside a verified logo, both are given, and the photo goes first in the app`() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"><rect width="1" height="1"/></svg>""".toByteArray()
        val logo = SenderPictures.hash(svg)
        store.savePicture(PictureNode("$ada|example.com", ada, "example.com", logo, files.savePicture(ada, "example.com", svg), 1, Long.MAX_VALUE))
        val all = messages()
        assertEquals(hash to logo, all.getValue("real").text("photo") to all.getValue("real").text("picture"))
        assertEquals(null to logo, all.getValue("uma").text("photo") to all.getValue("uma").text("picture"))
        assertEquals(null to null, all.getValue("forged").text("photo") to all.getValue("forged").text("picture"))
        // Her photo and her domain's logo are decided alike: on each of her messages, both or neither.
        for (id in listOf("real", "forged", "unsaid", "other", "lower")) assertEquals(all.getValue(id).text("picture") != null, all.getValue(id).text("photo") != null, id)
    }

    @Test
    fun `one order on proven mail - the photo, then the logo, then one from the web - each given while its switch is on`() {
        val web = mapOf("real" to "f".repeat(64), "uma" to "b".repeat(64))
        for ((message, who) in mapOf("real" to "tess@example.com", "uma" to "uma@example.com")) {
            val id = WebPictureNode.idOf(ada, "gravatar", who)
            store.saveWebPicture(WebPictureNode(id, ada, "gravatar", who, web[message], files.saveWebPicture(id, byteArrayOf(1, 2, 3)), 1, Long.MAX_VALUE))
        }
        fun pictures(id: String) = messages().getValue(id).let { it.text("photo") to it.text("picture") }
        // Sources on the web not asked yet: the photo alone.
        assertEquals(hash to null, pictures("real"))
        assertEquals(true, call("PUT", "/api/preferences", """{"pictureServices":true}""").second["pictureServices"].asBoolean())
        // No logo: the photo, then the one from the web.
        assertEquals(hash to web["real"], pictures("real"))
        assertEquals(null to web["uma"], pictures("uma"))
        for (id in listOf("forged", "unsaid", "other", "lower")) assertEquals(null to null, pictures(id), id)
        // A logo comes before the one from the web, still after the photo.
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"><rect width="1" height="1"/></svg>""".toByteArray()
        val logo = SenderPictures.hash(svg)
        store.savePicture(PictureNode("$ada|example.com", ada, "example.com", logo, files.savePicture(ada, "example.com", svg), 1, Long.MAX_VALUE))
        assertEquals(hash to logo, pictures("real"))
        assertEquals(null to logo, pictures("uma"))
        // Lookups off: logos and the web's go, the photo stays, and is still served.
        assertEquals(false, call("PUT", "/api/preferences", """{"pictureLookups":false}""").second["pictureLookups"].asBoolean())
        assertEquals(hash to null, pictures("real"))
        assertEquals(null to null, pictures("uma"))
        assertEquals(200, raw("/api/pictures/$hash").statusCode())
        assertEquals(404, raw("/api/pictures/${web["real"]}").statusCode())
    }

    @Test
    fun `with a domain's icon too - the photo still on its own field, the picture a logo, then Gravatar's, then the icon - and photos served with the web's sources off`() {
        fun web(source: String, key: String, h: String) {
            val id = WebPictureNode.idOf(ada, source, key)
            store.saveWebPicture(WebPictureNode(id, ada, source, key, h, files.saveWebPicture(id, byteArrayOf(1, 2, 3)), 1, Long.MAX_VALUE))
        }
        val (gravatar, icon) = "b".repeat(64) to "c".repeat(64)
        web(Gravatar.NAME, "uma@example.com", gravatar)
        web(DomainIcons.NAME, "example.com", icon)
        fun pictures(id: String) = messages().getValue(id).let { Triple(it.text("photo"), it.text("picture"), it.get("icon")?.asBoolean()) }
        assertEquals(true, call("PUT", "/api/preferences", """{"pictureServices":true}""").second["pictureServices"].asBoolean())
        // Tess has no Gravatar: her domain's icon, marked as one, after her photo. Uma's Gravatar comes before the icon.
        assertEquals(Triple(hash, icon, true), pictures("real"))
        assertEquals(Triple(null, gravatar, null), pictures("uma"))
        for (id in listOf("forged", "unsaid", "other", "lower")) assertEquals(Triple(null, null, null), pictures(id), id)
        assertEquals(200, raw("/api/pictures/$icon?icon").statusCode())
        // A verified logo comes before both.
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"><rect width="1" height="1"/></svg>""".toByteArray()
        val logo = SenderPictures.hash(svg)
        store.savePicture(PictureNode("$ada|example.com", ada, "example.com", logo, files.savePicture(ada, "example.com", svg), 1, Long.MAX_VALUE))
        assertEquals(Triple(hash, logo, null), pictures("real"))
        assertEquals(Triple(null, logo, null), pictures("uma"))
        // The web's sources off: Gravatar's and the icon go and aren't served; the logo and the photo stay, and are.
        assertEquals(false, call("PUT", "/api/preferences", """{"pictureServices":false}""").second["pictureServices"].asBoolean())
        assertEquals(Triple(hash, logo, null), pictures("real"))
        assertEquals(404, raw("/api/pictures/$icon").statusCode())
        assertEquals(404, raw("/api/pictures/$gravatar").statusCode())
        assertEquals(200, raw("/api/pictures/$logo").statusCode())
        assertEquals(200, raw("/api/pictures/$hash").statusCode())
    }

    @Test
    fun `mail stored with a pass but its From not read strictly gets neither photo nor logo until it is read again (#551)`() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1 1"><rect width="1" height="1"/></svg>""".toByteArray()
        val logo = SenderPictures.hash(svg)
        store.savePicture(PictureNode("$ada|example.com", ada, "example.com", logo, files.savePicture(ada, "example.com", svg), 1, Long.MAX_VALUE))
        fun read(how: String?) = store.execForTest("MATCH (m:Message {id: \$id}) SET m.senderRead = \$how", mapOf("id" to Ids.message(ada, "real"), "how" to how))
        // The mark from before #546: a pass, but From read the old way.
        read(null)
        assertEquals(null to null, messages().getValue("real").let { it.text("photo") to it.text("picture") })
        read("strictly")
        assertEquals(hash to logo, messages().getValue("real").let { it.text("photo") to it.text("picture") })
    }

    @Test
    fun `where the address book itself is asked, its photo is given - suggestions and its people`() {
        val suggested = call("GET", "/api/people?q=tes").second["people"]
        assertEquals(listOf("tess@example.com" to hash), suggested.map { it["email"].asText() to it.text("photo") })
        // Found by a nickname, too.
        assertEquals(hash, call("GET", "/api/people?q=tessie").second["people"].single().text("photo"))
        val saved = call("GET", "/api/contacts").second["people"].associate { it["name"].asText() to it.text("photo") }
        assertEquals(mapOf("Tess Example" to hash, "Uma" to null), saved)
    }

    @Test
    fun `served as a picture alone, a JPEG Mail made, whether logos are looked up or not, and gone with the contacts`() {
        val res = raw("/api/pictures/$hash")
        assertEquals(200, res.statusCode())
        assertEquals("image/jpeg", res.headers().firstValue("Content-Type").get())
        assertEquals("nosniff", res.headers().firstValue("X-Content-Type-Options").get())
        assertTrue("sandbox" in res.headers().firstValue("Content-Security-Policy").get())
        assertEquals(0xD8, res.body()[1].toInt() and 0xff)
        assertTrue(res.body().size < face.size * 2 && !res.body().contentEquals(face))
        // Logos off: they are a lookup on the network, photos aren't.
        assertEquals(false, call("PUT", "/api/preferences", """{"pictureLookups":false}""").second["pictureLookups"].asBoolean())
        assertEquals(200, raw("/api/pictures/$hash").statusCode())
        assertEquals(hash, messages().getValue("real").text("photo"))
        // This computer's contacts turned off: no photo anywhere, none served.
        assertEquals(200, call("PUT", "/api/contacts/computer", """{"on":false}""").first)
        assertEquals(404, raw("/api/pictures/$hash").statusCode())
        assertNull(messages().getValue("real").text("photo"))
        assertEquals(404, raw("/api/pictures/${"0".repeat(64)}").statusCode())
    }
}
