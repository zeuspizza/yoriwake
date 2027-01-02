package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.judgesChanges
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ALWAYS_RUN_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CAPTURE_ROOT_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.CHANGE_SET_FILE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.FAIL_FAST_ORDER_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JDK_INTERNALS_STRICT_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JUNIT4_HOOK_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NARROW_PLAIN_JUNIT4
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NARROW_PLAIN_RUNNERS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.LOADED_DIR_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.ATTRIBUTE_READS_STRICT_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NATIVE_REVIEWED_STRICT_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.NATIVE_TEST_IDS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MAP_DIR_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.MODE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.OBSERVE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PARALLELISM_OVERRIDE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.PARALLELISM_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RECORDS_DIR_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REFUSED_KIND_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REFUSED_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUN_TOKEN_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.SELECT_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.TALLY_BY_DECODE_PROPERTY
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.RunPlan
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.CONFIGURE_COUNTER
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.TEST_TASKS_COUNTER
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.ExtendedStamp
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.gradle.capture.JvmArgFiles
import io.github.zeuspizza.yoriwake.gradle.capture.MachineDefaults
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.Schedule
import io.github.zeuspizza.yoriwake.gradle.capture.ScheduleSource
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.NamedText
import io.github.zeuspizza.yoriwake.gradle.capture.StartOptions
import io.github.zeuspizza.yoriwake.gradle.capture.StrictCapture
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.withoutKey
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.ModulePath
import io.github.zeuspizza.yoriwake.gradle.change.CaptureStart
import io.github.zeuspizza.yoriwake.gradle.change.CaptureStartSource
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord
import io.github.zeuspizza.yoriwake.gradle.change.Declarations
import io.github.zeuspizza.yoriwake.gradle.change.InnerDirectories
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.ReadByPath
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.TRACKED_PATHS
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.change.WRITTEN
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTreeStartSource
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTreeStatsSource
import io.github.zeuspizza.yoriwake.gradle.change.cachedRawGit
import io.github.zeuspizza.yoriwake.gradle.change.configuredListing
import io.github.zeuspizza.yoriwake.gradle.change.head
import io.github.zeuspizza.yoriwake.gradle.change.validated
import io.github.zeuspizza.yoriwake.gradle.facts.TaskLookups
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.SettingsTableService
import io.github.zeuspizza.yoriwake.gradle.facts.TransformDigests
import io.github.zeuspizza.yoriwake.gradle.facts.memo
import io.github.zeuspizza.yoriwake.gradle.facts.dependencyHomes
import io.github.zeuspizza.yoriwake.gradle.facts.earlyFiles
import io.github.zeuspizza.yoriwake.gradle.facts.foreignOutputOf
import io.github.zeuspizza.yoriwake.gradle.facts.keepsNoEntry
import io.github.zeuspizza.yoriwake.gradle.facts.moduleIdentities
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.LastRun
import io.github.zeuspizza.yoriwake.gradle.report.RunAnswers
import io.github.zeuspizza.yoriwake.gradle.report.RunStatus
import io.github.zeuspizza.yoriwake.gradle.report.NativeImageIds
import io.github.zeuspizza.yoriwake.gradle.report.Outcomes
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import io.github.zeuspizza.yoriwake.gradle.runPlan
import io.github.zeuspizza.yoriwake.gradle.tasks.AuditTask
import io.github.zeuspizza.yoriwake.gradle.tasks.ChangedCoverageTask
import io.github.zeuspizza.yoriwake.gradle.tasks.DoctorTask
import io.github.zeuspizza.yoriwake.gradle.tasks.DecodeTask
import io.github.zeuspizza.yoriwake.gradle.tasks.ExplainTask
import io.github.zeuspizza.yoriwake.gradle.tasks.FetchMapTask
import io.github.zeuspizza.yoriwake.gradle.tasks.MapReportTask
import io.github.zeuspizza.yoriwake.gradle.tasks.QueryTask
import io.github.zeuspizza.yoriwake.gradle.tasks.SavingsTask
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoScoping.allProjectPackages
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoScoping.applyJacocoIncludes
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoScoping.deriveScope
import java.io.File
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.api.tasks.testing.testng.TestNGOptions
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReportBase

/**
 * Everything the plugin does to one `Test` task: the agent and its system properties, capture,
 * selection, the task-facts recorder and the in-JVM parallelism refusal.
 *
 * `doFirst` prepends, so the order these register their actions in is behaviour; the plugin's
 * characterization test pins it.
 */
internal class TestTaskWiring(internal val settings: Settings) {

    /** What [configure] decided for each `Test` task, by name, for the tasks configured after it. */
    private val configured = mutableMapOf<String, Configured>()

    /** Each `Test` task's last look, by name, added before any build script's own actions; see [LastLook]. */
    val lastLooks = mutableMapOf<String, LastLook>()

    private class Configured(
        val mapDir: File,
        val scope: List<String>?,
        val outcome: ScopeOutcome,
        /** Null for a declined task: nothing is captured, so there is nothing to decode. */
        val decode: DecodeTask.Inputs?,
        /** The filter's patterns as the build script left them; null for a declined task. */
        val fromBuildScript: TestPatterns? = null,
    )

    /**
     * Wires every `Test` task of [project], once every build script has run, without realising
     * any: each is configured when something first asks for it, as `help` never does. But where JaCoCo is
     * on and no scope could be derived, each is realised here, since its own includes then decide.
     */
    internal fun register(project: Project, extension: YoriwakeExtension) {
        val names = project.tasks.withType(Test::class.java).names.toList()
        // Read here rather than in `apply`: a build script runs after it and could set `enabled`
        // back, and `disallowChanges()` would make it throw. Read here rather than when a task is
        // realised, so a change after every build script has run is ignored, as it always was.
        val disabledOnCommandLine = settings.disabled

        // Everything below is a no-op when disabled: an escape hatch must not rewrite the host's
        // configuration.
        if (disabledOnCommandLine || !extension.enabled.getOrElse(true)) {
            names.forEach { name ->
                project.tasks.named(name, Test::class.java).configure { test ->
                    test.doFirst(YORIWAKE_ACTION) { test.logger.lifecycle("[yoriwake] ${test.path} disabled; not configured") }
                    CarryWiring.clearAlways(test, CarryWiring.dirOf(project, name))
                }
            }
            return
        }
        val values = ProjectSettings.of(project, extension, settings)
        // Once enabled, on every project the plugin wires, whether or not a task of it is ever
        // configured: a mode set where a release gate would inherit it fails the build. The rest
        // with it, so a wrong setting fails the build, and a deprecated one warns, once per project.
        listOf(
            SettingsCatalog.mode, SettingsCatalog.alwaysRun, SettingsCatalog.narrowPlainRunners,
            SettingsCatalog.fullRunBranches, SettingsCatalog.fullRunEveryBuilds, SettingsCatalog.fullRunEveryDays,
            SettingsCatalog.notReadByTests, SettingsCatalog.recordSequentially, SettingsCatalog.narrowDependencies,
            SettingsCatalog.narrowLineOnlyChanges, SettingsCatalog.pathIgnore, SettingsCatalog.pathIgnoreDefaults,
            SettingsCatalog.stampedFiles, SettingsCatalog.largeChangeThreshold, SettingsCatalog.testWrittenPathsUnread,
            SettingsCatalog.looseSourcesUnread, SettingsCatalog.failFastOrder, SettingsCatalog.maxUncoveredChangedLines, SettingsCatalog.carryCoverage,
            SettingsCatalog.reportDeselected,
        ).forEach { values[it] }
        // Validated now, so a wrong entry fails the build rather than declaring for nothing.
        val projectDir = project.rootDir.toPath().relativize(project.projectDir.toPath()).joinToString("/")
        val declarations = Declarations.parse(values[SettingsCatalog.dependsOn], projectDir, project.path, names.toSet())
        val environment = EnvironmentFingerprint.Rules(
            values[SettingsCatalog.systemPropertyIgnore],
            values[SettingsCatalog.environmentInclude],
            project.rootDir.absolutePath,
            project.gradle.gradleUserHomeDir.absolutePath,
            System.getProperty("user.home").orEmpty(),
            secretNames = values[SettingsCatalog.secretNames],
            jvmArguments = values[SettingsCatalog.jvmArgumentsStrict],
            zoneAndLocale = values[SettingsCatalog.zoneAndLocaleStrict],
            environmentReads = values[SettingsCatalog.environmentReadsStrict],
            doFirstEnvironment = values[SettingsCatalog.doFirstEnvironmentStrict],
        )

        // One instance for the whole build, so git questions are asked once rather than per `Test`
        // task. Null when the plugin loads through more than one classloader: slow, not wrong.
        val buildMemo = BuildMemo.of(project)
        val scope = deriveScope(project, buildMemo)
        // Whether a task is wired, and so has `yoriwakeExplain` and a decode, follows from the
        // project alone, except with no derived scope: then the host's own includes on the task
        // decide, and that task is realised here so a declined one still has no explain task.
        val jacoco = project.plugins.hasPlugin("jacoco")
        val decidedByTask = jacoco && scope == null

        // Only when a run asks for them by name, and written once every task in the graph is
        // configured. The property is build-scoped fingerprint state, so runs with and without it
        // are different configuration-cache entries.
        settings.counters?.let { path ->
            project.gradle.taskGraph.whenReady { buildMemo?.writeCountsTo(File(path)) }
        }

        // Here, as no container may be configured any more once a task is being realised.
        if (judgesChanges(settings)) TaskLookups.of(project).follow(project.rootProject)

        val wiredTasks = mutableMapOf<String, Boolean>()
        val query = QueryTask.register(project, names) { wiredTasks[it] == true }
        val relatedBase = settings.base ?: RelatedRender.BASE
        val related = QueryTask.register(project, names, relatedBase) { wiredTasks[it] == true }
        ChangedCoverageTask.register(project)
        UnwatchedTests.tell(project, names)
        FetchMapTask.registerAll(project, names) { wiredTasks[it] == true }
        names.forEach { name ->
            // The denominator every per-task figure needs: `Test` tasks, not projects.
            buildMemo?.count(TEST_TASKS_COUNTER)
            val test = project.tasks.named(name, Test::class.java)
            test.configure { timedConfigure(project) { configure(project, it, scope, values, environment, buildMemo, projectDir, declarations) } }
            val wired = if (decidedByTask) configured.getValue(test.get().name).decode != null else jacoco
            wiredTasks[name] = wired

            // Registered by name, configured only when asked for: configuring one realises its
            // `Test` task, whose wiring above has then decided what these read.
            AuditTask.register(
                project, name, settings,
                outcome = { t ->
                    configured.getValue(t.name).let { Triple(it.mapDir, it.outcome as? ScopeOutcome.NotApplied, it.scope) }
                },
                // Resolved when the entry stores, after every git call this build makes.
                gitFailed = project.provider { buildMemo?.failed() == true },
                // Resolved when the cache entry stores, so it is the build's whole configure cost; a
                // reused entry replays the last configuring build's figure, and the verdict says so.
                configureCost = project.provider { BuildMemo.of(project)?.configureCost() },
            )
            MapReportTask.registerAll(project, name) { t -> configured.getValue(t.name).let { it.mapDir to it.outcome as? ScopeOutcome.NotApplied } }
            SavingsTask.register(project, name) { t -> configured.getValue(t.name).mapDir }
            DoctorTask.register(
                project, name, File(project.mapsHome(), AgentContract.MAP_ROOT_DIR),
                outcome = { t -> configured.getValue(t.name).let { it.mapDir to it.outcome as? ScopeOutcome.NotApplied } },
                settings = values,
            )
            // A nested build (an included build, buildSrc) is not judged by the trial, so its tests are not wired.
            if (settings.trial && project.gradle.parent == null) TrialWiring.wire(project, name, settings)
            if (wired) {
                ExplainTask.register(project, name, settings, values, environment, declarations, query, related, relatedBase) { t ->
                    configured.getValue(t.name).let { Triple(it.mapDir, it.outcome, it.fromBuildScript) }
                }
                FetchMapTask.register(project, name, values, environment) { t ->
                    configured.getValue(t.name).let { it.mapDir to it.outcome }
                }
                DecodeTask.register(project, name) { t -> configured.getValue(t.name).decode }
                if (settings.isolatedWithinBudget != null) {
                    IsolatedCompanion.register(project, name, settings.isolatedCaptureForks) { t ->
                        configured.getValue(t.name).decode?.mapDir
                    }
                }
                // A failed run restores the host's JaCoCo file in the decode; a report reads it after.
                project.tasks.withType(JacocoReportBase::class.java).configureEach {
                    it.mustRunAfter(DecodeTask.nameFor(name))
                }
            }
        }
        if (values[SettingsCatalog.carryCoverage] && wiredTasks["test"] == true) CarryWiring.wireReport(project)
    }

    /**
     * Times [body] as the plugin's configure cost. Once however the calls nest: a `Test` task
     * realised inside the pass at `projectsEvaluated` must not be counted twice.
     */
    internal fun <T> timedConfigure(project: Project, body: () -> T): T {
        val memo = BuildMemo.of(project)
        if (memo == null || TIMING.get()) {
            return body()
        }
        TIMING.set(true)
        try {
            return memo.time(CONFIGURE_COUNTER, body)
        } finally {
            TIMING.set(false)
        }
    }

