package org.liberationdata.mail.models

import org.fornax4j.api.ServerDiscovery.RunningServer
import org.fornax4j.api.ServerDiscovery as Fornax4jDiscovery
import org.fornax4j.api.SharedServer
import org.fornax4j.api.SharedServerException
import org.fornax4j.api.internal.AccountHome
import org.fornax4j.api.internal.InstallRecord
import org.fornax4j.api.internal.StrictModes
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant

/*
 * Finding the Fornax4j server this user's apps share on this computer, through fornax-api's own client
 * (org.fornax4j:fornax-api, SharedServer.connect), so Mail reads the discovery file and proves the server by exactly
 * the code Fornax4j ships, and keeps no reader of its own:
 *
 *   - Where: the shared server's data directory, as fornax-api resolves it for every app (SharedLocations: the
 *     machine's config, the user's, else the platform's place under the account's home, from the OS's record of the
 *     account, never HOME), or FORNAX_DATA_DIR's. Its discovery file, <data dir>/hosts/<host>/server.json, is read only
 *     when no other user could have changed it or anything on its path (StrictModes, as ssh checks ~/.ssh), within 2 s,
 *     owner-only, and with its fields as the contract has them: fornax-api's ServerDiscovery.read and parse.
 *   - The stale rule: a file is never trusted as it stands. fornax-api's ServerDiscovery.find passes it over when its
 *     pid is gone, and otherwise has what answers at its loopback url prove it holds the file's token before anything
 *     is sent the token (ServerDiscovery.answers: GET /health, no Authorization, an X-Desk-Challenge of a fresh nonce,
 *     answered with the right X-Desk-Attestation within 2 s). SharedServer.connect takes a server only through find.
 *     Mail never deletes the file.
 *   - Before every request that carries the token, [stillRunning] asks find again (a fresh nonce, one loopback round
 *     trip) and takes the answer only when it is the same server: same url, pid and token. So a server that died, its pid
 *     gone to another process and its port to another program between two requests, is never sent it.
 *   - Its version: any of Fornax4j's 0.4 line ([VERSIONS]) from [STARTS_FROM]; one newer is "Mail needs an update", one older isn't used.
 *   - Starting one: only when [find] is asked to ([Start.ALLOWED]: as the service starts, and Settings' Start Fornax4j and
 *     Check again, which need the app's secret; [Start.IF_CHANGED]: the later looks, once what is installed has changed
 *     after a start that failed), never in a service run by Mail's own tests (mail.test), only
 *     when none runs, and only with the launcher Fornax4j's installer recorded (the account's install.json) or put in
 *     place (its current/bin/fornax, or ~/.local/bin/fornax), or, on Linux, the one a package installed for all users
 *     names in the machine's record (/usr/share/fornax4j/install.json: Fornax4j Studio's rpm and deb, /usr/bin/fornax):
 *     Mail names no launcher of its own (no serverCommand), and fornax-api never looks on PATH. FORNAX_SERVER_COMMAND,
 *     an operator's override that names any program, makes Mail start none.
 *     The server it starts is detached: it keeps running after Mail quits, for every app, until Fornax4j Studio's Stop
 *     server, `fornax server stop` (0.4.11 on) or a kill ends it. A server stopped while Mail runs is not started again until someone asks, or Mail next opens.
 *   - In a service run by Mail's own tests (mail.test) none is looked for unless FORNAX_DATA_DIR names a data directory:
 *     never the account's real one, which fornax-api finds from the OS whatever HOME the test gives.
 *
 * The token is never logged, never put in a URL and never given to the app: [FornaxKey.toString] hides it (as
 * fornax-api's Secret does), and only [FornaxModels] sends it, as the Bearer header, to the server found. What fornax-api
 * says when a start fails may end with the launcher's own output: only its first line goes to the log ([firstLine]).
 */

/**
 * A Fornax4j server found running on this computer, as fornax-api's ServerDiscovery.RunningServer names it. [key] is a
 * secret: never logged, never sent to the app.
 */
class FornaxServer(
    val url: URI, val port: Int, val pid: Long, val version: String, internal val key: FornaxKey,
    /** When its process started, as the file says: informational only (for the log), never what it is checked by. */
    val pidStarted: Instant? = null,
) {
    override fun toString() = "Fornax4j $version (pid $pid, port $port${pidStarted?.let { ", process started $it" } ?: ""})"
}

