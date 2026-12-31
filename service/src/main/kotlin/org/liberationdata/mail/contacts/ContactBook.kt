package org.liberationdata.mail.contacts

import com.fasterxml.jackson.annotation.JsonInclude
import org.liberationdata.mail.imap.SmtpAddress
import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln

/*
 * Who someone may write to, as Compose suggests them (#152): every place contacts are kept is a [ContactSource], and
 * [ContactBook] shows them as one, merged by address. The mail itself is the first ([MailContacts]).
 */

/** A place contacts are kept. */
interface ContactSource {
    /**
     * Everyone it knows for [accounts], from memory: asked at each letter typed. The same list while nothing has changed
     * in it, as the book keeps what it made of it. Someone may be in it more than once, and is then counted together.
     */
    fun people(accounts: Set<String>): List<Contact>

    /** Whose photo it keeps, for [accounts]: their address to its hash, the first's where several share an address. */
    fun photos(accounts: Set<String>): Map<String, String> = emptyMap()

    /** The photo kept as [hash], when it is of one of [accounts]' people (or of everyone's, this computer's). */
    fun photo(hash: String, accounts: Set<String>): ByteArray? = null

    /** Has [told] given the addresses whose photo came, went or changed, as the books are read: never under a lock of the source's. */
    fun photosChanged(told: (Set<String>) -> Unit) = Unit
}

/** The addresses whose photo isn't the same in [before] and [now] ([photosOf]). */
internal fun photosChanged(before: Map<String, String>, now: Map<String, String>): Set<String> =
    (before.keys + now.keys).filterTo(HashSet()) { before[it] != now[it] }

/** [people]'s photos by address: the first who has one, where several share an address. */
internal fun photosOf(people: List<Contact>): Map<String, String> {
    val by = HashMap<String, String>()
    for (c in people) if (c.saved && c.photo != null) for (a in c.addresses) by.putIfAbsent(a, c.photo)
    return by
}

/**
 * Someone a source knows. [names]: what they are called, the best first; none: not known. [addresses] in lower case.
 * [written], [heard]: how many messages went to them and came from them, 0 where a source can't say; [last]: when one
 * last went to them or, with none, came (epoch millis). [saved]: in an address book, where the person gave them their
 * name; [aliases]: other words they are found by there, beside a name, and aren't called (a nickname, where they work).
 * [photo]: their photo there, by its hash ([KeptPhotos]).
 */
data class Contact(
    val names: List<String>,
    val addresses: List<String>,
    val written: Int = 0,
    val heard: Int = 0,
    val last: Long? = null,
    val aliases: List<String> = emptyList(),
    val saved: Boolean = false,
    val photo: String? = null,
)

/**
 * Someone to write to: their name, if known, and one address. [saved]: the name is from the person's own address book,
 * so it needs no guarding against. [foundBy]: what of theirs was typed, where the name shown isn't it; [foundBySaved]:
 * that is from the address book too, and not a name their mail gave them. [photo]: theirs in the address book, by hash.
 */
data class Suggestion(
    val name: String?,
    val email: String,
    val saved: Boolean = false,
    val foundBy: String? = null,
    val foundBySaved: Boolean = false,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val photo: String? = null,
)

/** Someone in the person's address book, as they are called there, with [also] what else they are found by, all of their addresses, and their [photo] there (by hash). */
data class SavedPerson(val name: String, val also: List<String>, val addresses: List<String>, @get:JsonInclude(JsonInclude.Include.NON_NULL) val photo: String? = null)

/** [sources], as one: where two know an address, the first's names come first and what they know of it adds up. */
class ContactBook(private val sources: List<ContactSource>) {
    /** An address, with [of], all that the sources know of it. */
    private class Entry(val email: String, val of: List<Contact>) {
        /** Their name in an address book: the one shown, but where another there has the address too and was typed. */
        val saved = of.firstOrNull { it.saved && it.names.isNotEmpty() }?.names?.first()
        /** Their photo there, the first's who has one. */
        val photo = of.firstOrNull { it.saved && it.photo != null }?.photo
        val names = (listOfNotNull(saved) + of.flatMap { it.names }).distinct()
        val aliases = of.flatMap { it.aliases }.distinct()
        val written = of.sumOf { it.written }
        val heard = of.sumOf { it.heard }
        val last = of.filter { it.written > 0 }.ifEmpty { of }.mapNotNull { it.last }.maxOrNull()
        val address = Folded.address(email)
        val called = (names + aliases).map { Folded.name(it) }

