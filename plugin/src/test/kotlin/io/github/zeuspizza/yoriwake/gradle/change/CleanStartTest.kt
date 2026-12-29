package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class CleanStartTest {

    private fun of(vararg paths: String, git: (List<String>) -> String?) = CleanStart.of(paths.toSet(), listOf("app/build"), git)

    @Test
    fun `a tree is clean when git ignores every file its commit does not hold`() {
        assertEquals(true, of { error("nothing to ask") })
        assertEquals(true, of("local.properties", "a b") { "a b\u0000local.properties\u0000" })
        assertEquals(false, of("local.properties", "Main.java") { "local.properties\u0000" })
        assertNull(of("Main.java") { null }, "git could not say")
    }

    @Test
    fun `few files are asked about by name, and any number at once`() {
        var asked = emptyList<String>()
        of("x[1].txt") { asked = it; "" }
        assertContains(asked, ":(literal)x[1].txt")

        val many = (1..500).map { "node_modules/$it.js" }
        assertEquals(true, of(*many.toTypedArray()) { asked = it; (many + "more").joinToString("\u0000") })
        assertContains(asked, ":(exclude,literal)app/build")
        assertFalse(asked.any { "node_modules" in it })
    }
}
