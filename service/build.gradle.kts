import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.20"
    application
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.drivine:drivine4j:12.0.0")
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

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Never the real mailbox, token or database: tests use fixtures and temp files.
    systemProperty("mail.test", "true")
    systemProperty("java.awt.headless", "true")
}

application {
    mainClass.set("org.liberationdata.mail.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}

tasks.named<JavaExec>("run") {
    // ./gradlew run --args="serve --port 5198"
    standardInput = System.`in`
}
