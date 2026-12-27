package org.liberationdata.mail.models

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * Looks for the Fornax4j server as the service starts, starting it then if none runs and Fornax4j's install names a
 * launcher ([Models.status] with start), then again every [everyMillis], starting one only when that first start failed
 * and what is installed has changed since (Fornax4j installed or updated, [Start.IF_CHANGED]): a server started later
 * (someone opens Fornax4j Studio, or runs `fornax server`) is found here, and one someone stopped stays stopped. Calls
 * [found] when one is found running after none was, so work held back for it goes on. fornax-api's own rejoin
 * (Fornax.shared's onRejoin) doesn't do this: it joins again only when a request finds the server it was on gone, and
 * needs a server running to begin with, so this timer stays.
 */
class ModelsWatch(
    private val models: Models,
    private val everyMillis: Long = 30_000,
    private val found: () -> Unit = {},
) : AutoCloseable {
    @Volatile private var stopping = false
    private val thread: Thread = Thread.ofPlatform().daemon().name("models-watch").priority(Thread.MIN_PRIORITY).unstarted {
        var running = false
        var first = true
        while (!stopping) {
            val now = runCatching { models.status(check = true, start = if (first) Start.ALLOWED else Start.IF_CHANGED).state == ModelsStatus.RUNNING }.getOrDefault(false)
            first = false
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