        /** The name shown for what was typed: the first that holds it, with the address; null: none does. */
        fun suggestion(words: List<String>): Suggestion? {
            val left = words.filterNot(address::holds)
            if (left.isEmpty()) return Suggestion(names.firstOrNull(), email, saved != null, photo = photo)
            val i = called.indexOfFirst { name -> left.all(name::holds) }
            if (i < 0) return null
            val found = (names + aliases)[i]
            if (saved == null) return Suggestion(found, email, photo = photo)
            // Two in the address book may share an address (a family's): the one who was typed, not the other.
            val whose = of.firstOrNull { it.saved && it.names.isNotEmpty() && (found in it.names || found in it.aliases) }
            val name = whose?.names?.first() ?: saved
            val face = if (whose != null) whose.photo else photo
            return if (found == name) Suggestion(name, email, true, photo = face) else Suggestion(name, email, true, found, foundBySaved = whose != null, photo = face)
        }

        /** Written to, or in an address book: above those only heard from. */
        val known = written > 0 || of.any { it.saved }

        /** Often and lately above rarely and long ago: how many messages, worth half at three months, a fifth at a year. */
        fun often(now: Long): Double {
            val days = ((now - (last ?: 0)).coerceAtLeast(0)) / 86_400_000.0
            return ln(1.0 + if (written > 0) written else heard) / (1 + days / 90)
        }

        /** [often], someone in an address book worth [SAVED] at least; what only came from them counts for no more than that. */
        fun worth(now: Long): Double = if (!known) often(now) else maxOf(if (written > 0) often(now) else 0.0, if (of.any { it.saved }) SAVED else 0.0)
    }

    private class Found(val known: Boolean, val worth: Double, val often: Double, val who: Suggestion)

    private class Made(val of: List<List<Contact>>, val entries: Map<String, Entry>)

    @Volatile private var made: Made? = null

    /** Everyone by address as compared ([SmtpAddress.compared]), made again only once a source has another list. One written both ways is one, shown with the letters of its domain. */
    private fun entries(accounts: Set<String>): Map<String, Entry> {
        val lists = sources.map { it.people(accounts) }
        made?.takeIf { m -> m.of.size == lists.size && m.of.indices.all { m.of[it] === lists[it] } }?.let { return it.entries }
        val byAddress = HashMap<String, MutableList<Contact>>()
        val lettered = HashMap<String, String>()
        for (people in lists) for (c in people.sortedByDescending { it.last ?: 0 }) for (a in c.addresses) {
            val key = SmtpAddress.compared(a)
            if (key != a) lettered[key] = a
            // Both ways on one card: they are counted once.
            byAddress.getOrPut(key) { ArrayList(1) }.let { if (it.lastOrNull() !== c) it += c }
        }
        // Most are as they were after one new message: folding everyone's names again would hold up a letter typed.
        val before = made?.entries.orEmpty()
        val entries = byAddress.mapValues { (key, all) ->
            val email = lettered[key] ?: key
            before[key]?.takeIf { e -> e.email == email && e.of.size == all.size && all.indices.all { e.of[it] === all[it] } } ?: Entry(email, all)
        }
        made = Made(lists, entries)
        return entries
    }

    /**
     * The best [limit] people of [accounts] for what was typed: each word of it starts a word of their name, their address
     * or its domain. Those written to or in an address book come before those only heard from, and being in an address
     * book is worth one message written three months ago. [own] addresses only when no one else matches, and
     * none of [not] (those in the field already).
     */
    fun suggest(typed: String, accounts: Set<String>, own: Set<String>, not: Set<String> = emptySet(), limit: Int = LIMIT, now: Long = System.currentTimeMillis()): List<Suggestion> {
        val words = Folded.words(typed)
        if (words.isEmpty()) return emptyList()
        val entries = entries(accounts)
        val there = not.mapTo(HashSet(), SmtpAddress::compared)
        val left = own.mapTo(HashSet(there), SmtpAddress::compared)
        val found = entries.entries.asSequence().filter { it.key !in left }.map { it.value }.mapNotNull { e -> e.suggestion(words)?.let { Found(e.known, e.worth(now), e.often(now), it) } }
            .sortedWith(compareByDescending<Found> { it.known }.thenByDescending { it.worth }.thenByDescending { it.often }.thenBy { it.who.email })
            .take(limit).map { it.who }.toList()
        return found.ifEmpty { own.sorted().distinctBy(SmtpAddress::compared).filter { SmtpAddress.compared(it) !in there }.mapNotNull { mine ->
            val key = SmtpAddress.compared(mine)
            // With the letters of one's own account, where what is known of it has it only as DNS does.
            (entries[key]?.takeIf { mine == key } ?: Entry(mine, entries[key]?.of.orEmpty())).suggestion(words)
        }.take(limit) }
    }

