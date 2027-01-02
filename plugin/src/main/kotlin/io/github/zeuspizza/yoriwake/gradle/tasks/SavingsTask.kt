package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTests
import io.github.zeuspizza.yoriwake.gradle.report.SavingsRender
import io.github.zeuspizza.yoriwake.gradle.report.SavingsRequest
import org.gradle.api.DefaultTask
import org.gradle.api.InvalidUserDataException
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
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

/**
 * `yoriwakeSavings<Task>`: what the runs kept of a test task left out, which failures were found in it,
 * and an estimate of its test time; see [io.github.zeuspizza.yoriwake.gradle.report.Savings]. Runs no test.
 */
@UntrackedTask(because = "it reads the kept runs, which every run of the test task adds to")
internal abstract class SavingsTask : DefaultTask() {

    @get:Input
    abstract val taskPath: Property<String>

    @get:Input
    @get:Optional
    @get:Option(option = "days", description = "How many days back the report looks (default 30); runs are kept for 90.")
    abstract val days: Property<String>

    @get:Input
    @get:Option(option = "runs", description = "A directory with the runs of other checkouts, such as a CI system's artifacts. May be repeated.")
    abstract val runs: ListProperty<String>

    @get:Internal("read through the report's own reader")
    lateinit var mapDir: File

    @get:Internal("only names files")
    lateinit var rootDir: File

    // The files, not their directory, which other tasks' reports are in too.
    @get:OutputFile
    abstract val markdown: RegularFileProperty

    @get:OutputFile
    abstract val json: RegularFileProperty

    @TaskAction
    fun report() {
        val days = SavingsRequest.daysOf(days.orNull)
            ?: throw InvalidUserDataException("[yoriwake] --days=${days.get()} is not a number of days. Pass 1 to ${SavingsRequest.MOST_DAYS}.")
        val others = runs.getOrElse(emptyList()).map { rootDir.toPath().resolve(it).toFile() }
        val asked = SavingsRequest(mapDir, rootDir, taskPath.get(), days, others)
        logger.lifecycle("[yoriwake] ${SavingsRender.write(asked, markdown.get().asFile, json.get().asFile)}")
    }

    companion object {
        fun nameFor(testName: String) = "yoriwakeSavings${testName.replaceFirstChar(Char::uppercase)}"

        /** What a person runs for the report of the test task [testTask], a path in the build tree. */
        fun commandFor(testTask: String) =
            "./gradlew " + LeftOutTests.quoted("${testTask.substringBeforeLast(':')}:${nameFor(testTask.substringAfterLast(':'))}")

        /** Registers the report beside [testName], whose map directory [mapDir] answers. On a declined task too, whose earlier runs are kept. */
        fun register(project: Project, testName: String, mapDir: (Test) -> File) {
            project.tasks.register(nameFor(testName), SavingsTask::class.java) { task ->
                task.group = "verification"
                task.description = "Reports what selecting runs of '$testName' left out, and which failures were found in it, without running tests"
                val test = project.tasks.named(testName, Test::class.java).get()
                task.taskPath.set(test.path)
                task.mapDir = mapDir(test)
                task.rootDir = project.rootDir
                // Asked beside the tests, it reports on their run too, which the decode keeps after them.
                task.mustRunAfter(testName, project.provider { listOf(DecodeTask.nameFor(testName)).filter { it in project.tasks.names } })
                val file = "${SavingsRender.DIR}/${SavingsRender.fileOf(testName, project.tasks.withType(Test::class.java).names)}"
                task.markdown.set(project.layout.buildDirectory.file("$file.md"))
                task.json.set(project.layout.buildDirectory.file("$file.json"))
            }
        }
    }
}
