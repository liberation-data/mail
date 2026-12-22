import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom

plugins {
    kotlin("jvm") version "2.2.20"
    application
}

repositories {
    mavenCentral()
}

// The other databases' stacks drivine4j brings, which Mail, on SQLite only, never loads (#32): FalkorDB's client
// (jfalkordb, and Jedis with its pool, JSON and Gson), and the Neo4j driver's transport (Bolt over Netty, its pooled
// and routed connections, Reactor). drivine4j loads them only when a Neo4j or FalkorDB database is configured
// (Neo4jConnectionProvider, FalkorDbConnectionProvider). Kept: the Neo4j driver's own jar and neo4j-bolt-connection,
// whose value types drivine4j 12 uses on every backend (TransformPostProcessor checks each row for a MapValue,
// Neo4jObjectMapper registers IsoDuration), and HikariCP, which pools SQLite's connections too.
// "group" leaves out the whole group, "group:module" one module.
val otherDatabaseStacks = listOf(
    "com.falkordb", "redis.clients", "redis.clients.authentication", "org.apache.commons:commons-pool2", "org.json:json",
    "com.google.code.gson",
    "io.netty", "io.projectreactor", "org.reactivestreams",
    "org.neo4j.bolt:neo4j-bolt-connection-netty", "org.neo4j.bolt:neo4j-bolt-connection-pooled",
    "org.neo4j.bolt:neo4j-bolt-connection-routed",
)

