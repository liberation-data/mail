package org.liberationdata.mail.pictures

import org.liberationdata.mail.store.ContentFiles
import org.liberationdata.mail.store.MailStore
import org.liberationdata.mail.store.PictureNode
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Senders' pictures: BIMI logos (draft-brand-indicators-for-message-identification) for the domains an account's mail
 * passed DMARC for ([org.liberationdata.mail.store.MessageNode.dmarcDomain]). Looked up only by the sync, after each
 * of its rounds ([refresh]), never as mail is opened or read, so no sender can tell when it is read; once a domain
 * (another account's fresh lookup is used rather than asking again), kept [LOGO_MILLIS] when there is a logo and
 * [NONE_MILLIS] when there is none, and asked again after [FAILED_MILLIS] when DNS or the logo's server didn't answer.
 * Settings › Privacy › Look up sender pictures ([enabled]) off: no lookups at all.
 *
 * A domain's logo is shown only when its DMARC policy is enforced (quarantine or reject, for all its mail, at the
 * domain or else at its organisational domain), as BIMI asks; its record is `default._bimi.<domain>`, else
 * `default._bimi.<organisational domain>`; and, as the mailbox providers do, only when that record's `a=` names a
 * mark certificate (a Verified or Common Mark Certificate) that verifies for the record's domain and is in a public log ([MarkCertificates]):
 * without one a logo is only the domain's own claim, and a lookalike domain can publish anyone's. The certificate is
 * fetched over HTTPS ([HttpsMarkFetcher]), and checked not revoked by its CA's CRLs (when they can't be had: no
 * picture, asked again after [FAILED_MILLIS]); its own logo, never the record's `l=`, is made safe ([SvgSafety]) and kept
 * with the account ([ContentFiles.savePicture]). No `a=`, or a certificate that doesn't verify: no picture, kept as
 * none for [NONE_MILLIS].
 */
