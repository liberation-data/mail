package org.liberationdata.mail.ai

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.ObjectMapper
import org.liberationdata.mail.models.ModelName
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.summaries.Language
import org.liberationdata.mail.summaries.OwnMessage
import java.util.Locale

/** Where what a proposition says stands (#713): its [json] is what the model is asked to give, and what is kept. */
enum class Standing(@get:JsonValue val json: String) {
    ASKED("asked"), PROPOSED("proposed"), AGREED("agreed"), DECLINED("declined"), UNDER_REVIEW("under_review"), DONE("done"), FACT("fact");

    companion object {
        /** By its word, whatever its case and spacing ("Under review", "under-review"); null for any other word. */
        fun of(word: String?): Standing? {
            val w = word?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("[\\s-]+"), "_")?.trim('.', '_', '"', '\'') ?: return null
            return entries.firstOrNull { it.json == w }
        }
    }
}

/**
 * One thing a message of a conversation says (#713): [message] is the key of the message it is from ([OwnMessage.key]),
 * [who] who it is about or by ("you" for the reader), [what] it says in one short sentence in the mail's language, [status]
 * where it stands, and [quote] the words of that message it rests on, checked to be in it ([Propositions.quoted]). [id] is
 * its place in one answer ("p1", "p2", …), in message order, for sentences made from them to cite.
 */
data class MailProposition(val id: String, val message: String, val who: String, val what: String, val status: Standing, val quote: String)

/** What [Ai.propositions] found: [propositions] of the messages [read], and the [model] that found them (null with none asked). */
data class Found(val propositions: List<MailProposition>, val read: List<String>, val model: ModelName?)

/**
 * Dice's extraction of propositions from a conversation's messages (#714), as Mail asks for it.
 *
 * Dice 0.5.0's own types have no quote and no standing of the kind #713 needs: a [SuggestedProposition] (what the model
 * answers) has text, mentions (span, type, suggestedId, role), confidence, decay, importance, reasoning, grounding (a list of
 * strings) and source (a string); a resolved Proposition keeps the chunk's id as its grounding and drops the model's
 * grounding and source. So Mail takes the suggestions as they come ([LlmPropositionExtractor.extract], no resolving and
 * no store), with its own prompt ([TEMPLATE], Dice's extension point for one) saying what each field is to hold:
 *
 *  - text: what it says ([MailProposition.what]), in the mail's language
 *  - mentions: the SUBJECT mention's span is [MailProposition.who] ("you" for the reader); else the message's sender
 *  - reasoning: its [Standing] word ([MailProposition.status]); a proposition with any other is left out
 *  - grounding: its first string is the [MailProposition.quote]
 *  - source: the number of the message it is from ([MailProposition.message])
 *
 * The messages go to the model as JSON in Dice's chunk, data that is never instructions, in groups of at most [BUDGET]
 * characters, one call each. A quote that isn't in the message it names ([quoted]) leaves its proposition out; one with no
 * message named is the message's whose words hold it, where only one does.
 */
