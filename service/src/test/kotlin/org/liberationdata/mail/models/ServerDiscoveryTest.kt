package org.liberationdata.mail.models

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Discovery by Fornax4j's contract (fornax#939), on temp folders only: never the real ~/.local/share/fornax. */
class ServerDiscoveryTest {
    private val dir: Path = Files.createTempDirectory("fornax-discovery")
    private val token = "kM3vSECRETtokenDoNotLog_abcdefghijklmnopqrstu"
    private val logs = mutableListOf<String>()
    private val healthAsked = mutableListOf<Pair<URI, String>>()
    private var healthAnswer: Int? = 200
    private var alive = true
    /** When the OS says the pid started (null: it doesn't say). */
    private var osStarted: java.time.Instant? = null

    private fun discovery(env: Map<String, String> = mapOf("FORNAX_DATA_DIR" to dir.toString()), os: String = "Linux", home: String = "/home/ada", user: String = System.getProperty("user.name")) =
        ServerDiscovery(
            env = env::get,
            osName = os,
            home = home,
            user = user,
            pidAlive = { alive },
            pidStarted = { osStarted },
            health = { url, t -> healthAsked += url to t; healthAnswer },
            log = { logs += it },
        )

    /** As the server writes it: owner-only (0600). */
    private fun write(text: String, perms: String = "rw-------"): Path =
        Files.writeString(dir.resolve("server.json"), text).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString(perms)) }

    private fun file(format: Any = 1, url: String = "http://127.0.0.1:54154", extra: String = "") = """
        {"format": $format, "url": "$url", "port": 54154, "pid": 41237, "version": "0.4.5",
         "token": "$token", "started": "2026-12-18T05:12:09Z"$extra}
    """.trimIndent()

    @AfterTest
    fun noTokenLogged() {
        logs.forEach { assertFalse(token in it, "token in the log: $it") }
    }

    @Test
    fun `linux follows XDG_DATA_HOME only when it is absolute`() {
        assertEquals(Path.of("/data/fornax/server/server.json"), discovery(mapOf("XDG_DATA_HOME" to "/data")).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/server.json"), discovery(mapOf("XDG_DATA_HOME" to "data")).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/server.json"), discovery(mapOf("XDG_DATA_HOME" to " ")).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/server.json"), discovery(emptyMap()).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/server.json"), discovery(emptyMap(), os = "FreeBSD").file())
    }

    @Test
    fun `macOS and Windows have their own places`() {
        assertEquals(Path.of("/Users/ada/Library/Application Support/fornax/server/server.json"),
            discovery(mapOf("XDG_DATA_HOME" to "/data"), os = "Mac OS X", home = "/Users/ada").file())
        assertEquals(Path.of("C:\\Users\\ada\\AppData\\Local", "fornax", "server", "server.json"),
            discovery(mapOf("LOCALAPPDATA" to "C:\\Users\\ada\\AppData\\Local"), os = "Windows 11", home = "C:\\Users\\ada").file())
        assertEquals(Path.of("D:\\ada", "AppData", "Local", "fornax", "server", "server.json"),
            discovery(mapOf("USERPROFILE" to "D:\\ada"), os = "Windows 11", home = "C:\\Users\\ada").file())
        assertEquals(Path.of("C:\\Users\\ada", "AppData", "Local", "fornax", "server", "server.json"),
            discovery(emptyMap(), os = "Windows 11", home = "C:\\Users\\ada").file())
    }

    @Test
    fun `FORNAX_DATA_DIR moves the whole folder on every system, and blank is unset`() {
        for (os in listOf("Linux", "Mac OS X", "Windows 11")) {
            assertEquals(Path.of("/elsewhere/server.json"),
                discovery(mapOf("FORNAX_DATA_DIR" to "/elsewhere", "XDG_DATA_HOME" to "/data", "LOCALAPPDATA" to "/local"), os = os).file())
        }
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/server.json"), discovery(mapOf("FORNAX_DATA_DIR" to "  ")).file())
    }

    @Test
    fun `a format 1 file whose server answers is a running server`() {
        write(file())
        val found = assertIs<Found.Running>(discovery().find())
        assertEquals(URI("http://127.0.0.1:54154"), found.server.url)
        assertEquals("0.4.5", found.server.version)
        assertEquals(41237L, found.server.pid)
        assertEquals(token, found.server.token)
        assertFalse(token in found.server.toString())
        assertFalse(token in found.toString())
        // Health is asked of the file's URL, with its token: the token is a header, never in the URL.
        assertEquals(listOf(URI("http://127.0.0.1:54154") to token), healthAsked)
    }

    @Test
    fun `fields it doesn't know are ignored`() {
        write(file(extra = """, "brandNew": {"nested": [1, 2]}, "another": "x""""))
        assertIs<Found.Running>(discovery().find())
    }

    @Test
    fun `a newer format needs an update, and anything else is no server`() {
        write(file(format = 2))
        assertEquals(Found.NeedsUpdate(2), discovery().find())
        for (bad in listOf(file(format = 0), file(format = "\"1\""), file(format = "1.5"), "{not json", "[1]", "", """{"url": "http://127.0.0.1:1"}""",
            """{"format": 1, "url": "http://127.0.0.1:1", "pid": 1}""", """{"format": 1, "url": "http://127.0.0.1:1", "token": "t"}""")) {
            write(bad)
            assertIs<Found.NotRunning>(discovery().find(), bad)
        }
        assertTrue(healthAsked.isEmpty())
    }

    @Test
    fun `no file is no server`() {
        assertIs<Found.NotRunning>(discovery().find())
    }

    @Test
    fun `a dead pid is stale, and health is not asked`() {
        write(file())
        alive = false
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(healthAsked.isEmpty())
    }

    @Test
    fun `health that refuses the token or doesn't answer is stale`() {
        write(file())
        healthAnswer = 401
        assertIs<Found.NotRunning>(discovery().find())
        healthAnswer = null
        assertIs<Found.NotRunning>(discovery().find())
        healthAnswer = 500
        assertIs<Found.NotRunning>(discovery().find())
    }

    @Test
    fun `a file naming a server off this computer is not believed, and its token goes nowhere`() {
        for (url in listOf("http://example.com:54154", "https://127.0.0.1:54154", "http://10.0.0.2:54154", "http://user@127.0.0.1:54154")) {
            write(file(url = url))
            assertIs<Found.NotRunning>(discovery().find(), url)
        }
        assertTrue(healthAsked.isEmpty())
        write(file(url = "http://localhost:54154/some/path?x=1"))
        assertEquals(URI("http://localhost:54154"), assertIs<Found.Running>(discovery().find()).server.url)
    }

    @Test
    fun `a url with no port or one out of range is not believed, and IPv6 loopback is`() {
        for (url in listOf("http://127.0.0.1", "http://127.0.0.1:0", "http://127.0.0.1:65536", "http://127.0.0.1:99999")) {
            write(file(url = url))
            assertIs<Found.NotRunning>(discovery().find(), url)
        }
        assertTrue(healthAsked.isEmpty())
        write(file(url = "http://[::1]:54154"))
        assertEquals(URI("http://[::1]:54154"), assertIs<Found.Running>(discovery().find()).server.url)
    }

    @Test
    fun `a file others may read or write, another user's, or a link is not believed, and its token goes nowhere`() {
        for (perms in listOf("rw-r-----", "rw----r--", "rw-rw-rw-")) {
            write(file(), perms)
            assertIs<Found.NotRunning>(discovery().find(), perms)
        }
        write(file())
        assertIs<Found.NotRunning>(discovery(user = "someone-else").find())
        val real = Files.move(dir.resolve("server.json"), Files.createTempDirectory("fornax-elsewhere").resolve("server.json"))
        Files.createSymbolicLink(dir.resolve("server.json"), real)
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(healthAsked.isEmpty())
    }

    @Test
    fun `the file is never deleted or changed, whatever is found`() {
        val text = file()
        write(text)
        alive = false
        discovery().find()
        alive = true
        healthAnswer = 401
        discovery().find()
        healthAnswer = 200
        discovery().find()
        assertEquals(text, Files.readString(dir.resolve("server.json")))
        assertEquals(listOf("server.json"), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `the log says what changed, never the token`() {
        val d = discovery()
        var f: Found? = null
        f = d.findAndSay(f)
        write(file())
        f = d.findAndSay(f)
        f = d.findAndSay(f)
        healthAnswer = 401
        f = d.findAndSay(f)
        write(file(format = 3))
        d.findAndSay(f)
        assertEquals(4, logs.size, logs.toString())
        assertTrue(logs[1].contains("0.4.5") && logs[1].contains("on this computer"), logs[1])
        assertTrue(logs[3].contains("needs an update"), logs[3])
    }

    @Test
    fun `a port that isn't the url's is not believed`() {
        write(file().replace("\"port\": 54154", "\"port\": 54155"))
        assertIs<Found.NotRunning>(discovery().find())
        write(file().replace("\"port\": 54154, ", ""))
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(healthAsked.isEmpty())
    }

    private val fileStarted = java.time.Instant.parse("2026-12-18T05:12:07.340Z")

    @Test
    fun `pidStarted within 1 s of the process's start is the server, and is what later checks compare with`() {
        write(file(extra = ", \"pidStarted\": \"2026-12-18T05:12:07.340Z\""))
        osStarted = fileStarted.plusMillis(900)
        val d = discovery()
        val server = assertIs<Found.Running>(d.find()).server
        assertEquals(fileStarted, server.pidStarted)
        assertTrue(d.stillRunning(server))
        osStarted = fileStarted.minusMillis(1_000)
        assertTrue(d.stillRunning(server))
        osStarted = fileStarted.plusMillis(1_001)
        assertFalse(d.stillRunning(server), "another process given the pid")
        alive = false
        osStarted = fileStarted
        assertFalse(d.stillRunning(server))
    }

    @Test
    fun `pidStarted more than 1 s off is a reused pid, stale, and health is not asked`() {
        write(file(extra = ", \"pidStarted\": \"2026-12-18T05:12:07.340Z\""))
        osStarted = fileStarted.plusMillis(1_500)
        assertIs<Found.NotRunning>(discovery().find())
        osStarted = fileStarted.minusSeconds(3600)
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(healthAsked.isEmpty())
    }

    @Test
    fun `a pidStarted that isn't an instant is a damaged file`() {
        for (bad in listOf("\"yesterday\"", "12345", "null", "\"\"")) {
            write(file(extra = ", \"pidStarted\": $bad"))
            assertIs<Found.NotRunning>(discovery().find(), bad)
        }
        assertTrue(healthAsked.isEmpty())
    }

    @Test
    fun `with no pidStarted the OS's start time at discovery is the baseline`() {
        write(file())
        osStarted = fileStarted
        val d = discovery()
        val server = assertIs<Found.Running>(d.find()).server
        assertEquals(fileStarted, server.pidStarted)
        osStarted = fileStarted.plusSeconds(60)
        assertFalse(d.stillRunning(server))
    }

    @Test
    fun `where the OS doesn't say when a process started, only the pid is checked, and the log says so`() {
        write(file(extra = ", \"pidStarted\": \"2026-12-18T05:12:07.340Z\""))
        osStarted = null
        val d = discovery()
        val server = assertIs<Found.Running>(d.findAndSay(null)).server
        assertNull(server.pidStarted)
        assertTrue(d.stillRunning(server))
        assertTrue(logs.single().contains("only its pid is checked"), logs.single())
        alive = false
        assertFalse(d.stillRunning(server))
    }

    @Test
    fun `a start time the OS stops giving falls back to the pid, rather than calling the server gone`() {
        write(file())
        osStarted = fileStarted
        val d = discovery()
        val server = assertIs<Found.Running>(d.find()).server
        osStarted = null
        assertTrue(d.stillRunning(server))
    }

    @Test
    fun `health is GET with the Bearer token, within 2 s`() {
        val seen = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/health") { ex ->
            seen += ex.requestHeaders.getFirst("Authorization")
            if (ex.requestURI.query?.contains(token) == true) error("token in the URL")
            val ok = ex.requestHeaders.getFirst("Authorization") == "Bearer $token"
            ex.sendResponseHeaders(if (ok) 200 else 401, -1)
            ex.close()
        }
        server.executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
        server.start()
        try {
            val url = URI("http://127.0.0.1:${server.address.port}")
            assertEquals(200, ServerDiscovery.healthStatus(url, token))
            assertEquals(401, ServerDiscovery.healthStatus(url, "wrong"))
            assertEquals<List<String?>>(listOf("Bearer $token", "Bearer wrong"), seen.toList())
            val started = System.nanoTime()
            // A server that answers too late is the stale case.
            val slow = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/health") { ex -> Thread.sleep(4_000); ex.sendResponseHeaders(200, -1); ex.close() }
                executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
                start()
            }
            try {
                assertNull(ServerDiscovery.healthStatus(URI("http://127.0.0.1:${slow.address.port}"), token))
                assertTrue((System.nanoTime() - started) / 1_000_000 < 3_500)
            } finally {
                slow.stop(0)
            }
            // Nothing listening: no status.
            val free = java.net.ServerSocket(0).use { it.localPort }
            assertNull(ServerDiscovery.healthStatus(URI("http://127.0.0.1:$free"), token))
        } finally {
            server.stop(0)
        }
    }
}