    private fun configure(
        project: Project,
        test: Test,
        scope: List<String>?,
        values: SettingValues,
        environment: EnvironmentFingerprint.Rules,
        buildMemo: BuildMemo?,
        projectDir: String,
        declarations: List<Declarations.Declaration>,
    ) {
        val setByTheBuild = RunsNone.ownProperties(test).keys
        val schedule = Schedule.Limits(values[SettingsCatalog.fullRunEveryBuilds], values[SettingsCatalog.fullRunEveryDays])
        val mapDir = MapLocation.forTask(project.mapsHome(), test.path)
        val scopeOutcome = applyJacocoIncludes(project, test, scope)
        // Every build script has run: after any doFirst they added, however early.
        LastLook.moveLast(test)

        // Decline, do not throw, and do not capture: a map without an applied scope has unknown
        // extent, and selection on it could skip a failing test.
        if (scopeOutcome is ScopeOutcome.NotApplied) {
            // For the tasks that report on this one, such as the owner's `yoriwakeAudit<Task>`: they then
            // give the refusal instead of "task not found".
            configured[test.name] = Configured(mapDir, scope, scopeOutcome, decode = null)
            CarryWiring.clearAlways(test, CarryWiring.dirOf(project, test.name))
            val runAnswers = Settings.raw(project, RunAnswers.PROPERTY)
            val ownPatterns = TestPatterns.of(test.filter)
            val answerName = MapLocation.sanitize(TaskFailures.treePath(project, test.name))
            test.doFirst(YORIWAKE_ACTION) {
                // No decode follows to say it, and a task that is skipped does not come here.
                leaveDeclined(test, runAnswers.orNull, answerName, ownPatterns, scopeOutcome.kind.token)
                deleteLeftHandOff(mapDir)
                // The tests run, and the last run's failures are not theirs.
                runCatching { LastRun.fileIn(mapDir).delete() }
                test.logger.lifecycle(
                    "[yoriwake] ${test.path} declined, ${scopeOutcome.kind.token}: ${scopeOutcome.detail}. " +
                        "Nothing is captured or selected " +
                        "for this task and every run of it is a full run. This is a limitation of " +
                        "the plugin, not a problem with your build. The only trace it leaves is " +
                        "on your jacoco settings: classes with no code-source location are " +
                        "instrumented, and the JDK's reflection classloaders are not."
                )
            }
            // Once more where the tests ran: an action of the build's that runs after the one above may ignore their failures.
            test.doLast(YORIWAKE_ACTION) { leaveDeclined(test, runAnswers.orNull, answerName, ownPatterns, scopeOutcome.kind.token) }
            return
        }

        JacocoSwap.register(project, test, settings.jacocoDefault)
        val agent = injectAgent(project, test, project.provider { JacocoSwap.line(project, test) })

        // Validated at configuration time so a typo fails the build now rather than protecting
        // nothing. The agent re-parses the same string in the test JVM.
        val alwaysRun = ProjectSettings.alwaysRun(values, settings)
        if (alwaysRun.isNotEmpty()) {
            val joined = alwaysRun.joinToString(",")
            runCatching { io.github.zeuspizza.yoriwake.agent.select.AlwaysRun.from(joined) }.onFailure { refused ->
                throw org.gradle.api.InvalidUserDataException(
                    "[yoriwake] ${test.path}: ${refused.message}", refused,
                )
            }
            test.systemProperty(ALWAYS_RUN_PROPERTY, joined)
        }

        test.systemProperty(MAP_DIR_PROPERTY, mapDir.absolutePath)
        // Raw records stay beneath the map, inspectable after a run; the decoder writes the map.
        val runPlan = runPlan(
            settings,
            { selectionWidening(project, settings, mapDir, buildMemo) },
            { since ->
                // Not a build-wide git failure: a scan git cannot answer declines this task alone.
                ChangeDetection.scanCommitMessages(
                    { ChangeDetection.cachedRawGit(project.providers, project.rootDir, buildMemo, it, recordFailures = false) },
                    since,
                )
            },
            values[SettingsCatalog.fullRunBranches],
            {
                // Not a build-wide git failure either: a branch git cannot read declines this run alone.
                ChangeDetection.checkedOut {
                    ChangeDetection.cachedRawGit(project.providers, project.rootDir, buildMemo, it, recordFailures = false)
                }
            },
            scheduled = { if (schedule.set) scheduleDue(project, mapDir, schedule) else null },
        )
        val selecting = runPlan.selecting
        if (settings.mode == Strictness.OPTIMISTIC) {
            if (selecting) {
                // The test JVM's own copy: absent, it applies the safe rule.
                test.systemProperty(MODE_PROPERTY, Strictness.OPTIMISTIC.token())
            } else {
                val line = modeIgnored(runPlan)
                test.doFirst(YORIWAKE_ACTION) { test.logger.lifecycle("[yoriwake] ${test.path}: $line") }
            }
        }
        if (selecting && !runPlan.observing && values[SettingsCatalog.failFastOrder]) {
            // At execution, so it is no input: the same tests run in either order.
            test.doFirst(YORIWAKE_ACTION) { test.systemProperty(FAIL_FAST_ORDER_PROPERTY, "true") }
        }
        // Applied by now, if at all: this runs once every build script has. Only the task an image is made
        // from has JUnit's listener on; any other test task writes nothing.
        if ((selecting || runPlan.complementing) && project.plugins.hasPlugin(GRAALVM_PLUGIN)) {
            test.systemProperty(NATIVE_TEST_IDS_PROPERTY, "true")
        } else if (selecting || runPlan.complementing) {
            // Another project's image may be made from the ids this task lists. An input: without it, `test`
            // would be up to date in a build that makes the image after one that listed none left out.
            val image = nativeTestImageBuild(project, test, buildMemo)
            test.inputs.property("yoriwake.nativeTestIdsReadBy", image).optional(true)
            test.doFirst(YORIWAKE_ACTION) { if (image.isPresent) test.systemProperty(NATIVE_TEST_IDS_PROPERTY, "true") }
        }
        if (selecting || runPlan.complementing) {
            // A list that could not be written is said by the run that tried: up to date or from the cache,
            // the next build would make the image without those tests and say nothing.
            test.outputs.upToDateWhen { !NativeImageIds.notListed(mapDir) }
            test.outputs.doNotCacheIf("the last run could not list the tests it left out") { NativeImageIds.notListed(mapDir) }
        }
        if (runPlan.observing) {
            // Beside the selecting properties configureSelection sets, or a decline's refusal.
            test.systemProperty(OBSERVE_PROPERTY, "true")
        }
        val strictUnion = values[SettingsCatalog.loadedClassesStrict]
        if (values[SettingsCatalog.nativeReviewedStrict]) test.systemProperty(NATIVE_REVIEWED_STRICT_PROPERTY, "true")
        val lineEndingsStrict = values[SettingsCatalog.lineEndingsStrict]
        // An input of every run, recording ones too: the digests a map keeps follow it. Only when on,
        // so a build without it keeps the key it had.
        if (lineEndingsStrict) test.inputs.property("yoriwake.lineEndingsStrict", true)
        if (lineEndingsStrict && (selecting || runPlan.complementing)) runAgainOnOtherLineEndings(test, mapDir, project.rootDir)
        val buildOutputStrict = values[SettingsCatalog.buildOutputStrict]
        if (buildOutputStrict) {
            test.inputs.property("yoriwake.buildOutputStrict", true)
            runAgainOnMovedReads(test, mapDir, project.rootDir, lineEndingsStrict, values[SettingsCatalog.stampedFiles], selecting || runPlan.complementing)
            if (selecting) runAgainOnATellingRecord(test, mapDir, project.rootDir, environment)
        }
        val strictStart = StrictStart.of(values)
        // As above: a map says which of them it was recorded under, and a result found without one
        // must not stand in for a run with it.
        if (strictStart.names.isNotEmpty()) {
            test.inputs.property("yoriwake.strictStart", strictStart.names)
            runAgainOnAnUnseenStart(test, mapDir, strictStart, narrows = selecting || runPlan.complementing)
        }
        if (strictStart.nestedLauncher) test.systemProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, "true")
        // What a map holds of the environment follows these, so a recording that has no other reason to runs again.
        ENVIRONMENT_SETTINGS.filter { values[it] }.forEach { test.inputs.property("yoriwake.${it.name}", true) }
        if (selecting && !runPlan.observing) keyOnWhatIsCompared(test, mapDir, project.rootDir, environment, strictStart, buildOutputStrict, lineEndingsStrict)
        if (values[SettingsCatalog.attributeReadsStrict]) test.systemProperty(ATTRIBUTE_READS_STRICT_PROPERTY, "true")
        if (values[SettingsCatalog.jdkInternalsStrict]) test.systemProperty(JDK_INTERNALS_STRICT_PROPERTY, "true")
        val recording = settings.loaded && !strictUnion
        // Why it refused, not just that it did. A build's own `test.includes`/`excludes` define
        // which classes are tests and do not refuse; `--tests` and per-run filters narrow the run
        // and do. The patterns set by now are the build script's: this runs once every build script
        // and `afterEvaluate` has, and before an IDE's test launcher adds its own. Copied as plain
        // sets, so the provider keeps no task reference beyond the one it already reads. A provider
        // resolves when the configuration cache stores its entry, before a test launcher's patterns
        // arrive, so the actions that must see them read the filter themselves.
        val fromBuildScript = TestPatterns.of(test.filter)
        val recordsDir = CoverageDecoder.recordsDir(mapDir)
        test.systemProperty(RECORDS_DIR_PROPERTY, recordsDir.absolutePath)
        test.systemProperty(CAPTURE_ROOT_PROPERTY, project.rootDir.absolutePath)
        // First, so of our actions its own runs last but for the last look: after the selecting action has
        // decided whether this run captures. The build's own `doFirst` actions still run after it.
        recordClasspathFiles(project, test, mapDir, selecting, buildMemo, lineEndingsStrict, buildOutputStrict, strictStart.aliasReads)
        observeWorkingTree(
            project, test, mapDir, selecting, buildMemo, startReading(project, buildMemo),
            recording = runPlan.asked == RunPlan.Kind.RECORD,
        )
        discardPreviousRecords(test, recordsDir)
        recordWhetherTheRunDates(test, recordsDir, fromBuildScript)
        val execution: Provider<File> = project.provider { (test.extensions.findByName("jacoco") as? JacocoTaskExtension)?.destinationFile }
        val carries = values[SettingsCatalog.carryCoverage]
        // The safe rule's alone: what another run leaves out says nothing of what it would cover now.
        val carriesNow = carries && selecting && !runPlan.observing && settings.mode != Strictness.OPTIMISTIC
        val carriedDir = CarryWiring.dirOf(project, test.name)
        if (carries) CarryWiring.declare(test, mapDir, carriedDir, asked = runPlan.asked == RunPlan.Kind.SELECT) else CarryWiring.clearAlways(test, carriedDir)
        val forking = project.provider { "forkEvery=${test.forkEvery}" }
        // A complement run's tests ran elsewhere, and an observing run leaves none out.
        val reportsDeselected = values[SettingsCatalog.reportDeselected] && selecting && !runPlan.observing
        if (reportsDeselected) ReportDeselectedWiring.declare(test)
        val afterTest = AfterTest(
            afterTestPending(recordsDir),
            listOfNotNull(
                RestoreHostCoverage(recordsDir, execution),
                if (!carriesNow) null else CarryWiring.Step(
                    mapDir, carriedDir, test.temporaryDir, execution, project.provider { unionFilterOf(test).orEmpty() }, forking, classpathFacts(project, test, changedPaths = emptyList()),
                ),
                if (reportsDeselected) ReportDeselectedWiring.step(test, mapDir) else null,
            ),
        )
        afterTest.attachTo(test)

        // Where the test JVMs list the classes they loaded. Cleared every run, so old files never
        // pass for this run's output. On a selecting run too: one that runs everything dates the
        // map, and the union must describe that commit.
        val loadedDir = CoverageDecoder.loadedDir(mapDir)
        test.doFirst(YORIWAKE_ACTION) {
            if (declinedUnderDevelocity(test)) return@doFirst
            loadedDir.deleteRecursively()
        }
        if (recording) {
            test.systemProperty(LOADED_DIR_PROPERTY, loadedDir.absolutePath)
        }
        configureNonPlatformRunner(test, agent, selecting, runPlan.observing, values[SettingsCatalog.narrowPlainRunners])

        val filterVerdict = project.provider { readFilterVerdict(test, fromBuildScript) }
        // Only when on, so a build without it keeps the key it had: a selecting run's record holds more under it.
        if (selecting && values[SettingsCatalog.complementStampStrict]) test.inputs.property("yoriwake.complementStampStrict", true)
        fun stampIdentity(): StampIdentity {
            val reads = StampIdentity.MapReads(mapDir, environment, secretFiles(project))
            return StampIdentity.of(
                project, test, agent, lineEndingsStrict, strictStart, reads.takeIf { buildOutputStrict }, environment.secretNames,
                reads.takeIf { values[SettingsCatalog.complementStampStrict] },
            )
        }

        // Registered in this order because `doFirst` prepends: the recorder must run before the
        // parallelism check can throw, so `yoriwakeAudit` can name the cause; the isolation after
        // that check, which may switch capture off.
        isolateWhileCapturing(test, runPlan, mapDir)
        // The scan patterns this run's own pick excludes, for the companion to run: no test is left out by them.
        val pickedOut = HashSet<String>()
        isolateWithinBudget(project, test, runPlan, mapDir, fromBuildScript, buildMemo, pickedOut)
        refuseInJvmParallelism(
            test, mapDir, runPlan.declines.firstOrNull()?.kind, runPlan.observing,
            values[SettingsCatalog.recordSequentially], recording = runPlan.asked == RunPlan.Kind.RECORD,
        )
        // After it, so its action runs before the parallelism action turns the engines' switches
        // off: a selecting run compares the host's own values, which it keeps.
        recordEnvironment(test, mapDir, selecting, environment, dependencyOutputs(project, test), strictStart, lineEndingsStrict)
        val leavesNoMap = recordsNothing(
            DevelocityDetection.provider(project, test), fromBuildScript,
            sequentially = values[SettingsCatalog.recordSequentially] && runPlan.asked == RunPlan.Kind.RECORD,
        ).takeIf { runPlan.kind == RunPlan.Kind.RECORD || runPlan.observing }
        leavesNoMap?.let { recordWhereNoMapIs(test, mapDir, it) }
        recordTaskFacts(test, mapDir, leavesNoMap)
        val look = if (runPlan.declines.isEmpty()) {
            // Registered before the marker's deletion, so it runs after it and may write one.
            if (runPlan.complementing) configureComplement(project, test, mapDir, runPlan, buildMemo, lineEndingsStrict, buildOutputStrict, stampIdentity())
            // One a declined run left when its decode never ran must not discard this capture.
            val leftAlone = declinedLeftAloneMarker(recordsDir)
            test.doFirst(YORIWAKE_ACTION) { leftAlone.delete() }
            configureSelection(project, test, mapDir, buildMemo, runPlan, fromBuildScript, values, environment,
                projectDir, declarations.filter { it.task == test.name }, setByTheBuild)
        } else {
            if (!runPlan.observing) nameUncompiledSources(project, test, mapDir, buildMemo)
            declineSelection(test, mapDir, runPlan)
            null
        }
        if (runPlan.notes.isNotEmpty()) {
            val notes = runPlan.notes
            test.doFirst(YORIWAKE_ACTION) { notes.forEach { test.logger.lifecycle("[yoriwake] ${test.path}: $it") } }
        }
        // After every selection action, so it runs before them; each returns on it. A declined run
        // was asked to select, so tests named on it still run as named.
        if (runPlan.asked != RunPlan.Kind.RECORD) declineNamedTests(test, mapDir, fromBuildScript, runPlan.observing)
        reportResolvedConfiguration(project, test, mapDir, scopeOutcome, fromBuildScript)
        if (selecting) startSelectionRecord(test, mapDir, stampIdentity())
        // After every selection, capture and recording action, so it runs before them: the mode the test
        // JVM and each of those reads is the one this run decided, whatever a build script set there. Only
        // the key check, the Develocity decline and [CompiledScope], below, run earlier; none reads it.
        val decidedMode = Strictness.OPTIMISTIC.token().takeIf { selecting && settings.mode == Strictness.OPTIMISTIC }
        test.doFirst(YORIWAKE_ACTION) {
            if (test.systemProperties[MODE_PROPERTY]?.toString() != decidedMode) {
                // Absent is the safe rule, so a safe run's JVM gets none.
                test.setSystemProperties(test.systemProperties - MODE_PROPERTY + listOfNotNull(decidedMode?.let { MODE_PROPERTY to it }))
            }
        }
        // Before any action that would use the key: each reads a failure as something it could not compare.
        test.doFirst(YORIWAKE_ACTION) { if (!declinedUnderDevelocity(test)) requireUsableKey() }
        // Last but one, so every action below it returns on it. See declinedUnderDevelocity.
        declineUnderDevelocity(project, test, mapDir)
        // Last, so its action runs first: whatever reads the JaCoCo agent, or keeps it on a declined
        // run, sees the scope it starts with.
        CompiledScope.register(project, test, mapDir, scopeOutcome, buildMemo)
        // Decided at execution time, since Gradle applies --tests after afterEvaluate. A filter of
        // the build script's own, the tests it leaves out on every run, still makes the whole task:
        // the union is kept with its digest. `wholeTask` also requires recording: a run with the
        // lists switched off produces no union.
        val wholeTask = project.provider { filterVerdict.get().definesTheTask && recording }
        val notWholeTask = project.provider {
            if (strictUnion) "it ran with loadedClassesStrict"
            else if (!recording) "it ran with -P${Settings.LOADED}=false" else "its tests were filtered by ${filterVerdict.get().detail}"
        }
        val unionFilter = project.provider { unionFilterOf(test).orEmpty() }
        // Only a run that executed the whole suite may date the map, since unobserved records keep
        // their age; a fail-fast run may not. For selecting runs that is known only at execution
        // time and carried in a marker file. See FilterVerdict.datesTheMap for the filters that
        // still date it. These resolve when the configuration cache stores its entry; a filter
        // that gained patterns later overrides them through recordWhetherTheRunDates's marker.
        val datesTheMap = project.provider { filterVerdict.get().datesTheMap(test.failFast) }
        // Why a run that cannot date the map left it as it was; empty when it can.
        val undatedReason = project.provider { filterVerdict.get().undatedBy(test.failFast).orEmpty() }

        // The packages the union may speak for, resolved lazily once every project is evaluated.
        val loadedScope = project.provider { allProjectPackages(project) }

        configured[test.name] = Configured(
            mapDir, scope, scopeOutcome,
            DecodeTask.Inputs(
                mapDir, scopeOutcome, selecting, runPlan.observing, runPlan.asked == RunPlan.Kind.SELECT, runPlan.complementing,
                wholeTask, loadedScope, datesTheMap, undatedReason,
                // What this run asked for; the decoder still checks that each JVM ran one class.
                isolated = settings.isolatedCapture && !selecting,
                isolatedWithinBudget = settings.isolatedWithinBudget != null && !selecting,
                afterTest = afterTest,
                scheduleSet = schedule.set,
                optimistic = selecting && settings.mode == Strictness.OPTIMISTIC,
                fullRunPolicy = values[SettingsCatalog.fullRunBranches].isNotEmpty() || schedule.set,
                ideStateStrict = values[SettingsCatalog.ideStateStrict],
                namedTestsHint = values[SettingsCatalog.namedTestsHint],
                keepsProbesUnder = if (carries) forking else null,
                secretNames = environment.secretNames,
                secretFiles = secretFiles(project),
                environmentReads = environment.environmentReads,
                notWholeTask = notWholeTask,
                unionFilter = unionFilter,
                listedDigest = trustedDigest(project, settings, mapDir)?.digest,
                leavesClassesOut = project.provider { test.includes.isNotEmpty() || (test.excludes - pickedOut).isNotEmpty() },
                stopsAtFirstFailure = project.provider { test.failFast },
                retries = project.provider { retries(test) },
                failsOnRetryPass = project.provider { failsOnRetryPass(test) },
                retriesAllBelow = project.provider { retriesAllBelow(test) },
                settingsOn = SettingsTable.On.of(values, optimistic = settings.mode == Strictness.OPTIMISTIC),
            ),
            fromBuildScript,
        )
        test.finalizedBy(DecodeTask.nameFor(test.name))
        // The decode sums every test JVM's: Gradle may drop what a test JVM prints as it exits.
        test.systemProperty(TALLY_BY_DECODE_PROPERTY, "true")
        // After the last of yoriwake's properties: one the build sets later is told from these.
        look?.wiredAs(test)

