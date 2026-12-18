package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.Locale

/*
 * Finding the Fornax4j server on this computer, by its discovery file, exactly as Fornax4j's contract says it
 * (liberation-data/fornax#939, part 1; binding):
 *
 *   - server.json is in the server's data directory: FORNAX_DATA_DIR when set (and not blank), else
 *     $XDG_DATA_HOME/fornax/server (XDG_DATA_HOME only when absolute) or ~/.local/share/fornax/server on Linux and
 *     others, ~/Library/Application Support/fornax/server on macOS, %LOCALAPPDATA%\fornax\server (or
 *     %USERPROFILE%\AppData\Local\fornax\server) on Windows.
 *   - Only "format": 1 is read. A newer format is a Fornax4j this Mail can't read ("Mail needs an update"); a missing
 *     file, another format or a damaged one is no server. Fields this reader doesn't know are ignored.
 *   - A file is believed only when it is this user's alone (POSIX: not a link, no group or other permissions; the
 *     server writes it 0600), its url is http on loopback with a port that matches `port`, its pid is alive and, when the
 *     file has `pidStarted` and the OS says when that pid started, started within 1 s of it (else the pid was reused: no
 *     call is made), and only then GET <url>/health with `Authorization: Bearer <token>` answers 200 within 2 s.
 *     Otherwise it is stale and ignored. A `pidStarted` that isn't an ISO-8601 instant is a damaged file. Mail never deletes it (the next server overwrites it under its
 *     lock), and never starts a server.
 *
 * The token is never logged, never put in a URL and never given to the app: [FornaxServer.toString] leaves it out, and
 * only [FornaxModels] sends it, as the Bearer header, to the loopback URL the file names.
 *
 * To be replaced by fornax-api's ServerDiscovery reader once it is on Maven Central (fornax-api 0.4.4, the latest
 * there, has none yet).
 */

/** A Fornax4j server found running on this computer. [token] is a secret: never logged, never sent to the app. */
class FornaxServer(
    val url: URI, val port: Int, val pid: Long, val version: String?, internal val token: String, val started: String?,
    /**
     * When the process [pid] started: the file's `pidStarted`, else as the OS said at discovery. Null where the OS doesn't
     * say when a process started: then only that the pid is alive is checked (a reused pid isn't caught).
     */
    internal val pidStarted: Instant? = null,
) {
    override fun toString() = "Fornax4j ${version ?: "(version unknown)"} (pid $pid, port $port${if (pidStarted == null) "; this system doesn't say when it started, so only its pid is checked" else ""})"
}

