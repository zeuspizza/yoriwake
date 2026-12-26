package io.github.zeuspizza.yoriwake.gradle.facts

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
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

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "a link needs a right there")
    fun `a path is in the module a link on its way leads to as well as in the one it is written in`(@TempDir dir: File) {
        val real = File(dir.canonicalFile, "real").apply { mkdirs() }
        fun link(path: String, target: String) = Files.createSymbolicLink(File(real, path).toPath(), Path.of(target))
        listOf("app/build", "lib/src/fixtures", "shared/kept", "loop").forEach { File(real, it).mkdirs() }
        link("app/build/late", "../../lib/src/fixtures")
        link("app/twice", "build/late")
        link("app/gone", "../lib/missing")
        link("app/all", "..")
        link("loop/a", "b")
        link("loop/b", "a")
        link("kept", "shared/kept")
        Files.createSymbolicLink(File(dir, "checkout").toPath(), real.toPath())
        Files.createSymbolicLink(File(dir, "outside").toPath(), File(real, "lib/src").toPath())
        val modules = listOf("app", "lib", "loop", "kept").associateWith { ":$it" }

        // The checkout itself by its real path, and by a link to it.
        for (root in listOf(real, File(dir, "checkout"))) {
            fun of(path: String) = modulesHolding(listOf(root.resolve(path)), root, modules, RealPaths(root.toPath()))
            for (path in listOf("app/build/late", "app/build/late/deep/none.txt", "app/twice", "app/gone/x")) assertEquals(setOf(":app", ":lib"), of(path), path)
            assertEquals(setOf(":lib"), of("../outside/fixtures"))
            assertEquals(setOf(":kept"), of("shared/kept/x"), "the module is a link itself")
            assertEquals(setOf(":app"), of("app/build/none"))
            assertEquals(setOf(":loop"), of("loop/a/x"))
            assertEquals(setOf(":app"), of("app/all"), "the root hands over no module, by a link neither")
            assertEquals(setOf(":app"), modulesHolding(listOf(root.resolve("app/build/late")), root, modules), "only where asked")
        }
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
