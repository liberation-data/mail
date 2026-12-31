package org.liberationdata.mail.contacts

/** The address books on this computer, those of its desktop: read only. [GnomeContacts] is GNOME's. */
interface ComputerBooks {
    /** Whether this computer has any to ask, and never throws. Asks nothing of the books themselves, nor starts anything. */
    fun available(): Boolean

    /**
     * Everyone in each address book, by the book's id. One that can't be read now is as in [before], what was read last,
     * and counted in [Reading.failed]. Throws when none can be asked for at all. Their photos go to [photos].
     */
    fun read(before: Map<String, List<Card>>, stop: () -> Boolean, photos: PhotoKeeper = PhotoKeeper.NONE): Reading

    class Reading(val books: Map<String, List<Card>>, val failed: Int)
}

/**
 * The people in this computer's own address books, to be suggested beside the mail's own and the accounts' ([AddressBooks]).
 *
 * Kept in memory only, never on disk, as they are here already, their photos too ([PhotosInMemory]): read after the
 * window's first pages ([startAfter]), then every [every] ms. Turned off ([stop]), they are forgotten at once, one being
 * read too. A reading that fails keeps what was read before, and is tried again after a wait that doubles each time.
 */
class ComputerContacts(
    private val books: ComputerBooks,
    private val log: (String) -> Unit = {},
    private val startAfter: (stop: () -> Boolean) -> Unit = {},
    private val every: Long = 60 * 60_000,
    private val firstWait: Long = 5 * 60_000,
) : ContactSource {
    private val lock = Any()
    private var reader: Reader? = null
    private var kept: Map<String, List<Card>> = emptyMap()
    private var people: List<Contact> = emptyList()
    private val photos = PhotosInMemory()
    private var photosBy: Pair<List<Contact>, Map<String, String>>? = null
    @Volatile private var photosTold: (Set<String>) -> Unit = {}

    override fun photosChanged(told: (Set<String>) -> Unit) {
        photosTold = told
    }

    /** The same for every account: they are the person's, not an account's. */
    override fun people(accounts: Set<String>): List<Contact> = synchronized(lock) { people }

    override fun photos(accounts: Set<String>): Map<String, String> = synchronized(lock) {
        photosBy?.takeIf { it.first === people }?.second ?: photosOf(people).also { photosBy = people to it }
    }

    override fun photo(hash: String, accounts: Set<String>): ByteArray? = photos.photo(hash)

    fun available(): Boolean = books.available()

    /** They couldn't be read, or some couldn't, a few times in a row. */
    val failing: Boolean get() = synchronized(lock) { (reader?.failures ?: 0) >= AddressBooks.FAILING }

    /** Reads them from now on; nothing when it does already. */
    fun start() {
        synchronized(lock) {
            if (reader != null) return
            Reader().also { reader = it }
        }.thread.start()
    }

    /** No more reading, and none of the people read. */
    fun stop() {
        synchronized(lock) {
            kept = emptyMap()
            people = emptyList()
            photos.forget()
            reader.also { reader = null }
        }?.stop()
    }

    private inner class Reader {
        @Volatile private var stopped = false
        @Volatile var failures = 0
            private set

        val thread: Thread = Thread.ofPlatform().daemon().name("computer contacts").priority(Thread.MIN_PRIORITY).unstarted {
            try {
                startAfter { stopped }
                while (!stopped) {
                    val wait = round()
                    // The bus may have taken the interrupt: it isn't slept through then.
                    if (stopped) break
                    Thread.sleep(wait)
                }
            } catch (_: InterruptedException) {
                // Stopped.
            }
        }

        fun stop() {
            stopped = true
            thread.interrupt()
        }

        /** Reads once; gives how long to wait before the next. */
        private fun round(): Long {
            // None on this computer now: nothing failed, and one may be put in later.
            if (!books.available()) return every
            val failed = try {
                val reading = photos.reading()
                val read = books.read(synchronized(lock) { kept }, { stopped }, reading)
                keep(read.books, reading)
                if (read.failed > 0) "${read.failed} of its address books" else null
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                // Only its kind: its message may hold what was being read.
                e.javaClass.simpleName
            }
            if (stopped) throw InterruptedException()
            if (failed == null) {
                failures = 0
                return every
            }
            if (failures++ == 0) log("This computer's contacts couldn't all be read ($failed)")
            return minOf(LONGEST_WAIT, firstWait shl minOf(failures - 1, 12))
        }

        /** Unless turned off meanwhile. The list stays the same one while the people do ([ContactSource.people]). */
        private fun keep(books: Map<String, List<Card>>, reading: PhotosInMemory.Reading) {
            val changed = synchronized(lock) {
                if (reader !== this) return
                kept = books
                photos.keep(reading, books.values.flatten().mapNotNullTo(HashSet()) { it.photo })
                // No more than an account's may have, as they are looked through at each letter.
                val now = books.values.flatten().filter { it.emails.isNotEmpty() }.take(CardDav.MOST_CARDS).map(Card::contact)
                if (now == people) return
                photosChanged(photosOf(people), photosOf(now)).also { people = now }
            }
            if (changed.isNotEmpty()) photosTold(changed)
        }
    }

    private companion object {
        const val LONGEST_WAIT = 24 * 60 * 60_000L
    }
}
