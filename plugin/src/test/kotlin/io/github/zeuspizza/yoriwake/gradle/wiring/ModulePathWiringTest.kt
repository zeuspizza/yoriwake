package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.ModulePath.Libraries
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModulePathWiringTest {

    /** A project's test task, its JVM's options in no variable of this machine's. */
    private fun testTask(dir: File): TestTask {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("java")
        return project.tasks.getByName("test").let { it as TestTask }
            .apply { listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS").forEach { environment(it, "") } }
    }

    @Test
    fun `a test task asks for a module path in its arguments, its environment, or an action that may add one`(@TempDir dir: File) {
        assertFalse(asksModulePath(testTask(dir), listOf("-Xmx1g"), jacocoOn = false))
        assertTrue(asksModulePath(testTask(dir), listOf("--module-path=/libs"), jacocoOn = false))
        assertTrue(asksModulePath(testTask(dir).apply { environment("JAVA_TOOL_OPTIONS", "--module-path=/libs") }, emptyList(), jacocoOn = false))
        assertTrue(asksModulePath(testTask(dir).apply { doFirst { } }, emptyList(), jacocoOn = false))
    }

    @Test
    fun `an inferred module path holds the libraries that name their module, and one asked for any`(@TempDir dir: File) {
        val modular = listOf(File(dir, "classes").apply { mkdirs(); File(this, "module-info.class").writeText("x") })

        assertEquals(Libraries.NAMED, modulePathOf(asks = false, infers = true, modular))
        assertEquals(Libraries.NONE, modulePathOf(asks = false, infers = false, modular))
        assertEquals(Libraries.NONE, modulePathOf(asks = false, infers = true, listOf(dir)))
        assertEquals(Libraries.ANY, modulePathOf(asks = true, infers = true, modular))
    }
}
