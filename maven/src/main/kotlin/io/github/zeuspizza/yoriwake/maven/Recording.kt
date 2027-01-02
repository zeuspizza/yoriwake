package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.DecodeRun
import io.github.zeuspizza.yoriwake.gradle.capture.JUnitXmlFailures
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.StrictCapture
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.gradle.change.CaptureStart
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import io.github.zeuspizza.yoriwake.gradle.RunPlan
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.gradle.capture.ExtendedStamp
import io.github.zeuspizza.yoriwake.gradle.capture.JvmArgFiles
import io.github.zeuspizza.yoriwake.gradle.capture.MachineDefaults
import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.completeRecords
import io.github.zeuspizza.yoriwake.gradle.capture.StartOptions
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord
import io.github.zeuspizza.yoriwake.gradle.change.DependencyRule
import io.github.zeuspizza.yoriwake.gradle.change.InnerDirectories
import io.github.zeuspizza.yoriwake.gradle.change.ModulePath
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.CarriedCoverage
import io.github.zeuspizza.yoriwake.gradle.report.DeselectedXml
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.report.Outcomes
import io.github.zeuspizza.yoriwake.gradle.report.RunAnswers
import io.github.zeuspizza.yoriwake.gradle.wiring.ParallelismDetector
import io.github.zeuspizza.yoriwake.gradle.wiring.oneAtATime
import io.github.zeuspizza.yoriwake.gradle.wiring.parallelRefusalMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.pendingClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.wiring.pendingHead
import io.github.zeuspizza.yoriwake.gradle.wiring.ranMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.replaceWhole
import io.github.zeuspizza.yoriwake.gradle.wiring.undatedRunMarker
import java.util.concurrent.ConcurrentLinkedQueue
import org.apache.maven.execution.ExecutionEvent
import org.apache.maven.execution.MavenSession
import org.apache.maven.plugin.MojoExecution
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * A recording run on Maven: the wiring Gradle does at configuration and in its test task's `doFirst`,
 * done when Surefire's or Failsafe's mojo starts, and the decode Gradle's finalizer runs, done when it
 * ends, whether a test failed or not. Each execution has its own map, under the reactor root's
 * `.yoriwake/`, which survives `mvn clean`.
 */
