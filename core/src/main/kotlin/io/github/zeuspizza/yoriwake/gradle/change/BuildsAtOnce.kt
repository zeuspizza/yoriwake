package io.github.zeuspizza.yoriwake.gradle.change

import java.io.File
import java.time.Duration

/**
 * Whether another build ran a test task while this one did. Both leave their decode the same files
 * beside the one map: the environment a recording started in, the test JVMs' records, the markers of
 * what the run did. Neither can tell its own from the other's, so what those files say counts only for
 * a build that ran the task alone, and a build whose task did not run reads none of them.
 *
 * Each build that finds another running marks both. Of two that start together, the one that lists
 * the files last sees the other's, as each writes its own first.
 */
internal object BuildsAtOnce {

    /**
     * Before the test task reads, writes or deletes any other file beside the map. But for Maven's change
     * set and run file, which each build names for itself, and the audit's facts of the task, which do not
     * depend on the run beside it.
     */
    fun begin(mapDir: File) {
        mapDir.mkdirs()
        ChangeSetFile.overlapped(mapDir).delete()
        // Made here, so that on a disk that fills up later a test JVM needs no more than a new name in it.
        ChangeSetFile.failures(mapDir).run { deleteRecursively(); mkdirs() }
        val own = ChangeSetFile.running(mapDir)
        own.writeText(BEGUN)
        // For a build that is killed: its machine may be a container, whose processes no other can look up.
        own.deleteOnExit()
        for (other in ChangeSetFile.othersRunning(mapDir)) {
            if (outlived(ChangeSetFile.running(mapDir, other), other)) continue
            ChangeSetFile.overlapped(mapDir).writeText(other)
            // Another user's file, or on Windows one its build is deleting: this build knows all the same.
            runCatching { ChangeSetFile.overlapped(mapDir, other).writeText(ChangeSetFile.process) }
        }
    }

    /** Whether this build's test task ran, and [end] has not been called since. */
    fun began(mapDir: File): Boolean = ChangeSetFile.running(mapDir).isFile

    /** The build that ran the test task while this one did, or null when none has so far. */
    fun other(mapDir: File): String? =
        ChangeSetFile.overlapped(mapDir).takeIf(File::exists)?.let { runCatching { it.readText() }.getOrDefault("unknown") }

    /**
     * The build, this process's own included, that runs the test task of [mapDir] now, or was stopped before
     * its decode, or null. Only asks: another build's files beside a map are not touched.
     */
    fun runningIn(mapDir: File): String? =
        ChangeSetFile.process.takeIf { began(mapDir) }
            ?: ChangeSetFile.othersRunning(mapDir).firstOrNull { !outlived(ChangeSetFile.running(mapDir, it), it) }

    /**
     * Told as this build's test JVMs end. What they saw fail is in files another build may clear, so
     * this build says for itself whether all of them [passed]; null where the build tool cannot tell.
     */
    fun ended(mapDir: File, passed: Boolean?) = say(mapDir) { said ->
        when {
            passed == false || said == FAILED -> FAILED
            passed == null || said == UNTOLD -> UNTOLD
            else -> PASSED
        }
    }

    /** More test JVMs of this build's run follow those that ended. */
    fun goesOn(mapDir: File) = say(mapDir) { said -> if (said == PASSED) BEGUN else said }

    /** Never fails the build: a run that said nothing counts as one that did not pass. */
    private fun say(mapDir: File, next: (String) -> String) {
        val own = ChangeSetFile.running(mapDir)
        if (own.isFile) runCatching { own.writeText(next(own.readText())) }
    }

    /** Whether every test JVM of this build ended without a failure; false where nobody said so. */
    fun passed(mapDir: File): Boolean = said(mapDir) == PASSED

    /** Whether a test JVM of this build ended with a failure. */
    fun failed(mapDir: File): Boolean = said(mapDir) == FAILED

    /** Whether no test JVM of this build ended: none started, or the build stopped them. */
    fun noneEnded(mapDir: File): Boolean = said(mapDir) == BEGUN

    private fun said(mapDir: File): String? = runCatching { ChangeSetFile.running(mapDir).readText() }.getOrNull()

    /** After the decode's last read or write beside the map, or where the build ends without one. */
    fun end(mapDir: File) {
        ChangeSetFile.running(mapDir).delete()
        ChangeSetFile.overlapped(mapDir).delete()
        ChangeSetFile.failures(mapDir).deleteRecursively()
    }

    private const val BEGUN = "begun"
    private const val PASSED = "passed"
    private const val FAILED = "failed"
    private const val UNTOLD = "untold"

    /** Whether [other] runs where this build cannot ask if it still does. */
    fun isElsewhere(other: String): Boolean = other != ChangeSetFile.idOf(other.substringAfterLast('-').toLongOrNull() ?: -1)

    /** Whether [file] is of a process that ended, and whose number another one of this machine now has. */
    private fun outlived(file: File, process: String): Boolean {
        if (isElsewhere(process)) return false
        val pid = process.substringAfterLast('-').toLong()
        val started = ProcessHandle.of(pid).flatMap { it.info().startInstant() }.orElse(null) ?: return false
        // A clock set right while the process ran moves the start it reports.
        return started.minus(Duration.ofHours(1)).toEpochMilli() > file.lastModified()
    }
}
