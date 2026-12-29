package org.liberationdata.mail.ai

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.liberationdata.mail.models.Done
import org.liberationdata.mail.models.Message
import org.liberationdata.mail.models.ModelName
import org.liberationdata.mail.models.Models
import org.liberationdata.mail.models.ModelsStatus
import org.liberationdata.mail.models.Priority
import org.liberationdata.mail.models.Role
import org.liberationdata.mail.models.Start
import java.util.concurrent.ConcurrentLinkedQueue

/** Models that give one fixed answer ([answer]) and keep what they were asked: never a real model or Fornax4j. */
internal class FakeModels(@Volatile var answer: (List<Message>) -> String = { """{"propositions": []}""" }) : Models {
    data class Asked(val role: Role, val messages: List<Message>, val schema: JsonNode, val priority: Priority, val maxTokens: Int?, val thread: Thread)

    val asked = ConcurrentLinkedQueue<Asked>()
    private val json = ObjectMapper()

    override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> {
        asked += Asked(role, messages, schema, priority, maxTokens, Thread.currentThread())
        val said = try {
            answer(messages)
        } catch (e: InterruptedException) {
            // As FornaxModels: the thread stays interrupted.
            Thread.currentThread().interrupt()
            throw e
        }
        return Done(json.readTree(said), ModelName("qwen3-4b", "Qwen3 4B Instruct 2507"))
    }

    override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("nothing here embeds")

    override fun status(check: Boolean, start: Start) = ModelsStatus(ModelsStatus.RUNNING, "0.4.9", emptyList(), 0)
}
