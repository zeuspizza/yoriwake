package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File

/**
 * Makes what a run noted of [KeptSources] in [mapDir] the note once Gradle starts its tests. An action of the build's may
 * fail before that: Gradle then keeps the result of the run before, and that result needs the note it was made with.
 *
 * Where it [counts], as under `secondEditStrict`, every source of the note counts once a test or a class of the run
 * starts. Whatever it runs for, it may read a source that nothing links it to, so the next edit of one must run the
 * task again. A skipped test counts: its conditions ran.
 */
internal class CountsSourcesOnStart(private val mapDir: File, private val counts: Boolean) : TestListener {

    private var begun = false
    private var counted = false

    override fun beforeSuite(suite: TestDescriptor) {
        // The run itself is the one suite without a parent.
        if (suite.parent == null) begin() else if (RefusedStore.workerOf(suite) == null) count()
    }

    override fun beforeTest(testDescriptor: TestDescriptor) = count()
    override fun afterSuite(suite: TestDescriptor, result: TestResult) = Unit
    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit

    /** Once: a task may start its tests in more than one go. */
    @Synchronized
    private fun begin() {
        if (!begun) KeptSources.begin(mapDir)
        begun = true
    }

    /** At the start, not after the run: one that fails or is stopped has counted too. */
    @Synchronized
    private fun count() {
        if (counts && !counted) KeptSources.keepAll(mapDir, begun = true)
        counted = true
    }
}
