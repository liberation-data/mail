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
    /** This machine's folder in [dir], for the host name the tests give. */
    private val hostDir: Path = dir.resolve("hosts/test-box")
    private val token = "kM3vSECRETtokenDoNotLog_abcdefghijklmnopqrstu"
    private val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
    /** Each attestation asked: the url, and the key's Bearer header (to check which key it was; the fake sends nothing). */
    private val attestAsked = mutableListOf<Pair<URI, String>>()
    private val ROOT = Owner(0, "root")
    private val BOB = Owner(4242, "bob")
    private var attests = true
    private var alive = true

    private fun discovery(env: Map<String, String> = mapOf("FORNAX_DATA_DIR" to dir.toString()), os: String = "Linux", home: String = "/home/ada",
                          uid: Int = ServerDiscovery.processUid(), host: String? = "Test-Box.local", credentials: ServerCredentials = ServerCredentials.DISCOVERY_TOKEN,
                          owners: Map<Path, Owner> = emptyMap()) =
        ServerDiscovery(
            env = env::get,
            osName = os,
            home = home,
            uid = uid,
            hostName = { host },
            pidAlive = { alive },
            credentials = credentials,
            attest = { url, k -> attestAsked += url to k.bearer(); attests },
            log = { logs += it },
            ownerOf = owned(owners),
        )

    /** Who owns a file, folder or link: [owners]' say for those it names (the tests can't chown), else the real owner. */
    private fun owned(owners: Map<Path, Owner>): (Path) -> Owner = { p -> owners[p] ?: ServerDiscovery.unixOwner(p) }

    private val me = System.getProperty("user.name")

    /** fornax-api's refusals, as Mail words them (the folder as named, then StrictModes' phrase). */
    private fun folderWrites(named: Path, who: String) = Found.NotRunning(
        "the discovery folder $named can be written by $who, who could put a discovery file of their own in it: chmod 700 ${named.toRealPath()}")
    private fun folderOwned(named: Path, owner: String) = Found.NotRunning(
        "the discovery folder $named belongs to $owner, not $me: $owner could put a discovery file of their own in it")
    private fun pathWrites(named: Path, dir: Path, who: String) = Found.NotRunning(
        "the discovery folder $named has a directory on its path, $dir, that $who can write: they could put a directory or file of their own " +
            "in its place; chmod ${mapOf("group" to "g", "others" to "o", "group and others" to "go")[who]}-w $dir, or keep a discovery file elsewhere")
    private fun pathOwned(named: Path, dir: Path, owner: String) = Found.NotRunning(
        "the discovery folder $named has a directory on its path, $dir, that belongs to $owner, not root or $me: $owner could put a directory or file of their own in its place")
    private fun linkOwned(named: Path, link: Path, owner: String) = Found.NotRunning(
        "the discovery folder $named has a symbolic link on its path, $link, that belongs to $owner, not root or $me: $owner could point it anywhere")

    private fun chmod(mode: String, vararg folders: Path) = folders.forEach { assertEquals(0, ProcessBuilder("chmod", mode, it.toString()).start().waitFor()) }

    /** As the server writes it: owner-only (0600), in this machine's folder. */
    private fun write(text: String, perms: String = "rw-------", folder: Path = hostDir): Path =
        Files.writeString(Files.createDirectories(folder).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }.resolve("server.json"), text)
            .also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString(perms)) }

    private fun file(format: Any = 1, url: String = "http://127.0.0.1:54154", extra: String = "") = """
        {"format": $format, "url": "$url", "port": 54154, "pid": 41237, "version": "0.4.5",
         "token": "$token", "started": "2026-12-18T05:12:09Z"$extra}
    """.trimIndent()

    @Test
    fun `the server is looked for in the account's own home, also when the app gives Mail another (#642)`() {
        assertEquals("/home/ada", ServerDiscovery.accountHome(mapOf("user.home" to "/home/ada")::get))
        assertEquals("/home/ada", ServerDiscovery.accountHome(mapOf("user.home" to "/tmp/other", "mail.account.home" to "/home/ada")::get))
    }

    @AfterTest
    fun noTokenLogged() {
        logs.forEach { assertFalse(token in it, "token in the log: $it") }
    }

    @Test
    fun `linux follows XDG_DATA_HOME only when it is absolute`() {
        assertEquals(Path.of("/data/fornax/server/hosts/test-box/server.json"), discovery(mapOf("XDG_DATA_HOME" to "/data")).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/hosts/test-box/server.json"), discovery(mapOf("XDG_DATA_HOME" to "data")).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/hosts/test-box/server.json"), discovery(mapOf("XDG_DATA_HOME" to " ")).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/hosts/test-box/server.json"), discovery(emptyMap()).file())
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/hosts/test-box/server.json"), discovery(emptyMap(), os = "FreeBSD").file())
    }

    @Test
    fun `macOS and Windows have their own places`() {
        assertEquals(Path.of("/Users/ada/Library/Application Support/fornax/server/hosts/test-box/server.json"),
            discovery(mapOf("XDG_DATA_HOME" to "/data"), os = "Mac OS X", home = "/Users/ada").file())
        assertEquals(Path.of("C:\\Users\\ada\\AppData\\Local", "fornax", "server", "hosts", "test-box", "server.json"),
            discovery(mapOf("LOCALAPPDATA" to "C:\\Users\\ada\\AppData\\Local"), os = "Windows 11", home = "C:\\Users\\ada").file())
        assertEquals(Path.of("D:\\ada", "AppData", "Local", "fornax", "server", "hosts", "test-box", "server.json"),
            discovery(mapOf("USERPROFILE" to "D:\\ada"), os = "Windows 11", home = "C:\\Users\\ada").file())
        assertEquals(Path.of("C:\\Users\\ada", "AppData", "Local", "fornax", "server", "hosts", "test-box", "server.json"),
            discovery(emptyMap(), os = "Windows 11", home = "C:\\Users\\ada").file())
    }

    @Test
    fun `FORNAX_DATA_DIR moves the whole folder on every system, and blank is unset`() {
        for (os in listOf("Linux", "Mac OS X", "Windows 11")) {
            assertEquals(Path.of("/elsewhere/hosts/test-box/server.json"),
                discovery(mapOf("FORNAX_DATA_DIR" to "/elsewhere", "XDG_DATA_HOME" to "/data", "LOCALAPPDATA" to "/local"), os = os).file())
        }
        assertEquals(Path.of("/home/ada/.local/share/fornax/server/hosts/test-box/server.json"), discovery(mapOf("FORNAX_DATA_DIR" to "  ")).file())
    }

    @Test
    fun `a format 1 file whose server answers is a running server`() {
        write(file())
        val found = assertIs<Found.Running>(discovery().find())
        assertEquals(URI("http://127.0.0.1:54154"), found.server.url)
        assertEquals("0.4.5", found.server.version)
        assertEquals(41237L, found.server.pid)
        assertEquals("Bearer $token", found.server.key.bearer())
        assertFalse(token in found.server.toString())
        assertFalse(token in found.toString())
        // The file's URL is asked to attest it holds the file's token.
        assertEquals(listOf(URI("http://127.0.0.1:54154") to "Bearer $token"), attestAsked)
    }

    @Test
    fun `a file byte for byte as fornax-server writes it is found - compact, a newline after, base64url token, started to the second, pidStarted to the milli`() {
        // fornax-server's Discovery.write: Json.write (compact, "/" unescaped) plus "\n"; its url is origin() (127.0.0.1, or
        // [::1] when it listens there); version "dev" off a release; the token 32 random bytes as base64url, unpadded.
        val real = "Ab-_0123456789abcdefghijklmnopqrstuvwxyzA-_"
        assertEquals(43, real.length)
        for ((url, version) in listOf("http://127.0.0.1:54154" to "0.4.5", "http://[::1]:54154" to "dev")) {
            write("""{"format":1,"url":"$url","port":54154,"pid":41237,"version":"$version","token":"$real","started":"2026-12-18T05:12:09Z","pidStarted":"2026-12-18T05:12:07.000Z"}""" + "\n")
            val server = assertIs<Found.Running>(discovery().find(), url).server
            assertEquals(URI(url), server.url)
            assertEquals(version, server.version)
            assertEquals("Bearer $real", server.key.bearer())
            assertEquals(java.time.Instant.parse("2026-12-18T05:12:07Z"), server.pidStarted)
        }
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
        assertTrue(attestAsked.isEmpty())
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
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a server that doesn't attest is stale`() {
        write(file())
        attests = false
        assertIs<Found.NotRunning>(discovery().find())
    }

    @Test
    fun `a file naming a server off this computer is not believed, and its token goes nowhere`() {
        for (url in listOf("http://example.com:54154", "https://127.0.0.1:54154", "http://10.0.0.2:54154", "http://user@127.0.0.1:54154")) {
            write(file(url = url))
            assertIs<Found.NotRunning>(discovery().find(), url)
        }
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a url with anything after the port is refused, never cut down to one that is believed (fornax-api's parse)`() {
        // A client appends paths to the url: a fragment would swallow "/health", a path or query would change it.
        for (url in listOf("http://127.0.0.1:54154/", "http://127.0.0.1:54154/some/path?x=1", "http://127.0.0.1:54154?x=1",
            "http://127.0.0.1:54154#f", "http://127.0.0.1:54154/v1")) {
            write(file(url = url))
            assertEquals(Found.NotRunning("server.json's url isn't a server's: it has more than a scheme, host and port"), discovery().find(), url)
        }
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a token that isn't RFC 6750's b64token is refused, as fornax-api's parse refuses it`() {
        for (bad in listOf("tok!en", "tok,en", "a=b", "=", "tok%en", "tok#en", "tok:en")) {
            write(file().replace(token, bad))
            assertEquals(Found.NotRunning("server.json's token isn't a bearer token"), discovery().find(), bad)
        }
        assertTrue(attestAsked.isEmpty())
        for (good in listOf("abc==", "A-Z._~+/9", "x")) {
            write(file().replace(token, good))
            assertIs<Found.Running>(discovery().find(), good)
        }
    }

    @Test
    fun `version and started are required, started an instant, and pid at least 1, as fornax-api's parse has them`() {
        for (bad in listOf(file().replace("\"version\": \"0.4.5\",", ""), file().replace("\"0.4.5\"", "45"), file().replace("\"0.4.5\"", "null"))) {
            write(bad)
            assertEquals(Found.NotRunning("server.json incomplete"), discovery().find(), bad)
        }
        for (bad in listOf(file().replace(", \"started\": \"2026-12-18T05:12:09Z\"", ""), file().replace("\"2026-12-18T05:12:09Z\"", "1766034729"))) {
            write(bad)
            assertEquals(Found.NotRunning("server.json incomplete"), discovery().find(), bad)
        }
        for (bad in listOf("yesterday", "", "2026-12-18")) {
            write(file().replace("2026-12-18T05:12:09Z", bad))
            assertEquals(Found.NotRunning("server.json's started unreadable"), discovery().find(), bad)
        }
        for (bad in listOf("0", "-1", "-41237")) {
            write(file().replace("\"pid\": 41237", "\"pid\": $bad"))
            assertEquals(Found.NotRunning("server.json's pid isn't a process's"), discovery().find(), bad)
        }
        assertTrue(attestAsked.isEmpty())
        write(file())
        val server = assertIs<Found.Running>(discovery().find()).server
        assertEquals("2026-12-18T05:12:09Z", server.started)
    }

    @Test
    fun `a file with anything after its JSON, or not UTF-8, is refused, as fornax-api's parse refuses it`() {
        for (bad in listOf(file() + " x", file() + " {}", file() + ",")) {
            write(bad)
            assertEquals(Found.NotRunning("server.json unreadable"), discovery().find(), bad)
        }
        write(file())
        Files.write(hostDir.resolve("server.json"), file().toByteArray(Charsets.UTF_16))
        assertEquals(Found.NotRunning("server.json unreadable"), discovery().find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a loopback name, not a literal loopback address, is not believed, as a name is resolved each time anew`() {
        // "localhost" is looked up (hosts file, then maybe DNS) for the attestation and again for the request: the two
        // may reach different listeners (127.0.0.1 and ::1 are separate sockets that another user can bind at the same port).
        for (url in listOf("http://localhost:54154", "http://LOCALHOST:54154", "http://localhost.:54154", "http://127.1:54154", "http://2130706433:54154")) {
            write(file(url = url))
            assertIs<Found.NotRunning>(discovery().find(), url)
        }
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a url with no port or one out of range is not believed, and IPv6 loopback is`() {
        for (url in listOf("http://127.0.0.1", "http://127.0.0.1:0", "http://127.0.0.1:65536", "http://127.0.0.1:99999")) {
            write(file(url = url))
            assertIs<Found.NotRunning>(discovery().find(), url)
        }
        assertTrue(attestAsked.isEmpty())
        write(file(url = "http://[::1]:54154"))
        assertEquals(URI("http://[::1]:54154"), assertIs<Found.Running>(discovery().find()).server.url)
    }

    @Test
    fun `a file its group or others may read or write, another user's, or a link is not believed, and its token goes nowhere`() {
        for (perms in listOf("rw-r-----", "rw----r--", "rw--w----", "rw-rw-rw-")) {
            write(file(), perms)
            assertEquals(Found.NotRunning("server.json is another user's, or its group or others may read or write it"), discovery().find(), perms)
        }
        // Execute bits aren't read or write: fornax-api's reader doesn't refuse them, nor does this one.
        write(file(), "rwx--x--x")
        assertIs<Found.Running>(discovery().find())
        attestAsked.clear()
        write(file())
        assertEquals(Found.NotRunning("server.json is another user's, or its group or others may read or write it"),
            discovery(owners = mapOf(hostDir.toRealPath().resolve("server.json") to BOB)).find())
        val real = Files.move(hostDir.resolve("server.json"), Files.createTempDirectory("fornax-elsewhere").resolve("server.json"))
        Files.createSymbolicLink(hostDir.resolve("server.json"), real)
        assertEquals(Found.NotRunning("server.json isn't a regular file (a link, a folder or a FIFO)"), discovery().find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a folder its group or others may write, the host folder or one on the way, is refused by name with its chmod, and nothing is read`() {
        write(file())
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val d = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, osName = "Linux", hostName = { "test-box" },
            pidAlive = { true }, attest = { url, k -> attestAsked += url to k.bearer(); true },
            read = { open -> reads.incrementAndGet(); ServerDiscovery.readCapped(open()) })
        for ((mode, who) in listOf("rwxrwx---" to "group", "rwx-w----" to "group", "rwx---rwx" to "others", "rwxrwxrwx" to "group and others")) {
            Files.setPosixFilePermissions(hostDir, PosixFilePermissions.fromString(mode))
            assertEquals(folderWrites(hostDir, who), d.find(), "the host folder $mode")
            Files.setPosixFilePermissions(hostDir, PosixFilePermissions.fromString("rwx------"))
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(mode))
            assertEquals(pathWrites(hostDir, dir, who), d.find(), "the data dir $mode")
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(0, reads.get())
        assertTrue(attestAsked.isEmpty())
        // Put right, it is found; read and enter for group and others without write (0750, 0755) are fine.
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.setPosixFilePermissions(hostDir, PosixFilePermissions.fromString("rwxr-x---"))
        assertIs<Found.Running>(d.find())
        assertEquals(1, reads.get())
    }

    @Test
    fun `a sticky folder on the way, as tmp, is passed through, root's or the user's - but never as the host folder, nor another user's`() {
        write(file())
        val shared = dir.toRealPath()
        // As /tmp: root's, 1777. Only an entry's owner can rename it there, and the user's own folder in it is checked next.
        chmod("1777", dir)
        assertIs<Found.Running>(discovery(owners = mapOf(shared to ROOT)).find())
        // The user's own sticky folder passes too (fornax-api's rule: the sticky bit is what matters, the owner trusted).
        assertIs<Found.Running>(discovery().find())
        // Another user's sticky folder: they own it, so they could make it anything.
        assertEquals(pathOwned(hostDir, shared, "bob"), discovery(owners = mapOf(shared to BOB)).find())
        // Root's but not sticky: anyone could rename the user's folder in it.
        chmod("0777", dir)
        assertEquals(pathWrites(hostDir, shared, "group and others"), discovery(owners = mapOf(shared to ROOT)).find())
        // The host folder itself sticky and shared: refused, sticky or not, as anyone could make server.json there.
        chmod("0700", dir)
        chmod("1777", hostDir)
        assertEquals(folderWrites(hostDir, "group and others"), discovery().find())
        assertEquals(2, attestAsked.size)
    }

    @Test
    fun `the host folder has to be the user's, not root's - a folder on the way may be root's but not another user's`() {
        write(file())
        val host = hostDir.toRealPath()
        val data = dir.toRealPath()
        assertEquals(folderOwned(hostDir, "bob"), discovery(owners = mapOf(host to BOB)).find())
        assertEquals(folderOwned(hostDir, "root"), discovery(owners = mapOf(host to ROOT)).find())
        assertEquals(pathOwned(hostDir, data, "bob"), discovery(owners = mapOf(data to BOB)).find())
        // hosts/ is a folder on the way, the <host> folder looked up in it: root's is fine, another user's is not.
        val hosts = host.parent
        assertEquals(pathOwned(hostDir, hosts, "bob"), discovery(owners = mapOf(hosts to BOB)).find())
        assertTrue(attestAsked.isEmpty())
        assertIs<Found.Running>(discovery(owners = mapOf(data to ROOT)).find())
        assertIs<Found.Running>(discovery(owners = mapOf(hosts to ROOT)).find())
        // A root-owned sticky hosts/ (as /tmp) is passed through, the user's own <host> folder in it checked next.
        chmod("1777", hosts)
        assertIs<Found.Running>(discovery(owners = mapOf(hosts to ROOT)).find())
        assertEquals(folderOwned(hostDir, "bob"), discovery(owners = mapOf(hosts to ROOT, host to BOB)).find())
    }

    @Test
    fun `when this process's user can't be found, only root is trusted and nothing is found`() {
        write(file())
        val why = assertIs<Found.NotRunning>(discovery(uid = -1).find()).why
        assertTrue("root alone is trusted" in why, why)
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a data dir reached through a link another user owns is refused, through the user's own link it is found`() {
        val elsewhere = Files.createTempDirectory("fornax-elsewhere").resolve("data")
        write(file(), folder = elsewhere.resolve("hosts/test-box"))
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxr-xr-x"))
        val link = Files.createSymbolicLink(dir.resolve("link"), elsewhere)
        val env = mapOf("FORNAX_DATA_DIR" to link.toString())
        assertEquals(linkOwned(link.resolve("hosts/test-box"), link, "bob"), discovery(env, owners = mapOf(link to BOB)).find())
        // The <host> folder as a link of another user's.
        val hostLink = Files.createSymbolicLink(Files.createDirectories(dir.resolve("viahost/hosts")).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }.resolve("test-box"), elsewhere.resolve("hosts/test-box"))
        assertEquals(linkOwned(hostLink, hostLink, "bob"), discovery(mapOf("FORNAX_DATA_DIR" to hostLink.parent.parent.toString()), owners = mapOf(hostLink to BOB)).find())
        assertTrue(attestAsked.isEmpty())
        assertIs<Found.Running>(discovery(env).find())
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to hostLink.parent.parent.toString())).find())
        // The folders where the link leads are checked too: a shared folder there is refused.
        Files.setPosixFilePermissions(elsewhere, PosixFilePermissions.fromString("rwxrwxr-x"))
        assertEquals(pathWrites(link.resolve("hosts/test-box"), elsewhere.toRealPath(), "group"), discovery(env).find())
    }

    @Test
    fun `a link another user owns is refused wherever the resolution meets it, in a link's target too, relative or not`() {
        val base = dir.toRealPath()
        write(file(), folder = base.resolve("real/data/hosts/test-box"))
        // outer -> hop/data (relative, the user's own); hop -> real (bob's): bob could point hop anywhere at any time.
        val hop = Files.createSymbolicLink(base.resolve("hop"), base.resolve("real"))
        val outer = Files.createSymbolicLink(base.resolve("outer"), Path.of("hop/data"))
        val env = mapOf("FORNAX_DATA_DIR" to outer.toString())
        assertEquals(linkOwned(outer.resolve("hosts/test-box"), hop, "bob"), discovery(env, owners = mapOf(hop to BOB)).find())
        assertTrue(attestAsked.isEmpty())
        assertIs<Found.Running>(discovery(env).find())
    }

    @Test
    fun `every folder a name is looked up in is checked, not only where the path really is`() {
        val base = dir.toRealPath()
        write(file(), folder = base.resolve("me/data/hosts/test-box"))
        // `..` through another user's folder: bob could make x a link (his own) between the checks and the read.
        val bob = Files.createDirectories(base.resolve("bob/x")).parent
        val climb = mapOf("FORNAX_DATA_DIR" to "$bob/x/../../me/data")
        assertEquals(pathOwned(Path.of("$bob/x/../../me/data/hosts/test-box"), bob, "bob"), discovery(climb, owners = mapOf(bob to BOB)).find())
        // The user's own link, in a folder others may write: they could replace the link (with their own) at any time.
        val shared = Files.createDirectories(base.resolve("shared"))
        Files.createSymbolicLink(shared.resolve("l"), base.resolve("me"))
        chmod("0770", shared)
        assertEquals(pathWrites(Path.of("$shared/l/data/hosts/test-box"), shared, "group"), discovery(mapOf("FORNAX_DATA_DIR" to "$shared/l/data")).find())
        assertTrue(attestAsked.isEmpty())
        // Put right, both are found.
        chmod("0700", shared)
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to "$shared/l/data")).find())
        assertIs<Found.Running>(discovery(climb).find())
    }

    @Test
    fun `a relative data dir is taken from the working folder, as fornax-api takes it, and walked like any other`() {
        assertEquals(Path.of("fornax-data-not-here/hosts/test-box/server.json"), discovery(mapOf("FORNAX_DATA_DIR" to "fornax-data-not-here")).file())
        assertIs<Found.NotRunning>(discovery(mapOf("FORNAX_DATA_DIR" to "fornax-data-not-here")).find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `an owner that can't be read is no server, never a crash nor another user`() {
        write(file())
        val host = hostDir.toRealPath()
        val d = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, osName = "Linux", hostName = { "test-box" },
            pidAlive = { true }, attest = { url, k -> attestAsked += url to k.bearer(); true },
            ownerOf = { p -> if (p == host) throw java.io.IOException("uid 4242 has no name") else ServerDiscovery.unixOwner(p) })
        assertEquals(Found.NotRunning(ServerDiscovery.NO_FILE), d.find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `links that loop, dangle, lead to a file or climb above the root are no server, never a hang or a crash`() {
        val base = dir.toRealPath()
        write(file(), folder = base.resolve("real/data/hosts/test-box"))
        fun via(link: Path) = discovery(mapOf("FORNAX_DATA_DIR" to link.toString())).find()
        val a = base.resolve("a"); val b = base.resolve("b")
        Files.createSymbolicLink(a, b); Files.createSymbolicLink(b, a)
        assertEquals(Found.NotRunning("no server.json"), via(a))
        assertEquals(Found.NotRunning("no server.json"), via(Files.createSymbolicLink(base.resolve("self"), Path.of("self"))))
        assertEquals(Found.NotRunning("no server.json"), via(Files.createSymbolicLink(base.resolve("dangling"), base.resolve("nowhere"))))
        val aFile = Files.writeString(base.resolve("a-file"), "")
        assertEquals(Found.NotRunning("no server.json"), via(Files.createSymbolicLink(base.resolve("to-file"), aFile)))
        // ../ past / stays at /, as the kernel has it: the data is still found.
        val climb = Path.of("../".repeat(base.nameCount + 3) + base.toString().removePrefix("/") + "/real/data")
        assertIs<Found.Running>(via(Files.createSymbolicLink(base.resolve("climb"), climb)))
        // A chain of the user's own links (each relative, through the one before) is followed to the end and found.
        var last = Path.of("real/data")
        for (i in 1..20) last = Files.createSymbolicLink(base.resolve("chain$i"), last).fileName
        assertIs<Found.Running>(via(base.resolve(last)))
    }

    @Test
    fun `home reached through a link (Silverblue's home to var-home) is found, and home's parents are held to the rule too`() {
        val user = System.getProperty("user.name")
        val base = Files.createTempDirectory("fornax-atomic").toRealPath()
        val realHome = Files.createDirectories(base.resolve("var/home/$user"))
        Files.createSymbolicLink(base.resolve("home"), Path.of("var/home"))
        val home = base.resolve("home/$user")
        val named = home.resolve(".local/share/fornax/server/hosts/test-box")
        write(file(), folder = named)
        chmod("0700", realHome)
        chmod("0755", realHome.parent, realHome.parent.parent)
        // As Silverblue has it: /home a link to var/home, the folders above home 0755.
        assertIs<Found.Running>(discovery(env = emptyMap(), home = home.toString()).find())
        assertIs<Found.Running>(discovery(env = emptyMap(), home = realHome.toString()).find())
        // A parent of home others may write is refused as any other folder on the way (fornax-api's rule: no exception for them).
        chmod("0777", realHome.parent)
        assertEquals(pathWrites(named, realHome.parent, "group and others"), discovery(env = emptyMap(), home = home.toString()).find())
        chmod("0755", realHome.parent)
        // Home itself is, named by its real path.
        chmod("0770", realHome)
        assertEquals(pathWrites(named, realHome, "group"), discovery(env = emptyMap(), home = home.toString()).find())
    }

    @Test
    fun `ordinary layouts outside home are found - macOS's var link to private-var, run-user, a user folder in sticky tmp`() {
        val user = System.getProperty("user.name")
        val base = Files.createTempDirectory("fornax-layouts").toRealPath()
        val home = Files.createDirectories(base.resolve("Users/$user")).toString()
        // macOS: /var -> private/var (root's link), the data in /var/folders/xx/<me>/…, the folders up to it root's 0755.
        val pv = Files.createDirectories(base.resolve("private/var/folders/xx"))
        val mine = Files.createDirectories(pv.resolve("me"))
        Files.createSymbolicLink(base.resolve("var"), Path.of("private/var"))
        write(file(), folder = mine.resolve("fornax/hosts/test-box"))
        chmod("0700", mine)
        val root = listOf(base.resolve("var"), base.resolve("private"), base.resolve("private/var"), base.resolve("private/var/folders"), pv).associateWith { ROOT }
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to "$base/var/folders/xx/me/fornax"), os = "Mac OS X", home = home, owners = root).find())
        // /run/user/<uid>: root's 0755 folders, the user's 0700 one.
        val run = Files.createDirectories(base.resolve("run/user/1000"))
        chmod("0700", run)
        write(file(), folder = run.resolve("fornax/hosts/test-box"))
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to "$run/fornax"), home = home,
            owners = mapOf(base.resolve("run") to ROOT, base.resolve("run/user") to ROOT)).find())
        // /tmp/<user>: the user's 0700 folder in root's sticky 1777 one, named through a `..` too.
        val tmp = Files.createDirectories(base.resolve("tmp"))
        val tmpMine = Files.createDirectories(tmp.resolve(user))
        chmod("0700", tmpMine)
        write(file(), folder = tmpMine.resolve("fornax/hosts/test-box"))
        chmod("1777", tmp)
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to "$tmpMine/fornax"), home = home, owners = mapOf(tmp to ROOT)).find())
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to "$tmpMine/../$user/fornax"), home = home, owners = mapOf(tmp to ROOT)).find())
        chmod("0700", tmp)
    }

    @Test
    fun `links whose targets name earlier links twice are walked as the kernel walks them, bounded`() {
        val base = dir.toRealPath()
        write(file(), folder = base.resolve("real/data/hosts/test-box"))
        // l(i) -> l(i-1)/../l(i-1): 2^(i+1) - 1 links followed to resolve l(i); the OS gives up past 40.
        Files.createSymbolicLink(base.resolve("l0"), Path.of("real"))
        for (i in 1..30) Files.createSymbolicLink(base.resolve("l$i"), Path.of("l${i - 1}/../l${i - 1}"))
        val started = System.nanoTime()
        assertIs<Found.Running>(discovery(mapOf("FORNAX_DATA_DIR" to "$base/l4/data")).find())
        for (i in listOf(5, 12, 30)) assertEquals(Found.NotRunning("no server.json"), discovery(mapOf("FORNAX_DATA_DIR" to "$base/l$i/data")).find())
        assertTrue(System.nanoTime() - started < 1_500_000_000L)
    }

    @Test
    fun `a FIFO as the discovery file is no server, and doesn't block`() {
        write(file())
        Files.delete(hostDir.resolve("server.json"))
        ProcessBuilder("mkfifo", hostDir.resolve("server.json").toString()).start().waitFor()
        assertEquals(Found.NotRunning("server.json isn't a regular file (a link, a folder or a FIFO)"), discovery().find())
    }

    /** A FIFO swapped in for server.json after the checks: [ServerDiscovery.readCapped] of it blocks until a writer opens it. */
    private fun fifo(): Path = Files.createTempDirectory("fornax-fifo").resolve("server.json").also {
        assertEquals(0, ProcessBuilder("mkfifo", it.toString()).start().waitFor())
    }

    /** Ends a read stuck on [fifo]: a writer opens it (at once, as a reader has) and closes it, so the read sees its end. */
    private fun release(fifo: Path) = Files.newOutputStream(fifo).close()

    @Test
    fun `a read that never ends is no server within about 2 s, and no second read is started while it is stuck`() {
        write(file())
        val fifo = fifo()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val d = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, osName = "Linux", hostName = { "test-box" },
            pidAlive = { true }, attest = { _, _ -> true }, read = { reads.incrementAndGet(); ServerDiscovery.readCapped(Files.newByteChannel(fifo)) })
        try {
            val t0 = System.nanoTime()
            assertEquals(Found.NotRunning(ServerDiscovery.NOT_READ_IN_TIME), d.find())
            val took = (System.nanoTime() - t0) / 1_000_000
            assertTrue(took in 1_900..10_000, "took $took ms")
            // Still stuck: the same reason, at once, and the reader isn't asked again (no second thread).
            val t1 = System.nanoTime()
            repeat(5) { assertEquals(Found.NotRunning(ServerDiscovery.NOT_READ_IN_TIME), d.find()) }
            assertTrue((System.nanoTime() - t1) / 1_000_000 < ServerDiscovery.READ_TIMEOUT_MS, "waited for the stuck read")
            assertEquals(1, reads.get())
            assertEquals(1, Thread.getAllStackTraces().keys.count { it.name == "fornax-discovery-read" && it.isAlive &&
                it.stackTrace.any { f -> f.methodName.startsWith("newByteChannel") || f.methodName.startsWith("readCapped") } })
        } finally {
            release(fifo)
        }
        // Once the stuck read ends, nothing the timed-out callers asked for runs late: no task of theirs was queued.
        Thread.sleep(500)
        assertEquals(1, reads.get())
    }

    @Test
    fun `once a slow read ends, the next find works`() {
        write(file())
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val gate = java.util.concurrent.CountDownLatch(1)
        val d = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, osName = "Linux", hostName = { "test-box" },
            pidAlive = { true }, attest = { _, _ -> true }, read = { open ->
                if (first.getAndSet(false)) gate.await()
                ServerDiscovery.readCapped(open())
            })
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_READ_IN_TIME), d.find())
        assertEquals(Found.NotRunning(ServerDiscovery.NOT_READ_IN_TIME), d.find())
        gate.countDown()
        // The stuck read ends a moment after it is let go (however loaded the machine): then a find reads again, and works.
        val until = System.nanoTime() + 10_000_000_000
        var found = d.find()
        while (found == Found.NotRunning(ServerDiscovery.NOT_READ_IN_TIME) && System.nanoTime() < until) { Thread.sleep(10); found = d.find() }
        assertIs<Found.Running>(found)
        // A reader that throws is an unreadable file, not a stuck one.
        val throwing = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, osName = "Linux", hostName = { "test-box" },
            pidAlive = { true }, attest = { _, _ -> true }, read = { throw java.io.IOException("boom") })
        assertEquals(Found.NotRunning("server.json unreadable"), throwing.find())
    }

    /**
     * Discovery whose read of server.json would be raced by another user who may write a folder on the way: [swap] runs
     * just before it is opened, and the undo it gives just after it is read. [swaps] counts how often it got that far.
     */
    private val swaps = java.util.concurrent.atomic.AtomicInteger()
    private fun racing(swap: () -> () -> Unit) = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, osName = "Linux",
        hostName = { "test-box" }, pidAlive = { true }, attest = { url, k -> attestAsked += url to k.bearer(); true },
        read = { open -> swaps.incrementAndGet(); val undo = swap(); try { ServerDiscovery.readCapped(open()) } finally { undo() } })

    /** Another user's server.json, as they would write it to point Mail at their own server (owner-only, like the real one). */
    private fun evil(folder: Path, name: String = "server.json"): Path =
        Files.writeString(folder.resolve(name), file(url = "http://127.0.0.1:6666").replace("54154", "6666"))
            .also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rw-------")) }

    @Test
    fun `server_json swapped for another file while it is read needs a folder others may write, which is refused first`() {
        write(file())
        // To swap server.json the other user needs to write its folder: shared with the group, or with everyone.
        for (mode in listOf("rwxrwx---", "rwxrwxrwx")) {
            Files.setPosixFilePermissions(hostDir, PosixFilePermissions.fromString(mode))
            val aside = dir.resolve("aside.json")
            val d = racing {
                Files.move(hostDir.resolve("server.json"), aside)
                Files.move(evil(hostDir, "evil.json"), hostDir.resolve("server.json"))
                return@racing { Files.move(aside, hostDir.resolve("server.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
            }
            assertEquals(folderWrites(hostDir, if (mode == "rwxrwx---") "group" else "group and others"), d.find(), mode)
        }
        assertEquals(0, swaps.get())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `server_json replaced or modified while it is read is refused - its file key and modification time are compared`() {
        write(file())
        // Replaced by a file of the user's own (a rename over it, as a server restarting would): another file key.
        val replaced = racing {
            {
                val next = Files.writeString(hostDir.resolve("next.json"), file())
                Files.setPosixFilePermissions(next, PosixFilePermissions.fromString("rw-------"))
                Files.move(next, hostDir.resolve("server.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            }
        }
        assertEquals(Found.NotRunning("server.json changed while it was read"), replaced.find())
        // Written over in place: the same file key, another modification time.
        val modified = racing {
            {
                val f = hostDir.resolve("server.json")
                Files.writeString(f, file())
                Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.from(Files.getLastModifiedTime(f).toInstant().plusSeconds(5)))
            }
        }
        assertEquals(Found.NotRunning("server.json changed while it was read"), modified.find())
        assertTrue(attestAsked.isEmpty())
        // Left alone, it is found.
        assertIs<Found.Running>(racing { { } }.find())
    }

    @Test
    fun `the folder swapped for another while server_json is read needs a parent others may write, which is refused first`() {
        write(file())
        // To swap the <host> folder the other user needs to write the hosts folder it is in.
        val hosts = hostDir.parent
        for (mode in listOf("rwxrwx---", "rwxrwxrwx")) {
            Files.setPosixFilePermissions(hosts, PosixFilePermissions.fromString(mode))
            val aside = dir.resolve("aside")
            val d = racing {
                Files.move(hostDir, aside)
                evil(Files.createDirectories(hostDir))
                return@racing { hostDir.toFile().deleteRecursively(); Files.move(aside, hostDir) }
            }
            assertEquals(pathWrites(hostDir, hosts.toRealPath(), if (mode == "rwxrwx---") "group" else "group and others"), d.find(), mode)
        }
        assertEquals(0, swaps.get())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `the normal layout is found - home 0700, the folders under it 0755 - and a group-writable one, home's parent included, is refused by name`() {
        val user = System.getProperty("user.name")
        for (homeMode in listOf("rwx------", "rwxr-x---", "rwxr-xr-x")) {
            // /tmp/…/home/<user>/.local/share/fornax/server/<host>/server.json, every folder from / down checked.
            val home = Files.createTempDirectory("fornax-home").resolve("home").resolve(user)
            val data = home.resolve(".local/share/fornax/server")
            write(file(), folder = data.resolve("hosts/test-box"))
            val chain = generateSequence(data.resolve("hosts/test-box")) { it.parent }.takeWhile { it != home }.toList()
            for (d in chain) Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.setPosixFilePermissions(home, PosixFilePermissions.fromString(homeMode))
            Files.setPosixFilePermissions(home.parent, PosixFilePermissions.fromString("rwxr-xr-x"))
            val found = discovery(env = emptyMap(), home = home.toString()).find()
            assertIs<Found.Running>(found, "$homeMode: $found")
            // umask 002: group-writable is refused, whichever folder, home and its parent included, with the folder and its chmod.
            val named = data.resolve("hosts/test-box")
            for (d in chain + listOf(home, home.parent)) { // (a Path is Iterable: `+ home` would add its names)
                val was = Files.getPosixFilePermissions(d)
                Files.setPosixFilePermissions(d, PosixFilePermissions.fromString("rwxrwxr-x"))
                val real = d.toRealPath()
                assertEquals(if (d == named) folderWrites(named, "group") else pathWrites(named, real, "group"),
                    discovery(env = emptyMap(), home = home.toString()).find(), "$homeMode $d")
                Files.setPosixFilePermissions(d, was)
            }
        }
    }

    @Test
    fun `the file is never deleted or changed, whatever is found`() {
        val text = file()
        write(text)
        alive = false
        discovery().find()
        alive = true
        attests = false
        discovery().find()
        attests = true
        discovery().find()
        assertEquals(text, Files.readString(hostDir.resolve("server.json")))
        assertEquals(listOf("hosts"), Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList() })
        assertEquals(listOf("server.json"), Files.list(hostDir).use { s -> s.map { it.fileName.toString() }.toList() })
        assertEquals(listOf("test-box"), Files.list(hostDir.parent).use { s -> s.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `the log says what changed, never the token`() {
        val d = discovery()
        var f: Found? = null
        f = d.findAndSay(f)
        write(file())
        f = d.findAndSay(f)
        f = d.findAndSay(f)
        attests = false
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
        // Numbers too big for their field are taken as they are, never cut down to one that matches (2^32 + 54154, 2^64 + 41237).
        write(file().replace("\"port\": 54154", "\"port\": 4295021450"))
        assertIs<Found.NotRunning>(discovery().find())
        write(file().replace("\"pid\": 41237", "\"pid\": 18446744073709592853"))
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(attestAsked.isEmpty())
        // A format too big for an int is no server, never format 1 (2^32 + 1).
        write(file(format = "4294967297"))
        assertEquals(Found.NotRunning("server.json format 4294967297"), discovery().find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `pidStarted is informational - read for the log, never compared`() {
        write(file(extra = ", \"pidStarted\": \"2026-12-18T05:12:07.340Z\""))
        val d = discovery()
        val server = assertIs<Found.Running>(d.findAndSay(null)).server
        assertEquals(java.time.Instant.parse("2026-12-18T05:12:07.340Z"), server.pidStarted)
        assertTrue(logs.single().contains("process started 2026-12-18T05:12:07.340Z"), logs.single())
        assertTrue(d.stillRunning(server))
        alive = false
        assertFalse(d.stillRunning(server))
        // No pidStarted: still found, by its attestation.
        alive = true
        write(file())
        assertNull(assertIs<Found.Running>(discovery().find()).server.pidStarted)
    }

    @Test
    fun `a pidStarted that isn't an instant is a damaged file`() {
        for (bad in listOf("\"yesterday\"", "12345", "null", "\"\"")) {
            write(file(extra = ", \"pidStarted\": $bad"))
            assertIs<Found.NotRunning>(discovery().find(), bad)
        }
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a file in the data directory itself, the old place, is not read`() {
        write(file(), folder = dir)
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a file in the host's folder straight under the data directory, the layout before hosts, is not read`() {
        write(file(), folder = dir.resolve("test-box"))
        assertEquals(Found.NotRunning(ServerDiscovery.NO_FILE), discovery().find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a hosts folder its group or others may write is refused by name with its chmod, as anyone could swap the host folder in it`() {
        write(file())
        val hosts = dir.resolve("hosts")
        for ((mode, who) in listOf("rwxrwxr-x" to "group", "rwxr-xrwx" to "others", "rwxrwxrwx" to "group and others")) {
            Files.setPosixFilePermissions(hosts, PosixFilePermissions.fromString(mode))
            assertEquals(pathWrites(hostDir, hosts.toRealPath(), who), discovery().find(), mode)
        }
        assertTrue(attestAsked.isEmpty())
        Files.setPosixFilePermissions(hosts, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertIs<Found.Running>(discovery().find())
    }

    @Test
    fun `each machine has its own folder, and another machine's server is not this one's`() {
        write(file(url = "http://127.0.0.1:54154"), folder = dir.resolve("hosts/other-box"))
        assertIs<Found.NotRunning>(discovery().find())
        assertIs<Found.Running>(discovery(host = "OTHER-BOX.lan").find())
        assertEquals(dir.resolve("hosts/laptop").resolve("server.json"), discovery(host = "laptop.example.ts.net").file())
    }

    @Test
    fun `an empty host name is localhost, and one that can't be read finds no server and says why`() {
        assertEquals(dir.resolve("hosts/localhost").resolve("server.json"), discovery(host = "").file())
        assertEquals(dir.resolve("hosts/localhost").resolve("server.json"), discovery(host = " \n").file())
        assertEquals(dir.resolve("hosts/localhost").resolve("server.json"), discovery(host = ".local").file())
        write(file(), folder = dir.resolve("hosts/localhost"))
        assertIs<Found.Running>(discovery(host = "").find())
        attestAsked.clear()
        // gethostname() couldn't be asked at all: not "localhost", whose server may be another machine's (a shared home).
        assertNull(discovery(host = null).file())
        val throwing = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, hostName = { error("no name") })
        assertNull(throwing.file())
        for (d in listOf(discovery(host = null), throwing)) {
            val why = assertIs<Found.NotRunning>(d.find()).why
            assertTrue("host name" in why, why)
        }
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `host names are normalised as the contract says`() {
        val cases = listOf(
            "laptop" to "laptop",
            "Adas-Mac-mini.local" to "adas-mac-mini",
            "laptop.example.ts.net" to "laptop",
            "BUILD-07" to "build-07",
            "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789" to "abcdefghijklmnopqrstuvwxyz0123456789",
            "my_box 1" to "my-box-1",
            "a/b\\c" to "a-b-c",
            "Café" to "caf-",                               // non-ASCII is a dash, not lowercased
            "CAFÉ" to "caf-",
            "\u0130stanbul" to "-stanbul",                  // dotted capital I: one code point, one dash, no "i̇"
            "\u212A" to "-",                                // the Kelvin sign isn't k
            "a\uD83D\uDE00b" to "a-b",                      // one dash per code point, not per UTF-16 unit
            "日本" to "--",
            "x\u0000y" to "x-y",
            "a..b" to "a",
            "..." to "localhost",
            "." to "localhost",
            ".hidden" to "localhost",
            "" to "localhost",
            "-" to "-",
            "--" to "--",
            "  host\n" to "host",                           // as fornax-api strips first
            "\thost.example.com " to "host",
            "a b.c d" to "a-b",
            "UPPER.Lower" to "upper",
            "host:8080" to "host-8080",
            // fornax4j#1029's vectors: only ASCII whitespace (U+0009..U+000D, U+0020) is stripped, from both ends.
            "Café-Box.lan" to "caf--box",
            "工作站-1" to "----1",                          // three code points, three dashes, then its own "-"
            "\u000Bhost\u000C\r" to "host",
            "\u00A0host\u3000" to "-host-",               // no-break and ideographic spaces are not stripped: dashes
            "\u2003host\u001C" to "-host-",               // nor other Unicode white space Java's strip() takes
        )
        for ((raw, want) in cases) assertEquals(want, ServerDiscovery.normalizeHost(raw), raw)
        assertEquals("localhost", ServerDiscovery.normalizeHost(null))
        // Every single code point of the BMP and a few beyond: ASCII letters lower, digits and '-' kept, all else one '-'.
        for (c in (0..0x2FFF) + (0x1F600..0x1F610)) {
            val s = String(Character.toChars(c))
            if (c == '.'.code || c == ' '.code || c in 0x09..0x0D) continue
            val want = when (c) {
                in 'A'.code..'Z'.code -> (c + 32).toChar().toString()
                in 'a'.code..'z'.code, in '0'.code..'9'.code, '-'.code -> s
                else -> "-"
            }
            assertEquals(want, ServerDiscovery.normalizeHost(s), "U+%04X".format(c))
        }
        // Never a path's . or .., nor a separator.
        for (raw in listOf(".", "..", "../etc", "a/../b", "/", "\\")) {
            val n = ServerDiscovery.normalizeHost(raw)
            assertTrue(n != "." && n != ".." && '/' !in n && '\\' !in n && '.' !in n, "$raw -> $n")
        }
    }

    @Test
    fun `host names give the folders in fornax#939's final vector table`() {
        // The contract's table as Fornax4j finalised it (checked there by the Java reference and in Python), verbatim.
        val vectors = listOf(
            " Host-A.local \n" to "host-a",
            "\t\u000B\u000Chost\r\n" to "host",
            "\u3000ws" to "-ws",                 // ideographic space, kept
            "\u3000ws\u3000" to "-ws-",
            "\u00A0ws\u00A0" to "-ws-",          // no-break space, kept
            "\u0085ws" to "-ws",                 // NEL, kept
            "\u001Cws" to "-ws",                 // file separator, kept
            "Café-Box.lan" to "caf--box",
            "工作站-1" to "----1",
            "DESKTOP-7Q2X" to "desktop-7q2x",
            "\uD83D\uDE42pc" to "-pc",          // 🙂, one code point
            "" to "localhost",
            "." to "localhost",
            " \t\n" to "localhost",
        )
        for ((raw, want) in vectors) assertEquals(want, ServerDiscovery.normalizeHost(raw), raw)
        // A name the OS gives that is only Unicode white space is that name (rule 1 strips ASCII only), not "no name".
        assertEquals("\u3000", ServerDiscovery.osHostName("Linux", { "\u3000" }, { "cmdbox" }))
        assertEquals("-", ServerDiscovery.normalizeHost(ServerDiscovery.osHostName("Linux", { "\u3000" }, { "cmdbox" })))
    }

    @Test
    fun `the host name comes from the OS, never DNS`() {
        val read = mutableListOf<Path>()
        val ran = mutableListOf<String>()
        fun name(os: String, env: Map<String, String> = emptyMap(), proc: String? = "linuxbox", cmd: (String) -> String? = { "cmdbox" }) =
            ServerDiscovery.osHostName(os, { read.add(it); proc }, { ran.add(it); cmd(it) }).also { assertTrue(env.isEmpty() || it != env["HOSTNAME"]) }
        assertEquals("linuxbox", name("Linux"))
        assertEquals(listOf(Path.of("/proc/sys/kernel/hostname")), read)
        assertTrue(ran.isEmpty())
        // Linux without /proc: the hostname command, which prints gethostname(); never HOSTNAME (fornax#939: gethostname() only).
        assertEquals("cmdbox", name("Linux", proc = null))
        assertNull(name("Linux", mapOf("HOSTNAME" to "envbox"), proc = null, cmd = { null }))
        assertNull(name("Mac OS X", mapOf("HOSTNAME" to "envbox"), cmd = { null }))
        // An empty name, as gethostname() gave it, is that name (localhost), not a reason to look elsewhere.
        ran.clear()
        assertEquals("", name("Linux", mapOf("HOSTNAME" to "envbox"), proc = ""))
        assertTrue(ran.isEmpty())
        ran.clear()
        assertEquals("cmdbox", name("Mac OS X"))
        assertEquals(listOf("/bin/hostname"), ran)
        ran.clear()
        read.clear()
        // Windows: GetComputerNameExW (fornax4j#1029), not read yet; never hostname.exe (code-page output) nor COMPUTERNAME.
        assertNull(name("Windows 11", mapOf("SystemRoot" to "C:\\Windows", "COMPUTERNAME" to "NETBIOS", "HOSTNAME" to "envbox")))
        assertTrue(ran.isEmpty() && read.isEmpty())
        assertEquals("cmdbox", name("FreeBSD"))
        assertEquals("localhost", ServerDiscovery.normalizeHost(name("FreeBSD", mapOf("HOSTNAME" to "envbox"), cmd = { "  " })))
        // On this (Linux) machine: the kernel's name, as gethostname gives it.
        if (System.getProperty("os.name").lowercase().startsWith("linux")) {
            assertEquals(Files.readString(Path.of("/proc/sys/kernel/hostname")).trim(), ServerDiscovery.osHostName("Linux"))
        }
    }

    @Test
    fun `on Windows no server is found until its host name can be read as the contract says (fornax4j#1029)`() {
        val win = discovery(os = "Windows 11", host = null)
        val f = assertIs<Found.NotRunning>(win.find())
        assertTrue("fornax4j#1029" in f.why, f.why)
        assertTrue(attestAsked.isEmpty())
        // Said once in the log, not every 30 s.
        win.findAndSay(win.findAndSay(null))
        assertEquals(1, logs.size)
    }

    @Test
    fun `the key is the credentials' choice, and with none no call is made`() {
        write(file())
        val own = assertIs<Found.Running>(discovery(credentials = { FornaxKey("mails-own-key") }).find())
        assertEquals("Bearer mails-own-key", own.server.key.bearer())
        assertEquals("Bearer mails-own-key", attestAsked.single().second)
        attestAsked.clear()
        assertIs<Found.NotRunning>(discovery(credentials = { null }).find())
        assertTrue(attestAsked.isEmpty())
        assertFalse(token in FornaxKey(token).toString())
    }

    // The challenge and answer, as fornax-server computes them; the expected values computed apart, with Python's hmac:
    //   K = sha256(token.utf8); nonce = b64url(bytes 0..15) = "AAECAwQFBgcICQoLDA0ODw"
    //   mac = b64url(HMAC(K, "fornax-challenge.v1." + nonce)); answer = b64url(HMAC(K, "fornax-attest.v1." + nonce))
    @Test
    fun `the challenge and answer are the contract's bytes`() {
        val k = FornaxKey(token).attestationKey()
        val nonce = "AAECAwQFBgcICQoLDA0ODw"
        assertEquals("$nonce.WodEua8kCPiZJoaeVvv2wSJ9ZwnSZWD_f0MYl3j45eM", Attestation.challenge(k, nonce))
        assertEquals("Ifac_RG3oDTxi7qV_fgVUURTGFCe7IKY5eiPh-XpWp8", String(Attestation.mac(k, Attestation.ANSWER_LABEL, nonce)))
        assertTrue(Attestation.answered(k, nonce, listOf("Ifac_RG3oDTxi7qV_fgVUURTGFCe7IKY5eiPh-XpWp8")))
        assertFalse(Attestation.answered(k, nonce, listOf("Ifac_RG3oDTxi7qV_fgVUURTGFCe7IKY5eiPh-XpWp9")))
        assertFalse(Attestation.answered(k, nonce, listOf("Ifac_RG3oDTxi7qV_fgVUURTGFCe7IKY5eiPh-XpWp8=")))
        assertFalse(Attestation.answered(k, nonce, emptyList()))
        assertFalse(Attestation.answered(k, nonce, List(2) { "Ifac_RG3oDTxi7qV_fgVUURTGFCe7IKY5eiPh-XpWp8" }))
        // A fresh 16-byte nonce each time, unpadded base64url.
        val nonces = List(50) { Attestation.nonce() }
        assertEquals(50, nonces.toSet().size)
        nonces.forEach { n -> assertEquals(22, n.length); assertEquals(16, java.util.Base64.getUrlDecoder().decode(n).size); assertTrue(n.all { it.isLetterOrDigit() || it == '-' || it == '_' }) }
    }

    // fornax#939's own test vector ("How a client reads it", step 2): the token is bytes 0x00..0x1f as base64url, K the
    // SHA-256 of its UTF-8 text. The answer header's surrounding whitespace is stripped, and nothing else forgiven.
    @Test
    fun `the contract's test vector`() {
        val key = FornaxKey("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8")
        val k = key.attestationKey()
        assertEquals("ea866a757e4c38babfa8127cbe9a409d3e1f93a00ff1488ff735fcf917afffd0", k.joinToString("") { "%02x".format(it) })
        val nonce = "AAECAwQFBgcICQoLDA0ODw"
        assertEquals("AAECAwQFBgcICQoLDA0ODw.-fsYBf4lDIv7wwNLARIy0gdd3ywnvRfN-Lvbo3Ootlg", Attestation.challenge(k, nonce))
        val answer = "pyF9GCQnqaXXUSBj4TeQYihg6rPwtS8CWFuQHDHQlhU"
        assertTrue(Attestation.answered(k, nonce, listOf(answer)))
        assertTrue(Attestation.answered(k, nonce, listOf(" $answer\t")))
        for (wrong in listOf("$answer=", answer.lowercase(), "\"$answer\"", answer.dropLast(1), "Bearer $answer", "$answer.", ""))
            assertFalse(Attestation.answered(k, nonce, listOf(wrong)), wrong)
    }

    @Test
    fun `a key that can't be a header value is no key, and never shows in an exception`() {
        // The JDK's "invalid header value" exception quotes the whole value: the key would be in it, and so in a log.
        for (bad in listOf("tok\nen", "tok en", "tok\u00e9n", "tok\u0000en")) {
            val e = runCatching { FornaxKey(bad) }.exceptionOrNull()
            assertIs<IllegalArgumentException>(e, bad)
            assertFalse(bad in e.toString(), e.toString())
        }
        write(file().replace(token, "$token\\n"))
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(attestAsked.isEmpty())
    }

    @Test
    fun `a file over 64 KiB is not read`() {
        val pad = " ".repeat(ServerDiscovery.MAX_BYTES)
        write(file().replace("}", "$pad}"))
        assertIs<Found.NotRunning>(discovery().find())
        assertTrue(attestAsked.isEmpty())
        write(file().replace("}", " ".repeat(ServerDiscovery.MAX_BYTES - file().length) + "}"))
        assertIs<Found.Running>(discovery().find())
    }

    /** How a fake process at the port answers GET /health. */
    enum class Mode { RIGHT, RIGHT_BUT_401, RIGHT_BUT_REDIRECT, WRONG_KEY, ECHO_CHALLENGE, MISSING, DUPLICATED, JOINED, LATE, ACCEPTS_TOKEN }

    /** A fake process on loopback in [mode]: every Authorization header it was sent is in [auths] (null for none). */
    private class Fake(val mode: Mode, token: String) : AutoCloseable {
        val auths = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val paths = java.util.concurrent.ConcurrentLinkedQueue<String>()
        private val right = FakeAttestor(token)
        private val wrong = FakeAttestor("another-servers-token")
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
            createContext("/") { ex ->
                try {
                    ex.requestHeaders.getFirst("Authorization")?.let { auths += it }
                    paths += ex.requestURI.path
                    if (ex.requestURI.toString().contains(token)) error("token in the URL")
                    val h = ex.responseHeaders
                    val answer = right.answer(ex.requestHeaders)
                    var status = 200
                    if (ex.requestURI.path == "/health") when (mode) {
                        Mode.RIGHT -> answer?.let { h.add("X-Desk-Attestation", it) }
                        Mode.RIGHT_BUT_401 -> { status = 401; answer?.let { h.add("X-Desk-Attestation", it) } }
                        // Any status counts, but a redirect is never followed: the key would go where it points.
                        Mode.RIGHT_BUT_REDIRECT -> { status = 307; h.add("Location", "/elsewhere"); answer?.let { h.add("X-Desk-Attestation", it) } }
                        Mode.WRONG_KEY -> wrong.answer(ex.requestHeaders)?.let { h.add("X-Desk-Attestation", it) }
                        Mode.ECHO_CHALLENGE -> h.add("X-Desk-Attestation", ex.requestHeaders.getFirst("X-Desk-Challenge").substringAfter('.'))
                        Mode.MISSING -> {}
                        Mode.DUPLICATED -> answer?.let { h.add("X-Desk-Attestation", it); h.add("X-Desk-Attestation", it) }
                        Mode.JOINED -> answer?.let { h.add("X-Desk-Attestation", "$it, $it") }
                        Mode.LATE -> { Thread.sleep(3_000); answer?.let { h.add("X-Desk-Attestation", it) } }
                        Mode.ACCEPTS_TOKEN -> status = if (ex.requestHeaders.getFirst("Authorization") != null) 200 else 401
                    } else if (ex.requestURI.path == "/v1/embeddings") {
                        val out = """{"object":"list","model":"m","data":[{"index":0,"embedding":[1.0]}]}""".toByteArray()
                        ex.sendResponseHeaders(200, out.size.toLong()); ex.responseBody.write(out); return@createContext
                    }
                    ex.sendResponseHeaders(status, -1)
                } catch (_: Exception) {
                } finally {
                    ex.close()
                }
            }
            start()
        }
        val url = URI("http://127.0.0.1:${server.address.port}")
        override fun close() = server.stop(0)
    }

    private val ATTESTING = setOf(Mode.RIGHT, Mode.RIGHT_BUT_401, Mode.RIGHT_BUT_REDIRECT)

    @Test
    fun `only a process that proves it holds the key attests, and none is ever sent the key to prove it`() {
        for (mode in Mode.entries) {
            Fake(mode, token).use { fake ->
                val started = System.nanoTime()
                val ok = Attestation.attests(fake.url, FornaxKey(token))
                val took = (System.nanoTime() - started) / 1_000_000
                assertEquals(mode in ATTESTING, ok, mode.name)
                assertTrue(fake.auths.isEmpty(), "$mode was sent ${fake.auths}")
                assertEquals(listOf("/health"), fake.paths.toList(), mode.name)
                if (mode == Mode.LATE) assertTrue(took < 2_800, "a late answer is waited for 2 s, not $took ms")
            }
        }
        // Nothing listening: no attestation.
        val free = java.net.ServerSocket(0).use { it.localPort }
        assertFalse(Attestation.attests(URI("http://127.0.0.1:$free"), FornaxKey(token)))
    }

    @Test
    fun `Mail sends the key only after a valid attestation, and never to a process that gave none`() {
        for (mode in Mode.entries) {
            Fake(mode, token).use { fake ->
                write(file(url = fake.url.toString()).replace("\"port\": 54154", "\"port\": ${fake.url.port}"))
                val d = ServerDiscovery(env = mapOf("FORNAX_DATA_DIR" to dir.toString())::get, hostName = { "test-box" }, pidAlive = { true }, log = { logs += it })
                val models = FornaxModels(d, log = { logs += it })
                val result = runCatching { models.embed(listOf("x")) }
                if (mode in ATTESTING) {
                    assertTrue(result.isSuccess, "$mode: $result")
                    // The challenge first, with no key; only then the request, with it.
                    assertEquals(listOf("/health", "/v1/embeddings"), fake.paths.toList(), mode.name)
                    assertEquals(listOf("Bearer $token"), fake.auths.toList(), mode.name)
                } else {
                    assertIs<ModelsException.NoServer>(result.exceptionOrNull(), mode.name)
                    assertTrue(fake.auths.isEmpty(), "$mode was sent ${fake.auths}")
                    assertEquals(listOf("/health"), fake.paths.toList(), mode.name)
                }
            }
        }
    }
}
