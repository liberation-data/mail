package org.liberationdata.mail.contacts

import org.liberationdata.mail.store.Drawn
import org.liberationdata.mail.store.OwnerOnly
import org.liberationdata.mail.store.Thumbnailer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/*
 * People's photos from their address books (#481): read with the cards, never as mail is opened, made safe
 * ([Thumbnailer.photo]: read as a picture and written again, small) before anything is kept, and kept by a hash of what
 * was kept, which is how the app asks for them (GET /api/pictures/<hash>). An account's are kept on disk beside its
 * people ([KeptPhotos]) and go with them; this computer's are held in memory only, as its people are ([PhotosInMemory]).
 */

/** A photo in a card, as the card gives it: its bytes, or where it is. */
sealed interface CardPhoto {
    class Inline(val bytes: ByteArray) : CardPhoto
    data class At(val uri: String) : CardPhoto
}

/** What came of keeping a photo. */
sealed interface PhotoKept {
    /** Kept, by this name (a hash of the JPEG kept). */
    data class As(val hash: String) : PhotoKept
    /** Not a picture that can be shown: as no photo. */
    data object None : PhotoKept
    /** No room to make it safe just now: to be tried again. */
    data object Later : PhotoKept
}

/** Where the photos of one account's people go as they are read. */
fun interface PhotoKeeper {
    /** [bytes] made safe and kept; a photo already kept is kept once. */
    fun keep(bytes: ByteArray): PhotoKept

    /** Whether the photo named [hash] is kept: one read before is used again without being fetched. */
    fun has(hash: String): Boolean = false

    companion object {
        /** Keeps none: a reader not asked for photos. */
        val NONE = PhotoKeeper { PhotoKept.None }
    }
}

/** The name a photo is kept and asked for by: SHA-256 of the JPEG kept, in hex. */
internal fun photoHash(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/** [PhotoKept] of what [make] made of [bytes]: the safe JPEG, given to [put] to keep. */
internal fun made(bytes: ByteArray, make: (ByteArray) -> Drawn<ByteArray>, put: (String, ByteArray) -> Unit): PhotoKept = when (val d = make(bytes)) {
    is Drawn.Made -> photoHash(d.value).also { put(it, d.value) }.let(PhotoKept::As)
    Drawn.None -> PhotoKept.None
    Drawn.Busy -> PhotoKept.Later
}

private val HASH = Regex("^[0-9a-f]{64}$")

/**
 * The photos of the accounts' people, on disk: `<folder>/<hash of the account's id>/<hash>.jpg`, readable only by the
 * user. [AddressBooks] keeps them with the people they are of: what a reading no longer names goes once it is over
 * ([keepOnly]), and all of an account's go with its people ([forget]).
 */
class KeptPhotos(private val folder: Path, private val make: (ByteArray) -> Drawn<ByteArray> = Thumbnailer::photo) {
    /**
     * [account]'s, to keep them in as they are read. Each is written by [guard], which writes it only while what is read
     * is still wanted, under the lock [forget] is called in, so none comes back after the account's photos have gone.
     */
    fun keeper(account: String, guard: (write: () -> Unit) -> Unit = { it() }): PhotoKeeper = object : PhotoKeeper {
        override fun keep(bytes: ByteArray): PhotoKept = made(bytes, make) { hash, jpeg ->
            guard {
                val file = file(account, hash)
                if (!Files.isRegularFile(file)) {
                    OwnerOnly.dir(folder)
                    OwnerOnly.dir(file.parent)
                    OwnerOnly.write(file, jpeg)
                }
            }
        }

        override fun has(hash: String) = HASH.matches(hash) && Files.isRegularFile(file(account, hash))
    }

    /** The photo [hash] of one of [accounts]' people, made safe again as it is read; null: none of theirs. */
    fun photo(hash: String, accounts: Collection<String>): ByteArray? {
        if (!HASH.matches(hash)) return null
        for (a in accounts) {
            val bytes = file(a, hash).takeIf(Files::isRegularFile)?.let { runCatching { Files.readAllBytes(it) }.getOrNull() } ?: continue
            // What is on disk is the user's, but it is drawn by the app: only what was kept, and only as it was.
            if (photoHash(bytes) == hash) return bytes
        }
        return null
    }

    /** Only [hashes] of [account]'s photos stay: a reading is over, and the rest are no one's now. */
    fun keepOnly(account: String, hashes: Set<String>) {
        val dir = dir(account)
        if (!Files.isDirectory(dir)) return
        Files.newDirectoryStream(dir).use { all -> all.filter { it.fileName.toString().removeSuffix(".jpg") !in hashes }.forEach(Files::deleteIfExists) }
    }

    /** All of [account]'s photos. */
    fun forget(account: String) {
        val dir = dir(account)
        if (!Files.isDirectory(dir)) return
        Files.newDirectoryStream(dir).use { all -> all.forEach(Files::deleteIfExists) }
        Files.deleteIfExists(dir)
    }

    private fun dir(account: String): Path = folder.resolve(AddressBooks.hashOf(account))
    private fun file(account: String, hash: String): Path = dir(account).resolve("$hash.jpg")
}

/**
 * This computer's people's photos, in memory only, as they are ([ComputerContacts]). A reading makes safe only the
 * photos it hasn't made before ([reading]), as the same are read every hour.
 */
class PhotosInMemory(private val make: (ByteArray) -> Drawn<ByteArray> = Thumbnailer::photo) {
    @Volatile private var kept: Map<String, ByteArray> = emptyMap()
    /** Each photo made before, by a hash of what it was made from, and what came of it. */
    @Volatile private var madeFrom: Map<String, PhotoKept> = emptyMap()

    /** One reading's: what it makes is held apart until [keep] takes it. */
    inner class Reading : PhotoKeeper {
        val photos = HashMap<String, ByteArray>()
        val from = HashMap<String, PhotoKept>()

        @Synchronized
        override fun keep(bytes: ByteArray): PhotoKept {
            val source = photoHash(bytes)
            val before = madeFrom[source]?.takeIf { it !is PhotoKept.As || kept.containsKey(it.hash) }
            val result = before ?: made(bytes, make) { hash, jpeg -> photos[hash] = jpeg }
            if (before is PhotoKept.As) photos[before.hash] = kept.getValue(before.hash)
            if (result != PhotoKept.Later) from[source] = result
            return result
        }
    }

    fun reading() = Reading()

    /** What [reading] made, those of [named] alone (one the cards don't name any more goes), with those held before that are named still. */
    @Synchronized
    fun keep(reading: Reading, named: Set<String>) {
        val now = HashMap<String, ByteArray>()
        for (hash in named) (reading.photos[hash] ?: kept[hash])?.let { now[hash] = it }
        kept = now
        madeFrom = reading.from.filterValues { it !is PhotoKept.As || it.hash in now }
    }

    fun photo(hash: String): ByteArray? = kept[hash]

    @Synchronized
    fun forget() {
        kept = emptyMap()
        madeFrom = emptyMap()
    }
}
