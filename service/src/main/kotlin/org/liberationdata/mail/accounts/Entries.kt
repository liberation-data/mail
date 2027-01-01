package org.liberationdata.mail.accounts

import com.github.javakeyring.Keyring
import com.github.javakeyring.PasswordAccessException

/** A keyring's entries by name, as [KeyringSecrets] uses them where there is no Secret Service. */
internal interface Entries {
    /** Null where there is none, or the keyring doesn't give it. */
    fun get(name: String): String?
    /** Throws [PasswordAccessException] if it isn't kept. */
    fun set(name: String, value: String)
    /** False where the keyring says there is none, or refuses and doesn't say which. Throws [PasswordAccessException] where it is seen to refuse, or to have it still. */
    fun delete(name: String): Boolean
}

/**
 * java-keyring's, under [service]. It throws the same for an entry that isn't there and one it couldn't delete; on a [mac]
 * its words differ, so one the Keychain refuses isn't taken for gone (#843). Words it doesn't know count as a refusal.
 */
internal class LibraryEntries(private val keyring: Keyring, private val service: String, private val mac: Boolean = System.getProperty("os.name").startsWith("Mac")) : Entries {
    override fun get(name: String): String? = try {
        keyring.getPassword(service, name)
    } catch (_: PasswordAccessException) {
        null
    }

    override fun set(name: String, value: String) = keyring.setPassword(service, name, value)

    override fun delete(name: String): Boolean = try {
        keyring.deletePassword(service, name)
        true
    } catch (e: PasswordAccessException) {
        if (mac && NONE !in e.message.orEmpty()) throw e
        false
    }

    private companion object {
        /** In what java-keyring (ModernOsxKeychainBackend) says where there is no entry. */
        const val NONE = "No stored credentials match"
    }
}

/**
 * [of], whose entries hold at most [maxBytes] (Credential Manager's, on Windows), keeping longer values too (#237): a Microsoft
 * work account's sign-in can be longer. One that fits is an entry by its name, as ever. A longer one is cut into parts, each an entry
 * of its own (`name#a1`, `name#a2`, …), and the entry by its name says which and how many ([head]).
 *
 * Several entries can't be written at once, and Mail may stop between two. So a new value's parts go beside those of the
 * one there, under the other letter; writing the entry by its name is then the one step that changes over, and the old parts go
 * after it. Stopped before that step the value is the old one, after it the new one, never a mix. Parts left over by a
 * stop are written over, or go with the sign-in ([delete] looks for all there can be).
 *
 * A keyring that can't give an entry says the same as one that has none. The entry by its name not given, then, the letter
 * without parts is taken. Only where the old parts aren't given either, or both letters have some, and that same write then
 * fails, may the one before be lost: the person signs in again.
 */
internal class LongEntries(private val of: Entries, private val maxBytes: Int) : Entries {
    @Synchronized override fun get(name: String): String? {
        val kept = of.get(name) ?: return null
        val (set, count) = partsOf(kept) ?: return kept
        // One missing (removed by hand, say): no sign-in, so it is asked for again.
        return (1..count).map { of.get(part(name, set, it)) ?: return null }.joinToString("")
    }

    @Synchronized override fun set(name: String, value: String) {
        val kept = of.get(name)
        val before = kept?.let(::partsOf)
        val parts = cut(value, maxBytes)
        // A value that reads as a head (a password can be anything) is kept in a part, where it isn't taken for one.
        if (parts.size == 1 && partsOf(value) == null) of.set(name, value) else {
            // No entry given may be one that couldn't be read: parts that are there may be its own.
            val set = if (kept != null) SETS.first { it != before?.first }
            else SETS.firstOrNull { s -> (1..MOST).all { of.get(part(name, s, it)) == null } } ?: SETS.first()
            var written = 0
            try {
                parts.forEachIndexed { i, p ->
                    of.set(part(name, set, i + 1), p)
                    written++
                }
                of.set(name, head(set, parts.size))
            } catch (e: PasswordAccessException) {
                // What was kept is as it was. Only what was written here goes: any other part may be of one that couldn't be read.
                runCatching { remove(name, set, written) }
                throw e
            }
        }
        // It is kept: old parts that don't go now do with the sign-in.
        before?.let { (set, count) -> runCatching { remove(name, set, count) } }
    }

    /** The parts first, while the entry by its name still says there is a sign-in to remove: cut short, it is tried again. */
    @Synchronized override fun delete(name: String): Boolean {
        for (set in SETS) remove(name, set, MOST)
        val there = of.delete(name)
        if (of.get(name) != null) throw PasswordAccessException("The entry wasn't deleted")
        return there
    }

    private fun remove(name: String, set: Char, count: Int) = (1..count).map { part(name, set, it) }.forEach {
        of.delete(it)
        if (of.get(it) != null) throw PasswordAccessException("A part of the entry wasn't deleted")
    }

    companion object {
        /** Parts at most: far more than any sign-in needs, and few enough to look for each of them. */
        const val MOST = 8
        private const val SETS = "ab"
        private val HEAD = Regex("Liberation Mail keeps this in parts: ([$SETS]) ([1-$MOST])")

        private fun head(set: Char, count: Int) = "Liberation Mail keeps this in parts: $set $count"
        private fun partsOf(kept: String): Pair<Char, Int>? = HEAD.matchEntire(kept)?.destructured?.let { (set, count) -> set.single() to count.toInt() }
        private fun part(name: String, set: Char, n: Int) = "$name#$set$n"

        /** [value] in parts of [maxBytes] at most as UTF-16, never between the two halves of one character: each is written by itself, and half of one isn't. */
        fun cut(value: String, maxBytes: Int): List<String> {
            val parts = mutableListOf<String>()
            var from = 0
            do {
                var to = minOf(from + maxBytes / 2, value.length)
                if (to < value.length && value[to - 1].isHighSurrogate() && value[to].isLowSurrogate()) to--
                parts += value.substring(from, to)
                from = to
            } while (from < value.length)
            return parts
        }
    }
}