/** What discovery found. */
sealed interface Found {
    /** A server running, [startedByMail] when Mail started it (its launcher run by Mail, this run of the service). */
    data class Running(val server: FornaxServer, val startedByMail: Boolean = false) : Found
    /**
     * No server: none running, none that proved itself, or none Mail could start ([why], for the log: never the key).
     * [stuck] is what someone could do about it, where that is known; [version], of a server running that is too old.
     */
    data class NotRunning(
        val why: String, val stuck: Stuck? = null, val version: String? = null, val launcher: String? = null,
        /** When [Stuck.MOVED]: where the app whose install record was passed over was when it last wrote it. */
        val app: String? = null,
    ) : Found
    /** A server of a newer Fornax4j line than this Mail uses ([version]). */
    data class NeedsUpdate(val version: String) : Found
}

/** How a stop asked for went ([ServerDiscovery.stop]). */
sealed interface Stopped {
    /** Stopped, or none was running. */
    data object Gone : Stopped
    /**
     * From before POST /v1/shutdown (0.4.10 and older), so it can't be asked to stop: the person stops it, by [pid], or by
     * its login service [unit] where it runs under one. [process] is its program's name in the process list.
     */
    data class TooOld(val pid: Long, val process: String?, val unit: String?) : Stopped
    /** It didn't stop: busy, still finishing, or refused; [why] in fornax-api's words, for the log. */
    data class Failed(val why: String) : Stopped
}

/** Why Mail has no server though it tried to start one, as far as someone can do something about it ([json], for the app). */
enum class Stuck(val json: String) {
    NOT_INSTALLED("not-installed"),
    /** What is installed, or the server running, is older than Mail uses. */
    TOO_OLD("too-old"),
    /** Installed, and it didn't start, or hasn't yet. */
    NOT_STARTED("not-started"),
    /** fornax-api can't start one on this platform (Windows, so far). */
    NOT_HERE("not-here"),
    /**
     * Installed for all users ([Found.NotRunning.launcher]) with no record of it that fornax-api reads: a Fornax4j Studio
     * package from before it wrote the machine's install record (Studio 0.4.13 and older), so nothing Mail may start.
     */
    ALL_USERS("all-users"),
    /**
     * Installed by an app that has moved or been removed since it was last opened ([Found.NotRunning.app]): its install
     * record is passed over, never followed (fornax-api's InstallMoved). Opening Fornax4j Studio once writes it again.
     */
    MOVED("install-moved"),
}

/**
 * Whether a look may start a server when none runs. [IF_CHANGED]: only when Mail's last try failed and what is
 * installed has changed since, so one installed or updated while Mail is open is used without anyone asking.
 */
enum class Start { ALLOWED, IF_CHANGED, NEVER }

