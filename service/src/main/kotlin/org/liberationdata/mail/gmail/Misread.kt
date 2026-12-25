package org.liberationdata.mail.gmail

/** UTF-8 read a character for each byte, as Mail read raw headers over IMAP before #595: "exämple" as "exÃ¤mple". */
object Misread {
    // A lead byte and one that follows it, as characters; the first made lower case, as an address is, is still one. No
    // address has such a pair itself: what follows is a control character or a sign (¤ § ¶), which no name of a domain may hold.
    private val PAIR = Regex("[\u00C2-\u00F4][\u0080-\u00BF]")

    fun looksSo(text: String?): Boolean = text != null && PAIR.containsMatchIn(text)
}
