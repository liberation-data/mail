package org.liberationdata.mail.gmail

import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Sent, as a made-up Gmail keeps it. As the real one does (#151), it gives each message a Message-ID of its own in
 * place of the one it was sent with, so nothing finds it by that; [keeps] is what is left to know it by.
 */
class MadeUpSent {
    /** What Gmail keeps of the headers a message was sent with, beside the ordinary ones. */
    enum class Keeps { OTHER_HEADERS, ORIGINAL_MESSAGE_ID, NEITHER }

    private class Held(val id: String, val headers: List<Pair<String, String>>, val labels: List<String>, val at: Long)

    /** The newest first, as Gmail lists them. */
    private val held = CopyOnWriteArrayList<Held>()

    @Volatile var keeps = Keeps.OTHER_HEADERS

    /** Whether a list of Sent is still without what was sent. */
    @Volatile var lags = false

    /** Listed, and gone by the time they are read. */
    val vanished: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** How long each takes to read. */
    @Volatile var slowMillis = 0L

    /** The messages whose headers were read, in turn. */
    val read = CopyOnWriteArrayList<String>()

    private fun headersOf(raw: String) = raw.substringBefore("\r\n\r\n").replace(Regex("\r\n[ \t]+"), " ").split("\r\n").filter { ':' in it }
        .map { it.substringBefore(':') to it.substringAfter(':').trim() }

    /** [raw] was sent, as [id]: kept as Gmail keeps it. */
    fun send(id: String, raw: String, at: Long = System.currentTimeMillis()) {
        val given = headersOf(raw)
        val ordinary = given.filter { !it.first.equals("Message-ID", true) && (keeps == Keeps.OTHER_HEADERS || !it.first.startsWith("X-", true)) }
        val original = given.filter { it.first.equals("Message-ID", true) && keeps == Keeps.ORIGINAL_MESSAGE_ID }.map { "X-Google-Original-Message-ID" to it.second }
        held.add(0, Held(id, ordinary + original + ("Message-ID" to "<CA+$id@mail.gmail.com>"), listOf("SENT"), at))
    }

    /** A message in Sent with [raw]'s headers just as they are: sent by another app. */
    fun hold(id: String, raw: String = "Subject: Something else\r\n", labels: List<String> = listOf("SENT"), at: Long = System.currentTimeMillis()) =
        held.add(0, Held(id, headersOf(raw), labels, at))

    /** The answer to a GET of messages.list ([path] ending in /messages) or messages.get, metadata; null: no such message here. */
    fun answer(path: String, rawQuery: String?): Map<String, Any?>? {
        val asked = rawQuery.orEmpty().split('&').filter { '=' in it }.map { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        fun param(name: String) = asked.firstOrNull { it.first == name }?.second
        if (path.endsWith("/messages")) {
            val id = param("q")?.removePrefix("rfc822msgid:")?.substringBefore(' ')
            val labels = asked.filter { it.first == "labelIds" }.map { it.second }
            val all = if (lags) emptyList() else held.filter { m ->
                m.labels.containsAll(labels) && (param("includeSpamTrash") == "true" || "TRASH" !in m.labels) &&
                    (id == null || m.headers.any { (name, value) -> name.equals("Message-ID", true) && value.trim('<', '>') == id })
            }
            val from = param("pageToken")?.toInt() ?: 0
            val to = minOf(all.size, from + (param("maxResults")?.toInt() ?: 100))
            return mapOf("messages" to all.subList(minOf(from, to), to).map { mapOf("id" to it.id) }) + if (to < all.size) mapOf("nextPageToken" to "$to") else emptyMap()
        }
        val m = held.firstOrNull { path.endsWith("/messages/${it.id}") && it.id !in vanished } ?: return null
        read += m.id
        Thread.sleep(slowMillis)
        val wanted = asked.filter { it.first == "metadataHeaders" }.map { it.second.lowercase() }
        return mapOf(
            "id" to m.id, "threadId" to "t${m.id}", "labelIds" to m.labels, "internalDate" to "${m.at}",
            "payload" to mapOf("headers" to m.headers.filter { it.first.lowercase() in wanted }.map { mapOf("name" to it.first, "value" to it.second) }),
        )
    }
}
