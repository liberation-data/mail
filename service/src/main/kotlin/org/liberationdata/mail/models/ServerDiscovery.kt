package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.channels.SeekableByteChannel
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
 * (liberation-data/fornax#939, part 1, with its hosts/ layout; binding):
 *
 *   - server.json is in this machine's folder in the data directory's hosts folder, <data dir>/hosts/<host>/server.json,
 *     so a host folder never shares a name with the server's own folders (plugins/, videos/; pins stay in the data
 *     directory itself). No release had another layout, so neither <data dir>/<host>/server.json nor
 *     <data dir>/server.json is ever read. The data directory: FORNAX_DATA_DIR when set (and not blank), else
 *     $XDG_DATA_HOME/fornax/server (XDG_DATA_HOME only when absolute) or ~/.local/share/fornax/server on Linux and
 *     others, ~/Library/Application Support/fornax/server on macOS, %LOCALAPPDATA%\fornax\server (or
 *     %USERPROFILE%\AppData\Local\fornax\server) on Windows. <host> is the OS host name, as gethostname() gives it,
 *     never looked up in DNS ([osHostName]; not on Windows yet, fornax4j#1029), normalised ([normalizeHost]); one that
 *     can't be read at all is no server (never `localhost`, never HOSTNAME).
 *   - Only "format": 1 is read. A newer format is a Fornax4j this Mail can't read ("Mail needs an update"); a missing
 *     file, another format or a damaged one is no server. Fields this reader doesn't know are ignored.
 *   - Other users on this computer are kept out as OpenSSH's StrictModes keeps them out of ~/.ssh, by the rule
 *     fornax-api's own reader holds to (its shared StrictModes; fornax4j PR #1041, for issue #1039): the <host> folder's
 *     path is resolved name by name as the kernel resolves it, and every folder a name is looked up in, from / down
 *     (hosts/ among them: <host> is looked up in it), and every link followed (in a link's
 *     target too), has to be the user's or root's and writable by neither its group nor others; a sticky folder (as
 *     /tmp) is passed through, as there only an entry's owner can rename it, and that entry is checked next ([walk]).
 *     The <host> folder itself has to be the user's (not root's) and writable by neither group nor others, sticky or
 *     not ([ownFolder]). Then no other user can rename, replace or add anything on the path. A refusal names the folder
 *     or link and, where a chmod fixes it, the chmod ("… that group can write: …; chmod g-w …"). A group-writable folder
 *     (umask 002) is refused, as ssh refuses it: no group-membership heuristics. A relative data directory is taken from
 *     the working folder, and walked like any other.
 *   - It is then read through the <host> folder's real path, opened without following a link, at most 64 KiB, on one
 *     worker thread and within 2 s ([READ_TIMEOUT_MS]; the folder checks run there too): a hung network mount, or a FIFO
 *     left there, would otherwise block forever. One that takes longer is no server ("could not be read in time"), and
 *     while it is still stuck no other read is started (the same reason), so at most one thread is ever stuck; once it
 *     ends, discovery goes on as before.
 *   - A file is believed only when it is a regular file of this user's that neither group nor others may read or write
 *     (the server writes it 0600), the same file (file key and modification time) before and after the read, and its url is http on a literal loopback address with a port that matches `port` and nothing after it, its token
 *     RFC 6750's b64token, its pid at least 1, and `version` and `started` (an ISO-8601 instant) are there. Then the stale check: a
 *     dead pid is stale, with no call; otherwise the process at the url has to prove it holds the key ([Attestation]),
 *     within 2 s, before the key is ever sent, and again before every request that carries it. `pidStarted` is informational (start times move with wall-clock steps and
 *     differ across pid namespaces): read for the log, never compared; one that isn't an ISO-8601 instant is a damaged
 *     file. Mail never deletes the file (the next server overwrites it under its lock), and never starts a server.
 *
 * The key is never logged, never put in a URL and never given to the app: [FornaxKey.toString] hides it, and only
 * [FornaxModels] sends it, as the Bearer header, to the loopback URL the file names, once that server has attested.
 * Which key is used is [ServerCredentials]' choice (the file's token today; Mail's own key with fornax4j#940).
 *
 * To be replaced by fornax-api's ServerDiscovery reader, and its StrictModes checks, once a fornax-api with them is on
 * Maven Central (fornax-api 0.4.4, the latest there, has neither; https://github.com/liberation-data/fornax4j/pull/1041, for
 * issue #1039). Until then [walk] and [ownFolder] follow fornax-api's StrictModes.walk and StrictModes.ownFolder, refusals
 * worded alike, and the checks on the file's fields follow its ServerDiscovery.parse. fornax-api's reader says only
 * "no server"; Mail's refusals give a reason, which it will take from the reason-giving method of
 * https://github.com/liberation-data/fornax4j/issues/1042 once it switches.
 */

/** A Fornax4j server found running on this computer. [key] is a secret: never logged, never sent to the app. */
class FornaxServer(
    val url: URI, val port: Int, val pid: Long, val version: String, internal val key: FornaxKey, val started: String,
    /** When its process started, as the file says: informational only (for the log), never what it is checked by. */
    val pidStarted: Instant? = null,
) {
    override fun toString() = "Fornax4j $version (pid $pid, port $port${pidStarted?.let { ", process started $it" } ?: ""})"
}

/** Who owns a file, folder or link: [uid] is what is checked, [name] what a refusal says. */
data class Owner(val uid: Int, val name: String)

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
    private val home: String = accountHome(),
    /** This process's user, as the kernel has it ([processUid]); -1 where it can't be found, and then only root is trusted. */
    private val uid: Int = processUid(),
    /** This machine's host name, as gethostname() gives it, before [normalizeHost] (replaced in tests). */
    private val hostName: () -> String? = { osHostName(osName) },
    /** Whether a process is alive (ProcessHandle; replaced in tests). */
    private val pidAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
    /** Which key Mail sends the server a file names (fornax4j#940 replaces the default). */
    private val credentials: ServerCredentials = ServerCredentials.DISCOVERY_TOKEN,
    /** Whether the process at the url proves it holds the key, within 2 s ([Attestation.attests]; replaced in tests). */
    private val attest: (URI, FornaxKey) -> Boolean = { url, key -> Attestation.attests(url, key) },
    private val log: (String) -> Unit = {},
    /** Reads up to [MAX_BYTES] + 1 bytes of server.json from what `open` opens ([readCapped]; replaced in tests). */
    private val read: (open: () -> SeekableByteChannel) -> ByteArray = { readCapped(it()) },
    /** Who owns a file, folder or link, not following a link ([unixOwner]; replaced in tests, which can't chown). */
    private val ownerOf: (Path) -> Owner = ::unixOwner,
) {
    /** Refuses anything after the document, as fornax-api's Json.parse does (Jackson otherwise ignores it). */
    private val json = jacksonObjectMapper().enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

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
     * <data dir>/hosts/<host>/server.json: the host name is read each time (it is cheap, and it can change). Null when it can't
     * be read at all: not `localhost`, whose folder may be another machine's (a data directory shared over NFS).
     */
    fun file(): Path? = runCatching { hostName() }.getOrNull()?.let { dataDir().resolve(HOSTS).resolve(normalizeHost(it)).resolve("server.json") }

    /** Reads the file and checks the server it names is the one answering. Never writes or deletes anything. */
    fun find(): Found {
        if (osName.lowercase(Locale.ROOT).startsWith("windows")) return Found.NotRunning(WINDOWS_UNSUPPORTED)
        val named = file() ?: return Found.NotRunning(NO_HOST_NAME)
        // Folders checked, then read, within 2 s (a hung network mount, or a FIFO, would block forever).
        val bytes = try { readInTime(named) } catch (e: NotBelieved) { return Found.NotRunning(e.why) }
        // UTF-8, as fornax-api decodes it: never Jackson's guess at UTF-16 or UTF-32 from the bytes.
        val node: JsonNode = runCatching { json.readTree(String(bytes, Charsets.UTF_8)) }.getOrNull()?.takeIf { it.isObject }
            ?: return Found.NotRunning("server.json unreadable")
        val format = node.get("format")
        if (format == null || !format.isIntegralNumber) return Found.NotRunning("server.json has no format")
        // Jackson's asInt and asLong wrap a number too big for them (2^32 + 1 is 1): such a one is no server.
        if (!format.canConvertToInt()) return Found.NotRunning("server.json format ${format.asText()}")
        if (format.asInt() > FORMAT) return Found.NeedsUpdate(format.asInt())
        if (format.asInt() != FORMAT) return Found.NotRunning("server.json format ${format.asInt()}")
        val url = node.get("url")?.takeIf { it.isTextual }?.asText()?.let { runCatching { URI(it) }.getOrNull() }
        val pid = node.get("pid")?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
        val token = node.get("token")?.takeIf { it.isTextual }?.asText()
        val version = node.get("version")?.takeIf { it.isTextual }?.asText()
        val started = node.get("started")?.takeIf { it.isTextual }?.asText()
        // Every field fornax-api's parse requires: without one, no server.
        if (url == null || pid == null || token == null || version == null || started == null) return Found.NotRunning("server.json incomplete")
        if (pid < 1) return Found.NotRunning("server.json's pid isn't a process's")
        // The token goes into a header as it is: one that isn't RFC 6750's b64token (a server never writes one) could break
        // the request, or add a header to it (fornax-api's parse refuses it the same).
        if (!B64TOKEN.matches(token)) return Found.NotRunning("server.json's token isn't a bearer token")
        if (runCatching { Instant.parse(started) }.isFailure) return Found.NotRunning("server.json's started unreadable")
        // Always loopback, by the contract: a file naming anywhere else is not believed, so the key never leaves this computer.
        if (url.scheme != "http" || url.host !in LOOPBACK || url.rawUserInfo != null || url.port !in 1..65535) return Found.NotRunning("server.json names a server not on this computer")
        // Nothing after the port, as fornax-api's parse has it: a client appends paths to the url, and a fragment would
        // swallow "/health". Refused, never cut down to a url the file didn't name.
        if (!url.rawPath.isNullOrEmpty() || url.rawQuery != null || url.rawFragment != null)
            return Found.NotRunning("server.json's url isn't a server's: it has more than a scheme, host and port")
        val port = node.get("port")?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt()
        if (port != url.port) return Found.NotRunning("server.json's port isn't its url's")
        val pidStarted = node.get("pidStarted")?.let { f -> f.takeIf { it.isTextual }?.asText()?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return Found.NotRunning("server.json's pidStarted unreadable") }
        if (!pidAlive(pid)) return Found.NotRunning("stale server.json: pid $pid is gone")
        val key = runCatching { credentials.keyFor(token) }.getOrNull() ?: return Found.NotRunning("Mail has no key for this server")
        val server = FornaxServer(
            url = URI(url.scheme, null, url.host, url.port, null, null, null),
            port = port,
            pid = pid,
            version = version,
            key = key,
            started = started,
            pidStarted = pidStarted,
        )
        // The key is sent only after this: whatever answers at the port has to prove it holds it first.
        if (!runCatching { attest(server.url, key) }.getOrDefault(false)) return Found.NotRunning("stale server.json: what answers at port $port didn't prove it is that server")
        return Found.Running(server)
    }

    /**
     * Whether [file] is this user's, and neither its group nor others may read or write it (fornax-api's ownerOnly).
     * fornax-api compares owner principals, this user's being the owner of a temp file it makes; Mail compares uids, which
     * is the same test on POSIX (a UnixUserPrincipal is its uid, its name looked up from it) for a JVM that isn't setuid,
     * where the uid a new file gets and getuid() agree. Only POSIX reaches here: Windows finds no server earlier.
     */
    private fun ownerOnly(file: Path): Boolean {
        if (ownerOf(file).uid != uid) return false
        val mode = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)
        return PosixFilePermission.GROUP_READ !in mode && PosixFilePermission.GROUP_WRITE !in mode &&
            PosixFilePermission.OTHERS_READ !in mode && PosixFilePermission.OTHERS_WRITE !in mode
    }

    /** Why server.json isn't believed, found as it is read ([readChecked]): for the log, never the key. */
    private class NotBelieved(val why: String) : Exception(why, null, false, false)

    /**
     * [readChecked] of [named] on [worker], waited for at most [READ_TIMEOUT_MS]. While an earlier read hasn't ended, none
     * is started: [NOT_READ_IN_TIME] at once, so however often discovery is asked, at most one thread is ever stuck.
     * fornax-api's reader (PR #1041) queues each read on its one thread instead, and on a timeout cancels and purges the
     * caller's task, so a task of a caller that gave up never runs later. Here none is ever queued behind a stuck read,
     * which gives the same, without each poll waiting 2 s. A timed-out task is not cancelled: that would mark it done
     * while its thread is still blocked (an open or stat ignores the interrupt), and the next read would queue behind it.
     */
    private fun readInTime(named: Path): ByteArray {
        val task = synchronized(this) {
            if (reading?.isDone == false) throw NotBelieved(NOT_READ_IN_TIME)
            worker.submit(Callable { readChecked(named) }).also { reading = it }
        }
        return try {
            task.get(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            throw NotBelieved(NOT_READ_IN_TIME)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw NotBelieved(NOT_READ_IN_TIME)
        } catch (e: ExecutionException) {
            throw e.cause as? NotBelieved ?: NotBelieved("server.json unreadable")
        }
    }

    /**
     * server.json's bytes, as fornax-api's reader takes them: through the <host> folder's real path once [ownFolder] says
     * no other user can change anything on the way; a regular file of this user's alone ([ownerOnly]), opened without
     * following a link, and the same file, with the same modification time and still this user's alone, after the read.
     * Off POSIX (no `unix` attributes) the path isn't walked.
     */
    private fun readChecked(named: Path): ByteArray {
        val abs = named.toAbsolutePath()
        val folder = abs.parent
        val file = try {
            if ("unix" in abs.fileSystem.supportedFileAttributeViews()) ownFolder(folder).resolve(abs.fileName) else abs
        } catch (e: Unsafe) {
            throw NotBelieved("the discovery folder $folder ${e.message}")
        } catch (e: AccessDeniedException) {
            throw NotBelieved("the discovery folder $folder can't be checked: ${e.file} can't be looked in")
        } catch (_: IOException) {
            throw NotBelieved(NO_FILE) // not there, not a folder, or links that loop (as the kernel's ELOOP)
        }
        val before = try { Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }
            catch (_: NoSuchFileException) { throw NotBelieved(NO_FILE) }
        if (!before.isRegularFile) throw NotBelieved("server.json isn't a regular file (a link, a folder or a FIFO)")
        if (!ownerOnly(file)) throw NotBelieved("server.json is another user's, or its group or others may read or write it")
        val bytes = read { Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS) }
        if (bytes.size > MAX_BYTES) throw NotBelieved("server.json unreadable")
        val after = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!after.isRegularFile || before.fileKey() != after.fileKey() || before.lastModifiedTime() != after.lastModifiedTime() || !ownerOnly(file))
            throw NotBelieved("server.json changed while it was read")
        return bytes
    }

    /** Why a folder or link on the way isn't safe, as a phrase after the folder's name (fornax-api's refusals' words). */
    private class Unsafe(why: String) : Exception(why, null, false, false)

    /**
     * fornax-api's StrictModes.walk: [path] resolved as the kernel resolves it, name by name, and every folder a name is
     * looked up in, and every link followed, checked as sshd's StrictModes does ([unsafeDirectory]; a link: root's or
     * this user's). Whoever else could write a folder on the path could rename what is in it and put their own folder,
     * holding their own file, in its place; whoever owns one could make it writable; whoever owns a link could point it
     * elsewhere. At most [MAX_LINKS] links are followed, as the kernel gives up past 40. Returns the real path.
     */
    private fun walk(path: Path): Path {
        val abs = path.toAbsolutePath()
        var at: Path = abs.root
        val names = ArrayDeque<String>().apply { abs.forEach { addLast(it.toString()) } }
        val checked = HashSet<Path>()
        var links = 0
        while (names.isNotEmpty()) {
            val n = names.removeFirst()
            if (n == ".") continue
            if (n == "..") { at.parent?.let { at = it }; continue } // at is real: no link
            if (checked.add(at)) unsafeDirectory(at)?.let { throw Unsafe(it) }
            val next = at.resolve(n)
            if (!Files.readAttributes(next, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isSymbolicLink) { at = next; continue }
            if (++links > MAX_LINKS) throw FileSystemException(abs.toString(), null, "too many levels of symbolic links")
            val owner = ownerOf(next)
            if (!trusted(owner.uid))
                throw Unsafe("has a symbolic link on its path, $next, that belongs to ${owner.name}, ${notTrusted()}: ${owner.name} could point it anywhere")
            val target = Files.readSymbolicLink(next)
            target.toList().asReversed().forEach { names.addFirst(it.toString()) }
            if (target.isAbsolute) at = target.root
        }
        return at
    }

    /**
     * fornax-api's StrictModes.ownFolder: the real path of [dir], the <host> folder, once it is reached by a safe path
     * ([walk]), is this user's (not root's), and neither its group nor others may write it, sticky or not.
     */
    private fun ownFolder(dir: Path): Path {
        val real = walk(dir)
        val owner = ownerOf(real)
        if (uid < 0 || owner.uid != uid)
            throw Unsafe("belongs to ${owner.name}, not ${System.getProperty("user.name")}: ${owner.name} could put $FOLDER_FILE of their own in it")
        val mode = mode(real)
        who(mode and GROUP_W != 0, mode and OTHERS_W != 0)?.let {
            throw Unsafe("can be written by $it, who could put $FOLDER_FILE of their own in it: chmod 700 $real")
        }
        return real
    }

    /**
     * fornax-api's StrictModes.unsafeDirectory: why a folder on the path ([walk]) isn't safe, or null when it is: root's
     * or this user's, and writable by neither group nor others unless sticky.
     */
    private fun unsafeDirectory(dir: Path): String? {
        val owner = ownerOf(dir)
        if (!trusted(owner.uid))
            return "has a directory on its path, $dir, that belongs to ${owner.name}, ${notTrusted()}: ${owner.name} could put a directory or file of their own in its place"
        val mode = mode(dir)
        val who = who(mode and GROUP_W != 0, mode and OTHERS_W != 0) ?: return null
        if (mode and STICKY != 0) return null
        return "has a directory on its path, $dir, that $who can write: they could put a directory or file of their own in its place; " +
            "chmod ${chmodWho(who)}-w $dir, or keep $FOLDER_FILE elsewhere"
    }

    /** Whether a folder or link owned by [owner] is trusted: root's, or this user's when known. */
    private fun trusted(owner: Int) = owner == 0 || (uid >= 0 && owner == uid)

    /** Who else is trusted, for a refusal. */
    private fun notTrusted() = if (uid < 0) "not root (this process's user can't be found here, so root alone is trusted)"
        else "not root or ${System.getProperty("user.name")}"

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
        /** The account's own home folder, which Fornax4j's Java takes whatever HOME says: the app names it where it gives this service another (#642, electron/service.cjs). */
        internal fun accountHome(property: (String) -> String? = System::getProperty): String = property("mail.account.home") ?: property("user.home")!!

        const val FORMAT = 1
        /** The data directory's folder that holds one folder per machine (fornax#939). */
        const val HOSTS = "hosts"
        /** The most of the file read: far more than a discovery file takes (fornax-api's limit too). */
        const val MAX_BYTES = 64 shl 10
        /** How long server.json's read is waited for: a discovery file is a few hundred bytes on a local disk. */
        const val READ_TIMEOUT_MS = 2_000L
        /** Why no server is found when server.json's read didn't end in time, or an earlier one still hasn't. */
        const val NOT_READ_IN_TIME = "server.json could not be read in time (is it a FIFO or on a hung file system?)"
        /** The sticky bit of unix:mode (01000): in such a folder only an entry's owner (or the folder's) can rename or remove it. */
        private const val STICKY = 0x200
        /** unix:mode's group-write (020) and others-write (02) bits. */
        private const val GROUP_W = 0x10
        private const val OTHERS_W = 0x2
        /** The most links followed resolving the path (Linux's own limit is 40). */
        private const val MAX_LINKS = 40
        /** What a refusal of the discovery folder calls a file in it (fornax-api's words). */
        private const val FOLDER_FILE = "a discovery file"
        /** Why no server is found when there is no discovery file (or no folder for it). */
        const val NO_FILE = "no server.json"
        /**
         * Loopback addresses, as literals only: a name such as `localhost` is resolved (hosts file, maybe DNS) once for
         * the attestation and again for each request, and could reach a different listener at the same port each time.
         */
        private val LOOPBACK = setOf("127.0.0.1", "[::1]")
        /** RFC 6750's b64token, fornax-api's parse's pattern for the token. */
        private val B64TOKEN = Regex("[A-Za-z0-9._~+/-]+=*")
        /** Why no server is found on Windows yet (once in the log: [findAndSay] says only changes). */
        const val WINDOWS_UNSUPPORTED = "not supported on Windows yet: its host name has to be read with GetComputerNameExW (fornax4j#1029)"
        /** Why no server is found when gethostname() can't be asked: its folder isn't known. */
        const val NO_HOST_NAME = "this computer's host name can't be read (neither /proc/sys/kernel/hostname nor /bin/hostname gives it), so where its server.json is isn't known"

        /**
         * A host name as the name of its folder in the data directory's hosts folder, the same in every language that reads the file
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

        /** Up to [MAX_BYTES] + 1 bytes of [channel], closed after. */
        internal fun readCapped(channel: SeekableByteChannel): ByteArray = channel.use { java.nio.channels.Channels.newInputStream(it).readNBytes(MAX_BYTES + 1) }

        /**
         * This process's user, as the kernel has it (getuid), or -1 where it can't be found: asked of the kernel rather
         * than found from a name, which another account could share on some systems (fornax-api's processUid).
         */
        fun processUid(): Int = try { com.sun.security.auth.module.UnixSystem().uid.toInt() }
            catch (_: LinkageError) { -1 } catch (_: RuntimeException) { -1 }

        /** Who owns [p], not following a link: its uid and, for a refusal, its name. */
        fun unixOwner(p: Path): Owner {
            val a = Files.readAttributes(p, "unix:uid,owner", LinkOption.NOFOLLOW_LINKS)
            return Owner(a["uid"] as Int, (a["owner"] as java.nio.file.attribute.UserPrincipal).name)
        }

        /** [path]'s unix:mode, not following a link. */
        private fun mode(path: Path): Int = Files.getAttribute(path, "unix:mode", LinkOption.NOFOLLOW_LINKS) as Int

        /** "group", "others" or "group and others"; null for neither. */
        private fun who(group: Boolean, others: Boolean): String? =
            if (group && others) "group and others" else if (group) "group" else if (others) "others" else null

        /** chmod's letters for [who]'s words. */
        private fun chmodWho(who: String) = when (who) { "group" -> "g"; "others" -> "o"; else -> "go" }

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