class ServerDiscovery(
    /** The data directory whose server to join: null for FORNAX_DATA_DIR's, else the shared server's (tests name one). */
    private val dataDir: Path? = null,
    private val env: (String) -> String? = System::getenv,
    /** How long a start is waited for, the launcher's own run included (fornax-api gives it 10 s more to exit). */
    private val startWithin: Duration = Duration.ofSeconds(30),
    private val log: (String) -> Unit = {},
    /** Whether this is a service run by Mail's own tests (mail.test, which every Node test and end-to-end run gives it: test/thisComputerOnly.cjs). */
    private val tests: Boolean = System.getProperty("mail.test") == "true",
    /** Whether a look may start a server at all: never in Mail's own tests ([tests]), so they never run a real install's launcher. */
    private val mayStart: Boolean = !tests,
    /** Where a Fornax4j installed for all users may have a launcher with no record of it ([FOR_ALL_USERS]): none in Mail's own tests, which never look at the real machine's. */
    private val forAllUsers: List<Path> = if (tests) emptyList() else FOR_ALL_USERS,
) {
    /**
     * In Mail's own tests with no data directory named (here or by FORNAX_DATA_DIR), none is looked for: fornax-api
     * would ask the OS for the account's real home, whatever HOME the test gives, and join the real shared server.
     */
    private val ownTestsOnly: Boolean get() = tests && dataDir == null && env(Fornax4jDiscovery.DATA_DIR_ENV).isNullOrBlank()

    /** The pid of the server Mail started, while it is the one found: Settings says Mail started it. */
    @Volatile private var startedPid: Long? = null

    /** A start that failed: what it came to, and what was installed just before it ([installed]). */
    private class Failed(val found: Found.NotRunning, val before: Map<Path, String?>)

    /** Mail's last start, when it failed: what a look gives while none runs. Null once one runs, one Mail can't use too, so one stopped later is only that. */
    @Volatile private var failed: Failed? = null

    /**
     * The server running, found and proved by fornax-api; with [start] ALLOWED (or IF_CHANGED, and it has) and none
     * running, started by the launcher Fornax4j's install names, then found the same way. Never writes or deletes
     * anything of Fornax4j's.
     */
    fun find(start: Start = Start.NEVER): Found = forAllUsers(look(start))

    /**
     * [found], or, where it is that Fornax4j isn't installed and a launcher for all users is at one of [FOR_ALL_USERS]
     * with no machine's record naming it (so fornax-api doesn't start it), that: said with its launcher, looked for
     * again at each look, never run. One the machine's record names is fornax-api's to start, and started.
     */
    private fun forAllUsers(found: Found): Found {
        if (found !is Found.NotRunning || found.stuck != Stuck.NOT_INSTALLED) return found
        val launcher = forAllUsers.firstOrNull(::runnable) ?: return found
        return found.copy(stuck = Stuck.ALL_USERS, launcher = launcher.toString())
    }

    private fun look(start: Start): Found {
        if (ownTestsOnly) return Found.NotRunning(TESTS)
        // An operator's override names any program as the launcher, and fornax-api would run it first: then Mail starts none.
        val allowed = mayStart && (start == Start.ALLOWED || (start == Start.IF_CHANGED && failed?.let { installed() != it.before } == true))
        val overridden = allowed && !env(SharedServer.SERVER_COMMAND_ENV).isNullOrBlank()
        val found = join(mayStart = allowed && !overridden)
        if (found is Found.NotRunning && found == Found.NotRunning(NOT_RUNNING)) return if (overridden) Found.NotRunning(OVERRIDDEN) else failed?.found ?: found
        // One running that Mail can't use (its version said) is one running too.
        if (found is Found.NeedsUpdate || (found is Found.NotRunning && found.version != null)) failed = null
        if (found !is Found.Running) return found
        failed = null
        // Running.startedByMail from join: started by this very call.
        if (found.startedByMail) {
            startedPid = found.server.pid
            log("Models: started the Fornax4j server with the launcher Fornax4j's install names")
        } else if (startedPid != found.server.pid) startedPid = null
        // One running already, or just started by a launcher whose version no record gave.
        if (older(found.server.version)) return tooOld(found.server.version)
        return found.copy(startedByMail = startedPid == found.server.pid)
    }

    private fun options(start: Boolean): SharedServer.Options = SharedServer.Options.builder()
        .versions(VERSIONS)
        .dataDir(dataDir)
        .timeout(startWithin)
        .start(start)
        .build()

    /**
     * The server fornax-api's SharedServer.connect joins (startedByMail when this call started it), or why there is none.
     * Mail names no launcher (no serverCommand): connect then starts only Fornax4j's installed one, never one on PATH.
     */
    private fun join(mayStart: Boolean): Found = try {
        try {
            Found.Running(server(SharedServer.connect(options(false))))
        } catch (_: SharedServerException.NotRunning) {
            if (mayStart) start() else Found.NotRunning(NOT_RUNNING)
        }
    } catch (e: SharedServerException.IncompatibleServer) {
        if (newer(e.found())) Found.NeedsUpdate(e.found())
        else tooOld(e.found())
    } catch (e: IllegalStateException) {
        // Any other failure to join or start (SharedServerException), a shared-server config that isn't taken, or an
        // account whose home the OS can't give: fornax-api says which, and its first line goes to the log.
        Found.NotRunning(firstLine(e.message))
    }

    /**
     * A server running that is older than Mail uses: what to do about it is a restart when the version installed is one
     * Mail uses (#752), else an update. Said as one thing: it runs, and is too old (never "none running").
     */
    private fun tooOld(version: String): Found.NotRunning {
        val newer = installedVersion()?.takeIf { usable(it) && later(it, version) }
        val todo = if (newer != null) "$newer is installed: restart Fornax4j to use it" else "update Fornax4j, then restart it"
        return Found.NotRunning("Fornax4j $version is running, older than Mail uses ($STARTS_FROM); $todo", Stuck.TOO_OLD, version)
    }

    /**
     * The version of Fornax4j installed: the install record's that fornax-api goes by, when the launcher it names is
     * one fornax-api would run; null when none says.
     *
     * Spec gap (#752): this reads fornax-api's internal InstallRecord, which may change in any release, and only an
     * install that wrote a record says its version: the account's, or the machine's that Fornax4j Studio's rpm and deb
     * write from fornax-api 0.4.14's time on. One from before the records says none, so Mail can't offer a restart
     * there. Wanted: a public `SharedServer.installed(Options)` giving the
     * version the next start would run (the launcher connect would pick, and its version), and the running server's
     * `GET /v1/info` saying the version installed beside its own.
     */
    fun installedVersion(): String? = if (ownTestsOnly) null else recorded()?.takeIf { it.version() != null && runnable(it.launcher()) }?.version()

    /**
     * The server running now, proved as fornax-api proves it, whatever its version: a server too old for Mail to use is
     * still asked what it is doing before it is restarted. Null when none runs.
     */
    fun running(): FornaxServer? = if (ownTestsOnly) null else runCatching { proved()?.let(::server) }.getOrNull()

    /** fornax-api's find, in this data directory: the server its discovery file names, once it has proved it holds its token. */
    private fun proved(): RunningServer? = Fornax4jDiscovery.find((dataDir ?: Fornax4jDiscovery.dataDir()).toAbsolutePath()).orElse(null)

    /**
     * Asks the server running to stop, as fornax-api's SharedServer.stop does it (POST /v1/shutdown with the discovery
     * token, once it has proved it holds it), and waits for it to be gone. Only when the person said yes to a restart
     * (#752): Mail never stops it on its own. Never in Mail's own tests with no data directory named.
     */
    fun stop(within: Duration = startWithin): Stopped {
        if (ownTestsOnly) return Stopped.Failed(TESTS)
        val r = runCatching {
            SharedServer.stop(SharedServer.Options.builder().versions(VERSIONS).dataDir(dataDir).timeout(within).build())
        }.getOrElse { return Stopped.Failed(firstLine(it.message)) }
        log("Models: ${firstLine(r.reason())}")
        if (r.gone()) {
            startedPid = null
            return Stopped.Gone
        }
        // Spec gap (#752): StopResult says a server from before POST /v1/shutdown only in its words ("predates stop"),
        // so Mail matches them. Wanted: an Outcome of its own (say PREDATES_STOP), with the server's version and pid.
        if (PREDATES_STOP in r.reason() && r.pid() > 0) return Stopped.TooOld(r.pid(), processName(r.pid()), unitOf(r.pid()))
        return Stopped.Failed(firstLine(r.reason()))
    }

    /**
     * Starts one, none running, keeping why when it fails ([failed]). What was installed is noted before, so an install
     * put in place meanwhile is a change.
     */
    private fun start(): Found {
        val before = installed()
        // One that fails in none of the ways below isn't tried again until someone asks.
        failed = null
        fun failure(why: String, stuck: Stuck) = Found.NotRunning(why, stuck).also { failed = Failed(it, before) }
        // Known to be too old before it runs: started, it would only be refused, and left running for someone to stop
        // before an update is any use.
        recorded()?.takeIf { it.version() != null && older(it.version()) && runnable(it.launcher()) }?.let {
            return failure("Fornax4j ${it.version()} is installed, older than Mail uses ($STARTS_FROM): update Fornax4j", Stuck.TOO_OLD)
        }
        return try {
            Found.Running(server(SharedServer.connect(options(true))), startedByMail = true)
        } catch (e: SharedServerException.InstallMoved) {
            // The app that wrote the install record has moved or gone: opening it once writes the record again.
            Found.NotRunning("Mail can't start Fornax4j: ${firstLine(e.message)}", Stuck.MOVED, app = e.app()).also { failed = Failed(it, before) }
        } catch (e: SharedServerException.NotInstalled) {
            // A launcher that is there was refused (others could change it, say): installed, and not to be started.
            val there = before.any { (path, stamp) -> path.fileName?.toString() == "fornax" && stamp != null }
            failure("Mail can't start Fornax4j: ${firstLine(e.message)}", if (there) Stuck.NOT_STARTED else Stuck.NOT_INSTALLED)
        } catch (e: SharedServerException.ServerStartFailed) {
            // 2, a usage mistake: a launcher from before `server --detach`, as connect makes none.
            failure(firstLine(e.message), if (e.exitCode() == USAGE) Stuck.TOO_OLD else Stuck.NOT_STARTED)
        } catch (e: SharedServerException.StartTimedOut) {
            // It may be starting still: found by a later look then.
            failure(firstLine(e.message), Stuck.NOT_STARTED)
        } catch (e: UnsupportedOperationException) {
            // Windows: a running server is joined, but fornax-api can't start one there yet.
            failure(firstLine(e.message), Stuck.NOT_HERE)
        }
    }

    /**
     * What is installed: at each place fornax-api looks for the install record and the launcher (the machine's record
     * too, a package's for all users), and at the launcher each record names, the file it leads to, which one it is,
     * when it was written and its size (null for nothing). An install
     * or update, by a new file, another launcher recorded or a link turned, changes one of them. The places are
     * fornax-api's own (its internal package, public but free to change: checked against the version pinned).
     */
    private fun installed(): Map<Path, String?> = runCatching {
        val home = AccountHome.home()
        val os = System.getProperty("os.name")
        val records = records()
        val named = accountRecord()?.launcher()
        val machine = machineRecord()
        val forAll = machine?.let { runCatching { InstallRecord.readMachine(it).orElse(null)?.launcher() }.getOrNull() }
        (records + listOfNotNull(named) + installPaths(home, os) + listOfNotNull(machine, forAll)).associateWith { p ->
            runCatching {
                val a = Files.readAttributes(p, BasicFileAttributes::class.java)
                "${p.toRealPath()} ${a.fileKey()} ${a.lastModifiedTime()} ${a.size()}"
            }.getOrNull()
        }
    }.getOrDefault(emptyMap())

    /** Where fornax-api looks for the install record, in its order. */
    private fun records(): List<Path> =
        InstallRecord.recordHomes(env, System.getProperty("os.name"), AccountHome.home()).map { it.resolve(InstallRecord.FILE) }

    /** Where install.sh puts the launcher, in fornax-api's order: each install home's current/bin/fornax, then $FORNAX_BIN_DIR/fornax. */
    private fun installPaths(home: String, os: String?): List<Path> {
        val bin = InstallRecord.absolute(env("FORNAX_BIN_DIR")) ?: Path.of(home, ".local", "bin")
        return InstallRecord.homes(env, os, home).map { it.resolve("current/bin/fornax") } + listOf(bin.resolve("fornax"))
    }

    /** The account's install record, the first there is; null for none, or one it can't read. */
    private fun accountRecord(): InstallRecord? = runCatching {
        records().firstOrNull { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }?.let { InstallRecord.read(it).orElse(null) }
    }.getOrNull()

    /**
     * Where fornax-api looks for the machine's install record, which a package installed for all users writes (Linux:
     * /usr/share/fornax4j/install.json; null elsewhere). In Mail's own tests only under the tests' stand-in for `/`
     * (TestAccountHome), never the real machine's: null there without one.
     */
    private fun machineRecord(): Path? {
        val root = AccountHome.systemRoot()
        if (tests && root == null) return null
        return InstallRecord.machineRecord(System.getProperty("os.name"), root)
    }

    /**
     * The install record fornax-api goes by, in its order: the account's, when the launcher it names is one it would
     * run; else none when a launcher where install.sh puts one would run (it says no version); else the machine's, a
     * package's for all users, when fornax-api would take it too. Null for none, or one it can't read. A record whose
     * app has moved ([Stuck.MOVED]) is passed over, either one, as fornax-api passes it over.
     */
    private fun recorded(): InstallRecord? = runCatching {
        fun taken(r: InstallRecord) = runnable(r.launcher()) && (r.app() == null || Files.isDirectory(r.app()))
        accountRecord()?.takeIf(::taken)?.let { return it }
        if (installPaths(AccountHome.home(), System.getProperty("os.name")).any(::runnable)) return null
        machineRecord()?.takeIf { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }?.let { InstallRecord.readMachine(it).orElse(null) }?.takeIf(::taken)
    }.getOrNull()

    /**
     * Whether fornax-api would run [launcher], which the install record names: a file that can be run, and that no one
     * else could change. One it wouldn't is passed over for a launcher at the other places, so its version says nothing.
     * The same check makes a launcher for all users ([FOR_ALL_USERS]) count as installed.
     */
    private fun runnable(launcher: Path): Boolean = Files.isRegularFile(launcher) && Files.isExecutable(launcher) && runCatching {
        val me = StrictModes.processUid()
        StrictModes.unsafeFile(StrictModes.walk(launcher, me, "the Fornax4j launcher"), me, "change what it runs") == null
    }.getOrDefault(false)

    private fun server(s: RunningServer) = FornaxServer(s.url(), s.port(), s.pid(), s.version(), FornaxKey(s.token().reveal()), s.pidStarted())

    /**
     * Whether [server], found earlier, is still the one found: fornax-api's find again (its pid alive, and what answers
     * at its url proving, to a fresh nonce, that it holds the token), naming the same server: the same url, pid and
     * token. Asked before every request that carries the key.
     */
    fun stillRunning(server: FornaxServer): Boolean = !ownTestsOnly && runCatching {
        val now = proved() ?: return false
        now.url() == server.url && now.pid() == server.pid && server.key.sameAs(now.token().reveal())
    }.getOrDefault(false)

    /** [find], saying in the log when what is found changes. */
    fun findAndSay(before: Found?, start: Start = Start.NEVER): Found =
        find(start).also { now -> if (before == null || words(now) != words(before)) log(words(now)) }

    companion object {
        /** The Fornax4j servers Mail uses: the 0.4 line (its OpenAI-shaped routes, /v1/models' titles and states). */
        const val VERSIONS = "0.4"
        /** The first Fornax4j that will do: its catalogue has the model for summaries (`gemma4-e4b-q4`). Its launcher can start a shared server (`fornax server --detach`, from 0.4.8). */
        const val STARTS_FROM = "0.4.11"
        /** The launcher's exit code for arguments it doesn't know. */
        private const val USAGE = 2
        const val NOT_RUNNING = "none running"
        const val TESTS = "none looked for in Mail's own tests, as no FORNAX_DATA_DIR is set"
        const val OVERRIDDEN = "none running, and FORNAX_SERVER_COMMAND is set: Mail starts only the launcher Fornax4j's install names"

        /**
         * Where a Fornax4j installed for all users has its launcher (#805): Fornax4j Studio's rpm and deb put
         * /usr/bin/fornax, its Install fornax command on macOS /usr/local/bin/fornax. From fornax-api 0.4.14 it finds
         * and starts one a package names in the machine's install record (/usr/share/fornax4j/install.json), and on
         * macOS Studio writes the account's record on each launch (fornax4j#1457). A launcher here that no record names
         * (a Studio from before it wrote them) is only said, never run: what is started is fornax-api's choice.
         */
        val FOR_ALL_USERS: List<Path> = listOf(Path.of("/usr/bin/fornax"), Path.of("/usr/local/bin/fornax"))

        /** Whether [version] is past [VERSIONS]' line (a major above 0, or 0.y with y over 4); "dev" and the like are not. */
        internal fun newer(version: String): Boolean {
            val parts = Regex("^(\\d+)\\.(\\d+)").find(version)?.groupValues ?: return false
            val major = parts[1].toLongOrNull() ?: return true
            val minor = parts[2].toLongOrNull() ?: return true
            return major > 0 || minor > 4
        }

        /** Whether [version] is of [VERSIONS]' line and before [STARTS_FROM]; "dev" and the like are not. */
        internal fun older(version: String): Boolean = ofLine(version) && below(version, STARTS_FROM)

        /** Whether Mail uses [version]: of [VERSIONS]' line, from [STARTS_FROM]. */
        internal fun usable(version: String): Boolean = ofLine(version) && !older(version)

        /** Whether [version] is a release of [VERSIONS]' line, by its numbers. */
        private fun ofLine(version: String): Boolean = release(version)?.let { it[0] == 0L && it[1] == 4L } == true

        /** Whether [a] is a later release than [b], by their numbers (major, minor, patch); false when either has none. */
        internal fun later(a: String, b: String): Boolean {
            if (release(a) == null || release(b) == null || below(a, b)) return false
            if (below(b, a)) return true
            // The same numbers: a release is later than a pre-release of it ("0.4.11-rc.1"), and two pre-releases aren't ordered here.
            return a.length == RELEASE.find(a)!!.value.length && b.length > RELEASE.find(b)!!.value.length
        }

        /** Whether [a]'s numbers (major, minor, patch) are below [b]'s; false when either has none. */
        private fun below(a: String, b: String): Boolean {
            val x = release(a) ?: return false
            val y = release(b) ?: return false
            for (i in 0..2) if (x[i] != y[i]) return x[i] < y[i]
            return false
        }

        private val RELEASE = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)")

        /** [version]'s numbers (major, minor, patch); null when it has none ("dev"). */
        private fun release(version: String): List<Long>? =
            RELEASE.find(version)?.groupValues?.drop(1)?.map { it.toLongOrNull() ?: return null }

        /** What fornax-api's stop says of a server from before POST /v1/shutdown. */
        private const val PREDATES_STOP = "predates stop"

        /** The name of process [pid]'s program, as the system's process list shows it ("java"); null where it can't be read. */
        internal fun processName(pid: Long): String? = runCatching {
            ProcessHandle.of(pid).flatMap { it.info().command() }.map { Path.of(it).fileName.toString() }.orElse(null)
        }.getOrNull()

        /**
         * The login service [pid] runs under, on Linux: Fornax4j's systemd user unit (`fornax4j-0.4.service`), from the
         * process's cgroup. Stopped through it, it isn't started again by it. Null for none, or elsewhere.
         */
        internal fun unitOf(pid: Long, cgroup: Path = Path.of("/proc/$pid/cgroup")): String? = runCatching {
            // The process's own unit is the path's last part; under the user's service manager (user@<uid>.service), as
            // `systemctl --user` stops only those. The name is shown as a command to run, so only one of Fornax4j's own,
            // whole: the installed unit, or `fornax server --detach`'s transient one for a data directory.
            Files.readAllLines(cgroup).firstNotNullOfOrNull { line ->
                val parts = line.substringAfter("::", "").split('/')
                parts.lastOrNull()?.takeIf { UNIT.matches(it) && parts.dropLast(1).any { p -> USER_MANAGER.matches(p) } }
            }
        }.getOrNull()

        /** Fornax4j's units: `fornax4j-<line>.service` installed, `fornax4j-<line>-<8 hex>.service` started by `server --detach`. */
        private val UNIT = Regex("fornax4j-[0-9]+\\.[0-9]+(-[0-9a-f]{8})?\\.service|fornax4j-dev-[0-9a-f]{8}\\.service")
        private val USER_MANAGER = Regex("user@[0-9]+\\.service")

        /** A failure's first line: what fornax-api says, without a launcher's output after it. */
        internal fun firstLine(message: String?): String =
            message?.lineSequence()?.firstOrNull()?.removeSuffix(":")?.takeIf { it.isNotBlank() } ?: "no reason given"

        /** What was found, in the log's words: never the key. */
        fun words(f: Found): String = when (f) {
            is Found.Running -> "Models: ${f.server} on this computer${if (f.startedByMail) ", started by Mail" else ""}"
            // One running that is too old is said as that, not as none running (#752).
            is Found.NotRunning -> if (f.version != null) "Models: ${f.why}" else "Models: no Fornax4j server running (${f.why})"
            is Found.NeedsUpdate -> "Models: Mail needs an update for Fornax4j ${f.version}"
        }
    }
}
