package org.liberationdata.mail.models

import kotlin.test.Test
import kotlin.test.assertEquals

/** The first line of `mail-service models` ([ModelsStatus.said]): a later one installed is said, as Settings says it (#752). */
class ModelsStatusSaidTest {
    private fun status(state: String, version: String?, installed: String? = null, restart: Boolean = false, needs: String? = null) =
        ModelsStatus(state, version, emptyList(), 0, stuck = if (state == ModelsStatus.NOT_RUNNING && version != null) "too-old" else null,
            needs = needs, installed = installed, restart = restart)

    @Test
    fun `a usable one running, a newer one installed - says to restart`() {
        assertEquals("Fornax4j 0.4.11 is running on this computer: 0.4.12 is installed, so restart Fornax4j to use it",
            status(ModelsStatus.RUNNING, "0.4.11", installed = "0.4.12", restart = true).said())
    }

    @Test
    fun `the one installed running - says only that it runs`() {
        assertEquals("Fornax4j 0.4.12 is running on this computer", status(ModelsStatus.RUNNING, "0.4.12", installed = "0.4.12").said())
    }

    @Test
    fun `too old, a newer one installed - says what Mail needs and to restart`() {
        assertEquals("Fornax4j 0.4.10 is running on this computer, and Mail needs 0.4.11 or newer: 0.4.12 is installed, so restart Fornax4j to use it",
            status(ModelsStatus.NOT_RUNNING, "0.4.10", installed = "0.4.12", restart = true, needs = "0.4.11").said())
        assertEquals("Fornax4j 0.4.10 is running on this computer, and Mail needs 0.4.11 or newer",
            status(ModelsStatus.NOT_RUNNING, "0.4.10", needs = "0.4.11").said())
    }

    @Test
    fun `none running`() {
        assertEquals("No Fornax4j running on this computer: Mail starts it as it opens, or run fornax server", status(ModelsStatus.NOT_RUNNING, null).said())
    }

    @Test
    fun `installed for all users with no record of it - says where the fornax command is, to update Studio, or to run it by that path (#805)`() {
        assertEquals("Fornax4j's fornax command is at /usr/local/bin/fornax, from an older Fornax4j Studio, so Mail can't start it: update Fornax4j Studio, or run /usr/local/bin/fornax server",
            ModelsStatus(ModelsStatus.NOT_RUNNING, null, emptyList(), 0, stuck = "all-users", launcher = "/usr/local/bin/fornax").said())
    }

    @Test
    fun `installed by a Fornax4j Studio since moved - says to open it once, and runs no command (#805)`() {
        assertEquals("Fornax4j Studio has moved or been removed since it was last opened (it was at /Applications/Fornax4j Studio.app): open Fornax4j Studio once, or get it again at fornax4j.org if you removed it, and Mail starts Fornax4j by itself",
            ModelsStatus(ModelsStatus.NOT_RUNNING, null, emptyList(), 0, stuck = "install-moved", app = "/Applications/Fornax4j Studio.app").said())
    }
}
