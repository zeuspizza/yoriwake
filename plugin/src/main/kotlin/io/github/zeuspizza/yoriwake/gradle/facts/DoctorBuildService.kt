package io.github.zeuspizza.yoriwake.gradle.facts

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
        runCatching {
            val inside = git.run(listOf("rev-parse", "--is-inside-work-tree"))?.firstOrNull()
            if (inside != "true") return@runCatching Doctor.Git.NotACheckout
            val shallow = git.run(listOf("rev-parse", "--is-shallow-repository"))?.firstOrNull()?.toBooleanStrictOrNull()
            val explicit = parameters.explicitBase.orNull
            // The fallback the run uses when no base is named.
            val base = explicit?.let { ChangeDetection.Base(it, "-P${io.github.zeuspizza.yoriwake.gradle.Settings.BASE}") }
                ?: ChangeDetection.defaultBase(git)
            Doctor.Git.Checkout(shallow, base?.ref, base?.origin)
        }.getOrElse { Doctor.Git.Unreadable(it.toString()) }
    }

    val changeSet: ChangeSet by lazy {
        val base = (gitFacts as? Doctor.Git.Checkout)?.base
        ChangeSet(base, base?.let { runCatching { ChangeDetection.changedPaths(git, parameters.rootDir.get().asFile, it) }.getOrNull() })
    }

    val build: Doctor.Build by lazy {
        val root = parameters.rootDir.get().asFile
        Doctor.build(
            gradleVersion = parameters.gradleVersion.get(),
            gradleFloor = io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.MINIMUM_GRADLE,
            git = gitFacts,
            baseFlag = "-P${io.github.zeuspizza.yoriwake.gradle.Settings.BASE}",
            ci = ciFiles(root),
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

        fun register(project: Project, mapRoot: File): Provider<DoctorBuildService> =
            project.gradle.sharedServices.registerIfAbsent(NAME, DoctorBuildService::class.java) { spec ->
                spec.parameters.rootDir.set(project.rootDir)
                spec.parameters.mapRoot.set(mapRoot)
                spec.parameters.gradleVersion.set(project.gradle.gradleVersion)
                io.github.zeuspizza.yoriwake.gradle.Settings.of(project).base?.let(spec.parameters.explicitBase::set)
            }

        /** The CI configuration files at [root], and what each says about running the build and caching the map. */
        fun ciFiles(root: File): List<Doctor.CiFile>? = runCatching {
            val workflows = File(root, ".github/workflows").listFiles { f -> f.isFile && (f.extension == "yml" || f.extension == "yaml") }
                .orEmpty().sortedBy { it.name }.map { it to true }
            val others = listOf(".gitlab-ci.yml", "Jenkinsfile", "azure-pipelines.yml", ".circleci/config.yml")
                .map { File(root, it) }.filter(File::isFile).map { it to false }
            (workflows + others).map { (file, github) ->
                val text = file.readText()
                Doctor.CiFile(
                    path = file.relativeTo(root).invariantSeparatorsPath,
                    github = github,
                    runsBuild = Regex("gradlew|gradle ").containsMatchIn(text),
                    cachesMap = text.contains(".gradle/yoriwake") || text.contains("yoriwake-action"),
                )
            }
        }.getOrNull()
    }
}
