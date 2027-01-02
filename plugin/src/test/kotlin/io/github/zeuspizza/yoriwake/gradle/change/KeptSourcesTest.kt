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

    private fun note(vararg kept: String) {
        KeptSources.write(map, root, changed, sources, kept.toSet(), input())
        KeptSources.begin(map)
    }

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
        KeptSources.forget(map)
        write(sources[1], "one")
        assertEquals(first, input(), "without a note, the content of all")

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
        assertFalse(KeptSources.tellsAll(map, root, changed, sources))
    }

    /** The last run had the first content as its input and read the second, which it had not counted before. */
    @Test
    fun `a content an earlier input stood for is no input again once a counted source moved`() {
        val first = input()
        note()
        write(sources[0], "two")
        assertEquals(first, input())
        note(sources[0])
        assertEquals(first, input(), "that run's own")

        write(sources[0], "one")

        assertNotEquals(first, input())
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
    fun `a source left out counts once it is gone or back`() {
        note()
        val first = input()
        File(root, sources[0]).delete()
        val gone = input()
        assertNotEquals(first, gone)
        note()
        assertEquals(gone, input())
        write(sources[0], "one")
        assertNotEquals(gone, input())
    }

    @Test
    fun `a run that has not begun leaves the note of the one before`() {
        note(*sources.toTypedArray())
        KeptSources.write(map, root, changed, sources, counted = emptySet(), input())
        assertFalse(KeptSources.leavesOut(map, changed))
        KeptSources.begin(map)
        assertTrue(KeptSources.leavesOut(map, changed))

        KeptSources.write(map, root, changed, sources, counted = emptySet(), input())
        KeptSources.keepAll(map)
        KeptSources.begin(map)
        assertFalse(KeptSources.leavesOut(map, changed), "counted by the last look, before it began")

        note()
        KeptSources.write(map, root, changed, sources, counted = emptySet(), input())
        KeptSources.keepAll(map, begun = true)
        assertFalse(KeptSources.leavesOut(map, changed), "its own note, not the one another build has waiting")
        KeptSources.begin(map)
        assertTrue(KeptSources.leavesOut(map, changed))
        KeptSources.forgetLeftOut(map)
        assertFalse(File(map, KeptSources.FILE).exists())
        note(sources[0])
        KeptSources.forgetLeftOut(map)
        assertTrue(File(map, KeptSources.FILE).exists(), "one that counts a source keeps an earlier input from standing again")

        KeptSources.write(map, root, changed, sources = emptyList(), counted = emptySet(), input())
        KeptSources.begin(map)
        assertFalse(File(map, KeptSources.FILE).exists(), "a run with nothing to note")
    }

    @Test
    fun `a note leaves a source out for the changes it is over alone`() {
        assertFalse(KeptSources.leavesOut(map, changed), "no run noted anything")
        note(*sources.toTypedArray())
        assertFalse(KeptSources.leavesOut(map, changed), "each counts")
        note(sources[0])
        assertTrue(KeptSources.leavesOut(map, changed.reversed()))
        assertFalse(KeptSources.leavesOut(map, changed + "more"))
    }

    @Test
    fun `a name git quotes is never known to hold the same`() {
        val quoted = listOf("\"beta/src/main/java/\\303.java")
        assertNotEquals(KeptSources.input(map, root, quoted, quoted), KeptSources.input(map, root, quoted, quoted))
    }
}