        // Once per build, not per project: one git failure makes every project force.
        buildMemo?.failureToReport()?.let { failure ->
            project.logger.lifecycle(
                "[yoriwake] $failure, so no change set could be computed and every task in this build " +
                    "runs in full. `yoriwakeAudit<Task>` reports this as `git-unavailable`."
            )
        }
    }

    /**
     * Removes the previous run's raw records before this one writes any: the decoder folds in
     * whatever the directory holds.
     */
    private fun discardPreviousRecords(test: Test, recordsDir: File) {
        val marker = ranMarker(recordsDir)
        // The decisions file beside the map goes too: the agent writes it at JVM exit, so a run
        // whose agent never loaded would leave the previous run's decisions next to a fresh map.
        val decisions = File(recordsDir.parentFile, AgentContract.DECISIONS_FILE)
        // As does an observation, which describes the run that wrote it.
        val observation = File(recordsDir.parentFile, AgentContract.OBSERVATION_FILE)
        val mapDir = recordsDir.parentFile
        test.doFirst(YORIWAKE_ACTION) { task ->
            observation.delete()
            deleteLeftHandOff(mapDir)
            if (decisions.isFile && !decisions.delete()) {
                task.logger.warn(
                    "[yoriwake] ${task.path}: could not delete $decisions; if it survives this run it " +
                        "describes the previous one."
                )
            }
            decisions.parentFile.listFiles { file ->
                file.name.startsWith("${AgentContract.DECISIONS_FILE}.") &&
                    file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
            }?.forEach { part ->
                if (!part.delete()) {
                    task.logger.warn(
                        "[yoriwake] ${task.path}: could not delete $part; if it survives this run it " +
                            "merges the previous run's decisions into this one."
                    )
                }
            }
            // A worker directory that cannot be deleted (a file held open on Windows) makes
            // ExecRecordWriter refuse it, so that worker captures nothing. Said out loud.
            if (!recordsDir.deleteRecursively() && recordsDir.exists()) {
                runCatching { Outcomes.noteLeft(recordsDir) }
                task.logger.warn(
                    "[yoriwake] ${task.path}: could not clear $recordsDir, so this run may capture " +
                        "nothing and may merge records left by an earlier one. Delete it by hand " +
                        "if selection stops narrowing."
                )
            }
            marker.parentFile.mkdirs()
            marker.writeText(ChangeSetFile.process)
            recordTestWall(task as Test, testWallMarker(recordsDir.parentFile), failureOfNoTestMarker(recordsDir))
        }
    }

    /**
     * Writes this run's wall time, from its tests' start to their end, for the decode to record beside
     * the map: a budgeted recording measures its cost against it ([IsolatedPick.Wall]). Within the
     * action that marks the run as one that executed, so it adds no action of its own. [ofNoTest] is
     * written when a failure belongs to no test class. Also tells [BuildsAtOnce] that the tests ended,
     * and whether they passed.
     */
    private fun recordTestWall(test: Test, marker: File, ofNoTest: File) {
        test.addTestListener(object : TestListener {
            override fun beforeSuite(suite: TestDescriptor) {}
            override fun afterSuite(suite: TestDescriptor, result: TestResult) {
                markFailureOfNoTest(suite, result, ofNoTest)
                if (suite.parent != null) return
                BuildsAtOnce.ended(marker.parentFile, passed = result.resultType != TestResult.ResultType.FAILURE)
                runCatching { writeAtomically(marker, ((result.endTime - result.startTime) / 1000.0).toString()) }
            }
            override fun beforeTest(testDescriptor: TestDescriptor) {}
            override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
        })
    }

    /**
     * Records, as the task executes, why this run cannot date the map and what filters it, for the decode to read:
     * the decode's own inputs were fixed when the configuration cache stored its entry, before an
     * IDE's test launcher added the tests it was asked to run. Deleted first, so an earlier run's
     * reason never outlives it; when it cannot be written, those inputs decide.
     */
    private fun recordWhetherTheRunDates(test: Test, recordsDir: File, fromBuildScript: TestPatterns) {
        val marker = undatedRunMarker(recordsDir)
        val filterMarker = runFilterMarker(recordsDir)
        test.doFirst(YORIWAKE_ACTION) {
            marker.delete()
            filterMarker.delete()
            fun write(file: File, text: String?) = text?.let {
                runCatching {
                    file.parentFile.mkdirs()
                    file.writeText(it)
                }
            }
            if (declinedUnderDevelocity(test)) {
                write(filterMarker, "Develocity, which ran the tests or may have chosen them")
                return@doFirst
            }
            val verdict = readFilterVerdict(test, fromBuildScript)
            write(filterMarker, if (runsDry(test)) RunStatus.DRY_RUN else verdict.detail.takeIf { verdict.ofThisRun })
            write(marker, verdict.undatedBy(test.failFast))
        }
    }

    /**
     * Digests the build-produced files on the test classpath before the build's own `doFirst` actions,
     * for the decode to write beside the map; see [ClasspathFiles]. Before the JVM starts, so a file
     * a test writes into a classpath directory is never recorded. A selecting run that narrows
     * captures nothing, so it walks nothing.
     */
    private fun recordClasspathFiles(
        project: Project,
        test: Test,
        mapDir: File,
        selecting: Boolean,
        buildMemo: BuildMemo?,
        lineEndingsStrict: Boolean,
        buildOutputStrict: Boolean,
        aliasReads: Boolean,
    ) {
        val pending = pendingClasspathFiles(mapDir)
        val fullRunMarker = fullRunMarker(CoverageDecoder.recordsDir(mapDir))
        val classpath = test.classpath
        val buildDirs = projectFacts(project, buildMemo).buildDirs.values.toList()
        val rootDir = project.rootDir
        val homes = dependencyHomes(project)
        val identities = moduleIdentities(project)
        val digests = TransformDigests.usedBy(test, project)
        val modules = File(mapDir, ClasspathRecord.MODULES_FILE)
        test.systemProperty(AgentContract.JAR_MODULES_PROPERTY, modules.absolutePath)
        val inner = File(mapDir, InnerDirectories.FILE)
        if (aliasReads) test.systemProperty(AgentContract.INNER_DIRECTORIES_PROPERTY, inner.absolutePath)
        test.doFirst(YORIWAKE_ACTION) {
            pending.delete()
            ClasspathRecord.pending(mapDir).delete()
            ClasspathRecord.pendingDirs(mapDir).delete()
            modules.delete()
            inner.delete()
            if (declinedUnderDevelocity(test)) return@doFirst
            if (selecting && !fullRunMarker.isFile) return@doFirst
            // The resolved classpath, for a later bump to be compared with; none recorded leaves a
            // bump forcing until a capture records one.
            runCatching {
                val record = ClasspathRecord.of(classpath.files, identities.get(), buildDirs, rootDir, homes, digests.memo())
                ClasspathRecord.write(ClasspathRecord.pending(mapDir), ClasspathRecord.pendingDirs(mapDir), record)
                ClasspathRecord.writeModules(modules, record)
            }.onFailure { test.logger.info("[yoriwake] ${test.path}: no resolved classpath recorded ($it)") }
            // None listed: the test JVMs count as having read every file.
            if (aliasReads) InnerDirectories.record(mapDir, classpath.files, buildDirs, rootDir, homes)
                ?.let { test.logger.info("[yoriwake] ${test.path}: the directories of its classpath could not be listed ($it)") }
            val walk = runCatching {
                ClasspathFiles.table(
                    classpath.files, buildDirs, rootDir, homes, text = TrackedText(rootDir, byBytes = lineEndingsStrict),
                    digests = digests.memo(),
                )
            }
                .getOrElse { ClasspathFiles.Walk.Refused(it.toString()) }
            when (walk) {
                is ClasspathFiles.Walk.Found ->
                    runCatching {
                        CoverageDecoder.writeClasspathFilesTo(pending, if (buildOutputStrict) ReadByPath.started(walk.digests, mapDir, buildDirs) else walk.digests)
                    }
                // No table: the next selecting run forces as unrecorded and captures again.
                is ClasspathFiles.Walk.Refused -> test.logger.info(
                    "[yoriwake] ${test.path}: no classpath file digests recorded (${walk.reason})"
                )
            }
        }
    }

    /**
     * Records the test JVM's environment before the build's own `doFirst` actions, for the decode to write
     * beside the map; see [EnvironmentFingerprint]. Under `doFirstEnvironmentStrict` [LastLook] records it
     * after them. Only a run that captures records it, as the
     * classpath files are.
     */
    private fun recordEnvironment(
        test: Test,
        mapDir: File,
        selecting: Boolean,
        rules: EnvironmentFingerprint.Rules,
        outputs: Provider<Set<File>>,
        strictStart: StrictStart,
        lineEndingsStrict: Boolean,
    ) {
        val pending = File(mapDir, EnvironmentFingerprint.PENDING_FILE)
        val inputsPending = File(mapDir, TestInputs.PENDING_FILE)
        val fullRunMarker = fullRunMarker(CoverageDecoder.recordsDir(mapDir))
        val rootDir = test.project.rootDir
        val secretFiles = secretFiles(test.project)
        val handOver = if (rules.environmentReads) TestEnvironment.of(test.project).also(test::usesService) else null
        if (rules.doFirstEnvironment) lastLooks[test.name]?.environment = LastLook.EnvironmentLook(rules, secretFiles, handOver)
        test.doFirst(YORIWAKE_ACTION) {
            handOver?.get()?.take(mapDir)
            pending.delete()
            inputsPending.delete()
            ValueDigests.writeNoted(mapDir, ValueDigests.Protection.NONE)
            if (declinedUnderDevelocity(test)) return@doFirst
            if (selecting && !fullRunMarker.isFile) return@doFirst
            val protection = rules.protection(files = secretFiles.get())
            // None recorded: the next selecting run runs everything and records one.
            runCatching {
                val view = environmentView(test, strict = strictStart)
                EnvironmentFingerprint.writePending(mapDir, view, rules, protection)
                handOver?.get()?.handOver(mapDir, EnvironmentFingerprint.Handed(view, rules))
            }
                .onFailure { test.logger.info("[yoriwake] ${test.path}: no environment fingerprint recorded ($it)") }
            // None recorded: until the next capture records one, a build file's edit forces, or with
            // narrowDependencies is judged by its text.
            runCatching { TestInputs.writePending(mapDir, testInputsView(test, rootDir, outputs.orNull, rules.doFirstEnvironment), rules, protection, lineEndingsStrict) }
                .onFailure { test.logger.info("[yoriwake] ${test.path}: no test inputs recorded ($it)") }
            runCatching { ValueDigests.writeNoted(mapDir, protection) }
        }
    }

    /**
     * Observes the working tree at the start of the run, as the tests will see it, for the decode
     * to write beside the map. See [WorkingTree]. Registered before the doFirst actions it depends on,
     * because `doFirst` prepends.
     */
    private fun observeWorkingTree(
        project: Project,
        test: Test,
        mapDir: File,
        selecting: Boolean,
        buildMemo: BuildMemo?,
        startReading: String?,
        recording: Boolean,
    ) {
        val dated = pendingSnapshot(mapDir)
        val stats = pendingStats(mapDir)
        val head = pendingHead(mapDir)
        // The tree, like HEAD, is read before compilation, at configuration: an edit between the two
        // would otherwise be in the snapshot while the compiled classes predate it.
        if (startReading != null) {
            startTree(project, mapDir, buildMemo, recording)
        }
        test.doFirst(YORIWAKE_ACTION) {
            // One left by an earlier build describes its tree; the undated one only 0.1 wrote, the
            // dated one in the map directory only 0.2.
            head.delete()
            File(mapDir, WorkingTree.SNAPSHOT_FILE + ".undated").delete()
            File(mapDir, WorkingTree.SNAPSHOT_FILE + ".dated").delete()
            if (declinedUnderDevelocity(test)) return@doFirst
            val reading = startReading?.let(CaptureStart::decode)
            if (reading == null) {
                // No start reading this build: the decode removes the stamp and the snapshot, and the
                // next run refuses and captures. The start file stays: every map's capture shares it,
                // and without this run's id the decode does not read it.
                return@doFirst
            }
            val pending = CaptureStart.Pending(reading, WorkingTree.startId(dated), WorkingTree.startId(stats))
            runCatching { writeAtomically(head, pending.encode()) }
        }
    }

    /**
     * Writes the two start files. A run asked to record ([recording]) has its sources ask git, so its
     * configuration cache entry outlives an edit; any other needs the listing for its change set,
     * and hands it over rather than ask git twice.
     */
    private fun startTree(project: Project, mapDir: File, memo: BuildMemo?, recording: Boolean) {
        val rootDir = project.rootDir
        val excluded = projectFacts(project, memo).excludedPaths
        val git = { arguments: List<String> -> ChangeDetection.cachedRawGit(project.providers, rootDir, memo, arguments) }
        val listed = if (recording) null else WorkingTree.configuredListing(rootDir, excluded, memo, git)
        // Asked outside the memo's compute below: git memoises through the same map.
        val tracked = if (recording) null else git(TRACKED_PATHS)
        val stats = {
            project.providers.of(WorkingTreeStatsSource::class.java) {
                it.parameters.rootDir.set(rootDir.absolutePath)
                it.parameters.file.set(pendingStats(mapDir).absolutePath)
                it.parameters.asksGit.set(recording)
                // Unset when git could not answer, which the source reads as exactly that.
                tracked?.let { said -> it.parameters.tracked.set(said) }
                it.parameters.excluded.set(excluded.joinToString("\u0000"))
            }
        }
        // One provider per build, so its stat of every tracked file runs once, not once per task.
        val statsRead = runCatching { (memo?.provider(YoriwakePlugin.CAPTURE_STATS_KEY + rootDir.path, stats) ?: stats()).get() }
        val start = pendingSnapshot(mapDir)
        val snapshot = {
            project.providers.of(WorkingTreeStartSource::class.java) {
                it.parameters.rootDir.set(rootDir.absolutePath)
                it.parameters.file.set(start.absolutePath)
                it.parameters.asksGit.set(recording)
                it.parameters.excluded.set(excluded.joinToString("\u0000"))
                listed?.let { joined -> it.parameters.listed.set(joined) }
            }
        }
        // One provider per build as well: hashing the tree once per task took over ten minutes on a
        // build with a large ignored tree and hundreds of test tasks.
        val shared = memo?.let { m ->
            m.provider(YoriwakePlugin.CAPTURE_SNAPSHOT_KEY + rootDir.path + "\u0000" + start.path) {
                m.count(YoriwakePlugin.WORKTREE_SNAPSHOT_COUNTER)
                snapshot()
            }
        }
        val snapshotRead = runCatching { (shared ?: snapshot()).get() }
        listOf(snapshotRead, statsRead).forEach { read ->
            read.getOrNull()?.takeIf { it != WRITTEN }?.let { memo?.recordFailure(it) }
        }
    }

    private fun startReading(project: Project, memo: BuildMemo?): String? {
        val arguments = project.gradle.startParameter.taskRequests.flatMap { it.args }
        if ("--tests" in arguments || "--fail-fast" in arguments) {
            return null
        }
        val read = {
            runCatching {
                project.providers.of(CaptureStartSource::class.java) {
                    it.parameters.rootDir.set(project.rootDir.absolutePath)
                }.get()
            }.getOrNull()
        }
        return memo?.value(YoriwakePlugin.CAPTURE_START_KEY + project.rootDir.path, read) ?: read()
    }

    /**
     * Reports what is actually in effect, read back from the task at execution time rather than
     * restating what this plugin intended, so it can disagree with intent.
     */
    private fun reportResolvedConfiguration(
        project: Project,
        test: Test,
        mapDir: File,
        scope: ScopeOutcome,
        fromBuildScript: TestPatterns,
    ) {
        // Through a provider: Task.extensions may not be touched at execution time under the
        // configuration cache.
        val jacoco = { test.extensions.findByName("jacoco") as? JacocoTaskExtension }
        // The extension itself, not a provider: an action of ours may have widened the includes.
        val extension = jacoco()
        // Whether a class is instrumented at all is orthogonal to the included packages, so it is
        // read back too. A failure would show only as Robolectric tests never attributing.
        val liveNoLocation = project.provider { jacoco()?.isIncludeNoLocationClasses?.toString() }
        // The containment for the setting above: without it a deserializing suite may not start.
        val liveExcludedLoaders = project.provider { jacoco()?.excludeClassLoaders?.toString() }
        // Only plain values are captured by the task action, for the configuration cache.
        val scopeDescription = scope.toString()
        val scopeDetail = scope.detail

        test.doFirst(YORIWAKE_ACTION) {
            // A declined run took the map directory away on purpose, and runs nothing of ours.
            if (declinedUnderDevelocity(test)) return@doFirst
            val liveMapDir = test.systemProperties[MAP_DIR_PROPERTY]

            val agentOnClasspath = test.classpath.files.any(JavaAgents::yoriwake)

            test.logger.lifecycle(
                "[yoriwake] ${test.path} map=$liveMapDir scope=$scopeDescription " +
                    "includes=${extension?.includes} " +
                    "nolocation=${liveNoLocation.orNull ?: "unknown"} " +
                    "exclloaders=${liveExcludedLoaders.orNull ?: "unknown"} " +
                    "agent=$agentOnClasspath forks=${test.maxParallelForks} " +
                    "unfiltered=${readFilterVerdict(test, fromBuildScript)}"
            )

            // No agent means no records, no map, and every later run silently forcing. A task whose
            // scope could not be applied never reaches this code; configure() declines it earlier.
            val broken = when {
                !agentOnClasspath -> "the agent is not on the test runtime classpath, so nothing would be captured"
                mapDir.absolutePath != liveMapDir ->
                    "the map directory was overwritten after configuration (expected $mapDir, task " +
                        "reports $liveMapDir)"
                else -> null
            } ?: return@doFirst
            // Holds for the actions that run after this one, those registered before it: only while
            // configuring does anything of ours turn selection or capture on.
            test.systemProperty(SELECT_PROPERTY, "false")
            test.systemProperty(RECORDS_DIR_PROPERTY, "")
            test.logger.warn(
                "[yoriwake] ${test.path}: $broken. Nothing is selected or captured, so every test runs."
            )
        }
    }

    /** Why `-Pyoriwake.mode=optimistic` changes nothing on a run of [runPlan]'s kind. */
    private fun modeIgnored(runPlan: RunPlan): String {
        val flag = "-P${Settings.MODE}=${Strictness.OPTIMISTIC.token()}"
        return when {
            runPlan.declines.isNotEmpty() && !runPlan.observing ->
                "$flag is ignored: selection was declined, so this run records as a run without -P${Settings.SELECT} does."
            runPlan.observing -> "$flag has no effect on an observing run, which runs every test."
            runPlan.complementing -> "$flag has no effect on a complement run."
            else -> "$flag has no effect without -P${Settings.SELECT}: this run runs every test and records."
        }
    }

    /**
     * With `-Pyoriwake.isolatedCapture`, gives each test class a JVM of its own on a run that records
     * the map, so its coverage and first touches are its own work. The host's `maxParallelForks`
     * stands unless `-Pyoriwake.isolatedCaptureForks` raises it. A selecting run never gets either,
     * even one that ends up capturing, and neither does a run whose capture is off, so both run the
     * host's tests as the host configured them. The class files that hold no test share JVMs, where
     * [TwoRounds] can be set.
     *
     * At execution time because the in-JVM parallelism refusal, which switches capture off, is only
     * decided then; registered before [refuseInJvmParallelism] so it runs after it.
     */
    private fun isolateWhileCapturing(test: Test, runPlan: RunPlan, mapDir: File) {
        if (!settings.isolatedCapture || runPlan.selecting) {
            return
        }
        val forks = settings.isolatedCaptureForks
        test.doFirst(YORIWAKE_ACTION) {
            // Emptied by a refusal: nothing is recorded, so the host's forks stand.
            if (test.systemProperties[RECORDS_DIR_PROPERTY]?.toString().isNullOrEmpty()) {
                return@doFirst
            }
            val forkEvery = test.forkEvery
            val ownForks = test.maxParallelForks
            test.forkEvery = 1
            // `cores` is resolved here, so a configuration-cache entry never carries one machine's count.
            forks?.let { test.maxParallelForks = maxOf(test.maxParallelForks, it.resolve()) }
            test.logger.lifecycle(
                "[yoriwake] ${test.path}: recording with a fresh test JVM per test class " +
                    "(-P${Settings.ISOLATED_CAPTURE}), up to ${test.maxParallelForks} at a time"
            )
            TwoRounds.install(test, forkEvery, ownForks, mapDir)?.let {
                test.logger.info("[yoriwake] ${test.path}: the class files without a test are not set apart: $it")
            }
        }
    }

    /**
     * With `-Pyoriwake.isolatedCaptureBudget`, on a run that records the whole task, gives the test
     * classes the previous map ranks highest, as many as the budget allows, a JVM each. In this task,
     * where [TwoRounds] can be set; else it moves them out of this task and into [IsolatedCompanion],
     * which runs them into the same records, and hands that the JVM arguments this task's JVMs start
     * with. A run with nothing to rank records shared.
     *
     * With or without a budget, the task is not up to date while an earlier recording's classes were
     * left to a companion that did not run them, and no run finds the pick of an earlier one.
     *
     * Registered beside [isolateWhileCapturing], so it runs after the refusals that switch capture off.
     */
    private fun isolateWithinBudget(
        project: Project, test: Test, runPlan: RunPlan, mapDir: File, fromBuildScript: TestPatterns, buildMemo: BuildMemo?,
        pickedOut: MutableSet<String>,
    ) {
        // Whatever this build asks for, under a budget or not: once a recording left classes to a companion that did not run
        // them, or failed, this task's own outputs are complete, and it would pass without those classes.
        val left = IsolatedCompanion.leftToRun(test)
        test.outputs.upToDateWhen { !left.isFile }
        // Gone only once this task's tests passed with every class in it: a build killed earlier leaves
        // Gradle the outputs of the one before. Kept beside another build, whose it may be.
        test.doLast(YORIWAKE_ACTION) {
            val ranHere = IsolatedPick.Stamp.read(ChangeSetFile.isolatedPick(mapDir)).let { it == null || it.classes.isEmpty() || it.inTestTask }
            if (ranHere && BuildsAtOnce.other(mapDir) == null) left.delete()
        }
        val budget = settings.isolatedCaptureBudget
        if (budget == null) {
            test.doFirst(YORIWAKE_ACTION) { ChangeSetFile.isolatedPick(mapDir).delete() }
            return
        }
        // Whatever this run does, a pick an earlier run left must never run after it.
        if (runPlan.selecting) {
            test.doFirst(YORIWAKE_ACTION) { ChangeSetFile.isolatedPick(mapDir).delete() }
            return
        }
        val flag = "-P${Settings.ISOLATED_CAPTURE_BUDGET}=${IsolatedPick.describe(budget)}"
        if (settings.isolatedCapture) {
            test.doFirst(YORIWAKE_ACTION) {
                ChangeSetFile.isolatedPick(mapDir).delete()
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: $flag is ignored: -P${Settings.ISOLATED_CAPTURE} records every test class in its own JVM"
                )
            }
            return
        }
        // What it leaves out is decided as it executes, so a cached result would not be this run's.
        test.outputs.doNotCacheIf("a budgeted recording picks the classes it leaves out as it executes") { true }
        // Another budget is another pick; no stamp is a recording that had nothing to pick from.
        test.outputs.upToDateWhen { IsolatedPick.Stamp.read(File(mapDir, IsolatedPick.STAMP_FILE))?.budget.let { it == null || it == budget } }
        val forks = settings.isolatedCaptureForks
        val companion = IsolatedCompanion.nameFor(test.name)
        val imageBuild = nativeTestImageBuild(project, test, buildMemo)
        val arguments = IsolatedArguments.of(project)
        test.usesService(arguments)
        val environment = IsolatedEnvironment.of(project)
        test.usesService(environment)
        test.doFirst(YORIWAKE_ACTION) {
            // Named here, not while configuring, as the change set is.
            val pending = ChangeSetFile.isolatedPick(mapDir)
            pending.delete()
            if (test.systemProperties[RECORDS_DIR_PROPERTY]?.toString().isNullOrEmpty()) return@doFirst
            if (!readFilterVerdict(test, fromBuildScript).definesTheTask) return@doFirst
            // It waits for this task alone, and would be made without the classes the companion runs.
            imageBuild.orNull?.let { image ->
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: $flag isolates no class, as $image builds its image from the tests that " +
                        "run here, so this run records every class in shared JVMs"
                )
                return@doFirst
            }
            // TestNG runs the suites whatever classes it is handed: each JVM of a picked class would run them all.
            if ((test.options as? TestNGOptions)?.getSuites(test.temporaryDir)?.isNotEmpty() == true) {
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: $flag isolates no class, as TestNG suites name the tests that run here, so " +
                        "this run records every class in shared JVMs"
                )
                return@doFirst
            }
            val ranking = IsolatedPick.rank(mapDir)
            if (ranking == null) {
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: $flag has no map to rank test classes from yet, so this run records " +
                        "every class in shared JVMs; the next one picks from its map"
                )
                return@doFirst
            }
            // The classes the task would run, after the build's own include and exclude patterns.
            val candidates = HashSet<String>()
            test.candidateClassFiles.visit { if (!it.isDirectory) candidates.add(it.relativePath.pathString) }
            val parallel = minOf(forks?.resolve() ?: IsolatedPick.DEFAULT_FORKS, Runtime.getRuntime().availableProcessors())
            val pick = IsolatedPick.pick(
                ranking, IsolatedPick.Stamp.read(File(mapDir, IsolatedPick.STAMP_FILE)), budget,
                test.maxParallelForks, parallel, Runtime.getRuntime().availableProcessors(), IsolatedPick.Wall.read(mapDir),
            ) { name -> IsolatedPick.scanPatterns(name).first() in candidates }
            if (pick.classes.isEmpty()) {
                // Stamped all the same, so the next recording starts from this pick, not from scratch.
                runCatching { writeAtomically(pending, pick.encode()) }
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: $flag picked no test class: none ranks above 0 or fits the budget, so " +
                        "this run records every class in shared JVMs"
                )
                return@doFirst
            }
            val why = IsolatedCompanion.runWithin(test, pick, pending, parallel) ?: run {
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: recording ${pick.classes.size} test classes in their own JVM ($flag), up to " +
                        "$parallel at a time, the rest in shared JVMs"
                )
                return@doFirst
            }
            val handOver = {
                environment.get().handOver(mapDir, test.environment)
                arguments.get().handOver(mapDir, IsolatedPick.ownCoverageFile(IsolatedPick.withoutDebugger(test.allJvmArgs), companion))
            }
            // All done before anything is left out: the companion cannot run them without the pick or what
            // is handed over, and without the marker nobody would know that they are owed.
            val written = runCatching {
                writeAtomically(pending, pick.encode())
                left.parentFile.mkdirs()
                writeAtomically(left, "")
                handOver()
            }
            if (written.isFailure) {
                pending.delete()
                test.logger.lifecycle(
                    "[yoriwake] ${test.path}: $flag could not hand its pick over (${written.exceptionOrNull()}), so this " +
                        "run records every class in shared JVMs"
                )
                return@doFirst
            }
            // Scan patterns, not the filter: a filtered run would not date the map.
            pickedOut += pick.classes.keys.flatMap { IsolatedPick.scanPatterns(it, pick.nested) }
            test.exclude(pickedOut)
            // Again once every action has run, so the arguments are those the JVMs start with.
            test.addTestListener(object : TestListener {
                override fun beforeSuite(suite: TestDescriptor) {
                    if (suite.parent == null) runCatching { handOver() }
                }
                override fun afterSuite(suite: TestDescriptor, result: TestResult) {}
                override fun beforeTest(testDescriptor: TestDescriptor) {}
                override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
            })
            test.logger.lifecycle(
                "[yoriwake] ${test.path}: recording ${pick.classes.size} test classes in their own JVM ($flag) in " +
                    "$companion ($why), the rest in shared JVMs"
            )
        }
    }

    /**
     * Writes the test framework and parallelism beside the map for `yoriwakeAudit`; both settle too
     * late for configuration time. Registered after [refuseInJvmParallelism] so it runs first.
     */
    private fun recordTaskFacts(test: Test, mapDir: java.io.File, recordsNothing: ((Test) -> Boolean)?) {
        test.doFirst(YORIWAKE_ACTION) { task ->
            task as Test
            val framework = when (task.options) {
                is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions ->
                    Audit.TaskFacts.PLATFORM
                is org.gradle.api.tasks.testing.junit.JUnitOptions -> Audit.TaskFacts.JUNIT4
                is org.gradle.api.tasks.testing.testng.TestNGOptions -> Audit.TaskFacts.TESTNG
                else -> task.options.javaClass.simpleName
            }
            Audit.TaskFacts.write(
                mapDir,
                framework,
                inJvmParallelism(task),
                // Set by the decline, which runs before this action.
                develocity = task.systemProperties[REFUSED_KIND_PROPERTY]?.toString()
                    ?.takeIf { declinedUnderDevelocity(task) },
                recorded = recordsNothing?.let { !it(task) },
            )
        }
    }

    /**
     * Refuses in-JVM parallel test execution while capturing: it interleaves tests under one agent
     * and blends their attributions. Parallel forks are fine. An [observing] run captures with tests
     * named too, so it is refused then as well. Under [recordSequentially] on the JUnit Platform, a
     * run asked only to record ([recording]) turns the engines' parallel switches off instead, and
     * its test JVMs capture only once they confirm it; any other run keeps the suite's scheduling,
     * selects as usual, and captures nothing.
     */
    private fun refuseInJvmParallelism(
        test: Test,
        mapDir: File,
        planned: RefusalKind?,
        observing: Boolean,
        recordSequentially: Boolean,
        recording: Boolean,
    ) {
        // Resolved here, not in the action: `Task.extensions` at execution time violates the
        // configuration cache.
        val jacoco = test.extensions.findByName("jacoco") as? JacocoTaskExtension
        test.doFirst(YORIWAKE_ACTION) {
            // Already declined, with the host's JaCoCo left as the host set it, or with tests named,
            // which select nothing and, unless the run observes, capture nothing.
            if (declinedUnderDevelocity(test) || (!observing && declinedForNamedTests(test, planned))) return@doFirst
            val source = inJvmParallelism(test)
            // Whether or not a route was found: one the detector cannot read (a JVM argument
            // provider, JAVA_TOOL_OPTIONS) is switched off too, or refused by the test JVM.
            val platform = test.options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
            if (recordSequentially && platform && recording) {
                // A system property outranks a junit-platform.properties file and comes after the
                // task's JVM arguments on the command line, where the last one wins.
                ParallelismDetector.SWITCHES.forEach { test.systemProperty(it, "false") }
                test.systemProperty(PARALLELISM_OVERRIDE_PROPERTY, "true")
                test.systemProperty(PARALLELISM_PROPERTY, AgentContract.PARALLELISM_RECORDED_SEQUENTIALLY)
                Audit.TaskFacts.recordParallelismOverride(mapDir, AgentContract.PARALLELISM_RECORDED_SEQUENTIALLY)
                source?.let {
                    test.logger.lifecycle(
                        "[yoriwake] ${test.path}: recording one test at a time (-P${Settings.RECORD_SEQUENTIALLY}): " +
                            "parallel execution via $it is turned off for this run, and each test JVM confirms it before recording"
                    )
                }
                return@doFirst
            }
            source ?: return@doFirst
            // Selection filters at discovery, whatever the scheduling after it; only capturing would
            // blend tests. A run that would capture, the unknown-age fallback included, does not.
            if (recordSequentially && platform) {
                keepParallelism(test, mapDir, jacoco, source)
                return@doFirst
            }

            // Declines rather than throwing, so the suite still runs, and suppresses capture too:
            // a blended map would be believed by every later run.
            val marker = parallelRefusalMarker(CoverageDecoder.recordsDir(mapDir))
            runCatching {
                marker.parentFile.mkdirs()
                marker.writeText("$source\n")
            }.onFailure {
                // The decode finalizer reads this marker and leaves the map alone on purpose.
                test.logger.warn(
                    "[yoriwake] ${test.path}: could not record the parallelism refusal ($it). Nothing " +
                        "is captured either way; the map is untouched because no records exist."
                )
            }
            refuse(
                test,
                RefusalKind.IN_JVM_PARALLELISM,
                "in-JVM parallel execution is enabled via $source, so nothing is captured or selected here",
            )
            test.systemProperty(RECORDS_DIR_PROPERTY, "")
            runCatching {
                JacocoScoping.switchOff(test, jacoco)
            }.onFailure {
                // No records directory means no capture anyway; this costs speed, not correctness.
                test.logger.warn(
                    "[yoriwake] ${test.path}: could not switch instrumentation off ($it), so this run " +
                        "pays the toll while capturing nothing."
                )
            }
            test.logger.warn(
                "[yoriwake] ${test.path}: in-JVM parallel test execution is enabled (via $source), so " +
                    "predictive test selection is declined here. Every test runs, nothing is " +
                    "captured, and the map is left exactly as it was. Tests interleaved inside one " +
                    "JVM share a single coverage agent, so per-test attribution would blend them. " +
                    "Parallel FORKS (maxParallelForks) are unaffected and remain safe. " +
                    "`yoriwakeAudit${test.name.replaceFirstChar(Char::uppercase)}` reports this as " +
                    "`in-jvm-parallelism`." +
                    (if (recordSequentially && !platform) {
                        " -P${Settings.RECORD_SEQUENTIALLY} covers JUnit Jupiter and Vintage on the JUnit Platform only."
                    } else "")
            )
        }
    }

    /**
     * Runs a flagged suite's tests with its own parallel scheduling and captures nothing: the
     * records directory is emptied and JaCoCo switched off, and the marker the decode returns on
     * leaves the map exactly as it was.
     */
    private fun keepParallelism(test: Test, mapDir: File, jacoco: JacocoTaskExtension?, source: String) {
        val marker = parallelRefusalMarker(CoverageDecoder.recordsDir(mapDir))
        runCatching {
            marker.parentFile.mkdirs()
            marker.writeText("$source\n")
        }.onFailure {
            test.logger.warn(
                "[yoriwake] ${test.path}: could not record that this run captures nothing ($it). Nothing " +
                    "is captured either way; the map is untouched because no records exist."
            )
        }
        test.systemProperty(RECORDS_DIR_PROPERTY, "")
        test.systemProperty(PARALLELISM_PROPERTY, AgentContract.PARALLELISM_KEPT_NOT_CAPTURED)
        Audit.TaskFacts.recordParallelismOverride(mapDir, AgentContract.PARALLELISM_KEPT_NOT_CAPTURED)
        runCatching { JacocoScoping.switchOff(test, jacoco) }
        test.logger.lifecycle(
            "[yoriwake] ${test.path}: tests run in parallel as configured (via $source), so this run " +
                "captures nothing; only a recording run records the map, one test at a time."
        )
    }

    /**
     * Declines a task Develocity runs or chooses tests for: it may run them on other machines, or
     * leave out tests yoriwake would keep, so yoriwake neither selects nor records there. The task
     * then runs as without yoriwake, but for the agent jar on its classpath, inert with selection
     * off. Registered last but one, so of our actions only [CompiledScope]'s runs before it.
     */
    private fun declineUnderDevelocity(project: Project, test: Test, mapDir: File) {
        val develocity = DevelocityDetection.provider(project, test)
        val marker = develocityRefusalMarker(CoverageDecoder.recordsDir(mapDir))
        test.doFirst(YORIWAKE_ACTION) {
            // Here, before every action that writes one: the daemon keeps its last selecting run's, and
            // the decode would take it for this run's.
            runCatching { ChangeSetFile.of(mapDir).delete() }
            // An action after this one may fail the task before it clears the last run's records.
            runCatching { LastRun.fileIn(mapDir).delete() }
            // Named as the task runs, never while configuring: see ChangeSetFile.
            test.systemProperty(AgentContract.BUILD_PROPERTY, ChangeSetFile.process)
            val (kind, reason) = DevelocityDetection.decode(develocity.orNull) ?: run {
                // One a declined run left when its decode never ran must not discard this capture.
                marker.delete()
                return@doFirst
            }
            // The decode returns on it, so a run that captured nothing on purpose is not reported
            // as one whose listener never loaded.
            runCatching {
                marker.parentFile.mkdirs()
                marker.writeText(kind.token + "\n")
            }.onFailure {
                test.logger.warn(
                    "[yoriwake] ${test.path}: could not record the Develocity decline ($it). Nothing is " +
                        "captured either way; its decode may report that nothing was recorded."
                )
            }
            refuse(test, kind, reason)
            test.systemProperty(RECORDS_DIR_PROPERTY, "")
            test.systemProperty(LOADED_DIR_PROPERTY, "")
            // Absolute local paths: under Test Distribution they would travel to another machine.
            test.setSystemProperties(
                test.systemProperties.filterKeys { it != MAP_DIR_PROPERTY && it != CHANGE_SET_FILE_PROPERTY }
            )
            test.logger.lifecycle(
                "[yoriwake] ${test.path}: $reason. The map is left exactly as it was. " +
                    "`yoriwakeAudit${test.name.replaceFirstChar(Char::uppercase)}` reports this as `${kind.token}`."
            )
        }
    }

    /**
     * Keeps a result found under another start from standing in for this run: Gradle does not take a
     * test task's environment for an input, so an agent `JAVA_TOOL_OPTIONS` attaches leaves the task up
     * to date. A run that [narrows] runs again where the gap shows now; any run, where the map was
     * recorded with it and it is gone, so that recording can replace the map.
     */
    private fun runAgainOnAnUnseenStart(test: Test, mapDir: File, strictStart: StrictStart, narrows: Boolean) {
        val stale = { task: Test ->
            val unseen = strictStart.refusal(foreignAgents(task), LastLook.isWrapped(LastLook.actionNames(task))) != null ||
                strictStart.nestedLauncher && DeactivatedListener.source(task.systemProperties.mapValues { it.value?.toString() }, startOptions(task), emptyList()) != null
            if (unseen) narrows else EnvironmentFingerprint.strictFound(mapDir)
        }
        test.outputs.upToDateWhen { !stale(it as Test) }
        test.outputs.doNotCacheIf("how its test JVM starts hides what a strict setting looks for") { stale(it as Test) }
    }

    /**
     * Keeps a narrowed result from standing in, up to date or from the build cache, for a run that has
     * another environment, or under a setting that compares them other files its tests read, than the run
     * that found it: Gradle takes none of these for an input, and the comparison is an action of a run that
     * never starts. A condition, since Gradle asks it on every run before it reads the task's inputs, so
     * nothing of the environment is in the configuration cache.
     */
    private fun keyOnWhatIsCompared(
        test: Test, mapDir: File, rootDir: File, rules: EnvironmentFingerprint.Rules, strictStart: StrictStart, buildOutput: Boolean, lineEndings: Boolean,
    ) {
        val jacoco = test.extensions.findByType(JacocoTaskExtension::class.java) != null
        test.onlyIf("yoriwake noted what it compares") { each ->
            val task = each as Test
            // Compared once the build's own actions have run, which only a run that starts can tell.
            val late = rules.doFirstEnvironment &&
                (untrustedAction(task, jacoco)?.startsWith("Execute doLast") == false || OwnTestType.action(task) != null)
            task.systemProperty(
                COMPARED_STATE_PROPERTY,
                if (late) "of this run ${java.util.UUID.randomUUID()}"
                else environmentState(mapDir, rules) { environmentView(task, strict = strictStart) } + readsState(mapDir, rootDir, buildOutput, lineEndings),
            )
            true
        }
        // For a build that replaced the task's conditions since: what no one compared is no result to take.
        val asked = { task: Test -> COMPARED_STATE_PROPERTY in task.systemProperties }
        test.outputs.upToDateWhen { asked(it as Test) }
        test.outputs.doNotCacheIf("the build replaced the condition that notes what is compared") { !asked(it as Test) }
    }

    /**
     * Under `lineEndingsStrict`, keeps a narrowed result found with other bytes of a tracked file the
     * tests read by path from standing in for this run: git reports no change, so no input holds it.
     */
    private fun runAgainOnOtherLineEndings(test: Test, mapDir: File, rootDir: File) {
        val differs = {
            !MapReader.noMap(mapDir) && TestInputs.trackedReads(mapDir, rootDir).let { it == null || it.read.isNotEmpty() || it.converted.isNotEmpty() }
        }
        test.outputs.upToDateWhen { !differs() }
        test.outputs.doNotCacheIf("a tracked file its tests read by path has other line endings than the map's, or it cannot be told") { differs() }
    }

    /**
     * Under `buildOutputStrict`, keeps a result found with another content of a file the tests read by
     * path from standing in for this run: no input of the test task names such a file, so the build cache,
     * which keeps no more than the inputs, holds no result of a task whose tests read one.
     */
    private fun runAgainOnMovedReads(
        test: Test, mapDir: File, rootDir: File, lineEndingsStrict: Boolean, stampedFiles: List<String>, narrows: Boolean,
    ) {
        test.outputs.upToDateWhen { ReadByPath.upToDate(mapDir, rootDir, TrackedText(rootDir, byBytes = lineEndingsStrict), stampedFiles, narrows) }
        test.outputs.doNotCacheIf("its tests read files under a build directory by path, or no recording says they do not") {
            !ReadByPath.cacheable(mapDir)
        }
    }

    /**
     * Runs a selecting task again whose selection record holds a digest of a file named as secret since:
     * no input of the task says so, and up to date it would leave that record for other jobs to read.
     */
    private fun runAgainOnATellingRecord(test: Test, mapDir: File, rootDir: File, rules: EnvironmentFingerprint.Rules) {
        val secretFiles = secretFiles(test.project)
        test.outputs.upToDateWhen {
            // A key that cannot be used is refused where the task starts, which says why.
            runCatching {
                val secret = rules.protection(files = secretFiles.get())
                !ReadByPath.recordTells(mapDir) { path -> secret.hidesRead(rootDir, path) }
            }.getOrDefault(false)
        }
    }

    /**
     * Keeps a result found elsewhere from standing in for a recording this checkout has no map of: Gradle
     * restores the task's reports and no map, and later selecting runs would run everything. The one
     * condition does both: a task that is never up to date takes nothing from the build cache, though it
     * still stores its result. A run that [recordsNothing] is answered as without yoriwake, and so is one
     * whose task last ran here to record and left no map all the same: a suite whose tests commit never
     * leaves one, and would run again on every build.
     */
    private fun recordWhereNoMapIs(test: Test, mapDir: File, recordsNothing: (Test) -> Boolean) {
        test.outputs.upToDateWhen { (mapInPlace(mapDir) ?: (Audit.TaskFacts.read(mapDir).recorded == true)) || recordsNothing(it as Test) }
    }

    /**
     * Gives a selecting run its token and reads the stamp its selection record will carry: the commit,
     * whether the tree is clean, the task, the build, the classpath and the task's configuration. Before
     * our actions that select or record, and after those that set the mode, check the key, decline
     * under Develocity and scope JaCoCo. See [SelectionRecord].
     */
    private fun startSelectionRecord(test: Test, mapDir: File, identity: StampIdentity) {
        test.doFirst(YORIWAKE_ACTION) {
            File(mapDir, SelectionRecord.START_FILE).delete()
            if (declinedUnderDevelocity(test)) return@doFirst
            // A test JVM keeps running after the first failure, and Gradle drops what it reports then:
            // a test could be listed as ran whose outcome no run showed.
            if (test.failFast) {
                test.logger.info("[yoriwake] ${test.path}: --fail-fast drops the results of tests that finish after the first failure, so this run leaves no selection record")
                return@doFirst
            }
            val token = java.util.UUID.randomUUID().toString()
            test.systemProperty(RUN_TOKEN_PROPERTY, token)
            val notes = mutableListOf<String>()
            runCatching { SelectionRecord.writeStart(mapDir, SelectionRecord.Start(token, identity.observe(test).forStart(notes))) }
                .onSuccess { notes.forEach { test.logger.lifecycle("[yoriwake] ${test.path}: $it") } }
                .onFailure { test.logger.info("[yoriwake] ${test.path}: the selection record's start could not be written ($it)") }
        }
    }

    /**
     * Puts the agent on the test runtime classpath, and says so when the project's JaCoCo agent is
     * the bundled one ([swapLine], see [JacocoSwap]).
     */
    private fun injectAgent(project: Project, test: Test, swapLine: org.gradle.api.provider.Provider<String>): File? {
        // Unpacked at execution time, named at configuration time: writing the jar during
        // configuration invalidated the first build's own cache entry.
        if (!AgentJar.isBundled()) {
            test.logger.warn(
                "[yoriwake] the agent jar is not bundled in this plugin build; ${test.path} will record " +
                    "nothing and selection will have no map to read."
            )
            return null
        }
        val agent = AgentJar.locationUnder(project.cacheDir())
        test.classpath += project.files(agent)
        // A condition, since Gradle asks it on every run before it reads the task's inputs. Written by an action,
        // the jar is new to the next build, which then runs every test again. Not a task of its own: every
        // module shares the file, so none could declare it as its output, and what a task without outputs does
        // is unknown to a build edit judged by its effect ([untrustedDependency]).
        test.onlyIf("yoriwake's agent is in place") {
            AgentJar.extractTo(agent.parentFile)
            true
        }
        val path = test.path
        test.doFirst(YORIWAKE_ACTION) { task ->
            // Again, for a build that replaced the task's conditions since.
            AgentJar.extractTo(agent.parentFile)
            swapLine.orNull?.let { task.logger.lifecycle("[yoriwake] $path: $it") }
        }
        return agent
    }

    /**
     * Attaches the agent to every test task, and on one that does not run on the JUnit Platform
     * turns on the agent's `premain` bytecode hook, its only capture path there. Decided in
     * `doFirst`, since the test framework is often set after the plugin is applied.
     */
    private fun configureNonPlatformRunner(
        test: Test,
        agent: java.io.File?,
        selecting: Boolean,
        observing: Boolean,
        narrowPlainRunners: Boolean,
    ) {
        val path = agent?.absolutePath
        // An input, though passed at execution: a run with the flag must not reuse one without it,
        // nor the reverse. Only when on, so a run without it keeps the cache key it had.
        if (narrowPlainRunners && (selecting || observing)) {
            test.inputs.property(NARROW_PLAIN_RUNNERS_PROPERTY, true)
        }
        test.doFirst(YORIWAKE_ACTION) { task ->
            if (declinedUnderDevelocity(task as Test)) return@doFirst
            // Every framework: only the attached agent sees what a test JVM loads and reads, which
            // is what dates the code a JVM runs once. Attached here rather than at configuration,
            // so the jar's absolute path stays out of the task's cache key.
            if (path != null) {
                (task as Test).jvmArgs("-javaagent:$path")
            }
            if ((task as Test).options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions) {
                return@doFirst
            }
            val junit4 = task.options is org.gradle.api.tasks.testing.junit.JUnitOptions
            if (junit4) {
                // Tells the agent that rewriting RunNotifier is the capture path. On a
                // vintage-engine JVM both paths would steal each other's coverage windows.
                task.systemProperty(JUNIT4_HOOK_PROPERTY, "true")
            }
            if (narrowPlainRunners && junit4 && (selecting || observing)) {
                // The test JVM judges each class with its runner; nothing is decided here.
                task.systemProperty(NARROW_PLAIN_RUNNERS_PROPERTY, NARROW_PLAIN_JUNIT4)
                if (selecting && task.systemProperties[REFUSED_PROPERTY] == null) {
                    task.logger.lifecycle(
                        "[yoriwake] ${task.path} runs plain JUnit 4, so selection leaves out whole classes, and only " +
                            "those whose runner runs exactly the class's own methods."
                    )
                }
                return@doFirst
            }
            // Only the Platform's in-JVM filter deselects, so a task off it runs everything.
            if (selecting && narrowPlainRunners && task.options is org.gradle.api.tasks.testing.testng.TestNGOptions) {
                task.logger.lifecycle(
                    "[yoriwake] ${task.path} runs TestNG, which narrowPlainRunners does not cover in this release, " +
                        "so selection runs every test."
                )
            } else if (selecting) {
                task.logger.lifecycle(
                    "[yoriwake] ${task.path} does not run on the JUnit Platform, so selection runs every test."
                )
            }
        }
    }

    private companion object {
        /** Whether this thread is inside [timedConfigure] already. */
        val TIMING: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
    }
}

