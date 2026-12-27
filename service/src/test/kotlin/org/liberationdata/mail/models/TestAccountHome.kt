package org.liberationdata.mail.models

import org.fornax4j.api.internal.AccountHome
import java.nio.file.Files
import java.nio.file.Path

/**
 * The account's home as fornax-api finds it in the tests: a folder of this test run's own (java.io.tmpdir is the run's
 * folder, build.gradle.kts), never the real one, whose ~/.local/share/fornax holds a real install record and a real
 * shared server. fornax-api's AccountHome takes it in place of the OS's passwd entry, through the ServiceLoader file
 * beside the tests' resources; only the tests' classpath has it. Looked up once per JVM, as fornax-api caches it.
 */
class TestAccountHome : AccountHome.Source {
    override fun home(): String = HOME.toString()

    companion object {
        val HOME: Path by lazy {
            val tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath()
            check(System.getProperty("mail.test") == "true") { "TestAccountHome outside the tests" }
            // One per test JVM: CI runs forks side by side in one run folder, and a test installs a made-up Fornax4j here.
            Files.createDirectories(tmp.resolve("fornax-account-home-${ProcessHandle.current().pid()}")).toRealPath()
        }
    }
}
