package org.liberationdata.mail.pictures

import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.Drawn
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.Thumbnailer
import org.liberationdata.mail.store.WebPictureNode
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/** Somewhere on the web that keeps pictures of senders, asked for one by [WebPictures]. Tests give their own. */
interface PictureSource {
    /** Its name in the store ([WebPictureNode.source]): never changed, nor used again for another. */
    val name: String

    /** Whether it gives an icon of the sender's domain, not a picture of them: drawn small in a plain circle. */
    val icon: Boolean get() = false

    /** What it knows [sender] by: their address, or a domain. Null: it isn't to be asked about them. */
    fun keyOf(sender: MailStore.Sender): String?

    /** Its picture for [key], as it gives it; [Fetched.Refused] when it has none. */
    fun fetch(key: String): Fetched

    /** What it gave, drawn again by Mail. */
    fun draw(bytes: ByteArray): Drawn<ByteArray> = Thumbnailer.small(bytes, WebPictures.SIZE)
}

/**
 * Senders' pictures from one [source] on the web, for those with no verified logo ([SenderPictures], whose round comes
 * first). The source learns who has written to the user, so it is asked as little as that takes: only while [enabled]
 * (Settings › Privacy), only of mail from the last [RECENT_MILLIS] that passed DMARC and isn't spam (a forged address
 * never gets the real one's picture), once a sender in [KEPT_MILLIS] whether it has one or not, and only by the sync,
 * never as mail is opened, so when mail is read isn't told either.
 *
 * What comes is drawn again, small, by Mail ([PictureSource.draw]) and only that is kept, so nothing a stranger made is
 * shown as it was. A source that doesn't answer is left alone for [FAILED_MILLIS]: a sender without a picture has
 * their initials.
 */
