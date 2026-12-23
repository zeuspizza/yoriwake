package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.wiring.AgentJar
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The agent is an input of every test task, so it is in place before Gradle reads one's inputs: written
 * later, it is new to the next build, which runs every test again.
 */
class AgentInPlaceFunctionalTest : FunctionalTestSupport() {

    private val tests = listOf(":one:test", ":one:slow", ":two:test")

    private fun agent(dir: File) = File(dir, ".gradle/${AgentJar.DIRECTORY}/${AgentJar.RESOURCE}")

    /** Two modules, one with a second test task. No test task waits for another. */
    private fun modules(dir: File) {
        val slow = """

            tasks.register<Test>("slow") {
                useJUnitPlatform()
                testClassesDirs = sourceSets.test.get().output.classesDirs
                classpath = sourceSets.test.get().runtimeClasspath
            }
        """.trimIndent()
        build(
            dir,
            "one/build.gradle.kts" to minimalBuild + slow,
            "one/${oneClass.first}" to oneClass.second, "one/${oneTest.first}" to oneTest.second,
            "two/build.gradle.kts" to minimalBuild,
            "two/${secondClass.first}" to secondClass.second, "two/${secondTest.first}" to secondTest.second,
        )
        File(dir, "settings.gradle.kts").appendText("\ninclude(\"one\", \"two\")\n")
        committed(dir)
    }

    /** What a checkout holds before its first build. */
    private fun fresh(dir: File) = listOf(".gradle", "build", "one/build", "two/build").forEach {
        assertTrue(File(dir, it).deleteRecursively(), "could not delete $it")
    }

    private fun outcomes(result: BuildResult) = tests.associateWith { result.task(it)?.outcome }

    private fun all(outcome: TaskOutcome) = tests.associateWith { outcome }

    @Test
    fun `the second identical build of a fresh checkout runs no test task`(@TempDir dir: File) {
        modules(dir)
        val off = "--no-configuration-cache"
        val on = "--configuration-cache"
        // Gradle decides about a task it was told to run again without asking whether it is up to date.
        for (first in listOf(listOf(off), listOf(on), listOf(on, "--rerun-tasks"))) {
            fresh(dir)
            // `runner` turns the configuration cache on; Gradle takes the last of the two.
            fun run(options: List<String>) =
                runner(dir).let { it.withArguments(it.arguments + listOf("test", "slow", "--parallel") + options) }.build()

            val recorded = run(first)
            assertEquals(all(TaskOutcome.SUCCESS), outcomes(recorded), "$first\n${recorded.output}")
            val again = run(first - "--rerun-tasks")
            assertEquals(all(TaskOutcome.UP_TO_DATE), outcomes(again), "$first\n${again.output}")
        }
    }

    @Test
    fun `an agent that is gone or another version's is put back without running a test`(@TempDir dir: File) {
        modules(dir)
        runner(dir, "test", "slow").build()
        val agent = agent(dir)
        val bytes = agent.readBytes()

        assertTrue(agent.delete(), "could not delete the agent")
        val restored = runner(dir, "test", "slow").build()
        assertEquals(all(TaskOutcome.UP_TO_DATE), outcomes(restored), restored.output)
        assertContentEquals(bytes, agent.readBytes())

        agent.writeText("another version's")
        val replaced = runner(dir, "test", "slow").build()
        assertEquals(all(TaskOutcome.UP_TO_DATE), outcomes(replaced), replaced.output)
        assertContentEquals(bytes, agent.readBytes())
    }

    @Test
    fun `a fresh checkout with the map in place finds a used one's results in the build cache`(@TempDir dir: File) {
        modules(dir)
        fun build() = runner(dir, "test", "slow", "--build-cache").build()
        val maps = File(dir, ".gradle/yoriwake")

        build()
        val saved = maps.walk().filter(File::isFile).associate { it.relativeTo(maps).path to it.readBytes() }
        fresh(dir)
        saved.forEach { (path, bytes) -> File(maps, path).apply { parentFile.mkdirs() }.writeBytes(bytes) }

        val again = build()
        assertEquals(all(TaskOutcome.FROM_CACHE), outcomes(again), again.output)
    }

    @Test
    fun `a build that replaces the test task's conditions still starts its tests with the agent`(@TempDir dir: File) {
        val replacing = "\ngradle.taskGraph.whenReady { tasks.test.get().setOnlyIf { true } }\n"
        build(dir, "build.gradle.kts" to minimalBuild + replacing, oneClass, oneTest)

        val result = runner(dir, "test").build()

        assertEquals(TaskOutcome.SUCCESS, result.task(":test")?.outcome, result.output)
        assertTrue(agent(dir).isFile, result.output)
    }
}
