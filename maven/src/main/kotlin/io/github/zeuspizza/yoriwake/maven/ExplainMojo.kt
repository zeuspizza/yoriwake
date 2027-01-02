package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.copyMap
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.SharedJvmAdvice
import io.github.zeuspizza.yoriwake.gradle.report.loosenedTests
import io.github.zeuspizza.yoriwake.gradle.report.testIdsOf
import io.github.zeuspizza.yoriwake.gradle.report.reachedByTests
import io.github.zeuspizza.yoriwake.gradle.report.UnmatchedDeclarations
import io.github.zeuspizza.yoriwake.gradle.report.selectionShare
import io.github.zeuspizza.yoriwake.gradle.report.writeExplanation
import io.github.zeuspizza.yoriwake.gradle.report.writeUnanswered
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.wiring.DeactivatedListener
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCode
import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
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
 * `mvn package -DskipTests yoriwake:explain`: what `-Dyoriwake.select` would decide for each Surefire and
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
internal class Explaining(
    private val session: MavenSession,
    private val project: MavenProject,
    /** What the change is compared with unless `-Dyoriwake.base` says, for answers that are listed on the console; null where they are not. */
    private val listedAgainst: String? = null,
) {

    /** What a query adds and where it answers; null for an explanation. */
    class Query(
        val outputDir: File?,
        val asked: QueryInputs.Resolved,
        val limit: Int?,
        val base: String?,
        /** The settings to decide besides the build's own, each on a copy of its own; null for none. */
        val variants: List<QueryReport.Variant>? = null,
        /** Whether [sections] is asked for. */
        val html: Boolean = false,
    )

    /** Each answer as its part of a page, in the executions' order; empty unless the query asks for one. */
    val sections = mutableListOf<QueryHtml.Section>()

    /** An answer that is to be listed. */
    class Listed(
        val answer: QueryReport.Answer,
        /** What narrows its run beside the POM, or null. */
        val filter: String?,
        /** Whether `mvn verify` comes to its execution. */
        val reached: Boolean,
    )

    val listed = mutableListOf<Listed>()

    private var query: Query? = null

    /** What narrows the current execution's run beside the POM; see [RunFilter]. */
    private var filter: String? = null

    /** Whether `mvn verify` comes to the current execution, and so keeps its map up to date. */
    private var reached = true

    /** Whether the current execution has no test, so that it executes nothing. */
    private var withoutTests = false

    /** The current execution's variant decisions, when its query asked for any. */
    private var variants: Map<String, QueryReport.VariantAnswer>? = null

    /**
     * Explains every execution, or only [execution]. With [query], resolved against the reactor's
     * sources by [resolve], answers it instead and returns each execution's name and answer file.
     */
    fun explainAll(execution: String?, resolve: ((Selection) -> Query)?): List<Pair<String, File>> {
        val answered = mutableListOf<Pair<String, File>>()
        val root = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
        val home = File(root, Recording.MAPS_HOME)
        Recording.ensureHome(home)
        val classpath = runCatching { project.testClasspathElements.map(::File) }.getOrDefault(emptyList())
        val selection = Selection(session, root, consoleLog, otherwiseAgainst = listedAgainst?.let { ChangeDetection.Base(it, "the default of yoriwake:related") }).also { it.requireUsableKey() }
        val module = ModuleSettings.of(project, session)
        // Read first, so a malformed entry fails before the deprecation below is warned about.
        module[SettingsCatalog.pathIgnore]
        if (module[SettingsCatalog.notReadByTests].isNotEmpty()) consoleLog.warn(Settings.notReadByTestsDeprecation(project))
        val dependsOn = Settings.dependsOnOf(project, session, root, TestExecutions.of(session, session.allProjects).map { it.id }.toSet()) { consoleLog.warn(it) }
        query = resolve?.invoke(selection)
        for (each in TestExecutions.of(session, listOf(project)).filter { execution == null || it.id == execution }) {
            val mapDir = MapLocation.forTask(home, each.key)
            explain(each, mapDir, root, classpath, selection, module, dependsOn.filter { it.execution == each.id })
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
        module: SettingValues,
        dependsOn: List<Settings.DependsOn>,
    ) {
        val name = each.name
        variants = null
        reached = each.inVerify
        withoutTests = query != null && (noTestsWritten(project, session, each.configuration) || noTestSources(project, session, each.configuration))
        val resolving = Recording.ForkEnvironment(session, root)
        val lastFailed = "${if (each.failsafe) "failsafe" else "surefire"}.runLastFailed"
        filter = RunFilter.of(
            session, project, each.plugin.artifactId,
            RunFilter.namedTests(session, project, each.plugin.artifactId, resolving.resolved(project, each.configuration.getChild("test")?.value)),
            // Without the reports, whether an earlier run failed is not known here.
            lastFailed = (resolving.resolved(project, each.configuration.getChild("runLastFailed")?.value) ?: Declines.property(project, session, lastFailed)).toBoolean(),
        )
        // Declined as the build would decline it, in the same order, before any selection step.
        val agentGoal = each.ownAgentGoal.takeIf { JacocoAdoption.executions(project, it).isNotEmpty() }
            ?: JacocoAdoption.PREPARE_AGENT
        val declined = DevelocityDetection.decline(project, each.execution, session)
            ?: Declines.of(project, each.plugin, each.execution, session)
            ?: BuildCache.decline(session)
            ?: JacocoAdoption.decline(project, agentGoal, session)
        if (declined != null) {
            val reason = "declined, ${declined.kind.token}: ${declined.detail}" + declined.remedy?.let { ". $it" }.orEmpty()
            consoleLog.info("[yoriwake] $name would run everything: $reason")
            unanswered(mapDir, name, null, reason, declined.kind.token, selectable = false)
            return
        }
        // The run's own declines from the execution's configuration and classpath, asked where it asks them.
        val runDeclines = RunDeclines(session, Recording.ForkEnvironment(session, root))
        val configuration = each.execution.configuration as? Xpp3Dom ?: Xpp3Dom("configuration")
        // The JaCoCo agent's argLine exists only once a lifecycle phase ran its prepare-agent goal; a
        // goal invoked alone cannot tell a missing agent from one not yet prepared.
        val facts = runDeclines.facts(
            project, each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version, configuration, classpath,
            each.plugin.dependencies.map { "${it.groupId}:${it.artifactId}" },
        )
            .let { if (agentPrepared(goalsOf(session), agentGoal)) it else it.copy(agentMissing = false) }
        runDeclines.decline(project, facts, module[SettingsCatalog.recordSequentially])?.let { (token, sentence) ->
            val reason = "declined, $sentence"
            consoleLog.info("[yoriwake] $name would run everything: $reason")
            unanswered(mapDir, name, null, reason, token, selectable = false)
            return
        }
        // Read as the selecting run reads it, so that a map it would refuse is refused here.
        val strictStart = StrictStart.of(module)
        var unseenStart: Pair<RefusalKind, String>? = null
        val environment = runCatching {
            answeredEnvironment(session, project, root, each, module, classpath, strictStart) { foreign -> unseenStart = strictStart.refusal(foreign) }
        }.getOrNull()
        // The goal's own switch is no part of the comparison, so a map that was recorded under it is said to be.
        ANSWER_SKIPS.filter { EnvironmentFingerprint.recordsProperty(mapDir, it) }.forEach {
            consoleLog.info("[yoriwake] $name: the map was recorded with -D$it given, so a selecting run without the same -D$it runs everything")
        }
        val listenerOff = if (!strictStart.nestedLauncher || facts.framework != Audit.TaskFacts.PLATFORM) null else
            runDeclines.deactivatedListener(project, each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version, configuration, classpath)
        val fork = Recording.ForkEnvironment(session, root)
        // A Failsafe execution trusts no union: integration tests commonly drive an application
        // another JVM runs, which no union sees.
        val unionFilter = if (each.plugin.artifactId == Recording.FAILSAFE) UnionTrust.UNVETTED else Recording.unionFilterOf(
            each.execution.configuration as? Xpp3Dom, { fork.resolved(project, it) }, { Declines.property(project, session, it) },
        )
        val view by lazy {
            classpathView(
                session, root, project, classpath, each.execution.configuration as? Xpp3Dom,
                each.plugin.artifactId == Recording.FAILSAFE,
            )
        }
        // The selecting run's steps on [copy], under [selection]'s mode: the properties they set and what they worked out.
        fun select(
            copy: File,
            selection: Selection,
            narrowLineOnlyChanges: Boolean,
            settings: io.github.zeuspizza.yoriwake.gradle.SettingValues = module,
        ): Pair<Properties, Triple<SelectingStep.Worked, String, Set<String>>?> {
            if (mapDir.isDirectory) copyMap(mapDir, copy)
            val properties = Properties().apply { setProperty(AgentContract.MAP_DIR_PROPERTY, copy.path) }
            var worked: Triple<SelectingStep.Worked, String, Set<String>>? = null
            selection.apply(
                name, copy, project.basedir.relativeTo(root).invariantSeparatorsPath, view,
                environment = environment, undated = null, isolatedCapture = false,
                stamp = { error("an explanation writes no selection record") },
                stopsAfterFailure = true,
                properties = properties,
                alwaysRun = module[SettingsCatalog.alwaysRun],
                explaining = true,
                listedName = mapDir.name,
                shownMapDir = mapDir,
                worked = { done, base, unedited -> worked = Triple(done, base, unedited) },
                narrowLineOnlyChanges = narrowLineOnlyChanges,
                unionFilter = unionFilter,
                unseenStart = unseenStart,
                module = settings,
                dependsOn = dependsOn,
                extraPaths = query?.asked?.paths.orEmpty(),
            )
            // A run's test JVM refuses this itself, where the build has not refused already.
            if (listenerOff != null && properties.getProperty(AgentContract.REFUSED_PROPERTY) == null) {
                properties.setProperty(AgentContract.REFUSED_PROPERTY, DeactivatedListener.reason(listenerOff))
                properties.setProperty(AgentContract.REFUSED_KIND_PROPERTY, RefusalKind.LISTENERS_DEACTIVATED.token)
            }
            return properties to worked
        }
        val narrowLineOnly = module[SettingsCatalog.narrowLineOnlyChanges]
        // Off the Platform only plain JUnit 4's own runners leave anything out, under `narrowPlainRunners`.
        val narrowsPlain = facts.judgesPlainRunners && module[SettingsCatalog.narrowPlainRunners]
        val runsEverything = "$name does not run on the JUnit Platform, so a selecting run runs every test"
            .takeUnless { facts.onPlatform || narrowsPlain }
        // The selecting steps write the change set and the capture markers beside the map they read.
        val copy = Files.createTempDirectory("yoriwake-explain").toFile()
        try {
            val (properties, worked) = select(copy, selection, narrowLineOnly)
            variants = query?.variants?.associate { variant ->
                // A closing variant's settings over the module's: its pathIgnore is the run's at that value.
                variant.name to decideVariant(
                    variant, { c, s, n -> select(c, s, n, variant.values(module)) }, selection, root, narrowLineOnly, unionFilter,
                    facts,
                )
            }
            val refused = properties.getProperty(AgentContract.REFUSED_PROPERTY)
            val done = worked
            // What a query says of each changed class: of a run that runs everything too, as that is when it is asked why.
            // It decides only where nothing has: a decision reads the whole map.
            fun changedCode(decided: Pair<Selector.Decision, QueryAnswer>? = null, runsEverything: Boolean = false): List<ChangedCode.Entry>? {
                if (query == null || done == null) return null
                val (decision, answer) = decided ?: runCatching {
                    val map = MapReader.read(copy, unionFilter).takeIf { it.isUsable } ?: return null
                    val inputs = FilterRule.resolveInputs { properties.getProperty(it) }
                    val decision = FilterRule.decisionFrom(inputs, copy)
                    decision to QueryAnswer.of(inputs, decision, map.entries().map { it.testId() })
                }.getOrNull() ?: return null
                return ChangedCode.judge(
                    name, mapDir, view, done.first, decision, answer, modulesOf(session, root),
                    { ChangeDetection.changedPaths(ChangeDetection.directRunner(root), root, it, Recording.buildOutput(session, root)) }, runsEverything,
                )
            }
            if (done?.first?.scoped?.change?.unmappablePaths.orEmpty().any { it.substringAfterLast('/') == "pom.xml" }) {
                consoleLog.info("[yoriwake] $name: a POM edit is judged here by its path alone; the selecting run may accept it by what it changes, and narrow")
            }
            if (refused != null || done == null) {
                val reason = refused ?: "selection decided nothing for it"
                consoleLog.info("[yoriwake] $name would run everything: ${RelatedRender.plain(reason)}")
                val kind = properties.getProperty(AgentContract.REFUSED_KIND_PROPERTY)
                unanswered(mapDir, name, done?.second, reason, kind, changedCode = changedCode())
                return
            }
            // From the last recording, so only where there is one.
            if (File(copy, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile) environment?.let { (_, rules) ->
                EnvironmentFingerprint.uncomparedReads(copy, rules).forEach { consoleLog.info("[yoriwake] $name: $it") }
            }
            val (step, base, unedited) = done
            // Asked of the module's own map: a reason names where it is, not where this copy was.
            MapReader.read(mapDir, unionFilter).takeUnless { it.isUsable }?.let { unusable ->
                consoleLog.info("[yoriwake] $name would run everything: ${unusable.unusableReason()}")
                unanswered(mapDir, name, base, unusable.unusableReason(), null, kind = Selector.Decision.FullRunKind.MAP_UNUSABLE)
                return
            }
            val decision = FilterRule.decisionFrom(FilterRule.resolveInputs { properties.getProperty(it) }, copy)
            val strictness = Strictness.of(properties.getProperty(AgentContract.MODE_PROPERTY))
            query?.let { asked ->
                if (runsEverything != null) {
                    answer(mapDir, everything(mapDir, name, base, null, runsEverything, null, changedCode = changedCode(runsEverything = true)))
                    return
                }
                val ids = MapReader.read(copy, unionFilter).entries().map { it.testId() }
                val answer = QueryAnswer.of(FilterRule.resolveInputs { properties.getProperty(it) }, decision, ids)
                answer(mapDir, decided(mapDir, name, base, asked, strictness, step.scoped, answer, classpath, properties, unedited, facts.onPlatform, scopedDependsOn(dependsOn).map { it.second }, ids, changedCode(decision to answer))) {
                    QueryHtml.changed(step.scoped, step.established, step.widening, decision, answer)
                }
                return
            }
            val safe = decision.safe()
            val map = MapReader.read(copy, unionFilter)
            val loosened = if (safe == null) emptyList() else loosenedTests(map, safe, decision, decision.rules())
            // Tags only a test JVM sees, so the last test run's; entries as the build declares them now.
            val unmatched = UnmatchedDeclarations.explain(
                name, dependsOn.filter { it.tests == null }.map { it.resolved to it.glob } + scopedDependsOn(dependsOn), mapDir, project.basedir.relativeTo(root).invariantSeparatorsPath,
                { ChangeDetection.rawGit(root, it) }, { consoleLog.warn(it) }, { consoleLog.info(it) },
                Recording.buildOutput(session, root),
            )
            writeExplanation(
                mapDir, name, base, step.scoped, step.established, decision, step.widening, step.capture, step.forcing,
                ignoredEvidence = PathIgnoreReport.evidence(step.scoped.ignore, mapDir, step.scoped.letterCase),
                mode = strictness.token(),
                loosened = loosened,
                reachedBy = reachedByTests(map, decision),
                unmatchedEntries = unmatched.entries,
                unmatchedTags = unmatched.tags,
            )
            if (decision.isFullRun) {
                consoleLog.info("[yoriwake] $name would run everything: ${decision.fullRunReason()}")
            } else if (runsEverything != null) {
                consoleLog.info("[yoriwake] $name would run everything: $runsEverything")
            } else {
                val known = decision.knownTests()
                val selected = decision.selectedCount()
                consoleLog.info("[yoriwake] $name would run $selected of $known known tests ${selectionShare(selected, known)}")
                if (narrowsPlain) {
                    consoleLog.info(
                        "[yoriwake] $name runs plain JUnit 4, which leaves out whole classes: every test of a class kept " +
                            "runs, so the run runs more than the count above"
                    )
                } else if (strictness == Strictness.SAFE) {
                    SharedJvmAdvice.line(name, SharedJvmAdvice.countsOf(decision, testIdsOf(map)), copy, Doctor.Host.MAVEN, wouldRun = true)
                        ?.takeIf { AdvisedOnce.first(session) }?.let(consoleLog::info)
                }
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

    /**
     * One variant's decision: the selecting steps again on a copy of their own, under the variant's
     * mode and flags, decided as a run with those flags would decide it. `narrowDependencies` is not
     * decided here: an explanation judges no dependency bump, so a build file's change forces as it
     * does without the setting.
     */
    private fun decideVariant(
        variant: QueryReport.Variant,
        select: (File, Selection, Boolean) -> Pair<Properties, Triple<SelectingStep.Worked, String, Set<String>>?>,
        selection: Selection,
        root: File,
        narrowLineOnly: Boolean,
        unionFilter: String?,
        facts: RunDeclines.Facts,
    ): QueryReport.VariantAnswer {
        val copy = Files.createTempDirectory("yoriwake-variant").toFile()
        try {
            val chosen = if (variant.optimistic) Selection(session, root, consoleLog, Strictness.OPTIMISTIC) else selection
            val (properties, worked) = select(copy, chosen, variant.narrowLineOnlyChanges || narrowLineOnly)
            val refused = properties.getProperty(AgentContract.REFUSED_PROPERTY)
            val ids = MapReader.read(copy, unionFilter).entries().map { it.testId() }
            if (refused != null || worked == null) {
                return QueryReport.VariantAnswer.everything(
                    Selector.Decision.FullRunKind.DAEMON_REFUSED.token(), refused ?: "selection decided nothing for it", ids.size,
                )
            }
            val narrowsPlain = facts.judgesPlainRunners &&
                (variant.narrowPlainRunners || ModuleSettings.of(project, session)[SettingsCatalog.narrowPlainRunners])
            if (!facts.onPlatform && !narrowsPlain) return QueryReport.VariantAnswer.everything(null, "the execution does not run on the JUnit Platform", ids.size)
            val decision = FilterRule.decisionFrom(FilterRule.resolveInputs { properties.getProperty(it) }, copy)
            return QueryReport.VariantAnswer.of(
                QueryAnswer.of(FilterRule.resolveInputs { properties.getProperty(it) }, decision, ids),
                worked.first.scoped,
                QueryScan.testClasses(listOfNotNull(project.build?.testOutputDirectory?.let(::File))),
                wholeClasses = !facts.onPlatform, mapIds = ids,
            )
        } finally {
            copy.deleteRecursively()
        }
    }

    private fun runCommand(): String = "mvn verify -D${SettingNames.SELECT}" + (query?.base?.let { " -D${SettingNames.BASE}=$it" } ?: "")

    /** Where every declined or refused outcome goes: `explain.json`, or a query's full-run answer. */
    private fun unanswered(
        mapDir: File,
        name: String,
        base: String?,
        reason: String,
        refusalKind: String?,
        selectable: Boolean = true,
        kind: Selector.Decision.FullRunKind = Selector.Decision.FullRunKind.DAEMON_REFUSED,
        changedCode: List<ChangedCode.Entry>? = null,
    ) {
        if (query != null) answer(mapDir, everything(mapDir, name, base, kind, reason, refusalKind, selectable, changedCode))
        else writeUnanswered(mapDir, name, base.orEmpty(), kind, reason, refusalKind = refusalKind)
    }

    private fun everything(
        mapDir: File,
        name: String,
        base: String?,
        kind: Selector.Decision.FullRunKind?,
        reason: String,
        refusalKind: String?,
        selectable: Boolean = true,
        changedCode: List<ChangedCode.Entry>? = null,
    ) = QueryReport.Answer(
        task = name, pluginVersion = McpJar.bundledVersion(), runCommand = runCommand(), base = base?.ifEmpty { null },
        // Whatever settled it: the done check judges from there what a module of a profile that is off missed.
        // Not of a map `mvn verify` leaves as it is, whose commit would stay behind for good.
        mapCommit = readCaptureStamp(mapDir).takeIf { selectable && reached },
        selectable = selectable, fullRun = true, fullRunKind = kind?.token(), refusalKind = refusalKind, reason = reason,
        inputs = query?.asked?.inputs ?: QueryReport.Inputs(),
        variants = variants ?: query?.variants?.associate {
            it.name to QueryReport.VariantAnswer.everything(kind?.token(), reason)
        },
        changedCode = changedCode ?: if (withoutTests) emptyList() else null,
    )

    private fun decided(
        mapDir: File,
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
        /** The execution's `dependsOn` entries scoped to tests, as written: judged when the tests run. */
        scopedDependsOn: List<String>,
        /** Every id of the map. */
        ids: List<String>,
        changedCode: List<ChangedCode.Entry>?,
    ): QueryReport.Answer {
        val everything = everything(mapDir, name, base, null, "", null)
        val common = QueryReport.Answer(
            task = name, pluginVersion = everything.pluginVersion, runCommand = everything.runCommand, base = base, mapCommit = everything.mapCommit,
            mode = strictness.token(), fullRun = false, inputs = asked.asked.inputs.withUnedited(unedited),
            variants = variants, narrowings = SettingsCatalog.narrowings(strictness.token(), ModuleSettings.of(project, session)[SettingsCatalog.narrowLineOnlyChanges]),
            changedCode = changedCode,
        )
        return QueryReport.decided(
            common, answer, scoped, listOfNotNull(project.build?.testOutputDirectory?.let(::File)), classpath,
            { it.name.startsWith("yoriwake-agent") },
            properties.getProperty(AgentContract.ALWAYS_RUN_PROPERTY)?.split(",")?.filter(String::isNotBlank).orEmpty(),
            platform = platform,
            classGranularity = false, limit = asked.limit, scopedDependsOn = scopedDependsOn,
            mapIds = ids, mainOutputs = listOfNotNull(project.build?.outputDirectory?.let(::File)),
        )
    }

    /** Each entry scoped to tests, its root-relative glob and its glob with its patterns as Gradle names it. */
    private fun scopedDependsOn(dependsOn: List<Settings.DependsOn>): List<Pair<String, String>> =
        dependsOn.filter { it.tests != null }.map { it.resolved to "${it.glob}{${it.tests!!.joinToString(",")}}" }

    private fun answer(mapDir: File, answer: QueryReport.Answer, classes: (() -> List<QueryHtml.ChangedClass>)? = null) {
        if (listedAgainst != null) {
            listed += Listed(answer, filter, reached)
            return
        }
        val file = QueryReport.fileFor(mapDir, query?.outputDir, mapDir.name)
        QueryReport.write(file, answer, filter)
        if (query?.html == true) {
            val git = ChangeDetection.directRunner(project.basedir)
            sections += runCatching { QueryHtml.section(answer, filter, classes?.invoke(), readCaptureStamp(mapDir)) { ChangeDetection.commitOf(git, it) } }.getOrElse {
                consoleLog.warn("[yoriwake] ${answer.task}: the page cannot show this answer: $it")
                QueryHtml.Section.notAnswered(answer.task)
            }
        }
        consoleLog.info("[yoriwake] ${answer.task}: ${QueryReport.summary(answer)} ($file)")
    }

    private companion object {
        val consoleLog = LoggerFactory.getLogger(ExplainMojo::class.java)
    }
}

/**
 * The environment a selecting run of [each] would start its test JVM in, for a goal that answers for that run and
 * was itself asked to run no test: the switches it is asked by are no part of the comparison. Under a setting on how
 * the JVM starts, [agents] is told the Java agents it was not reviewed with.
 */
internal fun answeredEnvironment(
    session: MavenSession, project: MavenProject, root: File, each: TestExecutions.Found, module: SettingValues, classpath: List<File>,
    strictStart: StrictStart, agents: (List<JavaAgents.Found>) -> Unit = {},
): Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules> {
    val configuration = (each.execution.configuration as? Xpp3Dom)?.let { Xpp3Dom(it) } ?: Xpp3Dom("configuration")
    // The run's configuration carries Surefire's default, which reads the `jvm` user property.
    if (configuration.getChild("jvm") == null) configuration.addChild(Xpp3Dom("jvm").apply { value = "\${jvm}" })
    val fork = Recording.ForkEnvironment(session, root)
    val execution = Recording.ForkEnvironment.Execution(each.plugin.artifactId == Recording.FAILSAFE, each.plugin.version)
    val arguments = Recording.arguments(fork.resolved(project, fork.argLine(project, configuration)).orEmpty())
    if (strictStart.names.isNotEmpty()) agents(fork.agents(project, configuration, arguments, classpath).foreign)
    return fork.of(
        project, execution, configuration, arguments,
        Settings.Environment.of(module, session).ignoring(ANSWER_SKIPS),
        classpath, strictStart, fork.origins(project),
    )
}
