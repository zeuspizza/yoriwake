package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.DecisionParts
import java.io.File
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult

/**
 * Tells Gradle 8 that a test task ran no test because yoriwake left its tests out.
 *
 * Gradle 8 announces that a test task without a filter that runs no test will fail in Gradle 9, and
 * `--warning-mode=fail` fails the build on it. Yoriwake filters inside the test JVM, where Gradle
 * does not see it. Gradle looks at the task's filter after the last test JVM ended and after this
 * listener, so a pattern added here makes the task count as filtered and leaves out no test.
 *
 * The notice stays where yoriwake left out nothing. A task with name patterns of its own is not
 * touched: Gradle gives it no notice, and fails it when they match no test, which a mistyped one must.
 */
internal class LeftOutEverything(private val test: Test, private val mapDir: File) : TestListener {

    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        if (suite.parent != null || result.testCount > 0 || declinedUnderDevelocity(test)) return
        if (!TestPatterns.of(test.filter).isEmpty() || !DecisionParts.leftOutATest(mapDir)) return
        // Or Gradle fails the task because the added pattern matches no test.
        test.filter.isFailOnNoMatchingTests = false
        test.filter.excludeTestsMatching(LEFT_OUT_BY_YORIWAKE)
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
