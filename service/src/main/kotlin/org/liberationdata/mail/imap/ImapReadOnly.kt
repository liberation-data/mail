package org.liberationdata.mail.imap

import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger

/*
 * IMAP accounts are read-only for now (milestone A): changes and sending come in the next updates. Both are refused
 * with words that say what to do meanwhile, which the window shows (a change is put back; Compose keeps the message).
 */

/** Read, flag, archive and trash on an IMAP account: refused, said in words. */
class ImapChanges(private val service: String) : ThreadChanger {
    override fun apply(threadId: String, change: ThreadChange, deadline: Long?) {
        if (change.isEmpty) return
        throw ChangeFailedException("Mail can't change $service mail yet: that comes in the next update. For now, make this change in $service itself.")
    }
}

/** Sending from an IMAP account: refused, said in words. */
class ImapOutbox(private val service: String) : Outbox {
    override fun send(account: String, request: SendRequest): String =
        throw SendRefusedException("Mail can't send from $service yet: that comes in the next update. Nothing was sent; send it from $service itself, or from another account.")
}
