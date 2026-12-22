package org.liberationdata.mail.contacts

import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.store.Changes
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.MailStore.Heard
import org.liberationdata.mail.store.MailStore.WrittenTo
import org.liberationdata.mail.store.MessageNode
import org.liberationdata.mail.store.People
import java.util.concurrent.ConcurrentHashMap

/**
 * The people in the mail itself: those it was written to (To and Cc of what was sent), and those it came from. Not who is
 * only in Quiet or Spam, nor what no one reads ([Automated]), unless they were written to.
 *
 * An account's people are read once, from those the store keeps counted by address as mail is stored
 * ([MailStore.correspondents], #360; before a store from an older Mail has them, from every message, which took 9 s at
 * 300,000 messages), and kept in memory. What comes after is added as it is asked for, from the threads that changed;
 * that misses a message deleted, or old mail a sync brings, so they are read again behind the answers, [rereadAfter] ms
 * after the last time at the soonest. An account not asked for any more (signed out) is let go of.
 */
class MailContacts(
    private val store: MailStore,
    private val rereadAfter: Long = 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
) : ContactSource, AutoCloseable {
    private val mailboxes = ConcurrentHashMap<String, Mailbox>()
    @Volatile private var joined: Pair<List<List<Contact>>, List<Contact>>? = null

    private val listening = store.changes.listen { kind, threads ->
        if (kind == Changes.Kind.MAIL) for (t in threads) Ids.accountOf(t)?.let(mailboxes::get)?.changed(t)
    }

    override fun close() = listening.close()

    override fun people(accounts: Set<String>): List<Contact> {
        mailboxes.keys.retainAll(accounts)
        val lists = accounts.map { mailboxes.computeIfAbsent(it, ::Mailbox).people() }
        joined?.let { (of, all) -> if (of.size == lists.size && of.indices.all { of[it] === lists[it] }) return all }
        return ownNames(lists.flatten()).also { joined = lists to it }
    }

    /** [people], each by how they sign themselves where any of their mail says, not by what others call them, however lately. */
    private fun ownNames(people: List<Contact>): List<Contact> {
        val signed = HashSet<String>()
        for (c in people) if (c.heard > 0 && c.names.isNotEmpty()) signed += c.addresses
        return people.map { if (it.heard == 0 && it.names.isNotEmpty() && it.addresses.first() in signed) it.copy(names = emptyList()) else it }
    }

    private class Reading(val people: List<Contact>, /** The time of the newest message in it. */ val through: Long, val at: Long)

    private inner class Mailbox(private val account: String) {
        private var whole: Reading? = null
        private var reading = false
        /** Messages newer than [whole], by thread. */
        private val since = HashMap<String, List<MessageNode>>()
        private var people: List<Contact> = emptyList()

        /** Threads changed and not looked at since: told by the thread that wrote them, which never waits here. */
        private val changed: MutableSet<String> = ConcurrentHashMap.newKeySet()
        @Volatile private var stale = false

        fun changed(thread: String) {
            stale = true
            if (changed.size < MOST_CHANGED) changed += thread
        }

        @Synchronized
        fun people(): List<Contact> {
            val held = whole
            if (held == null) take(read())
            else if (stale && !reading && clock() - held.at >= rereadAfter) {
                reading = true
                Thread.ofPlatform().daemon().name("people").priority(Thread.MIN_PRIORITY).start {
                    val again = runCatching { read() }.getOrNull()
                    synchronized(this) {
                        reading = false
                        if (again != null) take(again) else stale = true
                    }
                }
            }
            lookAtChanged()
            return people
        }

        private fun read(): Reading {
            val at = clock()
            stale = false
            val (heard, written) = store.correspondents(account)
            // Mail dated ahead doesn't hide what comes next.
            val through = minOf(at, maxOf(heard.maxOfOrNull { it.last } ?: 0, written.maxOfOrNull { it.last } ?: 0))
            return Reading(contactsOf(heard, written), through, at)
        }

        private fun take(r: Reading) {
            whole = r
            for ((t, messages) in since.toMap()) newer(t, messages)
            people = r.people + newPeople()
        }

        private fun lookAtChanged() {
            val ids = changed.toList()
            if (ids.isEmpty()) return
            changed.removeAll(ids.toSet())
            val messages = store.messagesOf(ids).groupBy { it.threadId }
            for (t in ids) newer(t, messages[t].orEmpty())
            people = whole!!.people + newPeople()
        }

        private fun newer(thread: String, messages: List<MessageNode>) {
            val some = messages.filter { (it.at ?: 0) > whole!!.through }
            if (some.isEmpty()) since.remove(thread) else since[thread] = some
        }

        private fun newPeople(): List<Contact> {
            val messages = since.values.flatten()
            if (messages.isEmpty()) return emptyList()
            val heard = messages.mapNotNull { m -> m.fromEmail?.let { Heard(it, m.fromName, m.labelIds.orEmpty(), 1, m.at ?: 0) } }
            val sent = messages.filter { MailStore.isSent(it.labelIds.orEmpty()) }.flatMap { m -> (m.toEmails.orEmpty() + m.ccEmails.orEmpty()).distinct().map { it to (m.at ?: 0) } }
            val names = store.people(sent.mapTo(HashSet()) { it.first })
            return contactsOf(heard, sent.map { (email, at) -> WrittenTo(email, names[email]?.name, 1, at) })
        }
    }

    internal companion object {
        /** More than this between two questions is a first sync: the whole is read again instead. */
        private const val MOST_CHANGED = 500
        /** The names one address is found by: an older one too, after a change of name. */
        private const val NAMES = 3

        fun contactsOf(heard: List<Heard>, written: List<WrittenTo>): List<Contact> {
            val from = heard.filter { People.heardCounts(it.labels) }.groupBy { it.email }
            val to = written.groupBy { it.email }
            return (from.keys + to.keys).filter { (it in to || !Automated.address(it)) && usable(it) }.map { email ->
                val h = from[email].orEmpty()
                val w = to[email].orEmpty()
                Contact(
                    // As they sign themselves, the latest first; else as the address was last written by anyone.
                    names = h.sortedByDescending { it.last }.mapNotNull { it.name }.distinct().take(NAMES).ifEmpty { listOfNotNull(w.firstOrNull()?.name) },
                    addresses = listOf(email),
                    written = w.sumOf { it.count },
                    heard = h.sumOf { it.count },
                    last = if (w.isEmpty()) h.maxOf { it.last } else w.maxOf { it.last },
                )
            }
        }
    }
}

/** Addresses no one reads, or that stand for a whole list: by how they are written, the same as the app's (src/people.ts). */
object Automated {
    private val LOCAL = listOf(
        Regex("""(^|[-_.+])(no|not|do[-_.]?not|dont|never)[-_.]?(reply|respond)"""),
        Regex("""^(bounces?|mailer-daemon|postmaster|majordomo|listserv|notifications?|unsubscribe)([-_.+]|$)"""),
        Regex("""^(owner-|reply\+)|-(bounces?|request|owner|unsubscribe|subscribe)(\+|$)|="""),
    )
    private val DOMAIN = Regex("""^(lists?|bounces?|groups)\.|(^|\.)googlegroups\.com$""")

    fun address(email: String): Boolean {
        val local = email.substringBeforeLast('@')
        return LOCAL.any { it.containsMatchIn(local) } || DOMAIN.containsMatchIn(email.substringAfterLast('@'))
    }
}
