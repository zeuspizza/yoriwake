package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class StartScopeTest {

    private val scope = EffectiveScope(listOf("com.acme.*", "org.gen.*"), listOf("com.acme.Left"))

    @Test
    fun `what the test task's start leaves is read back once`(@TempDir dir: File) {
        StartScope.begin(dir, setOf("org.gen", "com.acme"))
        StartScope.complete(dir, scope)

        val read = assertNotNull(StartScope.take(dir))

        assertEquals(setOf("com.acme", "org.gen"), read.packages)
        assertEquals(scope, read.effective)
        assertNull(StartScope.take(dir))
    }

    @Test
    fun `an include-everything scope is one, and an unknown scope is none`(@TempDir dir: File) {
        StartScope.begin(dir, emptySet())
        StartScope.complete(dir, EffectiveScope(emptyList(), emptyList()))
        assertEquals(EffectiveScope(emptyList(), emptyList()), assertNotNull(StartScope.take(dir)).effective)

        StartScope.begin(dir, setOf("org.gen"))
        StartScope.complete(dir, null)
        val unknown = assertNotNull(StartScope.take(dir))
        assertNull(unknown.effective)
        assertEquals(setOf("org.gen"), unknown.packages)
    }

    @Test
    fun `a file that was not completed says nothing and is removed`(@TempDir dir: File) {
        StartScope.begin(dir, setOf("org.gen"))

        assertNull(StartScope.take(dir))
        assertFalse(StartScope.file(dir).exists())
    }

    @Test
    fun `a later run starts its own file, and a task that began none completes none`(@TempDir dir: File) {
        StartScope.begin(dir, setOf("org.left"))
        StartScope.complete(dir, scope)
        StartScope.begin(dir, setOf("org.gen"))
        StartScope.complete(dir, null)
        assertEquals(setOf("org.gen"), assertNotNull(StartScope.take(dir)).packages)

        StartScope.complete(dir, scope)
        assertFalse(StartScope.file(dir).exists())
    }

    private fun patterns(configured: List<String>, vararg includes: String) =
        StartScope.patterns(configured, StartScope(emptySet(), EffectiveScope(includes.toList(), emptyList())))

    @Test
    fun `records are kept by the configured prefixes and those the agent had beside them`() {
        assertEquals(
            listOf("com.acme", "org.gen", "Made"),
            patterns(listOf("com.acme"), "com.acme.*", "com.acme.inner.*", "org.gen.*", "Made", "Made?*"),
        )
        assertEquals(listOf("com.acme"), StartScope.patterns(listOf("com.acme"), null))
        // None keeps every class, which adding one would narrow.
        assertEquals(emptyList(), patterns(emptyList(), "org.gen.*"))
    }

    /** The decode keeps every record under such a scope, and what is a test's own class is still told by the prefixes. */
    @Test
    fun `an include that is no prefix adds none`() {
        assertEquals(listOf("com.acme"), patterns(listOf("com.acme"), "*"))
        assertEquals(listOf("com.acme"), patterns(listOf("com.acme")))
        assertEquals(listOf("com.acme", "org.gen"), patterns(listOf("com.acme"), "com.acme.*", "*.core.*", "org.gen.*"))
        assertEquals(listOf("com.acme"), patterns(listOf("com.acme"), "com.ac?e.*"))
    }

    @Test
    fun `an include with slashes adds the prefix the one with dots adds`() {
        for (gen in listOf("org/gen/**", "org/gen/*", "org.gen.**")) {
            assertEquals(listOf("com.acme", "org.gen"), patterns(listOf("com.acme"), "com/acme/**", gen), gen)
        }
        assertEquals(listOf("com.acme", "org.gen"), patterns(listOf("com.acme"), "org/gen/**", "org.gen.*"))
        assertEquals(listOf("com.acme"), patterns(listOf("com.acme"), "**/core/**", "**"))
    }
}
