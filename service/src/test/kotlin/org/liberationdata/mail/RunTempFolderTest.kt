package org.liberationdata.mail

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
}
