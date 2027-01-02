package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import org.apache.maven.execution.MavenSession
import org.apache.maven.model.Plugin
import org.apache.maven.plugin.MojoExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom

/**
 * Hands PIT (`org.pitest:pitest-maven`) the answer a query of this build gives for the module's own
 * Surefire tests, where the POM puts `yoriwake-pitest` among that plugin's dependencies: nothing else
 * asks for it, and a POM without it is left as it is. The answer goes in PIT's own
 * `pluginConfiguration`, since a system property would reach every later module of the build.
 */
internal object PitestAnswer {

    private const val PITEST = "org.pitest:pitest-maven"
    private const val GOAL = "mutationCoverage"

    /** PIT's goal for the files of a source-control change, until 1.18.0. */
    private const val SCM_GOAL = "scmMutationCoverage"

    /** The Surefire execution Maven's lifecycle binds, whose tests are the ones PIT runs. */
    private const val EXECUTION = "default-test"

    // As `yoriwake-pitest` reads them (its `Handover`), which this plugin does not load.
    private const val ANSWER = "yoriwake.pitest.answer"
    private const val UNANSWERED = "yoriwake.pitest.unanswered"

    private fun takesAnswer(plugin: Plugin?): Boolean =
        plugin?.key == PITEST && plugin.dependencies.any { it.groupId == "io.github.zeuspizza" && it.artifactId == "yoriwake-pitest" }

    fun isAsked(execution: MojoExecution): Boolean = (execution.goal == GOAL || execution.goal == SCM_GOAL) && takesAnswer(execution.plugin)

    /** Whether the invocation of [goals] names PIT's goal and [project] hands it an answer, which needs the agent a recording has. */
    fun isNamed(goals: List<String>, project: MavenProject): Boolean =
        goals.any { it.contains("pitest") } && takesAnswer(project.getPlugin(PITEST))

    /** Answers for [project] and tells [execution] where, or why not; [compiled] says whether this session built its classes. */
    fun hand(session: MavenSession, project: MavenProject, execution: MojoExecution, compiled: Boolean) {
        val told = runCatching { told(session, project, compiled) }.getOrElse { mapOf(UNANSWERED to "yoriwake's query failed: $it") }
        val configuration = execution.configuration ?: Xpp3Dom("configuration")
        val given = child(configuration, "pluginConfiguration")
        told.forEach { (name, value) -> child(given, name).value = value }
        execution.configuration = configuration
    }

    private fun told(session: MavenSession, project: MavenProject, compiled: Boolean): Map<String, String> {
        if (!compiled) return mapOf(UNANSWERED to "this build did not compile the module's classes and tests; run PIT after the test-compile phase")
        val found = TestExecutions.of(session, listOf(project)).singleOrNull { !it.failsafe && it.id == EXECUTION }
            ?: return mapOf(UNANSWERED to "the module has no Surefire execution $EXECUTION, whose tests PIT runs")
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val file = Explaining(session, project).explainAll(EXECUTION) { selection ->
            Explaining.Query(
                outputDir = null,
                asked = QueryInputs.resolve(root, selection.sourceDirs(), emptyList(), emptyList(), null, selection.git),
                limit = null,
                base = session.userProperties.getProperty(SettingNames.BASE),
            )
        }.single { it.first == found.name }.second
        return mapOf(ANSWER to file.path)
    }

    private fun child(parent: Xpp3Dom, name: String): Xpp3Dom = parent.getChild(name) ?: Xpp3Dom(name).also(parent::addChild)
}
