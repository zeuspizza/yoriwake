package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.DecisionParts
import java.io.File
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult

/**
 * Tells Gradle that a test task ran no test because yoriwake left its tests out.
 *
 * Yoriwake filters inside the test JVM, where Gradle does not see it. Gradle fails a task with name
 * patterns of its own that ran no test ("No tests found for given includes"). For one without, Gradle 8
 * announces that it will fail in Gradle 9, and `--warning-mode=fail` fails the build on that notice;
 * [answersNotice] says this Gradle does. Gradle looks at the task's filter after the last test JVM
 * ended and after this listener, so what is set here leaves out no test.
 *
 * Only where a test JVM noted that yoriwake left out a test the build's own filters let through. A
 * mistyped pattern lets none through and fails, and a task that holds no test keeps the notice.
 */
internal class LeftOutEverything(
    private val test: Test,
    private val mapDir: File,
    private val answersNotice: Boolean,
) : TestListener {

    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        if (suite.parent != null || result.testCount > 0 || declinedUnderDevelocity(test)) return
        if (!DecisionParts.leftOutOfTheBuild(mapDir)) return
        val unfiltered = TestPatterns.of(test.filter).isEmpty()
        if (unfiltered && !answersNotice) return
        test.filter.isFailOnNoMatchingTests = false
        // A pattern of any kind: Gradle 8 gives a task with one no notice.
        if (unfiltered) test.filter.excludeTestsMatching(LEFT_OUT_BY_YORIWAKE)
    }

    override fun beforeSuite(suite: TestDescriptor) {}
    override fun beforeTest(testDescriptor: TestDescriptor) {}
    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}

    companion object {
        /** Matches no test: only whether the task has a pattern counts by then. */
        private const val LEFT_OUT_BY_YORIWAKE = "yoriwake.left.out.every.test"

        /**
         * Takes the pattern out again, or the decode takes the run for one filtered by hand. The build
         * script's own `doLast` runs before this and sees it.
         */
        fun restoreFilter(test: Test) {
            val patterns = test.filter.excludePatterns
            if (LEFT_OUT_BY_YORIWAKE in patterns) {
                test.filter.setExcludePatterns(*(patterns - LEFT_OUT_BY_YORIWAKE).toTypedArray())
            }
        }
    }
}
