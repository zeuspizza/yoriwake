package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import io.github.zeuspizza.yoriwake.gradle.change.CaptureStart
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import java.io.File

// The files a test run leaves its decode, beside the map: what the run saw where it started, and
// what it did. Written by the host's wiring before and while the tests run, read by the decode.

/** The start reading of HEAD and its reflogs; see [CaptureStart]. */
internal fun pendingHead(mapDir: File) = File(mapDir, CaptureStart.PENDING_FILE)

/**
 * The stat tokens of the tracked paths where the capture started, shared by the build's maps; see
 * [WorkingTree.startStats].
 */
internal fun pendingStats(mapDir: File) = File(mapDir.parentFile.parentFile, WorkingTree.STATS_PENDING_FILE)

/** The classpath files where the capture started; see [ClasspathFiles]. */
internal fun pendingClasspathFiles(mapDir: File) = File(mapDir, CoverageDecoder.RESOURCE_DIGESTS_FILE + ".pending")

/** The tree where the capture started, shared by the build's maps; see [WorkingTree.startSnapshot]. */
internal fun pendingSnapshot(mapDir: File) = File(mapDir.parentFile.parentFile, WorkingTree.SNAPSHOT_PENDING_FILE)

/**
 * Written when the test task actually executes. A finalizer also runs for UP-TO-DATE,
 * FROM-CACHE or SKIPPED tasks, and `test.didWork` cannot be configuration-cached.
 */
// Beside the records, not inside: the record writer refuses a non-empty directory.
internal fun ranMarker(recordsDir: File) = File(recordsDir.parentFile, "ran.marker")

/** There while a budgeted recording's isolated JVMs run, and after a failure of theirs. In `raw/`, so no later run finds it. */
internal fun isolatedRunMarker(recordsDir: File) = File(recordsDir, "isolated-run.pending")

/** Written as Gradle reports a failure of no test, of the run or of a test process. In `raw/`, as above. */
internal fun failureOfNoTestMarker(recordsDir: File) = File(recordsDir, "failure-of-no-test.marker")

/**
 * Written by a run declined over in-JVM parallelism, so the decode finalizer can tell "captured
 * nothing on purpose" from "the listener never loaded".
 */
internal fun parallelRefusalMarker(recordsDir: File) = File(recordsDir.parentFile, "parallel-refused.marker")

/**
 * Written by a run declined under Develocity, so the decode finalizer can tell "captured nothing on
 * purpose" from "the listener never loaded".
 */
internal fun develocityRefusalMarker(recordsDir: File) = File(recordsDir.parentFile, "develocity-declined.marker")

/**
 * Written by a declined run that left a map recorded in isolation alone, so the decode finalizer can
 * tell "captured nothing on purpose" from "the listener never loaded". Holds the reason.
 */
internal fun declinedLeftAloneMarker(recordsDir: File) = File(recordsDir.parentFile, "declined-left-alone.marker")

/**
 * Written by a run that executed the whole suite and captured it, read by the decode finalizer:
 * the map's age may only advance when its records describe every test.
 */
internal fun fullRunMarker(recordsDir: File) = File(recordsDir.parentFile, "full-run.marker")

/**
 * Written by a run whose filter, read as the task executed, keeps it from dating the map; holds the
 * reason. Read by the decode finalizer over its own inputs, which may predate the filter.
 */
internal fun undatedRunMarker(recordsDir: File) = File(recordsDir.parentFile, "undated-run.marker")

/**
 * Written as the test task executes when something narrows this one run beside the build's own
 * definition of the task, such as `--tests`; holds what. Beside the undated marker, and not told by
 * it: that one names `--fail-fast` first, and a build script's filter off the JUnit Platform too.
 */
internal fun runFilterMarker(recordsDir: File) = File(recordsDir.parentFile, "run-filter.marker")

/**
 * Deletes the test JVM's arguments, as they are and so with any password among them, that a budgeted
 * recording of releases 0.7.0 to 0.11.0 left in the map's directory when the build was killed.
 */
internal fun deleteLeftHandOff(mapDir: File) {
    // The second is the first as it was being written.
    listOf("isolated-pick.jvm-args", "isolated-pick.jvm-args.tmp").forEach { File(mapDir, it).delete() }
}

/**
 * The test task's wall time, in seconds, from its first test suite's start to its end, written as
 * the run ends; the decode records it beside the map ([IsolatedPick.recordWall]) and removes it.
 */
internal fun testWallMarker(mapDir: File) = File(mapDir, "test-wall.pending")