internal class Recording(
    private val session: MavenSession,
    /** Every execution [YoriwakeLifecycle] left wired, by its key, with the scope the agent records under. */
    private val wired: Map<String, ScopeOutcome>,
    /** The packages the sources of the whole reactor declare; see [Run.loadedScope]. */
    private val reactorPackages: List<String>,
    private val addedAgent: AddedAgent.Argument,
) : ChainedListener.Hooks {

    /** The top of the reactor, where git runs and the maps live. */
    private val root: File = (session.request.multiModuleProjectDirectory ?: session.topLevelProject.basedir).absoluteFile
    private val home = File(root, MAPS_HOME)

    /** HEAD and its reflogs before anything compiled; null when git could not be read. */
    private val start: String? = runCatching { CaptureStart.read(root).encode() }.getOrNull()

    /** Per module, the phases this session ran: an execution needs `compile` and `test-compile`. */
    private val compiled = ConcurrentHashMap<String, MutableSet<String>>()

    /** What each started execution's decode reads back; `-T` starts and ends them on several threads. */
    private val running = ConcurrentHashMap<String, Run>()

    /** The summary files of the Failsafe executions of this run that may leave out every integration test. */
    private val narrowedSummaries: MutableSet<File> = ConcurrentHashMap.newKeySet()

    private class Run(
        val mapDir: File,
        val undatedReason: String?,
        /** What narrows this one run beside what the POM says of the execution; see [RunFilter]. */
        val filter: String?,
        val classpath: List<File>,
        val reports: File,
        val isolated: Boolean,
        val kind: RunPlan.Kind,
        /** The packages the agent instruments, as JaCoCo's `includes`: what the decode keeps. */
        val patterns: List<String>,
        /**
         * The packages the loaded-class union may speak for: those the reactor's sources declare, and
         * those compiled as the test JVMs start, which only a generated source may declare. The map
         * keeps them beside the union, so one recorded without a package says nothing about it.
         */
        val loadedScope: List<String>,
        /** The JaCoCo agent's scope as the fork is handed it, serialized; null when unreadable. */
        val effectiveScope: String?,
        /**
         * Why this run's loaded-class lists may not stand for the whole execution, or null when they
         * may; see [notWholeTaskOf].
         */
        val notWholeTask: String?,
        /** The digest of the execution's own test filter, or null when it has none; see [unionFilterOf]. */
        val unionFilter: String?,
        /** The build's own JaCoCo file, which this run's coverage is added to. */
        val hostCoverage: HostCoverage,
        /** Whether that file already held an earlier build's coverage, as JaCoCo appends without `clean`. */
        val afterEarlierCoverage: Boolean,
        /** Whether the build itself gives each test class a JVM of its own, in one word for a later run to compare. */
        val forking: String,
        /** The environment its test JVMs start with, for the variables their tests read; null when unreadable. */
        val environment: EnvironmentFingerprint.Handed?,
        /** The reports there before it ran, a crashed test JVM's dumps included; null when the reports cannot say what ran. */
        val reportsBefore: Map<String, Pair<Long, Long>>?,
        /** What Surefire or Failsafe does with a failure. */
        val failurePolicy: Outcomes.Policy,
        /** Whether Surefire would pass over a test JVM it killed at its time limit: with failures ignored, it only logs it. */
        val hidesATimeout: Boolean,
        /** Whether no test failed where the goal succeeds; see [ForkFailures.successMeansPassed]. */
        val successMeansPassed: Boolean,
        /** Whether `narrowPlainRunners` can leave out its plain JUnit 4 classes. */
        val judgesPlainRunners: Boolean,
        /** Under `reportDeselected`, the names its XML report gives tests; null without it, or where the report is not one to add to. */
        val reportNames: SurefireXmlNames?,
    )

    private val recorded = ConcurrentLinkedQueue<SettingsTable.Recorded>()
    /** By JaCoCo file: whether an earlier build's coverage was in it when this build's first run on it began. */
    private val coveredBefore = ConcurrentHashMap<String, Boolean>()
    private val recordedNothing = ConcurrentLinkedQueue<SettingsTable.Task>()

    /** What each setting would change here, once every execution ended, after a first recording; see [SettingsTable.afterRecording]. */
    fun settingsTable(): List<String> = if (recorded.isEmpty() || ReplayWiring.active(session)) emptyList()
    else SettingsTable.afterRecording(recorded.toList(), recordedNothing.toList(), Doctor.Host.MAVEN, session.request.degreeOfConcurrency)

    private val selection = Selection(session, root, log).also { it.validate() }

    /** Each module's settings for this invocation, each read on first ask. */
    private val modules = session.projects.associate { it.id to ModuleSettings.of(it, session) }

    private val compiledScope = CompiledScope(session)

    private fun settingsOf(project: MavenProject): SettingValues = modules[project.id] ?: ModuleSettings.of(project, session)

    init {
        // Each module's pinned tests, read before anything runs so that a pattern it cannot use fails the build.
        session.projects.forEach { settingsOf(it)[SettingsCatalog.alwaysRun] }
        // Each module's `pathIgnore` and `notReadByTests`, read now for the same reason.
        session.projects.forEach { settingsOf(it)[SettingsCatalog.pathIgnore] }
        session.projects.filter { settingsOf(it)[SettingsCatalog.notReadByTests].isNotEmpty() }
            .forEach { log.warn(Settings.notReadByTestsDeprecation(it)) }
    }

    /** Each module's `dependsOn`, read now for the same reason, against every test execution of the reactor. */
    private val dependsOn = TestExecutions.of(session, session.allProjects).map { it.id }.toSet().let { ids ->
        session.projects.associate { it.id to Settings.dependsOnOf(it, session, root, ids) { line -> log.warn(line) } }
    }

    init {
        // Each module's environment lists, read now for the same reason.
        session.projects.forEach { settingsOf(it)[SettingsCatalog.systemPropertyIgnore] }
    }
    private val pomTexts = PomTexts(session.projects)
    private val fork = ForkEnvironment(session, root, pomTexts)
    private val declines = RunDeclines(session, fork)

    private val earlier = EarlierExecutions(session, pomTexts)
    init {
        // Whether each module records one test at a time, read now for the same reason.
        session.projects.forEach { settingsOf(it)[SettingsCatalog.recordSequentially] }
    }
    private val captureForks = session.projects.associate { it.id to Settings.isolatedCaptureForksOf(it, session) }
    private val budgets = session.projects.associate { it.id to Settings.isolatedCaptureBudgetOf(it, session) }

    /**
     * Whether each module's test JVMs list the classes they load: on unless `loadedClassesStrict` or
     * `-Dyoriwake.internal.loaded=false`. Read now, so that a value meant as `false` but not one fails
     * the build instead of recording.
     */
    private val loaded = session.projects.associate { project ->
        project.id to (Declines.property(project, session, INTERNAL_LOADED)?.let { Settings.parseFlag("-D$INTERNAL_LOADED", it.trim()) } ?: true)
    }
    private val strictUnion = session.projects.associate { it.id to settingsOf(it)[SettingsCatalog.loadedClassesStrict] }

    init {
        // Anything else (`mvn compile`, `mvn clean`) leaves no file here.
        if (start != null && wired.isNotEmpty() && reachesTests(goalsOf(session))) startTree()
    }


    override fun started(event: ExecutionEvent) {
        val execution = event.mojoExecution ?: return
        if (PitestAnswer.isAsked(execution)) return handToPitest(event.project, execution)
        // Before yoriwake's own goals too: they judge the argLine a test JVM would get.
        if (readsAgent(execution)) addedAgent.give(event.project)
        // Read before wiring edits a configuration: an execution after this one compares it as the POM set it.
        val noted = earlier.noteOf(event.project, execution)
        try {
            startedTest(event, execution)
        } finally {
            if (noted != null) earlier.add(event.project, noted)
            if (isTestGoal(execution) && !running.containsKey(keyOf(event.project, execution))) addedAgent.withhold(event.project)
        }
    }

    /** The answer is the selecting run's, which has the agent; PIT, which reads Surefire's argLine, never gets it. */
    private fun handToPitest(project: MavenProject, execution: MojoExecution) {
        addedAgent.give(project)
        try {
            PitestAnswer.hand(session, project, execution, compiledHere(project))
        } finally {
            addedAgent.withhold(project)
        }
    }

    private fun readsAgent(execution: MojoExecution): Boolean =
        isTestGoal(execution) || "${execution.groupId}:${execution.artifactId}" == Settings.PLUGIN_KEY

    private fun startedTest(event: ExecutionEvent, execution: MojoExecution) {
        // Before the outcome is looked up: `verify` may be an execution of its own, which none is wired for.
        if (execution.artifactId == FAILSAFE && execution.goal == "verify" && summariesOf(event.project, execution).any { it in narrowedSummaries }) {
            execution.configuration = (execution.configuration ?: Xpp3Dom("configuration")).also(::allowNoTests)
            return
        }
        val key = keyOf(event.project, execution)
        val outcome = wired[key]
        if (outcome == null) {
            // Typed on the command line (`mvn surefire:test`): an execution the reactor did not declare.
            if (isTestGoal(execution)) {
                val name = nameOf(event.project, execution)
                log.warn(
                    if (!compiledHere(event.project)) "[yoriwake] $name: ${notCompiled(event.project)}"
                    else "[yoriwake] $name: an execution the POM does not declare captures nothing, and the map is left as it was"
                )
            }
            return
        }
        val skips = isTestGoal(execution) && skipsTests(event.project, execution, execution.configuration ?: Xpp3Dom("configuration"))
        // Its tests run whether or not it is declined, here or below, and the last run's failures are not theirs.
        if (isTestGoal(execution) && !skips) {
            runCatching { LastRun.fileIn(MapLocation.forTask(home, key)).delete() }
        }
        if (outcome is ScopeOutcome.NotApplied && isTestGoal(execution)) {
            if (skips) answerSkipped(event.project, execution) else answerDeclined(event.project, execution, outcome.kind.token)
        }
        // Failsafe's `verify` shares the execution, and its configuration has no argLine to wire.
        if (outcome is ScopeOutcome.NotApplied || !isTestGoal(execution)) return
        runCatching { wire(event.project, execution, key, outcome) }.onFailure {
            // No decode follows, and Maven's process may live on, as a daemon.
            runCatching { BuildsAtOnce.end(MapLocation.forTask(home, key)) }
            log.warn("[yoriwake] ${nameOf(event.project, execution)}: could not wire the run ($it); nothing is captured and the map is left as it was")
        }
    }

    override fun ended(event: ExecutionEvent, succeeded: Boolean) {
        val execution = event.mojoExecution ?: return
        val phase = execution.lifecyclePhase
        if (phase == "compile" || phase == "test-compile") {
            // A compile that failed built nothing to vouch for, even when `-fn` goes on.
            if (succeeded && !skipped(event.project, execution)) {
                // The compiler's goal says what it built: a build may compile its tests in the compile phase.
                val built = when {
                    execution.artifactId != "maven-compiler-plugin" -> phase
                    execution.goal == "testCompile" -> "test-compile"
                    execution.goal == "compile" -> "compile"
                    else -> null
                }
                if (built != null) compiled.computeIfAbsent(event.project.id) { ConcurrentHashMap.newKeySet() } += built
            }
            return
        }
        if (readsAgent(execution)) addedAgent.withhold(event.project)
        val key = keyOf(event.project, execution)
        val run = running.remove(key) ?: return
        // Before any goal that reads the file starts, whatever the decode then makes of the run.
        run.hostCoverage.restore(nameOf(event.project, execution), run.mapDir, log::info, log::warn)
        carryCoverage(event.project, execution, run)
        reportDeselected(event.project, execution, run)
        BuildsAtOnce.ended(run.mapDir, passed = if (!succeeded) false else true.takeIf { run.successMeansPassed })
        decode(event.project, execution, key, run, succeeded, event.exception)
    }

    /** Where whoever started this build reads what each execution answers; null when nobody asked. */
    private val runAnswers: File? = session.userProperties.getProperty(RunAnswers.PROPERTY)?.let(::File)

    private fun answerSkipped(project: MavenProject, execution: MojoExecution) {
        val by = RunFilter.switchedOff(session, project, execution.artifactId)
        answerNotRun(project, execution, if (by == null) RunAnswers.Why.SKIPPED else RunAnswers.Why.SWITCHED_OFF, by)
    }

    /** Its tests run without yoriwake's hand in them, but a filter of this run narrows them all the same. */
    private fun answerDeclined(project: MavenProject, execution: MojoExecution, kind: String) {
        if (runAnswers == null) return
        val configuration = execution.configuration ?: Xpp3Dom("configuration")
        val filter = RunFilter.of(
            session, project, execution.artifactId, namedTests(project, execution, configuration), lastFailed = runsLastFailed(project, execution, configuration),
        )
        // As this run has it: a profile may switch it on for a selecting run alone, which the query is not.
        val ignored = configuration.getChild("testFailureIgnore")?.value?.trim()?.takeUnless { it.isEmpty() || it == "\${maven.test.failure.ignore}" }
            ?.let { resolved(project, it) ?: it } ?: Declines.property(project, session, "maven.test.failure.ignore")
        if (filter == null) answerNotRun(project, execution, RunAnswers.Why.DECLINED, kind, ForkFailures.ignores(ignored))
        else answerNotRun(project, execution, RunAnswers.Why.FILTERED, filter)
    }

    /** One that cannot be left is missed by whoever asked, who then takes the execution for one that did not run. */
    private fun answerNotRun(project: MavenProject, execution: MojoExecution, why: RunAnswers.Why, by: String? = null, failuresIgnored: Boolean = false) {
        val name = nameOf(project, execution)
        runCatching { RunAnswers.notRun(runAnswers ?: return, MapLocation.sanitize(keyOf(project, execution)), name, why, by, failuresIgnored) }
            .onFailure { log.warn("[yoriwake] $name could not leave its answer in $runAnswers ($it)") }
    }

    private fun wire(project: MavenProject, execution: MojoExecution, key: String, outcome: ScopeOutcome) {
        val name = nameOf(project, execution)
        val mapDir = MapLocation.forTask(home, key)
        val configuration = execution.configuration ?: Xpp3Dom("configuration")
        // As the POM set it, before any edit below: a selecting run compares it with the capture's.
        val pomConfiguration = ForkEnvironment.canonical(configuration, fork.origins(project), BUILD_CONTROL.keys) { value -> fork.resolved(project, value) ?: value }
        val forking = "reuseForks=" + (parameter(project, configuration, "reuseForks", "reuseForks")?.trim() != "false")
        val host = fork.argLine(project, configuration)
        // Before any decline: the build's coverage check reads what a declined execution ran too.
        val compiledClasses = compiledScope.compiled(project, log::warn)
        val patterns = compiledScope.of(project, outcome, compiledClasses, listOf(host, toolOptionsOf(configuration), launcherOptionsOf(configuration)), log::warn)
        if (!compiledHere(project)) {
            log.warn("[yoriwake] $name: ${notCompiled(project)}")
            // Its tests run all the same, on what lies in `target`.
            return if (skipsTests(project, execution, configuration)) answerSkipped(project, execution) else answerDeclined(project, execution, NOT_COMPILED)
        }
        // Before the configuration is touched: a wiring that fails part-way must leave no earlier run's
        // file for the test JVM to read, which then refuses and runs every test.
        ChangeSetFile.runFile(mapDir).delete()
        ChangeSetFile.of(mapDir).delete()
        ChangeSetFile.sweep(mapDir)
        // Nothing runs, so nothing of the last run's is cleared and the map is not touched.
        if (skipsTests(project, execution, configuration)) return answerSkipped(project, execution)
        if (testsHere(project, session, configuration).noneCompiled()) {
            Audit.TaskFacts.recordNoTests(mapDir, true)
            log.info("[yoriwake] $name: no test classes here, so there is nothing to record")
            return answerNotRun(project, execution, RunAnswers.Why.NO_TEST_CLASSES)
        }
        val classpath = runCatching { project.testClasspathElements.map(::File) }.getOrDefault(emptyList())
        val facts = declines.facts(
            project, execution.artifactId == FAILSAFE, execution.version, configuration, classpath,
            execution.plugin.dependencies.map { "${it.groupId}:${it.artifactId}" }, running = true,
        )
        val inJvm = facts.parallelism
        val agentMissing = facts.agentMissing
        // For the audit, before the declines below, so a declined execution still says what it runs
        // on and why it was declined. A module from a repository is this invocation's, not the build's.
        val framework = facts.framework
        Audit.TaskFacts.write(mapDir, facts.reported, parallelism = inJvm, agentNotOnArgLine = agentMissing.takeIf { it })
        // Under recordSequentially on the JUnit Platform, a run asked only to record turns the engines'
        // parallel switches off, found or not, and any other run keeps them and captures nothing.
        val sequential = modules[project.id]?.get(SettingsCatalog.recordSequentially) == true
        val covered = sequential && framework == Audit.TaskFacts.PLATFORM
        val recordsSequentially = covered && selection.asksRecording
        val keepsParallelism = inJvm.takeIf { covered && !selection.asksRecording }
        declines.decline(project, facts, sequential)?.let { (token, sentence) ->
            log.warn("[yoriwake] $name declined, $sentence")
            return answerDeclined(project, execution, token)
        }
        configuration.getChild("parallel")?.value?.takeIf { framework == Audit.TaskFacts.PLATFORM && it.isNotBlank() && !it.startsWith("\${") }?.let {
            log.info("[yoriwake] $name: Surefire's parallel=$it applies to its JUnit 4.7 and TestNG providers only, and is ignored on the JUnit Platform")
        }
        ensureHome()
        val recordsDir = CoverageDecoder.recordsDir(mapDir)
        BuildsAtOnce.begin(mapDir)
        // An earlier run's, killed before its decode, would make this run's decode leave the map alone.
        val parallelMarker = parallelRefusalMarker(recordsDir)
        parallelMarker.delete()
        discardPrevious(mapDir, recordsDir, name)
        undatedRunMarker(recordsDir).delete()
        // Every run, recording or not, so an earlier run's lists never pass for this one's.
        val loadedDir = CoverageDecoder.loadedDir(mapDir)
        loadedDir.deleteRecursively()
        startReading(mapDir)

        val runFile = ChangeSetFile.runFile(mapDir)
        val properties = Properties().apply {
            setProperty(AgentContract.MAP_DIR_PROPERTY, mapDir.path)
            setProperty(AgentContract.BUILD_PROPERTY, ChangeSetFile.process)
            setProperty(AgentContract.RECORDS_DIR_PROPERTY, recordsDir.path)
            setProperty(AgentContract.CAPTURE_ROOT_PROPERTY, root.path)
            if (recordsLoaded(project)) setProperty(AgentContract.LOADED_DIR_PROPERTY, loadedDir.path)
            if (settingsOf(project)[SettingsCatalog.nativeReviewedStrict]) setProperty(AgentContract.NATIVE_REVIEWED_STRICT_PROPERTY, "true")
            if (settingsOf(project)[SettingsCatalog.nestedLauncherStrict]) setProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, "true")
            if (settingsOf(project)[SettingsCatalog.attributeReadsStrict]) setProperty(AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY, "true")
            if (settingsOf(project)[SettingsCatalog.jdkInternalsStrict]) setProperty(AgentContract.JDK_INTERNALS_STRICT_PROPERTY, "true")
            // Plain JUnit 4 is captured by rewriting its RunNotifier. Never beside the Platform: on a
            // Vintage JVM both paths would steal each other's coverage windows.
            if (facts.junit4Provider != null) setProperty(AgentContract.JUNIT4_HOOK_PROPERTY, "true")
            // Surefire has closed the channel by the time a test JVM would print its summary.
            setProperty(AgentContract.TALLY_BY_DECODE_PROPERTY, "true")
        }

        val agent = agentJar()
        // Surefire fills in the process when it forks. Spelled out, the argLine would differ on every
        // build, and Surefire names the statistics `runOrder=balanced` and `failedfirst` read after it.
        project.properties.setProperty(PROCESS_PROPERTY, ChangeSetFile.process)
        val ours = "-javaagent:${quoted(agent.path)} -D${AgentContract.HOST_PROPERTY}=${AgentContract.HOST_MAVEN} " +
            quoted("-D${AgentContract.RUN_FILE_PROPERTY}=${ChangeSetFile.runFile(mapDir, "@{$PROCESS_PROPERTY}").path}")
        child(configuration, "argLine").value = listOf(host, ours).filter(String::isNotEmpty).joinToString(" ")
        val isolated = Declines.property(project, session, SettingNames.ISOLATED_CAPTURE)
            ?.let { it.isEmpty() || it.equals("true", ignoreCase = true) } == true
        child(configuration, "additionalClasspathElements").addChild(Xpp3Dom("additionalClasspathElement").apply { value = agent.path })

        val ownReports = File(project.build.directory, if (execution.artifactId == FAILSAFE) "failsafe-reports" else "surefire-reports")
        val configuredReports = configuration.getChild("reportsDirectory")?.value?.takeIf(String::isNotBlank)
        // Null when it names a value that cannot be told here.
        val knownReports = if (configuredReports == null) ownReports else ReplayTrial.reportsDirectory(
            configuredReports, File(project.build.directory), project.basedir,
        ) { Declines.property(project, session, it) }
        val reports = knownReports ?: ownReports
        // One index listing for this execution's digests, never kept past it: a later execution reads afresh.
        val text = TrackedText(root, byBytes = settingsOf(project)[SettingsCatalog.lineEndingsStrict])
        // On the configuration as the POM set it, before the parallel switches below, so a flagged
        // selecting run, which keeps them on, compares equal to the capture.
        val origins = fork.origins(project)
        val protection = protectionOf(project)
        val environment = fingerprints(project, execution, mapDir, configuration, classpath, arguments(host.let { resolved(project, it).orEmpty() }), text, origins, protection)
        val named = namedTests(project, execution, configuration)
        val undated = named?.let { "the run was filtered with $it" } ?: undatedBy(project, execution, configuration, knownReports)
        val unionFilter = unionFilterOf(configuration, { resolved(project, it) }, { Declines.property(project, session, it) })
        val hostArguments = arguments(resolved(project, host).orEmpty())
        val inputs = File(mapDir, TestInputs.PENDING_FILE).let { pending ->
            pending.delete()
            runCatching {
                fork.testInputs(
                    project,
                    ForkEnvironment.Execution(execution.artifactId == FAILSAFE, execution.version, execution.artifactId, EarlierExecutions.dependenciesOf(execution)),
                    pomConfiguration, hostArguments, earlier.of(project), origins,
                )
            }
                .onFailure { log.debug("[yoriwake] ${project.artifactId}: no test inputs recorded ($it)") }.getOrNull()
                ?.also { view -> environment?.let { (_, rules) -> runCatching { TestInputs.writePending(mapDir, view, rules, protection, text.byBytes) } } }
        }
        runCatching { ValueDigests.writeNoted(mapDir, protection) }
        val identities = moduleIdentities(project)
        recordClasspath(project, mapDir, classpath, identities, properties)
        val narrowDependencies = settingsOf(project)[SettingsCatalog.narrowDependencies]
        val dependencies = DependencyRule.Context(
            git = selection.git,
            raw = { ChangeDetection.rawGit(root, it) },
            current = { ClasspathRecord.of(classpath, identities, session.allProjects.map { it.build.directory }, root, dependencyHomes(session)) },
            jvmArguments = { forkSystemProperties(project, execution, configuration).map { valueOf(project, it) } + hostArguments },
            modulePath = {
                // Surefire puts there what the declared module requires, whatever gives that library its name.
                if (onModulePath(project, execution, configuration, hostArguments)) ModulePath.Libraries.ANY else ModulePath.Libraries.NONE
            },
            configurations = { null },
            ownBuildFile = { path -> path in poms() },
            buildDirs = session.allProjects.map { File(it.build.directory) },
            maven = DependencyRule.Maven(
                poms = { poms() },
                outsideParent = {
                    session.allProjects.any { module ->
                        val parent = module.parent ?: return@any false
                        parent.file?.absoluteFile?.startsWith(root.absoluteFile) != true
                    }
                },
            ),
            effectBuildFiles = generateSequence(project) { it.parent }.mapNotNull { it.file }
                .mapNotNull { pom -> pom.absoluteFile.relativeToOrNull(root.absoluteFile)?.invariantSeparatorsPath }.toSet(),
            narrowDependencies = narrowDependencies,
            effect = {
                val rules = environment?.second
                if (inputs == null || rules == null) DependencyRule.Effect.Unrecorded("what the test execution runs its tests with could not be read")
                else DependencyRule.effectOf(null, TestInputs.check(mapDir, inputs, rules))
            },
        )
        val kind = selection.apply(
            name, mapDir, project.basedir.relativeTo(root).invariantSeparatorsPath, view(project, execution, classpath, configuration),
            environment, undated, isolated,
            stamp = {
                val extended = if (!settingsOf(project)[SettingsCatalog.complementStampStrict]) null else ExtendedStamp.Source(
                    mapDir, root, workingDirectory(project, session, configuration).takeIf(::isKnown),
                    classpath, environment?.first, environment?.second, protectionOf(project),
                )
                stampOf(project, execution, key, mapDir, configuration, classpath, hostArguments, text, origins, extended = extended)
            },
            stopsAfterFailure = parameter(
                project, configuration, "skipAfterFailureCount",
                if (execution.artifactId == FAILSAFE) "failsafe.skipAfterFailureCount" else "surefire.skipAfterFailureCount",
            )
                ?.toIntOrNull()?.let { it > 0 } == true,
            properties = properties,
            alwaysRun = modules[project.id]?.get(SettingsCatalog.alwaysRun).orEmpty(),
            unionFilter = failsafeDoubt(execution)?.let { UnionTrust.UNVETTED } ?: unionFilter,
            namedTests = named?.let { "tests were named with $it" },
            text = text,
            dependencies = dependencies,
            unseenStart = StrictStart.of(settingsOf(project)).takeIf { it.names.isNotEmpty() }
                ?.refusal(fork.agents(project, configuration, hostArguments, classpath).foreign),
            module = settingsOf(project),
            narrowLineOnlyChanges = settingsOf(project)[SettingsCatalog.narrowLineOnlyChanges],
            dependsOn = dependsOn[project.id].orEmpty().filter { it.execution == execution.executionId },
        )
        // A selecting or complement execution may leave out every test, which Surefire would otherwise fail on.
        if (kind == RunPlan.Kind.SELECT || kind == RunPlan.Kind.COMPLEMENT) {
            // A refused one, or a selection with no map, leaves nothing out: a run with no test, or a summary of none, is the build's own.
            val leavesOut = kind == RunPlan.Kind.COMPLEMENT || !MapReader.noMap(mapDir)
            if (leavesOut && properties.getProperty(AgentContract.REFUSED_PROPERTY) == null) {
                allowNoTests(configuration)
                if (execution.artifactId == FAILSAFE) narrowedSummaries += summariesOf(project, execution)
            }
            if (runsOnlyLastFailed(project, execution, configuration, knownReports)) {
                log.info("[yoriwake] $name: runLastFailed is set, so only the tests that failed last time run, of those this run would")
            }
        }
        // Its extension has Surefire and Failsafe list the ids of the tests that ran, and makes the image from them.
        if ((kind == RunPlan.Kind.SELECT || kind == RunPlan.Kind.COMPLEMENT) && project.getPlugin(GRAALVM_PLUGIN) != null) {
            properties.setProperty(AgentContract.NATIVE_TEST_IDS_PROPERTY, "true")
        }
        val reportNames = if (kind == RunPlan.Kind.SELECT) reportNamesOf(name, project, execution, configuration, knownReports) else null
        if (reportNames != null) properties.setProperty(AgentContract.REPORT_DESELECTED_PROPERTY, "true")
        // Only once the kind is known: a run that stays selecting or complementing keeps the build's forks,
        // and so does one that keeps its in-JVM parallelism, which captures nothing.
        if (isolated && keepsParallelism == null && (kind == RunPlan.Kind.RECORD || kind == RunPlan.Kind.OBSERVE)) {
            // A JVM per test class, as Gradle's forkEvery=1: a static a class built is never seen by the next.
            child(configuration, "reuseForks").value = "false"
            captureForks[project.id]?.let { raiseForks(name, project, configuration, it.resolve()) }
        }
        if (!isolated && budgets[project.id] != null && (kind == RunPlan.Kind.RECORD || kind == RunPlan.Kind.OBSERVE)) {
            log.info(
                "[yoriwake] $name: -D${SettingNames.ISOLATED_CAPTURE_BUDGET} is Gradle-only for now, so this run " +
                    "records every test class in shared JVMs"
            )
        }
        if (kind == RunPlan.Kind.SELECT || kind == RunPlan.Kind.OBSERVE) narrowPlainRunners(name, project, facts, kind, properties)
        if (recordsSequentially) recordOneAtATime(name, mapDir, configuration, properties, inJvm)
        keepsParallelism?.let { keepParallelism(name, mapDir, parallelMarker, properties, it) }
        execution.configuration = configuration
        // Before the run file, which switches the capture on: should this fail, nothing is captured.
        val hostCoverage = HostCoverage.of(session, project, configuration, host, mapDir)
        writeAtomically(runFile, buildString {
            properties.stringPropertyNames().sorted().forEach { append(escape(it)).append('=').append(escape(properties.getProperty(it))).append('\n') }
            append(AgentContract.RUN_FILE_END).append('\n')
        })
        // Every place an agent reaches the fork from, so that two of them read as no scope at all.
        val scope = EffectiveScope.fromAgentArguments(
            hostArguments + arguments(resolved(project, toolOptionsOf(configuration)).orEmpty()) +
                arguments(resolved(project, launcherOptionsOf(configuration)).orEmpty())
        )
        fun count(name: String, of: Xpp3Dom = configuration): Int =
            parameter(project, of, name, "${if (execution.artifactId == FAILSAFE) "failsafe" else "surefire"}.$name")?.toIntOrNull() ?: 0
        // As the goal reads it: the POM's value, as far as it resolves, else the user property, which the
        // goal's own default names.
        fun written(name: String, property: String): String? =
            configuration.getChild(name)?.value?.trim()?.takeUnless { it.isEmpty() || it == "\${$property}" }?.let { resolved(project, it) ?: it }
                ?: Declines.property(project, session, property)
        running[key] = Run(
            mapDir, undated,
            RunFilter.of(session, project, execution.artifactId, named, lastFailed = runsOnlyLastFailed(project, execution, configuration, knownReports)),
            classpath, reports, isolated && kind != RunPlan.Kind.SELECT, kind, patterns,
            InstrumentationScope.ownedPackages(reactorPackages, compiledClasses.packages), scope?.serialize(), notWholeTaskOf(project, execution, undated), unionFilter,
            hostCoverage, coveredBefore.computeIfAbsent(hostCoverage.path) { hostCoverage.olderThan(session.request.startTime.time) }, forking, environment?.let { (view, rules) -> EnvironmentFingerprint.Handed(view, rules) },
            reportsNow(project, session, configuration, knownReports),
            Outcomes.Policy(
                stopsAfter = count("skipAfterFailureCount"), retries = count("rerunFailingTestsCount") > 0,
                repeats = count("rerunFailingTestsCount"),
                // Failsafe's is `verify`'s, another execution perhaps, which fails the build once this one passed.
                failsOnRetryPass = (configurationsOf(project, execution) + configuration).any { count("failOnFlakeCount", it) > 0 },
            ),
            hidesATimeout = ForkFailures.hidesATimeout(
                written("testFailureIgnore", "maven.test.failure.ignore"), written("forkedProcessTimeoutInSeconds", "surefire.timeout"),
            ),
            successMeansPassed = ForkFailures.successMeansPassed(
                execution.artifactId == FAILSAFE, written("testFailureIgnore", "maven.test.failure.ignore"),
            ),
            judgesPlainRunners = facts.judgesPlainRunners,
            reportNames = reportNames,
        )
        // As on Gradle, a run that records nothing is not instrumented either; an agent of the build's own stays.
        if (properties.getProperty(AgentContract.RECORDS_DIR_PROPERTY).isNullOrEmpty()) addedAgent.withhold(project)
    }

    /**
     * Under `narrowPlainRunners`, a plain JUnit 4 execution on Surefire's JUnit 4 provider judges
     * each class in the test JVM with its runner; nothing is decided here. The JUnit 4.7 provider
     * filters descriptions, not runners, so there every test runs.
     */
    private fun narrowPlainRunners(name: String, project: MavenProject, facts: RunDeclines.Facts, kind: RunPlan.Kind, properties: Properties) {
        val provider = facts.junit4Provider ?: return
        if (settingsOf(project)[SettingsCatalog.narrowPlainRunners] != true) return
        val selecting = kind == RunPlan.Kind.SELECT && properties.getProperty(AgentContract.REFUSED_PROPERTY) == null
        if (!facts.judgesPlainRunners) {
            if (selecting) {
                log.info(
                    "[yoriwake] $name runs plain JUnit 4 on Surefire's $provider provider, which narrowPlainRunners " +
                        "does not cover, so selection runs every test."
                )
            }
            return
        }
        properties.setProperty(AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY, AgentContract.NARROW_PLAIN_JUNIT4)
        if (selecting) {
            log.info(
                "[yoriwake] $name runs plain JUnit 4, so selection leaves out whole classes, and only " +
                    "those whose runner runs exactly the class's own methods."
            )
        }
    }

    /**
     * Whether the fork may take libraries from the module path: Surefire puts them there, unless
     * `useModulePath` is false, when the tests or what it takes as the main classes declare a module.
     * Failsafe takes the module's jar for the latter, to which a plugin may add the descriptor.
     */
    private fun onModulePath(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom, arguments: List<String>): Boolean {
        fun configured(name: String) = resolved(project, configuration.getChild(name)?.value)
        fun environment(name: String) = configuration.getChild("environmentVariables")?.getChild(name)?.value?.let { resolved(project, it) }
            ?: System.getenv(name)
        if (ModulePath.asked(arguments, ::environment)) return true
        val failsafe = execution.artifactId == FAILSAFE
        val uses = configured("useModulePath")
            ?: Declines.property(project, session, if (failsafe) "failsafe.useModulePath" else "surefire.useModulePath")
        if (uses?.trim().equals("false", ignoreCase = true)) return false
        fun directory(path: String) = File(path).let { if (it.isAbsolute) it else File(project.basedir, path) }
        val tests = directory(configured("testClassesDirectory") ?: project.build.testOutputDirectory)
        val main = configured("classesDirectory")?.let(::directory)
            ?: project.artifact?.file?.takeIf { failsafe && it.isFile }
            ?: directory(project.build.outputDirectory)
        return ModulePath.declares(listOf(tests, main))
    }

    /** Each module's POM and its parents', those that lie in the checkout; not an imported BOM. */
    private fun poms(): List<String> =
        session.allProjects.flatMap { module -> generateSequence(module) { it.parent }.mapNotNull { it.file } }
            .mapNotNull { pom -> pom.absoluteFile.relativeToOrNull(root.absoluteFile)?.invariantSeparatorsPath }
            .filterNot { it.startsWith("..") }.distinct()

    /**
     * Each library module file of [project]'s resolved test classpath, with its identity, as the Gradle
     * plugin names them: `groupId:artifactId`, then `:classifier` and `@extension` when not a plain jar.
     */
    private fun moduleIdentities(project: MavenProject): Map<File, String> =
        project.artifacts.orEmpty().mapNotNull { artifact ->
            val file = artifact.file ?: return@mapNotNull null
            val extension = artifact.artifactHandler?.extension ?: file.extension
            val classifier = artifact.classifier.orEmpty()
            file.absoluteFile to "${artifact.groupId}:${artifact.artifactId}" +
                (if (classifier.isEmpty()) "" else ":$classifier") + (if (extension == "jar") "" else "@$extension")
        }.toMap()

    /**
     * The resolved test classpath, for the decode to keep beside the map, and the library jars on it,
     * for the agent to tell their touches apart; see [ClasspathRecord]. None recorded leaves a later
     * bump forcing until a capture records one.
     */
    private fun recordClasspath(project: MavenProject, mapDir: File, classpath: List<File>, identities: Map<File, String>, properties: Properties) {
        val modules = File(mapDir, ClasspathRecord.MODULES_FILE)
        ClasspathRecord.pending(mapDir).delete()
        ClasspathRecord.pendingDirs(mapDir).delete()
        modules.delete()
        properties.setProperty(AgentContract.JAR_MODULES_PROPERTY, modules.path)
        runCatching {
            val record = ClasspathRecord.of(classpath, identities, session.allProjects.map { it.build.directory }, root, dependencyHomes(session))
            ClasspathRecord.write(ClasspathRecord.pending(mapDir), ClasspathRecord.pendingDirs(mapDir), record)
            ClasspathRecord.writeModules(modules, record)
        }.onFailure { log.debug("[yoriwake] ${project.artifactId}: no resolved classpath recorded ($it)") }
        val inner = File(mapDir, InnerDirectories.FILE)
        inner.delete()
        if (!settingsOf(project)[SettingsCatalog.aliasReadsStrict]) return
        properties.setProperty(AgentContract.INNER_DIRECTORIES_PROPERTY, inner.path)
        // None listed: the test JVM counts as having read every file.
        InnerDirectories.record(mapDir, classpath, session.allProjects.map { it.build.directory }, root, dependencyHomes(session))?.let { log.debug("[yoriwake] ${project.artifactId}: the directories of its classpath could not be listed ($it)") }
    }

    private fun carriedDir(project: MavenProject, execution: MojoExecution) =
        File(carriedDirs(project).first { (it.name == "failsafe") == (execution.artifactId == FAILSAFE) }, execution.executionId)

    /** Under `reportDeselected`, how the execution's XML report names tests; null, and said, where it has none or names them otherwise. */
    private fun reportNamesOf(name: String, project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom, reports: File?): SurefireXmlNames? {
        if (!settingsOf(project)[SettingsCatalog.reportDeselected]) return null
        val why = SurefireXmlNames.unfit(configuration, reports != null, reportsNow(project, session, configuration, reports) != null) { resolved(project, it) }
        if (why != null) {
            log.info("[yoriwake] $name: the tests this run leaves out are not added to its XML report: $why")
            return null
        }
        return SurefireXmlNames(execution.version, parameter(project, configuration, "reportNameSuffix", "surefire.reportNameSuffix")?.takeIf(String::isNotEmpty))
    }

    /** Adds the tests the run left out to the execution's own XML report; Failsafe's summary, which `verify` reads, stays as it is. */
    private fun reportDeselected(project: MavenProject, execution: MojoExecution, run: Run) {
        val names = run.reportNames ?: return
        val name = nameOf(project, execution)
        runCatching {
            DeselectedXml.write(
                DeselectedXml.Run(
                    run.mapDir, SelectionRecord.runToken(run.mapDir), run.reports, session.request.startTime.time,
                    names::caseOf, File(carriedDir(project, execution), REPORTS_FILE), removesOutdated = true,
                )
            )
        }.onSuccess { outcome -> outcome?.lines(name)?.forEach(log::info) }
            .onFailure { log.warn("[yoriwake] $name: could not add the tests this run left out to its XML report ($it)") }
    }

    /** Under `carryCoverage`, writes what the tests a selecting run left out covered, beside the build's own JaCoCo file. */
    private fun carryCoverage(project: MavenProject, execution: MojoExecution, run: Run) {
        // The safe rule's alone, and only for a build that has a report to complete.
        if (run.kind != RunPlan.Kind.SELECT || selection.optimistic || JacocoAdoption.isAdded(project) || !settingsOf(project)[SettingsCatalog.carryCoverage]) return
        // It recorded, so it ran every test.
        if (completeRecords(CoverageDecoder.recordsDir(run.mapDir)).isNotEmpty() && BuildsAtOnce.other(run.mapDir) == null) return
        val name = nameOf(project, execution)
        val dir = carriedDir(project, execution)
        runCatching {
            CarriedCoverage.write(
                CarriedCoverage.Run(
                    run.mapDir, SelectionRecord.runToken(run.mapDir), run.hostCoverage.written(ranMarker(CoverageDecoder.recordsDir(run.mapDir)).lastModified()),
                    view(project, execution, run.classpath, execution.configuration).capturingJacocoVersion(), run.unionFilter, run.forking,
                    run.effectiveScope?.let(EffectiveScope::parse),
                    listOf(File(project.build.testOutputDirectory)),
                    holdsEarlier = run.afterEarlierCoverage,
                    classes = artifactsOf(project, run)::visitMainClasses,
                ),
                dir,
            )
        }.onSuccess { outcome -> CarriedCoverage.line(name, outcome, dir)?.let(log::info) }
            .onFailure { log.warn("[yoriwake] $name: could not carry the coverage of the tests this run left out ($it)") }
    }

    private fun artifactsOf(project: MavenProject, run: Run) =
        TaskArtifacts(run.classpath, session.allProjects.map { it.build.directory }, listOf(File(project.build.testOutputDirectory)))

    private fun decode(project: MavenProject, execution: MojoExecution, key: String, run: Run, succeeded: Boolean, failure: Throwable?) {
        val patterns = run.patterns.map(EffectiveScope::prefixOf).filter(String::isNotEmpty).distinct()
        val classpath = run.classpath
        // For the table of settings alone: what cannot be read of the execution costs the table, not the map.
        val tableTask = runCatching {
            SettingsTable.Task(
                nameOf(project, execution), run.mapDir, SettingsTable.On.of(settingsOf(project), selection.optimistic),
                run.judgesPlainRunners, Declines.forksOf(project, session, execution.configuration ?: Xpp3Dom("configuration")),
            )
        }.getOrNull()
        val noneReported = { run.reportsBefore != null && run.reportsBefore == reportsNow(project, session, execution.configuration, run.reports) }
        DecodeRun(
            taskPath = nameOf(project, execution),
            patterns = patterns,
            selecting = run.kind == RunPlan.Kind.SELECT,
            observing = run.kind == RunPlan.Kind.OBSERVE,
            asksSelection = selection.asksSelection,
            complementing = run.kind == RunPlan.Kind.COMPLEMENT,
            wholeTask = run.notWholeTask == null,
            loadedScope = run.loadedScope,
            datesTheMap = run.undatedReason == null,
            undatedReason = run.undatedReason.orEmpty(),
            effectiveScope = run.effectiveScope,
            isolated = run.isolated,
            scheduleSet = selection.schedules,
            rootDir = root,
            mapDir = run.mapDir,
            projectDir = project.basedir.relativeTo(root).invariantSeparatorsPath,
            facts = view(project, execution, classpath, execution.configuration),
            taskArtifacts = { artifactsOf(project, run) },
            keepsProbesUnder = run.forking.takeIf { settingsOf(project)[SettingsCatalog.carryCoverage] && !JacocoAdoption.isAdded(project) },
            junitXml = run.reports,
            unionDiscarded = if (execution.artifactId == FAILSAFE) "Changes to code no test executes run its integration tests."
            else "Changes to code no test executes will force a full run until a capture of the whole execution keeps one.",
            buildState = { isBuildState(it) },
            buildOutput = buildOutput(session, root),
            logger = object : DecodeRun.Log {
                override fun lifecycle(message: String) = log.info(message)
                override fun warn(message: String) = log.warn(message)
                override fun info(message: String) = log.debug(message)
            },
            optimistic = run.kind == RunPlan.Kind.SELECT && selection.optimistic,
            fullRunPolicy = selection.fullRunPolicy,
            // A Failsafe execution keeps no union by design: saying so on every verify tells the
            // user nothing they can act on. The union is still discarded (wholeTask is false).
            notWholeTask = run.notWholeTask.takeIf { it != failsafeDoubt(execution) }.orEmpty(),
            unionFilter = run.unionFilter,
            listedDigest = selection.listedDigest(run.mapDir),
            leavesClassesOut = leavesClassesOut(
                execution.configuration, execution.artifactId == FAILSAFE, { resolved(project, it) }, { Declines.property(project, session, it) },
            ),
            stampedConstants = settingsOf(project)[SettingsCatalog.stampedConstants],
            ideStateStrict = settingsOf(project)[SettingsCatalog.ideStateStrict],
            secretNames = settingsOf(project)[SettingsCatalog.secretNames],
            secretFiles = secretFiles,
            environmentReads = if (settingsOf(project)[SettingsCatalog.environmentReadsStrict]) ({ run.environment }) else null,
            explain = packaged("explain"),
            mergesDecisions = true,
            // A pattern of the parent POM matches in one module and not in the others.
            warnsOfUnmatchedPins = false,
            taskFailed = !succeeded,
            unaccounted = {
                val said = if (execution.artifactId == FAILSAFE && succeeded) {
                    ForkFailures.ofFailsafe(
                        summariesOf(project, execution).first(), ranMarker(CoverageDecoder.recordsDir(run.mapDir)).lastModified(),
                    ) { since -> JUnitXmlFailures.classes(run.reports, since).isNotEmpty() }
                } else if (!succeeded) ForkFailures.ofSurefire(failure)
                else run.hidesATimeout
                if (said) "${if (execution.artifactId == FAILSAFE) "Failsafe" else "Surefire"} reports a failure that is no test's, or cannot tell" else null
            },
            filter = { run.filter },
            answers = runAnswers?.let { it to run.mapDir.name },
            narrowsPlainRunners = settingsOf(project)[SettingsCatalog.narrowPlainRunners],
            selectCommand = "mvn verify -D${SettingNames.SELECT}".takeIf { settingsOf(project)[SettingsCatalog.namedTestsHint] },
            savingsCommand = "mvn yoriwake:savings",
            failurePolicy = run.failurePolicy,
            host = Doctor.Host.MAVEN,
            heapSetting = "MAVEN_OPTS or .mvn/jvm.config",
            firstToAdvise = { AdvisedOnce.first(session) },
            recorded = { first -> tableTask?.let { recorded += SettingsTable.Recorded(it, first) } },
            testJava = {
                val configuration = execution.configuration
                // Surefire's own default is the property `jvm`; any other left as its name is a Java nobody can look up.
                if (configuration?.getChild("jvm")?.value.orEmpty().trim().let { it.startsWith("\${") && it != "\${jvm}" }) null
                else configuration?.let { TestJvm.java(project, session, it, parameter(project, it, "jvm", "jvm")) }
            },
            noTestRan = { succeeded && noneReported() },
            noTestStarted = noneReported,
        ).run()
        if (tableTask != null && !SettingsTable.hasMap(run.mapDir) && Audit.TaskFacts.read(run.mapDir).noTests != true) recordedNothing += tableTask
    }

    private fun view(project: MavenProject, execution: MojoExecution, classpath: List<File>, configuration: Xpp3Dom?): ClasspathView =
        classpathView(session, root, project, classpath, configuration, execution.artifactId == FAILSAFE)

    /** `forkCount` up to [forks], never below what the POM or `-DforkCount` already asks for. */
    private fun raiseForks(name: String, project: MavenProject, configuration: Xpp3Dom, forks: Int) {
        val own = parameter(project, configuration, "forkCount", "forkCount")?.let(Declines::forks) ?: 1
        val raised = maxOf(own, forks)
        child(configuration, "forkCount").value = raised.toString()
        log.info(
            "[yoriwake] $name: recording with a fresh test JVM per test class (-D${SettingNames.ISOLATED_CAPTURE}), " +
                "up to $raised at a time"
        )
    }

    /** A Surefire or Failsafe parameter as this execution resolves it: its POM value, else its user property. */
    private fun parameter(project: MavenProject, configuration: Xpp3Dom, name: String, property: String): String? =
        configuration.getChild(name)?.value?.trim()?.takeUnless { it.isEmpty() || it.startsWith("\${") }
            ?: Declines.property(project, session, property)

    /**
     * Turns Jupiter's and Vintage's parallel switches off for this run as launcher configuration
     * parameters, which outrank system properties, the user properties Surefire promotes and a
     * `junit-platform.properties` file. Surefire hands the launcher only its
     * `<properties><configurationParameters>`. The test JVM confirms it before recording.
     */
    private fun recordOneAtATime(name: String, mapDir: File, configuration: Xpp3Dom, properties: Properties, source: String?) {
        val switches = ParallelismDetector.SWITCHES.joinToString("\n") { "$it=false" }
        val holder = child(configuration, "properties")
        // The `<property><name/><value/></property>` form, when the POM used it for these parameters.
        val parameters = holder.children.firstOrNull { it.name == "property" && it.getChild("name")?.value?.trim() == "configurationParameters" }
            ?.let { child(it, "value") }
            ?: child(holder, "configurationParameters")
        // The last of a name given twice wins.
        parameters.value = listOfNotNull(parameters.value?.takeIf(String::isNotBlank), switches).joinToString("\n")
        properties.setProperty(AgentContract.PARALLELISM_OVERRIDE_PROPERTY, "true")
        properties.setProperty(AgentContract.PARALLELISM_PROPERTY, AgentContract.PARALLELISM_RECORDED_SEQUENTIALLY)
        Audit.TaskFacts.recordParallelismOverride(mapDir, AgentContract.PARALLELISM_RECORDED_SEQUENTIALLY)
        source?.let {
            log.info(
                "[yoriwake] $name: recording one test at a time (-D${SettingNames.RECORD_SEQUENTIALLY}): parallel execution " +
                    "via $it is turned off for this run, and each test JVM confirms it before recording"
            )
        }
    }

    /**
     * Runs a flagged suite's tests with its own parallel scheduling and captures nothing: no records
     * directory, and the marker on which the decode leaves the map exactly as it was. The build's
     * JaCoCo agent stays, as the build set it.
     */
    private fun keepParallelism(name: String, mapDir: File, marker: File, properties: Properties, source: String) {
        runCatching { writeAtomically(marker, "$source\n") }.onFailure {
            log.warn("[yoriwake] $name: could not record that this run captures nothing ($it); nothing is captured either way")
        }
        properties.setProperty(AgentContract.RECORDS_DIR_PROPERTY, "")
        properties.setProperty(AgentContract.PARALLELISM_PROPERTY, AgentContract.PARALLELISM_KEPT_NOT_CAPTURED)
        Audit.TaskFacts.recordParallelismOverride(mapDir, AgentContract.PARALLELISM_KEPT_NOT_CAPTURED)
        log.info(
            "[yoriwake] $name: tests run in parallel as configured (via $source), so this run captures nothing; " +
                "only a recording run records the map, one test at a time"
        )
    }

    /** This execution's selection-record stamp; see [MavenStamp]. */
    private fun stampOf(
        project: MavenProject,
        execution: MojoExecution,
        key: String,
        mapDir: File,
        configuration: Xpp3Dom,
        classpath: List<File>,
        hostArguments: List<String>,
        text: TrackedText,
        origins: NamedText.Origins,
        protection: ValueDigests.Protection = protectionOf(project),
        extended: ExtendedStamp.Source? = null,
    ) = MavenStamp.observe(
        selection.git, root, key, project.id, classpath,
        File(session.localRepository?.basedir ?: File(System.getProperty("user.home"), ".m2/repository").path),
        MavenStamp.tails(session.userProperties.getProperty("maven.repo.local.tail") ?: session.systemProperties.getProperty("maven.repo.local.tail")),
        // Surefire promotes the invocation's user properties to the test JVM's system properties.
        session.userProperties.stringPropertyNames().filter { it != ROOT_DIRECTORY }
            .minus(BUILD_CONTROL_PROPERTIES)
            .associateWith { session.userProperties.getProperty(it) } +
            configuration.getChild("systemPropertyVariables")?.children.orEmpty()
                .associate { it.name to resolved(project, it.value).orEmpty() },
        hostArguments,
        // Surefire's own classpath changes too: a profile can add or exclude entries Maven's model does not show.
        listOf("includes", "excludes", "additionalClasspathElements", "classpathDependencyExcludes").flatMap { group ->
            configuration.getChild(group)?.children.orEmpty().map { it.value.orEmpty().trim() }
                // yoriwake's own agent, which wiring adds by an absolute path another machine does not share.
                .filterNot { AgentJarLocation.isOwnAgent(home, it) }
                .map { "$group $it" }
        } + listOf("groups", "excludedGroups", "test", "classpathDependencyScopeExclude").mapNotNull { name ->
            parameter(project, configuration, name, name)?.let { "$name $it" }
        } +
            listOf("runLastFailed").filter { runsLastFailed(project, execution, configuration) } +
            // Beside the map, which keeps one value per name: the other sources Surefire reads its system properties from.
            forkSystemProperties(project, execution, configuration).filter { it.source != ForkSystemProperty.SYSTEM_PROPERTY_VARIABLES }
                .map { "${it.source} ${it.name}=${SelectionRecord.recordedValue(protection, it.name, valueOf(project, it), origins)}" } +
            // Surefire applies the user properties last: the fork gets the command line's value where the map keeps the POM's.
            session.userProperties.stringPropertyNames()
                .filter { configuration.getChild("systemPropertyVariables")?.getChild(it) != null }
                .map { "userProperty $it=${SelectionRecord.recordedValue(protection, it, session.userProperties.getProperty(it), origins)}" } +
            // A record made without a strict setting is not used by a run with it.
            StrictStart.of(settingsOf(project)).names.map { "strict $it" },
        text,
        readByPath = if (!settingsOf(project)[SettingsCatalog.buildOutputStrict]) null else { recorded ->
            ReadByPath.stamp(mapDir, root, text, recorded) { path -> protection.hidesRead(root, path) }
        },
        protection,
        origins,
        extended,
    )

    /** How this module's recordings store a value whose name is secret. */
    private fun protectionOf(project: MavenProject) =
        ValueDigests.Protection(settingsOf(project)[SettingsCatalog.secretNames], ValueDigests.key(), secretFiles)

    /** Each map records the files of the whole reactor root. */
    private val secretFiles get() = Settings.Environment.secretFilesOf(session)

    /**
     * What names tests for this invocation alone: `-Dtest` (Failsafe's `-Dit.test`), or a `<test>` that
     * a profile or another property gives; null for none. A name the POM itself spells out is the
     * execution's own scope, as its `<includes>` are: every run of it runs those tests, so it records
     * and selects within them.
     */
    private fun namedTests(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom): String? =
        RunFilter.namedTests(session, project, execution.artifactId, resolved(project, configuration.getChild("test")?.value))

    /**
     * Why this execution cannot date the map, or null when it can: tests named in a file narrow the run, as running only the last failures does, and stopping after a
     * failure leaves later tests unobserved. The JUnit Platform's own filters (`groups`, engines)
     * still date it, as Gradle's do.
     */
    private fun undatedBy(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom, reports: File?): String? {
        fun parameter(name: String, property: String): String? = parameter(project, configuration, name, property)
        val failsafe = execution.artifactId == FAILSAFE
        parameter("includesFile", if (failsafe) "failsafe.includesFile" else "surefire.includesFile")?.let { return "the run was filtered by $it" }
        parameter("excludesFile", if (failsafe) "failsafe.excludesFile" else "surefire.excludesFile")?.let { return "the run was filtered by $it" }
        val stopAfter = parameter("skipAfterFailureCount", if (failsafe) "failsafe.skipAfterFailureCount" else "surefire.skipAfterFailureCount")
        if ((stopAfter?.toIntOrNull() ?: 0) > 0) return "the run stops after $stopAfter failure(s)"
        if (runsOnlyLastFailed(project, execution, configuration, reports)) {
            return "runLastFailed is set, so the run may hold only the tests that failed last time"
        }
        return null
    }

    /** Whether `runLastFailed` may narrow this run; [reports] is null where the directory could not be told. */
    private fun runsOnlyLastFailed(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom, reports: File?): Boolean =
        runsLastFailed(project, execution, configuration) && (reports == null || holdsAnEarlierRun(reports))

    /**
     * Whether `runLastFailed` finds an earlier run in [reports] to narrow by: a report, or the marker
     * a run leaves beside the directory until it finishes. Without either it runs every test, as on a
     * clean checkout.
     */
    private fun holdsAnEarlierRun(reports: File): Boolean =
        reports.list().orEmpty().any { it.startsWith("TEST-") && it.endsWith(".xml") } ||
            File(reports.absoluteFile.parentFile, ".${reports.name}-run-in-progress").exists()

    /** Whether Surefire or Failsafe (3.7.0 and newer) is asked to run only what failed in its last run. */
    private fun runsLastFailed(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom): Boolean =
        parameter(project, configuration, "runLastFailed", if (execution.artifactId == FAILSAFE) "failsafe.runLastFailed" else "surefire.runLastFailed")
            .equals("true", ignoreCase = true)

    /** Whether this run's test JVMs list the classes they load; see [loaded]. */
    private fun recordsLoaded(project: MavenProject): Boolean = (loaded[project.id] ?: true) && strictUnion[project.id] != true

    /**
     * Why this run's loaded-class union may not speak for the whole execution, or null when it may:
     * recording and dating the map. Groups, tags, JUnit 5 engines and TestNG suite files key the union
     * instead ([unionFilterOf]). A Failsafe execution keeps none ([failsafeDoubt]).
     */
    private fun notWholeTaskOf(project: MavenProject, execution: MojoExecution, undated: String?): String? {
        if (strictUnion[project.id] == true) return "it ran with loadedClassesStrict"
        if (!recordsLoaded(project)) return "it ran with -D$INTERNAL_LOADED=false"
        if (undated != null) return "the run could not date the map ($undated)"
        return failsafeDoubt(execution)
    }

    private fun failsafeDoubt(execution: MojoExecution): String? = UnionTrust.failsafeDoubt(execution.artifactId == FAILSAFE)

    /** The previous run's records, decisions and observation go before this one writes any. */
    private fun discardPrevious(mapDir: File, recordsDir: File, name: String) {
        File(mapDir, AgentContract.OBSERVATION_FILE).delete()
        File(mapDir, AgentContract.DECISIONS_FILE).delete()
        mapDir.listFiles { file ->
            file.name.startsWith("${AgentContract.DECISIONS_FILE}.") && file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
        }?.forEach(File::delete)
        if (!recordsDir.deleteRecursively() && recordsDir.exists()) {
            runCatching { Outcomes.noteLeft(recordsDir) }
            log.warn("[yoriwake] $name: could not clear $recordsDir, so this run may capture nothing and may merge records left by an earlier one")
        }
        mapDir.mkdirs()
        ranMarker(recordsDir).writeText(ChangeSetFile.process)
    }

    /**
     * What the test JVM will see, recorded for the decode to keep beside the map: the build's own files
     * on its classpath, and its JVM and environment. A selecting run compares them later; one that
     * cannot be recorded makes that run run everything. Returns this run's environment, null when unreadable.
     */
    private fun fingerprints(
        project: MavenProject,
        execution: MojoExecution,
        mapDir: File,
        configuration: Xpp3Dom,
        classpath: List<File>,
        hostArguments: List<String>,
        text: TrackedText,
        origins: NamedText.Origins,
        protection: ValueDigests.Protection,
    ): Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules>? {
        val classpathPending = pendingClasspathFiles(mapDir)
        classpathPending.delete()
        // The local repository counts as a dependency home even inside the checkout.
        val buildDirs = session.allProjects.map { it.build.directory }
        when (val walk = runCatching { ClasspathFiles.table(classpath, buildDirs, root, dependencyHomes(session), text = text) }
            .getOrElse { ClasspathFiles.Walk.Refused(it.toString()) }) {
            is ClasspathFiles.Walk.Found -> runCatching {
                val strict = settingsOf(project)[SettingsCatalog.buildOutputStrict]
                CoverageDecoder.writeClasspathFilesTo(classpathPending, if (strict) ReadByPath.started(walk.digests, mapDir, buildDirs) else walk.digests)
            }
            is ClasspathFiles.Walk.Refused -> log.debug("[yoriwake] ${project.artifactId}: no classpath file digests recorded (${walk.reason})")
        }
        File(mapDir, EnvironmentFingerprint.PENDING_FILE).delete()
        return runCatching {
            val lists = modules[project.id]?.let { Settings.Environment.of(it, session) } ?: Settings.Environment(emptyList(), emptyList())
            fork.of(
                project, ForkEnvironment.Execution(execution.artifactId == FAILSAFE, execution.version), configuration, hostArguments, lists,
                classpath, StrictStart.of(settingsOf(project)), origins,
            )
                .also { (view, rules) -> EnvironmentFingerprint.writePending(mapDir, view, rules, protection) }
        }.onFailure { log.debug("[yoriwake] ${project.artifactId}: no environment fingerprint recorded ($it)") }.getOrNull()
    }

    /** What Surefire hands the fork from its configuration as system properties; see [forkSystemProperties]. */
    private fun forkSystemProperties(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom) =
        forkSystemProperties(project, session, configuration, execution.artifactId == FAILSAFE)

    private fun valueOf(project: MavenProject, property: ForkSystemProperty): String = fork.valueOf(project, property)

    private fun resolved(project: MavenProject, value: String?): String? = fork.resolved(project, value)

    private fun ensureHome() = ensureHome(home)

    private fun allowNoTests(configuration: Xpp3Dom) {
        child(configuration, "failIfNoTests").value = "false"
    }

    /** What the POM configures for every execution of [execution]'s plugin, whichever goal reads it. */
    private fun configurationsOf(project: MavenProject, execution: MojoExecution): List<Xpp3Dom> {
        val plugin = project.getPlugin("${execution.groupId}:${execution.artifactId}") ?: return emptyList()
        return (plugin.executions.map { it.configuration } + plugin.configuration).filterIsInstance<Xpp3Dom>()
    }

    /** The summaries a Failsafe execution writes, or `verify` reads: its own and those `summaryFiles` adds. */
    private fun summariesOf(project: MavenProject, execution: MojoExecution): List<File> {
        val own = execution.configuration?.getChild("summaryFile")
        val named = listOf(own?.value ?: own?.getAttribute("default-value") ?: "\${project.build.directory}/failsafe-reports/failsafe-summary.xml") +
            execution.configuration?.getChild("summaryFiles")?.children.orEmpty().mapNotNull { it.value }
        return named.mapNotNull { value ->
            ReplayTrial.reportsDirectory(value, File(project.build.directory), project.basedir) { Declines.property(project, session, it) }
        }
    }

    /** Whether Surefire or Failsafe will run no test at all this time. */
    private fun skipsTests(project: MavenProject, execution: MojoExecution, configuration: Xpp3Dom): Boolean =
        // From 3.6.0 Failsafe's `skipTests` reads no property, so only an element the POM writes is there;
        // before, the goal's default puts one there that names the property.
        skipsTests(
            project, session, execution.artifactId == FAILSAFE, configuration,
            readsSkipTests = execution.artifactId != FAILSAFE || configuration.getChild("skipTests") != null,
        )

    /** The tree where every capture of this session starts, read once, before anything compiled. */
    private fun startTree() = runCatching {
        ensureHome()
        val excluded = WorkingTree.excluded(root, session.allProjects.map { it.build.directory }) + BUILD_STATE
        val listed = WorkingTree.listing(root, excluded)
        val snapshot = File(home, WorkingTree.SNAPSHOT_PENDING_FILE)
        val previous = WorkingTree.takePreviousStart(snapshot)
        // The snapshot lies in the directory a cache of the maps keeps, so a secret file of any module is hidden here too.
        val protection = protectionOf(session.topLevelProject)
        if (listed != null) WorkingTree.writeStart(
            snapshot, WorkingTree.startSnapshot(root, listed, previous) { path -> protection.hidesFile(path) },
        )
        val tracked = ChangeDetection.rawGit(root, listOf("ls-files", "-z"))?.split('\u0000')?.filter(String::isNotEmpty)
        val stats = File(home, WorkingTree.STATS_PENDING_FILE)
        WorkingTree.takePreviousStart(stats)
        if (tracked != null) WorkingTree.writeStart(stats, WorkingTree.startStats(root, tracked, excluded))
    }.onFailure { log.warn("[yoriwake] could not read the working tree where this build's captures start ($it); their maps will not be dated") }

    /** This session's start reading, for the decode of [mapDir] to compare against. */
    private fun startReading(mapDir: File) {
        val head = pendingHead(mapDir)
        head.delete()
        val reading = start?.let(CaptureStart::decode) ?: return
        val pending = CaptureStart.Pending(
            reading,
            WorkingTree.startId(File(home, WorkingTree.SNAPSHOT_PENDING_FILE)),
            WorkingTree.startId(File(home, WorkingTree.STATS_PENDING_FILE)),
        )
        runCatching { writeAtomically(head, pending.encode()) }
    }

    /**
     * The agent jar this plugin bundles, copied once beside the maps into a directory its bytes
     * decide, so two plugin versions never share one.
     */
    private fun agentJar(): File {
        val bytes = requireNotNull(javaClass.classLoader.getResourceAsStream(AGENT_RESOURCE)) { "this plugin bundles no agent" }.use { it.readBytes() }
        return AgentJarLocation.extractTo(home, bytes)
    }

    private fun compiledHere(project: MavenProject) = compiled[project.id].orEmpty() == setOf("compile", "test-compile")

    private fun notCompiled(project: MavenProject) =
        "this session did not compile ${project.artifactId}'s classes and tests, so nothing is captured and the map is left as it was"

    private fun isTestGoal(execution: MojoExecution) =
        (execution.artifactId == SUREFIRE && execution.goal == "test") ||
            (execution.artifactId == FAILSAFE && execution.goal == "integration-test")

    /** A compiler execution that skipped its work did not build the classes (`maven.main.skip`, `maven.test.skip`). */
    private fun skipped(project: MavenProject, execution: MojoExecution): Boolean {
        if (execution.artifactId != "maven-compiler-plugin") return false
        val name = if (execution.goal == "testCompile") "skip" else "skipMain"
        val property = if (execution.goal == "testCompile") "maven.test.skip" else "maven.main.skip"
        val value = execution.configuration?.getChild(name)?.value?.trim()?.takeUnless { it.startsWith("\${") }
            ?: Declines.property(project, session, property)
        return value.equals("true", ignoreCase = true) || value == ""
    }

    private fun child(parent: Xpp3Dom, name: String): Xpp3Dom = parent.getChild(name) ?: Xpp3Dom(name).also(parent::addChild)

    private fun quoted(value: String) = if (value.any { it.isWhitespace() || it == '\'' }) "\"$value\"" else value

    private fun escape(value: String) = value.replace("\\", "\\\\").replace("\n", "\\n").replace("=", "\\=").replace(":", "\\:")

    /**
     * What a test JVM will see and the rules it is compared by, read once for the recording, the
     * selecting and the explaining run, so that an explanation compares what the run would.
     */
    class ForkEnvironment(private val session: MavenSession, private val root: File, private val pomTexts: PomTexts = PomTexts()) {

        /** What the reading needs of an execution: whether Failsafe runs it, at which version, and the plugin's name. */
        class Execution(val failsafe: Boolean, val version: String?, val plugin: String? = null, val dependencies: String = "")

        /**
         * What the execution runs its tests with apart from its classpath and test classes; see
         * [TestInputs]. [configuration] is [canonical] of the execution's configuration as the POM
         * set it; [hostArguments] its argLine resolved; [earlier] each execution of the module that
         * started before it, by name, with its record, null when it could not be read, which fails the
         * reading. Left out: yoriwake's own properties and agent,
         * and the options of JaCoCo's agent, which yoriwake shapes; its jar stays, which names its version.
         */
        fun testInputs(
            project: MavenProject,
            execution: Execution,
            configuration: NamedText,
            hostArguments: List<String>,
            earlier: List<Pair<String, NamedText?>> = emptyList(),
            origins: NamedText.Origins = NamedText.Origins.None,
        ): TestInputs.View {
            val components = sortedMapOf<String, String>()
            val named = mutableMapOf<String, List<NamedText.Span>>()
            fun put(component: String, text: NamedText) {
                components[component] = text.text
                if (text.spans.isNotEmpty()) named[component] = text.spans
            }
            components[MAVEN_VERSION] = session.systemProperties.getProperty("maven.version")
                ?: MavenSession::class.java.`package`?.implementationVersion ?: "unknown"
            components[PLUGIN_VERSION] = "${execution.plugin}:${execution.version}"
            put("configuration", configuration)
            components["plugin-dependencies"] = execution.dependencies
            earlier.forEach { (name, record) -> put(name, record ?: error("$name could not be read")) }
            (project.properties.stringPropertyNames() + session.userProperties.stringPropertyNames())
                .filter { name -> !name.startsWith("yoriwake.") && name !in BUILD_CONTROL_PROPERTIES && SUREFIRE_PROPERTY.matches(name) }
                .forEach { name -> put("property:$name", NamedText.read(Declines.property(project, session, name).orEmpty(), origins, name)) }
            put("arg-line", NamedText.ofArguments(
                hostArguments.filterNot { YORIWAKE_AGENT.containsMatchIn(it) }
                    .map { argument -> if (JACOCO_AGENT.containsMatchIn(argument)) argument.substringBefore('=') else argument },
                origins,
            ))
            return TestInputs.View(components, plain = setOf(MAVEN_VERSION, PLUGIN_VERSION), named = named)
        }

        /**
         * The argLine [configuration] gives the fork, as the POM set it. The host's JaCoCo hands its
         * agent through the `argLine` property; an expression naming a property nobody set would
         * reach the JVM as its literal text.
         */
        fun argLine(project: MavenProject, configuration: Xpp3Dom): String {
            val defined = Declines.property(project, session, "argLine") != null
            return (configuration.getChild("argLine")?.value?.trim() ?: if (defined) "@{argLine}" else "")
                .let { if (defined) it else it.replace("\${argLine}", "").replace("@{argLine}", "").trim() }
        }

        /** The Java agents the fork starts with besides yoriwake's and JaCoCo's; see [startOptions]. */
        fun agents(project: MavenProject, configuration: Xpp3Dom, hostArguments: List<String>, classpath: List<File>): JavaAgents.Attached =
            JavaAgents.read(startOptions(project, configuration, hostArguments)) { classpath }

        /** What the fork starts with: [hostArguments], the arguments of [argLine], resolved, and its environment's. */
        fun startOptions(project: MavenProject, configuration: Xpp3Dom, hostArguments: List<String>): List<StartOptions.Option> =
            StartOptions.of(
                hostArguments,
                System.getenv() + configuration.getChild("environmentVariables")?.children.orEmpty()
                    .associate { it.name to resolved(project, it.value) },
                // A fork's number is dropped here, not marked: a marked path names no file, whose agent would go unseen.
                workingDirectory(project.basedir, resolved(project, configuration.getChild("workingDirectory")?.value).orEmpty()),
            )

        /** What each value of [project]'s configuration was made from, by its POM and its parents'. */
        fun origins(project: MavenProject) = PomOrigins(pomTexts.of(project), { Declines.property(project, session, it) }, project.properties::getProperty)

        /**
         * [hostArguments] are the arguments of [argLine], resolved; [configured] the module's
         * [Settings.environmentOf]; [strict] its settings that judge how the fork starts.
         */
        fun of(
            project: MavenProject,
            execution: Execution,
            configuration: Xpp3Dom,
            hostArguments: List<String>,
            configured: Settings.Environment,
            classpath: List<File>,
            strict: StrictStart = StrictStart(),
            origins: NamedText.Origins = NamedText.Origins.None,
        ): Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules> {
            val lists = configured.ignoring(BUILD_CONTROL_PROPERTIES)
            val jvm = resolved(project, configuration.getChild("jvm")?.value)
            // Another JDK forks the tests, whose version nobody read here.
            val otherJdk = jvm != null || configuration.getChild("jdkToolchain")?.childCount?.let { it > 0 } == true ||
                project.getPlugin("org.apache.maven.plugins:maven-toolchains-plugin") != null
            // As Surefire hands them: a value a plugin set by now is in the expression that names it.
            val excluded = excludedVariables(project, execution, configuration)
            val own = configuration.getChild("environmentVariables")?.children.orEmpty()
                .associate { it.name to resolved(project, it.value).orEmpty() }
            val environment = System.getenv() - excluded + own
            val setsLocale = System.getProperty("os.name").orEmpty().startsWith("Linux") &&
                MachineDefaults.LOCALE_VARIABLES.any { it in own || it in excluded }
            // Surefire promotes the invocation's user properties to the test JVM's system properties,
            // after the POM's; the core compares a name given twice by every value.
            val userProperties = if (promotesUserProperties(project, execution, configuration)) {
                session.userProperties.stringPropertyNames().filter { it !in SESSION_DIRECTORIES }.sorted()
                    .map { "-D$it=${session.userProperties.getProperty(it)}" }
            } else emptyList()
            val argumentFiles = sortedMapOf<String, String>()
            val view = EnvironmentFingerprint.View(
                // Maven's own JVM forks the tests unless the POM names another, whose version nobody read.
                if (otherJdk) null else System.getProperty("java.runtime.version"),
                if (otherJdk) null else System.getProperty("java.vendor"),
                jvm, System.getProperty("os.name"), System.getProperty("os.arch"),
                // As Gradle's JVM arguments carry its system properties.
                hostArguments + forkSystemProperties(project, execution, configuration)
                    .map { "-D${it.name}=${valueOf(project, it)}" } + userProperties,
                environment.filterKeys { !ValueDigests.isKeyVariable(it) },
                // A map recorded before user properties were compared stored none of them, and would
                // otherwise match a run under a property it never saw.
                plain = mapOf(USER_PROPERTIES_COMPONENT to "compared") +
                    if (strict.names.isEmpty()) emptyMap() else agents(project, configuration, hostArguments, classpath)
                        .let { strict.components(it.foreign, reviewed = it.reviewed) },
                origins = origins,
                arguments = forkArguments(project, configuration, hostArguments, lists, argumentFiles),
                argumentFiles = argumentFiles,
                localeFrom = if (setsLocale) MachineDefaults.LocaleFrom.VARIABLES else MachineDefaults.LocaleFrom.MACHINE,
            )
            val rules = EnvironmentFingerprint.Rules(
                // A map recorded with them, before they were left out, compares without them too.
                lists.systemPropertyIgnore + SESSION_DIRECTORIES, lists.environmentInclude, root.path,
                session.localRepository?.basedir ?: File(System.getProperty("user.home"), ".m2/repository").path,
                System.getProperty("user.home"),
                secretNames = lists.secretNames,
                jvmArguments = lists.jvmArguments,
                zoneAndLocale = lists.zoneAndLocale,
                environmentReads = lists.environmentReads,
            )
            // A map recorded under a setting that records more says so, for a run under it to compare.
            val capture = StrictCapture.components(StrictCapture.names(ModuleSettings.of(project, session)))
            return view.copy(plain = view.plain + capture) to rules
        }

        /** The variables Surefire keeps from the fork: elements, or the comma-separated property the element stands for. */
        private fun excludedVariables(project: MavenProject, execution: Execution, configuration: Xpp3Dom): Set<String> {
            val element = configuration.getChild("excludedEnvironmentVariables")
            val names = element?.children.orEmpty().map { it.value }.ifEmpty {
                val property = (if (execution.failsafe) "failsafe" else "surefire") + ".excludedEnvironmentVariables"
                (element?.value?.trim()?.ifEmpty { null } ?: "\${$property}").let { resolved(project, it) }
                    ?.takeUnless { it.startsWith("\${") }.orEmpty().split(',')
            }
            return names.mapNotNullTo(HashSet()) { name -> resolved(project, name)?.trim()?.ifEmpty { null } }
        }

        /**
         * [hostArguments] with what the files they name hold, without yoriwake's agent and JaCoCo's. A file
         * whose path is a secret's, listed in any module or not at all, goes to [secretFiles] whole.
         */
        private fun forkArguments(
            project: MavenProject, configuration: Xpp3Dom, hostArguments: List<String>, lists: Settings.Environment, secretFiles: MutableMap<String, String>,
        ): List<String> {
            val workingDir = workingDirectory(project, session, configuration)
            val listed = ValueDigests.Protection(lists.secretNames, null, lists.secretFiles)
            return JvmArgFiles.expand(hostArguments, workingDir) { file ->
                val path = file.absoluteFile.normalize().let { it.relativeToOrNull(root.absoluteFile.normalize()) ?: it }.invariantSeparatorsPath
                // One that cannot be read here is no secret to keep: read as any other, it matches no run.
                isReadable(file) && (listed.hidesFile(path) || ValueDigests.looksSecretFile(path)).also { if (it) secretFiles[path] = TestInputs.contentOf(file) }
            }.filterNot(::ownAgent)
        }

        private fun promotesUserProperties(project: MavenProject, execution: Execution, configuration: Xpp3Dom): Boolean =
            promotesUserProperties(resolved(project, configuration.getChild("promoteUserPropertiesToSystemProperties")?.value), execution.version)

        private fun forkSystemProperties(project: MavenProject, execution: Execution, configuration: Xpp3Dom) =
            forkSystemProperties(project, session, configuration, execution.failsafe)

        /** [property]'s value as the fork gets it: the POM's resolved, a file's as written. */
        fun valueOf(project: MavenProject, property: ForkSystemProperty): String =
            if (property.fromPom) resolved(project, property.value).orEmpty() else property.value

        fun resolved(project: MavenProject, value: String?): String? =
            resolveExpressions(value) { Declines.property(project, session, it) }

        companion object {
            /** [node] as [canonicalText] writes it. */
            fun canonical(node: Xpp3Dom, origins: PomOrigins, asWritten: Set<String> = emptySet(), resolve: (String) -> String): NamedText =
                canonicalText(read(node), origins, asWritten, resolve)

            private fun read(node: Xpp3Dom): ConfigurationNode = ConfigurationNode(
                node.name, node.attributeNames.map { it to node.getAttribute(it) }, node.value, node.children.map(::read),
            )
        }
    }

    companion object {

        private const val MAVEN_VERSION = "maven.version"

        /**
         * Maven 4 sets it once the project has a root, and its first build that packages creates
         * one where it finds none (`.mvn/target/project-local-repo`): compared, by the environment
         * record or by a complement run's stamp, the build after that first one would run every
         * test. Its value is the checkout's root either way.
         */
        private const val ROOT_DIRECTORY = "session.rootDirectory"

        /**
         * Maven 4 sets it on every run to the directory Maven was started from, which differs
         * between a capture from the root and a run with `-f <module>/pom.xml` or from a module's
         * directory: compared with the test JVM's environment, each such run would run every test.
         */
        private const val TOP_DIRECTORY = "session.topDirectory"

        /** The two directories Maven 4 hands every test JVM among the user properties. */
        internal val SESSION_DIRECTORIES = setOf(ROOT_DIRECTORY, TOP_DIRECTORY)

        private val YORIWAKE_AGENT = Regex("""^-javaagent:\S*yoriwake-agent[^/\\]*\.jar""")
        private val JACOCO_AGENT = Regex("""^-javaagent:("[^"]*|\S*)(jacocoagent|org\.jacoco\.agent)[^/\\]*\.jar""")
        /** Whether [argument] attaches yoriwake's agent or JaCoCo's, which yoriwake shapes. */
        internal fun ownAgent(argument: String) = YORIWAKE_AGENT.containsMatchIn(argument) || JACOCO_AGENT.containsMatchIn(argument)

        private const val PLUGIN_VERSION = "plugin.version"

        /**
         * The properties Surefire and Failsafe read by name where the configuration sets no value;
         * `argLine` is compared resolved, its JaCoCo agent's options left out.
         */
        private val SUREFIRE_PROPERTY = Regex(
            """forkCount|reuseForks|groups|excludedGroups|skipTests|skipITs|test|it\.test|""" +
                """(?:surefire|failsafe|junit\.jupiter|junitplatform|maven\.test)\..+"""
        )

        /** [UnionTrust.filterOf] for a Surefire or Failsafe [configuration]. */
        fun unionFilterOf(configuration: Xpp3Dom?, resolve: (String?) -> String?, property: (String) -> String?): String? {
            val given = { value: String? -> resolve(value?.trim())?.trim()?.takeIf(String::isNotEmpty) }
            // The JUnit Platform provider still reads tag filters from `<properties>`, in either form.
            val properties = configuration?.getChild("properties")?.children.orEmpty()
                .associate { if (it.name == "property") it.getChild("name")?.value?.trim() to it.getChild("value")?.value else it.name to it.value }
            return UnionTrust.filterOf(
                value = { given(configuration?.getChild(it)?.value) },
                list = { name -> configuration?.getChild(name).let { list -> listOfNotNull(given(list?.value)) + list?.children.orEmpty().mapNotNull { given(it.value) } } },
                platformProperty = { given(properties[it]) },
                property = { given(property(it)) },
            )
        }

        /** Lists the reports `reportDeselected` wrote for classes that ran nothing, which Surefire would leave in place. */
        private const val REPORTS_FILE = "reports.txt"

        private fun carriedDirs(project: MavenProject) = listOf("surefire", "failsafe").map { File(project.build.directory, "yoriwake/$it") }

        /**
         * Removes what an earlier build carried, and the reports it added, as this one's tests run, with yoriwake or without: a merge the POM
         * declares reads whatever is there.
         */
        fun forgetCarried(session: MavenSession, goals: List<String>) {
            if (!reachesTests(goals)) return
            session.projects.flatMap(::carriedDirs).flatMap { it.listFiles().orEmpty().asList() }.forEach {
                runCatching { DeselectedXml.clear(File(it, REPORTS_FILE)) }
                runCatching { CarriedCoverage.clear(it) }
            }
        }

        /** Whether the execution picks its test classes by their files (`includes`, `excludes`), which [unionFilterOf] does not say. */
        fun leavesClassesOut(configuration: Xpp3Dom?, failsafe: Boolean, resolve: (String?) -> String?, property: (String) -> String?): Boolean =
            listOf("includes", "excludes").any { name ->
                val written = configuration?.getChild(name)
                (listOf(written?.value) + written?.children.orEmpty().map { it.value }).any { !resolve(it?.trim()).isNullOrBlank() } ||
                    !property("${if (failsafe) "failsafe" else "surefire"}.$name").isNullOrBlank()
            }

        /** A command line's arguments; see [splitArguments]. */
        fun arguments(line: String): List<String> = splitArguments(line)

        /** `.yoriwake/`, ignored by git before anything is written into it, by a run or by a goal. */
        fun ensureHome(home: File) {
            // A checkout that cannot be written fails here at once, not after the tries below.
            if (!home.mkdirs() && !home.isDirectory) throw IOException("could not create $home")
            val ignore = File(home, ".gitignore")
            // The modules of a parallel build all come here first.
            oneAtATime(ignore) { if (!ignore.isFile) replaceWhole(ignore, "*\n".toByteArray()) }
        }

        /** Under the reactor root, beside `.mvn`; it writes its own `.gitignore`, so it is never committed. */
        const val MAPS_HOME = ".yoriwake"

        /** The id Develocity's Maven extension writes for build scans; no build step or test reads it. */
        const val DEVELOCITY_WORKSPACE_ID = ".mvn/.develocity/develocity-workspace-id"

        /**
         * Where Maven 4 installs the reactor's artifacts during a build of a project with no root
         * (no `.mvn`, no `root="true"`): build output, which no test reads from there.
         */
        const val PROJECT_LOCAL_REPOSITORY = ".mvn/target/project-local-repo"

        /** What yoriwake and the tools beside it write into the project, untracked, on every build. */
        val BUILD_STATE = listOf(MAPS_HOME, DEVELOCITY_WORKSPACE_ID, PROJECT_LOCAL_REPOSITORY)

        /**
         * Whether an untracked path git names is the workspace id or under Maven 4's project local
         * repository, relative to the build's root or, as `git status` names it, to a repository the
         * build lies below.
         */
        fun isBuildState(path: String) = path == DEVELOCITY_WORKSPACE_ID || path.endsWith("/$DEVELOCITY_WORKSPACE_ID") ||
            path.startsWith("$PROJECT_LOCAL_REPOSITORY/") || "/$PROJECT_LOCAL_REPOSITORY/" in path

        /** The reactor's build directories whose untracked files are no change, relative to [root]. */
        fun buildOutput(session: MavenSession, root: File): List<String> = WorkingTree.buildOutput(
            root, session.allProjects.map { it.build.directory }, session.allProjects.mapNotNull { it.basedir?.path },
            // As the POM declares them: the compile source roots hold what a build generates below its
            // build directory too, and a resource counts by its copy on the test classpath.
            session.allProjects.flatMap { listOfNotNull(it.build.sourceDirectory, it.build.testSourceDirectory) },
        )

        const val SUREFIRE = "maven-surefire-plugin"
        const val FAILSAFE = "maven-failsafe-plugin"
        const val INTERNAL_LOADED = "yoriwake.internal.loaded"

        /** What an execution of a module this session did not compile answers a done check. */
        private const val NOT_COMPILED = "not-compiled"

        /** The module property the `argLine` names [ChangeSetFile.process] by. */
        private const val PROCESS_PROPERTY = "yoriwake.internal.process"

        private const val GRAALVM_PLUGIN = "org.graalvm.buildtools:native-maven-plugin"

        /** The fingerprint component saying the invocation's user properties are compared. */
        private const val USER_PROPERTIES_COMPONENT = "maven.user-properties"
        private const val AGENT_RESOURCE = "yoriwake-agent.jar"

        private val log = LoggerFactory.getLogger(Recording::class.java)

        /**
         * Whether Surefire, or [failsafe], will run no test at all with [configuration]; [readsSkipTests]
         * says whether its `skipTests` reads the property.
         */
        fun skipsTests(project: MavenProject, session: MavenSession, failsafe: Boolean, configuration: Xpp3Dom, readsSkipTests: Boolean): Boolean {
            fun on(value: String?) = value != null && (value.isEmpty() || value.equals("true", ignoreCase = true))
            fun resolved(project: MavenProject, value: String) = resolveExpressions(value) { Declines.property(project, session, it) }
            // An element's own expression decides: one nobody set leaves the switch off, whatever the property says.
            fun flag(name: String, property: String) =
                on(configuration.getChild(name)?.value?.trim()?.let { resolved(project, it).orEmpty().ifEmpty { "false" } } ?: Declines.property(project, session, property))
            return flag("skip", "maven.test.skip") || (readsSkipTests && flag("skipTests", "skipTests")) || flag("skipExec", "maven.test.skip.exec") ||
                (failsafe && flag("skipITs", "skipITs"))
        }

        /** One map per test execution of a module. */
        fun keyOf(project: MavenProject, execution: MojoExecution) =
            "${project.groupId}:${project.artifactId}:${execution.artifactId}:${execution.executionId}"

        fun nameOf(project: MavenProject, execution: MojoExecution) =
            "${project.artifactId} ${execution.artifactId.removePrefix("maven-").removeSuffix("-plugin")}:${execution.goal} (${execution.executionId})"
    }
}