/** What discovery found. */
sealed interface Found {
    data class Running(val server: FornaxServer) : Found
    /** No server: no file, a damaged one, or a stale one ([why], for the log: never the token). */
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
    /** Whether a process is alive (ProcessHandle; replaced in tests). */
    private val pidAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    /** When a process started, or null when the OS doesn't say (ProcessHandle; replaced in tests). */
    private val pidStarted: (Long) -> Instant? = { pid -> ProcessHandle.of(pid).flatMap { it.info().startInstant() }.orElse(null) },
    /** GET <url>/health with the token as its Bearer header: its status, or null when it gave none within [HEALTH_WITHIN]. */
    private val health: (URI, String) -> Int? = ::healthStatus,
    private val log: (String) -> Unit = {},
) {
    private val json = jacksonObjectMapper()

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

    fun file(): Path = dataDir().resolve("server.json")

    /** Reads the file and checks the server it names is the one answering. Never writes or deletes anything. */
    fun find(): Found {
        val file = file()
        if (!Files.isRegularFile(file)) return Found.NotRunning("no server.json")
        // The server writes it owner-only (0600): one another user could have written or read is not believed.
        val before = ownersAlone(file) ?: return Found.NotRunning("server.json is a link, another user's, or others may read it")
        // Read without following a link, and believed only if the same file is still there, checked again, after.
        val bytes = runCatching { Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { java.nio.channels.Channels.newInputStream(it).readAllBytes() } }.getOrNull()
            ?: return Found.NotRunning("server.json unreadable")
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
        // Always loopback, by the contract: a file naming anywhere else is not believed, so the token never leaves this computer.
        if (url.scheme != "http" || url.host !in LOOPBACK || url.rawUserInfo != null || url.port !in 1..65535) return Found.NotRunning("server.json names a server not on this computer")
        val port = node.get("port")?.takeIf { it.isIntegralNumber }?.asInt()
        if (port != url.port) return Found.NotRunning("server.json's port isn't its url's")
        val filePidStarted = node.get("pidStarted")?.let { f -> f.takeIf { it.isTextual }?.asText()?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return Found.NotRunning("server.json's pidStarted unreadable") }
        if (!pidAlive(pid)) return Found.NotRunning("stale server.json: pid $pid is gone")
        val osPidStarted = runCatching { pidStarted(pid) }.getOrNull()
        if (filePidStarted != null && osPidStarted != null && !sameStart(filePidStarted, osPidStarted)) return Found.NotRunning("stale server.json: pid $pid is another process now")
        val server = FornaxServer(
            url = URI(url.scheme, null, url.host, url.port, null, null, null),
            port = port,
            pid = pid,
            version = node.get("version")?.takeIf { it.isTextual }?.asText(),
            token = token,
            started = node.get("started")?.takeIf { it.isTextual }?.asText(),
            pidStarted = osPidStarted?.let { filePidStarted ?: it },
        )
        val status = runCatching { health(server.url, token) }.getOrNull()
        if (status != 200) return Found.NotRunning("stale server.json: health ${status ?: "gave no answer in 2 s"}")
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

    /**
     * Whether [server], found earlier, is still the process that was found: its pid alive and, where the OS says when
     * it started, started then, within 1 s (not a later process given the same pid). Where the OS doesn't say (now or
     * at discovery), only that the pid is alive. Cheap: no file read, no request. Asked before each request, so a port
     * the server left, taken by another process, is never sent the token.
     */
    fun stillRunning(server: FornaxServer): Boolean = runCatching {
        pidAlive(server.pid) && (server.pidStarted == null || runCatching { pidStarted(server.pid) }.getOrNull().let { it == null || sameStart(it, server.pidStarted) })
    }.getOrDefault(false)

    /** Start times within 1 s of each other, as the contract compares them (the file's is to the millisecond). */
    private fun sameStart(a: Instant, b: Instant) = Duration.between(a, b).abs() <= Duration.ofSeconds(1)

    /** [find], saying in the log when what is found changes. */
    fun findAndSay(before: Found?): Found = find().also { now -> if (before == null || words(now) != words(before)) log(words(now)) }

    companion object {
        const val FORMAT = 1
        val HEALTH_WITHIN: Duration = Duration.ofSeconds(2)
        private val LOOPBACK = setOf("127.0.0.1", "localhost", "[::1]", "::1")
        private val http: HttpClient = HttpClient.newBuilder().connectTimeout(HEALTH_WITHIN).followRedirects(HttpClient.Redirect.NEVER).build()

        fun healthStatus(url: URI, token: String): Int? {
            val req = HttpRequest.newBuilder(url.resolve("/health")).timeout(HEALTH_WITHIN).header("Authorization", "Bearer $token").GET().build()
            val res = http.sendAsync(req, HttpResponse.BodyHandlers.discarding())
            return try {
                res.get(HEALTH_WITHIN.toMillis() + 250, java.util.concurrent.TimeUnit.MILLISECONDS).statusCode()
            } catch (e: InterruptedException) {
                res.cancel(true)
                Thread.currentThread().interrupt()
                null
            } catch (_: Exception) {
                res.cancel(true)
                null
            }
        }

        /** What was found, in the log's words: never the token. */
        fun words(f: Found): String = when (f) {
            is Found.Running -> "Models: ${f.server} on this computer"
            is Found.NotRunning -> "Models: no Fornax4j server running (${f.why})"
            is Found.NeedsUpdate -> "Models: Mail needs an update for this Fornax4j (discovery format ${f.format})"
        }
    }
}
