package org.liberationdata.mail.models

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * Looks for the Fornax4j server again every [everyMillis] (Mail never starts one: someone opens Fornax4j Studio, or
 * runs `fornax server`, and Mail finds it here), and calls [found] when one is found running after none was, so work
 * held back for it goes on.
 */
class ModelsWatch(
    private val models: Models,
    private val everyMillis: Long = 30_000,
    private val found: () -> Unit = {},
) : AutoCloseable {
    @Volatile private var stopping = false
    private val thread: Thread = Thread.ofPlatform().daemon().name("models-watch").priority(Thread.MIN_PRIORITY).unstarted {
        var running = false
        while (!stopping) {
            val now = runCatching { models.status(check = true).state == ModelsStatus.RUNNING }.getOrDefault(false)
            if (now && !running) found()
            running = now
            try {
                Thread.sleep(everyMillis)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    fun start(): ModelsWatch = apply { thread.start() }

    override fun close() {
        stopping = true
        thread.interrupt()
        thread.join(5_000)
    }
}

/**
 * The smoke path (`mail-service models --try`): one small answer held to a schema from the summary model, and one
 * embedding, each said with the model that gave it.
 */
fun smokeTest(models: Models): List<String> {
    val json = jacksonObjectMapper()
    val schema = json.readTree("""{"type":"object","properties":{"subject":{"type":"string"}},"required":["subject"],"additionalProperties":false}""")
    val out = mutableListOf<String>()
    out += runCatching {
        val done = models.chat(Role.SUMMARY, listOf(Message.user("Write a five-word subject line for a note saying lunch moves to Friday.")), schema, "subject", maxTokens = 64)
        "  chat: ${done.value.path("subject").asText()} (by ${done.model.shown})"
    }.getOrElse { "  chat failed: ${it.message}" }
    out += runCatching {
        val done = models.embed(listOf("lunch on Friday"))
        "  embed: ${done.value.single().size} dimensions (by ${done.model.shown})"
    }.getOrElse { "  embed failed: ${it.message}" }
    return out
}
