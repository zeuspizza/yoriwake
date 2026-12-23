package io.github.zeuspizza.yoriwake.gradle.wiring

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathTreeTest {

    private fun path(name: String) = File(name).absoluteFile.normalize()

    private val tree = PathTree(listOf("/repo/lib/build/classes", "/repo/lib/build/libs/lib.jar").map(::path))

    @Test
    fun `an entry, what lies in it and what holds it meet the tree`() {
        assertTrue(tree.meets(path("/repo/lib/build/libs/lib.jar")))
        assertTrue(tree.meets(path("/repo/lib/build/classes/dev/A.class")))
        assertTrue(tree.meets(path("/repo/lib")))
        assertTrue(tree.meets(path("/")))
    }

    @Test
    fun `a sibling whose name only starts the same does not`() {
        assertFalse(tree.meets(path("/repo/lib/build/classes2")))
        assertFalse(tree.meets(path("/repo/lib/build/classes2/dev/A.class")))
        assertFalse(tree.meets(path("/repo/li")))
        assertFalse(tree.meets(path("/repo/lib/build/libs/lib.jar.sha")))
        assertFalse(PathTree(emptyList()).meets(path("/repo")))
    }

    @Test
    fun `an entry given with dots is the file it names`() {
        assertTrue(PathTree(listOf(File("/repo/app/../lib"))).meets(path("/repo/lib/build")))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `on Windows neither the case nor the separator tells two files apart, and the drive does`() {
        val windows = PathTree(listOf(File("C:\\Repo\\Lib")))
        assertTrue(windows.meets(File("c:/repo/lib/build/a.txt")))
        assertTrue(windows.meets(File("C:/REPO")))
        assertFalse(windows.meets(File("D:\\Repo\\Lib")))
        assertFalse(windows.meets(File("C:\\Repo\\Lib2")))
    }

    /** What the rule was before it was looked up: each path compared with every entry, name by name. */
    @Test
    fun `it answers as comparing with every entry does`() {
        val random = Random(1)
        val names = listOf("a", "ab", "A", "b")
        fun some() = path("/" + List(random.nextInt(0, 5)) { names.random(random) }.joinToString("/"))
        repeat(2_000) {
            val entries = List(random.nextInt(0, 4)) { some() }
            val asked = some()
            val expected = entries.any { asked.startsWith(it) || it.startsWith(asked) }
            assertEquals(expected, PathTree(entries).meets(asked), "$asked among $entries")
        }
    }
}
