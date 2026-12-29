package org.liberationdata.mail

import org.liberationdata.mail.api.SendLog

/**
 * What a log line may say of who it is about (#675): logs get pasted into bug reports, so none carries a mail address. One of
 * [accounts] (their ids, in the order shown) is named by its kind and place, "IMAP account 2", as [SendLog] names it; any
 * other address, a Message-ID too, is "an address". Every line the service logs goes through here ([main]'s `say`), whoever
 * wrote it: an address may also come in a server's or an exception's own words.
 *
 * [accounts] is asked on whatever thread logs, whatever it holds: it must answer from memory, with no lock.
 */
class LogNames(private val accounts: () -> List<String>) {
    fun without(line: String): String {
        if ('@' !in line && "%40" !in line) return line
        val ids = accounts()
        return ADDRESS.replace(line) { found ->
            val said = found.value.replace("%40", "@")
            // By its whole id where that is what was said ("imap:ada@example.com"): one address may be two accounts' of two kinds.
            val at = ids.indexOfFirst { it.equals(said, ignoreCase = true) }.takeIf { it >= 0 }
                ?: ids.indexOfFirst { it.substringAfter(':').equals(said.substringAfter(':'), ignoreCase = true) }
            if (at < 0) "an address" else SendLog.account(ids[at].substringBefore(':'), at + 1)
        }
    }

    private companion object {
        /**
         * An address, with its account id's kind if that is before it, in a URL too (%40, and other scripts' letters as %C3%BC);
         * its name may be quoted, and its domain have no dot (a server at home, or a line cut short) or be an IP address. A
         * domain's last name begins with a letter and isn't a lone hash of 8 hex digits at most, so a version (vite@7.1.2) and
         * an object (Thread@1a2b3c, Thread@abcdef12) are left. So is a name in quotes that begins with @ ('@electron/rebuild',
         * "@odata.type"), as only marks come before its @. Each part is bounded, so a long line's time grows only with its
         * length. electron/log-names.cjs has the same pattern.
         */
        val ADDRESS = Regex("""(?:\b(?:gmail|imap|microsoft):)?(?!["'`{=:,]{1,64}(?:@|%40))(?:[\p{L}\p{M}\p{N}.!#$%&'*+=?^_`{|}~-]{1,64}|(?<![\p{L}\p{N}])"(?:[^"\\]|\\.){1,64}")(?:@|%40)(?:(?![0-9a-f]{1,8}(?!\.?[\p{L}\p{M}\p{N}%_-]))(?:(?:[\p{L}\p{M}\p{N}_-]|%[89A-Fa-f][0-9A-Fa-f]){1,63}\.){0,10}(?:\p{L}|%[C-Fc-f][0-9A-Fa-f])(?:[\p{L}\p{M}\p{N}_-]|%[89A-Fa-f][0-9A-Fa-f]){0,62}|\d{1,3}(?:\.\d{1,3}){3}(?![\p{L}\p{N}.-]*[\p{L}\p{N}])|\[[\p{L}\p{N}.:]{1,64}])""")
    }
}
