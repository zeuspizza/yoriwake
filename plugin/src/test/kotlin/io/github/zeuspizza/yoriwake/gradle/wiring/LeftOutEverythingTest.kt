package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestResult
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LeftOutEverythingTest {

    private fun task(): TestTask {
        val project = ProjectBuilder.builder().build()
        project.plugins.apply("java")
        return project.tasks.named("test", TestTask::class.java).get()
    }

    private inline fun <reified T> answering(answers: Map<String, Any?>): T = T::class.java.cast(
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> answers.getValue(method.name) },
    )

    /** What the filter excludes once a suite ended in a task one of whose tests yoriwake left out. */
    private fun excludedAfter(mapDir: File, test: TestTask, tests: Long = 0, whole: Boolean = true, notice: Boolean = true): Set<String> {
        File(mapDir, "${AgentContract.DECISIONS_FILE}.1-1${AgentContract.DECISIONS_PART_SUFFIX}")
            .writeText("#!${AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE}\t1\n")
        val root = answering<TestDescriptor>(mapOf("getParent" to null))
        val suite = if (whole) root else answering(mapOf("getParent" to root))
        LeftOutEverything(test, mapDir, answersNotice = notice).afterSuite(suite, answering<TestResult>(mapOf("getTestCount" to tests)))
        return test.filter.excludePatterns.toSet()
    }

    @Test
    fun `only a whole run that ran no test is answered for`(@TempDir dir: File) {
        assertEquals(emptySet(), excludedAfter(dir, task(), tests = 1))
        assertEquals(emptySet(), excludedAfter(dir, task(), whole = false))

        val test = task()
        assertEquals(1, excludedAfter(dir, test).size)
        assertFalse(test.filter.isFailOnNoMatchingTests)

        LeftOutEverything.restoreFilter(test)
        assertEquals(emptySet(), test.filter.excludePatterns.toSet())
    }

    @Test
    fun `a run declined under Develocity is not answered for`(@TempDir dir: File) {
        val test = task()
        test.systemProperty(AgentContract.REFUSED_KIND_PROPERTY, DEVELOCITY_REFUSALS.first())

        assertEquals(emptySet(), excludedAfter(dir, test))
        assertTrue(test.filter.isFailOnNoMatchingTests)
    }

    @Test
    fun `a task with name patterns of its own gets no pattern, and no failure for want of a match`(@TempDir dir: File) {
        for (notice in listOf(true, false)) {
            val test = task()
            test.filter.includeTestsMatching("*AlphaTest")

            assertEquals(emptySet(), excludedAfter(dir, test, notice = notice))
            assertFalse(test.filter.isFailOnNoMatchingTests)
        }
    }

    @Test
    fun `a task without patterns is left alone where Gradle gives no notice`(@TempDir dir: File) {
        val test = task()

        assertEquals(emptySet(), excludedAfter(dir, test, notice = false))
        assertTrue(test.filter.isFailOnNoMatchingTests)
    }
}
