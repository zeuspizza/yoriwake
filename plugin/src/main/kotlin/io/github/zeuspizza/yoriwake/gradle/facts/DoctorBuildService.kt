package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.buildLines
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.logging.Logger
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The doctor's build-level answers (Gradle, git and the base, CI, the cache), worked out once per
 * build and printed once, however many `yoriwakeDoctor<Task>` tasks run, whichever project applies
 * the plugin.
 */
internal abstract class DoctorBuildService : BuildService<DoctorBuildService.Params> {

    interface Params : BuildServiceParameters {
        val rootDir: DirectoryProperty
        val mapRoot: DirectoryProperty
        val gradleVersion: Property<String>
        val explicitBase: Property<String>
    }

    /** The base a selecting run diffs against and the paths changed since, for each task's forcing paths. */
    class ChangeSet(val base: String?, val changed: List<String>?)

    private val printed = AtomicBoolean(false)

    private val git by lazy { ChangeDetection.directRunner(parameters.rootDir.get().asFile) }

    private val gitFacts: Doctor.Git by lazy {
        Doctor.git(git, parameters.explicitBase.orNull?.let { ChangeDetection.Base(it, "-P${Settings.BASE}") })
    }

    val changeSet: ChangeSet by lazy {
        val base = (gitFacts as? Doctor.Git.Checkout)?.base
        ChangeSet(base, base?.let { runCatching { ChangeDetection.changedPaths(git, parameters.rootDir.get().asFile, it) }.getOrNull() })
    }

    val build: Doctor.Build by lazy {
        val root = parameters.rootDir.get().asFile
        Doctor.build(
            host = Doctor.Host.GRADLE,
            version = parameters.gradleVersion.get(),
            floor = YoriwakePlugin.MINIMUM_GRADLE,
            git = gitFacts,
            ci = Doctor.ciFiles(root, Doctor.Host.GRADLE),
            mapRoot = parameters.mapRoot.get().asFile,
        )
    }

    /** Prints the build section the first time any task asks; later calls print nothing. */
    fun printOnce(logger: Logger) {
        if (printed.compareAndSet(false, true)) {
            Doctor.buildLines(build).forEach { logger.lifecycle("[yoriwake] $it") }
        }
    }

    companion object {
        private const val NAME = "yoriwakeDoctorBuild"

        /**
         * One per build, or one per copy of the plugin when the build loads it through several
         * classloaders (a project applying its own beside the init script's): the name is then
         * registered against another class, and this copy keeps a service of its own.
         */
        fun register(project: Project, mapRoot: File): Provider<DoctorBuildService> =
            runCatching { register(project, mapRoot, NAME) }.getOrElse {
                register(project, mapRoot, NAME + "-" + Integer.toHexString(System.identityHashCode(DoctorBuildService::class.java)))
            }

        private fun register(project: Project, mapRoot: File, name: String): Provider<DoctorBuildService> =
            project.gradle.sharedServices.registerIfAbsent(name, DoctorBuildService::class.java) { spec ->
                spec.parameters.rootDir.set(project.rootDir)
                spec.parameters.mapRoot.set(mapRoot)
                spec.parameters.gradleVersion.set(project.gradle.gradleVersion)
                Settings.of(project).base?.let(spec.parameters.explicitBase::set)
            }
    }
}
