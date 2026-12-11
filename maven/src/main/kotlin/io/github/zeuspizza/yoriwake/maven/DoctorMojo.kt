package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorScan
import io.github.zeuspizza.yoriwake.gradle.report.buildLines
import io.github.zeuspizza.yoriwake.gradle.report.lines
import io.github.zeuspizza.yoriwake.gradle.report.write
import org.apache.maven.execution.MavenExecutionRequest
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
import java.util.Collections
import java.util.WeakHashMap

/**
 * `mvn yoriwake:doctor` (`mvn test-compile yoriwake:doctor` to see compiled resources): what yoriwake
 * will make of each Surefire and Failsafe execution of a module and what to change, as Gradle's
 * `yoriwakeDoctor` says it, without running a test. Writes nothing but `doctor.json` beside each
 * execution's map. `-Dyoriwake.execution=<id>` checks one execution id.
 */
@Mojo(name = "doctor", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
class DoctorMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    @Parameter(defaultValue = "\${project}", readonly = true, required = true)
    private lateinit var project: MavenProject

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    override fun execute() {
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val home = File(root, Recording.MAPS_HOME)
        val git = ChangeDetection.directRunner(root)
        val gitFacts = Doctor.git(git, session.userProperties.getProperty(SettingNames.BASE)?.let { ChangeDetection.Base(it, "-D${SettingNames.BASE}") })
        // Worked out and printed once per invocation, however many modules the goal runs in.
        // Keyed by the request, which every module's session shares however the build is threaded.
        val build = builds.computeIfAbsent(session.request) {
            val version = session.systemProperties.getProperty("maven.version") ?: "unknown"
            Doctor.build(
                host = Doctor.Host.MAVEN,
                version = version,
                floor = YoriwakeLifecycle.MAVEN_FLOOR,
                git = gitFacts,
                ci = Doctor.ciFiles(root, Doctor.Host.MAVEN),
                mapRoot = home,
                released = !YoriwakeLifecycle.PRE_RELEASE.matches(version) || YoriwakeLifecycle.allowsPreRelease(session),
                notAttached = notAttached(),
            ).also {
                Doctor.buildLines(it).forEach { line -> log.info("[yoriwake] $line") }
                // The replay walks history with Gradle's wrapper; there is no Maven replay to read or run.
                val asked = session.userProperties.getProperty(SettingNames.REPLAY) != null
                log.info(
                    "[yoriwake] " + (if (asked) "-D${SettingNames.REPLAY}: " else "") +
                        "the replay and the settings it recommends are Gradle-only for now; these are the quick checks",
                )
            }
        }
        val base = (gitFacts as? Doctor.Git.Checkout)?.base
        val changed = base?.let { runCatching { ChangeDetection.changedPaths(git, root, it) }.getOrNull() }
        val classpath = runCatching { project.testClasspathElements.map(::File) }
        val runDeclines = RunDeclines(session, Recording.ForkEnvironment(session, root))
        val sourceDirs = Selection(session, root, LoggerFactory.getLogger(DoctorMojo::class.java)).sourceDirs()
        // The JaCoCo agent's argLine exists only once a lifecycle phase ran its prepare-agent goal,
        // and the test resources a parallelism setting may sit in only once they are compiled.
        val phased = session.goals.any { ':' !in it }
        val uncompiled = !phased && !File(project.build.testOutputDirectory).isDirectory
        for (each in TestExecutions.of(session, listOf(project)).filter { execution == null || it.id == execution }) {
            val mapDir = MapLocation.forTask(home, each.key)
            // Declined as a run would decline it, in the same order.
            val agentGoal = each.ownAgentGoal.takeIf { JacocoAdoption.executions(project, it).isNotEmpty() }
                ?: JacocoAdoption.PREPARE_AGENT
            val declined = DevelocityDetection.decline(project, each.execution, session)
                ?: Declines.of(project, each.plugin, each.execution, session)
                ?: BuildCache.decline(session)
                ?: JacocoAdoption.decline(project, agentGoal, session)
            val configuration = each.execution.configuration as? Xpp3Dom ?: Xpp3Dom("configuration")
            val read = if (declined != null) null else runCatching {
                runDeclines.facts(project, each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version, configuration, classpath.getOrDefault(emptyList()))
                    .let { if (phased) it else RunDeclines.Facts(it.framework, it.parallelism, agentMissing = false, it.fromRepository) }
            }
            val facts = read?.getOrNull()
            // The run's own declines; in-JVM parallelism is left to the blocker, whose opt-in the doctor offers.
            val runDecline = facts?.let { runDeclines.decline(project, it, Settings.recordSequentiallyOf(project, session)) }
                ?.takeIf { (token, _) -> token != RefusalKind.IN_JVM_PARALLELISM.token }
            val scan = classpath.mapCatching { DoctorScan.scan(it) }
            val forcing = if (declined != null || runDecline != null || base == null || changed == null) null else runCatching {
                Doctor.forcing(root, mapDir, changed, sourceDirs, base)
            }
            val report = Doctor.task(
                Doctor.TaskFacts(
                    taskPath = each.name,
                    captureTask = "mvn verify",
                    scopeRefusal = declined,
                    testJava = testJava(configuration),
                    framework = facts?.framework,
                    parallelism = facts?.parallelism,
                    recordSequentially = Settings.recordSequentiallyOf(project, session),
                    narrowPlainRunners = false,
                    narrowDependencies = Settings.narrowDependenciesOf(project, session),
                    narrowLineOnlyChanges = Settings.narrowLineOnlyChangesOf(project, session),
                    scan = scan.getOrNull(),
                    scanFailure = scan.exceptionOrNull()?.toString(),
                    forcing = forcing?.getOrNull()?.first,
                    trackedEdits = forcing?.getOrNull()?.second,
                    forcingFailure = forcing?.exceptionOrNull()?.let { it.message ?: it.toString() }
                        ?: if (declined == null && runDecline == null && base != null && changed == null) "git could not list the changed paths" else null,
                    host = Doctor.Host.MAVEN,
                    runDecline = runDecline,
                    parallelismUnread = read?.exceptionOrNull()?.let { it.message ?: it.toString() }
                        ?: if (uncompiled) "the test resources are not compiled yet: run mvn test-compile yoriwake:doctor" else null,
                ),
                mapDir,
            )
            // Written before anything is logged, as the audit does.
            Doctor.write(mapDir, build, report)
            Doctor.lines(report).forEach { log.info("[yoriwake] $it") }
        }
    }

    /** Why yoriwake does nothing in this build, when the extension is missing or switched off. */
    private fun notAttached(): Doctor.Finding? = when {
        session.repositorySession.data.get(YoriwakeLifecycle.ATTACHED) != true -> Doctor.Finding(
            Doctor.Token.NOT_ATTACHED.token, Doctor.Severity.BLOCKS,
            "the yoriwake extension is not loaded, so nothing is recorded or selected in this build",
            "declare ${Settings.PLUGIN_KEY} with <extensions>true</extensions> in the POM's build plugins",
        )
        !Settings.of(session).enabled -> Doctor.Finding(
            Doctor.Token.NOT_ATTACHED.token, Doctor.Severity.BLOCKS,
            "yoriwake is switched off (${Settings.ENABLED} or <enabled>), so nothing is recorded or selected in this build",
        )
        else -> null
    }

    /** Maven's own JVM forks the tests unless the POM or the command line names another, whose version nobody read here. */
    private fun testJava(configuration: Xpp3Dom): Int? {
        val otherJdk = configuration.getChild("jvm") != null || Declines.property(project, session, "jvm") != null ||
            configuration.getChild("jdkToolchain")?.childCount?.let { it > 0 } == true ||
            project.getPlugin("org.apache.maven.plugins:maven-toolchains-plugin") != null
        return if (otherJdk) null else Runtime.version().feature()
    }

    private companion object {
        val builds: MutableMap<MavenExecutionRequest, Doctor.Build> = Collections.synchronizedMap(WeakHashMap())
    }
}
