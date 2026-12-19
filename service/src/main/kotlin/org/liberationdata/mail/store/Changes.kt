package org.liberationdata.mail.store

import java.util.concurrent.CopyOnWriteArrayList

/**
 * What changed in the store, for the UI's live updates (`GET /api/events`): the threads whose summary was worked out
 * again, once the transaction that changed them has committed. [Kind.MAIL] is mail arriving, going or relabelled
 * (sync); [Kind.CONTENT] is bodies and attachments filled in (the background fetch), which only matters to a window
 * that already has the thread. [Kind.ARRIVED] is new mail just arrived in the Inbox (sync's NewMail, which sees to what
 * counts), beside its [Kind.MAIL]: what the window's sound for new mail goes by.
 */
class Changes {
    enum class Kind { MAIL, CONTENT, ARRIVED }

    fun interface Listener {
        fun changed(kind: Kind, threads: Set<String>)
    }

    private val listeners = CopyOnWriteArrayList<Listener>()

    fun listen(l: Listener): AutoCloseable {
        listeners += l
        return AutoCloseable { listeners -= l }
    }

    fun publish(kind: Kind, threads: Set<String>) {
        if (threads.isEmpty()) return
        for (l in listeners) runCatching { l.changed(kind, threads) }
    }
}