class SenderPictures(
    private val store: MailStore,
    private val files: ContentFiles,
    private val enabled: () -> Boolean,
    private val dns: TxtResolver,
    private val marks: MarkFetcher,
    private val orgDomains: OrgDomains = OrgDomains(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Checks mark certificates against the bundled roots and their CRLs; tests give their own test CA's. */
    private val certificates: MarkCertificates,
    /** The most domains one round looks up: the rest wait for the next, so a first sync's thousands never hold it up long. */
    private val perRound: Int = 25,
    private val log: (String) -> Unit = ::println,
) {
    /** What looking a domain up found. */
    sealed interface Outcome {
        data class Logo(val svg: ByteArray) : Outcome
        data object None : Outcome
        data object Failed : Outcome
    }

    /** Whether what was kept while on is known to have gone. */
    @Volatile private var emptied = false

    /** Looks up the pictures [account]'s mail needs that aren't kept (or have expired); how many were looked up. */
    fun refresh(account: String, stop: () -> Boolean = { false }): Int {
        if (!enabled()) {
            // Mail may have stopped, or the store failed, between its being turned off and the pictures' going.
            tidy()
            return 0
        }
        val now = clock()
        val fresh = store.pictures(account).filter { it.expiresAt > now && (it.file == null || files.file(it.file) != null) }.mapTo(HashSet()) { it.domain }
        val todo = store.dmarcDomains(account).filter { it !in fresh }.sorted().take(perRound)
        var done = 0
        var logos = 0
        for (domain in todo) {
            if (stop() || !enabled()) break
            // The cache is read and written under the lock [forgetAll] takes, and only while still on, so turning it off
            // mid-lookup keeps nothing; the lookup itself runs outside it, so turning it off never waits on the network.
            val copied = synchronized(this) {
                if (!enabled()) return done
                fromOtherAccount(account, domain, now)?.also { (node, svg) -> save(node, svg) }?.first
            }
            val node = copied ?: lookup(domain).let { outcome ->
                // Cut off by signing out, it says nothing of the domain.
                if (outcome == Outcome.Failed && stop()) return done
                synchronized(this) {
                    if (!enabled()) return done
                    keep(account, domain, outcome, clock()).also { save(it, (outcome as? Outcome.Logo)?.svg) }
                }
            }
            if (node.hash != null) logos++
            done++
        }
        if (done > 0) log("Sender pictures: looked up $done domains, $logos with a logo")
        return done
    }

    /** While it is off, removes what is left from before. */
    @Synchronized
    private fun tidy() {
        if (!emptied && !enabled()) forgetAll()
    }

    /** Turned off: every picture kept is forgotten, files and all. */
    @Synchronized
    fun forgetAll() {
        val left = files.deleteEach(store.removePictures())
        if (left > 0) log("$left sender pictures couldn't be deleted: tried again after the next start")
        emptied = true
    }

    /** Keeps [node], its logo ([svg]) put in its place with it; nothing once the account is signed out of. */
    private fun save(node: PictureNode, svg: ByteArray?): Unit = store.alone {
        if (store.account(node.account) == null) return@alone
        emptied = false
        svg?.let { files.savePicture(node.account, node.domain, it) }
        store.savePicture(node)?.let { files.delete(listOf(it)) }
    }

    /** Another account's fresh lookup of [domain], copied for [account] (the logo too). */
    private fun fromOtherAccount(account: String, domain: String, now: Long): Pair<PictureNode, ByteArray?>? {
        val other = store.picturesOf(domain).firstOrNull { it.account != account && it.expiresAt > now } ?: return null
        val svg = other.file?.let { files.file(it) }?.let { runCatching { Files.readAllBytes(it) }.getOrNull() }
        if (other.file != null && svg == null) return null
        return node(account, domain, svg, other.checkedAt, other.expiresAt).copy(failed = other.failed) to svg
    }

    private fun keep(account: String, domain: String, outcome: Outcome, at: Long): PictureNode = when (outcome) {
        is Outcome.Logo -> node(account, domain, outcome.svg, at, at + LOGO_MILLIS)
        Outcome.None -> node(account, domain, null, at, at + NONE_MILLIS)
        Outcome.Failed -> node(account, domain, null, at, at + FAILED_MILLIS).copy(failed = true)
    }

    private fun node(account: String, domain: String, svg: ByteArray?, checkedAt: Long, expiresAt: Long): PictureNode {
        val file = svg?.let { files.picturePath(account, domain) }
        return PictureNode(
            id = "$account|$domain",
            account = account,
            domain = domain,
            hash = svg?.let(::hash),
            file = file,
            checkedAt = checkedAt,
            expiresAt = expiresAt,
        )
    }

    /** [domain]'s logo, made safe: DMARC enforced, a BIMI record, its mark certificate verified, its logo sanitised. */
    fun lookup(domain: String): Outcome {
        val org = orgDomains.of(domain) ?: domain
        // Each step asks the network: none once lookups are turned off, even mid-lookup (nothing is kept then anyway).
        if (!enabled()) return Outcome.Failed
        val policy = when (val own = dns.txt("_dmarc.$domain")) {
            TxtAnswer.Failed -> return Outcome.Failed
            is TxtAnswer.Found -> Bimi.policy(own.records, subdomain = false)
            TxtAnswer.None -> null
        } ?: if (org != domain) {
            if (!enabled()) return Outcome.Failed
            when (val up = dns.txt("_dmarc.$org")) {
                TxtAnswer.Failed -> return Outcome.Failed
                is TxtAnswer.Found -> Bimi.policy(up.records, subdomain = true)
                TxtAnswer.None -> null
            }
        } else null
        if (policy != Bimi.Policy.ENFORCED) return Outcome.None
        if (!enabled()) return Outcome.Failed
        // The record, and the domain it was found at: the one its mark certificate must name.
        val found = when (val own = dns.txt("default._bimi.$domain")) {
            TxtAnswer.Failed -> return Outcome.Failed
            is TxtAnswer.Found -> Bimi.record(own.records)?.let { it to domain }
            TxtAnswer.None -> null
        } ?: if (org != domain) {
            if (!enabled()) return Outcome.Failed
            when (val up = dns.txt("default._bimi.$org")) {
                TxtAnswer.Failed -> return Outcome.Failed
                is TxtAnswer.Found -> Bimi.record(up.records)?.let { it to org }
                TxtAnswer.None -> null
            }
        } else null
        val (record, recordDomain) = found ?: return Outcome.None
        val evidence = (record as? Bimi.Record.Mark)?.evidence ?: return Outcome.None
        if (!enabled()) return Outcome.Failed
        val pem = when (val got = marks.fetch(evidence)) {
            Fetched.Failed -> return Outcome.Failed
            Fetched.Refused -> return Outcome.None
            is Fetched.Got -> got.bytes
        }
        if (!enabled()) return Outcome.Failed
        // Refused: no picture. Why isn't logged, as that would name a sender's domain.
        return when (val checked = certificates.verify(pem, recordDomain)) {
            is MarkCertificates.Result.Refused -> Outcome.None
            is MarkCertificates.Result.Unchecked -> Outcome.Failed
            is MarkCertificates.Result.Verified -> SvgSafety.sanitise(checked.svg)?.let(Outcome::Logo) ?: Outcome.None
        }
    }

    companion object {
        const val LOGO_MILLIS = 7 * 24 * 3600_000L
        const val NONE_MILLIS = 24 * 3600_000L
        const val FAILED_MILLIS = 3600_000L

        /** A logo's name to the app: SHA-256, hex. */
        fun hash(svg: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(svg).joinToString("") { "%02x".format(it) }
    }
}
