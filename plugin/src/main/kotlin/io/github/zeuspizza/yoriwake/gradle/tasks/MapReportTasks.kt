package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.report.MapReport
import io.github.zeuspizza.yoriwake.gradle.report.MapReportFiles
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.gradle.api.DefaultTask
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.options.Option
import org.gradle.api.tasks.testing.Test
import java.io.File

/** A report read from what one test task recorded: it runs no test, and no run reads it. */
internal abstract class MapReportTask : DefaultTask() {

    @get:Input
    abstract val taskPath: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "top", description = "How many rows of each list the Markdown holds (default 20); the JSON holds all.")
    abstract val top: Property<String>

    @get:Internal("read through the report's own reader")
    lateinit var mapDir: File

    /** Null unless the plugin declined the `Test` task. */
    @get:Internal("the decline itself, which the report gives as its reason")
    var declined: ScopeOutcome.NotApplied? = null

    @get:Internal("looked into for class names, without depending on the tasks that compile them")
    abstract val testClasses: ConfigurableFileCollection

    // The files, not their directory, which other tasks' reports are in too.
    @get:OutputFile
    abstract val markdown: RegularFileProperty

    @get:OutputFile
    abstract val json: RegularFileProperty

    /** Writes the report into the two files and answers the line to print. */
    protected abstract fun write(asked: MapReport, markdown: File, json: File): String

    @TaskAction
    fun report() {
        val rows = MapReport.topOf(top.orNull)
            ?: throw InvalidUserDataException("[yoriwake] --top=${top.get()} is not a number of rows. Pass 1 or more.")
        val asked = MapReport(
            mapDir, taskPath.get(), "./gradlew ${taskPath.get()}", "-P", declined,
            // Those of a build that cannot tell yet are not known, which the report says.
            runCatching { testClasses.files }.getOrDefault(emptySet()), rows,
        )
        logger.lifecycle("[yoriwake] ${write(asked, markdown.get().asFile, json.get().asFile)}")
    }

    companion object {
        /** Registers both reports beside [testName]; [outcome] answers its map directory and the plugin's decline or null. */
        fun registerAll(project: Project, testName: String, outcome: (Test) -> Pair<File, ScopeOutcome.NotApplied?>) {
            register(
                project, testName, SurveyTask.nameFor(testName), SurveyTask::class.java, "survey",
                "Lists the tests and classes that stand alone or take long, from the recorded map, without running tests", outcome,
            )
            register(
                project, testName, RankTask.nameFor(testName), RankTask::class.java, "rank",
                "Lists the slowest tests and those that failed, from the recorded map and the last run, without running tests", outcome,
            )
        }

        private fun <T : MapReportTask> register(
            project: Project, testName: String, name: String, type: Class<T>, report: String, description: String,
            outcome: (Test) -> Pair<File, ScopeOutcome.NotApplied?>,
        ) {
            project.tasks.register(name, type) { task ->
                task.group = "verification"
                task.description = description
                val test = project.tasks.named(testName, Test::class.java).get()
                val (mapDir, declined) = outcome(test)
                task.taskPath.set(test.path)
                task.mapDir = mapDir
                task.declined = declined
                task.testClasses.from(project.provider { test.testClassesDirs })
                // Asked beside the tests, it reports on what they leave; the decode writes that after them.
                task.mustRunAfter(testName, project.provider { listOf(DecodeTask.nameFor(testName)).filter { it in project.tasks.names } })
                val file = "${MapReportFiles.DIR}/$report/${MapReportFiles.nameOf(testName, project.tasks.withType(Test::class.java).names)}"
                task.markdown.set(project.layout.buildDirectory.file("$file.md"))
                task.json.set(project.layout.buildDirectory.file("$file.json"))
            }
        }
    }
}

/** `yoriwakeSurvey<Task>`: which tests and classes stand alone, and which take long; see [io.github.zeuspizza.yoriwake.gradle.report.Survey]. */
// On each task: Gradle does not read it from a superclass, and would then call an old report up to date.
@UntrackedTask(because = "it reads the map, which every recording changes")
internal abstract class SurveyTask : MapReportTask() {
    override fun write(asked: MapReport, markdown: File, json: File) = MapReportFiles.survey(asked, markdown, json)

    companion object {
        fun nameFor(testName: String) = "yoriwakeSurvey${testName.replaceFirstChar(Char::uppercase)}"
    }
}

/** `yoriwakeRank<Task>`: the slowest tests and those that failed; see [io.github.zeuspizza.yoriwake.gradle.report.Rank]. */
@UntrackedTask(because = "it reads the map, which every recording changes")
internal abstract class RankTask : MapReportTask() {
    override fun write(asked: MapReport, markdown: File, json: File) = MapReportFiles.rank(asked, markdown, json)

    companion object {
        fun nameFor(testName: String) = "yoriwakeRank${testName.replaceFirstChar(Char::uppercase)}"
    }
}
