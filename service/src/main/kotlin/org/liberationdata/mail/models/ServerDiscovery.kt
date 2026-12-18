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
import java.time.Duration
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
 *     server writes it 0600), its url is http on loopback with a port, its pid is alive and GET <url>/health with `Authorization: Bearer <token>` answers
 *     200 within 2 s. Otherwise it is stale and ignored. Mail never deletes it (the next server overwrites it under its
 *     lock), and never starts a server.
 *
 * The token is never logged, never put in a URL and never given to the app: [FornaxServer.toString] leaves it out, and
 * only [FornaxModels] sends it, as the Bearer header, to the loopback URL the file names.
 *
 * To be replaced by fornax-api's ServerDiscovery reader once it is on Maven Central (fornax-api 0.4.4, the latest
 * there, has none yet).
 */

/** A Fornax4j server found running on this computer. [token] is a secret: never logged, never sent to the app. */
class FornaxServer(val url: URI, val port: Int, val pid: Long, val version: String?, internal val token: String, val started: String?) {
    override fun toString() = "Fornax4j ${version ?: "(version unknown)"} (pid $pid, port $port)"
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
        if (!ownersAlone(file)) return Found.NotRunning("server.json is a link, another user's, or others may read it")
        val node: JsonNode = runCatching { json.readTree(file.toFile()) }.getOrNull()?.takeIf { it.isObject }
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
        val port = node.get("port")?.takeIf { it.isIntegralNumber }?.asInt() ?: url.port
        val server = FornaxServer(
            url = URI(url.scheme, null, url.host, url.port, null, null, null),
            port = port,
            pid = pid,
            version = node.get("version")?.takeIf { it.isTextual }?.asText(),
            token = token,
            started = node.get("started")?.takeIf { it.isTextual }?.asText(),
        )
        if (!pidAlive(pid)) return Found.NotRunning("stale server.json: pid $pid is gone")
        val status = runCatching { health(server.url, token) }.getOrNull()
        if (status != 200) return Found.NotRunning("stale server.json: health ${status ?: "gave no answer in 2 s"}")
        return Found.Running(server)
    }

    /** Whether [file] is a plain file of this user's that no one else may read or write. Not checked where there are no POSIX permissions (Windows). */
    private fun ownersAlone(file: Path): Boolean {
        val view = Files.getFileAttributeView(file, PosixFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS) ?: return true
        val attrs = runCatching { view.readAttributes() }.getOrNull() ?: return false
        return attrs.isRegularFile && attrs.owner().name == user &&
            attrs.permissions().none { it.name.startsWith("GROUP_") || it.name.startsWith("OTHERS_") }
    }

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
