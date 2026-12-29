package org.liberationdata.mail.ai

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.NativeStructuredOutputMode
import com.embabel.common.ai.model.withNativeStructuredOutput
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
 *
 * That is [Extraction.WHOLE]. A small model (Gemma 4 E4B, #735) does better with [Extraction.EACH]: one message a call.
 */
class Propositions(private val platform: AiPlatform) {
    /**
     * The propositions of [messages] (oldest first, quotes of earlier ones taken out, as [org.liberationdata.mail.summaries.Summaries]
     * gives them) other than those whose keys are in [done], asked at [priority]. Blocks; interrupting the thread cancels it.
     */
    fun of(
        messages: List<OwnMessage>,
        done: Set<String>,
        priority: Priority,
        extraction: Extraction = Extraction.WHOLE,
        /** Told of each proposition the model gave that is left out, and why: for measuring (#735). */
        dropped: (SuggestedProposition, String) -> Unit = { _, _ -> },
    ): Found {
        val wanted = messages.filter { it.key !in done && it.text.isNotBlank() }
        if (wanted.isEmpty()) return Found(emptyList(), emptyList(), null)
        val language = Language.of(messages.map { it.text })
        val context = SourceAnalysisContext.withContextId("mail").withEntityResolver(AlwaysCreateEntityResolver)
            .withSchema(DataDictionary.fromClasses("mail"))
            .withPromptVariables(mapOf("language" to (language?.shown ?: "the language most of the mail is in")))
        val found = ArrayList<MailProposition>()
        var model: ModelName? = null
        fun ask(extractor: LlmPropositionExtractor, data: String): List<SuggestedProposition> {
            if (Thread.interrupted()) throw InterruptedException()
            MailChatModel.answered.remove()
            val suggested = extractor.extract(Chunk.create(data, "mail"), context)
            model = MailChatModel.answered.get() ?: model
            return suggested.propositions
        }
        when (extraction) {
            Extraction.WHOLE -> {
                val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel(AiPlatform.llm(priority))).withAi(platform.ai).withTemplate(TEMPLATE)
                for (group in groups(wanted)) ask(extractor, asData(group)).forEach { s -> mapped(s, group, dropped)?.let(found::add) }
            }
            Extraction.EACH -> {
                val options = LlmOptions.withModel(AiPlatform.eachLlm(priority)).withMaxTokens(EACH_MAX_TOKENS)
                    .withNativeStructuredOutput(NativeStructuredOutputMode.ENABLED)
                val extractor = LlmPropositionExtractor.withLlm(options).withAi(platform.ai).withTemplate(EACH_TEMPLATE)
                for (m in wanted) {
                    val at = messages.indexOf(m)
                    val before = messages.subList(maxOf(0, at - EACH_BEFORE), at).filter { it.text.isNotBlank() }
                    ask(extractor, asOne(m, before)).forEach { s -> mappedOne(s, m, before, dropped)?.let(found::add) }
                }
            }
        }
        // In message order, and in the order the model gave them within one.
        val index = wanted.withIndex().associate { (i, m) -> m.key to i }
        val ordered = found.withIndex().sortedWith(compareBy({ index.getValue(it.value.message) }, { it.index })).map { it.value }
        return Found(ordered.mapIndexed { i, p -> p.copy(id = "p${i + 1}") }, wanted.map { it.key }, model)
    }

    /** How the model is asked for a conversation's propositions (#735). */
    enum class Extraction {
        /**
         * Messages in groups of [BUDGET] characters, a call each, with Mail's prompt ([TEMPLATE]) and the answer's schema in
         * the prompt only (#714). Fine for a larger model; with Gemma 4 E4B most of what it gives is left out (#735).
         */
        WHOLE,

        /**
         * One message a call, with the [EACH_BEFORE] before it given only to make sense of it, a short prompt
         * ([EACH_TEMPLATE]), and the answer held by Fornax4j's grammar (native structured output) to [eachGrammar]: Dice's
         * schema narrowed to what Mail reads. So no answer that doesn't parse, no standing Mail doesn't know, no answer
         * that runs on, and a third of the tokens. Each quote is checked against that message, and every number in what a
         * proposition says must be in that message or those before it ([numbersIn]). Who it is by is its sender.
         */
        EACH,
    }

    /** [s] as Mail's, or null when what it says can't be checked against the mail. */
    private fun mapped(s: SuggestedProposition, group: List<OwnMessage>, dropped: (SuggestedProposition, String) -> Unit): MailProposition? {
        val what = s.text.trim().takeIf { it.isNotEmpty() } ?: return null.also { dropped(s, "no text") }
        val status = Standing.of(s.reasoning) ?: return null.also { dropped(s, "status") }
        val quote = s.grounding.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: return null.also { dropped(s, "no quote") }
        val named = s.source?.trim()?.removePrefix("message")?.trim()?.toIntOrNull()?.let { group.getOrNull(it - 1) }
        val message = when {
            named != null -> named.takeIf { quoted(quote, it.text) }
            else -> group.filter { quoted(quote, it.text) }.singleOrNull()
        } ?: return null.also { dropped(s, "quote") }
        return MailProposition("", message.key, whoOf(s, message), what, status, quote)
    }

    /** [s], of [message] alone (EACH), as Mail's; or null, with why, when what it says can't be checked against it. */
    private fun mappedOne(s: SuggestedProposition, message: OwnMessage, before: List<OwnMessage>, dropped: (SuggestedProposition, String) -> Unit): MailProposition? {
        val what = s.text.trim().takeIf { it.isNotEmpty() } ?: return null.also { dropped(s, "no text") }
        val status = Standing.of(s.reasoning) ?: return null.also { dropped(s, "status") }
        val quote = s.grounding.firstOrNull { quoted(it, message.text) }?.trim() ?: return null.also { dropped(s, "quote") }
        val known = numbersIn(message.text + "\n" + before.joinToString("\n") { it.text })
        if (!known.containsAll(numbersIn(what))) return null.also { dropped(s, "number") }
        return MailProposition("", message.key, whoOf(s, message), what, status, quote)
    }

    private fun whoOf(s: SuggestedProposition, message: OwnMessage): String {
        val subject = s.mentions.firstOrNull { it.role.equals("SUBJECT", ignoreCase = true) }?.span?.trim()?.takeIf { it.isNotEmpty() }
        return subject?.let { if (it.lowercase(Locale.ROOT) in READER) "you" else it.take(80) } ?: message.from
    }

    companion object {
        /** Mail's prompt for Dice: resources/prompts/mail/extract_propositions.jinja. */
        const val TEMPLATE = "mail/extract_propositions"

        /** Mail's short prompt for one message at a time ([Extraction.EACH]): resources/prompts/mail/extract_propositions_each.jinja. */
        const val EACH_TEMPLATE = "mail/extract_propositions_each"

        /** The messages before one (EACH), for the model to make sense of it: what "21 March it is" agrees to. */
        const val EACH_BEFORE = 2

        /** Characters of each message before one that it is given (EACH). */
        const val EACH_BEFORE_CHARS = 600

        /** The most an answer for one message may be (EACH): a small model that loops is stopped, not waited for. */
        const val EACH_MAX_TOKENS = 3_000

        /** The most propositions one message gives (EACH): a model that repeats itself stops there. */
        const val EACH_MOST = 8

        /**
         * What an answer for one message (EACH) is held to, by Fornax4j's grammar: Dice's PropositionsResult with only the
         * fields Mail reads, the quote first (copied before it is put in other words), the standing one of Mail's words, the
         * confidence one of two numbers, and bounds on the counts and lengths. Its fields keep Dice's names, so Dice reads it as its own; the rest take Dice's
         * defaults. For another class asked for, its own schema as Embabel gives it.
         */
        fun eachGrammar(asked: com.embabel.agent.spi.loop.StructuredOutputRequest): String {
            if (asked.name != "PropositionsResult") return asked.schema
            val root = json.createObjectNode().put("type", "object").put("additionalProperties", false)
            val item = root.putObject("properties").putObject("propositions").put("type", "array").put("maxItems", EACH_MOST)
                .putObject("items").put("type", "object").put("additionalProperties", false)
            root.putArray("required").add("propositions")
            val fields = item.putObject("properties")
            fields.putObject("grounding").put("type", "array").put("minItems", 1).put("maxItems", 1)
                .putObject("items").put("type", "string").put("minLength", 2).put("maxLength", 300)
            fields.putObject("text").put("type", "string").put("minLength", 2).put("maxLength", 300)
            fields.putObject("reasoning").put("type", "string").putArray("enum").also { e -> Standing.entries.forEach { e.add(it.json) } }
            // Dice requires one; Mail doesn't read it. A free number lets a small model write digits without end (#735).
            fields.putObject("confidence").put("type", "number").putArray("enum").add(0.5).add(0.9)
            item.putArray("required").add("grounding").add("text").add("reasoning").add("confidence")
            return json.writeValueAsString(root)
        }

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

        /**
         * The numbers in [s], as digits: "1,240" and "1240" are one, and so are "09:30" and "9:30"'s 9 and 30. What a
         * proposition says may hold no number its mail doesn't: a small model writes currencies, times and dates nobody did.
         */
        internal fun numbersIn(s: String): Set<String> =
            Regex("\\d+(?:[.,']\\d{3})*").findAll(s).map { it.value.replace(Regex("[.,']"), "").trimStart('0').ifEmpty { "0" } }.toSet()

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

        /** One message (EACH) as JSON data for the prompt, with those [before] it, shortened, under "earlier": as [asData]. */
        internal fun asOne(message: OwnMessage, before: List<OwnMessage>): String = json.writeValueAsString(
            mapOf(
                "earlier" to before.map { mapOf("from" to it.from, "text" to shortened(it.text)) },
                "message" to mapOf("from" to message.from, "text" to message.text),
            ),
        ).replace("<", "\\u003c")

        private fun shortened(text: String) = if (text.length <= EACH_BEFORE_CHARS) text else text.take(EACH_BEFORE_CHARS).substringBeforeLast(' ') + " …"
    }
}
