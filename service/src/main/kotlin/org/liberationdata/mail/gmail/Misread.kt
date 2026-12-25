package org.liberationdata.mail.gmail

/** UTF-8 read a character for each byte, as Mail read raw headers over IMAP before #595: "exämple" as "exÃ¤mple". */
object Misread {
    // A lead byte and one that follows it, as characters; the first perhaps made lower case, as an address is (Ù as ù). No
    // address's domain has such a pair itself: what follows is a control character or a sign (¤ § ¶), which it may not
    // hold, or the · of Catalan, which is only between two l's.
    private val PAIR = Regex("[\u00C2-\u00FE][\u0080-\u00BF]")

    // All the bytes of a letter: in French, "Qualité :" has a pair, its space a no-break one. An "à" at the end has lost its second, a space as a character.
    private val LETTER = Regex("[\u00C2-\u00DF][\u0080-\u00BF]|[\u00E0-\u00EF][\u0080-\u00BF]{2}|[\u00F0-\u00F4][\u0080-\u00BF]{3}|\u00C3$")

    /** Whether [email], an address in lower case, looks so. */
    fun looksSo(email: String?): Boolean = email != null && PAIR.containsMatchIn(email)

    /** Whether [text], a name or a subject, its case as it was written, looks so. */
    fun textLooksSo(text: String?): Boolean = text != null && LETTER.containsMatchIn(text)
}
