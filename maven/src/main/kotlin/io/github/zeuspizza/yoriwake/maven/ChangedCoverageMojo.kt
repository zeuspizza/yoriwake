package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverageRender
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import java.io.File
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.MojoExecutionException
import org.apache.maven.plugin.MojoFailureException
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import org.apache.maven.project.MavenProject

/**
 * `mvn yoriwake:changed-coverage`, after a run that compiled and tested: which lines the pending change
 * added that no recorded test executes, and which recorded tests execute each class it touches. One
 * report for the reactor, as a test of any module may run a class of any other. It runs no test and
 * compiles nothing. It fails the build only where a module sets `maxUncoveredChangedLines` and is over it.
 */
@Mojo(name = "changed-coverage", aggregator = true, requiresProject = true, threadSafe = true)
class ChangedCoverageMojo : SettingsParameters() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    /** Comma-separated Surefire and Failsafe executions to judge by, each an id or `<artifactId>:<id>`; every one when unset. */
    @Parameter(property = "yoriwake.changedCoverage.executions")
    private var executions: String? = null

    /** Where the report goes; the top-level module's `target/reports/yoriwake` when unset. */
    @Parameter(property = "yoriwake.changedCoverage.outputDir")
    private var outputDir: String? = null

    /** At most this many recorded tests are listed per class and execution. */
    @Parameter(property = "yoriwake.changedCoverage.reachingCap")
    private var reachingCap: String? = null

    override fun execute() {
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val modules = session.allProjects.map { module(root, it) }
        val cap = reachingCap?.let { given ->
            given.trim().toIntOrNull()?.takeIf { it >= 1 }
                ?: throw MojoExecutionException("[yoriwake] -Dyoriwake.changedCoverage.reachingCap is '$given'; it must be a whole number, 1 or more.")
        } ?: ChangedCoverage.REACHING_CAP
        val named = executions?.split(",")?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
        val all = TestExecutions.of(session, session.allProjects).filter { it.inVerify }
        val unknown = named.filter { name -> all.none { isNamed(it, name) } }
        if (unknown.isNotEmpty()) {
            throw MojoExecutionException("[yoriwake] -Dyoriwake.changedCoverage.executions=${unknown.joinToString(",")}: the build has no such test execution; it has ${all.joinToString(", ") { "${it.project.artifactId}:${it.id}" }}.")
        }
        val dir = outputDir?.let { File(it).let { given -> if (given.isAbsolute) given else File(root, it) } }
            ?: File(session.topLevelProject.build.directory, "reports/yoriwake")
        val report = runCatching {
            ChangedCoverageRender.clear(dir)
            val judging = all.filter { named.isEmpty() || named.any { name -> isNamed(it, name) } }.filterNot { noTestsWritten(it.project, session, it.configuration) }
            ChangedCoverage.of(
                ChangedCoverage.Build(
                    root, session.userProperties.getProperty(SettingNames.BASE), modules, judging.map { testTask(root, it) },
                    TaskArtifacts(session.allProjects.map { File(it.build.outputDirectory) }, session.allProjects.map { it.build.directory }),
                    Recording.buildOutput(session, root), cap, chosen = named.isNotEmpty(),
                ),
            ).also { ChangedCoverageRender.write(dir, it, McpJar.bundledVersion()) }
        }.getOrElse { failure ->
            // A report that cannot be made is no reason to fail a build whose tests passed.
            log.warn("[yoriwake] the changed coverage report could not be written: $failure")
            return
        }
        ChangedCoverageRender.console(report, dir).forEach { log.info("[yoriwake] $it") }
        ChangedCoverageRender.failure(report)?.let { throw MojoFailureException(it) }
    }

    private fun isNamed(found: TestExecutions.Found, name: String) = name == found.id || name == "${found.project.artifactId}:${found.id}"

    private fun testTask(root: File, found: TestExecutions.Found) = ChangedCoverage.TestTask(
        found.name, MapLocation.forTask(File(root, Recording.MAPS_HOME), found.key),
        filtered = listOf("includes", "excludes", "includesFile", "excludesFile").any { found.configuration.getChild(it) != null },
    )

    private fun module(root: File, project: MavenProject): ChangedCoverage.Module {
        fun relative(paths: List<String?>) = paths.filterNotNull().mapNotNull { File(it).relativeToOrNull(root)?.invariantSeparatorsPath }.distinct()
        return ChangedCoverage.Module(
            "${project.groupId}:${project.artifactId}", project.basedir.relativeTo(root).invariantSeparatorsPath, project.build.directory,
            relative(project.compileSourceRoots + project.build.resources.orEmpty().map { it.directory }),
            relative(project.testCompileSourceRoots + project.build.testResources.orEmpty().map { it.directory }),
            // The Kotlin, Groovy and Scala plugins name their source directories only as they run.
            byLayout = true, threshold = Settings.maxUncoveredChangedLinesOf(project, session),
        )
    }
}
