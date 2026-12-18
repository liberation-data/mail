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
 * `default._bimi.<organisational domain>`; its `l=` logo is fetched over HTTPS ([HttpsLogoFetcher]), made safe
 * ([SvgSafety]) and kept with the account ([ContentFiles.savePicture]).
 *
 * Not checked yet: the Verified Mark Certificate (`a=`) some mail apps require. Without it a domain's logo is the
 * domain's own claim, as its name is: a lookalike domain can publish a lookalike logo.
 */
class SenderPictures(
    private val store: MailStore,
    private val files: ContentFiles,
    private val enabled: () -> Boolean,
    private val dns: TxtResolver,
    private val logos: LogoFetcher,
    private val orgDomains: OrgDomains = OrgDomains(),
    private val clock: () -> Long = System::currentTimeMillis,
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

    /** Looks up the pictures [account]'s mail needs that aren't kept (or have expired); how many were looked up. */
    fun refresh(account: String, stop: () -> Boolean = { false }): Int {
        if (!enabled()) return 0
        val now = clock()
        val fresh = store.pictures(account).filter { it.expiresAt > now }.mapTo(HashSet()) { it.domain }
        val todo = store.dmarcDomains(account).filter { it !in fresh }.sorted().take(perRound)
        var done = 0
        var logos = 0
        for (domain in todo) {
            if (stop() || !enabled()) break
            val outcome = if (store.picturesOf(domain).any { it.account != account && it.expiresAt > now }) null else lookup(domain)
            // Kept under the lock [forgetAll] takes, and only while still on: turning it off mid-lookup keeps nothing.
            val node = synchronized(this) {
                if (!enabled()) return done
                val node = (if (outcome == null) fromOtherAccount(account, domain, now) else null) ?: keep(account, domain, outcome ?: lookup(domain), clock())
                store.savePicture(node)?.let { files.delete(listOf(it)) }
                node
            }
            if (node.hash != null) logos++
            done++
        }
        if (done > 0) log("Sender pictures: looked up $done domains, $logos with a logo")
        return done
    }

    /** Turned off: every picture kept is forgotten, files and all. */
    @Synchronized
    fun forgetAll() {
        files.delete(store.removePictures())
    }

    /** Another account's fresh lookup of [domain], copied for [account] (the logo too). */
    private fun fromOtherAccount(account: String, domain: String, now: Long): PictureNode? {
        val other = store.picturesOf(domain).firstOrNull { it.account != account && it.expiresAt > now } ?: return null
        val svg = other.file?.let { files.file(it) }?.let { runCatching { Files.readAllBytes(it) }.getOrNull() }
        if (other.file != null && svg == null) return null
        return node(account, domain, svg, other.checkedAt, other.expiresAt)
    }

    private fun keep(account: String, domain: String, outcome: Outcome, at: Long): PictureNode = when (outcome) {
        is Outcome.Logo -> node(account, domain, outcome.svg, at, at + LOGO_MILLIS)
        Outcome.None -> node(account, domain, null, at, at + NONE_MILLIS)
        Outcome.Failed -> node(account, domain, null, at, at + FAILED_MILLIS)
    }

    private fun node(account: String, domain: String, svg: ByteArray?, checkedAt: Long, expiresAt: Long): PictureNode {
        val file = svg?.let { files.savePicture(account, domain, it) }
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

    /** [domain]'s logo, made safe: DMARC enforced, a BIMI record, its logo fetched and sanitised. */
    fun lookup(domain: String): Outcome {
        val org = orgDomains.of(domain) ?: domain
        val policy = when (val own = dns.txt("_dmarc.$domain")) {
            TxtAnswer.Failed -> return Outcome.Failed
            is TxtAnswer.Found -> Bimi.policy(own.records, subdomain = false)
            TxtAnswer.None -> null
        } ?: if (org != domain) {
            when (val up = dns.txt("_dmarc.$org")) {
                TxtAnswer.Failed -> return Outcome.Failed
                is TxtAnswer.Found -> Bimi.policy(up.records, subdomain = true)
                TxtAnswer.None -> null
            }
        } else null
        if (policy != Bimi.Policy.ENFORCED) return Outcome.None
        val record = when (val own = dns.txt("default._bimi.$domain")) {
            TxtAnswer.Failed -> return Outcome.Failed
            is TxtAnswer.Found -> Bimi.record(own.records)
            TxtAnswer.None -> null
        } ?: if (org != domain) {
            when (val up = dns.txt("default._bimi.$org")) {
                TxtAnswer.Failed -> return Outcome.Failed
                is TxtAnswer.Found -> Bimi.record(up.records)
                TxtAnswer.None -> null
            }
        } else null
        val location = (record as? Bimi.Record.Logo)?.location ?: return Outcome.None
        return when (val got = logos.fetch(location)) {
            Fetched.Failed -> Outcome.Failed
            Fetched.Refused -> Outcome.None
            is Fetched.Got -> SvgSafety.sanitise(got.bytes)?.let(Outcome::Logo) ?: Outcome.None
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
