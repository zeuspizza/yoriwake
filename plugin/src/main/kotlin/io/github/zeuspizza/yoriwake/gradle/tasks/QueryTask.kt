package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import io.github.zeuspizza.yoriwake.gradle.wiring.DevelocityDetection
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.wiring.QuerySections
import io.github.zeuspizza.yoriwake.gradle.wiring.TaskFailures
import io.github.zeuspizza.yoriwake.gradle.wiring.UnwatchedTests
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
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
 *
 * `yoriwakeRelated` is the same task for a person or a git hook: it compares with `HEAD` unless told
 * otherwise, and prints the tests and the command that runs them.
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

    @get:Input
    @get:Optional
    @get:Option(option = "html", description = "Also writes the answers as a page to open")
    abstract val html: Property<Boolean>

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

    /** What a task's path begins with for the build that was started: an included build's own paths leave it out. */
    @get:Internal("names the tasks in the command")
    var buildPath: String = ""

    @get:Internal("every project of the build with a test task, so one without the plugin is named unanswered")
    var projects: List<String> = emptyList()

    /** Each test task of the project by name and path, and whether the plugin wires it. */
    @get:Internal("the project's test tasks, read at configuration")
    var testTasks: List<Triple<String, String, Boolean>> = emptyList()

    @get:Internal("where the page goes")
    abstract val buildDir: DirectoryProperty

    @get:Internal("what each test task's query leaves for the page")
    abstract val sections: Property<QuerySections>

    /** The project's test tasks that start no JVM tests, by path. */
    @get:Internal("named on the page, as no answer speaks for them; read at configuration")
    var otherTestTasks: List<String> = emptyList()

    @get:Internal("what the project files say of the build beside the answers, read at configuration")
    lateinit var beside: QueryReport.Beside

    /** What the change is compared with, where the answers are listed on the console; unset where they are not. */
    @get:Internal("the base its test tasks' queries were given")
    abstract val listedAgainst: Property<String>

    @TaskAction
    fun query() {
        val dir = askedOutputDir.orNull?.let(::File)
        val only = askedTestTask.orNull
        val asked = testTasks.filter { (name, _, _) -> only == null || only == name }
        val page = html.getOrElse(false)
        asked.filterNot { it.third }.forEach { (_, path, _) ->
            val answer = QueryReport.Answer(
                task = path, pluginVersion = McpJar.bundledVersion(),
                runCommand = SelectingCommand.of(path, onDemand.getOrElse(false)), selectable = false, fullRun = true,
                reason = "yoriwake neither captures nor selects for $path, so every test of it runs",
            )
            if (listedAgainst.isPresent) sections.get().leave(answer, null)
            if (dir == null && !listedAgainst.isPresent) logger.lifecycle("[yoriwake] $path: every test runs: ${answer.reason}")
            if (dir != null) QueryReport.write(File(dir, "${MapLocation.sanitize(path)}.json"), answer)
            if (page) sections.get().leave(QueryHtml.section(answer))
        }
        if (dir != null) QueryReport.writeProject(
            dir, MapLocation.sanitize(projectPath), projectPath, projects,
            asked.map { (_, path, _) -> path to "${MapLocation.sanitize(path)}.json" }, beside,
        )
        listedAgainst.orNull?.let { base -> list(asked.map { it.second }, base, everyTask = only == null) }
        // Last, so that a page that cannot be written costs no answer.
        if (page && asked.isNotEmpty()) {
            val file = QueryHtml.fileFor(buildDir.get().asFile, dir, MapLocation.sanitize(projectPath))
            val head = beside.root?.let { ChangeDetection.head(ChangeDetection.directRunner(it)) }
            QueryHtml.write(
                file,
                QueryHtml.page(
                    projectPath, McpJar.bundledVersion(), head, Instant.now().truncatedTo(ChronoUnit.SECONDS),
                    asked.map { (_, path, _) -> sections.get().of(path) },
                    without = (testTasks - asked.toSet()).map { it.second to QueryHtml.NOT_ASKED } +
                        beside.unwatched.map { (path, _) -> path to "not watched by yoriwake: every test runs" } +
                        otherTestTasks.map { it to "starts no JVM tests, so yoriwake has no part in it" },
                ),
            )
            logger.lifecycle("[yoriwake] $projectPath: the answers as a page: ${file.toURI()}")
        }
    }

    private fun list(tasks: List<String>, base: String, everyTask: Boolean) {
        val answers = tasks.associateWith { sections.get().answerOf(it) }
        val toRun = answers.mapNotNull { (task, answered) ->
            // Left out of this build, as with `-x`: nothing says that one of its tests can be left out.
            val lines = answered?.let { (answer, filter) -> RelatedRender.lines(answer, filter) } ?: listOf("[yoriwake] $task: every test runs: this build made no answer for it")
            lines.forEach(logger::quiet)
            task.takeIf { answered == null || RelatedRender.runsTests(answered.first) }
        }
        // Each project knows those of the whole build.
        val unwatched = if (everyTask) beside.unwatched.map { it.first } else emptyList()
        val others = if (everyTask) beside.otherTestTasks else emptyList()
        sections.get().leave(QuerySections.Listing(
            toRun = (toRun + unwatched).map { buildPath + it },
            notes = unwatched.map { "[yoriwake] $it: every test runs: yoriwake does not watch it" } +
                others.map { "[yoriwake] $it: starts no JVM tests, so the list and the command leave it out" } +
                (toRun + unwatched).filter { it in beside.failuresIgnored }.map { "[yoriwake] $it: ${RelatedRender.FAILURES_IGNORED}" },
            command = { SelectingCommand.of(it, onDemand.getOrElse(false), base) },
            coverage = { SelectingCommand.coverage(buildPath, onDemand.getOrElse(false), it) },
            project = projectPath, projects = projects,
            incomplete = !everyTask || unwatched.isNotEmpty() || answers.values.any { it == null },
        ))
    }

    internal companion object {
        const val NAME = "yoriwakeQuery"
        const val RELATED = "yoriwakeRelated"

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
         * Registers the project's query, or the list named [RELATED] of a change against [listedAgainst];
         * [wired] says which of [testNames] have a `yoriwakeQuery<Task>`. Configured only when something asks for it.
         */
        fun register(project: Project, testNames: List<String>, listedAgainst: String? = null, wired: (String) -> Boolean): TaskProvider<QueryTask> {
            val asker = if (listedAgainst == null) NAME else RELATED
            return project.tasks.register(asker, QueryTask::class.java) { task ->
                task.group = "verification"
                task.description = if (listedAgainst == null) "Answers which tests a selecting run of the pending change would run, into query.json"
                else "Lists the tests a selecting run of the change since HEAD would run, and the command that runs them"
                task.listedAgainst.set(listedAgainst)
                task.projectPath = project.path
                task.buildPath = TaskFailures.treePath(project, NAME).removeSuffix(project.absoluteProjectPath(NAME))
                task.onDemand.set(SelectingCommand.onDemandByDefault(project))
                // Only projects with tests: a root project that holds none must not leave every answer open.
                task.projects = project.rootProject.allprojects
                    .filter { it.tasks.withType(Test::class.java).isNotEmpty() }
                    .map { it.path }.sorted()
                task.beside = besideOf(project, testNames)
                task.buildDir.set(project.layout.buildDirectory)
                task.otherTestTasks = (project.tasks.withType(AbstractTestTask::class.java).names - project.tasks.withType(Test::class.java).names)
                    .map(project::absoluteProjectPath).sorted()
                val sections = QuerySections.of(project, asker)
                task.usesService(sections)
                task.sections.set(sections)
                task.testTasks = testNames.map { name -> Triple(name, project.tasks.named(name).get().path, wired(name)) }
                task.dependsOn(project.provider {
                    val only = task.askedTestTask.orNull
                    testNames.filter { (only == null || it == only) && wired(it) }.map { ExplainTask.askedNameFor(asker, it) }
                })
            }
        }
    }
}