/**
 * What [test]'s own filter leaves to run; see [FilterVerdict]. Read once Gradle has applied
 * `--tests`. [fromBuildScript] is the filter's patterns as they stood when yoriwake configured the
 * task.
 */
// Top level, so the providers reading it capture no wiring instance.
internal fun readFilterVerdict(test: Test, fromBuildScript: TestPatterns): FilterVerdict {
    val filter = test.filter
    // A Gradle without this internal type or its method links to nothing here, which must refuse
    // as an unreadable filter does rather than fail the task.
    val commandLine = runCatching {
        (filter as? org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter)?.commandLineIncludePatterns?.toSet()
    }.getOrNull()
    return decideFilterVerdict(
        unreadable = if (commandLine == null) filter.javaClass.name else null,
        commandLine = commandLine.orEmpty(),
        fromBuildScript = fromBuildScript,
        live = TestPatterns.of(filter),
        framework = frameworkFilter(test),
        onPlatform = test.options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions,
        unfilteredDetail = "(task includes=${test.includes} excludes=${test.excludes})",
    )
}

/** Leaves in [dir], when somebody asked, that yoriwake declined [test] as [kind] says, and what of this one run its exit code does not tell. */
internal fun leaveDeclined(test: Test, dir: String?, name: String, ownPatterns: TestPatterns, kind: String) {
    dir ?: return
    val narrowed = readFilterVerdict(test, ownPatterns).takeIf { it.ofThisRun }?.detail ?: RunStatus.DRY_RUN.takeIf { runsDry(test) }
    val (why, by) = if (narrowed == null) RunAnswers.Why.DECLINED to kind else RunAnswers.Why.FILTERED to narrowed
    RunAnswers.notRun(File(dir), name, test.path, why, by, test.ignoreFailures)
}

