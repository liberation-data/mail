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
        assertTrue(Regex("^gradle-\\d+-[0-9a-f]{8}-[a-z0-9]{6}$").matches(run.fileName.toString()), "$run")
        assertEquals(run, Files.createTempDirectory("run-temp").toRealPath().parent)
        // And the processes the tests start (a dbus-daemon, mkfifo) are told so too.
        assertEquals(run, System.getenv("TMPDIR")?.let { Path.of(it).toRealPath() })
    }

    @Test
    fun `the Node copy names the same parent folder, and never takes this run, still going, for gone`() {
        // Either copy clears the other's killed runs (electron/test-temp.mjs): a reading that differs would clear a live one.
        val node = runCatching { ProcessBuilder("node", "--version").start().waitFor() == 0 }.getOrDefault(false)
        assumeTrue(node, "no node on PATH")
        val run = Path.of(System.getProperty("java.io.tmpdir"))
        val script = Path.of("../electron/test-temp.mjs").toAbsolutePath().normalize().toUri()
        val read = ProcessBuilder("node", "--input-type=module", "-e",
            "import { gone, parentFolder } from '$script'; console.log(parentFolder(process.argv[1]) + '\\n' + gone(process.argv[2]))",
            run.parent.parent.toString(), run.fileName.toString()).redirectErrorStream(true).start()
        val out = read.inputStream.readAllBytes().toString(Charsets.UTF_8).trim()
        assertEquals(0, read.waitFor(), out)
        assertEquals("${run.parent}\nfalse", out)
    }
}
