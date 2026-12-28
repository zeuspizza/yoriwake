package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.WorktreeMaps
import io.github.zeuspizza.yoriwake.gradle.change.NamedPlaces
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.AbstractMojo
import org.apache.maven.plugins.annotations.LifecyclePhase
import org.apache.maven.plugins.annotations.Mojo
import org.apache.maven.plugins.annotations.Parameter
import org.apache.maven.plugins.annotations.ResolutionScope
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.slf4j.LoggerFactory
import java.io.File

/**
 * `mvn package -DskipTests yoriwake:fetch-map`: copies the maps another git worktree of this clone holds for
 * the module's Surefire and Failsafe executions, as Gradle's `yoriwakeFetchMaps` does ([WorktreeMaps]).
 * `-Dyoriwake.execution=<id>` copies one execution id's. It never fails the build: without a copy the next
 * run runs every test and records, as in any new worktree.
 */
@Mojo(name = "fetch-map", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
class FetchMapMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    @Parameter(defaultValue = "\${project}", readonly = true, required = true)
    private lateinit var project: MavenProject

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    override fun execute() {
        val log = LoggerFactory.getLogger(FetchMapMojo::class.java)
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val home = File(root, Recording.MAPS_HOME)
        Recording.ensureHome(home)
        val selection = Selection(session, root, log).also { it.requireUsableKey() }
        val module = ModuleSettings.of(project, session)
        val classpath = runCatching { project.testClasspathElements.map(::File) }.getOrDefault(emptyList())
        for (each in TestExecutions.of(session, listOf(project)).filter { execution == null || it.id == execution }) {
            val declined = DevelocityDetection.decline(project, each.execution, session)
                ?: Declines.of(project, each.plugin, each.execution, session)
                ?: BuildCache.decline(session)
            if (declined != null) {
                log.info("[yoriwake] ${each.name}: declined, ${declined.kind.token}: ${declined.detail}, so it has no map to copy")
                continue
            }
            val outcome = WorktreeMaps.fetch(MavenHost(root, home, each, selection, module, classpath))
            log.info("[yoriwake] ${each.name}: ${outcome.result.token}: ${outcome.reason}")
            outcome.notes.forEach { log.info("[yoriwake] ${each.name}: $it") }
        }
    }

    private inner class MavenHost(
        override val rootDir: File,
        home: File,
        private val each: TestExecutions.Found,
        private val selection: Selection,
        private val module: SettingValues,
        private val classpath: List<File>,
    ) : WorktreeMaps.Host {
        private val configuration = each.execution.configuration as? Xpp3Dom ?: Xpp3Dom("configuration")
        private val view: ClasspathView by lazy {
            classpathView(session, rootDir, project, classpath, configuration, each.plugin.artifactId == Recording.FAILSAFE)
        }
        override val mapDir = MapLocation.forTask(home, each.key)

        // The reactor's own directory in every worktree: Maven has no setting that moves it.
        override fun mapIn(top: File, linked: Boolean) = MapLocation.forTask(File(top, Recording.MAPS_HOME), each.key)
        override val excluded = WorkingTree.excluded(rootDir, session.allProjects.map { it.build.directory }) + Recording.BUILD_STATE
        override val workingDir: File get() = workingDirectory(project, session, configuration)
        override val runsTests: Boolean get() = runsTests(goalsOf(session), session.userProperties::getProperty)
        override val testWrittenPathsUnread: Boolean get() = module[SettingsCatalog.testWrittenPathsUnread]

        override fun environment(): Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules> =
            answeredEnvironment(session, project, rootDir, each, module, classpath, StrictStart.of(module))

        override fun ownClasses(): Pair<Collection<File>, Collection<File>> {
            // The goal can be asked for before the tests are compiled, and what they name is then not known.
            if (view.testOutputFiles().none(File::isDirectory)) throw NamedPlaces.Unread("the tests are not compiled here: run ${packaged("fetch-map")}")
            return TaskArtifacts(view.classpathFiles(), view.buildDirs.values, view.testOutputFiles()).let { it.ownRoots() to it.ownJars }
        }

        override fun leavesOutNested(source: File, path: String, copy: File): Boolean {
            val ignore = Settings.pathIgnoreOf(project, session, Settings.strictOf(project, session) ?: false)
            return WorktreeMaps.leavesOutNested(
                path, copy, rootDir, selection.declaration(ignore, emptySet(), emptyList()).rootedAt(source), view.handedPaths(),
                // Surefire declares no input files, so a run asks for none either.
                taskInputs = emptyList(),
                namedInClasses = DoctorGaps.namedInClasses(view.classpathFiles(), view.buildDirs.values, view.testOutputFiles(), rootDir),
            )
        }
    }
}
