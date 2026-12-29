package org.liberationdata.mail.imap

import java.net.IDN
import java.text.Normalizer

/** An address as an SMTP server is given it (#595): in ASCII where it has such a form, else as typed, with SMTPUTF8. */
internal object SmtpAddress {
    /**
     * [email] with its domain as DNS has it (`info@exämple.org`: `info@xn--exmple-cua.org`), which every server takes. Only
     * where that reads back as what was typed: Java knows the rules of 2003, by which `straße.de` is `strasse.de`,
     * another domain. Such a one stays as it is, and so does all of an address with other letters before its @, which
     * has no form in ASCII.
     */
    fun of(email: String): String = if (needsUtf8(email.substringBeforeLast('@'))) email else compared(email)

    /**
     * [email] to compare: with its domain as DNS has it, whatever is before the @, as the same mailbox may be written
     * either way (#603). For no server: [of] says what one is given.
     */
    fun compared(email: String): String {
        val local = email.substringBeforeLast('@')
        val domain = email.substringAfterLast('@')
        if ('@' !in email || !needsUtf8(domain)) return email
        val ascii = runCatching { IDN.toASCII(domain, IDN.USE_STD3_ASCII_RULES) }.getOrNull() ?: return email
        val same = IDN.toUnicode(ascii) == Normalizer.normalize(domain, Normalizer.Form.NFC).lowercase()
        return if (same) "$local@$ascii" else email
    }

    /** Whether [address] has a letter outside ASCII, so a server must offer SMTPUTF8 to be given it. */
    fun needsUtf8(address: String): Boolean = address.any { it.code > 127 }

    /** Whether [email] can be given to a server at all: no control character in it, nor half of a letter. */
    fun whole(email: String): Boolean = email.none(Char::isISOControl) && String(email.toByteArray()) == email
}
