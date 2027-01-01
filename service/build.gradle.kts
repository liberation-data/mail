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
import java.security.SecureRandom

plugins {
    kotlin("jvm") version "2.2.20"
    application
}

// Where dependencies come from: settings.gradle.kts.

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

// What Embabel and Dice bring that Mail's AI never loads (#714): left out, and the start, Embabel's platform and a Dice
// extraction checked to work without them (ai/PropositionsTest.kt). "group" leaves out the whole group, "group:module" one.
//  - Spring AI's MCP client and the MCP SDK (spring-ai-starter-mcp-client, its autoconfiguration, spring-ai-mcp and its
//    annotations): Mail calls no MCP server, and spring.ai.mcp.client.enabled is false (ai/AiPlatform.kt).
//  - JTokkit, OpenAI's tokenizer: for counting an OpenAI model's tokens; Mail's models are Fornax4j's.
//  - Logback, and Spring Boot's logging starter with it (and its bridges from Log4j and JUL): the service logs through
//    slf4j-simple, and two providers would leave which one logs to chance.
//  - tuProlog: Dice's Prolog reasoning over a store of propositions; Mail keeps none and only extracts.
//  - commons-net and java-ipv6: Jinjava's filters for IP addresses, which no prompt of Dice's or Mail's uses.
val aiLeftOut = listOf(
    "org.springframework.ai:spring-ai-starter-mcp-client", "org.springframework.ai:spring-ai-autoconfigure-mcp-client-httpclient",
    "org.springframework.ai:spring-ai-autoconfigure-mcp-client-common", "org.springframework.ai:spring-ai-mcp",
    "org.springframework.ai:spring-ai-mcp-annotations", "io.modelcontextprotocol.sdk",
    "com.knuddels:jtokkit",
    "org.springframework.boot:spring-boot-starter-logging", "ch.qos.logback", "org.apache.logging.log4j:log4j-to-slf4j", "org.slf4j:jul-to-slf4j",
    "it.unibo.tuprolog",
    "commons-net:commons-net", "com.googlecode.java-ipv6:java-ipv6",
    "com.networknt",
)
// Of otherDatabaseStacks, what Embabel's Spring AI needs: Reactor (ChatModel's stream gives a Flux).
val aiNeeds = listOf("io.projectreactor", "org.reactivestreams")

dependencies {
    // Drivine's POM gives Testcontainers' Neo4j module compile scope, and with it JUnit 4, Hamcrest and docker-java;
    // only Drivine's own test helpers (org.drivine.test) use them, and Mail runs no containers: left out (#9).
    implementation("org.drivine:drivine4j:12.3.0") {
        exclude(group = "org.testcontainers")
        for (left in otherDatabaseStacks) {
            val (group, module) = left.split(":").let { it[0] to it.getOrNull(1) }
            if (module == null) exclude(group = group) else exclude(group = group, module = module)
        }
    }
    // The SQLite backend: the version drivine4j 12.3.0 builds and tests against.
    implementation("org.xerial:sqlite-jdbc:3.53.2.1")
    // drivine4j brings Jackson at runtime; the service uses it directly.
    // 2.21, as Embabel's Spring Boot 4 has it (#714): the version that runs either way.
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.21.7")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.7")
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
    // Finding (and, with its install's launcher, starting) the Fornax4j server this user's apps share: Fornax4j's own
    // client of its discovery file and its proof, SharedServer. No dependencies of its own. Built for Java 22. 0.4.14 finds
    // an install for all users through the machine's install record, and says an install whose app has moved (#805).
    implementation("org.fornax4j:fornax-api:0.4.14")
    // AI over the mail (#714): Embabel's agent platform, and Dice, which finds what a thread's messages say (its
    // propositions). Loaded in the background once the window's first pages are out (ai/Ai.kt); models only through Mail's
    // own client (ai/MailChatModel.kt). What they bring that Mail never loads is left out: aiLeftOut, below.
    // rag-core: Dice's chunks (Chunk) are its, and Dice's POM has it provided. rag-graph, below.
    for (ai in listOf("com.embabel.agent:embabel-agent-starter:1.5.6", "com.embabel.agent:embabel-agent-rag-core:1.5.6", "com.embabel.dice:dice:0.5.0")) {
        implementation(ai) {
            for (left in aiLeftOut) {
                val (group, module) = left.split(":").let { it[0] to it.getOrNull(1) }
                if (module == null) exclude(group = group) else exclude(group = group, module = module)
            }
        }
    }
    // rag-graph (#413): passages of the mail in a graph of their own, on Drivine and SQLite as the store is (ai/Passages.kt).
    // A snapshot of 0.6.0, pinned to one build by its timestamp: 0.5.0, its newest release, has no SQLite. Moves to 0.6.0
    // when embabel-agent-rag-graph#92 ships.
    // Its Drivine comes as drivine4j's Spring Boot starter, which brings Drivine's own Spring autoconfiguration (that Embabel's
    // context would pick up), Spring transactions and its code generator, none used by rag-graph's classes: left out, for
    // drivine4j itself, above (this build of rag-graph names 12.2.0).
    implementation("com.embabel.agent:embabel-agent-rag-graph:0.6.0-20261226.221552-26") {
        exclude(group = "org.drivine", module = "drivine4j-spring-boot-starter")
        exclude(group = "org.testcontainers")
        for (left in aiLeftOut + otherDatabaseStacks - aiNeeds) {
            val (group, module) = left.split(":").let { it[0] to it.getOrNull(1) }
            if (module == null) exclude(group = group) else exclude(group = group, module = module)
        }
    }
    constraints {
        // rag-graph's own, which it asks for at Embabel 1.5.3: at the version of the rest of Embabel here.
        implementation("com.embabel.agent:embabel-agent-rag-pipeline:1.5.6")
    }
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
        jvmTarget = JvmTarget.JVM_22
    }
}

