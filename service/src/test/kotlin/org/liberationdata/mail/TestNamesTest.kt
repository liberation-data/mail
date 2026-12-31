package org.liberationdata.mail

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Test names that Windows can build. A test written as a function name in backticks becomes a class file of that name
 * when it holds a lambda, and Windows refuses a file name with any of `"<>:|?*\/`: the Windows release build failed at
 * compileTestKotlin on a `"you"` in one, which Linux and Mac compiled without a word. Quote with ' instead.
 */
class TestNamesTest {
    @Test
    fun `no test name has a character Windows refuses in a file name`() {
        val name = Regex("""fun `([^`]*)`""")
        val bad = File("src/test/kotlin").walk().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            name.findAll(file.readText()).map { it.groupValues[1] }.filter { n -> n.any { it in "\"<>:|?*\\/" } }
                .map { "${file.name}: $it" }
        }.toList()
        assertEquals(emptyList(), bad)
    }
}
