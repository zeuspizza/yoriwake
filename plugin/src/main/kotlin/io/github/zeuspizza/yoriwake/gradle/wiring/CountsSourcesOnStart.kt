package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File

/**
 * Has a run write its note of [KeptSources] as Gradle starts it, and counts every source of the note once a test or a class of the run starts. Whatever it runs for, it
 * may read a source that nothing links it to, so the next edit of one must run the task again. A skipped test counts:
 * its conditions ran.
 *
 * A run an action stops before that leaves the note of the one before it, whose result Gradle then keeps too.
 */
internal class CountsSourcesOnStart(private val mapDir: File) : TestListener {

    private var note: (() -> Unit)? = null
    private var counted = false

    /** Has [write] called as the run starts, in place of an earlier one. */
    @Synchronized
    fun atStart(write: () -> Unit) {
        note = write
    }

    override fun beforeSuite(suite: TestDescriptor) {
        // The run itself is the one suite without a parent.
        if (suite.parent == null) start() else if (RefusedStore.workerOf(suite) == null) count()
    }

    /** Once: a task may start its tests in more than one go. */
    @Synchronized
    private fun start() {
        note?.invoke()
        note = null
    }

    override fun beforeTest(testDescriptor: TestDescriptor) = count()
    override fun afterSuite(suite: TestDescriptor, result: TestResult) = Unit
    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) = Unit

    /** At the start, not after the run: one that fails or is stopped has counted too. */
    @Synchronized
    private fun count() {
        if (!counted) KeptSources.keepAll(mapDir)
        counted = true
    }
}
