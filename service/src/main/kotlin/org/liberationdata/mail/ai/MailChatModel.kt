package org.liberationdata.mail.ai

import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.OptionsConverter
import com.fasterxml.jackson.databind.ObjectMapper
import org.liberationdata.mail.models.Message
import org.liberationdata.mail.models.ModelName
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt

private val json = ObjectMapper()

/** What Mail's [Models] are told of the answer's shape: an object. Embabel puts the whole schema in its prompt. */
private val anObject = json.readTree("""{"type":"object"}""")

/**
 * Embabel's model calls through Mail's own client ([Models]): the same Fornax4j server, token, checks and priorities as the
 * rest of Mail, and no other HTTP client or provider library (#714). As a Spring AI [ChatModel], since Embabel 1.5.6 takes
 * no other kind (ChatClientLlmOperations requires a SpringAiLlmService): only spring-ai-model's interface, no provider.
 *
 * Each call is [role]'s model at [priority], on the calling thread, so interrupting that thread cancels it, as with any
 * [Models] call. Tools, pictures and streaming aren't passed on: Models has none of them for chat. [answered] is the model
 * that gave this thread's last answer, for what is made from it to name.
 */
class MailChatModel(private val models: Models, private val role: Role, private val priority: Priority) : ChatModel {

    override fun call(prompt: Prompt): ChatResponse {
        // Cancelled: not asked again (Embabel retries what fails).
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val asked = prompt.instructions.map { Message(it.messageType.value, it.text.orEmpty()) }
        val said = models.chat(role, asked, anObject, name = "answer", priority = priority, maxTokens = prompt.options?.maxTokens)
        answered.set(said.model)
        return ChatResponse(listOf(Generation(AssistantMessage(said.value.toString()))))
    }

    override fun getDefaultOptions(): ChatOptions = ChatOptions.builder().model(nameOf(role, priority)).build()

    companion object {
        /** The model that gave the last answer on this thread. */
        val answered = ThreadLocal<ModelName?>()
    }
}

/** The name Embabel knows [role]'s model by at [priority] (LlmOptions.withModel): one LlmService each. */
fun nameOf(role: Role, priority: Priority): String = "mail-${role.json}-${priority.header}"

/** [role]'s model at [priority], for Embabel. */
fun mailLlm(models: Models, role: Role, priority: Priority): SpringAiLlmService = SpringAiLlmService(
    name = nameOf(role, priority), provider = "mail", chatModel = MailChatModel(models, role, priority),
    optionsConverter = object : OptionsConverter {
        override fun convertOptions(options: LlmOptions, model: String): ChatOptions = ChatOptions.builder().model(model).maxTokens(options.maxTokens).build()
    },
)
