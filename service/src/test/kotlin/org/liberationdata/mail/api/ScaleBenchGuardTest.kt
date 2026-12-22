package org.liberationdata.mail.api

import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** ScaleBench measures only a store it built: measuring changes the store (a sync round, the passes), so never a real one. */
class ScaleBenchGuardTest {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `a kept directory with a store the bench didn't build is refused`() {
        val dir = Files.createTempDirectory("scale-guard")
        try {
            ScaleBench.keptStore(dir) // empty: the bench builds there
            MailStore(dir.resolve("mail.db")).close() // as Mail's own store
            assertFailsWith<IllegalStateException> { ScaleBench.keptStore(dir) }
            Files.writeString(dir.resolve(ScaleBench.BUILT), "")
            ScaleBench.keptStore(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
