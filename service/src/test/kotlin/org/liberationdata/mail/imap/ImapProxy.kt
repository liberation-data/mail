package org.liberationdata.mail.imap

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** A TCP relay in front of GreenMail that the test can cut, as a network or a server dropping the connection would. */
internal class ImapProxy(private val target: Int, @Volatile var refuse: Boolean = false, private val dropAfterMillis: Long = 0) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port = server.localPort
    val accepted = AtomicInteger()
    private val sockets = Any()
    /** Mail's end of each, and the server's. */
    private val pairs = mutableListOf<Pair<Socket, Socket>>()

    init {
        Thread({
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                accepted.incrementAndGet()
                if (refuse) { client.close(); continue }
                val upstream = Socket("127.0.0.1", target)
                synchronized(sockets) { pairs += client to upstream }
                pipe(client, upstream)
                pipe(upstream, client)
                if (dropAfterMillis > 0) Thread({ Thread.sleep(dropAfterMillis); runCatching(client::close); runCatching(upstream::close) }, "proxy drop").apply { isDaemon = true }.start()
            }
        }, "proxy").apply { isDaemon = true }.start()
    }

    /** Set: bytes are read and dropped both ways, nothing closed, as a connection lost without a reset. */
    @Volatile private var frozen = false

    fun freeze() { frozen = true }

    /** [freeze] for the connections there are now; new ones work. */
    fun freezeThese() = synchronized(sockets) { pairs.forEach { (client, upstream) -> silent += client; silent += upstream } }
    private val silent = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    /**
     * A command whose next answer never comes ("APPEND", "EXPUNGE"): the server does what it asks, and the connection is dropped as
     * it says so. Null again then.
     */
    @Volatile var losesAnswerTo: String? = null
    /** The tag of that command. */
    @Volatile private var lost: String? = null

    /**
     * Set: the next APPEND's connection takes a little of the message and then reads nothing more, without a reset, until this is
     * counted down: what was on its way comes then. Null again once it has stopped.
     */
    @Volatile var stallsAppend: java.util.concurrent.CountDownLatch? = null

    private fun pipe(from: Socket, to: Socket) = Thread({
        runCatching {
            val buf = ByteArray(8192)
            val input = from.getInputStream()
            val out = to.getOutputStream()
            var appended = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (from === appending) appended += n
                if (appended > 50_000) stallsAppend?.let { stallsAppend = null; it.await() }
                // The command, not the server's "… OK [APPENDUID …] APPEND completed".
                if (Regex("^\\S+ APPEND ").containsMatchIn(String(buf, 0, minOf(n, 40), Charsets.US_ASCII))) { appending = from; onAppend() }
                if (" SELECT " in String(buf, 0, minOf(n, 40), Charsets.US_ASCII)) onSelect()
                val text = String(buf, 0, n, Charsets.US_ASCII)
                losesAnswerTo?.let { what -> Regex("(?m)^(\\S+) (UID )?$what\\b").find(text)?.let { lost = it.groupValues[1]; losesAnswerTo = null } }
                if (lost?.let { "$it OK" in text } == true) {
                    lost = null
                    break
                }
                if (!frozen && from !in silent) { out.write(buf, 0, n); out.flush() }
            }
        }
        runCatching { from.close() }
        runCatching { to.close() }
    }, "proxy pipe").apply { isDaemon = true }.start()

    /** Every connection dropped, but [spare]; [bye]: said first, as a server that ends them itself does. */
    fun cut(bye: Boolean = false, spare: Socket? = null) = synchronized(sockets) {
        val (kept, gone) = pairs.partition { it.first === spare }
        for ((client, upstream) in gone) {
            if (bye) runCatching { client.getOutputStream().run { write("* BYE going away\r\n".toByteArray()); flush() } }
            // Its answers end; what it is still sent goes nowhere, so the BYE is read before any error.
            if (bye) runCatching(client::shutdownOutput) else runCatching(client::close)
            if (!bye) runCatching(upstream::close)
        }
        pairs.clear()
        pairs += kept
    }

    /** The newest connection dropped. */
    fun cutLast() = synchronized(sockets) { pairs.last().let { (client, upstream) -> runCatching(client::close); runCatching(upstream::close) } }

    /** How many connections are open now. */
    val live: Int get() = synchronized(sockets) { pairs.count { !it.first.isClosed } }

    /** Run as an APPEND comes, before the server has it. */
    @Volatile var onAppend: () -> Unit = {}

    /** As [onAppend], for a folder opened read-write. */
    @Volatile var onSelect: () -> Unit = {}

    /** The connection an APPEND came on last. */
    @Volatile var appending: Socket? = null
        private set

    override fun close() {
        server.close()
        cut()
    }
}
