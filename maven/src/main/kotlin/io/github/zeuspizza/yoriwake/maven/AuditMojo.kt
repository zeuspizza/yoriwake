package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.AuditConsole
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.audit
import io.github.zeuspizza.yoriwake.gradle.report.blockers
import io.github.zeuspizza.yoriwake.gradle.report.write
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import org.apache.maven.MavenExecutionException
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.io.File

/**
 * `mvn yoriwake:audit`: whether selection would pay off for each Surefire and Failsafe execution of
 * the reactor, read from its map alone, as Gradle's `yoriwakeAudit` does. Runs no test and changes no
 * map; writes `audit.json` beside each map. `-Dyoriwake.execution=<id>` audits one execution id.
 * `-Dyoriwake.audit.measureToll` with the timings of two full runs, one with yoriwake off, answers
 * the payback question.
 */
@Mojo(name = "audit", aggregator = true, threadSafe = true)
class AuditMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    override fun execute() {
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val home = File(root, Recording.MAPS_HOME)
        val audited = TestExecutions.of(session).filter { execution == null || it.id == execution }
        if (audited.isEmpty()) {
            log.info("[yoriwake] no Surefire or Failsafe execution${execution?.let { " with id $it" } ?: ""} to audit")
            return
        }
        Recording.ensureHome(home)
        val console = AuditConsole()
        val properties = session.userProperties
        val measure = try {
            properties.getProperty(SettingNames.MEASURE_TOLL)?.let { Settings.parseFlag(SettingNames.MEASURE_TOLL, it) } == true
        } catch (refused: MavenExecutionException) {
            throw MojoExecutionException(refused.message)
        }
        // The script times one whole invocation, which is one execution's toll only when it ran one.
        val toll = if (measure && audited.size > 1) {
            Audit.Toll.failed(
                "instrumented",
                "the two timings are of the whole invocation, which ran ${audited.size} executions; time and audit one " +
                    "with -pl <module> or -Dyoriwake.execution=<id>.",
            )
        } else {
            Audit.Toll.from(
                measure, properties.getProperty(SettingNames.INSTRUMENTED_SECONDS),
                properties.getProperty(SettingNames.UNINSTRUMENTED_SECONDS), Audit.DEFAULT_NOISE_FLOOR, "-D",
            )
        }
        for (each in audited) {
            val mapDir = MapLocation.forTask(home, each.key)
            val declined = declineOf(each, session)
            val blockers = Audit.blockers(Audit.TaskFacts.read(mapDir), scopeRefusal = declined, maven = true, hasMap = SettingsTable.hasMap(mapDir))
            // Recorded by the last build that ran it; tests compiled since are for the next one.
            val noTests = Audit.TaskFacts.read(mapDir).noTests == true && !testsHere(each.project, session, each.execution.configuration as? Xpp3Dom)
                .compiledAfter(File(mapDir, Audit.TaskFacts.FILE))
            val result = Audit.audit(mapDir, each.name, "mvn verify", noTests = noTests, agentAdded = JacocoAdoption.isAdded(each.project), toll = toll, blockers = blockers, maven = true)
            Audit.write(mapDir, result)
            log.info("[yoriwake] ${each.name}: ${result.state.token} -- ${result.headline}")
            console.lines(result).forEach { log.info("[yoriwake]   $it") }
        }
    }
}

/** The decline a run of [execution] would give, so that what reports on its map gives that one's remedy. */
internal fun declineOf(execution: TestExecutions.Found, session: MavenSession): ScopeOutcome.NotApplied? {
    val agentGoal = execution.ownAgentGoal.takeIf { JacocoAdoption.executions(execution.project, it).isNotEmpty() }
        ?: JacocoAdoption.PREPARE_AGENT
    return DevelocityDetection.decline(execution.project, execution.execution, session)
        ?: Declines.of(execution.project, execution.plugin, execution.execution, session)
        ?: BuildCache.decline(session)
        ?: JacocoAdoption.decline(execution.project, agentGoal, session)
}