/** Whether [test] only pretends to run its tests: `--test-dry-run`, or the JUnit Platform's own switch. */
private fun runsDry(test: Test): Boolean =
    test.dryRun.getOrElse(false) || test.systemProperties["junit.platform.execution.dryRun.enabled"]?.toString().toBoolean()

/** A test filter's name patterns: `filter.includePatterns` and `filter.excludePatterns`. */
internal data class TestPatterns(val includes: Set<String>, val excludes: Set<String>) {
    fun isEmpty() = includes.isEmpty() && excludes.isEmpty()

    /** As `filter.<set>=[...]`, each set that is not empty. */
    fun describe(): String = listOf("includePatterns" to includes, "excludePatterns" to excludes)
        .filter { it.second.isNotEmpty() }
        .joinToString(" ") { (name, patterns) -> "filter.$name=$patterns" }

    companion object {
        fun of(filter: org.gradle.api.tasks.testing.TestFilter) =
            TestPatterns(filter.includePatterns.toSet(), filter.excludePatterns.toSet())
    }
}

/**
 * The verdict for a filter, first match wins: one that cannot be read; `--tests`; patterns added
 * after the build script ran; the build script's own patterns; the framework's filter; none.
 *
 * Only the build script's patterns, on the JUnit Platform, join the framework filters in dating
 * the map. Off the Platform a dated map feeds class-granular selection, which would exclude a class
 * whose left-out method is not in the map. Taking a pattern's source wrongly costs speed, not
 * safety: a dating capture keeps no record it did not re-observe, and a test not in the map runs.
 */
