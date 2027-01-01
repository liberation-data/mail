package org.liberationdata.mail.store

/** Names for the log from the code that is running, never from the mail: the functions on this thread's stack, outermost first. */
internal object CodeNames {
    private const val MAIL = "org.liberationdata.mail"
    private const val STORE = "$MAIL.store"
    private val TIMING = setOf("ReadTimes", "WriteTimes", "TimedSaves", "CodeNames").map { "$STORE.$it" }.toSet()
    private val UNNAMED = setOf("access", "invoke", "invokeSuspend", "hasNext", "next", "accept", "apply")
    /** What every write goes through, and so says nothing of which it is. */
    private val EVERY_WRITES = setOf("transaction", "alone", "exec", "write", "writing", "storing", "beside")

    /** Those of [MailStore] that run any statement given: the line that matters is where they are asked. */
    private val HELPERS = setOf("ids", "pairs", "rows", "passIds", "count", "groups", "setOnMessages")

    /** The store's functions that are asking, as `filesBySpan > filesInSpans > rows`. */
    fun ofStore(): String = names("$STORE.", UNNAMED) { "" }

    /** The store's functions that are reading or writing, and the line it is at (one function runs many statements), as `saveFetchedIn > relateLabels:1857`. */
    fun ofStep(): String = names("$STORE.", UNNAMED + EVERY_WRITES + HELPERS, lines = true) { "" }

    /**
     * Mail's functions that took the store, those outside [MailStore] with their class, and the line they took it at, as
     * `ImapSync.run > ImapSync.syncFolder:233`: what they did with it has returned by the time it is asked, and one function takes it for many things.
     */
    fun ofMail(): String = names("$MAIL.", UNNAMED + EVERY_WRITES, lines = true) { c -> c.substringAfterLast('.').substringBefore('$').takeIf { it != "MailStore" }?.let { "$it." }.orEmpty() }

    private fun names(within: String, unnamed: Set<String>, lines: Boolean = false, prefix: (String) -> String): String = StackWalker.getInstance().walk { frames ->
        frames.filter { f -> f.className.startsWith(within) && f.className.substringBefore('$') !in TIMING }
            // A lambda's or a sequence's own function goes by the one it is written in.
            .map { Triple(it.className, it.methodName.substringBefore('$').substringBefore('-'), it.lineNumber) }
            .filter { (_, method) -> method.isNotEmpty() && method !in unnamed }
            .map { (c, method, line) -> prefix(c) + method to line }
            // A function and its lambdas are one, named where it is innermost: the line is that one's.
            .iterator().asSequence().distinctBy { it.first }.take(4).toList()
    }.let { found ->
        val names = found.map { it.first }.asReversed().joinToString(" > ").ifEmpty { "unnamed" }
        if (lines && found.isNotEmpty()) "$names:${found.first().second}" else names
    }
}
