package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectOutputStream
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** What another task keeps of a test task's start: nothing of an inherited variable, and all the build made of the environment. */
class StoredStartTest {

    private fun project(dir: File): Pair<Project, TestTask> {
        val project = ProjectBuilder.builder().withProjectDir(dir).build()
        project.pluginManager.apply("java")
        return project to project.tasks.getByName("test") as TestTask
    }

    private fun variables(project: Project, test: TestTask) = TestVariables.of(project, test).now()

    private fun stored(value: Any) =
        ByteArrayOutputStream().also { ObjectOutputStream(it).writeObject(value) }.toString(Charsets.ISO_8859_1)

    @Test
    fun `a task whose environment the build left alone inherits what the machine has later, and is left as it was`(@TempDir dir: File) {
        val (project, test) = project(dir)

        val variables = TestVariables.of(project, test)
        TestVariables.untouched(test) { test.environment }

        assertEquals(mapOf("MODE" to "now"), variables.now(mapOf("MODE" to "now", "YORIWAKE_FINGERPRINT_KEY" to "key")))
        assertTrue(TestVariables.unset(test), "reading the environment gave the task one of its own")
        test.environment("MODE", "set")
        TestVariables.untouched(test) { test.environment }
        assertEquals("set", test.environment["MODE"])
    }

    @Test
    fun `a variable the build sets keeps its value, and the others are the machine's`(@TempDir dir: File) {
        val (project, test) = project(dir)
        test.environment("MODE", "set")
        test.environment("COUNT", 3)
        test.environment("YORIWAKE_FINGERPRINT_KEY", "key")

        assertEquals(System.getenv()["PATH"], variables(project, test)["PATH"])
        assertEquals("set", variables(project, test)["MODE"])
        assertEquals("3", variables(project, test)["COUNT"])
        assertFalse("YORIWAKE_FINGERPRINT_KEY" in variables(project, test))
    }

    @Test
    fun `only what the build made of the environment is stored, a value it took from a variable by that one's name`() {
        val machine = mapOf("SECRET" to "planted-secret", "GONE" to "planted-gone", "EMPTY" to "")

        val variables = TestVariables.of(machine - "GONE" + mapOf("MODE" to "set", "TOKEN" to "planted-secret", "BLANK" to ""), machine)

        assertEquals(machine - "GONE" + mapOf("MODE" to "set", "TOKEN" to "planted-secret", "BLANK" to ""), variables.now(machine))
        assertFalse("planted" in stored(variables))
    }

    @Test
    fun `an environment the build replaced inherits nothing`() {
        val machine = mapOf("PATH" to "/bin")

        assertEquals(mapOf("ONLY" to "this"), TestVariables.of(mapOf("ONLY" to "this"), machine).now(machine))
    }

    @Test
    fun `the digest an entry is kept for changes with any variable but the key's`() {
        val machine = mapOf("SECRET" to "planted-secret", "EMPTY" to "")
        val digest = TestVariables.digest(machine, "salt")

        assertEquals(digest, TestVariables.digest(machine + ("YORIWAKE_FINGERPRINT_KEY" to "key"), "salt"))
        for (changed in listOf(machine + ("SECRET" to "rotated"), machine + ("NEW" to ""), machine - "EMPTY")) {
            assertNotEquals(digest, TestVariables.digest(changed, "salt"))
        }
        assertNotEquals(digest, TestVariables.digest(machine, "other"))
    }

    @Test
    fun `an option in a variable counts as one the test JVM starts with`(@TempDir dir: File) {
        val (project, test) = project(dir)
        test.environment("JAVA_TOOL_OPTIONS", "-javaagent:/opt/probe.jar --module-path=/libs")
        val strict = StrictStart(javaAgent = true)
        val start = StoredStart.of(project, test, test.allJvmArgs)

        assertContains(start.options().map { it.text to it.variable }, "-javaagent:/opt/probe.jar" to "JAVA_TOOL_OPTIONS")
        assertTrue(start.asksModulePath(untrusted = false))
        assertEquals(RefusalKind.JAVA_AGENT, start.refusal(strict) { emptyList() }?.first)
        assertEquals(null, start.refusal(StrictStart()) { emptyList() })
        assertEquals(environmentView(test, strict), start.view(strict) { emptyList() })
    }

    @Test
    fun `a path a variable names is handed to the test JVM`(@TempDir dir: File) {
        val (project, test) = project(dir)
        test.environment("FIXTURES", "fixtures")

        val handed = HandedPaths(setOf(dir), TestVariables.of(project, test), dir, io.github.zeuspizza.yoriwake.gradle.facts.HandedPlaces(dir, emptySet())).now()

        assertContains(handed, File(dir, "fixtures"))
        assertContains(handed, dir)
    }
}
