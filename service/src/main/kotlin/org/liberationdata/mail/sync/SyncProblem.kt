package org.liberationdata.mail.sync

import jakarta.mail.FolderClosedException
import jakarta.mail.StoreClosedException
import org.liberationdata.mail.accounts.KeyringNotOpenException
import org.liberationdata.mail.gmail.GmailException
import org.liberationdata.mail.gmail.SignInEndedException
import org.liberationdata.mail.graph.GraphException
import org.liberationdata.mail.imap.ImapSignInException
import java.io.IOException

/** Why an account's sync round failed, as the person needs to know it: what they can do differs. [json]: its name in the API. */
enum class SyncProblem(val json: String) {
    /** Its sign-in is gone or turned down: nothing comes in until it is signed in to again. */
    SIGN_IN("sign-in"),
    /** The keyring that has its sign-in is locked, or doesn't answer: it goes on once that is open. */
    LOCKED("locked"),
    /** The provider said Mail asks too much. */
    LIMITED("limited"),
    /** Its server couldn't be reached: no network, say. */
    UNREACHABLE("unreachable"),
    /** Anything else: the next round may do better. */
    FAILED("failed");

    /** Asking again at once would go past what the provider said; the usual rounds go on. Or it is no use: the keyring is waited for. */
    val waits: Boolean get() = this == SIGN_IN || this == LIMITED || this == LOCKED

    companion object {
        private val LIMIT = Regex("LimitExceeded|quotaExceeded|RESOURCE_EXHAUSTED")

        fun of(e: Throwable): SyncProblem {
            // The fetches run in a pool, so what went wrong may be a cause.
            for (c in generateSequence(e) { it.cause }.take(6)) return when {
                c is KeyringNotOpenException -> LOCKED
                c is SignInEndedException -> SIGN_IN
                c is ImapSignInException -> if (c.refused) SIGN_IN else if (c.putOff) FAILED else UNREACHABLE
                // Before IOException, which it is: Gmail answered.
                c is GmailException -> when {
                    c.status == 401 -> SIGN_IN
                    c.status == 429 || (c.status == 403 && LIMIT.containsMatchIn(c.message.orEmpty())) -> LIMITED
                    else -> FAILED
                }
                c is GraphException -> when {
                    c.status == 401 || c.status == 403 -> SIGN_IN
                    c.status == 429 || c.status == 503 -> LIMITED
                    else -> FAILED
                }
                c is IOException || c is FolderClosedException || c is StoreClosedException -> UNREACHABLE
                else -> continue
            }
            return FAILED
        }
    }
}
