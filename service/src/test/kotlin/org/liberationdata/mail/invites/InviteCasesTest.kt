package org.liberationdata.mail.invites

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Addresses
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.store.MailStore
import java.nio.file.Files
import java.time.ZoneId
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Who a new invitation goes to, by the table New Invitation's own check reads too (src/newInvite.tsx,
 * newInvite.dom.test.tsx, #262): the window says before Send closes it what the service would refuse.
 */
class InviteCasesTest {
    private data class Case(val from: String, val guests: String, val invited: List<String>)
    private data class Table(val about: String, val maxGuests: Int, val noGuests: String, val tooMany: String, val cases: List<Case>)

    private val table: Table = jacksonObjectMapper().readValue(javaClass.getResource("/invite-cases.json")!!)
    private val dir = Files.createTempDirectory("invite-cases-test")
    private val store = MailStore(dir.resolve("mail.db"))
    // As ApiServer's: the account's own addresses its own address, no aliases here.
    private val invites = Invites(store, fileOf = { null }, addresses = { emptySet() }, here = { ZoneId.of("UTC") })

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun stop() {
        store.close()
        dir.deleteRecursively()
    }

    private fun plan(from: String, guests: String): SendRequest {
        val acct = Ids.account(from)
        val event = NewEvent("Planning", "2026-12-22", "08:00", "09:00", zone = "UTC")
        val asked = SendRequest(to = guests, subject = "", text = "", html = "", sendId = "send-id-invite-cases", account = from, event = event)
        // Planned as ApiServer plans it, the account's own addresses as the service finds them (Invites.own).
        return invites.organised.plan(asked, event, acct, null, invites.own(acct)).first
    }

    @Test
    fun `each invitation goes to the guests the table says, the account's own addresses left out, or is refused in its words`() {
        assertTrue(table.cases.any { it.invited.isEmpty() } && table.cases.any { it.invited.isNotEmpty() })
        for (case in table.cases) {
            if (case.invited.isEmpty()) {
                val e = assertFailsWith<SendRefusedException>(case.toString()) { plan(case.from, case.guests) }
                assertEquals(table.noGuests, e.message, case.toString())
            } else {
                assertEquals(case.invited, Addresses.parse(plan(case.from, case.guests).to).map { it.email }, case.toString())
            }
        }
    }

    @Test
    fun `as many guests as the table says go, one more is refused in its words, the account's own not counted`() {
        assertEquals(Organised.MAX_GUESTS, table.maxGuests)
        assertTrue(table.tooMany.contains("${table.maxGuests}"))
        val most = (1..table.maxGuests).joinToString(", ") { "guest$it@example.net" }
        assertEquals(table.maxGuests, Addresses.parse(plan("ada.lovelace@example.org", "ada.lovelace@example.org, $most").to).size)
        val e = assertFailsWith<SendRefusedException> { plan("ada.lovelace@example.org", "$most, one.more@example.net") }
        assertEquals(table.tooMany, e.message)
    }
}
