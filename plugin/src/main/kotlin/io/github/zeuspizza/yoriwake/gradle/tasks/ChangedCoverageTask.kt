package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverageRender
import io.github.zeuspizza.yoriwake.gradle.wiring.IsolatedCompanion
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.wiring.ProjectSettings
import io.github.zeuspizza.yoriwake.gradle.wiring.mapsHome
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.options.Option
import org.gradle.api.tasks.testing.Test

/**
 * `yoriwakeChangedCoverage`: which lines the pending change added that no recorded test executes, and
 * which recorded tests execute each class it touches. One task for the build, on the root project:
 * a test of any module may run a class of any other. It compiles what the test tasks run, and runs no
 * test. It fails the build only where a module sets `maxUncoveredChangedLines` and is over it.
 */
@UntrackedTask(because = "its answer depends on git and on the maps, which Gradle cannot fingerprint")
internal abstract class ChangedCoverageTask : DefaultTask() {

    /** A test task of the build; [mapDir] is null for one the plugin does not watch. */
    class Tests(val name: String, val path: String, val mapDir: File?, val classes: FileCollection)

    @get:Input
    @get:Optional
    @get:Option(option = "test-task", description = "Judges by the test tasks of this name or path only (repeatable)")
    abstract val testTasks: ListProperty<String>

