package org.liberationdata.mail.models

import com.fasterxml.jackson.databind.JsonNode
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ModelsWatch against made-up models: never a real server or launcher. */
class ModelsWatchTest {
    @Test
    fun `only the first look may start Fornax4j as it is, the later ones only once what is installed has changed, and a server found wakes the work`() {
        val asked = ConcurrentLinkedQueue<Pair<Boolean, Start>>()
        val wakes = AtomicInteger()
        val models = object : Models {
            override fun chat(role: Role, messages: List<Message>, schema: JsonNode, name: String, priority: Priority, maxTokens: Int?): Done<JsonNode> = error("not here")
            override fun embed(texts: List<String>, priority: Priority): Done<List<FloatArray>> = error("not here")
            override fun status(check: Boolean, start: Start): ModelsStatus {
                asked += check to start
                // None at first, then one running (started by someone else, found by a later look).
                val state = if (asked.size >= 3) ModelsStatus.RUNNING else ModelsStatus.NOT_RUNNING
                return ModelsStatus(state, null, emptyList(), 0)
            }
        }
        ModelsWatch(models, everyMillis = 10, found = { wakes.incrementAndGet() }).start().use {
            val deadline = System.nanoTime() + 10_000_000_000
            while (asked.size < 5 && System.nanoTime() < deadline) Thread.sleep(5)
        }
        val looks = asked.toList()
        assertTrue(looks.size >= 5, looks.toString())
        assertEquals(true to Start.ALLOWED, looks.first())
        assertTrue(looks.drop(1).all { it == (true to Start.IF_CHANGED) }, looks.toString())
        assertEquals(1, wakes.get())
    }
}
