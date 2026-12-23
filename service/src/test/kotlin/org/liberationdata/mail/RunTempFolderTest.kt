package org.liberationdata.mail

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The tests' temp files go in the run's own folder (#305, build.gradle.kts TestTemp), which the build removes after. */
class RunTempFolderTest {
    @Test
    fun `temp files are made in this run's folder, in the tests' parent folder of the system's temp folder`() {
        val run = Path.of(System.getProperty("java.io.tmpdir")).toRealPath()
        assertTrue(run.parent.fileName.toString().startsWith("liberation-mail-tests-"), "$run")
        // Named for when it was made: before this test, and not long before (no run lasts a day).
        val made = Regex("^gradle-(\\d+)-[a-z0-9]{6}$").find(run.fileName.toString())?.groupValues?.get(1)?.toLong()
        val now = System.currentTimeMillis() / 1000
        assertTrue(made != null && made <= now && now - made < 24 * 60 * 60, "$run")
        assertEquals(run, Files.createTempDirectory("run-temp").toRealPath().parent)
        // And the processes the tests start (a dbus-daemon, mkfifo) are told so too.
        assertEquals(run, System.getenv("TMPDIR")?.let { Path.of(it).toRealPath() })
    }

    @Test
    fun `the Node copy names the same parent folder, and reads run folders' names and ages the same`() {
        // Either copy clears the other's killed runs (electron/test-temp.mjs): a reading that differs could clear a live one.
        val node = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
        assumeTrue(node, "no node on PATH")
        val run = Path.of(System.getProperty("java.io.tmpdir"))
        val (pattern, maxAge) = System.getProperty("mail.test.runFolder").split("\n")
        val script = Path.of("../electron/test-temp.mjs").toAbsolutePath().normalize().toUri()
        val read = ProcessBuilder("node", "--input-type=module", "-e",
            "import { MAX_AGE, RUN, old, parentFolder } from '$script'; " +
                "console.log([parentFolder(process.argv[1]), RUN.source, MAX_AGE, old(process.argv[2])].join('\\n'))",
            run.parent.parent.toString(), run.fileName.toString()).redirectErrorStream(true).start()
        val out = read.inputStream.readAllBytes().toString(Charsets.UTF_8).trim()
        assertEquals(0, read.waitFor(), out)
        // This run, still going, isn't old to it.
        assertEquals("${run.parent}\n$pattern\n$maxAge\nfalse", out)
    }

    @Test
    fun `the Node copy takes the same names for old runs' folders as the Kotlin copy`() {
        // The same pattern's text can read differently in Java and JavaScript: the names' verdicts compared, not the text.
        val node = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
        assumeTrue(node, "no node on PATH")
        val kotlin = System.getProperty("mail.test.runFolderOld").split("/").map { it.substringBeforeLast("=") to it.substringAfterLast("=") }
        val script = Path.of("../electron/test-temp.mjs").toAbsolutePath().normalize().toUri()
        val read = ProcessBuilder(listOf("node", "--input-type=module", "-e",
            "import { old } from '$script'; console.log(JSON.stringify(process.argv.slice(1).map(n => old(n))))") +
            kotlin.map { it.first }).redirectErrorStream(true).start()
        val out = read.inputStream.readAllBytes().toString(Charsets.UTF_8).trim()
        assertEquals(0, read.waitFor(), out)
        assertEquals(kotlin.map { it.second }.joinToString(",", "[", "]"), out, kotlin.toString())
    }
}