    @get:Input
    @get:Optional
    @get:Option(option = "output-dir", description = "Writes the report here instead of the root project's build/reports/yoriwake")
    abstract val outputDir: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "reaching-cap", description = "Lists at most this many recorded tests per class and test task (default ${ChangedCoverage.REACHING_CAP})")
    abstract val reachingCap: Property<String>

    @get:Input
    @get:Optional
    abstract val base: Property<String>

    /** The trusted-map list's path as given: without one, any map is taken for what it says it is. */
    @get:Input
    @get:Optional
    abstract val trustedMaps: Property<String>

    @get:Internal
    lateinit var rootDir: File

    @get:Internal
    lateinit var defaultDir: File

    @get:Internal
    lateinit var modules: List<ChangedCoverage.Module>

    @get:Internal
    lateinit var tests: List<Tests>

    @get:Internal
    lateinit var buildDirs: List<String>

    @get:Internal
    lateinit var buildOutput: List<String>

    /** What the test tasks run: the classes of the change, compiled before this task by what builds them. */
    @get:Internal
    abstract val classpath: ConfigurableFileCollection

    @TaskAction
    fun report() {
        val cap = ChangedCoverage.capOf(reachingCap.orNull)
            ?: throw InvalidUserDataException("[yoriwake] --reaching-cap is '${reachingCap.get()}'; it must be a whole number, 1 or more.")
        val named = testTasks.orNull.orEmpty()
        val unknown = named.filter { name -> tests.none { it.name == name || it.path == name } }
        if (unknown.isNotEmpty()) {
            throw InvalidUserDataException("[yoriwake] --test-task ${unknown.joinToString(", ")}: the build has no such test task; it has ${tests.joinToString(", ") { it.path }}.")
        }
        val dir = outputDir.orNull?.let { File(it).let { given -> if (given.isAbsolute) given else File(rootDir, it) } } ?: defaultDir
        val trusted = trustedMaps.orNull?.let(::trustedList)
        val report = ChangedCoverageRender.run(dir, McpJar.bundledVersion(), logger::lifecycle, logger::warn) {
            val judging = tests.filter { named.isEmpty() || it.name in named || it.path in named }.filterNot { Audit.TaskFacts.noTestClasses(it.classes.files) }
            ChangedCoverage.Build(
                rootDir, base.orNull, modules, judging.map { ChangedCoverage.TestTask(it.path, it.mapDir) },
                TaskArtifacts(classpath.files, buildDirs), buildOutput, cap, chosen = named.isNotEmpty(), trusted = trusted,
            )
        } ?: return
        ChangedCoverageRender.failure(report)?.let { throw GradleException(it) }
    }

    /** Unreadable or malformed, it fails the build, as it does a selecting run: it is the caller's input. */
    private fun trustedList(path: String): Map<String, String> {
        val flag = "-P${Settings.TRUSTED_MAPS}=$path"
        val file = File(path).let { if (it.isAbsolute) it else File(rootDir, path) }
        val text = runCatching { file.readText() }.getOrElse { throw InvalidUserDataException("[yoriwake] $flag: $file cannot be read.") }
        return try {
            MapProvenance.parseTrustedList(text, flag)
        } catch (malformed: IllegalArgumentException) {
            throw InvalidUserDataException(malformed.message.orEmpty())
        }
    }

    private fun judgesBy(test: Test): Boolean = testTasks.orNull.orEmpty().let { it.isEmpty() || test.name in it || test.path in it }

    /** Takes in what the report needs of every project, once the whole build is wired. */
    private fun readBuild(project: Project) {
        val root = project.rootProject
        val facts = projectFacts(project, BuildMemo.of(project))
        val all = testsOf(root)
        val runAsTests = all.flatMapTo(HashSet()) { (_, test) -> test.testClassesDirs.files }
        val thresholds = root.allprojects.associate { it.path to threshold(it) }
        buildDirs = facts.buildDirs.values.toList()
        buildOutput = facts.buildOutput
        modules = facts.moduleDirs.map { (dir, path) ->
            val (testing, production) = facts.sourceSets[dir].orEmpty().partition { set -> set.classes.files.any { it in runAsTests } }
            ChangedCoverage.Module(
                path, dir, facts.buildDirs.getValue(path), production.flatMap { it.sourceDirs }.distinct(), testing.flatMap { it.sourceDirs }.distinct(),
                byLayout = dir in facts.unreported, threshold = thresholds[path],
            )
        }
        tests = all.map { (of, test) ->
            val watched = ExplainTask.queryNameFor(test.name) in of.tasks.names
            Tests(test.name, test.path, if (watched) MapLocation.forTask(of.mapsHome(), test.path) else null, test.testClassesDirs)
        }
    }

    internal companion object {
        const val NAME = "yoriwakeChangedCoverage"

        /** Registers the task on the root project of [project]'s build, once, from the first project the plugin wires. */
        fun register(project: Project) {
            val root = project.rootProject
            if (NAME in root.tasks.names) return
            val report = root.tasks.register(NAME, ChangedCoverageTask::class.java) { task ->
                task.group = "verification"
                task.description = "Reports the changed lines no recorded test executes, without running a test"
                Settings.of(root).base?.let(task.base::set)
                Settings.of(root).trustedMaps?.let(task.trustedMaps::set)
                task.rootDir = root.rootDir
                task.defaultDir = root.layout.buildDirectory.dir("reports/yoriwake").get().asFile
                // Asked as the task graph is built, once every project's test tasks are wired: a build that makes
                // each task as it is registered makes this one before that.
                val runtime = root.provider { testsOf(root).map { it.second }.filter { task.judgesBy(it) }.map { it.classpath } }
                task.classpath.from(runtime)
                task.dependsOn(runtime)
                task.mustRunAfter(root.provider {
                    testsOf(root).flatMap { (of, test) -> listOf(test) + listOf(DecodeTask.nameFor(test.name)).filter { it in of.tasks.names }.map { of.tasks.named(it) } }
                })
            }
            project.gradle.taskGraph.whenReady { graph -> if (graph.hasTask(root.absoluteProjectPath(NAME))) report.get().readBuild(project) }
        }

        private fun testsOf(root: Project): List<Pair<Project, Test>> = root.allprojects.flatMap { each ->
            each.tasks.withType(Test::class.java).filter { IsolatedCompanion.sourceOf(it.name) == it.name }.map { each to it }
        }

        /** The project's own `maxUncoveredChangedLines`, or the flag's; null for a project without the plugin, or without either. */
        private fun threshold(project: Project): Int? {
            val settings = Settings.of(project)
            // Another copy of the plugin has an extension of another class, whose values cannot be read here.
            val extension = project.extensions.findByName("yoriwake") as? YoriwakeExtension ?: return settings.maxUncoveredChangedLines
            return ProjectSettings.of(project, extension, settings)[SettingsCatalog.maxUncoveredChangedLines]
        }
    }
}
