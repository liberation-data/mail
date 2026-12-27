package org.liberationdata.mail.models.install

import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.Start
import java.time.Duration

/** What can be installed here now, before anything is downloaded: `org.fornax4j.api.install.Offer`, as far as Mail shows it. */
data class Offer(val version: String, val downloadBytes: Long, val diskBytes: Long, val folder: String)

/** What an install is at, in order. */
enum class Phase(val json: String) { DOWNLOADING("downloading"), VERIFYING("verifying"), UNPACKING("unpacking"), SWITCHING("switching") }

/** Why nothing could be offered, or installed. Mail says each in its own words. */
enum class Refusal(val json: String) {
    /** The download, or the list of versions, couldn't be reached. */
    NETWORK("network"),
    /** Not signed by Fornax4j, or not what it signed. */
    NOT_GENUINE("not-genuine"),
    NO_SPACE("no-space"),
    /** Fornax4j has none for this kind of computer. */
    UNSUPPORTED("unsupported"),
    /** A package manager installed the one here, and updates it. */
    MANAGED_ELSEWHERE("managed-elsewhere"),
    FAILED("failed"),
}

class InstallException(val refusal: Refusal, message: String, cause: Throwable? = null) : Exception(message, cause)

/** An install under way, on a thread of its own. */
interface Installing {
    /** Ends it, what it downloaded removed: [await] throws then. Nothing, once it is done. */
    fun cancel()

    /** Returns once Fornax4j is installed; an [InstallException] when it couldn't be, or was cancelled. */
    fun await()
}

/**
 * Installs Fornax4j: fornax-api's `FornaxInstaller` (fornax4j#1216), which checks what it downloads against Fornax4j's own
 * signature. Mail has no way of its own to download or check it. Until that ships there is none, and Mail offers nothing.
 */
interface Installer {
    /** What can be installed, asked of Fornax4j's site: only when someone looks at the offer. An [InstallException] otherwise. */
    fun offer(): Offer

    /** Starts installing [offer]; [phase] and [bytes] are told as it goes, from its own thread. */
    fun install(offer: Offer, phase: (Phase) -> Unit, bytes: (done: Long, total: Long) -> Unit): Installing
}

/** The offer to install Fornax4j, and the install, for GET /api/models/install: what the window draws. */
data class InstallView(
    val state: String,
    val offer: Offer? = null,
    val phase: String? = null,
    val done: Long? = null,
    val total: Long? = null,
    val refusal: String? = null,
    /** Whether the model for summaries comes with the install begun, whichever window began it; null when none was. */
    val model: Boolean? = null,
) {
    companion object {
        /** Nothing to offer: a Fornax4j is running already, or this Mail can install none. */
        const val NONE = "none"
        const val OFFERED = "offered"
        const val INSTALLING = "installing"
        const val INSTALLED = "installed"
        const val REFUSED = "refused"
    }
}

/**
 * The one install of Fornax4j, for every window: what is offered, how far it is, and how it ended. Nothing is asked of the
 * network until [look], and nothing is downloaded until [start]. [running]: whether there is a Fornax4j already, a server
 * found or one installed, when there is nothing to offer. [installed] is called once it is, to start it, and with true to
 * have it download the model for summaries, as [start] was told ([joinInstalled]).
 */