// Java 22 at least: fornax-api, which finds Fornax4j's server, is built for it (it asks the OS through the FFM API).
java {
    sourceCompatibility = JavaVersion.VERSION_22
    targetCompatibility = JavaVersion.VERSION_22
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
    // Reactor is Spring AI's too (ChatModel.stream gives a Flux), which Mail's AI loads (#714): no longer the Neo4j driver's alone.
    val stacks = (otherDatabaseStacks - aiNeeds).toSet()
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
 * <tmp>/liberation-mail-tests-<user>/, named <kind>-<made>-<random>, <made> the time it was made in seconds since 1970.
 * The build removes its own as it ends, passed, failed or cancelled, and as its JVM stops on SIGINT or SIGTERM. A build
 * killed outright (SIGKILL) can't, so each run, as it starts, removes the folders whose name says they were made more
 * than a day ago ([MAX_AGE]): no run lasts that long, and nothing else is asked, neither the run's process nor the
 * folder's times. A run going on for more than a day would lose its folder. Names that don't read so are left as they
 * are, and the parent itself is removed by the last run to end in it.
 */
object TestTemp {
    /** test-temp.mjs's RUN, the same text (RunTempFolderTest checks it is). */
    val run = Regex("^[a-z][a-z0-9]*-(\\d{1,12})-[A-Za-z0-9]{6}$")
    /** In seconds: a day, as test-temp.mjs's MAX_AGE. */
    const val MAX_AGE = 24L * 60 * 60
    private val posix = FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
    private val ownerOnly = PosixFilePermissions.fromString("rwx------")

    fun parent(): Path = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().resolve(
        "liberation-mail-tests-" + System.getProperty("user.name").replace(Regex("[^A-Za-z0-9._-]"), "_"))

    private fun now() = System.currentTimeMillis() / 1000

    /** Whether folder [name] is a run's made more than [MAX_AGE] before now. */
    fun old(name: String): Boolean {
        // matchEntire: Java's $ also matches before a last line break, as JavaScript's doesn't (RunTempFolderTest).
        val made = run.matchEntire(name)?.groupValues?.get(1)?.toLong() ?: return false
        return now() - made > MAX_AGE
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

    /** Removes the folders of runs made more than [MAX_AGE] ago: runs killed before they could remove their own. */
    fun clearOld(parent: Path = parent()) {
        val names = runCatching { Files.list(parent).use { s -> s.map { it.fileName.toString() }.toList() } }.getOrNull() ?: return
        for (name in names) if (old(name)) remove(parent.resolve(name))
    }

    /** Clears old runs' folders, then makes this run's, [kind] naming what runs. */
    fun makeRunFolder(kind: String, parent: Path = parent()): Path {
        val attrs = if (posix) arrayOf(PosixFilePermissions.asFileAttribute(ownerOnly)) else emptyArray()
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
        var tries = 0
        val letters = "abcdefghijklmnopqrstuvwxyz0123456789"
        val random = SecureRandom()
        while (true) {
            val name = "$kind-${now()}-" + (1..6).map { letters[random.nextInt(letters.length)] }.joinToString("")
            try {
                // Both throw NoSuchFileException if it was removed just now, so made again.
                ownParent()
                if (!cleared) clearOld(parent)
                cleared = true
                return Files.createDirectory(parent.resolve(name), *attrs)
            } catch (e: FileAlreadyExistsException) {
                // Another name.
            } catch (e: NoSuchFileException) {
                // The parent removed by a run that ended just now, as the last in it (removeRunFolder): made again. A few
                // times only, as a temp folder that is a link to nothing answers so every time (as test-temp.mjs).
                if (++tries == 10) throw e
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

/**
 * The service tests' run folder: made as the first Test task starts, removed when the build ends (close(): passed, failed
 * or cancelled), or as the JVM stops on SIGINT or SIGTERM without ending the build (a shutdown hook, --no-daemon's case).
 */
abstract class TestTempRoot : BuildService<BuildServiceParameters.None>, AutoCloseable {
    private var hook: Thread? = null
    private val made = lazy {
        TestTemp.makeRunFolder("gradle").also { dir ->
            hook = Thread { TestTemp.removeRunFolder(dir) }.also { Runtime.getRuntime().addShutdownHook(it) }
        }
    }
    val folder: Path get() = made.value
    override fun close() {
        if (!made.isInitialized()) return
        // Not held past the build, in a daemon that goes on; refused while the JVM is stopping, when the hook runs anyway.
        hook?.let { runCatching { Runtime.getRuntime().removeShutdownHook(it) } }
        TestTemp.removeRunFolder(made.value)
    }
}

val testTempRoot = gradle.sharedServices.registerIfAbsent("testTempRoot", TestTempRoot::class) {}

tasks.withType<Test> {
    useJUnitPlatform()
    // Side by side on CI's runner, of 4 cores: one at a time, they took nearly the job's 30 minutes.
    if (System.getenv("CI") != null) maxParallelForks = 3
    // -PtestHalf=1 or 2: half the test classes, for two of CI's runners, as all of them came to the 30 minutes again (#681).
    // By a class's name, so each is in one half and there is no list to keep; a class in another goes with that one.
    providers.gradleProperty("testHalf").orNull?.let { half ->
        require(half == "1" || half == "2") { "testHalf is 1 or 2, not $half" }
        exclude { f -> !f.isDirectory && f.name.removeSuffix(".class").substringBefore('$').hashCode().mod(2) + 1 != half.toInt() }
    }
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
        // Never the real Fornax4j: fornax-api finds the account's home, and the `/` under which it looks for the machine's
        // install record (/usr/share/fornax4j/install.json), through the tests' own AccountHome source (TestAccountHome,
        // in this run's folder), and none of the variables that would send it to a real install, a
        // real data directory or a launcher of their own reach the tests.
        listOf("FORNAX_DATA_DIR", "FORNAX_SERVER_COMMAND", "FORNAX_HOME", "FORNAX_BIN_DIR", "XDG_DATA_HOME")
            .forEach { environment.remove(it) }
        // For RunTempFolderTest, which checks test-temp.mjs reads run folders the same.
        systemProperty("mail.test.runFolder", "${TestTemp.run.pattern}\n${TestTemp.MAX_AGE}")
        // And what this copy makes of some names, for it to ask the Node copy the same: a pattern's text alone reads
        // differently in Java and JavaScript (a name ending in a line break). "/" between them: no name holds one.
        val now = System.currentTimeMillis() / 1000
        val names = listOf("gradle-${now - 25 * 3600}-abc123", "vitest-${now - 23 * 3600}-AbC123", "e2e-${now + 25 * 3600}-abc123",
            "gradle-${now - 25 * 3600}-abc123\n", "e2e-${now - 25 * 3600}-abc", "E2E-${now - 25 * 3600}-abc123")
        systemProperty("mail.test.runFolderOld", names.joinToString("/") { "$it=${TestTemp.old(it)}" })
    }
}

// The service JVM's memory flags, the desktop app's too: package.json's mailService.jvm.memory (docs/DESKTOP.md, "The
// service's memory"). G1, which they are for, is the JVM's own choice on 2 or more CPUs and 1.8 GB or more; not named
// here, so JAVA_OPTS can choose another collector. Compact object headers need Java 25 (the service runs on 22): add
// them in JAVA_OPTS on 25.
@Suppress("UNCHECKED_CAST")
val memoryFlags = ((groovy.json.JsonSlurper().parse(file("../package.json")) as Map<String, Any>)
    .let { it["mailService"] as Map<String, Any> }.let { it["jvm"] as Map<String, Any> })["memory"] as List<String>

// ScaleBench (#298) measures the service's memory: its test JVM gets the service's own flags, and glibc's arenas bounded
// as the desktop app bounds them (docs/DESKTOP.md). Only when it is asked for, so the normal run is as it was.
if (System.getenv("MAIL_SCALE_BENCH") != null || System.getenv("MAIL_SCALE_BENCH_KEEP") != null) {
    tasks.withType<Test> {
        // The heap's bounds as Test's own settings, which would otherwise stand (512 MB at most).
        memoryFlags.firstOrNull { it.startsWith("-Xmx") }?.let { maxHeapSize = it.removePrefix("-Xmx") }
        memoryFlags.firstOrNull { it.startsWith("-Xms") }?.let { minHeapSize = it.removePrefix("-Xms") }
        jvmArgs(memoryFlags.filterNot { it.startsWith("-Xmx") || it.startsWith("-Xms") })
        environment("MALLOC_ARENA_MAX", "2")
        // A run of a mailbox this big takes longer than any test: its output as it goes.
        testLogging.showStandardStreams = true
    }
}

application {
    mainClass.set("org.liberationdata.mail.MainKt")
    applicationDefaultJvmArgs = memoryFlags + listOf("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}

// The expectations of the standing check of how an address field is read (#776, AddressFuzz.kt): rewritten from what the
// service reads now, after a change to the rule on both sides or to address-fuzz.json. docs/ARCHITECTURE.md, #776.
tasks.register<JavaExec>("regenerateAddressFuzz") {
    description = "Writes src/test/resources/address-fuzz-expected.json from the service's reading of each field."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("org.liberationdata.mail.gmail.AddressFuzzKt")
    args(file("src/test/resources/address-fuzz-expected.json").path)
}

tasks.named<JavaExec>("run") {
    // ./gradlew run --args="serve --port 5198"
    standardInput = System.`in`
}
