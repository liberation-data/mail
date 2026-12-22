package org.liberationdata.mail.imap

import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import org.liberationdata.mail.gmail.WrittenMail
import java.io.ByteArrayInputStream
import java.io.OutputStream

/** [mail] for Angus, which asks a message to write itself: its body read from the disk each time, not past [until] (System.nanoTime). */
internal class FilesMime(session: Session, private val mail: WrittenMail) : MimeMessage(session, ByteArrayInputStream(mail.headers)) {
    @Volatile var until: Long? = null

    override fun writeTo(os: OutputStream, ignoreList: Array<String>?) {
        mail.open(until).use { it.copyTo(os, 64 * 1024) }
        os.flush()
    }

    companion object {
        /** [mail] with files as one of these; without, as it is. */
        fun of(session: Session, mail: WrittenMail): MimeMessage =
            if (mail.hasFiles) FilesMime(session, mail) else MimeMessage(session, ByteArrayInputStream(mail.bytes()))
    }
}