class FornaxInstall(
    private val installer: Installer?,
    private val running: () -> Boolean,
    private val installed: (model: Boolean) -> Unit = {},
    /** How long an offer found holds before it is asked for again. */
    private val holds: Duration = Duration.ofHours(1),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Told the kind of a failure, never a path or an address. */
    private val log: (String) -> Unit = {},
) : AutoCloseable {
    private val lock = Any()
    private var view = InstallView(InstallView.NONE)
    private var offeredAt = 0L
    private var job: Installing? = null
    /** Counts installs, so what an older one still says is let go. */
    private var turn = 0

    /** What to show now. Asks Fornax4j's site for the offer when none is known, or it is old; at most one caller at a time. */
    fun look(): InstallView {
        val installer = installer ?: return InstallView(InstallView.NONE)
        synchronized(lock) { if (view.state == InstallView.INSTALLING) return view }
        // One just installed is said with its offer, or the window that installed it would have nothing left to show.
        if (running()) return synchronized(lock) { view.takeIf { it.state == InstallView.INSTALLED } } ?: InstallView(InstallView.NONE)
        synchronized(lock) {
            if (view.state == InstallView.INSTALLED) return view
            // One that failed too: what it failed with may be gone from Fornax4j's site since.
            if (view.offer != null && clock() - offeredAt < holds.toMillis()) return view
        }
        return synchronized(looking) {
            synchronized(lock) { if (view.state != InstallView.NONE && clock() - offeredAt < AGAIN_MS) return view }
            val found = try {
                InstallView(InstallView.OFFERED, installer.offer())
            } catch (e: Exception) {
                InstallView(InstallView.REFUSED, refusal = refusal(e, "offer"))
            }
            synchronized(lock) {
                // Started meanwhile, from another window.
                if (view.state != InstallView.INSTALLING && view.state != InstallView.INSTALLED) {
                    view = found
                    offeredAt = clock()
                }
                view
            }
        }
    }

    /** Held while the offer is asked for, so windows that look at once ask once. */
    private val looking = Any()

    /** What is known now, with nothing asked of anyone. */
    fun now(): InstallView = synchronized(lock) { view }

    /**
     * Installs what was offered as [version], and with [model] then has it download the model for summaries; false when that
     * isn't what is on offer (or none is). One under way goes on.
     */
    fun start(version: String, model: Boolean = false): Boolean {
        val installer = installer ?: return false
        val here = running()
        synchronized(lock) {
            if (view.state == InstallView.INSTALLING) return view.offer?.version == version
            // Installed another way since it was offered: that one is left as it is.
            if (here) return false
            val offer = view.offer?.takeIf { it.version == version && view.state != InstallView.INSTALLED } ?: return false
            val mine = ++turn
            view = InstallView(InstallView.INSTALLING, offer, Phase.DOWNLOADING.json, 0, offer.downloadBytes, model = model)
            fun on(change: (InstallView) -> InstallView) = synchronized(lock) { if (turn == mine && view.state == InstallView.INSTALLING) view = change(view) }
            val started = try {
                installer.install(offer, phase = { p -> on { it.copy(phase = p.json) } }, bytes = { done, total -> on { it.copy(done = done, total = total) } })
            } catch (e: Exception) {
                view = InstallView(InstallView.REFUSED, offer, refusal = refusal(e, "install"), model = model)
                offeredAt = clock()
                return true
            }
            job = started
            Thread.ofVirtual().name("fornax-install").start {
                val ended = runCatching { started.await() }.exceptionOrNull()
                synchronized(lock) {
                    if (turn != mine) {
                        // Cancelled: the offer stands again already. Unless it was done by then: it is installed, whatever was pressed.
                        if (ended == null && view.state == InstallView.OFFERED) view = InstallView(InstallView.INSTALLED, offer, model = false)
                        return@start
                    }
                    job = null
                    view = if (ended == null) InstallView(InstallView.INSTALLED, offer, model = model) else InstallView(InstallView.REFUSED, offer, refusal = refusal(ended, "install"), model = model)
                    // How it ended is said for as long as an offer holds, however old the offer was.
                    offeredAt = clock()
                }
                if (ended == null) runCatching { installed(model) }.onFailure { log("Fornax4j is installed, and couldn't be joined yet (${it.javaClass.simpleName})") }
            }
            return true
        }
    }

    /** Ends the install under way: the offer stands again. Nothing, when there is none. */
    fun cancel() {
        val ending = synchronized(lock) {
            if (view.state != InstallView.INSTALLING) return
            turn++
            view = InstallView(InstallView.OFFERED, view.offer)
            job.also { job = null }
        }
        runCatching { ending?.cancel() }
    }

    private fun refusal(e: Throwable, of: String): String {
        val why = (e as? InstallException)?.refusal ?: Refusal.FAILED
        log("Fornax4j's $of failed: ${why.json}${if (e is InstallException) "" else " (${e.javaClass.simpleName})"}")
        return why.json
    }

    /** Mail quits: an install under way ends, with nothing left half done. */
    override fun close() = cancel()

    private companion object {
        /** Asked for by several windows at once, or again right after a failure: one answer does for all. */
        const val AGAIN_MS = 5_000L
    }
}

/**
 * Once Fornax4j is installed: starts it, and with [model] has it download the model for summaries, as the person said with
 * Install. One slow to start, or started only later (Start Fornax4j in Settings), is waited for, for [within]: looked at every
 * [everyMs] as last found, which [org.liberationdata.mail.models.ModelsWatch] keeps up to date.
 */
fun joinInstalled(models: Models, model: Boolean, within: Duration = Duration.ofHours(1), everyMs: Long = 5_000) {
    var now = models.status(check = true, start = Start.ALLOWED)
    if (!model) return
    val until = System.nanoTime() + within.toNanos()
    while (now.state != ModelsStatus.NEEDS_UPDATE) {
        // Null when it runs and couldn't list its models yet.
        val here = now.roles.firstOrNull { it.role == Role.SUMMARY.json }?.available
        if (now.state == ModelsStatus.RUNNING && here != null) {
            if (!here) models.download(Role.SUMMARY)
            return
        }
        if (System.nanoTime() >= until) return
        Thread.sleep(everyMs)
        now = models.status()
    }
}