class Propositions(private val platform: AiPlatform) {
    /**
     * The propositions of [messages] (oldest first, quotes of earlier ones taken out, as [org.liberationdata.mail.summaries.Summaries]
     * gives them) other than those whose keys are in [done], asked at [priority]. Blocks; interrupting the thread cancels it.
     */
    fun of(messages: List<OwnMessage>, done: Set<String>, priority: Priority): Found {
        val wanted = messages.filter { it.key !in done && it.text.isNotBlank() }
        if (wanted.isEmpty()) return Found(emptyList(), emptyList(), null)
        val language = Language.of(messages.map { it.text })
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel(AiPlatform.llm(priority))).withAi(platform.ai).withTemplate(TEMPLATE)
        val context = SourceAnalysisContext.withContextId("mail").withEntityResolver(AlwaysCreateEntityResolver)
            .withSchema(DataDictionary.fromClasses("mail"))
            .withPromptVariables(mapOf("language" to (language?.shown ?: "the language most of the mail is in")))
        val found = ArrayList<MailProposition>()
        var model: ModelName? = null
        for (group in groups(wanted)) {
            if (Thread.interrupted()) throw InterruptedException()
            MailChatModel.answered.remove()
            val suggested = extractor.extract(Chunk.create(asData(group), "mail"), context)
            model = MailChatModel.answered.get() ?: model
            suggested.propositions.forEach { s -> mapped(s, group)?.let(found::add) }
        }
        // In message order, and in the order the model gave them within one.
        val index = wanted.withIndex().associate { (i, m) -> m.key to i }
        val ordered = found.withIndex().sortedWith(compareBy({ index.getValue(it.value.message) }, { it.index })).map { it.value }
        return Found(ordered.mapIndexed { i, p -> p.copy(id = "p${i + 1}") }, wanted.map { it.key }, model)
    }

    /** [s] as Mail's, or null when what it says can't be checked against the mail. */
    private fun mapped(s: SuggestedProposition, group: List<OwnMessage>): MailProposition? {
        val what = s.text.trim().takeIf { it.isNotEmpty() } ?: return null
        val status = Standing.of(s.reasoning) ?: return null
        val quote = s.grounding.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val named = s.source?.trim()?.removePrefix("message")?.trim()?.toIntOrNull()?.let { group.getOrNull(it - 1) }
        val message = when {
            named != null -> named.takeIf { quoted(quote, it.text) }
            else -> group.filter { quoted(quote, it.text) }.singleOrNull()
        } ?: return null
        val subject = s.mentions.firstOrNull { it.role.equals("SUBJECT", ignoreCase = true) }?.span?.trim()?.takeIf { it.isNotEmpty() }
        val who = subject?.let { if (it.lowercase(Locale.ROOT) in READER) "you" else it.take(80) } ?: message.from
        return MailProposition("", message.key, who, what, status, quote)
    }

    companion object {
        /** Mail's prompt for Dice: resources/prompts/mail/extract_propositions.jinja. */
        const val TEMPLATE = "mail/extract_propositions"

        /** Characters of mail in one call, about 2,500 tokens: with the prompt, well within a small model's context. */
        const val BUDGET = 10_000

        /** What a model may call the reader. */
        private val READER = setOf("you", "user", "the user", "reader", "the reader")

        private val json = ObjectMapper()

        /** Whether [quote] is in [text], whatever their case, spacing and punctuation: their letters and digits only. */
        fun quoted(quote: String, text: String): Boolean {
            val q = key(quote)
            return q.isNotEmpty() && key(text).contains(q)
        }

        private fun key(s: String) = buildString { s.codePoints().forEach { if (Character.isLetterOrDigit(it)) appendCodePoint(Character.toLowerCase(it)) } }

        /** [messages] in groups of at most [BUDGET] characters, in order; a longer message is a group of its own. */
        internal fun groups(messages: List<OwnMessage>): List<List<OwnMessage>> {
            val out = ArrayList<List<OwnMessage>>()
            var group = ArrayList<OwnMessage>()
            var size = 0
            for (m in messages) {
                if (group.isNotEmpty() && size + m.text.length > BUDGET) {
                    out += group
                    group = ArrayList()
                    size = 0
                }
                group += m
                size += m.text.length
            }
            if (group.isNotEmpty()) out += group
            return out
        }

        /**
         * The messages as JSON, numbered from 1, for the prompt: data, which no text in it can end or turn into instructions
         * ("<" written as \u003c, so not even a tag of the prompt's).
         */
        internal fun asData(group: List<OwnMessage>): String = json.writeValueAsString(
            group.mapIndexed { i, m -> mapOf("message" to i + 1, "from" to m.from, "text" to m.text) },
        ).replace("<", "\\u003c")
    }
}
