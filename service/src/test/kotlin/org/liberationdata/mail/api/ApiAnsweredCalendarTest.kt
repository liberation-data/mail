package org.liberationdata.mail.api

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.GmailMessage
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Look
import org.liberationdata.mail.gmail.Mapping
import org.liberationdata.mail.gmail.OnceOutbox
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.invites.MadeUpInvites
import org.liberationdata.mail.store.AccountNode
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Accept or Maybe on a received invitation hands the event to the calendar app (#289): the send says which event, once
 * the answer has gone, and the service gives its PUBLISH copy. Never for Decline, nor for an account whose provider
 * puts invitations in a calendar of its own (Gmail's here: see ApiInvitesTest for one).
 */
class ApiAnsweredCalendarTest {
    private val dir = Files.createTempDirectory("api-answered-calendar-test")
    private val store = MailStore(dir.resolve("mail.db"))
    private val files = ContentFiles(dir.resolve("data"))
    /** An IMAP account on a server whose provider keeps no calendar of its own. */
    private val acct = Ids.account("ada.lovelace@example.org", "imap")
    private val secret = "s".repeat(64)
    private val sent = Collections.synchronizedList(mutableListOf<Pair<String, SendRequest>>())
    /** Thrown by the next send, once: its answer lost, though it may have gone. */
    @Volatile private var lost: Exception? = null
    private val inner = object : Outbox {
        override fun send(account: String, request: SendRequest): String {
            lost?.let { lost = null; throw it }
            sent += account to request
            return "sent${sent.size}"
        }
        override fun addresses(account: String) = setOf("ada.lovelace@example.org")
    }
    private val port = ServerSocket(0).use { it.localPort }
    private val server = ApiServer(store, null, port, files = files, outbox = OnceOutbox(inner, find = { _, _, _ -> Look() }), secret = secret)
    private val http = HttpClient.newHttpClient()
    private val json = jacksonObjectMapper()

    init {
        store.saveAccount(AccountNode(id = acct, provider = "imap", email = "ada.lovelace@example.org"))
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop()
        store.close()
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

    private fun message(id: String, at: Long, calendar: String, thread: String = "t-$id"): String {
        val m = GmailMessage(id, thread, listOf("INBOX"), "Invitation", at, 100, "multipart/mixed",
            mapOf("from" to "Grace Hopper <grace.hopper@example.com>", "to" to "ada.lovelace@example.org", "subject" to "Invitation: Planning"))
        store.saveFetched(acct, listOf(Mapping.parse(acct, m)))
        val mid = Ids.message(acct, id)
        store.saveContent(listOf(MailStore.Content(mid, Ids.thread(acct, thread), null, listOf(
            AttachmentNode("$mid:a:0", mid, acct, Ids.thread(acct, thread), at, "0", null, "invite.ics", "text/calendar", calendar.length.toLong(), inline = false, listed = true,
                localPath = files.saveFile("$mid:a:0", calendar.toByteArray())),
        ))))
        return mid
    }

    @Suppress("UNCHECKED_CAST")
    private fun banner(id: String): Map<String, Any?> {
        val res = http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/invites/${enc(id)}")).GET().build(), HttpResponse.BodyHandlers.ofString())
        assertEquals(200, res.statusCode(), res.body())
        return json.readValue<Map<String, Any?>>(res.body())["invite"] as Map<String, Any?>
    }

    private fun answer(id: String, answer: String, sendId: String, extra: String = ""): Pair<Int, Map<String, Any?>> {
        val body = """{"to":"","subject":"","text":"","html":"","sendId":"$sendId","invite":{"message":"$id","answer":"$answer"}$extra}"""
        val req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).POST(HttpRequest.BodyPublishers.ofString(body))
            .header("X-Mail-Secret", secret).header("Content-Type", "application/json").build()
        val res = http.send(req, HttpResponse.BodyHandlers.ofString())
        return res.statusCode() to json.readValue(res.body())
    }

    private fun copy(event: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/answered/${enc(event)}/calendar")).GET().build(), HttpResponse.BodyHandlers.ofString())

    private fun lines(publish: String) = publish.replace("\r\n ", "").split("\r\n")

    @Test
    fun `Accept - the send names the event, and its copy is PUBLISH with the same UID and SEQUENCE, no guests, the answer in words`() {
        val id = message("g1", 1000, MadeUpInvites.google)
        val event = banner(id)["event"] as String
        assertEquals(false, banner(id)["handedOver"])
        // Nothing to give before an answer has gone.
        assertEquals(404, copy(event).statusCode())

        assertEquals(200 to mapOf<String, Any?>("id" to "sent1", "calendar" to event), answer(id, "accepted", "0b5b1a52-6c6e-4c1f"))
        // A retry that finds it gone names it too: the page that lost the answer hasn't handed it over.
        assertEquals(200 to mapOf<String, Any?>("id" to "sent1", "already" to true, "calendar" to event), answer(id, "accepted", "0b5b1a52-6c6e-4c1f", ""","retry":true"""))
        assertEquals(true, banner(id)["handedOver"])

        val res = copy(event)
        assertEquals(200, res.statusCode())
        assertTrue(res.headers().firstValue("Content-Type").get().startsWith("text/calendar"))
        val lines = lines(res.body())
        assertTrue("METHOD:PUBLISH" in lines && "METHOD:REQUEST" !in lines, res.body())
        assertTrue("UID:7kq2bc1vd3s0example@google.com" in lines && "SEQUENCE:0" in lines, res.body())
        assertTrue(lines.none { it.startsWith("ATTENDEE") }, res.body())
        assertTrue("ORGANIZER;CN=Grace Hopper:mailto:grace.hopper@example.com" in lines, res.body())
        assertTrue("DTSTART;TZID=Australia/Sydney:20261222T080000" in lines && lines.any { it.startsWith("BEGIN:VTIMEZONE") }, res.body())
        assertTrue(lines.single { it.startsWith("DESCRIPTION:") }.endsWith("\\n\\nYou accepted."), res.body())
        assertTrue(lines.none { it == "DTSTAMP:20261221T020000Z" }, res.body())
    }

    @Test
    fun `Maybe hands it over, said so - Decline after it hands nothing over, and the copy is gone`() {
        val id = message("m1", 1000, MadeUpInvites.google)
        val (_, body) = answer(id, "tentative", "1c6c2b63-7d7f-5d2a")
        val event = body["calendar"] as String
        assertTrue(lines(copy(event).body()).single { it.startsWith("DESCRIPTION:") }.endsWith("You said maybe."))

        assertEquals(200 to mapOf<String, Any?>("id" to "sent2"), answer(id, "declined", "2a7d3c74-8e80-6e3c"))
        assertEquals(404, copy(event).statusCode())
        assertEquals(false, banner(id)["handedOver"])
    }

    @Test
    fun `an update answered again gives its own SEQUENCE, and a cancellation after a yes says it was handed over`() {
        val first = message("u1", 1000, MadeUpInvites.google, thread = "t-u")
        val event = answer(first, "accepted", "3b8e4d85-9f91-7f4d").second["calendar"] as String
        // The update hasn't been answered: its banner has no copy to offer, and the one given is the first's.
        val update = message("u2", 2000, MadeUpInvites.googleUpdate, thread = "t-u")
        assertEquals(false, banner(update)["handedOver"])
        assertTrue("SEQUENCE:0" in lines(copy(event).body()))
        assertEquals(event, answer(update, "accepted", "4f9f5e96-a0a2-8a5d").second["calendar"])
        val now = lines(copy(event).body())
        assertTrue("SEQUENCE:1" in now && "UID:7kq2bc1vd3s0example@google.com" in now && "DTSTART;TZID=Australia/Sydney:20261222T090000" in now, now.toString())

        // Cancelled since: the banner knows the event went to the calendar app, to say so.
        val cancel = message("u3", 3000, MadeUpInvites.googleCancel, thread = "t-u")
        val c = banner(cancel)
        assertEquals(true, c["cancelled"])
        assertEquals(true, c["handedOver"])
    }

    @Test
    fun `only an event of an account shown, by its answer kept`() {
        assertEquals(404, copy("${Ids.account("someone@example.net", "imap")}:i:0123456789abcdef0123456789abcdef").statusCode())
        assertEquals(404, copy("$acct:i:0123456789abcdef0123456789abcdef").statusCode())
        assertEquals(404, copy("nothing").statusCode())
    }

    @Test
    fun `an answer that may not have gone names no event and keeps none, and its retry that sends it names it`() {
        val id = message("q1", 1000, MadeUpInvites.google)
        val event = banner(id)["event"] as String
        lost = SendUncertainException("the connection was lost while sending")
        val (status, body) = answer(id, "accepted", "5a0a6fa7-b1b3-9b6e")
        assertEquals(502, status)
        assertTrue("calendar" !in body && body["uncertain"] == true, body.toString())
        assertEquals(false, banner(id)["handedOver"])
        assertEquals(404, copy(event).statusCode())

        val (again, retried) = answer(id, "accepted", "5a0a6fa7-b1b3-9b6e", ""","retry":true,"anyway":true""")
        assertEquals(200 to event, again to retried["calendar"], retried.toString())
        assertEquals(200, copy(event).statusCode())
    }

    @Test
    fun `a message from an address names the account shown with it, whatever its provider, and no other`() {
        val mail = """{"to":"grace.hopper@example.com","subject":"Hi","text":"Hi","html":"","sendId":"6b1b7ab8-c2c4-ac7f","account":"Ada.Lovelace@example.org"}"""
        fun post(body: String) = http.send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/send")).POST(HttpRequest.BodyPublishers.ofString(body))
                .header("X-Mail-Secret", secret).header("Content-Type", "application/json").build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        assertEquals(200, post(mail).statusCode())
        assertEquals(acct, sent.single().first)
        val other = post(mail.replace("Ada.Lovelace@example.org", "someone@example.net").replace("6b1b7ab8", "7c2c8bc9"))
        assertEquals(400, other.statusCode(), other.body())
        assertEquals(1, sent.size)
    }
}
