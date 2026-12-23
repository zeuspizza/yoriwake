package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.gradle.testkit.runner.TaskOutcome
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A test task that runs several test JVMs says what it decided as one task: one record, one line. */
class MultiJvmDecisionsFunctionalTest : FunctionalTestSupport() {

    private val repeatedTest = "src/test/java/dev/sample/RepeatedTest.java" to """
        package dev.sample;
        import org.junit.jupiter.params.ParameterizedTest;
        import org.junit.jupiter.params.provider.ValueSource;
        import static org.junit.jupiter.api.Assertions.assertEquals;
        class RepeatedTest {
            @ParameterizedTest @ValueSource(ints = {1, 2, 3})
            void each(int n) { assertEquals(3 * n, new Beta().thrice(n)); }
        }
    """.trimIndent()

    /** Three test classes, each in a test JVM of its own, with a committed change to Beta since the capture. */
    private fun capturedWithBetaChanged(dir: File) {
        build(
            dir,
            "build.gradle.kts" to minimalBuild.replace(
                "useJUnitPlatform()", "useJUnitPlatform()\n    forkEvery = 1\n    maxParallelForks = 2",
            ),
            oneClass, oneTest, secondClass, secondTest, repeatedTest,
        )
        committed(dir)
        runner(dir, "test").build()
        File(dir, "build/test-results").deleteRecursively()
        changeBeta(dir)
        commit(dir, "change beta")
    }

    private fun record(dir: File) =
        File(File(dir, ".gradle/yoriwake").listFiles()!!.single(File::isDirectory), AgentContract.DECISIONS_FILE)

    private fun rows(dir: File) = record(dir).readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun summaries(output: String) = output.lines().filter { "tests discovered" in it }

    @Test
    fun `the record and the summary cover every test JVM of the task`(@TempDir dir: File) {
        capturedWithBetaChanged(dir)

        val output = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build().output

        assertEquals(setOf("dev.sample.BetaTest", "dev.sample.RepeatedTest"), ranTests(dir), output)
        assertEquals(
            listOf("[yoriwake] :test of 3 tests discovered in 3 test JVMs: reaches-change=2 skipped=1"),
            summaries(output), output,
        )
        assertEquals(3, rows(dir).size, record(dir).readText())
        val notes = decisionNotes(dir)
        assertEquals("3", notes[AgentContract.ROWS_NOTE])
        assertEquals("3", notes[AgentContract.JVMS_NOTE])
        assertEquals("3", notes[AgentContract.WRITERS_NOTE])
        assertEquals(AgentContract.RUN_NARROWED, notes[AgentContract.OUTCOME_NOTE])
        assertFalse(AgentContract.PARTIAL_NOTE in notes, record(dir).readText())
        // A parameterised test is one row, and its result XML lists each invocation: only a plain test
        // has a finished outcome under the row's own id, which is what the selection record counts.
        val finished = record(dir).readLines().count { it.startsWith(AgentContract.RAN_LINE_PREFIX) }
        assertEquals(1, finished, record(dir).readText())
        assertContains(output, "${AgentContract.SELECTION_FILE} lists the $finished tests this run ran")
        val invocations = File(dir, "build/test-results/test").listFiles { f: File -> f.name.endsWith(".xml") }!!
            .sumOf { Regex("<testcase ").findAll(it.readText()).count() }
        assertEquals(4, invocations)
    }

    /** Asked of the task, not the console: Gradle may drop what a test JVM prints as it exits. */
    @Test
    fun `each test JVM is told that the build prints the summary`(@TempDir dir: File) {
        val told = "\ntasks.test { doLast { println(\"told=\" + (this as Test).systemProperties[\"${AgentContract.TALLY_BY_DECODE_PROPERTY}\"]) } }\n"
        build(dir, "build.gradle.kts" to minimalBuild + told, oneClass, oneTest)
        committed(dir)

        assertContains(runner(dir, "test").build().output, "told=true")
    }

    @Test
    fun `a selecting run that did no work leaves the record and prints no summary`(@TempDir dir: File) {
        capturedWithBetaChanged(dir)
        runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()
        val before = record(dir).readText()

        val again = runner(dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD").build()

        assertEquals(TaskOutcome.UP_TO_DATE, again.task(":test")?.outcome, again.output)
        assertEquals(emptyList(), summaries(again.output), again.output)
        assertEquals(before, record(dir).readText())
    }

    @Test
    fun `an always-run pattern one test JVM matched is not called unmatched for the others`(@TempDir dir: File) {
        capturedWithBetaChanged(dir)

        val output = runner(
            dir, "test", "-Pyoriwake.select", "-Pyoriwake.base=HEAD", "-Pyoriwake.alwaysRun=dev.sample.AlphaTest,dev.sample.Typoo*",
        ).build().output

        assertContains(ranTests(dir), "dev.sample.AlphaTest", output)
        assertEquals(1, output.lines().count { "always-run by configuration" in it }, output)
        val unmatched = output.lines().filter { "matched NO test" in it }
        assertEquals(1, unmatched.size, output)
        assertContains(unmatched.single(), "[dev.sample.Typoo*]")
    }
}
