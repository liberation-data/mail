import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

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

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Never the real mailbox, token or database: tests use fixtures and temp files.
    systemProperty("mail.test", "true")
    systemProperty("java.awt.headless", "true")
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
