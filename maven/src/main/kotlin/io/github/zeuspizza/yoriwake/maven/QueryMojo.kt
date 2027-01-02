package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import org.apache.maven.execution.MavenExecutionRequest
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugins.annotations.LifecyclePhase
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import org.apache.maven.plugins.annotations.ResolutionScope
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Properties

/**
 * `mvn package -DskipTests yoriwake:query`: which tests `mvn verify -Dyoriwake.select` would run for each
 * Surefire and Failsafe execution of a module, and why, without running one, into `query.json`. Runs
 * the selecting run's steps on a copy of the map, as `yoriwake:explain` does; what it is asked about
 * (`-Dyoriwake.query.files`, `classes`, `patch`, or a request file) joins the pending change.
 */
@Mojo(name = "query", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
class QueryMojo : AbstractMojo() {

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

    /** Where each answer and the module's project file go; beside each map when unset. */
    @Parameter(property = "yoriwake.query.outputDir")
    private var outputDir: String? = null

    /** At most this many tests per execution in each answer. */
    @Parameter(property = "yoriwake.query.limit")
    private var limit: Int? = null

    /**
     * Settings to decide besides the build's own, comma-separated (`optimistic`,
     * `narrowLineOnlyChanges`, or several joined by `+`), each into the answer's `variants`.
     */
    @Parameter(property = "yoriwake.query.variants")
    private var variants: String? = null

    /** Whether the answers are written as a page to open too. */
    @Parameter(property = "yoriwake.query.html", defaultValue = "false")
    private var html: Boolean = false

    /**
     * A properties file carrying the request instead (`files` and `classes` one per line, `patch`,
     * `outputDir`, `execution`), ended by a `#end` line: the MCP server's channel, so no value it
     * passes reaches Maven's command line.
     */
    @Parameter(property = "yoriwake.query.request")
    private var request: String? = null

    override fun execute() {
        val asked = request?.let(::readRequest) ?: Properties()
        fun list(name: String, given: String?) =
            if (asked.containsKey(name)) QueryInputs.requestList(asked, name)
            else given?.split(",")?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        val out = (asked.getProperty("outputDir") ?: outputDir)?.let(::File)
        val only = asked.getProperty("execution") ?: execution
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val explaining = Explaining(session, project)
        val answered = explaining.explainAll(only) { selection ->
            Explaining.Query(
                out,
                QueryInputs.resolve(
                    root, selection.sourceDirs(),
                    list("files", files),
                    list("classes", classes),
                    (asked.getProperty("patch") ?: patch)?.let { File(it).readText() },
                    selection.git,
                ),
                limit,
                session.userProperties.getProperty(SettingNames.BASE),
                variants?.let {
                    try {
                        QueryReport.Variant.parse(it)
                    } catch (e: IllegalArgumentException) {
                        throw MojoExecutionException("[yoriwake] -Dyoriwake.query.variants: ${e.message}")
                    }
                },
                html,
            )
        }
        if (out != null) QueryReport.writeProject(
            out, MapLocation.sanitize(moduleName(project)), moduleName(project), session.allProjects.map(::moduleName).sorted(),
            answered.map { (name, file) -> name to file.name },
            beside(root),
        )
        // Last, so that a page that cannot be written costs no answer.
        if (explaining.sections.isNotEmpty()) writePage(root, out, explaining.sections)
    }

    private fun writePage(root: File, out: File?, sections: List<QueryHtml.Section>) {
        val name = moduleName(project)
        val file = QueryHtml.fileFor(File(project.build.directory), out, MapLocation.sanitize(name))
        QueryHtml.write(
            file,
            QueryHtml.page(
                name, McpJar.bundledVersion(), ChangeDetection.head(ChangeDetection.directRunner(root)), Instant.now().truncatedTo(ChronoUnit.SECONDS),
                sections,
                without = (TestExecutions.of(session, listOf(project)).map { it.name } - sections.map { it.task }.toSet()).map { it to QueryHtml.NOT_ASKED },
            ),
        )
        log.info("[yoriwake] $name: the answers as a page: ${file.toURI()}")
    }

    private fun beside(root: File): QueryReport.Beside {
        val executions = TestExecutions.of(session, listOf(project))
        val fork = Recording.ForkEnvironment(session, root)
        return QueryReport.Beside(
            buildOutput = Recording.buildOutput(session, root),
            failuresIgnored = executions.filter { passesOver(it, fork) }.map { it.name },
            leftOut = session.allProjects.map(::moduleName) - session.projects.map(::moduleName).toSet(),
            profileModules = profileModules(root),
            // And by its POM, as a profile may name a module, beside another in its directory.
            directories = session.allProjects.flatMap { listOfNotNull(it.basedir) + poms(it) },
            root = root,
            unreached = executions.filterNot { it.inVerify }.map { it.name },
        )
    }

    /** The one it was read from, and the one a plugin such as flatten put in its place. */
    private fun poms(module: MavenProject) = setOfNotNull(module.originalModel.pomFile, module.file)

    /** By directory, as nothing read their POMs. */
    private fun profileModules(root: File): List<String> {
        val poms = session.allProjects.flatMap(::poms).map { it.canonicalFile }.toSet()
        val directories = session.allProjects.mapNotNull { it.basedir?.canonicalFile }.toSet()
        // By its POM where it has one of the usual name, as another project may have its directory.
        fun built(module: File) = File(module, "pom.xml").let { if (it.isFile) it.canonicalFile in poms else module in poms || module in directories }
        return session.allProjects.flatMap { module -> module.originalModel.profiles.flatMap { it.modules }.map { File(module.basedir, it).canonicalFile } }
            .filterNot(::built).map { it.relativeToOrSelf(root.canonicalFile).invariantSeparatorsPath }.distinct()
    }

    /**
     * Whether the build may pass though a test of [found] failed. Failsafe's tests fail it only at the
     * `verify` goal, which may be another execution's, reading the same summary.
     */
    private fun passesOver(found: TestExecutions.Found, fork: Recording.ForkEnvironment): Boolean {
        fun written(of: Any?, name: String) = (of as? Xpp3Dom)?.getChild(name)?.value?.let { fork.resolved(project, it) ?: it }
        val ignored = (listOf(found.plugin.configuration) + found.plugin.executions.map { it.configuration }).map { written(it, "testFailureIgnore") }
        if (session.request.reactorFailureBehavior == MavenExecutionRequest.REACTOR_FAIL_NEVER) return true
        if ((ignored + Declines.property(project, session, "maven.test.failure.ignore")).any(ForkFailures::ignores)) return true
        return found.failsafe && found.plugin.executions.none { "verify" in it.goals && TestExecutions.inVerify(it) && written(it.configuration, "summaryFile") == written(found.execution.configuration, "summaryFile") }
    }

    private fun readRequest(path: String): Properties =
        try {
            QueryInputs.readRequest(File(path))
        } catch (e: IllegalArgumentException) {
            throw MojoExecutionException(e.message)
        }

    private fun moduleName(module: MavenProject) = "${module.groupId}:${module.artifactId}"
}
