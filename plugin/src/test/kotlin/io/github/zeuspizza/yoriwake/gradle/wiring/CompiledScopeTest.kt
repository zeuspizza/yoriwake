package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.facts.anyCase
import org.gradle.testfixtures.ProjectBuilder
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class CompiledScopeTest {

    /** Absolute, as Gradle gives them: on Windows a path without its drive is not. */
    private fun at(path: String): File = File(path).absoluteFile

    private val root = CompiledScope.Module(":", at("/repo/build"), listOf(at("/repo/build/classes/java/main")))
    private val lib = CompiledScope.Module(":lib", at("/repo/build/modules/lib"), listOf(at("/repo/build/modules/lib/classes/java/main")))
    private val off = CompiledScope.Module(":off", at("/repo/off/build"), listOf(at("/repo/off/build/classes/java/main")))
    private val modules = listOf(root, lib, off)

    private fun onClasspath(vararg files: String, of: List<CompiledScope.Module> = modules) =
        CompiledScope.onClasspath(of, files.map(::at)).map { it.path }

    @Test
    fun `only a module with a file on the classpath counts`() {
        assertEquals(listOf(":off"), onClasspath("/repo/off/build/libs/off.jar", "/home/.gradle/junit.jar"))
        assertEquals(emptyList(), onClasspath("/repo/off/build-tools/x.jar"))
    }

    @Test
    fun `a file in a nested build directory is the inner module's`() {
        assertEquals(listOf(":lib"), onClasspath("/repo/build/modules/lib/libs/lib.jar"))
        assertEquals(listOf(":", ":lib"), onClasspath("/repo/build/classes/java/main", "/repo/build/modules/lib/libs/lib.jar"))
    }

    @Test
    fun `a file equal to a build directory is in it, and one whose name only starts the same is not`() {
        assertEquals(listOf(":off"), onClasspath("/repo/off/build"))
        assertEquals(emptyList(), onClasspath("/repo/off/build2/libs/off.jar", "/repo/off"))
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `on Windows the case and the separator tell no two directories apart, and the drive does`() {
        val module = CompiledScope.Module(":lib", File("C:\\Repo\\Lib\\build"), emptyList())
        fun holds(path: String) = CompiledScope.onClasspath(listOf(module), listOf(File(path))).isNotEmpty()
        assertEquals(listOf(true, false, false), listOf("c:/repo/lib/BUILD/libs/lib.jar", "D:/Repo/Lib/build/libs/lib.jar", "C:/Repo/Lib2/build").map(::holds))
    }

    @Test
    fun `a file under a module's build directory in another letter case is the module's`() {
        assertEquals(listOf(":off"), onClasspath("/repo/Off/build/libs/off.jar"))
    }

    /** The rule as it was before it was looked up: each file compared with every module's build directory. */
    @Test
    fun `it answers as comparing with every build directory does`() {
        val random = Random(1)
        fun some(least: Int) = at("/" + List(random.nextInt(least, 5)) { listOf("a", "ab", "A", "b").random(random) }.joinToString("/"))
        repeat(2_000) {
            val all = List(random.nextInt(0, 5)) { CompiledScope.Module(":$it", some(1), emptyList()) }
            val files = List(random.nextInt(0, 4)) { some(0) }
            val held = files.flatMap { file ->
                val holders = all.filter { File(anyCase(file.path)).startsWith(File(anyCase(it.buildDir.path))) }
                holders.filter { module -> module.buildDir.path.length == holders.maxOf { it.buildDir.path.length } }
            }
            assertEquals(all.filter { it in held }, CompiledScope.onClasspath(all, files), "$files in ${all.map { it.buildDir }}")
        }
    }

    @Test
    fun `a jar counts for the module that makes it, wherever it lies`() {
        // In the root's build directory, where a build may gather its modules' jars.
        val gathered = CompiledScope.Module(":off", off.buildDir, off.classes, jars = setOf(at("/repo/build/libs/off.jar")))
        assertEquals(listOf(":off"), onClasspath("/repo/build/libs/off.jar", of = listOf(root, lib, gathered)))
        assertEquals(emptyList(), onClasspath("/elsewhere/other.jar", of = listOf(root, lib, gathered)))
    }

    @Test
    fun `a module behind a transform counts, whose output names none`() {
        val transformed = CompiledScope.Module(":lib", lib.buildDir, lib.classes, behind = true)
        assertEquals(listOf(":lib"), onClasspath("/home/.gradle/caches/8.14/transforms/ab/transformed/lib.jar", of = listOf(root, transformed, off)))
    }

    @Test
    fun `a task whose modules are not known keeps its scope and its run`(@TempDir dir: File) {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("java")
        project.pluginManager.apply("jacoco")
        val test = project.tasks.getByName("test") as org.gradle.api.tasks.testing.Test
        test.classpath = project.files()
        val jacoco = test.extensions.getByType(JacocoTaskExtension::class.java)
        jacoco.includes = listOf("com.acme.*")
        val map = File(dir, "map")

        CompiledScope(map, listOf("com.acme.*"), jacoco, project.provider { true }, RunningTasks.of(project)).execute(test)

        assertEquals(listOf("com.acme.*"), jacoco.includes)
        StartScope.complete(map, null)
        assertEquals(emptySet(), assertNotNull(StartScope.take(map)).packages)
    }
}
