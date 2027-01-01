package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.NO_SETTINGS_TABLE
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTableBoard
import io.github.zeuspizza.yoriwake.gradle.report.addTo
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.wiring.mapsHome
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.configuration.BuildFeatures
import org.gradle.api.logging.Logging
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.io.File
import javax.inject.Inject

/**
 * Collects the test tasks of a build that recorded, or that the doctor looked at, and prints once, as
 * the build ends, what each setting would change on it. A service, because the table is over every
 * task and each build starts anew, one that reuses a configuration included. Every copy of the plugin
 * in the build has its own; the last to close prints for all ([SettingsTableBoard]).
 */
internal abstract class SettingsTableService : BuildService<SettingsTableService.Params>, AutoCloseable {

    interface Params : BuildServiceParameters {
        val mapRoot: DirectoryProperty

        /** Where the build's CI configuration is. */
        val rootDir: DirectoryProperty

        /** How many tasks the build may run at once. */
        val atOnce: Property<Int>

        /** Whether another build includes this one, so that its commands are not the ones typed. */
        val included: Property<Boolean>
    }

    private val mapRoot get() = parameters.mapRoot.get().asFile

    /** Where this build's tasks note what they did. */
    val board: SettingsTableBoard = SettingsTableBoard.join(mapRoot)

    /** Prints the table of a trial's first recording now, since the trial's verdict comes last. */
    fun printForTrial() {
        val noted = board.noted()
        board.printed()
        say(afterRecording(noted, SettingsTable.Where.TRIAL))
    }

    override fun close() {
        try {
            board.leave(::print)
        } catch (_: Throwable) {
            // A report: whatever stopped it, the build's result stands.
        }
    }

    private fun print(noted: SettingsTableBoard.Noted) {
        // A replayed build's output is its log, which nobody asks for a recommendation.
        if (noted.printed || System.getProperty(REPLAYED) != null) return
        val where = if (parameters.included.getOrElse(false)) SettingsTable.Where.INCLUDED_BUILD else SettingsTable.Where.HERE
        val first = afterRecording(noted, where)
        say(first)
        if (noted.looked.isEmpty() || noted.measured) return
        val doctors = try {
            val table = SettingsTable.of(noted.looked, Doctor.Host.GRADLE, atOnce) ?: return
            if (noted.aggregated) runCatching { SettingsTable.addTo(File(mapRoot, Doctor.DOCTOR_FILE), table) }
            SettingsTable.lines(table, recording = false, where, Doctor.ciFiles(parameters.rootDir.get().asFile, Doctor.Host.GRADLE))
        } catch (_: Throwable) {
            listOf(NO_SETTINGS_TABLE)
        }
        if (first.isEmpty()) say(doctors)
    }

    private val atOnce get() = parameters.atOnce.getOrElse(1)

    private fun afterRecording(noted: SettingsTableBoard.Noted, where: SettingsTable.Where) =
        SettingsTable.afterRecording(noted.recorded, noted.without, Doctor.Host.GRADLE, atOnce, where)

    private fun say(lines: List<String>) = lines.forEach { LOG.lifecycle("[yoriwake] $it") }

    companion object {
        private val LOG = Logging.getLogger(SettingsTableService::class.java)

        /** Set in every build a replay runs. */
        private const val REPLAYED = "yoriwake.replay.pluginVersions"

        /** Whether this is a build of a replay's, which reads the maps where it told the build to keep them. */
        fun isReplayed(project: Project): Boolean = project.providers.systemProperty(REPLAYED).isPresent

        /** What Gradle injects only into an object it creates. */
        internal abstract class Features @Inject constructor(val features: BuildFeatures)

        /** One per build and copy of the plugin, as [io.github.zeuspizza.yoriwake.gradle.wiring.AdvisedOnce.of]. */
        fun of(project: Project): Provider<SettingsTableService> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeSettingsTable-" + Integer.toHexString(System.identityHashCode(SettingsTableService::class.java)),
            SettingsTableService::class.java,
        ) { spec ->
            val start = project.gradle.startParameter
            // The configuration cache runs the tasks of one project side by side too.
            val cached = project.objects.newInstance(Features::class.java).features.configurationCache.requested.getOrElse(false)
            spec.parameters.mapRoot.set(File(project.mapsHome(), AgentContract.MAP_ROOT_DIR))
            spec.parameters.rootDir.set(project.rootDir)
            spec.parameters.included.set(project.gradle.parent != null)
            spec.parameters.atOnce.set(if (start.isParallelProjectExecutionEnabled || cached) start.maxWorkerCount else 1)
        }
    }
}
