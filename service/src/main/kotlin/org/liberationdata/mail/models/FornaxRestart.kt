package org.liberationdata.mail.models

import java.time.Duration

/*
 * Restart Fornax4j (#752): when the shared server running is older than the one installed (too old for Mail, or just
 * older), Settings offers to restart it. Only on the person's yes: Mail stops it politely, as fornax-api's
 * SharedServer.stop does (POST /v1/shutdown, with the discovery token, to a server that has proved it holds it), then
 * starts the installed one through its usual start (ServerDiscovery's, with the launcher Fornax4j's install names), and
 * checks that the one now running is the one installed.
 *
 * A server from before POST /v1/shutdown (0.4.10 and older) can't be asked to stop. Mail never kills it: it says how to
 * stop it, by its process or its login service, and the person checks again.
 *
 * Spec gap (#752): F4J-001 says updates wait for work in flight (section 4), but a stop doesn't: POST /v1/shutdown waits
 * at most the server's --shutdown-seconds (10 s by default) for a load or a call under way, then ends it, and a download
 * under way stops. Mail can only say what is under way first ([Models.activity]). Wanted: POST /v1/shutdown taking
 * `{"when": "idle"}` (stop once nothing is in flight, new work refused meanwhile, with a deadline) and saying what it
 * waits for, or a restart route that does both halves, so the person's choice can be "Restart when it's done" as well
 * as "Restart now".
 */

/** A restart as Settings shows it, for GET and POST /api/models/restart. Never the server's token or address. */
data class RestartView(
    /** [NONE], [OFFERED], [STOPPING], [STARTING], [RESTARTED], [FAILED] or [STOP_YOURSELF]. */
    val state: String,
    /** The version running, as it was when the restart was offered or began. */
    val running: String? = null,
    /** The version installed, which a restart brings. */
    val installed: String? = null,
    /** Offered: what the server is doing now, where it says. */
    val loaded: List<String> = emptyList(),
    val downloading: List<String> = emptyList(),
    val working: Int? = null,
    /** Failed: at which step, [STOP] or [START], and whether one started that is still older ([OLD_AGAIN]). */
    val failed: String? = null,
    /** Stop it yourself: its process, by id and name, and the login service it runs under, where there is one. */
    val pid: Long? = null,
    val process: String? = null,
    val unit: String? = null,
) {
    companion object {
        const val NONE = "none"
        const val OFFERED = "offered"
        const val STOPPING = "stopping"
        const val STARTING = "starting"
        const val RESTARTED = "restarted"
        const val FAILED = "failed"
        const val STOP_YOURSELF = "stop-yourself"
        const val STOP = "stop"
        const val START = "start"
        const val OLD_AGAIN = "old-again"
    }
}

/**
 * The one restart of Fornax4j, for every window: [look] says what is offered (or how a restart is going, or how the last
 * one ended), [start] begins one on the person's yes. Mail starts none on its own.
 */
class FornaxRestart(
    private val models: Models,
    private val discovery: ServerDiscovery,
    /** How long a stop waits for the server to go, past its own --shutdown-seconds. */
    private val stopWithin: Duration = Duration.ofSeconds(30),
    /** How long how a restart ended is still said to a look that doesn't ask for the offer afresh. */
    private val holds: Duration = Duration.ofMinutes(2),
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    private val lock = Any()
    private var view = RestartView(RestartView.NONE)
    private var endedAt = 0L

    private val underWay get() = view.state == RestartView.STOPPING || view.state == RestartView.STARTING

    /**
     * What to show: a restart under way; how the last one ended, for a while ([holds]), unless [offer] asks for the offer
     * afresh, as a question about to be asked does; else whether one is offered now, with what the server is doing.
     */
    fun look(offer: Boolean = false): RestartView {
        synchronized(lock) {
            if (underWay) return view
            if (!offer && view.state != RestartView.NONE && view.state != RestartView.OFFERED && clock() - endedAt < holds.toMillis()) return view
        }
        val status = models.status()
        if (!status.restart) return RestartView(RestartView.NONE, status.version, status.installed)
        val now = models.activity()
        return RestartView(RestartView.OFFERED, status.version, status.installed,
            loaded = now?.loaded.orEmpty(), downloading = now?.downloading.orEmpty(), working = now?.working)
    }

    /** What is known now, with nothing asked of anyone. */
    fun now(): RestartView = synchronized(lock) { view }

    /**
     * Begins the restart the person said yes to, on a thread of its own, and gives how it stands; one under way goes on.
     * False when none is offered now (the server was restarted or updated another way since).
     */
    fun start(): Boolean {
        synchronized(lock) { if (underWay) return true }
        val status = models.status(check = true)
        // Asked again after one that couldn't stop, too: none is offered while it is stopped, and one may run since.
        if (!status.restart && !(status.state == ModelsStatus.NOT_RUNNING && status.version == null && status.installed != null)) return false
        val running = status.version
        val installed = status.installed
        synchronized(lock) {
            if (underWay) return true
            view = RestartView(RestartView.STOPPING, running, installed)
        }
        log("Models: restarting Fornax4j${running?.let { " $it" } ?: ""}, as asked in Settings, to use ${installed ?: "the one installed"}")
        Thread.ofVirtual().name("fornax-restart").start { run(running, installed) }
        return true
    }

    private fun run(running: String?, installed: String?) {
        val ended = runCatching { restart(running, installed) }.getOrElse {
            log("Models: the restart of Fornax4j failed (${it.javaClass.simpleName})")
            // At the step it was on: once stopped, a start that throws is a failed start, not a stop.
            val step = if (synchronized(lock) { view.state } == RestartView.STARTING) RestartView.START else RestartView.STOP
            RestartView(RestartView.FAILED, running, installed, failed = step)
        }
        synchronized(lock) {
            view = ended
            endedAt = clock()
        }
    }

    private fun restart(running: String?, installed: String?): RestartView {
        when (val stopped = discovery.stop(stopWithin)) {
            is Stopped.TooOld -> {
                log("Models: Fornax4j${running?.let { " $it" } ?: ""} (pid ${stopped.pid}) is from before it could be asked to stop; it was left running")
                return RestartView(RestartView.STOP_YOURSELF, running, installed, pid = stopped.pid, process = stopped.process, unit = stopped.unit)
            }
            is Stopped.Failed -> return RestartView(RestartView.FAILED, running, installed, failed = RestartView.STOP)
            Stopped.Gone -> {}
        }
        synchronized(lock) { view = view.copy(state = RestartView.STARTING) }
        // Mail's own start: the launcher Fornax4j's install names, as Start Fornax4j does.
        val now = models.status(check = true, start = Start.ALLOWED)
        val version = now.version
        return when {
            now.state == ModelsStatus.RUNNING && version != null && (installed == null || !ServerDiscovery.later(installed, version)) -> {
                log("Models: restarted Fornax4j, $version now")
                RestartView(RestartView.RESTARTED, running, version)
            }
            // Started, but no later: a login service that runs an older version, say.
            version != null -> RestartView(RestartView.FAILED, version, installed, failed = RestartView.OLD_AGAIN)
            else -> RestartView(RestartView.FAILED, running, installed, failed = RestartView.START)
        }
    }
}
