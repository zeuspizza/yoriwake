package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.report.MapReport
import io.github.zeuspizza.yoriwake.gradle.report.MapReportFiles
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import java.io.File

/**
 * A report read from the map of each Surefire and Failsafe execution of the reactor, into the module's
 * `target/reports/yoriwake/`: it runs no test and changes no map.
 */
abstract class MapReportMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    /** How many rows of each list the Markdown holds; the JSON holds all. */
    @Parameter(property = "yoriwake.top")
    private var top: String? = null

    /** The directory of the report beneath `reports/yoriwake`. */
    internal abstract val report: String

    /** Writes the report into the two files and answers the line to print. */
    internal abstract fun write(asked: MapReport, markdown: File, json: File): String

    override fun execute() {
        val rows = MapReport.topOf(top) ?: throw MojoExecutionException("[yoriwake] -Dyoriwake.top=$top is not a number of rows. Pass 1 or more.")
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val every = TestExecutions.of(session)
        val asked = every.filter { execution == null || it.id == execution }
        if (asked.isEmpty()) {
            log.info("[yoriwake] no Surefire or Failsafe execution${execution?.let { " with id $it" } ?: ""} to report on")
            return
        }
        for (each in asked) {
            // Surefire and Failsafe may each have an execution of one id.
            val ids = every.filter { it.project === each.project }.map { it.id }
            val shared = ids.count { it == each.id } > 1
            val name = (if (!shared) "" else if (each.failsafe) "failsafe-" else "surefire-") + MapReportFiles.nameOf(each.id, ids)
            val request = MapReport(
                MapLocation.forTask(File(root, Recording.MAPS_HOME), each.key), each.name, "mvn verify", "-D",
                declineOf(each, session), listOf(File(each.project.build.testOutputDirectory)), rows,
            )
            val dir = File(each.project.build.directory, "${MapReportFiles.DIR}/$report")
            log.info("[yoriwake] ${write(request, File(dir, "$name.md"), File(dir, "$name.json"))}")
        }
    }
}

/**
 * `mvn yoriwake:survey`: which tests and classes stand alone, and which take long, as Gradle's
 * `yoriwakeSurvey<Task>` lists them.
 */
@Mojo(name = "survey", aggregator = true, threadSafe = true)
class SurveyMojo : MapReportMojo() {
    override val report get() = "survey"
    override fun write(asked: MapReport, markdown: File, json: File) = MapReportFiles.survey(asked, markdown, json)
}

/** `mvn yoriwake:rank`: the slowest tests and those that failed, as Gradle's `yoriwakeRank<Task>` lists them. */
@Mojo(name = "rank", aggregator = true, threadSafe = true)
class RankMojo : MapReportMojo() {
    override val report get() = "rank"
    override fun write(asked: MapReport, markdown: File, json: File) = MapReportFiles.rank(asked, markdown, json)
}
