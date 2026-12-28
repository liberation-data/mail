package org.liberationdata.mail.ai

import org.liberationdata.mail.models.ModelName
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Embabel's model calls through Mail's own client: what [MailChatModel] sends to [org.liberationdata.mail.models.Models], and gives back. */
class MailChatModelTest {
    @Test
    fun `a prompt goes to the role's model at its priority, its messages as they are, and the answer comes back as text`() {
        val models = FakeModels { """{"propositions": [{"text": "Lunch moves to Friday"}]}""" }
        val chat = MailChatModel(models, Role.UNDERSTAND, Priority.INTERACTIVE)
        val prompt = Prompt(listOf(SystemMessage("Be brief."), UserMessage("Lunch?"), AssistantMessage("Friday?"), UserMessage("Yes.")), ChatOptions.builder().maxTokens(300).build())
        val said = chat.call(prompt)
        val sent = models.asked.single()
        assertEquals(Role.UNDERSTAND, sent.role)
        assertEquals(Priority.INTERACTIVE, sent.priority)
        assertEquals(300, sent.maxTokens)
        assertEquals(listOf("system" to "Be brief.", "user" to "Lunch?", "assistant" to "Friday?", "user" to "Yes."), sent.messages.map { it.role to it.text })
        assertEquals("""{"type":"object"}""", sent.schema.toString(), "Embabel's prompt has the schema; Models only holds the answer to an object")
        assertSame(Thread.currentThread(), sent.thread, "on the calling thread, so interrupting it cancels the call")
        assertEquals("""{"propositions":[{"text":"Lunch moves to Friday"}]}""", said.result!!.output.text)
        assertEquals(ModelName("qwen3-4b", "Qwen3 4B Instruct 2507"), MailChatModel.answered.get())
    }

    @Test
    fun `each priority is a model of its own name for Embabel, and background work goes at background`() {
        val models = FakeModels()
        assertEquals("mail-understand-background", nameOf(Role.UNDERSTAND, Priority.BACKGROUND))
        assertEquals("mail-understand-interactive", nameOf(Role.UNDERSTAND, Priority.INTERACTIVE))
        val llm = mailLlm(models, Role.UNDERSTAND, Priority.BACKGROUND)
        assertEquals("mail-understand-background", llm.name)
        llm.chatModel.call(Prompt(UserMessage("Hi")))
        assertEquals(Priority.BACKGROUND, models.asked.single().priority)
        assertEquals(null, models.asked.single().maxTokens)
    }
}
