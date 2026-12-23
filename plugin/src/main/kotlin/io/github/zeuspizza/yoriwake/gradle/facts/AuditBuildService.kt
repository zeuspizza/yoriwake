package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.report.AuditConsole
import org.gradle.api.Project
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * What the build's `yoriwakeAudit<Task>` tasks share: which explanations were printed already, and
 * the answer for the whole build, printed once: by the last audit, or as the build ends where a
 * failure kept some from running.
 */
internal abstract class AuditBuildService : BuildService<BuildServiceParameters.None>, AutoCloseable {

    val console = AuditConsole()

    private var done = 0
    private var answer: (() -> List<String>)? = null

    /** Counts one audit done, and prints [answer] when it was the last of [all]. */
    @Synchronized
    fun done(all: Int, answer: () -> List<String>) {
        this.answer = answer
        if (++done >= all) print()
    }

    @Synchronized
    override fun close() = print()

    private fun print() {
        val lines = answer ?: return
        answer = null
        lines().forEach { Logging.getLogger(AuditBuildService::class.java).lifecycle("[yoriwake]   $it") }
    }

    companion object {
        private const val NAME = "yoriwakeAuditBuild"

        /** One per build and per copy of the plugin in it: another copy's service is of another class. */
        fun register(project: Project): Provider<AuditBuildService> =
            project.gradle.sharedServices.registerIfAbsent(
                NAME + "-" + Integer.toHexString(System.identityHashCode(AuditBuildService::class.java)), AuditBuildService::class.java,
            ) {}
    }
}