    /** Everyone in an address book of [accounts] who has a name and an address there, each card once however many books hold it (#499). */
    fun saved(accounts: Set<String>): List<SavedPerson> =
        sources.flatMap { it.people(accounts) }.filter { it.saved && it.names.isNotEmpty() && it.addresses.isNotEmpty() }
            .map { SavedPerson(it.names.first(), (it.names.drop(1) + it.aliases).distinct(), it.addresses, it.photo) }.distinct()

    /**
     * The photos in the address books of [accounts] (this computer's among them) by address, the first source's where
     * two have one: for the mail from them that proves it is ([org.liberationdata.mail.api.ApiServer]). The mail itself
     * has none, and isn't read for this.
     */
    fun photos(accounts: Set<String>): Map<String, String> {
        val each = sources.map { it.photos(accounts) }.filter { it.isNotEmpty() }
        return if (each.size <= 1) each.firstOrNull().orEmpty() else HashMap<String, String>().also { all -> each.forEach { m -> m.forEach(all::putIfAbsent) } }
    }

    /** The photo kept as [hash], when it is one of [accounts]' people's (or this computer's). */
    fun photo(hash: String, accounts: Set<String>): ByteArray? = sources.firstNotNullOfOrNull { it.photo(hash, accounts) }

    companion object {
        /** As many as are read at a glance. */
        const val LIMIT = 6
        /** Being in an address book: one message written three months ago. */
        private val SAVED = ln(2.0) / 2
    }
}

/**
 * Text as it is looked through: no case, no accents. The app's own (src/people.ts) folds the same way, to mark what was
 * typed. [end]: where nothing more starts a word, as an address's ".com" doesn't: it would match everyone.
 */
internal class Folded private constructor(private val text: String, private val end: Int) {
    /** Whether [word] starts a word of it. */
    fun holds(word: String): Boolean {
        var i = text.indexOf(word)
        while (i in 0 until end) {
            if (i == 0 || !text[i - 1].isLetterOrDigit() || !word[0].isLetterOrDigit()) return true
            i = text.indexOf(word, i + 1)
        }
        return false
    }

    companion object {
        private val MARKS = Regex("""\p{M}+""")
        /** Letters Unicode doesn't take apart. */
        private val LETTERS = mapOf('ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'ł' to "l", 'đ' to "d", 'ð' to "d", 'þ' to "th", 'ı' to "i", 'ς' to "σ")
        /** A country's own "com" and the like, part of the ending: example.co.uk. */
        private val SECOND = setOf("ac", "co", "com", "edu", "gov", "net", "or", "org")

        fun fold(s: String): String {
            if (s.all { it.code < 128 }) return s.lowercase(Locale.ROOT)
            val plain = Normalizer.normalize(Normalizer.normalize(s, Normalizer.Form.NFKD).replace(MARKS, "").lowercase(Locale.ROOT), Normalizer.Form.NFD).replace(MARKS, "")
            return buildString { for (c in plain) append(LETTERS[c] ?: c) }
        }

        fun name(s: String) = fold(s).let { Folded(it, it.length) }

        fun address(email: String): Folded {
            val text = fold(email)
            val labels = text.substringAfterLast('@').split('.')
            val ending = if (labels.size > 2 && labels.last().length == 2 && labels[labels.size - 2] in SECOND) 2 else 1
            return Folded(text, text.length - if (labels.size > ending) labels.takeLast(ending).sumOf { it.length + 1 } - 1 else 0)
        }

        /** What was typed, as words to look for: each with a letter or digit in it. */
        fun words(typed: String): List<String> = fold(typed.take(200)).split(Regex("""(?U)\s+""")).filter { w -> w.any(Char::isLetterOrDigit) }.take(8)
    }
}
