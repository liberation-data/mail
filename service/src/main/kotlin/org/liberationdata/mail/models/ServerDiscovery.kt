package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/*
 * Finding the Fornax4j server on this computer, by its discovery file, exactly as Fornax4j's contract says it
 * (liberation-data/fornax#939, part 1, as changed 2026-12-18; binding):
 *
 *   - server.json is in this machine's folder of the server's data directory, <data dir>/<host>/server.json (pins stay
 *     in the data directory itself; there is no fallback to <data dir>/server.json, which never shipped). The data
 *     directory: FORNAX_DATA_DIR when set (and not blank), else $XDG_DATA_HOME/fornax/server (XDG_DATA_HOME only when
 *     absolute) or ~/.local/share/fornax/server on Linux and others, ~/Library/Application Support/fornax/server on
 *     macOS, %LOCALAPPDATA%\fornax\server (or %USERPROFILE%\AppData\Local\fornax\server) on Windows. <host> is the OS
 *     host name, as gethostname() gives it, never looked up in DNS ([osHostName]; not on Windows yet, fornax4j#1029),
 *     normalised ([normalizeHost]); one that can't be read at all is no server (never `localhost`, never HOSTNAME).
 *   - Only "format": 1 is read. A newer format is a Fornax4j this Mail can't read ("Mail needs an update"); a missing
 *     file, another format or a damaged one is no server. Fields this reader doesn't know are ignored.
 *   - It is read from its folder's real path, never through a link, at most 64 KiB, on one worker thread and within
 *     2 s ([READ_TIMEOUT_MS]): another user who can write to a folder on the way could swap a FIFO in after the checks,
 *     and a read of that would never end. One that takes longer is no server ("could not be read in time"), and while
 *     it is still stuck no other read is started (the same reason), so at most one thread is ever stuck; once it ends,
 *     discovery goes on as before. The folders' permissions aren't checked: a group-writable home (umask 002), LDAP or
 *     sssd groups, macOS and containers all just work.
 *   - A file is believed only when it is this user's alone (POSIX: not a link, no group or other permissions; the
 *     server writes it 0600), and its url is http on a literal loopback address with a port that matches `port`. Then the stale check: a
 *     dead pid is stale, with no call; otherwise the process at the url has to prove it holds the key ([Attestation]),
 *     within 2 s, before the key is ever sent, and again before every request that carries it. `pidStarted` is informational (start times move with wall-clock steps and
 *     differ across pid namespaces): read for the log, never compared; one that isn't an ISO-8601 instant is a damaged
 *     file. Mail never deletes the file (the next server overwrites it under its lock), and never starts a server.
 *
 * The key is never logged, never put in a URL and never given to the app: [FornaxKey.toString] hides it, and only
 * [FornaxModels] sends it, as the Bearer header, to the loopback URL the file names, once that server has attested.
 * Which key is used is [ServerCredentials]' choice (the file's token today; Mail's own key with fornax4j#940).
 *
 * To be replaced by fornax-api's ServerDiscovery reader once it is on Maven Central (fornax-api 0.4.4, the latest
 * there, has none yet).
 */

/** A Fornax4j server found running on this computer. [key] is a secret: never logged, never sent to the app. */
class FornaxServer(
    val url: URI, val port: Int, val pid: Long, val version: String?, internal val key: FornaxKey, val started: String?,
    /** When its process started, as the file says: informational only (for the log), never what it is checked by. */
    val pidStarted: Instant? = null,
) {
    override fun toString() = "Fornax4j ${version ?: "(version unknown)"} (pid $pid, port $port${pidStarted?.let { ", process started $it" } ?: ""})"
}

/** What discovery found. */
sealed interface Found {
    data class Running(val server: FornaxServer) : Found
    /** No server: no file, a damaged one, or a stale one ([why], for the log: never the key). */
    data class NotRunning(val why: String) : Found
    /** A server whose discovery file is a newer format than this Mail reads. */
    data class NeedsUpdate(val format: Int) : Found
}

