package org.liberationdata.mail.accounts

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Path

/** The settings the service itself acts on, as Settings shows them. Every field has its default. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PreferenceValues(
    /** Mark my own replies from my other accounts as read. */
    val ownRepliesRead: Boolean = true,
)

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
