package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters

/**
 * The test tasks this build began, for [BuildsAtOnce]. A service, because Gradle closes it as the
 * build ends: a build cancelled before a decode ends in a daemon that lives on, and every other
 * build would take its test task for one still running.
 */
internal abstract class RunningTasks : BuildService<BuildServiceParameters.None>, AutoCloseable {

    private val begun: MutableSet<File> = ConcurrentHashMap.newKeySet()

    fun begin(mapDir: File) {
        begun += mapDir
        BuildsAtOnce.begin(mapDir)
    }

    override fun close() = begun.forEach(BuildsAtOnce::end)

    companion object {

        /** One per build and copy of the plugin, as [IsolatedArguments.of]. Its decode uses it too, or Gradle may close it before. */
        fun of(project: Project): Provider<RunningTasks> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeRunningTasks-" + Integer.toHexString(System.identityHashCode(RunningTasks::class.java)),
            RunningTasks::class.java,
        ) {}
    }
}
