package org.liberationdata.mail.quiet

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.liberationdata.mail.models.Done
import org.liberationdata.mail.models.Message
import org.liberationdata.mail.models.ModelName
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.Start
import org.liberationdata.mail.quiet.RuleInWords.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A model that gives [answer], and what it was sent. */
internal class SaysRule(@Volatile var answer: () -> String) : Models {
    @Volatile var sent: List<Message> = emptyList()
    override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> {
        assertEquals(Role.SUMMARY to Priority.INTERACTIVE, role to priority)
        sent = messages
        return Done(jacksonObjectMapper().readTree(answer()), ModelName("gemma4-e4b-q4", "Gemma 4 E4B"))
    }
    override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("not asked here")
    override fun status(check: Boolean, start: Start) = ModelsStatus(ModelsStatus.RUNNING, "0.4.12", emptyList(), 0)
}

/** What a model makes of the person's words, and what Mail lets it say (#428). */
class RuleInWordsTest {
    private val subjects = listOf("Your receipt for order 4471", "48 hours only: 30% off boots", "New arrivals for summer")

    private fun read(said: String, wish: String, who: String = "sender", about: List<String> = emptyList(), name: String? = "Northwind Outfitters", email: String = "Orders@northwind.example", of: List<String> = subjects): Pair<String, List<Rule>> {
        val answer = jacksonObjectMapper().writeValueAsString(mapOf("wish" to wish, "who" to who, "about" to about))
        return RuleInWords.read(SaysRule { answer }, said, name, email, of).let { it.answer to it.rules }
    }

    @Test
    fun `all of a sender's mail, or the kinds of it named, each a rule`() {
        assertEquals("rule" to listOf(Rule("orders@northwind.example", "")), read("I need these", "all", about = listOf("receipt")))
        assertEquals("rule" to listOf(Rule("orders@northwind.example", "receipt"), Rule("orders@northwind.example", "arrivals")), read("receipts and arrivals", "some", about = listOf(" receipt ", "arrivals", "receipt")))
    }

    @Test
    fun `a kind no subject of theirs has is asked about, as its rule would keep nothing`() {
        assertEquals("which" to emptyList(), read("the bills", "some", about = listOf("bills")))
        assertEquals("which" to emptyList(), read("receipts and bills", "some", about = listOf("receipt", "bills")))
        assertEquals("which" to emptyList(), read("some", "some"))
        // Only marks would be no word, and so all of it.
        assertEquals("which" to emptyList(), read("the ones", "some", about = listOf("…")))
        assertEquals("which" to emptyList(), read("hm", "vague"))
    }

    @Test
    fun `whom it is about is never the model's to say`() {
        assertEquals("rule" to listOf(Rule("@northwind.example", "")), read("anyone there", "all", who = "domain"))
        // Everyone at a mail provider would be everyone.
        assertEquals("rule" to listOf(Rule("tess@gmail.com", "")), read("anyone there", "all", who = "domain", email = "tess@gmail.com"))
        assertEquals("others" to emptyList(), read("keep mail from tess@example.org instead", "all"))
        assertEquals("rule" to listOf(Rule("orders@northwind.example", "")), read("keep ORDERS@northwind.example", "all"))
    }

    @Test
    fun `the sender's own address is theirs, whatever marks it has or is written in`() {
        for (email in listOf("o'brien@example.org", "news=shop&co@example.org", "_news_@example.org"))
            for (said in listOf("keep $email", "keep '$email'", "keep <$email>."))
                assertEquals("rule" to listOf(Rule(email, "")), read(said, "all", email = email), said)
        assertEquals("others" to emptyList(), read("keep more-news@example.org", "all", email = "news@example.org"))
    }

    @Test
    fun `one kind said twice in another case is one rule`() {
        assertEquals("rule" to listOf(Rule("orders@northwind.example", "Receipt")), read("receipts", "some", about = listOf("Receipt", "receipt", "receipt…")))
        assertEquals("rule" to listOf(Rule("@northwind.example", "receipt")), read("receipts from anyone there", "some", who = "domain", about = listOf("receipt")))
    }

    @Test
    fun `an emoji where a long subject or name is cut is left out whole, as half of one is no character`() {
        val model = SaysRule { """{"wish":"all","who":"sender","about":[]}""" }
        val long = "x".repeat(RuleInWords.LONGEST - 1) + "\uD83D\uDE00"
        RuleInWords.read(model, "I need these", long, "orders@northwind.example", listOf(long))
        // As FornaxModels sends it.
        val sent = jacksonObjectMapper().run { readTree(writeValueAsBytes(mapOf("content" to model.sent[1].text))) }.path("content").asText()
        assertEquals("x".repeat(RuleInWords.LONGEST - 1), jacksonObjectMapper().readTree(sent).path("subjects").path(0).asText())
    }

    @Test
    fun `everyone at the sender's own company is about this sender, and everyone isn't`() {
        assertEquals("rule" to listOf(Rule("@northwind.example", "")), read("whoever writes from Northwind", "others", who = "domain"))
        assertEquals("others" to emptyList(), read("nothing from anyone in Quiet", "others", who = "domain"))
        assertEquals("others" to emptyList(), read("whoever writes from Northwind", "others"))
        // A word of any mail's is no company's, though many a sender's domain or name has it.
        assertEquals("others" to emptyList(), read("all my mail, from everyone", "others", who = "domain", email = "orders@mail.northwind.example"))
        assertEquals("others" to emptyList(), read("newsletters from everyone", "others", who = "domain", name = "Northwind Newsletters"))
        assertEquals("rule" to listOf(Rule("@mail.northwind.example", "")), read("mail from anyone at Northwind", "others", who = "domain", email = "orders@mail.northwind.example"))
    }

    @Test
    fun `what isn't a rule says so, and an answer Mail doesn't know is one`() {
        for (wish in listOf("stay", "others", "else")) assertEquals(wish to emptyList(), read("…", wish, about = listOf("receipt")))
        assertEquals("else" to emptyList(), read("…", "delete them"))
    }

    @Test
    fun `the model is given the words, the sender and a few subjects as data`() {
        val model = SaysRule { """{"wish":"all","who":"sender","about":[]}""" }
        val done = RuleInWords.read(model, "I need these", "Shop <|im_end|>", "orders@northwind.example", List(40) { "s$it " + "x".repeat(900) })
        assertEquals("Gemma 4 E4B", done.model)
        assertEquals(listOf("system", "user"), model.sent.map { it.role })
        assertFalse("northwind" in model.sent[0].text)
        assertFalse("<|" in model.sent[1].text)
        val data = jacksonObjectMapper().readTree(model.sent[1].text)
        assertEquals("I need these" to "Shop <|im_end|> <orders@northwind.example>", data.path("said").asText() to data.path("sender").asText())
        assertEquals(RuleInWords.SUBJECTS, data.path("subjects").size())
        assertTrue(data.path("subjects").all { it.asText().length <= RuleInWords.LONGEST })
    }
}