internal fun decideFilterVerdict(
    unreadable: String?,
    commandLine: Set<String>,
    fromBuildScript: TestPatterns,
    live: TestPatterns,
    framework: String?,
    onPlatform: Boolean,
    unfilteredDetail: String,
): FilterVerdict {
    val added = TestPatterns(live.includes - fromBuildScript.includes, live.excludes - fromBuildScript.excludes)
    return when {
        // Fail closed: a gate that depends on a Gradle internal refuses when it cannot see.
        unreadable != null -> FilterVerdict(
            false,
            "the test filter is a $unreadable, not a DefaultTestFilter, " +
                "so this build's filtering cannot be read",
            filterReadable = false,
            ofThisRun = true,
        )
        commandLine.isNotEmpty() -> FilterVerdict(false, "--tests $commandLine", ofThisRun = true)
        !added.isEmpty() -> FilterVerdict(false, "${added.describe()} added after the build script ran", ofThisRun = true)
        !live.isEmpty() -> FilterVerdict(
            false,
            listOfNotNull("${live.describe()} from the build script", framework).joinToString(" "),
            byBuildScript = onPlatform,
        )
        // Tags, engines, categories and groups leave tests out as surely as a pattern does.
        framework != null -> FilterVerdict(false, framework, byFramework = true)
        else -> FilterVerdict(true, unfilteredDetail)
    }.copy(commandLinePatterns = commandLine, addedIncludePatterns = added.includes)
}

/**
 * What a selection record's stamp needs from configuration, as plain values, and how it reads the
 * rest when the task runs: a selecting run reads it where it starts, a complement run before it
 * leaves anything out, so both read the same fields at the same point of the task.
 */
internal class StampIdentity(
    private val rootDir: File,
    private val task: String,
    private val buildPath: String,
    private val gradleUserHome: File,
    /** The plugin's own `-javaagent` argument, left out of the configuration digest. */
    private val agentArgument: String?,
    private val lineEndingsStrict: Boolean,
    /** The build's digests of transformed jars. */
    private val digests: Provider<TransformDigests>?,
    private val strictStart: StrictStart,
    /** The map whose files read by path are part of the stamp, under `buildOutputStrict`; else null. */
    private val readsOf: MapReads?,
    private val secretNames: List<String>,
    /** The map whose reads `complementStampStrict` compares; null where it is off. */
    private val extended: MapReads?,
) : java.io.Serializable {

    /** What a strict setting reads its part of the stamp by: the map's reads, and which values it may not store. */
    class MapReads(val mapDir: File, val rules: EnvironmentFingerprint.Rules, val secretFiles: Provider<List<String>>) : java.io.Serializable {

        fun protection() = rules.protection(files = secretFiles.get())

        fun source(test: Test, rootDir: File) = ExtendedStamp.Source(
            mapDir, rootDir, test.workingDir, test.classpath.files,
            runCatching { environmentView(test) }.getOrNull(), rules, protection(),
        )
    }

    /** Whether `complementStampStrict` is on. */
    val strict: Boolean get() = extended != null

    /** [again]: every transformed jar read anew, as for a complement, which nothing checks after this. */
    fun observe(test: Test, again: Boolean = false): SelectionRecord.Reading {
        val git = ChangeDetection.directRunner(rootDir)
        val top = git.run(listOf("rev-parse", "--show-toplevel"))?.firstOrNull()
        val buildRoot = top?.let { runCatching { rootDir.canonicalFile.relativeTo(File(it).canonicalFile).invariantSeparatorsPath }.getOrNull() }
        return SelectionRecord.Reading(
            commit = ChangeDetection.head(git),
            clean = ChangeDetection.status(git)?.isEmpty() == true,
            task = task,
            // Unknown reads as a root no build has, so it never matches.
            buildRoot = buildRoot ?: "?${rootDir.absolutePath}",
            buildPath = buildPath,
            configuration = configurationOf(test, agentArgument, secretNames, strictStart),
            readByPath = readsOf?.let { reads ->
                { recorded ->
                    val protection = reads.protection()
                    ReadByPath.stamp(reads.mapDir, rootDir, TrackedText(rootDir, byBytes = lineEndingsStrict), recorded) { protection.hidesRead(rootDir, it) }
                }
            },
            extended = extended?.source(test, rootDir),
        ) {
            SelectionRecord.classpathDigest(
                test.classpath.files, rootDir, gradleUserHome, TrackedText(rootDir, byBytes = lineEndingsStrict),
                digests = if (again) null else digests.memo(),
            )
        }
    }

    companion object {
        fun of(
            project: Project, test: Test, agent: File?, lineEndingsStrict: Boolean, strictStart: StrictStart, readsOf: MapReads?,
            secretNames: List<String>, extended: MapReads?,
        ) = StampIdentity(
            project.rootDir, test.path, project.buildTreePath, project.gradle.gradleUserHomeDir,
            agent?.let(AgentJar::argument), lineEndingsStrict, TransformDigests.usedBy(test, project), strictStart, readsOf, secretNames, extended,
        )
    }
}

/**
 * The stamp's digest of [test]'s configuration as it is when called, leaving out [agentArgument],
 * the plugin's own `-javaagent` argument, and the values [secretNames] and the key hide. Read where a
 * run starts and again by [LastLook]. A setting of [strict] that is on is part of it, so a record made
 * without one is not used by a run with it.
 */
internal fun configurationOf(
    test: Test, agentArgument: String?, secretNames: List<String>, strict: StrictStart = StrictStart(),
): String = SelectionRecord.configurationDigest(
    test.systemProperties,
    // Every argument the test JVM starts with, those of argument providers included, but the agents
    // and properties the plugin and JaCoCo set by run kind.
    test.allJvmArgs.filter { argument ->
        argument != agentArgument && !argument.startsWith("-Dyoriwake.") &&
            !(argument.startsWith("-javaagent:") && argument.substringBefore('=').endsWith("jacocoagent.jar"))
    },
    test.includes.sorted().map { "include $it" } + test.excludes.sorted().map { "exclude $it" } +
        test.filter.includePatterns.sorted().map { "filter.include $it" } +
        test.filter.excludePatterns.sorted().map { "filter.exclude $it" } +
        strict.names.map { "strict $it" },
    frameworkFilter(test),
    ValueDigests.Protection(secretNames, ValueDigests.key()),
)

/**
 * What any project of the build lists in `secretNames`: each map records the files of the whole root,
 * and one a project names as secret is as readable in another's.
 */
internal fun secretFiles(project: Project): Provider<List<String>> = project.provider {
    project.rootProject.allprojects.flatMap { each ->
        each.extensions.findByType(YoriwakeExtension::class.java)?.secretNames?.orNull.orEmpty()
    }.map(String::trim).distinct().sorted()
}

/** Fails the build on a [ValueDigests.KEY_VARIABLE] too short or too uniform to protect anything. */
internal fun requireUsableKey() {
    try {
        ValueDigests.key()
    } catch (short: IllegalArgumentException) {
        throw org.gradle.api.InvalidUserDataException(short.message.orEmpty())
    }
}

/**
 * The digest of [test]'s own filter as it stands when called: its patterns and the framework's
 * filters, as resolved; null when neither is set. Read live, not as configured: a union keeps the
 * filter its run actually ran under, and is trusted only by a run under the same one. A filter that
 * named tests for one run never keeps a union, and a selecting run under one declines.
 */
