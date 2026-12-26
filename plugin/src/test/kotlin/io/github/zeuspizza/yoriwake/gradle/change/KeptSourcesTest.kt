package io.github.zeuspizza.yoriwake.gradle.change

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class KeptSourcesTest {

    @TempDir
    lateinit var root: File

    private val changed = listOf("beta/src/main/java/A.java", "gamma/src/main/java/B.java", "app/src/main/java/C.java", "beta/x.txt", "buildSrc/D.java")
    private val sources = KeptSources.among(changed, mapOf("app" to ":app", "beta" to ":beta", "gamma" to ":gamma"), ":app")
    private val map get() = File(root, "map")

    private fun write(path: String, text: String) = File(root, path).apply { parentFile.mkdirs() }.writeText(text)

    private fun input(changes: List<String> = changed) = KeptSources.input(map, root, changes, sources)

    private fun note(vararg kept: String) = KeptSources.write(map, root, changed, sources, kept.toSet())

    @BeforeEach
    fun written() = sources.forEach { write(it, "one") }

    @Test
    fun `the input is the last run's while each source it counted holds the same`() {
        assertEquals(changed.take(2), sources, "the other modules' class sources alone")
        val first = input()
        note(sources[0])
        assertEquals(first, input(changed.reversed()))

        write(sources[1], "two")
        assertEquals(first, input(), "one the run left out")
        assertNotEquals(first, input(changed + "more"), "noted for other changes")

        write(sources[0], "two")
        val second = input()
        assertNotEquals(first, second)
        note(sources[0])
        assertEquals(second, input())
        write(sources[0], "one")
        assertNotEquals(second, input(), "the first content again, which the last result is not for")

        File(root, sources[0]).delete()
        val gone = input()
        assertEquals(gone, input())
        assertNotEquals(second, gone)
        File(map, KeptSources.FILE).writeText("noted")
        assertEquals(gone, input(), "a note cut short is none")
    }

    @Test
    fun `a result is another checkout's only where the input tells what every source holds`() {
        assertTrue(KeptSources.tellsAll(map, root, changed, sources), "no run noted anything")
        note(sources[0])
        assertTrue(KeptSources.tellsAll(map, root, changed, sources))
        write(sources[1], "two")
        assertFalse(KeptSources.tellsAll(map, root, changed, sources))
        write(sources[0], "two")
        assertTrue(KeptSources.tellsAll(map, root, changed, sources))
    }

    @Test
    fun `what only the last look sees counts every source`() {
        note()
        val first = input()
        KeptSources.keepAll(map)
        assertEquals(first, input())
        write(sources[1], "two")
        assertNotEquals(first, input())
    }

    @Test
    fun `a name git quotes is never known to hold the same`() {
        val quoted = listOf("\"beta/src/main/java/\\303.java")
        assertNotEquals(KeptSources.input(map, root, quoted, quoted), KeptSources.input(map, root, quoted, quoted))
    }
}
