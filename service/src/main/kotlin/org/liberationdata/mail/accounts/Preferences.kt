package org.liberationdata.mail.accounts

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.sync.Download
import java.nio.file.Files
import java.nio.file.Path

/** The settings the service itself acts on, as Settings shows them. Every field has its default. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PreferenceValues(
    /** Mark my own replies from my other accounts as read. */
    val ownRepliesRead: Boolean = true,
    /**
     * Who the user's mail says it's from, on every account that has no name of its own ([AccountEntry.name]); null:
     * each service's own name for them, or the address alone.
     */
    val name: String? = null,
    /**
     * Settings › Reading › Download attachments ([org.liberationdata.mail.sync.Download]): `all`, `recent` (the last
     * three months, the default) or `opened`. Anything else reads as the default.
     */
    val downloadAttachments: String = Download.DEFAULT.json,
    /** Whether the names set on each account before there was one name have been looked at ([Accounts.adoptOneName]). */
    val oneNameAdopted: Boolean = false,
    /**
     * The model for each role, by Fornax4j id, where it isn't the default ([org.liberationdata.mail.models.RoleModels]):
     * `{"summary": "qwen3-8b"}`. Set in the file for now; Settings › On-device AI shows what is used.
     */
    val models: Map<String, String> = emptyMap(),
    /**
     * Settings › Privacy › Look up sender pictures: senders' logos (BIMI) looked up as mail syncs
     * ([org.liberationdata.mail.pictures.SenderPictures]). Off: no lookups at all, and those kept are forgotten.
     */
    val pictureLookups: Boolean = true,
    /**
     * Settings › Privacy › Ask Gravatar and DuckDuckGo for pictures ([org.liberationdata.mail.pictures.WebPictures]), while
     * [pictureLookups] is on. Off until someone turns it on, which is their consent, as those learn who has written to
     * them; null: never set.
     */
    val pictureServices: Boolean? = null,
    /**
     * Settings › Accounts › Suggest people from this account's contacts, where it is off: the accounts' ids
     * ([org.liberationdata.mail.contacts.AddressBooks]). Here and not in accounts.json, which an older Mail couldn't read then.
     */
    val contactsOff: Set<String> = emptySet(),
    /** The same switch where it is off until someone turns it on, as it takes a permission of its own: the Google accounts it is on for. */
    val contactsOn: Set<String> = emptySet(),
    /** Settings › Accounts › Suggest people from this computer's contacts, as last set; null: never, so [COMPUTER_CONTACTS]. */
    val computerContacts: Boolean? = null,
    /** Settings › On-device AI › Summarise long conversations ([org.liberationdata.mail.summaries.Summaries]), as last set; null: never, so [SUMMARIES]. */
    val summaries: Boolean? = null,
    /** The accounts whose other addresses their provider has given once, none or some ([Accounts.learnAliases]). Not in accounts.json, for the reason above. */
    val aliasesRead: Set<String> = emptySet(),
) {
    /** Whether sources of pictures on the web are asked. */
    fun asksPictureServices(): Boolean = pictureLookups && pictureServices == true

    /** The same, with its default. */
    fun wantsComputerContacts(): Boolean = computerContacts ?: COMPUTER_CONTACTS

    /** The same, with its default. */
    fun wantsSummaries(): Boolean = summaries ?: SUMMARIES

    /** What the API shows and the app sets: not the service's own bookkeeping. */
    fun shown(): Map<String, Any?> = mapOf("ownRepliesRead" to ownRepliesRead, "name" to name, "downloadAttachments" to download().json, "pictureLookups" to pictureLookups, "pictureServices" to (pictureServices == true), "summaries" to wantsSummaries(), "summariesSet" to (summaries != null))

    /** The download choice, the default for a value this version doesn't know. */
    fun download(): Download = Download.of(downloadAttachments) ?: Download.DEFAULT

    companion object {
        /** Whether this computer's contacts are read before anyone has set it. */
        const val COMPUTER_CONTACTS = true
        /** Whether long conversations are summarised before anyone has set it: not until what a small model writes can be relied on (#663). */
        const val SUMMARIES = false
    }
}

/** [PreferenceValues] in a file beside accounts.json (null: kept in memory only, as in tests); a damaged file reads as defaults. */
class Preferences(private val file: Path?) {
    private val json = jacksonObjectMapper()
    @Volatile private var cached: PreferenceValues? = null

    @Synchronized
    fun get(): PreferenceValues = cached ?: (
        file?.takeIf { Files.isRegularFile(it) }?.let { runCatching { json.readValue<PreferenceValues>(it.toFile()) }.getOrNull() }
            ?: PreferenceValues()
        ).also { cached = it }

    @Synchronized
    fun update(change: (PreferenceValues) -> PreferenceValues): PreferenceValues {
        val next = change(get())
        if (file != null) writeOwnerOnly(file, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(next))
        cached = next
        return next
    }
}
