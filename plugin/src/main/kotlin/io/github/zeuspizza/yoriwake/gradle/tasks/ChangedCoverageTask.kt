package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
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
    class Tests(val name: String, val path: String, val mapDir: File?, val filtered: Boolean, val classes: FileCollection)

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
        val cap = reachingCap.orNull?.let { given ->
            given.toIntOrNull()?.takeIf { it >= 1 } ?: throw InvalidUserDataException("[yoriwake] --reaching-cap is '$given'; it must be a whole number, 1 or more.")
        } ?: ChangedCoverage.REACHING_CAP
        val named = testTasks.orNull.orEmpty()
        val unknown = named.filter { name -> tests.none { it.name == name || it.path == name } }
        if (unknown.isNotEmpty()) {
            throw InvalidUserDataException("[yoriwake] --test-task ${unknown.joinToString(", ")}: the build has no such test task; it has ${tests.joinToString(", ") { it.path }}.")
        }
        val dir = outputDir.orNull?.let { File(it).let { given -> if (given.isAbsolute) given else File(rootDir, it) } } ?: defaultDir
        val report = runCatching {
            ChangedCoverageRender.clear(dir)
            val judging = tests.filter { named.isEmpty() || it.name in named || it.path in named }.filterNot { Audit.TaskFacts.noTestClasses(it.classes.files) }
            ChangedCoverage.of(
                ChangedCoverage.Build(
                    rootDir, base.orNull, modules, judging.map { ChangedCoverage.TestTask(it.path, it.mapDir, it.filtered) },
                    TaskArtifacts(classpath.files, buildDirs), buildOutput, cap, chosen = named.isNotEmpty(),
                ),
            ).also { ChangedCoverageRender.write(dir, it, McpJar.bundledVersion()) }
        }.getOrElse { failure ->
            // A report that cannot be made is no reason to fail a build whose tests passed.
            logger.warn("[yoriwake] the changed coverage report could not be written: $failure")
            return
        }
        ChangedCoverageRender.console(report, dir).forEach { logger.lifecycle("[yoriwake] $it") }
        ChangedCoverageRender.failure(report)?.let { throw GradleException(it) }
    }

    internal companion object {
        const val NAME = "yoriwakeChangedCoverage"

        /** Registers the task on the root project of [project]'s build, once, from the first project the plugin wires. */
        fun register(project: Project) {
            val root = project.rootProject
            if (NAME in root.tasks.names) return
            root.tasks.register(NAME, ChangedCoverageTask::class.java) { task ->
                task.group = "verification"
                task.description = "Reports the changed lines no recorded test executes, without running a test"
                val all = root.allprojects.flatMap { each ->
                    each.tasks.withType(Test::class.java).filter { IsolatedCompanion.sourceOf(it.name) == it.name }.map { each to it }
                }
                val facts = projectFacts(project, BuildMemo.of(project))
                Settings.of(root).base?.let(task.base::set)
                task.rootDir = root.rootDir
                task.defaultDir = root.layout.buildDirectory.dir("reports/yoriwake").get().asFile
                task.buildDirs = facts.buildDirs.values.toList()
                task.buildOutput = facts.buildOutput
                val runAsTests = all.flatMapTo(HashSet()) { (_, test) -> test.testClassesDirs.files }
                val thresholds = root.allprojects.associate { it.path to threshold(it) }
                task.modules = facts.moduleDirs.map { (dir, path) ->
                    val sets = facts.sourceSets[dir].orEmpty()
                    val (testing, production) = sets.partition { set -> set.classes.files.any { it in runAsTests } }
                    ChangedCoverage.Module(
                        path, dir, facts.buildDirs.getValue(path), production.flatMap { it.sourceDirs }.distinct(), testing.flatMap { it.sourceDirs }.distinct(),
                        byLayout = dir in facts.unreported, threshold = thresholds[path],
                    )
                }
                task.tests = all.map { (of, test) ->
                    val watched = ExplainTask.queryNameFor(test.name) in of.tasks.names
                    Tests(
                        test.name, test.path, if (watched) MapLocation.forTask(of.mapsHome(), test.path) else null,
                        filtered = test.includes.isNotEmpty() || test.excludes.isNotEmpty(), classes = test.testClassesDirs,
                    )
                }
                task.classpath.from(root.provider { judgedBy(task, all.map { it.second }).map { it.classpath } })
                task.dependsOn(root.provider { judgedBy(task, all.map { it.second }).map { it.classpath } })
                all.forEach { (of, test) ->
                    task.mustRunAfter(test)
                    val decode = DecodeTask.nameFor(test.name)
                    if (decode in of.tasks.names) task.mustRunAfter(of.tasks.named(decode))
                }
            }
        }

        private fun judgedBy(task: ChangedCoverageTask, all: List<Test>): List<Test> {
            val named = task.testTasks.orNull.orEmpty()
            return all.filter { named.isEmpty() || it.name in named || it.path in named }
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