dependencies {
    // Drivine's POM gives Testcontainers' Neo4j module compile scope, and with it JUnit 4, Hamcrest and docker-java;
    // only Drivine's own test helpers (org.drivine.test) use them, and Mail runs no containers: left out (#9).
    implementation("org.drivine:drivine4j:12.0.0") {
        exclude(group = "org.testcontainers")
        for (left in otherDatabaseStacks) {
            val (group, module) = left.split(":").let { it[0] to it.getOrNull(1) }
            if (module == null) exclude(group = group) else exclude(group = group, module = module)
        }
    }
    // The SQLite backend: the version drivine4j 12.0.0 builds and tests against.
    implementation("org.xerial:sqlite-jdbc:3.53.2.1")
    // drivine4j brings Jackson at runtime; the service uses it directly.
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.19.2")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.19.2")
    // Mail's HTML, cleaned to what a sandboxed reader may show.
    implementation("org.jsoup:jsoup:1.22.2")
    // Each account's sign-in in the system keyring: Secret Service (Linux), Keychain (Mac), Credential Manager (Windows).
    implementation("com.github.javakeyring:java-keyring:1.0.4")
    // IMAP (Zoho Mail, iCloud Mail, any IMAP server) and MIME parsing: Eclipse Angus Mail, Jakarta Mail's implementation.
    implementation("org.eclipse.angus:angus-mail:2.0.5")
    // Thumbnails and Quick Look pages of PDFs: the first page drawn small (Thumbs.kt).
    implementation("org.apache.pdfbox:pdfbox:3.0.8")
    // Pictures javax.imageio doesn't read itself: WebP, and the CMYK JPEGs scanners make. Pure Java.
    implementation("com.twelvemonkeys.imageio:imageio-webp:3.15.3")
    implementation("com.twelvemonkeys.imageio:imageio-jpeg:3.15.3")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")
    testImplementation(kotlin("test-junit5"))
    // An IMAP server inside the tests: never a real mailbox. Its own copy of Angus is left out (angus-mail has the same classes).
    testImplementation("com.icegreen:greenmail:2.1.18") {
        exclude(group = "org.eclipse.angus", module = "jakarta.mail")
    }
    // A file system in memory with Windows' access lists and no POSIX permissions (OwnerOnlyTest).
    testImplementation("com.google.jimfs:jimfs:1.3.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

// Test and container libraries the service must never ship (#9), and the database stacks left out above (#32): its
// runtime classpath is what the desktop app packs. "group" bans the whole group, "group:module" one module.
val testOnlyGroups = listOf(
    "org.testcontainers", "junit", "org.junit", "org.junit.jupiter", "org.junit.platform", "org.hamcrest",
    "com.github.docker-java", "org.rnorth.duct-tape", "com.icegreen", "org.mockito", "io.mockk", "org.assertj",
)
val checkRuntimeClasspath by tasks.registering {
    description = "Fails if a test or container library, or another database's stack, is on the runtime classpath."
    // The resolved graph as a provider and the lists as locals: the action then holds no script or Configuration,
    // so it works with the configuration cache.
    val root = configurations.runtimeClasspath.flatMap { it.incoming.resolutionResult.rootComponent }
    val banned = testOnlyGroups.toSet()
    val stacks = otherDatabaseStacks.toSet()
    inputs.files(configurations.runtimeClasspath)
    doLast {
        val seen = mutableSetOf<ResolvedComponentResult>()
        val next = ArrayDeque(listOf(root.get()))
        while (next.isNotEmpty()) {
            val c = next.removeFirst()
            if (seen.add(c)) c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { next.add(it.selected) }
        }
        fun List<org.gradle.api.artifacts.ModuleVersionIdentifier>.matching(list: Set<String>) =
            filter { it.group in list || "${it.group}:${it.name}" in list }.map { "${it.group}:${it.name}:${it.version}" }.sorted()
        val modules = seen.mapNotNull { it.moduleVersion }
        val testOnly = modules.matching(banned)
        val otherStacks = modules.matching(stacks)
        check(testOnly.isEmpty() && otherStacks.isEmpty()) {
            listOfNotNull(
                testOnly.takeIf { it.isNotEmpty() }?.let { "Test or container libraries: ${it.joinToString()}" },
                otherStacks.takeIf { it.isNotEmpty() }?.let {
                    "Other databases' stacks, which Mail on SQLite never loads (#32): ${it.joinToString()}"
                },
            ).joinToString("; ", prefix = "On the service's runtime classpath (exclude them where they come in; " +
                "./gradlew dependencies --configuration runtimeClasspath shows how): ")
        }
    }
}
tasks.named("check") { dependsOn(checkRuntimeClasspath) }
tasks.named("installDist") { dependsOn(checkRuntimeClasspath) }

/**
 * A temp folder for each test run, removed when the run ends (#305), as electron/test-temp.mjs does for vitest and the
 * end-to-end scripts; the two must stay alike, as either may clear the other's. Each run's folder is in
 * <tmp>/liberation-mail-tests-<user>/, named <kind>-<pid>-<start>-<random>: the run's process id and a hash of when that
 * process started (Linux: field 22 of /proc/<pid>/stat; macOS: `ps -o lstart=`, in C and UTC; Windows: only whether it
 * is running), made in one step with its folder. A killed run can't remove its own, so each run first removes those
 * whose process has gone or whose id another process holds now; one still going is never touched, however long it has
 * run, in this checkout or another. Anything else in the parent folder is left as it is, and the parent itself is
 * removed by the last run to end in it.
 */
object TestTemp {
    private val run = Regex("^[a-z0-9]+-(\\d+)-([0-9a-f]{8})-")
    private const val UNKNOWN = "\u0000unknown"
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    private val ownerOnly = PosixFilePermissions.fromString("rwx------")

    /** And -ns<id> after it in a Linux pid namespace other than the first (a container's), -time<id> in a time one, as test-temp.mjs. */
    fun parent(): Path = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().resolve(
        "liberation-mail-tests-" + System.getProperty("user.name").replace(Regex("[^A-Za-z0-9._-]"), "_") + namespace())

    private fun namespace(): String {
        if (System.getProperty("os.name") != "Linux") return ""
        // A time namespace's start times are shifted by its boot time's offset, so its runs can't judge the host's either.
        fun other(kind: String, first: String, mark: String): String {
            val ns = runCatching { Files.readSymbolicLink(Path.of("/proc/self/ns/$kind")).toString().filter(Char::isDigit) }.getOrNull()
            return if (ns == null || ns == first) "" else "$mark$ns"
        }
        return other("pid", "4026531836", "-ns") + other("time", "4026531834", "-time")
    }

    /** When process [pid] started, as text test-temp.mjs reads the same; null once it has gone. */
    fun startOf(pid: Long): String? {
        if (System.getProperty("os.name") == "Linux") {
            // Another pid namespace's /proc (`unshare --pid` without --mount-proc) names other processes: not read, as test-temp.mjs.
            if (!procIsOurs) return UNKNOWN
            val stat = try { Files.readString(Path.of("/proc/$pid/stat")) } catch (e: NoSuchFileException) { return null } catch (e: IOException) { return UNKNOWN }
            // After the command's name, in parentheses, which may hold spaces: field 3 on, so field 22 is the 20th.
            return stat.substring(stat.lastIndexOf(')') + 2).split(' ').getOrNull(19) ?: UNKNOWN
        }
        if (windows) return if (ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) "running" else null
        val ps = try {
            ProcessBuilder("ps", "-o", "lstart=", "-p", "$pid").redirectError(ProcessBuilder.Redirect.DISCARD)
                .also { it.environment()["LC_ALL"] = "C"; it.environment()["TZ"] = "UTC" }.start()
        } catch (e: IOException) { return UNKNOWN }
        val out = ps.inputStream.readAllBytes().toString(Charsets.UTF_8).trim()
        val status = ps.waitFor()
        return out.ifEmpty { if (status == 1) null else UNKNOWN }
    }

    private val procIsOurs by lazy {
        runCatching { Files.readSymbolicLink(Path.of("/proc/self")).toString() == ProcessHandle.current().pid().toString() }.getOrDefault(false)
    }

    private fun hash(start: String) = MessageDigest.getInstance("SHA-256").digest(start.toByteArray())
        .joinToString("") { "%02x".format(it) }.take(8)

    /** Whether the run that made folder [name] has gone: its process has, or its id is another process's now. */
    fun gone(name: String): Boolean {
        val (pid, start) = run.find(name)?.destructured ?: return false
        val now = startOf(pid.toLong())
        return now == null || (now != UNKNOWN && hash(now) != start)
    }

    /** Removes a folder and all in it, a folder closed to its owner too (a test may chmod 000 or 500 one). Never follows a link. */
    fun remove(dir: Path) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
        runCatching {
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                    // A folder it can read but not write (AddressBooksTest's, killed before it put it back): opened.
                    if (posix && Files.isWritable(d).not()) runCatching { Files.setPosixFilePermissions(d, ownerOnly) }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    runCatching { Files.delete(file) }
                    return FileVisitResult.CONTINUE
                }
                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    // A folder it can't read: opened to its owner, and walked again. What is left, the next run tries again.
                    if (posix && Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) && Files.isReadable(file).not()) {
                        if (runCatching { Files.setPosixFilePermissions(file, ownerOnly) }.isSuccess) remove(file)
                    } else runCatching { Files.delete(file) }
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(d: Path, exc: IOException?): FileVisitResult {
                    runCatching { Files.delete(d) }
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }

    /** Removes the folders of runs that have gone. */
    fun clearGone(parent: Path = parent()) {
        val names = runCatching { Files.list(parent).use { s -> s.map { it.fileName.toString() }.toList() } }.getOrNull() ?: return
        for (name in names) if (gone(name)) remove(parent.resolve(name))
    }

    /** Clears runs gone, then makes this run's folder, [kind] naming what runs. */
    fun makeRunFolder(kind: String, parent: Path = parent()): Path {
        val attrs = if (posix) arrayOf(PosixFilePermissions.asFileAttribute(ownerOnly)) else emptyArray()
        val pid = ProcessHandle.current().pid()
        // Unnamed, a run still going would look gone to a run that can tell.
        val own = checkNotNull(startOf(pid)?.takeIf { it != UNKNOWN }) { "can't tell when this process started, so can't name its temp folder" }
        // The parent made if it isn't there (the temp folder too, as test-temp.mjs), and refused unless a folder of this
        // user's, not a link: checked before clearing, so nothing is cleared through a link or in someone else's folder.
        fun ownParent() {
            try { Files.createDirectories(parent, *attrs) } catch (e: FileAlreadyExistsException) { /* a file or link: refused below */ }
            // Owners are checked where POSIX names them as user.name; Windows' are DOMAIN\user (as test-temp.mjs, uid only).
            check(Files.readAttributes(parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isDirectory &&
                (!posix || Files.getOwner(parent, LinkOption.NOFOLLOW_LINKS).name == System.getProperty("user.name"))) {
                "$parent isn't a folder of this user's: remove it, or set java.io.tmpdir to another temp folder"
            }
        }
        var cleared = false
        val letters = "abcdefghijklmnopqrstuvwxyz0123456789"
        val random = SecureRandom()
        while (true) {
            val name = "$kind-$pid-${hash(own)}-" + (1..6).map { letters[random.nextInt(letters.length)] }.joinToString("")
            try {
                // Both throw NoSuchFileException if it was removed just now, so made again.
                ownParent()
                if (!cleared) clearGone(parent)
                cleared = true
                return Files.createDirectory(parent.resolve(name), *attrs)
            } catch (e: FileAlreadyExistsException) {
                // Another name.
            } catch (e: NoSuchFileException) {
                // The parent removed by a run that ended just now, as the last in it (removeRunFolder): made again.
            }
        }
    }

    /** Removes a run's folder, and the parent folder too when no other run's is in it, so nothing is left behind. */
    fun removeRunFolder(dir: Path) {
        remove(dir)
        // Refused while another run's folder (or anything else) is in it.
        runCatching { Files.delete(dir.parent) }
    }
}

/** The service tests' run folder: made as the first Test task starts, removed when the build ends, failed or not. */
abstract class TestTempRoot : BuildService<BuildServiceParameters.None>, AutoCloseable {
    private val made = lazy { TestTemp.makeRunFolder("gradle") }
    val folder: Path get() = made.value
    override fun close() {
        if (made.isInitialized()) TestTemp.removeRunFolder(made.value)
    }
}

val testTempRoot = gradle.sharedServices.registerIfAbsent("testTempRoot", TestTempRoot::class) {}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Never the real mailbox, token or database: tests use fixtures and temp files.
    systemProperty("mail.test", "true")
    systemProperty("java.awt.headless", "true")
    // Every temp file a test makes, and those of the libraries and processes it starts (SQLite's native library, a
    // dbus-daemon), in the run's own folder (#305). Set as the task starts, so not an input: the task stays up to date.
    usesService(testTempRoot)
    val root = testTempRoot
    doFirst {
        val dir = root.get().folder.toString()
        systemProperty("java.io.tmpdir", dir)
        environment("TMPDIR", dir)
    }
}

// The service JVM's memory flags, the desktop app's too: package.json's mailService.jvm.memory (docs/DESKTOP.md, "The
// service's memory"). G1, which they are for, is the JVM's own choice on 2 or more CPUs and 1.8 GB or more; not named
// here, so JAVA_OPTS can choose another collector. Compact object headers need Java 25 (the service runs on 21): add
// them in JAVA_OPTS on 25.
@Suppress("UNCHECKED_CAST")
val memoryFlags = ((groovy.json.JsonSlurper().parse(file("../package.json")) as Map<String, Any>)
    .let { it["mailService"] as Map<String, Any> }.let { it["jvm"] as Map<String, Any> })["memory"] as List<String>

application {
    mainClass.set("org.liberationdata.mail.MainKt")
    applicationDefaultJvmArgs = memoryFlags + listOf("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}

tasks.named<JavaExec>("run") {
    // ./gradlew run --args="serve --port 5198"
    standardInput = System.`in`
}
