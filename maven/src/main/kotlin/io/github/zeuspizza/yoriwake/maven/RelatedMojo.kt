package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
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
        if (explaining.listed.isEmpty()) return
        val fork = Recording.ForkEnvironment(session, root)
        val passedOver = TestExecutions.of(session, listOf(project)).filter { passesOver(session, project, it, fork) }.map { it.name }
        explaining.listed.forEach { listed ->
            val task = listed.answer.task
            RelatedRender.lines(listed.answer, listed.filter).forEach(log::info)
            if (!listed.reached) log.info("[yoriwake] $task: mvn verify does not come to it, so the command leaves it out")
            else if (task in passedOver && RelatedRender.runsTests(listed.answer)) log.info("[yoriwake] $task: ${RelatedRender.FAILURES_IGNORED}")
        }
        val toRun = explaining.listed.firstOrNull { it.reached && RelatedRender.runsTests(it.answer) }?.answer
        if (toRun == null) {
            log.info("[yoriwake] ${project.artifactId}: ${RelatedRender.NOTHING}")
            return
        }
        // One command runs the whole reactor, so the first module with a test to run names it for all.
        if (!session.repositorySession.data.set(NAMED, null, true)) return
        val command = if (File(root, "mvnw").canExecute()) "./" + toRun.runCommand.replaceFirst("mvn", "mvnw") else toRun.runCommand
        log.info(RelatedRender.RUN + command)
    }

    private companion object {
        /** A name, as the session may hold several copies of the plugin. */
        const val NAMED = "io.github.zeuspizza.yoriwake.relatedCommand"
    }
}
