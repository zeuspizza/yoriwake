package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import io.github.zeuspizza.yoriwake.gradle.report.loosenedTests
import io.github.zeuspizza.yoriwake.gradle.report.selectionShare
import io.github.zeuspizza.yoriwake.gradle.report.writeExplanation
import io.github.zeuspizza.yoriwake.gradle.report.writeUnanswered
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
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
import java.nio.file.Files
import java.util.Properties

/**
 * `mvn test-compile yoriwake:explain`: what `-Dyoriwake.select` would decide for each Surefire and
 * Failsafe execution of a module, as Gradle's `yoriwakeExplain` does, without running a test. It
 * takes the selecting run's steps on a copy of the map, so the map and its markers stay as they
 * were, and writes `explain.json` beside the map. `-Dyoriwake.execution=<id>` explains one execution id.
 */
@Mojo(name = "explain", defaultPhase = LifecyclePhase.NONE, requiresDependencyResolution = ResolutionScope.TEST, threadSafe = true)
class ExplainMojo : AbstractMojo() {

    @Parameter(defaultValue = "\${session}", readonly = true, required = true)
    private lateinit var session: MavenSession

    @Parameter(defaultValue = "\${project}", readonly = true, required = true)
    private lateinit var project: MavenProject

    /** Only the executions with this id; every one when unset. */
    @Parameter(property = "yoriwake.execution")
    private var execution: String? = null

    override fun execute() {
        Explaining(session, project).explainAll(execution, null)
    }
}

/**
 * The selecting run's steps for each Surefire and Failsafe execution of [project], on a copy of its
 * map, written as an explanation or, given a query, as that query's answer.
 */
internal class Explaining(private val session: MavenSession, private val project: MavenProject) {

    /** What a query adds and where it answers; null for an explanation. */
    class Query(
        val outputDir: File?,
        val asked: QueryInputs.Resolved,
        val limit: Int?,
        val base: String?,
    )

    private var query: Query? = null

    /**
     * Explains every execution, or only [execution]. With [query], resolved against the reactor's
     * sources by [resolve], answers it instead and returns each execution's name and answer file.
     */
    fun explainAll(execution: String?, resolve: ((Selection) -> Query)?): List<Pair<String, File>> {
        val answered = mutableListOf<Pair<String, File>>()
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val home = File(root, Recording.MAPS_HOME)
        val classpath = runCatching { project.testClasspathElements.map(::File) }.getOrDefault(emptyList())
        val selection = Selection(session, root, consoleLog)
        val ignore = Settings.pathIgnoreOf(project, session)
        if (ignore.notReadByTests.isNotEmpty()) consoleLog.warn(Settings.notReadByTestsDeprecation(project))
        val dependsOn = Settings.dependsOnOf(project, session, root, TestExecutions.of(session, session.allProjects).map { it.id }.toSet()) { consoleLog.warn(it) }
        query = resolve?.invoke(selection)
        for (each in TestExecutions.of(session, listOf(project)).filter { execution == null || it.id == execution }) {
            val mapDir = MapLocation.forTask(home, each.key)
            explain(each, mapDir, root, classpath, selection, ignore, dependsOn.filter { it.execution == each.id })
            // Named as the map is, by group, artifact and execution: two modules may share an artifactId.
            answered += each.name to QueryReport.fileFor(mapDir, query?.outputDir, mapDir.name)
        }
        return answered
    }

