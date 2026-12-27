package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.wiring.DevelocityDetection
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.wiring.UnwatchedTests
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.options.Option
import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.Test

/**
 * `yoriwakeQuery`: which tests a selecting run of the pending change would run, and why, for every
 * test task of the project, without running a test. One task per project rather than per test
 * task, so `./gradlew yoriwakeQuery --file x` reaches every project's test tasks without its caller
 * knowing their names. Each test task's `yoriwakeQuery<Task>` does the work and writes `query.json`.
 */
@UntrackedTask(because = "its answer depends on git and on the map, which Gradle cannot fingerprint")
internal abstract class QueryTask : DefaultTask() {

    @get:Input
    @get:Optional
    @get:Option(option = "file", description = "A path that joins the change, root-relative or absolute (repeatable)")
    abstract val files: ListProperty<String>

    @get:Input
    @get:Optional
    @get:Option(option = "class", description = "A class whose source file joins the change (repeatable)")
    abstract val classes: ListProperty<String>

    @get:Input
    @get:Optional
    @get:Option(option = "patch", description = "A unified diff whose files join the change")
    abstract val patch: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "test-task", description = "Answers for test tasks of this name only")
    abstract val testTask: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "output-dir", description = "Writes each answer and a project file here instead of beside the map")
    abstract val outputDir: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "limit", description = "Lists at most this many tests per task, and says it cut the list")
    abstract val limit: Property<String>

    @get:Input
    @get:Optional
    @get:Option(
        option = "variants",
        description = "Also decides these settings, comma-separated, each a +-joined set of optimistic, " +
            "narrowDependencies, narrowLineOnlyChanges, narrowPlainRunners, testWrittenPathsUnread and looseSourcesUnread, or default",
    )
    abstract val variants: Property<String>

    /**
     * A request file instead of the options above (see [QueryInputs.readRequest]): the MCP server's
     * channel, so no value an agent passes reaches the command line, where `gradlew.bat`'s `cmd.exe`
     * would read `&` or `|` in it.
     */
    @get:Input
    @get:Optional
    @get:Option(option = "request", description = "Reads files, classes, patch, test task and output directory from this file")
    abstract val request: Property<String>

    private fun requested() = request.map { QueryInputs.readRequest(File(it)) }

    /** The options, or the request file's values when one is given. */
    @get:Internal
    val askedFiles: Provider<List<String>> get() = requested().map { QueryInputs.requestList(it, "files") }.orElse(files)

    @get:Internal
    val askedClasses: Provider<List<String>> get() = requested().map { QueryInputs.requestList(it, "classes") }.orElse(classes)

    @get:Internal
    val askedPatch: Provider<String> get() = requested().map { it.getProperty("patch") }.orElse(patch)

    @get:Internal
    val askedTestTask: Provider<String> get() = requested().map { it.getProperty("testTask") }.orElse(testTask)

    @get:Internal
    val askedOutputDir: Provider<String> get() = requested().map { it.getProperty("outputDir") }.orElse(outputDir)

    /** Whether the command it names has to turn configure on demand off. */
    @get:Internal
    abstract val onDemand: Property<Boolean>

    @get:Internal("names the project in the project file")
    lateinit var projectPath: String

    @get:Internal("every project of the build with a test task, so one without the plugin is named unanswered")
    var projects: List<String> = emptyList()

    /** Each test task of the project by name and path, and whether the plugin wires it. */
    @get:Internal("the project's test tasks, read at configuration")
    var testTasks: List<Triple<String, String, Boolean>> = emptyList()

    @get:Internal("what the project files say of the build beside the answers, read at configuration")
    lateinit var beside: QueryReport.Beside

    @TaskAction
    fun query() {
        val dir = askedOutputDir.orNull?.let(::File)
        val only = askedTestTask.orNull
        val asked = testTasks.filter { (name, _, _) -> only == null || only == name }
        asked.filterNot { it.third }.forEach { (_, path, _) ->
            val answer = QueryReport.Answer(
                task = path, pluginVersion = McpJar.bundledVersion(),
                runCommand = SelectingCommand.of(path, onDemand.getOrElse(false)), selectable = false, fullRun = true,
                reason = "yoriwake neither captures nor selects for $path, so every test of it runs",
            )
            if (dir == null) logger.lifecycle("[yoriwake] $path: every test runs: ${answer.reason}")
            else QueryReport.write(File(dir, "${MapLocation.sanitize(path)}.json"), answer)
        }
        dir ?: return
        QueryReport.writeProject(
            dir, MapLocation.sanitize(projectPath), projectPath, projects,
            asked.map { (_, path, _) -> path to "${MapLocation.sanitize(path)}.json" }, beside,
        )
    }

    internal companion object {
        const val NAME = "yoriwakeQuery"

        private fun besideOf(project: Project, testNames: List<String>): QueryReport.Beside {
            val all = project.rootProject.allprojects
            fun paths(of: (Project) -> Collection<String>) = all.flatMap { each -> of(each).map(each::absoluteProjectPath) }
            return QueryReport.Beside(
                buildOutput = projectFacts(project, BuildMemo.of(project)).buildOutput,
                failuresIgnored = paths { each -> each.tasks.withType(Test::class.java).filter { it.ignoreFailures }.map { it.name } },
                // By name alone: none of them is made for it.
                otherTestTasks = paths { it.tasks.withType(AbstractTestTask::class.java).names - it.tasks.withType(Test::class.java).names },
                unwatched = UnwatchedTests.of(project, testNames).map { (each, name) -> each.absoluteProjectPath(name) to "${UnwatchedTests.answerName(each, name)}.json" },
                // Gradle builds `buildSrc` before the build, and names it among no included ones.
                includedBuilds = project.gradle.includedBuilds.map { it.name } + listOf("buildSrc").filter { File(project.rootDir, it).isDirectory },
                chosenElsewhere = paths { each ->
                    each.tasks.withType(Test::class.java)
                        .filter { test -> DevelocityDetection.detect { test.extensions.findByName(it) }.refusal != null }.map { it.name }
                },
                directories = all.map { it.projectDir },
                root = project.rootDir,
            )
        }

        /**
         * Registers the project's query; [wired] says which of [testNames] have a `yoriwakeQuery<Task>`.
         * Configured only when something asks for it.
         */
        fun register(project: Project, testNames: List<String>, wired: (String) -> Boolean): TaskProvider<QueryTask> =
            project.tasks.register(NAME, QueryTask::class.java) { task ->
                task.group = "verification"
                task.description = "Answers which tests a selecting run of the pending change would run, into query.json"
                task.projectPath = project.path
                task.onDemand.set(SelectingCommand.onDemandByDefault(project))
                // Only projects with tests: a root project that holds none must not leave every answer open.
                task.projects = project.rootProject.allprojects
                    .filter { it.tasks.withType(Test::class.java).isNotEmpty() }
                    .map { it.path }.sorted()
                task.beside = besideOf(project, testNames)
                task.testTasks = testNames.map { name -> Triple(name, project.tasks.named(name).get().path, wired(name)) }
                task.dependsOn(project.provider {
                    val only = task.askedTestTask.orNull
                    testNames.filter { (only == null || it == only) && wired(it) }.map { ExplainTask.queryNameFor(it) }
                })
            }
    }
}
