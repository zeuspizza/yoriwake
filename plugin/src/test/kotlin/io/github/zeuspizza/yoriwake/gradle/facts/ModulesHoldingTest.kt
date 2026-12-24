package io.github.zeuspizza.yoriwake.gradle.facts

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals

class ModulesHoldingTest {

    private val root = File("/work/repo").absoluteFile

    private val modules = mapOf("" to ":", "lib" to ":lib", "lib/nested" to ":lib:nested", "lib2" to ":lib2", "../beside" to ":beside")

    private fun holding(vararg paths: String) = modulesHolding(paths.map { root.resolve(it) }, root, modules)

    @Test
    fun `a path in a module is in every module around it`() {
        assertEquals(setOf(":lib"), holding("lib/src/A.txt"))
        assertEquals(setOf(":lib", ":lib:nested"), holding("lib/nested/A.txt"))
        assertEquals(setOf(":beside"), holding("../beside/A.txt"))
        assertEquals(setOf(":lib2"), holding("lib2"))
        assertEquals(emptySet(), holding("lib3/A.txt", "li", "A.txt"))
    }

    @Test
    fun `a directory above a module hands over what is under it, the root and those above it nothing`() {
        assertEquals(setOf(":lib", ":lib:nested"), holding("lib"))
        assertEquals(emptySet(), holding(".", "..", "../.."))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `on Windows the case and the separator tell no two directories apart, and the drive does`() {
        val repository = File("C:\\Work\\Repo")
        fun of(path: String) = modulesHolding(listOf(File(path)), repository, mapOf("Lib" to ":lib"))
        assertEquals(setOf(":lib"), of("c:/work/repo/LIB/src/A.txt"))
        assertEquals(emptySet(), of("D:/Work/Repo/Lib/src/A.txt"))
        assertEquals(emptySet(), of("C:/Work/Repo/Lib2/src/A.txt"))
    }

    @Test
    fun `a path in another letter case is in the module, whatever the file system`() {
        assertEquals(setOf(":lib", ":lib:nested"), holding("LIB/Nested/A.txt"))
        assertEquals(setOf(":lib", ":lib:nested"), holding("Lib"))
        assertEquals(emptySet(), holding("LIB3/A.txt"))
    }

    /** The rule as it was before it was looked up: each path compared with every module's directory. */
    @Test
    fun `it answers as comparing with every module does`() {
        val random = Random(1)
        fun some(least: Int) = List(random.nextInt(least, 5)) { listOf("a", "ab", "A", "b", "..").random(random) }.joinToString("/")
        repeat(2_000) {
            val all = List(random.nextInt(0, 5)) { some(1) }.distinct().associateWith { ":$it" }
            val paths = List(random.nextInt(0, 4)) { root.resolve(some(0)) }
            val from = anyCase(root.toPath().normalize())
            val expected = all.filter { (dir, _) ->
                val at = anyCase(root.toPath().resolve(dir).normalize())
                paths.map { anyCase(it.toPath().normalize()) }.any { it.startsWith(at) || (at.startsWith(it) && it.startsWith(from) && it != from) }
            }.values.toSet()
            assertEquals(expected, modulesHolding(paths, root, all), "$paths in ${all.keys}")
        }
    }
}
