package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCode
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTests
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugins.annotations.LifecyclePhase
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import org.apache.maven.plugins.annotations.ResolutionScope
import org.apache.maven.project.MavenProject
import java.io.File

/**
 * `mvn package -DskipTests yoriwake:related`: [QueryMojo]'s answer for a person or a git hook. It compares
 * with `HEAD` unless told otherwise, prints the tests and the command that runs them, and writes no file.
 */
@Mojo(name = "related", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
class RelatedMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    @Parameter(defaultValue = "\${project}", readonly = true, required = true)
    private lateinit var project: MavenProject

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    /** Comma-separated paths that join the change. */
    @Parameter(property = "yoriwake.query.files")
    private var files: String? = null

    /** Comma-separated classes whose source files join the change. */
    @Parameter(property = "yoriwake.query.classes")
    private var classes: String? = null

    /** A unified diff whose files join the change. */
    @Parameter(property = "yoriwake.query.patch")
    private var patch: String? = null

    override fun execute() {
        fun list(given: String?) = given?.split(",")?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        val base = session.userProperties.getProperty(SettingNames.BASE) ?: RelatedRender.BASE
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val explaining = Explaining(session, project, listedAgainst = base)
        explaining.explainAll(execution) { selection ->
            val asked = QueryInputs.resolve(root, selection.sourceDirs(), list(files), list(classes), patch?.let { File(it).readText() }, selection.git)
            Explaining.Query(outputDir = null, asked, limit = null, base)
        }
        sayRelated(root, explaining.listed)
        if (execution == null) sayUncovered(root, explaining.listed.filter { it.reached }.map { it.answer })
    }

    private fun sayRelated(root: File, answered: List<Explaining.Listed>) {
        if (answered.isEmpty()) return
        val fork = Recording.ForkEnvironment(session, root)
        val passedOver = TestExecutions.of(session, listOf(project)).filter { passesOver(session, project, it, fork) }.map { it.name }
        answered.forEach { listed ->
            val task = listed.answer.task
            RelatedRender.lines(listed.answer, listed.filter).forEach(log::info)
            if (!listed.reached) log.info("[yoriwake] $task: mvn verify does not come to it, so the command leaves it out")
            else if (task in passedOver && RelatedRender.runsTests(listed.answer)) log.info("[yoriwake] $task: ${RelatedRender.FAILURES_IGNORED}")
        }
        val toRun = answered.firstOrNull { it.reached && RelatedRender.runsTests(it.answer) }?.answer
        if (toRun == null) {
            log.info("[yoriwake] ${project.artifactId}: ${RelatedRender.NOTHING}")
            return
        }
        // One command runs the whole reactor, so the first module with a test to run names it for all.
        if (!session.repositorySession.data.set(NAMED, null, true)) return
        log.info(RelatedRender.RUN + command(root, toRun.runCommand))
    }

    private fun command(root: File, maven: String) = if (File(root, "mvnw").canExecute()) "./" + maven.replaceFirst("mvn", "mvnw") else maven

    /**
     * Names the changed classes no test of the reactor executes, from the module whose answers are the last
     * of all. None where a module was left out or its goal failed: one of its tests may execute any of them.
     * So too below the directory the maps are kept in, where Maven knows of no other module.
     */
    private fun sayUncovered(root: File, answers: List<QueryReport.Answer>) {
        val data = session.repositorySession.data
        data.set(ANSWERED, null, Answered())
        // Null where another copy of the plugin put its own there, which is another class.
        val all = data.get(ANSWERED) as? Answered ?: return
        val complete = synchronized(all) {
            // By module and not by call: the goal may be bound in the build and asked for beside it.
            val news = all.answers.put(project.id, answers) == null
            news && all.answers.size == session.allProjects.size
        }
        if (!complete || session.topLevelProject.basedir.canonicalFile != root.canonicalFile) return
        val uncovered = ChangedCode.uncovered(all.answers.values.flatten()) ?: return
        RelatedRender.uncovered(uncovered) { base ->
            command(root, "mvn package -DskipTests yoriwake:changed-coverage -D${SettingNames.BASE}=${LeftOutTests.quoted(base)}")
        }.forEach(log::info)
    }

    private class Answered {
        val answers = HashMap<String, List<QueryReport.Answer>>()
    }

    private companion object {
        /** A name, as the session may hold several copies of the plugin. */
        const val NAMED = "io.github.zeuspizza.yoriwake.relatedCommand"

        /** Under it, what the modules answered so far. */
        const val ANSWERED = "io.github.zeuspizza.yoriwake.relatedAnswers"
    }
}