// Top level, so the provider reading it captures no wiring instance.
internal fun unionFilterOf(test: Test): String? {
    val live = TestPatterns.of(test.filter)
    val lines = live.includes.sorted().map { "filter.include $it" } +
        live.excludes.sorted().map { "filter.exclude $it" } +
        listOfNotNull(frameworkFilter(test)?.let { "framework $it" })
    if (lines.isEmpty()) return null
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    lines.forEach { digest.update("$it\n".toByteArray(Charsets.UTF_8)) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** The test framework's own filters that are set, as `name=[values]`, or null when none is. */
// Top level, so the provider reading it captures no wiring instance.
private fun frameworkFilter(test: Test): String? {
    val filters = when (val options = test.options) {
        is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions -> listOf(
            "includeTags" to options.includeTags, "excludeTags" to options.excludeTags,
            "includeEngines" to options.includeEngines, "excludeEngines" to options.excludeEngines,
        )
        is org.gradle.api.tasks.testing.junit.JUnitOptions -> listOf(
            "includeCategories" to options.includeCategories, "excludeCategories" to options.excludeCategories,
        )
        is org.gradle.api.tasks.testing.testng.TestNGOptions -> listOf(
            "includeGroups" to options.includeGroups, "excludeGroups" to options.excludeGroups,
        )
        else -> emptyList()
    }
    return filters.filter { it.second.isNotEmpty() }.takeIf { it.isNotEmpty() }
        ?.joinToString(" ") { (name, values) -> "$name=$values" }
}

/**
 * [names] as listed, after checking that each names something and not everything: an empty entry
 * or one of only `*` fails the build, naming [property].
 */
internal fun validNames(names: List<String>, property: String, owner: String): List<String> {
    EnvironmentFingerprint.invalidNames(names, property, owner)?.let { throw org.gradle.api.InvalidUserDataException(it) }
    return names.map(String::trim)
}

/**
 * The name of the actions yoriwake adds to a test task, so [untrustedAction] can tell them from the
 * build's own; the last look is added as [LastLook.NAME] instead.
 */
internal const val YORIWAKE_ACTION = "yoriwake"

/**
 * Writes [marker] when [suite] ended in a failure of its own and belongs to no test class: a test
 * process that died, which newer versions of Gradle report as failing tests, or a test framework it
 * could not start. No journal has it.
 */
internal fun markFailureOfNoTest(suite: TestDescriptor, result: TestResult, marker: File) {
    if (result.exceptions.isEmpty() || generateSequence(suite) { it.parent }.any { it.className != null }) return
    runCatching { marker.parentFile.mkdirs(); marker.writeText("failed") }
}

/** How Gradle names an action added with `doFirst` and no name of its own, as JaCoCo's is. */
internal const val UNNAMED_DO_FIRST = "Execute doFirst {} action"

/** What stands for the name of an action that gives none. */
internal const val NAMELESS_ACTION = "an action Gradle names no way"

/**
 * The first action of [test] whose code no record shows, or null when there is none: anything but
 * Gradle's own test execution, yoriwake's actions, the two actions of the `org.gradle.test-retry`
 * plugin, the actions the Develocity plugin adds to every test task, the one GraalVM's native plugin
 * adds to clean its test-id directory, and the one unnamed action JaCoCo adds when it is on for the
 * task ([jacocoOn]). A build's or a plugin's action can change what the tests run with in ways no
 * input names; most are told apart only by names and counts.
 */
internal fun untrustedAction(test: Test, jacocoOn: Boolean): String? {
    var jacoco = if (jacocoOn) 1 else 0
    for (action in test.actions) {
        val name = (action as? org.gradle.api.Describable)?.displayName ?: return NAMELESS_ACTION
        when {
            name == "Execute executeTests" || name == "Execute $YORIWAKE_ACTION" || name == "Execute ${LastLook.NAME}" -> Unit
            isTrustedPluginAction(action) -> Unit
            name == UNNAMED_DO_FIRST && jacoco > 0 -> jacoco--
            else -> return name
        }
    }
    return null
}

/**
 * [untrustedAction] with what added it, when Gradle gives every such action the same name ([ActionOrigin]);
 * else the task's own run, where its type brings code of its own ([OwnTestType]); else, with [listeners]
 * under `doFirstEnvironmentStrict`, the listeners of the task ([TestListeners]).
 */
internal fun untrustedActionNamed(test: Test, jacocoOn: Boolean, rootDir: File, listeners: Boolean): String? =
    untrustedAction(test, jacocoOn)?.let { name ->
        // Whatever goes wrong here costs the name and never the refusal.
        runCatching { ActionOrigin.named(test, name, rootDir, ::isTrustedPluginAction) }.getOrDefault(name)
    } ?: OwnTestType.action(test)
        ?: if (listeners) TestListeners.of(test) else null

/**
 * Whether [test]'s own options, with [jvmArguments], hand its JVM a module path, or an action no
 * record shows ([untrustedAction]) may still add one: it runs after the comparison.
 */
internal fun asksModulePath(test: Test, jvmArguments: List<String>, jacocoOn: Boolean): Boolean =
    asksModulePath(jvmArguments, test.environment, untrustedAction(test, jacocoOn) != null)

/** The same of a JVM started with [jvmArguments] in [environment], where the task has an [untrusted] action or not. */
internal fun asksModulePath(jvmArguments: List<String>, environment: Map<String, Any?>, untrusted: Boolean): Boolean =
    ModulePath.asked(jvmArguments) { environment[it]?.toString() } || untrusted

/**
 * Which libraries a test task's JVM may take from the module path: any when its options may hand it
 * one ([asks], from [asksModulePath]); when Gradle [infers] one, as it does where the compiled
 * [testClasses] declare a module, only those that name theirs, since it leaves the rest on the class path.
 */
internal fun modulePathOf(asks: Boolean, infers: Boolean, testClasses: Collection<File>): ModulePath.Libraries = when {
    asks -> ModulePath.Libraries.ANY
    infers && ModulePath.declares(testClasses, automatic = true) -> ModulePath.Libraries.NAMED
    else -> ModulePath.Libraries.NONE
}

/**
 * test-retry's two actions, by class: the first swaps in its executer, which runs the task's tests
 * as configured and then again those that failed; the second reports the rounds. Neither changes
 * which tests a first round runs or what they run with.
 */
private val TEST_RETRY_ACTIONS = setOf("InitTaskAction", "FinalizeTaskAction")
    .mapTo(HashSet()) { TEST_RETRY_CONFIGURER + it }

private const val TEST_RETRY_CONFIGURER = "org.gradle.testretry.internal.config.TestTaskConfigurer\$"

private const val GRAALVM_PLUGIN = "org.graalvm.buildtools.native"

/**
 * The action `org.graalvm.buildtools.native` adds to a test task it builds a native test image from:
 * it only deletes the directory JUnit then lists the run's test ids in. The tests get that directory
 * as a system property, so a build edit that moves it still differs from the record.
 */
private const val GRAALVM_CLEANUP_ACTION = "org.graalvm.buildtools.gradle.NativeImagePlugin\$CleanupTestIdsDirectory"

/**
 * Whether [action] is one of [TEST_RETRY_ACTIONS], a [isDevelocityAction] or [GRAALVM_CLEANUP_ACTION],
 * read through Gradle's internal action wrapper and test-retry's own conditional one; false, so the
 * action is untrusted, when either cannot be read.
 */
internal fun isTrustedPluginAction(action: Any): Boolean = runCatching {
    val inner = pluginAction(action)
    inner.javaClass.name in TEST_RETRY_ACTIONS || isDevelocityAction(inner.javaClass) ||
        inner.javaClass.name == GRAALVM_CLEANUP_ACTION
}.getOrDefault(false)

/** The plugin's own action in [action]; throws when it cannot be read. */
private fun pluginAction(action: Any): Any {
    fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    var inner = action.field("action")
    if (inner.javaClass.name == TEST_RETRY_CONFIGURER + "ConditionalTaskAction") {
        inner = inner.field("delegate")
    }
    return inner
}

/**
 * Whether [test]'s failed tests may run again: by test-retry, or Develocity's own copy of it, told by the
 * actions they add, or by Gradle's own retry, which adds none.
 */
internal fun retries(test: Test): Boolean = test.actions.any { action ->
    runCatching {
        val type = pluginAction(action).javaClass
        type.name in TEST_RETRY_ACTIONS ||
            isDevelocityAction(type) && generateSequence<Class<*>>(type) { it.superclass }.any { it.name == DEVELOCITY_RETRY_ACTION }
    }.getOrDefault(false)
} || runCatching { gradlesRetry(test)?.let(::repeats) }.getOrNull() == true

/**
 * Whether test-retry's, Develocity's or Gradle's own `failOnPassedAfterRetry` is on for [test], read by name
 * since neither plugin is a dependency; true when it cannot be read, which says of no failure that it passed.
 */
internal fun failsOnRetryPass(test: Test): Boolean = runCatching {
    retrySettings(test).any { it.setting("getFailOnPassedAfterRetry") == true }
}.getOrDefault(true)

/**
 * Below how many failures test-retry, Develocity or Gradle's own retry surely runs every failed test of [test]
 * again: its
 * `maxFailures`, at which it gives up, or [Int.MAX_VALUE] when it sets none. 0, under which no plain runner's failure is marked as passed on a
 * retry, when nothing is retried, a `filter` is set, two of them retry, or a setting cannot be read.
 */
internal fun retriesAllBelow(test: Test): Int = runCatching {
    val retry = retrySettings(test).singleOrNull(::repeats) ?: return 0
    val filter = checkNotNull(retry.setting("getFilter"))
    val filters = listOf("getIncludeClasses", "getIncludeAnnotationClasses", "getExcludeClasses", "getExcludeAnnotationClasses")
    if (filters.any { (filter.setting(it) as Collection<*>).isNotEmpty() }) return 0
    (retry.setting("getMaxFailures") as Int?)?.takeIf { it > 0 } ?: Int.MAX_VALUE
}.getOrDefault(0)

/**
 * What test-retry, Develocity and Gradle were told to do with [test]'s failures, of those that are there.
 * From Gradle 9.10 on, test-retry's extension is Gradle's own block, which counts once.
 */
private fun retrySettings(test: Test): List<Any> {
    val plugins = listOfNotNull(
        test.extensions.findByName("retry"), test.extensions.findByName("develocity")?.setting("getTestRetry"),
    )
    return plugins + listOfNotNull(gradlesRetry(test)?.takeIf { own -> plugins.none { it === own } })
}

/**
 * Gradle's own retry block of [test]; null before 9.10. Looked up on Gradle's type, as a build's own may have a
 * `getRetry` too.
 */
private fun gradlesRetry(test: Test): Any? =
    Test::class.java.methods.find { it.name == "getRetry" && it.parameterCount == 0 }?.invoke(test)

private fun repeats(retry: Any): Boolean = (retry.setting("getMaxRetries") as Int?).let { it != null && it > 0 }

/** The value [getter] gives, or that of the provider it gives. test-retry's class behind `filter` is a private one. */
private fun Any.setting(getter: String): Any? =
    when (val set = javaClass.methods.first { it.name == getter && it.parameterCount == 0 }.apply { isAccessible = true }.invoke(this)) {
        is Provider<*> -> set.orNull
        else -> set
    }

private const val DEVELOCITY_TEST = "com.gradle.enterprise.gradleplugin.testacceleration.internal."

/**
 * The actions the Develocity plugin adds to every test task, under obfuscated names that held from
 * 4.0.2 to 4.6.1. Its built-in test retry adds the same pair as test-retry (`f.a$b`, `f.a$c`): the
 * first swaps in its bundled copy of test-retry's executer, the second reports the rounds.
 * Develocity's retry settings are not task inputs, so a build edit changing them goes unseen; they
 * only change the outcome of a test that passed or was skipped after a retry, which is recorded flaky
 * and runs on every later change. The other four serve Test Distribution and Predictive Test
 * Selection (`task.b`, `task.c$b`, `task.c$c`) and the build scan (`task.a$a`); with either feature on,
 * yoriwake declines the task and every test runs, so they are trusted only where both are off.
 */
private val DEVELOCITY_ACTIONS = setOf("f.a\$b", "f.a\$c", "task.b", "task.c\$b", "task.c\$c", "task.a\$a")
    .mapTo(HashSet()) { DEVELOCITY_TEST + it }

private const val DEVELOCITY_RETRY_ACTION = DEVELOCITY_TEST + "f.a\$a"

internal const val DEVELOCITY_RETRY_EXECUTER =
    "com.gradle.scan.plugin.internal.dep.org.gradle.testretry.internal.executer.RetryTestExecuter"

/**
 * Whether [type] is one of [DEVELOCITY_ACTIONS], or the subclass Gradle generates for one it
 * instantiates (`_Decorated`), anchored to the Develocity plugin's own jar: both come from the jar
 * that holds Develocity's bundled retry executer, and a retry action extends the pair's common
 * superclass. A class of the build's under one of these names is not trusted, nor a retry name a later
 * release reuses for a class outside the retry code; the other four are trusted by name within that
 * jar, so a later release reusing one of them for something else would be.
 */
internal fun isDevelocityAction(type: Class<*>): Boolean {
    val declared = type.superclass?.takeIf { type.name == it.name + "_Decorated" } ?: type
    if (declared.name !in DEVELOCITY_ACTIONS) return false
    if (declared.name.startsWith(DEVELOCITY_TEST + "f.") && declared.superclass?.name != DEVELOCITY_RETRY_ACTION) return false
    val executer = runCatching { Class.forName(DEVELOCITY_RETRY_EXECUTER, false, type.classLoader) }.getOrNull() ?: return false
    val jar = executer.protectionDomain?.codeSource?.location ?: return false
    return listOf(type, declared).all { jar == it.protectionDomain?.codeSource?.location }
}

/**
 * The files the tasks [test] depends on write, those behind them in turn included, as the task graph has
 * them once it is ready; unset when it never becomes ready for [test] or the walk fails, and then
 * [failure], if given, holds what stopped the walk. A task's file a test reads by path off its classpath
 * reaches it without any input naming it.
 *
 * Left out is a task any of whose outputs is on the classpath or among the test classes, and what only it
 * depends on: the classpath and the class bytes tell what that did. So is what stands behind one that
 * [feedsAnother], and such a one itself behind a task with actions, where a task without outputs and a
 * `node_modules` count for nothing either: nearly every build has some there that declare no output (Kotlin's
 * check of its own configuration) or write other bytes each time, and every build edit would run every test.
 */
internal fun dependencyOutputs(project: Project, test: Test, failure: Property<String>? = null): Provider<Set<File>> {
    val outputs = project.objects.setProperty(File::class.java)
    outputs.set(null as Iterable<File>?)
    val lookups = TaskLookups.of(project)
    val now = keepsNoEntry(project)
    project.gradle.taskGraph.whenReady { graph ->
        runCatching {
            // A classpath that cannot be listed before a task it depends on ran: the tasks of this
            // project writing it stand for it. Another project's output may reach it only through a
            // transform, which is not started here ([earlyFiles]), so that output is still compared.
            val owned = earlyFiles(test.classpath + test.testClassesDirs, now = now)?.files?.let(::PathTree)
            val producers = if (owned != null) emptySet() else
                // One named by its path in another project cannot be told here on Gradle 9: the outputs are then
                // unknown, which only widens.
                (test.classpath.buildDependencies.getDependencies(test) + test.testClassesDirs.buildDependencies.getDependencies(test))
                    .filter { it.project == test.project }.toSet()
            val dependencies = { task: org.gradle.api.Task -> lookups.dependencies(task, graph) }
            val outputsOf = mutableMapOf<org.gradle.api.Task, List<File>>()
            val unnamed = mutableSetOf<org.gradle.api.Task>()
            val filesOf = { task: org.gradle.api.Task ->
                outputsOf.getOrPut(task) {
                    if (!now && foreignOutputOf(task) != null) {
                        unnamed += task
                        return@getOrPut emptyList()
                    }
                    checkNotNull(earlyFiles(task.outputs.files)) { "the outputs of ${task.path} could not be listed" }
                        .files.map { it.absoluteFile.normalize() }
                }
            }
            // Through lifecycle tasks, which run nothing of their own, to the tasks that do.
            val tasks = mutableSetOf<org.gradle.api.Task>()
            val queue = ArrayDeque(dependencies(test))
            while (queue.isNotEmpty()) {
                val task = queue.removeFirst()
                if (!tasks.add(task)) continue
                if (task.actions.isEmpty()) queue += dependencies(task)
            }
            // And on behind those, once none is left that the test task meets itself: of these some are left out.
            val direct = tasks.toSet()
            queue += tasks.filter { it.actions.isNotEmpty() }
            while (queue.isNotEmpty()) {
                val task = queue.removeFirst()
                val ends = task.actions.isNotEmpty() && (feedsAnother(task) || task in producers || owned != null && filesOf(task).any(owned::meets))
                if (!ends) queue += dependencies(task).filter { (it.actions.isEmpty() || !feedsAnother(it)) && tasks.add(it) }
            }
            tasks.filter { it.actions.isNotEmpty() }.flatMap { task ->
                val files = filesOf(task)
                when {
                    // What it writes is not known here, so no build edit is judged by it.
                    task in unnamed -> listOf(File(NO_OUTPUTS, task.path))
                    task in producers -> emptyList()
                    owned != null && files.any(owned::meets) -> emptyList()
                    // Many a build cleans, checks or publishes there: nothing says such a task writes at all.
                    task !in direct -> files.filterNot { file -> generateSequence(file) { it.parentFile }.any { it.name == "node_modules" } }
                    // No file shows what a task with no outputs does: see [untrustedDependency].
                    files.isEmpty() -> listOf(File(NO_OUTPUTS, task.path))
                    else -> files
                }
            }.toSet()
        }.onFailure { failure?.set(it.toString().lineSequence().first()) }.getOrNull()?.let { outputs.set(it) }
    }
    return outputs
}

/**
 * Whether [task] compiles, copies a module's resources, or makes a jar or its documentation: what it wrote,
 * and what was made for it, goes on into what a later task takes in. All of Kotlin's and Android's tasks count.
 */
private fun feedsAnother(task: org.gradle.api.Task): Boolean =
    task is org.gradle.api.tasks.compile.AbstractCompile || task is org.gradle.language.jvm.tasks.ProcessResources ||
        task is org.gradle.jvm.tasks.Jar || task is org.gradle.api.tasks.javadoc.Javadoc ||
        BUILD_TOOLS.any(task.javaClass.name::startsWith)

private val BUILD_TOOLS = listOf("org.jetbrains.kotlin.gradle.", "com.android.build.")

/**
 * Files and directories, asked whether a path is one of them, lies in one or holds one. By looking the
 * path and its parents up, since a build asks it of every output of every task for each test task.
 * [File] itself says when two names are the same file: by whole names, and on Windows whatever the
 * case and the separator.
 */
internal class PathTree(files: Collection<File>) {
    private val entries = files.mapTo(mutableSetOf()) { it.absoluteFile.normalize() }
    private val holding = entries.flatMapTo(mutableSetOf(), ::upwards)

    /** [path] is absolute and normalized. */
    fun meets(path: File): Boolean = path in holding || upwards(path).any { it in entries }

    private fun upwards(path: File) = generateSequence(path) { it.parentFile }.asIterable()
}

/** The parent [dependencyOutputs] names a task with no outputs under, a path no file has. */
private const val NO_OUTPUTS = "\u0000no-outputs"

/**
 * A task the test task depends on that runs actions but declares no outputs, among [dependencyOutputs]'
 * files; null when there is none. Nothing tells what it does, so no build edit is judged by its effect.
 */
internal fun untrustedDependency(dependencyOutputs: Set<File>): String? =
    dependencyOutputs.firstOrNull { it.parent == NO_OUTPUTS }?.let { "${it.name}, which declares no outputs, or none that is known before the tests start" }

/**
 * What [test] runs its tests with apart from its classpath and test classes, as it is about to start
 * them; see [TestInputs]. [dependencyOutputs] are [dependencyOutputs]' files, null when unknown;
 * [listeners] is on under `doFirstEnvironmentStrict`, which counts the task's own.
 *
 * Left out, as yoriwake's own: inputs and system properties named `yoriwake.*`, the JaCoCo and
 * yoriwake agent arguments, and the relaxed empty-run checks of a selecting run. The fork settings
 * are read before an isolated capture's own action raises them.
 */
internal fun testInputsView(test: Test, rootDir: File, dependencyOutputs: Set<File>?, listeners: Boolean): TestInputs.View =
    testInputsView(
        testInputsSettings(test, rootDir, listeners).withVariables(test.environment), rootDir, dependencyOutputs, test.inputs.files.files, test.classpath.files + test.testClassesDirs.files,
    )

/**
 * The part of [testInputsView] that lists no file and holds no variable, which a task other than [test]
 * may keep; [withVariables] adds those as it runs. [jdk] reads the digest of the JDK at a home; a caller
 * that is configuring passes a read through [JdkInstallSource].
 */
internal fun testInputsSettings(
    test: Test, rootDir: File, listeners: Boolean, allJvmArgs: List<String> = test.allJvmArgs, jdk: (File) -> String? = JdkInstall::digestOf,
): TestInputs.View {
    val root = rootDir.absoluteFile.normalize()
    val components = sortedMapOf<String, String>()
    val named = mutableMapOf<String, List<NamedText.Span>>()
    fun put(component: String, text: NamedText) = put(component, text, components, named)
    // A task path a nested input's description names: an isolated capture runs a companion task.
    fun text(value: Any?): String = value.toString().replace(test.path, "<task>")
    components[GRADLE_VERSION] = org.gradle.util.GradleVersion.current().version
    test.inputs.properties.forEach { (name, given) ->
        if (name.startsWith("yoriwake.") || name in LEFT_OUT_PROPERTIES || name.startsWith("jvmArgumentProviders")) return@forEach
        val value = contentOf(if (given is Provider<*>) given.orNull else given)
        // Of a nested input, its own properties carry what it holds.
        if (value === NO_CONTENT) return@forEach
        val shown = text(value)
        put("property:$name", NamedText.read(if (name == LAUNCHER_METADATA) byJdkFiles(test, shown, jdk) else shown))
    }
    // Absent for any other type, so an edit that takes the task's own type away differs.
    OwnTestType.action(test)?.let { components["setting:type"] = it }
    // So does one that takes the task's listeners away, whose files the tests then miss.
    if (listeners) TestListeners.of(test)?.let { components["setting:listeners"] = it }
    components["setting:workingDir"] = test.workingDir.absoluteFile.normalize().let { if (it.startsWith(root)) it.relativeTo(root).invariantSeparatorsPath else it.path }
    components["setting:failFast"] = test.failFast.toString()
    components["setting:includes"] = test.includes.sorted().toString()
    components["setting:excludes"] = test.excludes.sorted().toString()
    components["setting:framework"] = test.options.javaClass.name.removeSuffix("_Decorated")
    components["setting:forkEvery"] = test.forkEvery.toString()
    components["setting:maxParallelForks"] = test.maxParallelForks.toString()
    val arguments = JvmArgFiles.expand(allJvmArgs, test.workingDir).filterNot(::ownAgent)
    put("jvm-args", NamedText.ofArguments(arguments.filterNot { it.startsWith("-D") }))
    // Every system property but yoriwake's, those systemPropertyIgnore leaves out of the environment
    // fingerprint included: a build edit that changes one reaches the tests all the same.
    put("system-properties", NamedText.ofArguments(arguments.filter { it.startsWith("-D") && !it.startsWith("-Dyoriwake.") }.sorted()))
    return TestInputs.View(components, plain = setOf(GRADLE_VERSION), named = named)
}

private fun put(component: String, text: NamedText, components: MutableMap<String, String>, named: MutableMap<String, List<NamedText.Span>>) {
    components[component] = text.text
    if (text.spans.isNotEmpty()) named[component] = text.spans
}

/** [this] with what the build makes of the [environment] its tests start with; the key is no input of theirs. */
internal fun TestInputs.View.withVariables(environment: Map<String, Any?>): TestInputs.View {
    val components = components.toMutableMap()
    val named = named.toMutableMap()
    val daemon = System.getenv().withoutKey()
    environment.withoutKey().forEach { (name, value) ->
        val now = value?.toString().orEmpty()
        if (daemon[name] != now) put("env:$name", NamedText.read(now), components, named)
    }
    daemon.keys.filterNot { it in environment }.forEach { components["env-removed:$it"] = "-" }
    return copy(components = components, named = named)
}

/**
 * [settings] ([testInputsSettings]) with the test task's input files, [inputs], but those of its
 * classpath and test classes, [classpath], and what the tasks it depends on wrote. The two are listed
 * once the tasks that make them ran.
 */
internal fun testInputsView(
    settings: TestInputs.View, rootDir: File, dependencyOutputs: Set<File>?, inputs: Set<File>, classpath: Set<File>,
): TestInputs.View {
    val root = rootDir.absoluteFile.normalize()
    val components = settings.components.toSortedMap()
    val named = settings.named.toMutableMap()
    val owned = classpath.map { it.absoluteFile.normalize() }
    val outside = sortedSetOf<String>()
    inputs.map { it.absoluteFile.normalize() }.filter { file -> owned.none { file.startsWith(it) } }.forEach { file ->
        if (file.startsWith(root)) {
            components["file:" + file.relativeTo(root).invariantSeparatorsPath] = TestInputs.contentOf(file)
        } else if (!JavaAgents.trusted(file)) {
            outside += file.path
        }
    }
    components["files-outside-root"] = outside.toString()
    if (dependencyOutputs == null) {
        components[TestInputs.DEPENDENCY_OUTPUT + "?"] = "unknown"
    } else {
        val (inRoot, elsewhere) = dependencyOutputs.filterNot { it.startsWith(File(root, ".gradle")) }.partition { it.startsWith(root) }
        val directories = inRoot.filter(File::isDirectory).associateWith { it.walk().filter(File::isFile).toList() }
        // A row for each file would make the map of every test task grow with a build's whole Node installation.
        val asOne = if (directories.values.sumOf { it.size } > FILES_EACH_NAMED) directories.keys else emptySet()
        asOne.forEach { directory ->
            val text = NamedText.Builder()
            directories.getValue(directory).map { it.relativeTo(root).invariantSeparatorsPath to it }.sortedBy { it.first }.forEach { (path, file) ->
                text.append("$path=").named(listOf(path), file = true) { append(TestInputs.contentOf(file)) }.append("\u0000")
            }
            put(TestInputs.DEPENDENCY_OUTPUT + directory.relativeTo(root).invariantSeparatorsPath + TestInputs.WHOLE_DIRECTORY, text.build(), components, named)
        }
        (inRoot - asOne).flatMap { file -> directories[file] ?: listOf(file) }
            .forEach { file -> components[TestInputs.DEPENDENCY_OUTPUT + file.relativeTo(root).invariantSeparatorsPath] = TestInputs.contentOf(file) }
        // Outside the root by path and content alike, homes replaced by the record's rules; a task
        // with no outputs by its path, so a task that starts writing nothing shows.
        val outside = elsewhere.flatMap { file -> if (file.isDirectory) file.walk().filter(File::isFile).toList() else listOf(file) }
            .map { it.path to TestInputs.contentOf(it) }.sortedBy { (path, content) -> "$path=$content" }
        if (outside.isNotEmpty()) NamedText.Builder().apply {
            outside.forEachIndexed { i, (path, content) ->
                append(if (i > 0) "\u0000$path=" else "$path=").named(listOfNotNull(File(path).relativeToOrNull(root)?.invariantSeparatorsPath, File(path).invariantSeparatorsPath), file = true) { append(content) }
            }
        }.build().let { text ->
            components[TestInputs.DEPENDENCY_OUTPUT + "outside-root"] = text.text
            named[TestInputs.DEPENDENCY_OUTPUT + "outside-root"] = text.spans
        }
    }
    return settings.copy(components = components, named = named)
}

private const val GRADLE_VERSION = "gradle.version"

/** Up to how many files of the tasks a test task depends on have a row of their own in its record; above it each directory has one. */
private const val FILES_EACH_NAMED = 200

/** Inputs compared through the arguments above, or that yoriwake itself sets differently on a selecting run. */
private val LEFT_OUT_PROPERTIES = setOf("systemProperties", "jvmArgs", "failOnNoDiscoveredTests", "filter.failOnNoMatchingTests")

/** The settings that add to what a recording stores of the test JVM's environment. */
private val ENVIRONMENT_SETTINGS = listOf(
    SettingsCatalog.jvmArgumentsStrict, SettingsCatalog.zoneAndLocaleStrict, SettingsCatalog.environmentReadsStrict,
    SettingsCatalog.doFirstEnvironmentStrict,
)

/** An input of a selecting run alone; the test JVM reads nothing from it. See [environmentState] and [readsState]. */
internal const val COMPARED_STATE_PROPERTY = "yoriwake.internal.comparedState"

/**
 * What stands for the environment in a selecting run's inputs. Where it is the one the map was recorded
 * in, a digest of the map's own record of it, which holds no value, so that two runs share a result
 * only when both were compared with one record. Where it is not, every test runs: a digest of what this
 * run has, so that the same once more is up to date, but a value of this run alone where that cannot be
 * told, as the variables the tests read cannot. With no map nothing is compared, and the task is as Gradle has it.
 */
internal fun environmentState(mapDir: File, rules: EnvironmentFingerprint.Rules, view: () -> EnvironmentFingerprint.View): String = runCatching {
    if (io.github.zeuspizza.yoriwake.agent.select.MapReader.noMap(mapDir)) return "no map"
    val now = view()
    val record = java.security.MessageDigest.getInstance("SHA-256")
    val verdict = checkEnvironment(mapDir, now, rules).verdict
    if (verdict is EnvironmentFingerprint.Verdict.Changed && !rules.environmentReads) {
        val salt = checkNotNull(EnvironmentFingerprint.readSalt(mapDir))
        record.update(EnvironmentFingerprint.compute(now, salt, rules).components.toString().toByteArray())
        return "differs ${EnvironmentFingerprint.hex(record.digest())}"
    }
    if (environmentRefusal(verdict) != null) return "differs ${java.util.UUID.randomUUID()}"
    // Not which test JVM had which: a run that records again in the same environment leaves the next one up to date.
    listOf(File(mapDir, AgentContract.ENVIRONMENT_FINGERPRINTS_FILE), File(mapDir, EnvironmentFingerprint.SALT_FILE)).filter(File::isFile).forEach { record.update(it.readBytes()) }
    EnvironmentFingerprint.hex(record.digest())
}.getOrElse { "unknown ${java.util.UUID.randomUUID()}" }

/**
 * What stands in the same inputs for the files a map's tests read that a setting compares: a digest of
 * what the map holds of those beneath a build directory and which of them differ now, under
 * `buildOutputStrict`, and of which tracked ones have other bytes than the map's, under
 * `lineEndingsStrict`. A run compares them with the map alone, where they may be again what they were
 * before the last run.
 *
 * It shows on the test JVM's command line, so of a file that differs it says no more than that: one
 * named as secret may be there again since the recording. The map's own digests are salted, as a file
 * may be named as secret since. A file that differs, or that the map has no digest of, needs no more
 * here: [ReadByPath.upToDate] and [ReadByPath.cacheable] let no result stand in for a run with either,
 * but for a written one `stampedFiles` lists. A selecting run that ran everything and recorded other
 * digests is followed by one more run, which compares with those.
 */
internal fun readsState(mapDir: File, rootDir: File, buildOutput: Boolean, lineEndings: Boolean): String {
    if (!buildOutput && !lineEndings || io.github.zeuspizza.yoriwake.agent.select.MapReader.noMap(mapDir)) return ""
    val built = if (!buildOutput) null else CoverageDecoder.readClasspathFiles(mapDir)?.let(ReadByPath::of)
        ?.digests?.toSortedMap()?.let { then ->
            val now = ReadByPath.now(then.keys, rootDir, TrackedText(rootDir, byBytes = lineEndings))
            val salt = EnvironmentFingerprint.readSalt(mapDir) ?: return " unknown ${java.util.UUID.randomUUID()}"
            listOf(EnvironmentFingerprint.hex(salt), then, then.keys.filter { now[it] != then[it] })
        }
    val tracked = if (!lineEndings) null else TestInputs.trackedReads(mapDir, rootDir)?.let { listOf(it.read, it.converted) }
    val text = "$built $tracked"
    return " " + EnvironmentFingerprint.hex(java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
}

/** A `-javaagent` argument of yoriwake's own agent or of JaCoCo's, which yoriwake attaches and swaps. */
private fun ownAgent(argument: String) =
    argument.startsWith("-javaagent:") && JavaAgents.trusted(File(argument.removePrefix("-javaagent:").substringBefore('=')))

/** What the doctor says of the options the build gives [test]'s JVM, those of a variable apart; Gradle's own defaults are none. */
internal fun jvmOptionsOf(test: Test): List<String> = DoctorGaps.jvmOptionsOf(
    listOfNotNull(test.minHeapSize?.let { "-Xms" }, test.maxHeapSize?.let { "-Xmx" }) + JacocoSwap.jvmArgsWithoutAgent(test).filterNot(::ownAgent),
    environment = emptySet(),
)

/**
 * The Java agents [test]'s JVM starts with besides yoriwake's, JaCoCo's and the reviewed ones, as
 * configured when called.
 */
internal fun foreignAgents(test: Test): List<JavaAgents.Found> = attachedAgents(test).foreign

private fun attachedAgents(test: Test) = JavaAgents.read(startOptions(test)) { test.classpath.files }

/** What [test]'s JVM starts with, as configured when called. */
private fun startOptions(test: Test): List<StartOptions.Option> =
    StartOptions.of(test.allJvmArgs, test.environment.mapValues { it.value?.toString() }, test.workingDir)

/**
 * What [test] says of its test JVM before starting it; see [EnvironmentFingerprint.View]. The OS is
 * the daemon's: the test JVM runs on the same machine. A setting of [strict] that is on adds what it
 * finds as a component of its own.
 */
internal fun environmentView(test: Test, strict: StrictStart = StrictStart()): EnvironmentFingerprint.View =
    environmentSettings(test).startedWith(test.environment, strict, LastLook.isWrapped(LastLook.actionNames(test))) { attachedAgents(test) }

/** The part of [environmentView] no variable has a say in, which a task other than [test] may keep. */
internal fun environmentSettings(test: Test, allJvmArgs: List<String> = test.allJvmArgs): EnvironmentFingerprint.View {
    val metadata = runCatching { test.javaLauncher.get().metadata }.getOrNull()
    val arguments = JvmArgFiles.expand(allJvmArgs, test.workingDir)
    return EnvironmentFingerprint.View(
        metadata?.javaRuntimeVersion, metadata?.vendor, test.executable,
        System.getProperty("os.name"), System.getProperty("os.arch"),
        arguments, environment = emptyMap(),
        plain = StrictCapture.components(StrictCapture.names(test.systemProperties)),
        arguments = arguments.filterNot(::ownAgent),
        localeFrom = MachineDefaults.LocaleFrom.ARGUMENTS,
    )
}

/** [this], of [environmentSettings], for a JVM started in [environment] by a task whose actions the build [wrapped] or not. */
internal fun EnvironmentFingerprint.View.startedWith(
    environment: Map<String, Any?>, strict: StrictStart, wrapped: Boolean, agents: () -> JavaAgents.Attached,
): EnvironmentFingerprint.View = copy(
    environment = environment.withoutKey().mapValues { it.value?.toString().orEmpty() },
    plain = (if (strict.names.isEmpty()) emptyMap() else agents().let { strict.components(it.foreign, wrapped, it.reviewed) }) + plain,
)

internal val DEVELOCITY_REFUSALS = setOf(
    RefusalKind.DEVELOCITY_TEST_DISTRIBUTION,
    RefusalKind.DEVELOCITY_TEST_SELECTION,
    RefusalKind.DEVELOCITY_UNDETERMINED,
).map { it.token }

/** Whether this version reads the map in [mapDir], null for no map there; its version is the last file a recording writes. */
private fun mapInPlace(mapDir: File): Boolean? =
    File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).takeIf(File::isFile)
        ?.let { file -> runCatching { file.readText().trim() }.getOrNull() == "${AgentContract.MAP_SCHEMA_VERSION}" }

/**
 * Whether a run that would record leaves no map by the way it starts: Develocity shapes it, its tests run
 * in parallel in one JVM and not [sequentially], or it runs only some of them. Asked as the task starts.
 */
private fun recordsNothing(develocity: Provider<String>, fromBuildScript: TestPatterns, sequentially: Boolean): (Test) -> Boolean = { test ->
    DevelocityDetection.decode(develocity.orNull) != null ||
        readFilterVerdict(test, fromBuildScript).undatedBy(test.failFast) != null ||
        !(sequentially && test.options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions) && inJvmParallelism(test) != null
}

/** The setting that runs [test]'s tests in parallel inside one JVM, or null. */
internal fun inJvmParallelism(test: Test): String? {
    val testng = test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions
    return ParallelismDetector.detect(
        systemProperties = test.systemProperties.mapValues { it.value?.toString() },
        jvmArgs = test.allJvmArgs,
        testRuntimeFiles = test.classpath.files,
        testngParallel = testng?.parallel,
        testngThreadCount = testng?.threadCount,
    )
}

/**
 * Whether this run declined under Develocity. An action of ours that would record, select, or change the
 * test JVM or the host's JaCoCo returns first on it: the decline runs before them, and nothing of ours may
 * act on a run Develocity shapes. These do not ask: [CompiledScope], which runs before the decline, since
 * JaCoCo stays on there with the scope yoriwake gave it; those that clear what the last run left; and
 * those that set the mode and whether test ids are listed, neither of which selects or records.
 */
internal fun declinedUnderDevelocity(test: Test) =
    test.systemProperties[REFUSED_KIND_PROPERTY]?.toString() in DEVELOCITY_REFUSALS

/**
 * Tells the test JVM that the daemon refused. Selection stays off, so an agent that misses or
 * does not know the refusal property still runs everything.
 */
internal fun refuse(test: Test, kind: RefusalKind, reason: String) {
    test.systemProperty(SELECT_PROPERTY, "false")
    test.systemProperty(REFUSED_PROPERTY, reason)
    test.systemProperty(REFUSED_KIND_PROPERTY, kind.token)
}

/**
 * Honours `--project-cache-dir`. `rootDir`, not `rootProject.file(...)`, which is a
 * cross-project read Isolated Projects forbids.
 */
internal fun Project.cacheDir(): File =
    gradle.startParameter.projectCacheDir ?: File(rootDir, ".gradle")

/**
 * Where this build keeps its maps and what a run leaves beside them: [cacheDir], or a directory of this
 * git worktree's below one it shares ([MapLocation.homeFor]). A replay's builds run in a worktree of their
 * own with a cache directory nobody shares, where the replay reads the maps.
 */
internal fun Project.mapsHome(): File {
    val shared = gradle.startParameter.projectCacheDir ?: return cacheDir()
    if (SettingsTableService.isReplayed(this)) return shared
    return MapLocation.homeFor(rootDir, shared, linked = MapLocation.isLinkedWorktree(rootDir))
}

/**
 * Whether the run's own test filter leaves the whole task to run, and what was read to decide. Its
 * text is what the resolved-configuration line prints after `unfiltered=`. [byFramework] when only
 * the test framework's own filter (tags, engines, categories, groups) leaves tests out;
 * [byBuildScript] when the build script's own patterns do, on a JUnit Platform task.
 * [commandLinePatterns] are the `--tests` patterns, whatever else is set; [addedIncludePatterns] the
 * include patterns added after the build script ran, as an IDE's test launcher adds the tests it was
 * asked to run; [filterReadable] is false when the filter is not one whose `--tests` patterns can be
 * read.
 */
internal data class FilterVerdict(
    val unfiltered: Boolean,
    val detail: String,
    val byFramework: Boolean = false,
    val commandLinePatterns: Set<String> = emptySet(),
    val addedIncludePatterns: Set<String> = emptySet(),
    val filterReadable: Boolean = true,
    val byBuildScript: Boolean = false,
    /** Whether it holds, or may hold, what somebody asked this one run for, beside the build's own filter. */
    val ofThisRun: Boolean = false,
) {
    override fun toString(): String = if (unfiltered) "$UNFILTERED $detail" else "$FILTERED: $detail"

    /**
     * Why a run under this filter cannot date the map, or null when it can. A framework or
     * build-script filter still dates it: the dating capture drops the records of the tests it left
     * out, and a test not in the map runs.
     */
    fun undatedBy(failFast: Boolean): String? = when {
        failFast -> "--fail-fast"
        !(unfiltered || byFramework || byBuildScript) -> "filtered by $detail"
        else -> null
    }

    fun datesTheMap(failFast: Boolean): Boolean = undatedBy(failFast) == null

    /**
     * Whether the tests this filter leaves to run are the task as its build defines it: unfiltered,
     * or filtered only by the build script's own patterns or the framework's filters.
     */
    val definesTheTask: Boolean get() = unfiltered || byFramework || byBuildScript

    /**
     * The decline a selecting run takes for this filter, as its kind and reason: tests named with
     * `--tests` or added to the filter for this run, or a filter whose `--tests` patterns cannot be
     * read. Null when none holds.
     */
    fun namedTestsDecline(): Pair<RefusalKind, String>? = when {
        !filterReadable -> RefusalKind.DECLINE_UNDETERMINED to "$detail, so whether tests were named with --tests is unknown"
        commandLinePatterns.isNotEmpty() -> RefusalKind.TESTS_NAMED to
            "tests were named with --tests ${commandLinePatterns.sorted().joinToString(" ")}"
        addedIncludePatterns.isNotEmpty() -> RefusalKind.TESTS_NAMED to
            "tests were named for this run (filter.includePatterns=${addedIncludePatterns.sorted()})"
        else -> null
    }

    companion object {
        const val UNFILTERED = "yes"
        const val FILTERED = "no"
    }
}

/** Why the scheduled full run is due for this map, through a value source a reused entry re-obtains. */
internal fun scheduleDue(project: Project, mapDir: File, schedule: Schedule.Limits): String? =
    project.providers.of(ScheduleSource::class.java) {
        it.parameters.mapDir.set(mapDir.absolutePath)
        schedule.builds?.let { builds -> it.parameters.builds.set(builds) }
        schedule.days?.let { days -> it.parameters.days.set(days) }
    }.orNull

/** [value] when unset or at least one; anything lower fails the build naming [property]. */
internal fun atLeastOne(value: Int?, property: String, owner: String): Int? {
    if (value != null && value < 1) {
        throw org.gradle.api.InvalidUserDataException(
            "[yoriwake] $owner: $property is $value; it counts builds or days between full runs, so it " +
                "must be 1 or more. Leave it unset to never schedule a full run."
        )
    }
    return value
}
