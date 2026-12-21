package org.liberationdata.mail.graph

import org.liberationdata.mail.gmail.ChangeFailedException
import org.liberationdata.mail.gmail.Outbox
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.ThreadChange
import org.liberationdata.mail.gmail.ThreadChanger

/**
 * A Microsoft account's outbox and changes, until Mail makes them through Graph (#217): each turned down in words,
 * before anything reaches Microsoft, so nothing is sent and nothing changes there or here.
 */
object ReadOnly : Outbox, ThreadChanger {
    const val NO_SEND = "Mail can't send from Microsoft accounts yet, so this wasn't sent. Send it from another account."
    const val NO_CHANGE = "Mail can't change mail in Microsoft accounts yet. Make the change in Outlook for now."

    override fun send(account: String, request: SendRequest): String = throw SendRefusedException(NO_SEND)

    override fun apply(threadId: String, change: ThreadChange, deadline: Long?) = throw ChangeFailedException(NO_CHANGE)
}
