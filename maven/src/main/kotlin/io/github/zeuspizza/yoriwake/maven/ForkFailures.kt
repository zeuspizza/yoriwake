package io.github.zeuspizza.yoriwake.maven

import java.io.File

/**
 * Whether Surefire or Failsafe reports more than tests that failed: a forked JVM that could not start,
 * crashed or was killed at a time limit. One that ended before the agent started in it leaves nothing
 * else to find. In doubt it does.
 */
internal object ForkFailures {

    /**
     * How Surefire words a failure of tests, one over flakes, and one of tests that ended in errors alone,
     * for which it only names its reports; every other names the fork or the run.
     */
    private val OF_TESTS = Regex("""\s*(There are test failures\.|There (is|are) \d+ flakes? |See \S.* for the individual test results)""")

    private const val GOALS = "org.apache.maven.plugin.Mojo"
    private const val FAILURE = GOALS + "FailureException"

    /**
     * Whether [failure], the goal's, is more than failing tests. Surefire fails over those with a
     * `MojoFailureException` that has no cause; a fork's end is its cause, or another exception.
     */
    fun ofSurefire(failure: Throwable?): Boolean {
        val ofGoal = generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }.take(DEPTH)
            .firstOrNull { it.javaClass.name.startsWith(GOALS) } ?: return true
        return isMoreThanTests(ofGoal.javaClass.name, ofGoal.cause != null, ofGoal.message.orEmpty())
    }

    /** Whether Surefire would only log that it killed a test JVM at its time limit; each is null when not set. */
    fun hidesATimeout(ignores: String?, limit: String?): Boolean =
        ignores.isSet { it.equals("true", ignoreCase = true) } && limit.isSet { (it.toIntOrNull() ?: 0) > 0 }

    /**
     * Whether an execution whose goal succeeded saw no test fail: Failsafe leaves a failure to `verify`,
     * and Surefire, told to ignore failures ([ignores]), only logs it.
     */
    fun successMeansPassed(failsafe: Boolean, ignores: String?): Boolean =
        !failsafe && !ignores.isSet { !it.equals("false", ignoreCase = true) && it.isNotEmpty() }

    /** Whether a build passes over failing tests: `testFailureIgnore` as [written], null where nobody sets it. */
    fun ignores(written: String?): Boolean = !successMeansPassed(failsafe = false, written)

    /** One that names a value nobody resolved here counts as set. */
    private fun String?.isSet(set: (String) -> Boolean) = this?.trim()?.let { "\${" in it || set(it) } == true

    /** By name, as a unit test has no Maven on its class path. */
    fun isMoreThanTests(type: String, hasCause: Boolean, message: String): Boolean =
        type != FAILURE || hasCause || !OF_TESTS.matchesAt(message, 0)

    /**
     * Whether [summary], which `verify` fails the build by, holds a fork's failure: `integration-test`
     * passes over one. Failsafe writes none where no test ran; one older than [since] is not this
     * run's, and then only a failing [report] speaks against it.
     */
    fun ofFailsafe(summary: File, since: Long, report: (Long) -> Boolean): Boolean {
        if (!summary.isFile || summary.lastModified() < since) return report(since)
        val text = runCatching { summary.readText() }.getOrNull() ?: return true
        if ("</failsafe-summary>" !in text || TIMED_OUT.containsMatchIn(text)) return true
        return MESSAGE.find(text)?.let { it.groupValues[1].isNotBlank() } ?: false
    }

    private val TIMED_OUT = Regex("""<failsafe-summary[^>]*\stimeout="true"""")

    private val MESSAGE = Regex("""<failureMessage(?:\s[^>]*[^/>]|\s*)>(.*?)</failureMessage>""", RegexOption.DOT_MATCHES_ALL)

    private const val DEPTH = 20
}
