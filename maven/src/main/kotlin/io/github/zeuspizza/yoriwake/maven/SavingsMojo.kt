package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.report.SavingsRender
import io.github.zeuspizza.yoriwake.gradle.report.SavingsRequest
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import java.io.File

/**
 * `mvn yoriwake:savings`: what the kept runs of each Surefire and Failsafe execution left out, and which
 * failures were found in it, as Gradle's `yoriwakeSavings<Task>` reports. Runs no test and changes no map.
 */
@Mojo(name = "savings", aggregator = true, threadSafe = true)
class SavingsMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    /** How many days back the report looks; runs are kept for 90. */
    @Parameter(property = "yoriwake.days")
    private var days: String? = null

    /** Directories with the runs of other checkouts, such as a CI system's artifacts, separated by commas. */
    @Parameter(property = "yoriwake.runs")
    private var runs: String? = null

    override fun execute() {
        val back = SavingsRequest.daysOf(days)
            ?: throw MojoExecutionException("[yoriwake] -Dyoriwake.days=$days is not a number of days. Pass 1 to ${SavingsRequest.MOST_DAYS}.")
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val others = runs.orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).map { root.toPath().resolve(it).toFile() }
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
            val name = (if (!shared) "" else if (each.failsafe) "failsafe-" else "surefire-") + SavingsRender.fileOf(each.id, ids)
            val dir = File(each.project.build.directory, SavingsRender.DIR)
            val request = SavingsRequest(MapLocation.forTask(File(root, Recording.MAPS_HOME), each.key), root, each.name, back, others)
            log.info("[yoriwake] ${SavingsRender.write(request, File(dir, "$name.md"), File(dir, "$name.json"))}")
        }
    }
}