    private fun explain(
        each: TestExecutions.Found,
        mapDir: File,
        root: File,
        classpath: List<File>,
        selection: Selection,
        ignore: Settings.Ignore,
        dependsOn: List<Settings.DependsOn>,
    ) {
        val name = each.name
        // Declined as the build would decline it, in the same order, before any selection step.
        val agentGoal = each.ownAgentGoal.takeIf { JacocoAdoption.executions(project, it).isNotEmpty() }
            ?: JacocoAdoption.PREPARE_AGENT
        val declined = DevelocityDetection.decline(project, each.execution, session)
            ?: Declines.of(project, each.plugin, each.execution, session)
            ?: BuildCache.decline(session)
            ?: JacocoAdoption.decline(project, agentGoal, session)
        if (declined != null) {
            val reason = "declined, ${declined.kind.token}: ${declined.detail}"
            consoleLog.info("[yoriwake] $name would run everything: $reason")
            unanswered(mapDir, name, null, reason, declined.kind.token, selectable = false)
            return
        }
        // The run's own declines from the execution's configuration and classpath, asked where it asks them.
        val runDeclines = RunDeclines(session, Recording.ForkEnvironment(session, root))
        val configuration = each.execution.configuration as? Xpp3Dom ?: Xpp3Dom("configuration")
        // The JaCoCo agent's argLine exists only once a lifecycle phase ran its prepare-agent goal; a
        // goal invoked alone cannot tell a missing agent from one not yet prepared.
        val phased = session.goals.any { ':' !in it }
        val facts = runDeclines.facts(project, each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version, configuration, classpath)
            .let { if (phased) it else RunDeclines.Facts(it.framework, it.parallelism, agentMissing = false, it.fromRepository) }
        runDeclines.decline(project, facts, Settings.recordSequentiallyOf(project, session))?.let { (token, sentence) ->
            val reason = "declined, $sentence"
            consoleLog.info("[yoriwake] $name would run everything: $reason")
            unanswered(mapDir, name, null, reason, token, selectable = false)
            return
        }
        // The selecting steps write the change set and the capture markers beside the map they read.
        val copy = Files.createTempDirectory("yoriwake-explain").toFile()
        try {
            if (mapDir.isDirectory) mapDir.copyRecursively(copy, overwrite = true)
            val properties = Properties().apply { setProperty(AgentContract.MAP_DIR_PROPERTY, copy.path) }
            var worked: Triple<SelectingStep.Worked, String, Set<String>>? = null
            // Read as the selecting run reads it, so that a map it would refuse is refused here.
            val environment = runCatching {
                val configuration = (each.execution.configuration as? Xpp3Dom)?.let { Xpp3Dom(it) } ?: Xpp3Dom("configuration")
                // The run's configuration carries Surefire's default, which reads the `jvm` user property.
                if (configuration.getChild("jvm") == null) configuration.addChild(Xpp3Dom("jvm").apply { value = "\${jvm}" })
                val fork = Recording.ForkEnvironment(session, root)
                fork.of(
                    project, Recording.ForkEnvironment.Execution(each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version),
                    configuration, Recording.arguments(fork.resolved(project, fork.argLine(project, configuration)).orEmpty()),
                    Settings.environmentOf(project, session),
                )
            }.getOrNull()
            val fork = Recording.ForkEnvironment(session, root)
            // A Failsafe execution trusts no union: integration tests commonly drive an application
            // another JVM runs, which no union sees.
            val unionFilter = if (each.plugin.artifactId == Recording.FAILSAFE) UnionTrust.UNVETTED else Recording.unionFilterOf(
                each.execution.configuration as? Xpp3Dom, { fork.resolved(project, it) }, { Declines.property(project, session, it) },
            )
            selection.apply(
                name, copy, project.basedir.relativeTo(root).invariantSeparatorsPath,
                classpathView(
                    session, root, project, classpath, each.execution.configuration as? Xpp3Dom,
                    each.plugin.artifactId == Recording.FAILSAFE,
                ),
                environment = environment, undated = null, isolatedCapture = false,
                stamp = { error("an explanation writes no selection record") },
                stopsAfterFailure = true,
                properties = properties,
                explaining = true,
                listedName = mapDir.name,
                worked = { done, base, unedited -> worked = Triple(done, base, unedited) },
                narrowLineOnlyChanges = Settings.narrowLineOnlyChangesOf(project, session),
                unionFilter = unionFilter,
                ignore = ignore,
                stampedConstants = Settings.stampedConstantsOf(project, session),
                dependsOn = dependsOn,
                extraPaths = query?.asked?.paths.orEmpty(),
            )
            val refused = properties.getProperty(AgentContract.REFUSED_PROPERTY)
            val done = worked
            if (refused != null || done == null) {
                val reason = refused ?: "selection decided nothing for it"
                consoleLog.info("[yoriwake] $name would run everything: $reason")
                val kind = properties.getProperty(AgentContract.REFUSED_KIND_PROPERTY)
                unanswered(mapDir, name, done?.second, reason, kind)
                return
            }
            // From the last recording, so only where there is one.
            if (File(copy, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile) environment?.let { (_, rules) ->
                EnvironmentFingerprint.uncomparedReads(copy, rules).forEach { consoleLog.info("[yoriwake] $name: $it") }
            }
            val (step, base, unedited) = done
            val decision = FilterRule.decisionFrom(FilterRule.resolveInputs { properties.getProperty(it) }, copy)
            val strictness = Strictness.of(properties.getProperty(AgentContract.MODE_PROPERTY))
            query?.let { asked ->
                val answer = QueryAnswer.of(FilterRule.resolveInputs { properties.getProperty(it) }, decision,
                    MapReader.read(copy, unionFilter).entries().map { it.testId() })
                answer(mapDir, decided(name, base, asked, strictness, step.scoped, answer, classpath, properties, unedited, facts.framework == Audit.TaskFacts.PLATFORM))
                return
            }
            val safe = decision.safe()
            val loosened = if (safe == null) emptyList() else loosenedTests(MapReader.read(copy, unionFilter), safe, decision, decision.rules())
            writeExplanation(
                mapDir, name, base, step.scoped, step.established, decision, step.widening, step.capture, step.forcing,
                ignoredEvidence = PathIgnoreReport.evidence(step.scoped.ignore, mapDir),
                mode = strictness.token(),
                loosened = loosened,
            )
            if (decision.isFullRun) {
                consoleLog.info("[yoriwake] $name would run everything: ${decision.fullRunReason()}")
            } else {
                val known = decision.knownTests()
                val selected = decision.selectedCount()
                consoleLog.info("[yoriwake] $name would run $selected of $known known tests ${selectionShare(selected, known)}")
                if (strictness != Strictness.SAFE) {
                    consoleLog.info(
                        "[yoriwake] $name in optimistic mode leaves out ${loosened.size} tests the safe rule runs " +
                            "(pins and declared dependencies are judged when the tests run)"
                    )
                    loosened.forEach { (test, rules) -> consoleLog.info("[yoriwake]     $test ($rules)") }
                }
            }
        } finally {
            copy.deleteRecursively()
        }
    }

    private fun runCommand(): String = "mvn verify -D${SettingNames.SELECT}" + (query?.base?.let { " -D${SettingNames.BASE}=$it" } ?: "")

    /** Where every declined or refused outcome goes: `explain.json`, or a query's full-run answer. */
    private fun unanswered(mapDir: File, name: String, base: String?, reason: String, refusalKind: String?, selectable: Boolean = true) {
        val kind = Selector.Decision.FullRunKind.DAEMON_REFUSED
        if (query != null) answer(mapDir, everything(name, base, kind, reason, refusalKind, selectable))
        else writeUnanswered(mapDir, name, base.orEmpty(), kind, reason, refusalKind = refusalKind)
    }

    private fun everything(
        name: String,
        base: String?,
        kind: Selector.Decision.FullRunKind?,
        reason: String,
        refusalKind: String?,
        selectable: Boolean = true,
    ) = QueryReport.Answer(
        task = name, pluginVersion = McpJar.bundledVersion(), runCommand = runCommand(), base = base?.ifEmpty { null },
        selectable = selectable, fullRun = true, fullRunKind = kind?.token(), refusalKind = refusalKind, reason = reason,
        inputs = query?.asked?.inputs ?: QueryReport.Inputs(),
    )

    private fun decided(
        name: String,
        base: String,
        asked: Query,
        strictness: Strictness,
        scoped: io.github.zeuspizza.yoriwake.gradle.change.ScopedChange,
        answer: QueryAnswer,
        classpath: List<File>,
        properties: Properties,
        unedited: Set<String>,
        platform: Boolean,
    ): QueryReport.Answer {
        val everything = everything(name, base, null, "", null)
        val common = QueryReport.Answer(
            task = name, pluginVersion = everything.pluginVersion, runCommand = everything.runCommand, base = base,
            mode = strictness.token(), fullRun = false, inputs = asked.asked.inputs.withUnedited(unedited),
        )
        return QueryReport.decided(
            common, answer, scoped, listOfNotNull(project.build?.testOutputDirectory?.let(::File)), classpath,
            { it.name.startsWith("yoriwake-agent") },
            properties.getProperty(AgentContract.ALWAYS_RUN_PROPERTY)?.split(",")?.filter(String::isNotBlank).orEmpty(),
            platform = platform,
            classGranularity = false, limit = asked.limit,
        )
    }

    private fun answer(mapDir: File, answer: QueryReport.Answer) {
        val file = QueryReport.fileFor(mapDir, query?.outputDir, mapDir.name)
        QueryReport.write(file, answer)
        consoleLog.info("[yoriwake] ${answer.task}: ${QueryReport.summary(answer)} ($file)")
    }

    private companion object {
        val consoleLog = LoggerFactory.getLogger(ExplainMojo::class.java)
    }
}
