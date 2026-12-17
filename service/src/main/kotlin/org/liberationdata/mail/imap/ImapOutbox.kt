package org.liberationdata.mail.imap

import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest

/*
 * Sending from an IMAP account comes in milestone C (SMTP). Until then it is refused with words that say what to do
 * meanwhile, which Compose shows (it keeps the message).
 */

/** Sending from an IMAP account: refused, said in words. */
class ImapOutbox(private val service: String) : Outbox {
    override fun send(account: String, request: SendRequest): String =
        throw SendRefusedException("Mail can't send from $service yet: that comes in the next update. Nothing was sent; send it from $service itself, or from another account.")
}
