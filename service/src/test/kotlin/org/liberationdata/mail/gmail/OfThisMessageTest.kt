package org.liberationdata.mail.gmail

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.accounts.KeyringState
import java.io.IOException

/** Whether another mail is tried after one that didn't go (#628). */
class OfThisMessageTest {
    @Test
    fun `about the one message, or nothing goes just now`() {
        val limit = GmailException(403, "rateLimitExceeded")
        val rows = listOf(
            SendRefusedException("An address the server wouldn't take.") to true,
            NotSentException("Turned down.", turnedDown = true) to true,
            NotSentException("Nothing was sent: the server couldn't be reached.") to false,
            SendTooSlowException() to false,
            IOException("no route") to false,
            IllegalStateException("the sign-in couldn't be checked") to false,
            SignInEndedException("invalid_grant") to false,
            KeyringNotOpenException(KeyringState.LOCKED) to false,
            GmailException(400, "invalid argument") to true,
            GmailException(401, "unauthorized") to false,
            limit to false,
            GmailException(429, "too many") to false,
            // Its answer lost: the connection went.
            SendUncertainException("lost") to false,
            SendUncertainException("looked for, not found", looked = true) to true,
            SendUncertainException("sent again, turned down", NotSentException("Turned down.", turnedDown = true), looked = true) to true,
            SendUncertainException("sent again, no connection", IOException("no route"), looked = true) to false,
        )
        for ((e, own) in rows) assertEquals(own, ofThisMessage(e), "$e")
    }
}