class WebPictures(
    private val store: MailStore,
    private val files: ContentFiles,
    private val source: PictureSource,
    private val enabled: () -> Boolean,
    /** The user's own addresses: not asked about. */
    private val own: () -> Set<String> = { emptySet() },
    /** Whose pictures are shown rather than these: this source is asked only about senders that one has none for. */
    private val after: WebPictures? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The most one round asks for: the rest wait for the next. */
    private val perRound: Int = 25,
    private val log: (String) -> Unit = ::println,
) {
    /** When the source didn't answer, or its answer couldn't be kept: not asked again for [FAILED_MILLIS]. */
    @Volatile private var failedAt: Long? = null

    /** Those it didn't answer about, by key, and when: it may be them it can't answer about, so the rest go first for [KEY_FAILED_MILLIS]. */
    private val unanswered = ConcurrentHashMap<String, Long>()

    /** Keys being asked about now: another account's round leaves those, and has the answer at its next. */
    private val asking: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Whether what was kept while on is known to have gone. */
    @Volatile private var emptied = false

    /** When all of an account's recent mail was last looked through with nobody left to ask about. */
    private val settledAt = ConcurrentHashMap<String, Long>()

    /** Asks for the pictures [account]'s recent senders lack; how many senders were looked up. */
    fun refresh(account: String, stop: () -> Boolean = { false }): Int {
        val now = clock()
        if (!enabled()) {
            // Mail may have stopped, or the store failed, between its being turned off and the pictures' going.
            tidy()
            return 0
        }
        if (within(failedAt, now, FAILED_MILLIS)) return 0
        // A domain not looked up yet, or that didn't answer, may have a logo: its senders wait for that.
        val logoless = store.pictures(account).filter { it.hash == null && it.failed != true }.mapTo(HashSet()) { it.domain }
        val mine = own()
        val fresh = store.webPictures(account, source.name).filter { it.expiresAt > now && (it.file == null || files.file(it.file) != null) }.mapTo(HashSet()) { it.key }
        // Of the senders the source before was asked about, whether it had a picture.
        val before = after?.let { store.webPictures(account, it.source.name) }.orEmpty().associate { it.key to (it.hash != null) }
        // With nobody left, a round looks at the newest mail alone, and at all that is recent once in [SETTLED_MILLIS]:
        // a busy account's is tens of thousands of messages.
        val settled = within(settledAt[account], now, SETTLED_MILLIS)
        val todo = store.sendersProven(account, now - if (settled) NEWEST_MILLIS else RECENT_MILLIS).asSequence()
            .filter { it.domain in logoless && it.email !in mine && after?.source?.keyOf(it)?.let { key -> before[key] == false } != false }.mapNotNull(source::keyOf).distinct().filter { it !in fresh && !within(unanswered[it], now, KEY_FAILED_MILLIS) }.take(perRound).toList()
        // While the source before is still asking, there will be more to ask here.
        if (todo.isEmpty() && !settled && after?.isAsking(account) != true) settledAt[account] = now else if (todo.isNotEmpty()) settledAt.remove(account)
        var done = 0
        var found = 0
        for (key in todo) {
            if (stop() || !enabled()) break
            // Read and written under the lock [forgetAll] takes, and only while still on; the asking is outside it.
            val copied = synchronized(this) {
                if (!enabled()) return done
                fromOtherAccount(account, key, now)?.also { (node, picture) -> save(node, picture) }?.first.also { if (it == null && !asking.add(key)) continue }
            }
            val node = copied ?: try {
                val picture = when (val got = source.fetch(key)) {
                    is Fetched.Got -> when (val small = source.draw(got.bytes)) {
                        is Drawn.Made -> small.value
                        Drawn.None -> null
                        // No room to draw it now: asked for again next round.
                        Drawn.Busy -> break
                    }
                    Fetched.Refused -> null
                    Fetched.Failed -> {
                        failedAt = clock()
                        unanswered[key] = clock()
                        break
                    }
                }
                synchronized(this) {
                    if (!enabled()) return done
                    val at = clock()
                    node(account, key, picture, at, at + KEPT_MILLIS).also {
                        try {
                            save(it, picture)
                        } catch (e: Exception) {
                            // A full disk, say: the same sender asked about every round would tell the source of each.
                            failedAt = at
                            throw e
                        }
                    }
                }
            } finally {
                asking -= key
            }
            if (node.hash != null) found++
            done++
        }
        if (done > 0) log("Sender pictures: $done senders looked up at ${source.name}, $found with a picture")
        return done
    }

    /** Whether there are senders in [account] left to ask about, and it answers. */
    private fun isAsking(account: String): Boolean = clock().let { now -> !within(settledAt[account], now, SETTLED_MILLIS) && !within(failedAt, now, FAILED_MILLIS) }

    /** While it is off, removes what is left from before. */
    @Synchronized
    fun tidy() {
        if (!emptied && !enabled()) forgetAll()
    }

    /** Turned off: every picture kept is forgotten, files and all. */
    @Synchronized
    fun forgetAll() {
        val left = files.deleteEach(store.removeWebPictures(source.name, ::threadsOf))
        if (left > 0) log("$left pictures from ${source.name} couldn't be deleted: tried again after the next start")
        settledAt.clear()
        emptied = true
    }

    /** [account] was signed in to (again): all its recent mail is looked through at its next round. */
    fun startsOver(account: String) {
        settledAt.remove(account)
    }

    /** Keeps [node], its [picture] put in its place with it; nothing once the account is signed out of. */
    private fun save(node: WebPictureNode, picture: ByteArray?): Unit = store.alone {
        if (store.account(node.account) == null) return@alone
        emptied = false
        picture?.let { files.saveWebPicture(node.id, it) }
        store.saveWebPicture(node, ::threadsOf)?.let { files.delete(listOf(it)) }
    }

    /** All threads that show [nodes] are among these: those with mail from a key, an address, or from a domain one is the key of. */
    private fun threadsOf(nodes: List<WebPictureNode>): Collection<String> = nodes.groupBy { it.account }.flatMapTo(HashSet()) { (account, its) ->
        val keys = its.mapTo(HashSet()) { it.key }
        if (source.icon) store.threadsPassing(account, store.dmarcDomains(account).filter { source.keyOf(MailStore.Sender("", it)) in keys })
        else keys.flatMap { store.threadsProvenFrom(account, it) }
    }

    /** What another account keeps for [key], copied for [account]. */
    private fun fromOtherAccount(account: String, key: String, now: Long): Pair<WebPictureNode, ByteArray?>? {
        val other = store.webPicturesOf(source.name, key).firstOrNull { it.account != account && it.expiresAt > now } ?: return null
        val picture = other.file?.let { files.file(it) }?.let { runCatching { Files.readAllBytes(it) }.getOrNull() }
        if (other.file != null && picture == null) return null
        return node(account, key, picture, other.checkedAt, other.expiresAt) to picture
    }

    /** Whether [at] is less than [millis] before [now]; not when the clock was set back since. */
    private fun within(at: Long?, now: Long, millis: Long) = at != null && now - at in 0 until millis

    private fun node(account: String, key: String, picture: ByteArray?, checkedAt: Long, expiresAt: Long): WebPictureNode {
        val id = WebPictureNode.idOf(account, source.name, key)
        return WebPictureNode(
            id = id, account = account, source = source.name, key = key,
            hash = picture?.let(SenderPictures::hash), file = picture?.let { files.webPicturePath(id) },
            checkedAt = checkedAt, expiresAt = expiresAt,
        )
    }

    companion object {
        const val RECENT_MILLIS = 90 * 24 * 3600_000L
        const val KEPT_MILLIS = 30 * 24 * 3600_000L
        const val FAILED_MILLIS = 3600_000L
        const val KEY_FAILED_MILLIS = 24 * 3600_000L
        const val SETTLED_MILLIS = 3600_000L
        const val NEWEST_MILLIS = 2 * 24 * 3600_000L

        /** px: the largest a sender's circle is drawn, on a screen of two dots a px. */
        const val SIZE = 128
    }
}
