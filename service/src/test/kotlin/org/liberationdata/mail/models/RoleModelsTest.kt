package org.liberationdata.mail.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Mail's models by role, and their names, from models.json (which the UI reads too). */
class RoleModelsTest {
    @Test
    fun `every role has a model, and every default model a name as people say it`() {
        assertEquals(Role.entries.toSet(), RoleModels.DEFAULT.ids.keys)
        assertEquals("gemma4-e4b-q4", RoleModels.DEFAULT[Role.SUMMARY])
        for (id in RoleModels.DEFAULT.ids.values) assertTrue(RoleModels.NAMES[id]?.isNotBlank() == true, "$id has a name")
        assertEquals(
            listOf("Gemma 4 E4B", "Qwen3 4B", "Qwen3-Embedding 0.6B", "Qwen3-VL 4B"),
            listOf("gemma4-e4b-q4", "qwen3-4b", "qwen3-embedding-0.6b", "qwen3-vl-4b").map { RoleModels.nameOf(it, null) },
        )
    }

    @Test
    fun `Mail's name wins over Fornax4j's title, in any case, and another model keeps Fornax4j's, or none`() {
        assertEquals("Qwen3-VL 4B", RoleModels.nameOf("Qwen3-VL-4B", "Qwen3Vl 4b Instruct"))
        assertEquals("Qwen3 8B Instruct", RoleModels.nameOf("qwen3-8b", "Qwen3 8B Instruct"))
        assertNull(RoleModels.nameOf("someone/else:Q4", null))
    }
}
