package org.liberationdata.mail.contacts

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.imap.ImapSettings
import org.liberationdata.mail.store.OwnerOnly
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * The people in the address books of the accounts signed in (iCloud's and Zoho's, over CardDAV, and Google's), read
 * only, to be suggested beside the mail's own. How each is read is its [AccountContacts]; all else is the same for all.
 *
 * Each account is read on a thread of its own, after the window's first pages ([startAfter]), then every [every] ms:
 * a few small questions when nothing has changed, else the cards that did. What was read is kept in [folder], one file an
 * account, readable only by the user, so suggestions work offline and at once after a restart. A reading that fails
 * changes nothing kept, and is tried again after a wait that doubles each time; one the provider turned down isn't tried
 * again until the account is signed in to again ([signedIn]), through a restart too, so a wrong password is never
 * offered over and over. Where reading takes a permission of its own ([AccountContacts.ownPermission]), a refusal takes
 * the people read away too. Where the provider doesn't offer contacts to this copy of Mail at all, that is said once,
 * and looked at again each day. Whatever happens here never touches the account's mail or its sign-in's state.
 *
 * Their photos (#481) are read with them, made safe and kept in `photos/` in [folder] ([KeptPhotos]): those no card
 * names once a reading is over go, and all of an account's go with its people.
 */
class AddressBooks(
    private val folder: Path,
    private val log: (String) -> Unit = {},
    private val http: DavHttp = DavHttp(),
    private val startAfter: (stop: () -> Boolean) -> Unit = {},
    private val every: Long = 60 * 60_000,
    private val firstWait: Long = 5 * 60_000,
    private val unavailableWait: Long = 24 * 60 * 60_000,
) : ContactSource {
    /** An account's file. [refused]: the provider turned the sign-in down, or took the permission back. [unavailable]: it doesn't offer them to this copy of Mail. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    internal data class Kept(val refused: Boolean = false, val books: Map<String, KeptBook> = emptyMap(), val unavailable: Boolean = false)

    /** [people]: the list last given for this account, if any was. Used under [lock]. */
    private class Account(val kept: Kept, private var people: List<Contact>? = null) {
        private var made = false

        /**
         * Made once, and the one before kept where they are the same people, so the list is the same while nothing has
         * changed ([ContactSource.people]): the end of a reading often brings only the server's marks.
         */
        fun people(): List<Contact> {
            val before = people
            if (made && before != null) return before
            val now = kept.books.values.flatMap { it.cards.values }.mapNotNull { it.card }.filter { it.emails.isNotEmpty() }.map(Card::contact)
            made = true
            return (if (now == before) before else now).also { people = it }
        }

        /** What is kept now, in place of this. */
        fun with(kept: Kept) = Account(kept, people)
    }

    private val json = jacksonObjectMapper()
    private val lock = Any()
    private val photos = KeptPhotos(folder.resolve("photos"))
    /** [photos] made last, from the lists [people] gave then. */
    private var photosBy: Pair<List<List<Contact>>, Map<String, String>>? = null
    /** Every hash in a map [photos] gave. */
    private var photosNamed: Pair<Map<String, String>, Set<String>>? = null
    private val accounts = HashMap<String, Account>()
    private val readers = HashMap<String, Reader>()
    private var joined: Pair<List<List<Contact>>, List<Contact>>? = null
    @Volatile private var photosTold: (Set<String>) -> Unit = {}
    /** Addresses whose photo changed, not told yet ([tellPhotos]). Used under [lock]. */
    private val photosUntold = HashSet<String>()

    override fun photosChanged(told: (Set<String>) -> Unit) {
        photosTold = told
    }

    /** Outside [lock]. */
    private fun tellPhotos() {
        val changed = synchronized(lock) { photosUntold.toSet().also { photosUntold.clear() } }
        if (changed.isNotEmpty()) photosTold(changed)
    }

    override fun people(accounts: Set<String>): List<Contact> = synchronized(lock) {
        val lists = accounts.map { account(it).people() }.filter { it.isNotEmpty() }
        joined?.let { (of, all) -> if (of.size == lists.size && of.indices.all { of[it] === lists[it] }) return all }
        lists.flatten().also { joined = lists to it }
    }

    override fun photos(accounts: Set<String>): Map<String, String> = synchronized(lock) {
        val lists = accounts.sorted().map { account(it).people() }
        photosBy?.let { (of, by) -> if (of.size == lists.size && of.indices.all { of[it] === lists[it] }) return by }
        photosOf(lists.flatten()).also { photosBy = lists to it }
    }

    override fun photo(hash: String, accounts: Set<String>): ByteArray? {
        // Only while one of theirs names it: a reading may have left it for a moment before it goes.
        val by = photos(accounts)
        val named = synchronized(lock) { photosNamed?.takeIf { it.first === by }?.second ?: by.values.toHashSet().also { photosNamed = by to it } }
        return if (hash in named) photos.photo(hash, accounts) else null
    }

    /** Why [id]'s address books can't be read, for Settings: refused, unavailable, or failing (a few times in a row). Null: they can, as far as is known. */
    fun problem(id: String): String? = synchronized(lock) {
        when {
            account(id).kept.refused -> "refused"
            account(id).kept.unavailable -> "unavailable"
            (readers[id]?.failures ?: 0) >= FAILING -> "failing"
            else -> null
        }
    }

    /**
     * Reads [id]'s address books from now on, if its provider's are known ([CardDavPlace]). [password] is asked at each
     * reading (null: none now); [wait]: not now, as the mail's own sign-in was turned down with the same password.
     * [changed] is told when [problem] is another. [waitForKeyring]: waited in when the keyring doesn't give the password, which is no failure.
     */
    fun start(id: String, email: String, settings: ImapSettings?, password: () -> String?, wait: () -> Boolean = { false }, changed: () -> Unit = {}, waitForKeyring: (stop: () -> Boolean) -> Unit = {}) {
        start(id, CardDavContacts(CardDavPlace.of(settings) ?: return, email, password, http), wait, changed, waitForKeyring)
    }

    /** Reads [id]'s people from [contacts] from now on, as above. */
    fun start(id: String, contacts: AccountContacts, wait: () -> Boolean = { false }, changed: () -> Unit = {}, waitForKeyring: (stop: () -> Boolean) -> Unit = {}) {
        val reader = Reader(id, contacts, wait, changed, waitForKeyring)
        synchronized(lock) { readers.put(id, reader) }?.stop()
        reader.thread.start()
    }

    /** No more reading for [id]; what was read stays. */
    fun stop(id: String) {
        synchronized(lock) { readers.remove(id) }?.stop()
    }

    /** [id] was signed in to again: what the provider turned down before may be taken now. [start] it after. Never throws: the mail's sign-in goes on. */
    fun signedIn(id: String) {
        stop(id)
        synchronized(lock) {
            val kept = account(id).kept
            if (kept.refused) tryToKeep(id, kept.copy(refused = false))
        }
    }

    /** [id]'s sign-in is without the permission its contacts need: no more reading, and none of its people, until it is given ([signedIn]). Never throws. */
    fun notAllowed(id: String) {
        stop(id)
        synchronized(lock) {
            if (account(id).kept != NOT_ALLOWED) tryToKeep(id, NOT_ALLOWED)
            runCatching { photos.forget(id) }
        }
        tellPhotos()
    }

    /** [id] signed out of, or its people no longer wanted: none of them, here or on disk, from now on. */
    fun forget(id: String) {
        stop(id)
        synchronized(lock) {
            // Not read again from a file that can't be removed.
            accounts[id] = Account(Kept())
            val file = file(id)
            Files.deleteIfExists(file)
            // And what a write cut off by the computer stopping left of them ([OwnerOnly.write]).
            if (Files.isDirectory(folder)) Files.newDirectoryStream(folder, ".${file.fileName.toString().substringBefore('.')}-*.tmp").use { it.forEach(Files::deleteIfExists) }
            // After the people: photos that can't be removed don't keep them on disk.
            photos.forget(id)
        }
    }

    /** By a hash of the account's id, so the folder's names say nothing of whose they are. */
    private fun file(id: String): Path = folder.resolve(hashOf(id) + ".json")

    /** Under [lock]. A file that can't be read is as none: it is all read again. */
    private fun account(id: String): Account = accounts.getOrPut(id) {
        val f = file(id)
        Account(if (Files.isRegularFile(f)) runCatching { json.readValue<Kept>(f.toFile()) }.getOrElse { Kept() } else Kept())
    }

    /** Under [lock]. */
    private fun keep(id: String, kept: Kept) {
        val before = account(id)
        val now = before.with(kept)
        accounts[id] = now
        photosUntold += photosChanged(photosOf(before.people()), photosOf(now.people()))
        OwnerOnly.dir(folder)
        OwnerOnly.write(file(id), json.writeValueAsBytes(kept))
    }

    /** [keep], whatever happens to the file: what is in memory counts. */
    private fun tryToKeep(id: String, kept: Kept) {
        runCatching { keep(id, kept) }.onFailure { log("An account's contacts couldn't be kept (${it.javaClass.simpleName})") }
    }

    private inner class Reader(private val id: String, private val contacts: AccountContacts, private val wait: () -> Boolean, private val changed: () -> Unit, private val waitForKeyring: (stop: () -> Boolean) -> Unit) {
        @Volatile private var stopped = false
        @Volatile var failures = 0
            private set
        private var savedAt = 0L

        val thread: Thread = Thread.ofPlatform().daemon().name("contacts").priority(Thread.MIN_PRIORITY).unstarted {
            try {
                startAfter { stopped }
                while (!stopped) Thread.sleep(round())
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
            val before = problem(id)
            var read: Map<String, KeptBook>? = null
            val next = try {
                val kept = synchronized(lock) { account(id).kept }
                if (!kept.refused && !wait()) {
                    save(contacts.read(kept.books, stop = { stopped }, save = { read = it; savePart(it) }, photos = keeper))
                    keepNamedPhotos()
                }
                failures = 0
                every
            } catch (e: InterruptedException) {
                throw e
            } catch (_: KeyringNotOpenException) {
                waitForKeyring { stopped }
                0
            } catch (e: ContactsException) {
                val refused = e.kind == ContactsException.Kind.REFUSED
                val unavailable = e.kind == ContactsException.Kind.UNAVAILABLE
                if (unavailable) failures = 0 else failures++
                // Once, however often it is looked at again.
                if (!unavailable || before != "unavailable") log("An account's contacts at ${contacts.name} couldn't be read: ${e.message}")
                // What was read until then, as it wasn't saved each time. Going on where the folder can't be written to.
                runCatching { save(if (refused && contacts.ownPermission) emptyMap() else read, refused, unavailable || !refused && before == "unavailable") }.onFailure { log("An account's contacts couldn't be kept (${it.javaClass.simpleName})") }
                if (refused && contacts.ownPermission) keepNamedPhotos()
                if (unavailable) unavailableWait else waiting(if (e.kind == ContactsException.Kind.UNREACHABLE) LONGEST_OFFLINE else LONGEST_WAIT, e.retryAfterMillis ?: 0)
            } catch (e: Exception) {
                if (stopped) throw InterruptedException()
                failures++
                // Only its kind: its message may hold what was being read.
                log("An account's contacts at ${contacts.name} couldn't be read (${e.javaClass.simpleName})")
                waiting(LONGEST_WAIT, 0)
            }
            if (!stopped && problem(id) != before) changed()
            return next
        }

        private fun waiting(most: Long, asked: Long) = maxOf(asked, minOf(most, firstWait shl minOf(failures - 1, 12)))

        /** Where this reading keeps photos: written only while it is still the account's reading, so none comes back after [forget]. */
        private val keeper = photos.keeper(id) { write -> synchronized(lock) { if (readers[id] === this) write() } }

        /** Only the photos the cards kept name stay: a reading is over. */
        private fun keepNamedPhotos() = synchronized(lock) {
            if (readers[id] !== this) return@synchronized
            val named = account(id).kept.books.values.flatMap { it.cards.values }.mapNotNullTo(HashSet()) { it.card?.photo }
            runCatching { photos.keepOnly(id, named) }.onFailure { log("An account's contacts' photos couldn't be tidied (${it.javaClass.simpleName})") }
        }

        /** Some of a first reading: kept now and then, as each time writes the whole file. */
        private fun savePart(books: Map<String, KeptBook>) {
            if (System.nanoTime() - savedAt < SAVE_EVERY_NANOS && savedAt != 0L) return
            save(books)
            savedAt = System.nanoTime()
        }

        private fun save(books: Map<String, KeptBook>?, refused: Boolean = false, unavailable: Boolean = false) = try {
            synchronized(lock) {
                // Signed out of, or in again, meanwhile: what this one read is no longer wanted.
                if (readers[id] !== this) return@synchronized
                val kept = account(id).kept
                val now = Kept(refused, books ?: kept.books, unavailable)
                if (now != kept) keep(id, now)
            }
        } finally {
            // Though the file couldn't be written: what is in memory counts.
            tellPhotos()
        }
    }

    companion object {
        /** An account's id as its files are named, so the folder's names say nothing of whose they are. */
        internal fun hashOf(id: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.toByteArray())).take(32)

        /** Failed this many times in a row, Settings says so: a laptop opened on a train is no news. */
        const val FAILING = 3
        private val NOT_ALLOWED = Kept(refused = true)
        private const val LONGEST_WAIT = 24 * 60 * 60_000L
        private const val LONGEST_OFFLINE = 60 * 60_000L
        private const val SAVE_EVERY_NANOS = 10_000_000_000
    }
}
