package org.liberationdata.mail.api

import org.liberationdata.mail.gmail.SendRequest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A send's lines in the log (#664): numbers and the service's own words, never what the message says. */
class SendLogTest {
    private val message = SendRequest(to = "tess@example.org", subject = "Hi", text = "Hello", html = "<p>Hello</p>", sendId = "0b5b1a52-6c6e-4c1f")

    @Test
    fun `a send is named by FNV-1a of its send id, as the app names it`() {
        assertEquals("811c9dc5", SendLog.ref(""))
        assertEquals("e40c292c", SendLog.ref("a"))
        assertEquals("bf9cf968", SendLog.ref("foobar"))
    }

    @Test
    fun `the account by its kind and place, never its address`() {
        assertEquals("IMAP account 2", SendLog.account("imap", 2))
        assertEquals("Gmail account 1", SendLog.account("gmail", 1))
        assertEquals("Outlook account 3", SendLog.account("microsoft", 3))
        assertEquals("an account not signed in to", SendLog.account("imap", 0))
    }

    @Test
    fun `its start says what kind it is and how many files`() {
        val ref = SendLog.ref("0b5b1a52-6c6e-4c1f")
        assertEquals("Send $ref: started, a message from IMAP account 2 with no files", SendLog.begun(message, "IMAP account 2"))
        assertEquals(
            "Send $ref: started, a reply from Gmail account 1 with 2 files; a retry, to send whether or not an earlier try went",
            SendLog.begun(message.copy(inReplyTo = "gmail:me@example.com:m:1", attachments = listOf("a", "b"), retry = true, anyway = true), "Gmail account 1"),
        )
        assertEquals("Send $ref: started, a message from Gmail account 1 with 1 file", SendLog.begun(message.copy(attachments = listOf("a")), "Gmail account 1"))
        val version = org.liberationdata.mail.invites.EventVersion("e1", 1)
        assertEquals("Send $ref: started, an invitation answer from IMAP account 2 with no files", SendLog.begun(message.copy(invite = org.liberationdata.mail.invites.InviteChoice("m1", "accepted")), "IMAP account 2"))
        assertEquals("Send $ref: started, a cancellation from the invitation's account with no files", SendLog.begun(message.copy(cancel = version), SendLog.INVITATION_ACCOUNT))
    }

    @Test
    fun `its end says how it went and how long it took, never the answer's words`() {
        val ref = SendLog.ref("0b5b1a52-6c6e-4c1f")
        assertEquals("Send $ref: sent, in 812 ms", SendLog.ended(message, 200, mapOf("id" to "x"), 812))
        assertEquals("Send $ref: found sent by an earlier try, in 12 s", SendLog.ended(message, 200, mapOf("id" to "x", "already" to true), 12_345))
        assertEquals("Send $ref: held for the keyring (locked), nothing tried, in 3 ms", SendLog.ended(message, 503, mapOf("error" to "e", "locked" to true, "keyring" to "locked"), 3))
        assertEquals("Send $ref: held for the keyring (not answering), nothing tried, in 3 ms", SendLog.ended(message, 503, mapOf("locked" to true, "keyring" to "missing"), 3))
        assertEquals("Send $ref: may have been sent (HTTP 502, looked for in Sent and not found), in 5 ms", SendLog.ended(message, 502, mapOf("error" to "to tess@example.org", "uncertain" to true, "looked" to true), 5))
        assertEquals("Send $ref: may have been sent (HTTP 502), in 5 ms", SendLog.ended(message, 502, mapOf("uncertain" to true), 5))
        assertEquals("Send $ref: not sent (HTTP 400), in 1 ms", SendLog.ended(message, 400, mapOf("error" to "Mail isn't signed in to tess@example.org."), 1))
    }
}
