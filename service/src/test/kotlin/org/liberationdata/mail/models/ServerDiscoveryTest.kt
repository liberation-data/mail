package org.liberationdata.mail.models

import com.sun.net.httpserver.HttpServer
import org.fornax4j.api.internal.AccountHome
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.Collections
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.fornax4j.api.ServerDiscovery as Fornax4jDiscovery

/**
 * Discovery through fornax-api (SharedServer, ServerDiscovery), against a made-up server on loopback and a made-up
 * launcher, in this run's temp folders only: never a real Fornax4j server, never the real ~/.local/share/fornax or its
 * install record (fornax-api's account home is [TestAccountHome]'s, and build.gradle.kts keeps FORNAX_* and
 * XDG_DATA_HOME out of the tests).
 */
class ServerDiscoveryTest {
    private val dir: Path = Files.createTempDirectory("fornax-discovery")
    private val token = "kM3vSECRETtokenDoNotLog_abcdefghijklmnopqrstu"
    private val logs: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val home: Path = TestAccountHome.HOME
    private val install: Path = home.resolve(".local/share/fornax")
    /** What the launcher was run with, one line a run. */
    private val launched: Path = dir.resolve("launched.txt")

    /** The made-up server: answers the attestation for [serving]'s token while [attesting], and GET /v1/info with it. */
    @Volatile private var serving = token
    private val attestor get() = FakeAttestor(serving)
    @Volatile private var attesting = true
    @Volatile private var version = "0.4.11"
    /** Whether the made-up server proves itself only while its discovery file is there, with the version in it. */
    @Volatile private var followsFile = false
    /** Whether it can be asked to stop (POST /v1/shutdown, from 0.4.11). */
    @Volatile private var stops = false
    @Volatile private var health = """{"status": "ok"}"""
    @Volatile private var models: String? = null
    /** Every request: its path, and its Authorization header. */
    private val asked = ConcurrentLinkedQueue<Pair<String, String?>>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newVirtualThreadPerTaskExecutor()
        createContext("/") { ex ->
            ex.use {
                val auth = ex.requestHeaders.getFirst("Authorization")
                asked += ex.requestURI.path to auth
                // Following its file: it proves itself only while its discovery file is there, and says the version in it.
                val listed = if (followsFile) Fornax4jDiscovery.read(file).orElse(null) else null
                if (attesting && (!followsFile || listed != null)) attestor.answer(ex.requestHeaders)?.let { ex.responseHeaders.add("X-Desk-Attestation", it) }
                val (status, body) = when {
                    ex.requestURI.path == "/health" -> 200 to health
                    auth != "Bearer $serving" -> 401 to """{"error": {"message": "a key is needed", "type": "x", "param": null, "code": "invalid_api_key"}}"""
                    ex.requestURI.path == "/v1/info" -> 200 to """{"version": "${listed?.version() ?: version}"}"""
                    ex.requestURI.path == "/v1/models" && models != null -> 200 to models!!
                    // Asked to stop: a server from 0.4.11 on answers 202 and goes, its discovery file deleted; one older, 404.
                    ex.requestURI.path == "/v1/shutdown" && ex.requestMethod == "POST" && stops -> {
                        Thread.ofVirtual().start { Thread.sleep(200); Files.deleteIfExists(file) }
                        202 to "{}"
                    }
                    else -> 404 to "{}"
                }
                val out = body.toByteArray()
                ex.sendResponseHeaders(status, out.size.toLong())
                ex.responseBody.write(out)
            }
        }
        start()
    }
    private val port = server.address.port

    @BeforeTest
    fun neverTheRealFornax4j() {
        // fornax-api's own idea of the account's home, and so of its install record and shared server: this run's.
        assertEquals(home.toString(), AccountHome.home())
        // And its `/` for the machine's install record: this run's too, never /usr/share.
        assertEquals(TestAccountHome.ROOT.toString(), AccountHome.systemRoot())
        assertFalse(TestAccountHome.MACHINE_RECORD.startsWith(Path.of("/usr")))
        assertFalse(home.startsWith(Path.of(System.getProperty("user.home"))), "the tests' account home is in the real home")
        for (name in listOf("FORNAX_DATA_DIR", "FORNAX_SERVER_COMMAND", "FORNAX_HOME", "FORNAX_BIN_DIR", "XDG_DATA_HOME"))
            assertNull(System.getenv(name), "$name reaches the tests")
        // The shared server's place, were a test to name none: under this run's account home too.
        assertTrue(Fornax4jDiscovery.dataDir().startsWith(home) || Files.exists(Path.of("/etc/fornax4j/shared-server.properties")))
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        // The account home is one for the whole run: what a test installed there goes.
        home.resolve(".local").toFile().deleteRecursively()
        TestAccountHome.ROOT.resolve("usr").toFile().deleteRecursively()
        logs.forEach { assertFalse(token in it, "token in the log: $it") }
        // The stale check never sends the token: it is a challenge the server answers.
        assertTrue(asked.filter { it.first == "/health" }.all { it.second == null }, "the token was sent to /health")
    }

    private fun discovery(env: Map<String, String> = emptyMap(), forAllUsers: List<Path> = emptyList()) =
        ServerDiscovery(dataDir = dir, env = env::get, startWithin = Duration.ofSeconds(10), log = { logs += it }, mayStart = true, forAllUsers = forAllUsers)

    /** The discovery file's path, as fornax-api has it for this machine. */
    private val file: Path get() = Fornax4jDiscovery.file(dir)

    private fun json(pid: Long = ProcessHandle.current().pid(), t: String = token, p: Int = port, v: String = version) =
        """{"format": 1, "url": "http://127.0.0.1:$p", "port": $p, "pid": $pid, "version": "$v", "token": "$t", "started": "2026-12-18T05:12:09Z", "pidStarted": "2026-12-18T05:12:07.412Z"}"""

    /** As the server writes it: owner-only (0600), in this machine's folder. */
    private fun write(text: String = json(), perms: String = "rw-------"): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, text).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString(perms)) }
    }

    /** A process that has ended: its pid names none. */
    private fun deadPid(): Long = ProcessBuilder("true").start().also { it.waitFor() }.pid()

    /**
     * A made-up launcher where install.sh puts a version, named by the install record as install.sh writes it: run, it
     * notes its arguments and runs [then] (by default, writes the discovery file of the made-up server, as a server
     * started by `fornax server --detach` would, and exits 0).
     */
    private fun installLauncher(then: String? = null, mode: String = "rwx------", recorded: String = "0.4.11"): Path {
        val prepared = Files.writeString(dir.resolve("prepared.json"), json())
        val bin = Files.createDirectories(install.resolve("fornax-cli-0.4.11/bin"))
        val launcher = bin.resolve("fornax")
        Files.writeString(launcher, """
            |#!/bin/sh
            |echo "${'$'}*" >> '$launched'
            |${then ?: "umask 077; mkdir -p '${file.parent}' && cp '$prepared' '$file' && exit 0"}
            |""".trimMargin())
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString(mode))
        Files.writeString(install.resolve("install.json"),
            """{"format": 1, "launcher": "$launcher", "version": "$recorded", "installedBy": "install.sh", "installedAt": "2026-12-23T01:02:03Z"}""")
        return launcher
    }

    /**
     * A made-up Fornax4j installed for all users, as Fornax4j Studio's rpm and deb install it: its launcher at
     * `<root>/usr/bin/fornax`, and the machine's install record naming it, both under the tests' stand-in for `/`
     * ([TestAccountHome.ROOT]). Run, the launcher notes its arguments and writes the made-up server's discovery file.
     */
    private fun installForAllUsers(recorded: String = "0.4.14"): Path {
        val prepared = Files.writeString(dir.resolve("prepared.json"), json())
        val launcher = Files.createDirectories(TestAccountHome.ROOT.resolve("usr/bin")).resolve("fornax")
        Files.writeString(launcher, """
            |#!/bin/sh
            |echo "rpm ${'$'}*" >> '$launched'
            |umask 077; mkdir -p '${file.parent}' && cp '$prepared' '$file' && exit 0
            |""".trimMargin())
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"))
        Files.createDirectories(TestAccountHome.MACHINE_RECORD.parent)
        Files.writeString(TestAccountHome.MACHINE_RECORD,
            """{"format": 1, "launcher": "$launcher", "version": "$recorded", "installedBy": "dnf", "installedAt": "2026-12-31T01:02:03Z"}""")
        return launcher
    }

    private fun runs(): List<String> = if (Files.exists(launched)) Files.readAllLines(launched) else emptyList()

    @Test
    fun `a server whose discovery file fornax-api believes, and which proves it holds the token, is running`() {
        write()
        val found = assertIs<Found.Running>(discovery().find())
        assertEquals(port, found.server.port)
        assertEquals("0.4.11", found.server.version)
        assertEquals(ProcessHandle.current().pid(), found.server.pid)
        assertEquals("Bearer $token", found.server.key.bearer())
        assertFalse(found.startedByMail)
        // Its version asked with the token, only after the proof.
        assertEquals(listOf("/health", "/v1/info"), asked.map { it.first })
        assertFalse(token in found.server.toString() || token in ServerDiscovery.words(found) || token in found.toString())
    }

    @Test
    fun `no file is no server, and a look that may not start one runs no launcher`() {
        installLauncher()
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), discovery().find())
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), discovery().find(Start.NEVER))
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `a stale file is never trusted - a dead pid, or a port whose process can't prove it holds the token - and is never deleted`() {
        write(json(pid = deadPid()))
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), discovery().find())
        // A dead pid is stale with no call.
        assertTrue(asked.isEmpty())
        write()
        attesting = false
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), discovery().find())
        // Challenged, never sent the token.
        assertEquals(listOf("/health" to null), asked.toList())
        assertTrue(Files.exists(file))
    }

    @Test
    fun `a file its group or others may read is not believed, nor one naming a server off this computer`() {
        write(perms = "rw-r--r--")
        assertIs<Found.NotRunning>(discovery().find())
        write(json().replace("127.0.0.1", "localhost"))
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(asked.isEmpty(), "asked a server fornax-api shouldn't have believed")
    }

    @Test
    fun `before each request the server found is proved again, and a restarted one or one that stops proving it is not the same`() {
        write()
        val d = discovery()
        val found = assertIs<Found.Running>(d.find()).server
        val before = asked.count { it.first == "/health" }
        assertTrue(d.stillRunning(found))
        assertEquals(before + 1, asked.count { it.first == "/health" }, "proved again, to a fresh challenge")
        attesting = false
        assertFalse(d.stillRunning(found))
        attesting = true
        // Restarted: a new token in the file (the server proves it holds the new one), so not the server found.
        val next = "nEwTOKENafterRestart_0123456789abcdefghijklm"
        serving = next
        write(json(t = next))
        assertFalse(d.stillRunning(found))
        // Gone: its pid dead.
        serving = token
        write(json(pid = deadPid()))
        assertFalse(d.stillRunning(found))
    }

    @Test
    fun `with none running, a look that may start one runs the launcher Fornax4j's install record names, and joins the server it starts`() {
        val launcher = installLauncher()
        val d = discovery()
        val found = assertIs<Found.Running>(d.find(Start.ALLOWED))
        assertTrue(found.startedByMail)
        assertEquals(port, found.server.port)
        val run = runs().single()
        assertTrue(run.startsWith("server --detach --wait "), run)
        assertTrue(run.endsWith("--data-dir $dir"), run)
        assertTrue(logs.any { "started the Fornax4j server" in it })
        // Found again later, by a look that may not start one: still the one Mail started; the launcher not run again.
        assertTrue(assertIs<Found.Running>(d.find()).startedByMail)
        assertEquals(1, runs().size)
        // Another server in its place (Mail's stopped, another started): not Mail's.
        val next = "nEwTOKENafterRestart_0123456789abcdefghijklm"
        serving = next
        val other = ProcessBuilder("sleep", "30").start()
        try {
            write(json(pid = other.pid(), t = next))
            assertFalse(assertIs<Found.Running>(d.find()).startedByMail)
        } finally {
            other.destroyForcibly()
        }
        assertTrue(Files.exists(launcher))
    }

    @Test
    fun `a service run by Mail's own tests (mail_test) starts none, even with Fornax4j installed`() {
        installLauncher()
        assertEquals("true", System.getProperty("mail.test"))
        val d = ServerDiscovery(dataDir = dir, env = emptyMap<String, String>()::get, log = { logs += it })
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), d.find(Start.ALLOWED))
        assertEquals(emptyList(), runs())
        // One running is still joined.
        write()
        assertIs<Found.Running>(d.find(Start.ALLOWED))
    }

    @Test
    fun `a service run by Mail's own tests, with no data directory named, never reads the account's shared server`() {
        // The account's shared server, as fornax-api finds it from the OS (here this run's account home): running.
        val shared = Fornax4jDiscovery.dataDir().toAbsolutePath()
        org.junit.jupiter.api.Assumptions.assumeTrue(shared.startsWith(home), "a machine config names the shared server's place")
        val sharedFile = Fornax4jDiscovery.file(shared)
        Files.createDirectories(sharedFile.parent)
        Files.writeString(sharedFile, json()).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-------")) }
        installLauncher()
        val d = ServerDiscovery(env = emptyMap<String, String>()::get, log = { logs += it })
        assertEquals(Found.NotRunning(ServerDiscovery.TESTS), d.find(Start.ALLOWED))
        assertFalse(d.stillRunning(FornaxServer(java.net.URI.create("http://127.0.0.1:$port"), port, ProcessHandle.current().pid(), "0.4.11", FornaxKey(token))))
        assertTrue(asked.isEmpty(), "asked the account's shared server")
        assertEquals(emptyList(), runs())
        // Outside the tests the same look joins it.
        assertIs<Found.Running>(ServerDiscovery(env = emptyMap<String, String>()::get, tests = false, mayStart = false).find())
    }

    @Test
    fun `a server already running is joined, not started`() {
        installLauncher()
        write()
        assertFalse(assertIs<Found.Running>(discovery().find(Start.ALLOWED)).startedByMail)
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `with no install, nothing is started, and Mail goes on without models`() {
        val found = assertIs<Found.NotRunning>(discovery().find(Start.ALLOWED))
        assertTrue(found.why.startsWith("Mail can't start Fornax4j: Fornax4j isn't installed"), found.why)
        // It looked only in this run's account home (install.json, then where install.sh puts the launcher), then at the
        // machine's install record under the tests' stand-in for `/`, never the real one.
        assertTrue(home.resolve(".local/share/fornax/install.json").toString() in found.why, found.why)
        assertTrue(TestAccountHome.MACHINE_RECORD.toString() in found.why, found.why)
        assertFalse(" /usr/share/fornax4j" in found.why, found.why)
        assertFalse(Path.of(System.getProperty("user.home"), ".local").toString() + "/" in found.why, found.why)
    }

    @Test
    fun `Fornax4j installed for all users with no record of it is said with its launcher, and never run (#805)`() {
        // As Fornax4j Studio's rpm and deb up to 0.4.13 put it at /usr/bin/fornax, writing no machine's record: here, a
        // made-up one in this run's account home.
        val bin = Files.createDirectories(home.resolve(".local/usr/bin"))
        val shared = Files.writeString(bin.resolve("fornax"), "#!/bin/sh\necho shared >> '$launched'\n")
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"))
        val d = discovery(forAllUsers = listOf(dir.resolve("none/fornax"), shared))
        val found = assertIs<Found.NotRunning>(d.find(Start.ALLOWED))
        assertEquals(Stuck.ALL_USERS to shared.toString(), found.stuck to found.launcher)
        // fornax-api's words still go to the log, as it looked only at the account's own places.
        assertTrue(found.why.startsWith("Mail can't start Fornax4j: Fornax4j isn't installed"), found.why)
        // Later looks say it too, and none runs it.
        assertEquals(Stuck.ALL_USERS, assertIs<Found.NotRunning>(d.find(Start.IF_CHANGED)).stuck)
        assertEquals(Stuck.ALL_USERS, assertIs<Found.NotRunning>(d.find()).stuck)
        assertEquals(emptyList(), runs())
        // One others could change isn't taken for an install, nor one gone.
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxrwx"))
        assertEquals(Found.NotRunning(found.why, Stuck.NOT_INSTALLED), d.find(Start.ALLOWED))
        Files.delete(shared)
        assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        // The account's own install, which fornax-api starts, comes first.
        Files.writeString(shared, "#!/bin/sh\n")
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwx------"))
        installLauncher()
        assertTrue(assertIs<Found.Running>(d.find(Start.ALLOWED)).startedByMail)
        assertEquals(1, runs().size)
    }

    @Test
    fun `Fornax4j installed for all users, found through the machine's install record, is started by itself (#805)`() {
        val launcher = installForAllUsers()
        // A launcher at a place for all users is there too, as the rpm puts it: the record's is the one started.
        val d = discovery(forAllUsers = listOf(launcher))
        assertEquals("0.4.14", d.installedVersion())
        val found = assertIs<Found.Running>(d.find(Start.ALLOWED))
        assertTrue(found.startedByMail)
        assertEquals(port, found.server.port)
        // Run once, by its own path, asked for a shared server in Mail's data directory.
        val run = runs().single()
        assertTrue(run.startsWith("rpm server --detach"), run)
        assertTrue("--data-dir $dir" in run, run)
        assertTrue(logs.any { "started the Fornax4j server" in it }, logs.toString())
        // A look that may not start one joins it, and says Mail started it.
        assertTrue(assertIs<Found.Running>(d.find()).startedByMail)
        assertEquals(1, runs().size)
    }

    @Test
    fun `the account's own launcher comes before the machine's install record, whose version then says nothing (#805)`() {
        installForAllUsers()
        // A launcher where install.sh puts one, with no record of the account's: fornax-api runs it first.
        val prepared = Files.writeString(dir.resolve("prepared.json"), json())
        val own = Files.createDirectories(home.resolve(".local/bin")).resolve("fornax")
        Files.writeString(own, "#!/bin/sh\necho \"own ${'$'}*\" >> '$launched'\numask 077; mkdir -p '${file.parent}' && cp '$prepared' '$file' && exit 0\n")
        Files.setPosixFilePermissions(own, PosixFilePermissions.fromString("rwx------"))
        val d = discovery()
        assertNull(d.installedVersion())
        assertTrue(assertIs<Found.Running>(d.find(Start.ALLOWED)).startedByMail)
        assertTrue(runs().single().startsWith("own server --detach"), runs().toString())
    }

    @Test
    fun `the machine's install record put in place while Mail is open is started by the next look (#805)`() {
        val d = discovery()
        assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        // Fornax4j Studio's rpm installed meanwhile: a change, so the next look starts it, once.
        installForAllUsers()
        assertTrue(assertIs<Found.Running>(d.find(Start.IF_CHANGED)).startedByMail)
        assertEquals(1, runs().size)
    }

    @Test
    fun `a machine's install record whose app has moved is passed over as fornax-api passes it, its version saying nothing (#805)`() {
        val launcher = installForAllUsers()
        // Its launcher is still there and runnable, but the app it names has gone: fornax-api passes the record over.
        val app = TestAccountHome.ROOT.resolve("opt/Fornax4j Studio")
        Files.writeString(TestAccountHome.MACHINE_RECORD,
            """{"format": 1, "launcher": "$launcher", "version": "0.4.10", "installedBy": "dnf", "app": "$app"}""")
        val d = discovery()
        assertNull(d.installedVersion())
        // Said as moved, not as an old install to update.
        val found = assertIs<Found.NotRunning>(d.find(Start.ALLOWED))
        assertEquals(Stuck.MOVED to app.toString(), found.stuck to found.app)
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `a launcher the machine's install record names that others could change is refused, never run, and said as installed (#805)`() {
        val launcher = installForAllUsers()
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwxrwxrwx"))
        val d = discovery()
        assertNull(d.installedVersion())
        val found = assertIs<Found.NotRunning>(d.find(Start.ALLOWED))
        assertEquals(Stuck.NOT_STARTED, found.stuck)
        assertTrue("refused the launcher the install record ${TestAccountHome.MACHINE_RECORD} names" in found.why, found.why)
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `a machine's install record others could change is refused, and its launcher never run (#805)`() {
        installForAllUsers()
        Files.setPosixFilePermissions(TestAccountHome.MACHINE_RECORD, PosixFilePermissions.fromString("rw-rw-rw-"))
        val found = assertIs<Found.NotRunning>(discovery().find(Start.ALLOWED))
        assertEquals(Stuck.NOT_INSTALLED, found.stuck)
        assertTrue("refused the install record ${TestAccountHome.MACHINE_RECORD}" in found.why, found.why)
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `an install whose app has moved is said as that, with where the app was, and started once the app writes its record again (#805)`() {
        // As Fornax4j Studio writes the account's record on each launch, naming its own folder: since moved.
        val app = home.resolve(".local/Applications/Fornax4j Studio.app")
        Files.createDirectories(install)
        Files.writeString(install.resolve("install.json"),
            """{"format": 1, "launcher": "${app.resolve("Contents/Resources/fornax")}", "version": "0.4.14", "installedBy": "studio", "app": "$app"}""")
        val d = discovery()
        val found = assertIs<Found.NotRunning>(d.find(Start.ALLOWED))
        assertEquals(Stuck.MOVED to app.toString(), found.stuck to found.app)
        // fornax-api's words, naming the record and the app, go to the log by their first line.
        assertTrue(found.why.startsWith("Mail can't start Fornax4j: no Fornax4j server is running, and the app the install record"), found.why)
        assertTrue(app.toString() in found.why, found.why)
        // Not followed, and not an install Mail can't say more of: no version, nothing run.
        assertNull(d.installedVersion())
        assertEquals(Stuck.MOVED, assertIs<Found.NotRunning>(d.find(Start.IF_CHANGED)).stuck)
        assertEquals(emptyList(), runs())
        // Opened again where it is now, it writes the record again: the next look starts it.
        installLauncher()
        assertTrue(assertIs<Found.Running>(d.find(Start.IF_CHANGED)).startedByMail)
        assertEquals(1, runs().size)
    }

    @Test
    fun `a link for all users is followed as fornax-api follows one, into no folder others could write (#805)`() {
        // As update-alternatives makes /usr/bin/fornax a link: to a launcher no one else could change, it is said by the link's name.
        val safe = Files.createDirectories(home.resolve(".local/opt/fornax"))
        val launcher = Files.writeString(safe.resolve("fornax"), "#!/bin/sh\necho linked >> '$launched'\n")
        Files.setPosixFilePermissions(launcher, PosixFilePermissions.fromString("rwx------"))
        val link = Files.createSymbolicLink(Files.createDirectories(home.resolve(".local/usr/bin")).resolve("fornax"), launcher)
        val d = discovery(forAllUsers = listOf(link))
        assertEquals(Stuck.ALL_USERS to link.toString(), assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).let { it.stuck to it.launcher })
        // In a folder its group could write, someone else could put their own in its place: not taken for an install.
        Files.setPosixFilePermissions(safe, PosixFilePermissions.fromString("rwxrwx---"))
        assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `Mail's own tests never look for an install for all users on the real machine (#805)`() {
        val d = ServerDiscovery(dataDir = dir, env = emptyMap<String, String>()::get, startWithin = Duration.ofSeconds(10), mayStart = true)
        assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        assertEquals(listOf(Path.of("/usr/bin/fornax"), Path.of("/usr/local/bin/fornax")), ServerDiscovery.FOR_ALL_USERS)
    }

    @Test
    fun `installed or updated while Mail is open, Fornax4j is started by itself, once for each change (#31)`() {
        val d = discovery()
        assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.IF_CHANGED)).stuck)
        // Installed, but from before a launcher could start a shared server: tried once, and said until it changes.
        installLauncher(then = "echo 'no such option' >&2; exit 2")
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find(Start.IF_CHANGED)).stuck)
        repeat(3) { assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find(Start.IF_CHANGED)).stuck) }
        assertEquals(1, runs().size)
        // Changed, but a look that may start none still starts none.
        installLauncher()
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find()).stuck)
        assertEquals(1, runs().size)
        assertTrue(assertIs<Found.Running>(d.find(Start.IF_CHANGED)).startedByMail)
        assertEquals(2, runs().size)
    }

    @Test
    fun `turning the link to the version installed is a change too, and one that ran and was stopped stays stopped (#31)`() {
        // As install.sh has it: current links to the version's folder, here with no record.
        val old = installLauncher(then = "exit 2").parent.parent
        Files.delete(install.resolve("install.json"))
        val current = Files.createSymbolicLink(install.resolve("current"), old)
        val d = discovery()
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        val new = Files.createDirectories(install.resolve("fornax-cli-0.4.12/bin")).resolve("fornax")
        Files.move(old.resolve("bin/fornax"), new)
        Files.writeString(new, Files.readString(new).replace("exit 2", "umask 077; mkdir -p '${file.parent}' && cp '${dir.resolve("prepared.json")}' '$file' && exit 0"))
        Files.delete(current)
        Files.createSymbolicLink(current, new.parent.parent)
        assertIs<Found.Running>(d.find(Start.IF_CHANGED))
        // Stopped, and installed anew: nobody asked for it.
        Files.delete(file)
        Files.writeString(new, "\n", java.nio.file.StandardOpenOption.APPEND)
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), d.find(Start.IF_CHANGED))
        assertEquals(2, runs().size)
    }

    @Test
    fun `another launcher recorded, the one that failed left as it was, is a change (#31)`() {
        // As install.sh run with another FORNAX_HOME leaves it: the record names the new one, the old one stays.
        val old = installLauncher(then = "exit 2")
        val d = discovery()
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        val new = Files.createDirectories(home.resolve(".local/elsewhere/bin")).resolve("fornax")
        Files.copy(old, new, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
        Files.writeString(new, Files.readString(old).replace("exit 2", "umask 077; mkdir -p '${file.parent}' && cp '${dir.resolve("prepared.json")}' '$file' && exit 0"))
        val record = install.resolve("install.json")
        Files.writeString(record, Files.readString(record).replace(old.toString(), new.toString()))
        assertIs<Found.Running>(d.find(Start.IF_CHANGED))
        assertEquals(2, runs().size)
    }

    @Test
    fun `an update put in place while a start is under way is a change too (#31)`() {
        val next = dir.resolve("next")
        val launcher = installLauncher()
        Files.move(launcher, next)
        installLauncher(then = "mv '$next' '$launcher'; exit 2")
        val d = discovery()
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        assertIs<Found.Running>(d.find(Start.IF_CHANGED))
        assertEquals(2, runs().size)
    }

    @Test
    fun `a server Mail can't use ran and was stopped, so it stays stopped, whatever is installed since (#31)`() {
        for (other in listOf("0.5.0", "0.3.16")) {
            val d = discovery()
            assertEquals(Stuck.NOT_INSTALLED, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
            write()
            version = other
            d.find(Start.IF_CHANGED)
            Files.delete(file)
            installLauncher()
            assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), d.find(Start.IF_CHANGED))
            assertEquals(emptyList(), runs())
            install.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a start after a change that fails in a way fornax-api has no name for isn't tried over and over (#31)`() {
        installLauncher(then = "exit 2")
        val d = discovery()
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).stuck)
        installLauncher()
        // The server it starts doesn't say its version (no JSON), and then goes.
        version = "\""
        assertNull(assertIs<Found.NotRunning>(d.find(Start.IF_CHANGED)).stuck)
        Files.delete(file)
        repeat(3) { assertEquals(Found.NotRunning(ServerDiscovery.NOT_RUNNING), d.find(Start.IF_CHANGED)) }
        assertEquals(2, runs().size)
    }

    @Test
    fun `a launcher there but refused, and one that fails, are installed and not started (#31)`() {
        Files.createDirectories(home.resolve(".local/bin"))
        val open = Files.writeString(home.resolve(".local/bin/fornax"), "#!/bin/sh\necho open >> '$launched'\n")
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"))
        assertEquals(Stuck.NOT_STARTED, assertIs<Found.NotRunning>(discovery().find(Start.ALLOWED)).stuck)
        assertEquals(emptyList(), runs())
        installLauncher(then = "exit 1")
        assertEquals(Stuck.NOT_STARTED, assertIs<Found.NotRunning>(discovery().find(Start.ALLOWED)).stuck)
    }

    @Test
    fun `FORNAX_SERVER_COMMAND, an override naming any program, makes Mail start none`() {
        installLauncher()
        val other = Files.writeString(dir.resolve("other"), "#!/bin/sh\necho other >> '$launched'\n")
        Files.setPosixFilePermissions(other, PosixFilePermissions.fromString("rwx------"))
        val found = discovery(mapOf("FORNAX_SERVER_COMMAND" to other.toString())).find(Start.ALLOWED)
        assertEquals(Found.NotRunning(ServerDiscovery.OVERRIDDEN), found)
        assertEquals(emptyList(), runs())
        // A server running is still joined.
        write()
        assertIs<Found.Running>(discovery(mapOf("FORNAX_SERVER_COMMAND" to other.toString())).find(Start.ALLOWED))
    }

    @Test
    fun `a recorded launcher others could change is refused, and never run`() {
        installLauncher(mode = "rwxrwxr-x")
        val found = assertIs<Found.NotRunning>(discovery().find(Start.ALLOWED))
        assertTrue("group" in found.why || "refused" in found.why, found.why)
        assertEquals(Stuck.NOT_STARTED, found.stuck, "it is installed")
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `a launcher that fails is no server, and only fornax-api's first line goes to the log, not what the launcher said`() {
        installLauncher(then = "echo 'the server says: secret-ish detail' >&2; exit 1")
        val found = assertIs<Found.NotRunning>(discovery().find(Start.ALLOWED))
        assertFalse("secret-ish" in found.why, found.why)
        assertFalse('\n' in found.why)
        discovery().findAndSay(null, Start.ALLOWED)
        assertTrue(logs.none { "secret-ish" in it }, logs.toString())
        assertEquals(2, runs().size)
    }

    @Test
    fun `an older Fornax4j that Mail starts is too old as well, and is started once`() {
        version = "0.4.10"
        installLauncher()
        // A record needn't say its version: only the server started does.
        val record = install.resolve("install.json")
        Files.writeString(record, Files.readString(record).replace("\"version\": \"0.4.11\", ", ""))
        assertFalse("version" in Files.readString(record))
        val d = discovery()
        repeat(2) { assertIs<Found.NotRunning>(d.find(Start.ALLOWED)).let { assertEquals(Stuck.TOO_OLD to "0.4.10", it.stuck to it.version) } }
        assertEquals(1, runs().size)
        // Updated and restarted: used, with nobody asking.
        version = "0.4.11"
        write()
        assertIs<Found.Running>(d.find(Start.IF_CHANGED))
        assertEquals(1, runs().size)
    }

    @Test
    fun `an older Fornax4j the install record names is never started, and its update is, by itself (#663)`() {
        installLauncher(recorded = "0.4.10")
        val d = discovery()
        var found = d.findAndSay(null, Start.ALLOWED)
        repeat(2) { found = d.findAndSay(found, Start.IF_CHANGED) }
        assertIs<Found.NotRunning>(found).let { assertEquals(Stuck.TOO_OLD to null, it.stuck to it.version) }
        assertEquals(1, logs.size, logs.toString())
        assertEquals(emptyList(), runs())
        installLauncher()
        assertTrue(assertIs<Found.Running>(d.find(Start.IF_CHANGED)).startedByMail)
        assertEquals(1, runs().size)
    }

    @Test
    fun `an older launcher recorded that fornax-api wouldn't run doesn't stop the one it runs instead (#663)`() {
        val unusable = mapOf<String, (Path) -> Unit>(
            "gone" to { Files.delete(it) },
            "not executable" to { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-------")) },
            "a folder" to { Files.delete(it); Files.createDirectory(it) },
            "others could change it" to { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxrwxr-x")) },
        )
        for ((why, spoil) in unusable) {
            val recorded = installLauncher(recorded = "0.4.10")
            val other = Files.createDirectories(home.resolve(".local/bin")).resolve("fornax")
            Files.copy(recorded, other, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
            spoil(recorded)
            assertTrue(assertIs<Found.Running>(discovery().find(Start.ALLOWED), why).startedByMail, why)
            assertEquals(1, runs().size, why)
            Files.delete(launched)
            Files.delete(file)
            home.resolve(".local").toFile().deleteRecursively()
        }
    }

    @Test
    fun `of two install records, the version of the first counts, as fornax-api goes by it (#663)`() {
        // One where FORNAX_HOME points, beside the account's own, which comes first.
        val launcher = installLauncher(recorded = "0.4.10")
        val elsewhere = Files.createDirectories(home.resolve(".local/elsewhere"))
        Files.move(install.resolve("install.json"), elsewhere.resolve("install.json"))
        val env = mapOf("FORNAX_HOME" to elsewhere.toString())
        assertEquals(Stuck.TOO_OLD, assertIs<Found.NotRunning>(discovery(env).find(Start.ALLOWED)).stuck)
        assertEquals(emptyList(), runs())
        assertEquals(launcher, installLauncher())
        assertIs<Found.Running>(discovery(env).find(Start.ALLOWED))
        assertEquals(1, runs().size)
    }

    @Test
    fun `a server of a newer line needs an update of Mail, one older isn't used, and the server is left running`() {
        write()
        version = "0.5.0"
        assertEquals(Found.NeedsUpdate("0.5.0"), discovery().find())
        // Of the same line, but before the model for summaries was in its catalogue (#663).
        version = "0.4.10"
        write()
        assertIs<Found.NotRunning>(discovery().find()).let { assertEquals(Stuck.TOO_OLD to "0.4.10", it.stuck to it.version) }
        version = "0.3.16"
        assertIs<Found.NotRunning>(discovery().find()).also {
            assertTrue("older" in it.why, it.why)
            assertEquals(Stuck.TOO_OLD to "0.3.16", it.stuck to it.version)
        }
        version = "0.4.11"
        write()
        assertIs<Found.Running>(discovery().find())
        assertTrue(ServerDiscovery.newer("1.0.0"))
        assertTrue(ServerDiscovery.newer("0.5.0-SNAPSHOT"))
        assertFalse(ServerDiscovery.newer("0.4.12"))
        for (v in listOf("0.4.10", "0.4.0", "0.4.10-rc1")) assertTrue(ServerDiscovery.older(v), v)
        for (v in listOf("0.4.11", "0.4.12", "0.4.100", "0.5.0", "dev")) assertFalse(ServerDiscovery.older(v), v)
        assertFalse(ServerDiscovery.newer("dev"))
    }

    @Test
    fun `a server running that is too old is said as running, with a restart when the one installed will do (#752)`() {
        installLauncher()
        write(json(v = "0.4.10"))
        version = "0.4.10"
        val d = discovery()
        val found = assertIs<Found.NotRunning>(d.findAndSay(null))
        assertEquals(Stuck.TOO_OLD to "0.4.10", found.stuck to found.version)
        assertEquals("0.4.11", d.installedVersion())
        // One thing, and true: it runs, and is too old; never "no Fornax4j server running".
        assertEquals("Models: Fornax4j 0.4.10 is running, older than Mail uses (0.4.11); 0.4.11 is installed: restart Fornax4j to use it", logs.single())
        // With nothing later installed: an update, then a restart.
        installLauncher(recorded = "0.4.10")
        assertEquals("Models: Fornax4j 0.4.10 is running, older than Mail uses (0.4.11); update Fornax4j, then restart it", ServerDiscovery.words(d.find()))
        // And none running at all is still none running.
        Files.delete(file)
        assertTrue(ServerDiscovery.words(d.find()).startsWith("Models: no Fornax4j server running ("))
        assertEquals(emptyList(), runs())
    }

    @Test
    fun `asked to, Mail stops the server politely, with its token, and it is gone (#752)`() {
        followsFile = true
        stops = true
        write()
        val d = discovery()
        assertEquals(ProcessHandle.current().pid(), d.running()?.pid)
        assertEquals(Stopped.Gone, d.stop(Duration.ofSeconds(10)))
        assertEquals(listOf("Bearer $token"), asked.filter { it.first == "/v1/shutdown" }.map { it.second })
        assertNull(d.running())
        // None running: nothing to stop, and nothing is asked.
        assertEquals(Stopped.Gone, d.stop(Duration.ofSeconds(10)))
        assertEquals(1, asked.count { it.first == "/v1/shutdown" })
        assertTrue(logs.none { token in it })
    }

    @Test
    fun `a server from before stop is left running, named by its process, never killed (#752)`() {
        version = "0.4.10"
        write()
        val d = discovery()
        val stopped = assertIs<Stopped.TooOld>(d.stop(Duration.ofSeconds(10)))
        assertEquals(ProcessHandle.current().pid(), stopped.pid)
        assertEquals(ServerDiscovery.processName(stopped.pid), stopped.process)
        assertTrue(Files.exists(file))
        assertIs<Found.NotRunning>(d.find()).let { assertEquals("0.4.10", it.version) }
    }

    @Test
    fun `a server's login service is read from its cgroup (#752)`() {
        val cgroup = Files.writeString(dir.resolve("cgroup"), "0::/user.slice/user-1000.slice/user@1000.service/app.slice/fornax4j-0.4.service\n")
        assertEquals("fornax4j-0.4.service", ServerDiscovery.unitOf(1, cgroup))
        assertNull(ServerDiscovery.unitOf(1, Files.writeString(dir.resolve("cgroup2"), "0::/user.slice/user-1000.slice/session-2.scope\n")))
        assertNull(ServerDiscovery.unitOf(1, dir.resolve("none")))
        fun unit(line: String) = ServerDiscovery.unitOf(1, Files.writeString(dir.resolve("cgroup-x"), "$line\n"))
        // `fornax server --detach`'s own transient unit, named for its data directory: shown as a command, so only one of
        // Fornax4j's own names, whole, under the user's service manager (`systemctl --user`).
        assertEquals("fornax4j-0.4-0123abcd.service", unit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/fornax4j-0.4-0123abcd.service"))
        assertNull(unit("0::/system.slice/fornax4j-0.4.service"))
        assertNull(unit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/myfornax4j-0.4.service"))
        assertNull(unit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/fornax4j-0.4.service.d/x.scope"))
        assertNull(unit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/fornax4j-0.4;rm -rf ~.service"))
        assertNull(unit("0::/user.slice/user-1000.slice/user@1000.service/app.slice/fornax4j-\$(id).service"))
        assertTrue(ServerDiscovery.later("0.4.11", "0.4.10"))
        // A release is later than its own pre-release, and a pre-release no later than its release.
        assertTrue(ServerDiscovery.later("0.4.11", "0.4.11-rc.1"))
        assertFalse(ServerDiscovery.later("0.4.11-rc.1", "0.4.11"))
        assertFalse(ServerDiscovery.later("0.4.11-rc.2", "0.4.11-rc.1"))
        assertTrue(ServerDiscovery.later("0.4.12-rc.1", "0.4.11"))
        assertTrue(ServerDiscovery.later("0.4.100", "0.4.11"))
        assertTrue(ServerDiscovery.later("1.0.0", "0.9.9"))
        for ((a, b) in listOf("0.4.10" to "0.4.11", "0.4.11" to "0.4.11", "dev" to "0.4.10", "0.4.11" to "dev")) assertFalse(ServerDiscovery.later(a, b), "$a $b")
        for (v in listOf("0.4.11", "0.4.12")) assertTrue(ServerDiscovery.usable(v), v)
        for (v in listOf("0.4.10", "0.5.0", "dev")) assertFalse(ServerDiscovery.usable(v), v)
    }

    @Test
    fun `Restart stops the one running and starts the one installed, saying what it is doing first (#752)`() {
        followsFile = true
        stops = true
        installLauncher()
        write(json(v = "0.4.10"))
        health = """{"status": "ok", "gpu": {"vulkan:0": {"interactive_running": 1, "background_parked": 1, "batch_waiting": 3}}}"""
        models = """{"data": [{"id": "gemma4-e4b-q4", "title": "gemma-4-E4B-it-Q4_K_M", "state": {"status": "loaded"}}, {"id": "qwen3-8b", "state": {"status": "downloading"}}, {"id": "x", "state": {"status": "on-disk"}}]}"""
        val d = discovery()
        val models = FornaxModels(d, log = { logs += it })
        val restart = FornaxRestart(models, d, stopWithin = Duration.ofSeconds(10), log = { logs += it })
        assertTrue(models.status(check = true).restart)
        val offered = restart.look(offer = true)
        assertEquals(RestartView(RestartView.OFFERED, "0.4.10", "0.4.11", listOf("Gemma 4 E4B"), listOf("qwen3-8b"), 2), offered)
        assertTrue(restart.start())
        val until = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (restart.now().state in setOf(RestartView.STOPPING, RestartView.STARTING) && System.nanoTime() < until) Thread.sleep(50)
        assertEquals(RestartView(RestartView.RESTARTED, "0.4.10", "0.4.11"), restart.now())
        assertEquals(1, runs().size)
        val now = models.status()
        assertEquals(ModelsStatus.RUNNING to "0.4.11", now.state to now.version)
        assertFalse(now.restart)
        assertTrue(now.startedByMail)
        // Said as it ended for a while, and none offered when asked afresh.
        assertEquals(RestartView.RESTARTED, restart.look().state)
        assertEquals(RestartView.NONE, restart.look(offer = true).state)
        assertFalse(restart.start())
    }

    @Test
    fun `a restart of a server too old to be asked to stop says to stop it, and starts nothing (#752)`() {
        followsFile = true
        installLauncher()
        write(json(v = "0.4.10"))
        val d = discovery()
        val models = FornaxModels(d)
        val restart = FornaxRestart(models, d, stopWithin = Duration.ofSeconds(10))
        assertTrue(restart.start())
        val until = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (restart.now().state == RestartView.STOPPING && System.nanoTime() < until) Thread.sleep(50)
        val said = restart.now()
        assertEquals(RestartView.STOP_YOURSELF to ProcessHandle.current().pid(), said.state to said.pid)
        assertEquals(emptyList(), runs())
        assertTrue(Files.exists(file))
    }

    @Test
    fun `the log says what changed, never the token`() {
        val d = discovery()
        val none = d.findAndSay(null)
        write()
        val running = d.findAndSay(none)
        d.findAndSay(running)
        assertEquals(2, logs.size, logs.toString())
        assertTrue(logs.last().startsWith("Models: Fornax4j 0.4.11 (pid "), logs.last())
    }

    @Test
    fun `the key is hidden, sent only as a Bearer header, and compared whole`() {
        val key = FornaxKey(token)
        assertEquals("FornaxKey[hidden]", key.toString())
        assertTrue(key.sameAs(token))
        assertFalse(key.sameAs(token.dropLast(1)))
        val refused = runCatching { FornaxKey("bad key\r\nX: y") }.exceptionOrNull()
        assertIs<IllegalArgumentException>(refused)
        assertFalse("bad key" in refused.message!!)
    }
}