class ServerDiscovery(
    private val env: (String) -> String? = System::getenv,
    private val osName: String = System.getProperty("os.name") ?: "",
    private val home: String = System.getProperty("user.home"),
    /** This user's name: server.json must be theirs alone (POSIX). */
    private val user: String = System.getProperty("user.name"),
    /** This machine's host name, as gethostname() gives it, before [normalizeHost] (replaced in tests). */
    private val hostName: () -> String? = { osHostName(osName) },
    /** Whether a process is alive (ProcessHandle; replaced in tests). */
    private val pidAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    /** Which key Mail sends the server a file names (fornax4j#940 replaces the default). */
    private val credentials: ServerCredentials = ServerCredentials.DISCOVERY_TOKEN,
    /** Whether the process at the url proves it holds the key, within 2 s ([Attestation.attests]; replaced in tests). */
    private val attest: (URI, FornaxKey) -> Boolean = { url, key -> Attestation.attests(url, key) },
    private val log: (String) -> Unit = {},
    /** Reads up to [MAX_BYTES] + 1 bytes of server.json, never through a link ([readCapped]; replaced in tests). */
    private val read: (Path) -> ByteArray = ::readCapped,
) {
    private val json = jacksonObjectMapper()

    /** The one thread server.json is read on: a daemon, so a read stuck forever never keeps Mail from quitting. */
    private val worker = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
        Thread(r, "fornax-discovery-read").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    /** The last read started: while it hasn't ended, no other is ([readInTime]). Guarded by this. */
    private var reading: Future<ByteArray>? = null

    /** The server's data directory, as fornax-cli's Server.dataDir works it out. */
    fun dataDir(): Path {
        env("FORNAX_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { return Path.of(it) }
        val os = osName.lowercase(Locale.ROOT)
        if (os.startsWith("mac")) return Path.of(home, "Library", "Application Support", "fornax", "server")
        if (os.startsWith("windows")) {
            val local = env("LOCALAPPDATA")
            return if (!local.isNullOrBlank()) Path.of(local, "fornax", "server")
            else Path.of(env("USERPROFILE")?.takeIf { it.isNotBlank() } ?: home, "AppData", "Local", "fornax", "server")
        }
        val xdg = env("XDG_DATA_HOME")
        return if (!xdg.isNullOrBlank() && Path.of(xdg).isAbsolute) Path.of(xdg, "fornax", "server")
        else Path.of(home, ".local", "share", "fornax", "server")
    }

    /**
     * <data dir>/<host>/server.json: the host name is read each time (it is cheap, and it can change). Null when it can't
     * be read at all: not `localhost`, whose folder may be another machine's (a data directory shared over NFS).
     */
    fun file(): Path? = runCatching { hostName() }.getOrNull()?.let { dataDir().resolve(normalizeHost(it)).resolve("server.json") }

    /** Reads the file and checks the server it names is the one answering. Never writes or deletes anything. */
    fun find(): Found {
        if (osName.lowercase(Locale.ROOT).startsWith("windows")) return Found.NotRunning(WINDOWS_UNSUPPORTED)
        val named = file() ?: return Found.NotRunning(NO_HOST_NAME)
        if (!Files.isRegularFile(named)) return Found.NotRunning("no server.json")
        // Where its folder really is, links followed once: read from there, so a link swapped later leads nowhere new.
        val folder = runCatching { named.parent.toRealPath() }.getOrNull() ?: return Found.NotRunning("no server.json")
        val file = folder.resolve("server.json")
        // The server writes it owner-only (0600): one another user could have written or read is not believed.
        val before = ownersAlone(file) ?: return Found.NotRunning("server.json is a link, another user's, or others may read it")
        // Read without following a link, within 2 s (a FIFO swapped in after the checks would block forever), and
        // believed only if the same file is still there, checked again, after.
        val bytes = when (val r = readInTime(file)) {
            ReadResult.TooSlow -> return Found.NotRunning(NOT_READ_IN_TIME)
            ReadResult.Unreadable -> return Found.NotRunning("server.json unreadable")
            is ReadResult.Bytes -> r.bytes.takeIf { it.size <= MAX_BYTES } ?: return Found.NotRunning("server.json unreadable")
        }
        if (ownersAlone(file) != before) return Found.NotRunning("server.json changed while it was read")
        val node: JsonNode = runCatching { json.readTree(bytes) }.getOrNull()?.takeIf { it.isObject }
            ?: return Found.NotRunning("server.json unreadable")
        val format = node.get("format")
        if (format == null || !format.isIntegralNumber) return Found.NotRunning("server.json has no format")
        if (format.asInt() > FORMAT) return Found.NeedsUpdate(format.asInt())
        if (format.asInt() != FORMAT) return Found.NotRunning("server.json format ${format.asInt()}")
        val url = node.get("url")?.takeIf { it.isTextual }?.asText()?.let { runCatching { URI(it) }.getOrNull() }
        val pid = node.get("pid")?.takeIf { it.isIntegralNumber }?.asLong()
        val token = node.get("token")?.takeIf { it.isTextual }?.asText()?.takeIf { it.isNotEmpty() }
        if (url == null || pid == null || token == null) return Found.NotRunning("server.json incomplete")
        // Always loopback, by the contract: a file naming anywhere else is not believed, so the key never leaves this computer.
        if (url.scheme != "http" || url.host !in LOOPBACK || url.rawUserInfo != null || url.port !in 1..65535) return Found.NotRunning("server.json names a server not on this computer")
        val port = node.get("port")?.takeIf { it.isIntegralNumber }?.asInt()
        if (port != url.port) return Found.NotRunning("server.json's port isn't its url's")
        val pidStarted = node.get("pidStarted")?.let { f -> f.takeIf { it.isTextual }?.asText()?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return Found.NotRunning("server.json's pidStarted unreadable") }
        if (!pidAlive(pid)) return Found.NotRunning("stale server.json: pid $pid is gone")
        val key = runCatching { credentials.keyFor(token) }.getOrNull() ?: return Found.NotRunning("Mail has no key for this server")
        val server = FornaxServer(
            url = URI(url.scheme, null, url.host, url.port, null, null, null),
            port = port,
            pid = pid,
            version = node.get("version")?.takeIf { it.isTextual }?.asText(),
            key = key,
            started = node.get("started")?.takeIf { it.isTextual }?.asText(),
            pidStarted = pidStarted,
        )
        // The key is sent only after this: whatever answers at the port has to prove it holds it first.
        if (!runCatching { attest(server.url, key) }.getOrDefault(false)) return Found.NotRunning("stale server.json: what answers at port $port didn't prove it is that server")
        return Found.Running(server)
    }

    /**
     * When [file] is a plain file of this user's that no one else may read or write: its file key (the same file has the
     * same key), else null. Not checked where there are no POSIX permissions (Windows): there, a key of [Unit].
     */
    private fun ownersAlone(file: Path): Any? {
        val view = Files.getFileAttributeView(file, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return Unit
        val attrs = runCatching { view.readAttributes() }.getOrNull() ?: return null
        val alone = attrs.isRegularFile && attrs.owner().name == user &&
            attrs.permissions().none { it.name.startsWith("GROUP_") || it.name.startsWith("OTHERS_") }
        return if (alone) attrs.fileKey() ?: Unit else null
    }

    private sealed interface ReadResult {
        class Bytes(val bytes: ByteArray) : ReadResult
        data object Unreadable : ReadResult
        /** Not read within [READ_TIMEOUT_MS], or an earlier read is still stuck. */
        data object TooSlow : ReadResult
    }

    /**
     * [read] of [file] on [worker], waited for at most [READ_TIMEOUT_MS]. While an earlier read hasn't ended, none is
     * started: [ReadResult.TooSlow] at once, so however often discovery is asked, at most one thread is ever stuck.
     */
    private fun readInTime(file: Path): ReadResult {
        val task = synchronized(this) {
            if (reading?.isDone == false) return ReadResult.TooSlow
            worker.submit(Callable { read(file) }).also { reading = it }
        }
        return try {
            ReadResult.Bytes(task.get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        } catch (_: TimeoutException) {
            ReadResult.TooSlow
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ReadResult.TooSlow
        } catch (_: ExecutionException) {
            ReadResult.Unreadable
        }
    }

    /**
     * Whether [server], found earlier, is still the one found: its process alive, and what answers at its url proves
     * again, to a fresh nonce, that it holds the key. Asked before every request that carries the key, so a server that
     * died, its pid gone to another process and its port to another program between two requests, is never sent it.
     * One loopback round trip; the process's start time isn't compared (fornax#939: `pidStarted` is informational).
     */
    fun stillRunning(server: FornaxServer): Boolean =
        runCatching { pidAlive(server.pid) && attest(server.url, server.key) }.getOrDefault(false)

    /** [find], saying in the log when what is found changes. */
    fun findAndSay(before: Found?): Found = find().also { now -> if (before == null || words(now) != words(before)) log(words(now)) }

    companion object {
        const val FORMAT = 1
        /** The most of the file read: far more than a discovery file takes (fornax-api's limit too). */
        const val MAX_BYTES = 64 shl 10
        /** How long server.json's read is waited for: a discovery file is a few hundred bytes on a local disk. */
        const val READ_TIMEOUT_MS = 2_000L
        /** Why no server is found when server.json's read didn't end in time, or an earlier one still hasn't. */
        const val NOT_READ_IN_TIME = "server.json could not be read in time (is it a FIFO or on a hung file system?)"
        /**
         * Loopback addresses, as literals only: a name such as `localhost` is resolved (hosts file, maybe DNS) once for
         * the attestation and again for each request, and could reach a different listener at the same port each time.
         */
        private val LOOPBACK = setOf("127.0.0.1", "[::1]")
        /** Why no server is found on Windows yet (once in the log: [findAndSay] says only changes). */
        const val WINDOWS_UNSUPPORTED = "not supported on Windows yet: its host name has to be read with GetComputerNameExW (fornax4j#1029)"
        /** Why no server is found when gethostname() can't be asked: its folder isn't known. */
        const val NO_HOST_NAME = "this computer's host name can't be read (neither /proc/sys/kernel/hostname nor /bin/hostname gives it), so where its server.json is isn't known"

        /**
         * A host name as the name of its folder in the data directory, the same in every language that reads the file
         * (fornax#939): the first label, before the first `.`; ASCII letters lowercased (only ASCII: languages lowercase
         * the rest differently, the Kelvin sign is `k` to some); each code point outside [a-z0-9-] replaced by one `-`;
         * `localhost` when nothing is left. A first step strips ASCII whitespace only (U+0009 to U+000D and U+0020) from
         * both ends (fornax4j#1029: not Java's strip() or Kotlin's trim(), which take all Unicode white space; a no-break or
         * ideographic space is a `-`). Never `.`, `..` or a path separator.
         */
        fun normalizeHost(name: String?): String {
            if (name == null) return "localhost"
            val label = name.stripAsciiWhitespace().substringBefore('.')
            val out = StringBuilder()
            label.codePoints().forEach { c ->
                val lower = if (c in 'A'.code..'Z'.code) c + ('a' - 'A') else c
                out.append(if (lower in 'a'.code..'z'.code || lower in '0'.code..'9'.code || lower == '-'.code) lower.toChar() else '-')
            }
            return if (out.isEmpty()) "localhost" else out.toString()
        }

        /**
         * This machine's host name as C's gethostname() gives it, never looked up in DNS (InetAddress.getLocalHost()
         * resolves the name too, and can block on a slow resolver or throw when it doesn't resolve), the way fornax-api's
         * ServerDiscovery.hostName() reads it: on Linux /proc/sys/kernel/hostname (the kernel's nodename, which
         * gethostname returns), else (no /proc, macOS and other systems) the `hostname` command, which prints gethostname(),
         * within 2 s. Never HOSTNAME (the contract says gethostname() only; a shell variable can be anything). An empty
         * name is that name ([normalizeHost] makes it `localhost`); null when neither can be read ([find] then finds no
         * server and says why). On Windows the contract's source is the Unicode
         * DNS host name, GetComputerNameExW(ComputerNamePhysicalDnsHostname): a foreign call Java 21, which Mail targets,
         * has only as a preview, so not read yet (null) and [find] finds no server there, until fornax4j#1029. Never
         * hostname.exe (it prints in the console's code page) nor COMPUTERNAME (the NetBIOS name, cut to 15 characters).
         */
        fun osHostName(
            osName: String,
            firstLine: (Path) -> String? = ::firstLineOf,
            command: (String) -> String? = ::commandOutput,
        ): String? {
            val os = osName.lowercase(Locale.ROOT)
            if (os.startsWith("windows")) return null // TODO(fornax4j#1029): GetComputerNameExW, once Mail targets Java 22+.
            return (if (os.startsWith("linux")) firstLine(Path.of("/proc/sys/kernel/hostname")) else null) ?: command("/bin/hostname")
        }

        /** Up to [MAX_BYTES] + 1 bytes of [file], opened without following a link. */
        internal fun readCapped(file: Path): ByteArray =
            Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { java.nio.channels.Channels.newInputStream(it).readNBytes(MAX_BYTES + 1) }

        /** [file]'s first line, ASCII whitespace stripped ("" for an empty file); null when it can't be read. */
        private fun firstLineOf(file: Path): String? = runCatching { (Files.newBufferedReader(file).use { it.readLine() } ?: "").stripAsciiWhitespace() }.getOrNull()

        /** The first line [program] prints with no arguments, within 2 s; null when it isn't there, fails or takes longer. */
        private fun commandOutput(program: String): String? {
            if (!Files.isExecutable(Path.of(program))) return null
            var p: Process? = null
            return try {
                p = ProcessBuilder(program).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                p.outputStream.close()
                if (!p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) null
                else String(p.inputStream.readNBytes(1024), Charsets.UTF_8).stripAsciiWhitespace().lineSequence().firstOrNull()?.stripAsciiWhitespace()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (_: Exception) {
                null
            } finally {
                p?.destroyForcibly()
            }
        }

        /** What was found, in the log's words: never the key. */
        fun words(f: Found): String = when (f) {
            is Found.Running -> "Models: ${f.server} on this computer"
            is Found.NotRunning -> "Models: no Fornax4j server running (${f.why})"
            is Found.NeedsUpdate -> "Models: Mail needs an update for this Fornax4j (discovery format ${f.format})"
        }
    }
}

/** Only ASCII whitespace, U+0009 to U+000D and U+0020, stripped from both ends (fornax4j#1029's host-name step). */
internal fun String.stripAsciiWhitespace(): String = trim { it == ' ' || it in '\u0009'..'\u000D' }

/** Java's String.strip(): leading and trailing Character.isWhitespace removed (Kotlin's trim() also takes no-break spaces). */
internal fun String.stripWhitespace(): String = trim { Character.isWhitespace(it) }
