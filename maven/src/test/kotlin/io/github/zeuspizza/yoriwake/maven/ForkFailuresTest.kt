package io.github.zeuspizza.yoriwake.maven

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a Surefire goal's failure and a Failsafe summary say of the forks, apart from the tests that failed. */
class ForkFailuresTest {

    private val dumps = "\n\nSee /x/surefire-reports for the individual test results.\n"

    private val failure = "org.apache.maven.plugin.MojoFailureException"

    private fun ofGoal(message: String, type: String = failure, fork: Boolean = false) = ForkFailures.isMoreThanTests(type, fork, message)

    @Test
    fun `a goal that failed over tests or flakes alone is no more than that`() {
        assertFalse(ofGoal("There are test failures.$dumps"))
        // Tests that ended in errors alone, as over any exception that is no failed assertion.
        assertFalse(ofGoal(dumps))
        assertFalse(ofGoal("There is 1 flake and failOnFlakeCount is set to 1.$dumps"))
        assertFalse(ofGoal("There are test failures.\nThere are 2 flakes and failOnFlakeCount is set to 1.$dumps"))
    }

    @Test
    fun `a goal that failed over its fork is more than failing tests, however many failed beside it`() {
        assertTrue(ofGoal("There are test failures.$dumps", "org.apache.maven.plugin.MojoExecutionException", fork = true))
        assertTrue(ofGoal("There are test failures.$dumps", fork = true))
        assertTrue(ofGoal("There was a timeout in the fork$dumps"))
        assertTrue(ofGoal(dumps, fork = true))
        assertTrue(ForkFailures.ofSurefire(IllegalStateException("something else")))
        assertTrue(ForkFailures.ofSurefire(null))
    }

    @Test
    fun `a time limit is hidden only where failures are ignored, and a value that does not resolve counts as set`() {
        assertTrue(ForkFailures.hidesATimeout("True", "30"))
        assertTrue(ForkFailures.hidesATimeout("true", "\${some.limit}"))
        assertFalse(ForkFailures.hidesATimeout("true", null))
        assertFalse(ForkFailures.hidesATimeout("true", "0"))
        assertFalse(ForkFailures.hidesATimeout(null, "30"))
        assertFalse(ForkFailures.hidesATimeout("false", "30"))
    }

    @Test
    fun `a goal that succeeds says its tests passed only where it would have failed over one`() {
        assertTrue(ForkFailures.successMeansPassed(failsafe = false, ignores = null))
        assertTrue(ForkFailures.successMeansPassed(failsafe = false, ignores = "false"))
        assertFalse(ForkFailures.successMeansPassed(failsafe = false, ignores = "true"))
        assertFalse(ForkFailures.successMeansPassed(failsafe = false, ignores = "\${some.switch}"))
        assertFalse(ForkFailures.successMeansPassed(failsafe = true, ignores = null))
    }

    @TempDir
    lateinit var dir: File

    private fun summary(message: String, timeout: Boolean = false) = File(dir, "failsafe-summary.xml").apply {
        writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <failsafe-summary xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" result="255" timeout="$timeout">
                <completed>2</completed>
                <errors>1</errors>
                $message
            </failsafe-summary>
            """.trimIndent(),
        )
    }

    private val nil = """<failureMessage xsi:nil="true" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"/>"""

    private fun ofSummary(summary: File, since: Long = 0, reported: Boolean = false) = ForkFailures.ofFailsafe(summary, since) { reported }

    @Test
    fun `a summary that counts failing tests alone is no more than that`() {
        assertFalse(ofSummary(summary(nil), reported = true))
        assertFalse(ofSummary(summary("<failureMessage></failureMessage>")))
    }

    @Test
    fun `a summary that names a fork's end is more than failing tests, though the goal passed`() {
        assertTrue(ofSummary(summary("<failureMessage>ExecutionException The forked VM terminated\nwithout saying goodbye</failureMessage>")))
        assertTrue(ofSummary(summary(nil, timeout = true)))
    }

    @Test
    fun `without a whole summary of this run a failing report leaves the doubt`() {
        val old = summary(nil).apply { setLastModified(1_000_000) }
        assertTrue(ofSummary(old, since = 2_000_000, reported = true))
        assertFalse(ofSummary(old, since = 2_000_000, reported = false), "Failsafe writes none where no test ran")
        assertTrue(ofSummary(File(dir, "none.xml"), reported = true))
        assertTrue(ofSummary(File(dir, "cut.xml").apply { writeText("<failsafe-summary result=\"255\">") }))
    }
}
