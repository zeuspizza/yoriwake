package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.RunPlan
import io.github.zeuspizza.yoriwake.gradle.SettingSnapshot
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCode
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin.Companion.noBaseFound
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.IsolatedPick
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MapAge
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.capture.Schedule
import io.github.zeuspizza.yoriwake.gradle.capture.droppedInclude
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.capture.widenToMapAge
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.Declarations
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.INLINE_REFUSAL_KEY
import io.github.zeuspizza.yoriwake.gradle.change.LargeChange
import io.github.zeuspizza.yoriwake.gradle.change.SelectionSetup
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.change.changedPaths
import io.github.zeuspizza.yoriwake.gradle.change.defaultBase
import io.github.zeuspizza.yoriwake.gradle.change.outsideRoot
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathRecord
import io.github.zeuspizza.yoriwake.gradle.change.DependencyRule
import io.github.zeuspizza.yoriwake.gradle.facts.TaskLookups
import io.github.zeuspizza.yoriwake.gradle.facts.classpathConfigurations
import io.github.zeuspizza.yoriwake.gradle.facts.earlyFiles
import io.github.zeuspizza.yoriwake.gradle.facts.moduleIdentities
import io.github.zeuspizza.yoriwake.gradle.facts.moduleProperties
import io.github.zeuspizza.yoriwake.gradle.facts.ownBuildFile
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.facts.looseSources
import io.github.zeuspizza.yoriwake.gradle.report.PathIgnoreReport
import io.github.zeuspizza.yoriwake.gradle.report.loosenedTests
import io.github.zeuspizza.yoriwake.gradle.report.reachedByTests
import io.github.zeuspizza.yoriwake.gradle.report.UnmatchedDeclarations
import io.github.zeuspizza.yoriwake.gradle.report.selectionShare
import io.github.zeuspizza.yoriwake.gradle.report.testIdsOf
import io.github.zeuspizza.yoriwake.gradle.report.writeExplanation
import io.github.zeuspizza.yoriwake.gradle.report.writeUnanswered
import io.github.zeuspizza.yoriwake.gradle.wiring.AdvisedOnce
import io.github.zeuspizza.yoriwake.gradle.report.QueryHtml
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.SharedJvmAdvice
import io.github.zeuspizza.yoriwake.gradle.change.QueryInputs
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.gradle.wiring.DevelocityDetection
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap
import io.github.zeuspizza.yoriwake.gradle.wiring.JdkInstallSource
import io.github.zeuspizza.yoriwake.gradle.wiring.RuntimeNormalization
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import io.github.zeuspizza.yoriwake.gradle.wiring.TestPatterns
import io.github.zeuspizza.yoriwake.gradle.wiring.buildLogicDirs
import io.github.zeuspizza.yoriwake.gradle.wiring.includedBuildDirs
import io.github.zeuspizza.yoriwake.gradle.wiring.QuerySections
import io.github.zeuspizza.yoriwake.gradle.wiring.isAgentJar
import io.github.zeuspizza.yoriwake.gradle.wiring.modulePathOf
import io.github.zeuspizza.yoriwake.gradle.wiring.ProjectSettings
import io.github.zeuspizza.yoriwake.gradle.wiring.dependencyOutputs
import io.github.zeuspizza.yoriwake.gradle.wiring.untrustedDependency
import io.github.zeuspizza.yoriwake.gradle.wiring.requireUsableKey
import io.github.zeuspizza.yoriwake.gradle.wiring.testInputsSettings
import io.github.zeuspizza.yoriwake.gradle.wiring.testInputsView
import io.github.zeuspizza.yoriwake.gradle.wiring.untrustedActionNamed
import io.github.zeuspizza.yoriwake.gradle.capture.TestInputs
import io.github.zeuspizza.yoriwake.gradle.capture.WorktreeMaps
import io.github.zeuspizza.yoriwake.gradle.capture.copyMap
import io.github.zeuspizza.yoriwake.gradle.wiring.checkEnvironment
import io.github.zeuspizza.yoriwake.gradle.wiring.environmentRefusal
import io.github.zeuspizza.yoriwake.gradle.wiring.DeactivatedListener
import io.github.zeuspizza.yoriwake.gradle.wiring.StoredStart
import io.github.zeuspizza.yoriwake.gradle.wiring.UnstorableValues
import io.github.zeuspizza.yoriwake.gradle.wiring.untrustedAction
import io.github.zeuspizza.yoriwake.gradle.wiring.withVariables
import io.github.zeuspizza.yoriwake.gradle.wiring.extraTaskInputs
import io.github.zeuspizza.yoriwake.gradle.wiring.hasContentJudgedByClasspath
import io.github.zeuspizza.yoriwake.gradle.wiring.readFilterVerdict
import io.github.zeuspizza.yoriwake.gradle.wiring.unionFilterOf
import io.github.zeuspizza.yoriwake.gradle.wiring.trustedDigest
import java.io.File
import java.nio.file.Files
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.TaskProvider
import io.github.zeuspizza.yoriwake.gradle.wiring.ParallelismDetector

/**
 * `yoriwakeExplain<Task>`: what selection would do here, without running a single test,
 * through the same `Selector.decide` the test JVM applies.
 */
@UntrackedTask(because = "its answer depends on git and on the map, which Gradle cannot fingerprint")
internal abstract class ExplainTask : DefaultTask() {

    @get:Input
    abstract val taskPath: Property<String>

    /** Whether the command it names has to turn configure on demand off. */
    @get:Internal
    abstract val onDemand: Property<Boolean>

    /** The project's settings as the run reads them, taken when this task is configured. */
    @get:Input
    abstract val settingValues: Property<SettingSnapshot>

    private val values: SettingSnapshot get() = settingValues.get()

    /** What the run would decline under Develocity, encoded; empty when it would not. */
    @get:Input
    @get:Optional
    abstract val develocity: Property<String>

    /** The token of the decline the run takes over `--tests`; unset when it takes none. */
    @get:Input
    @get:Optional
    abstract val namedTestsKind: Property<String>

    /** That decline's reason, as the run prints it. */
    @get:Input
    @get:Optional
    abstract val namedTestsReason: Property<String>

    /** The digest of the build-script filter the run runs under; unset when it runs unfiltered. */
    @get:Input
    @get:Optional
    abstract val unionFilter: Property<String>

    /** The paths the build's runtime classpath normalization ignores within a classpath entry. */
    @get:Input
    @get:Optional
    abstract val normalizedResources: ListProperty<String>

    /** The manifest attributes the build's runtime classpath normalization ignores. */
    @get:Input
    @get:Optional
    abstract val normalizedAttributes: ListProperty<String>

    /**
     * The test task's input files, and its classpath and test classes beside them: what the run's
     * task-input rule for the default entries compares.
     */
    @get:Internal("read only when a default entry matched; the task is untracked")
    var testInputs: org.gradle.api.file.FileCollection? = null

    @get:Internal("read only when a default entry matched; the task is untracked")
    var testOwned: org.gradle.api.file.FileCollection? = null

    /** Lets one task of the build print the advice on tests that share a JVM. */
    @get:Internal
    abstract val advised: Property<AdvisedOnce>

    @get:Internal("only names where build logic lies; the task is untracked")
    var buildLogicDirs: List<String> = emptyList()

    @get:Internal("only names where other builds lie; the task is untracked")
    var includedBuildDirs: List<String>? = null

    @get:Internal("only names where source trees lie; the task is untracked")
    var moduleDirs: List<String> = emptyList()

    @get:Internal("only names where source trees lie; the task is untracked")
    var sourceSetNames: Map<String, Set<String>> = emptyMap()

    /** What `looseSourcesUnread` is judged by, for a run or a query's variant with it on. */
    @get:Internal("only names where source trees and scripts lie; the task is untracked")
    abstract val looseSources: Property<LooseSources>

    /** Whether `-Pyoriwake.trustedMaps` was passed, which makes the run check the map's provenance. */
    @get:Input
    @get:Optional
    abstract val checksProvenance: Property<Boolean>

    /** The digest that list names for this map; unset when it names none. */
    @get:Input
    @get:Optional
    abstract val listedDigest: Property<String>

    /** The build's own output directories, which the working-tree drift leaves out. */
    @get:Input
    @get:Optional
    abstract val excluded: ListProperty<String>

    /** The directories whose untracked files are no change. */
    @get:Input
    @get:Optional
    abstract val buildOutput: ListProperty<String>

    /** Whether the test task is plain JUnit 4 with `narrowPlainRunners` on, so whole classes may be left out. */
    @get:Input
    abstract val narrowsPlainJUnit4: Property<Boolean>

    /** Whether the test task runs plain JUnit 4, read when the entry is stored. */
    @get:Internal("a fact of the test task; the task is untracked")
    abstract val plainJUnit4: Property<Boolean>

    /** Whether the test task runs on the JUnit Platform, read when the entry is stored. */
    @get:Internal("a fact of the test task; the task is untracked")
    abstract val onPlatform: Property<Boolean>

    @get:Internal("where git runs, not a set of files this task reads")
    lateinit var rootDir: File

    /**
     * How the test task starts its JVM, read as the configuration cache stores its entry, but for the
     * environment's values: those are read as this task runs, so a reused entry answers for today's.
     */
    @get:Internal("compared with the map's fingerprint, which Gradle cannot fingerprint")
    abstract val start: Property<StoredStart>

    @get:Internal("the build's environmentInclude, systemPropertyIgnore and secretNames, and the paths they normalize")
    var environment: EnvironmentFingerprint.Rules? = null

    @get:Internal("read through the map's own reader, which knows which of its files matter")
    lateinit var mapDir: File

    @get:Internal("only names where a forcing path lies; the task is untracked")
    var sourceDirs: List<String> = emptyList()

    /** Absent for a declined task, which writes nothing. */
    @get:OutputFile
    @get:Optional
    abstract val explanation: RegularFileProperty

    // Internal, not an input: the task is untracked. It depends on what builds the classpath, see
    // register.
    @get:Internal("the classpath this task reads, built by the tasks it depends on")
    var facts: ClasspathFacts? = null

    /** Where the `main` source set's classes are compiled: the test classpath may hold them as a jar. Null without that source set. */
    @get:Internal("read only to name the classes of this project; the classpath's tasks build them")
    var mainOutputs: org.gradle.api.file.FileCollection? = null

    /** What a dependency bump is judged against, as the run judges it; null for a declined task. */
    @get:Internal("read from the test task and the project's classpaths; the task is untracked")
    var dependencies: DependencyFacts? = null

    /** The parts of [DependencyRule.Context] the run takes from its build, held as configuration-cache-safe values. */
    class DependencyFacts(
        val identities: org.gradle.api.provider.Provider<Map<File, String>>,
        val configurations: org.gradle.api.provider.Provider<Set<String>>,
        val jvmArguments: org.gradle.api.provider.Provider<List<String>>,
        /** Whether Gradle puts the tests on the module path when their classes declare a module. */
        val infersModulePath: org.gradle.api.provider.Provider<Boolean>,
        /** Whether an action no record shows may hand the test JVM a module path, as its own options may. */
        val untrustedAction: org.gradle.api.provider.Provider<Boolean>,
        /** Whether `narrowDependencies` is set. */
        val narrowDependencies: Boolean = true,
        /**
         * What the test task runs its tests with but for its files and variables, what the tasks it depends on write,
         * and its first action no record shows, read as the entry is stored.
         */
        val testInputs: org.gradle.api.provider.Provider<Triple<TestInputs.View, Set<File>, String>>? = null,
    )

    /** The test task's input files beyond its classpath, as the run lists them; every one of [changed] when they are not known. */
    private fun taskInputsOf(changed: List<String>): List<String> {
        val inputs = earlyFiles(testInputs ?: return emptyList(), now = true)
        val owned = testOwned?.let { earlyFiles(it, now = true) }
        return if (inputs == null || owned == null) changed else extraTaskInputs(rootDir, inputs.files, owned.files)
    }

    /** Each glob the build declares every test of this task depends on: resolved, and as written. */
    @get:Internal("matched against the change set in the action; the task is untracked")
    var declared: List<Pair<String, String>> = emptyList()

    /**
     * Each entry scoped to tests: its glob resolved, and the entry as written (`glob{pattern,...}`).
     * Judged when the tests run, so only reported, and checked for a glob that matches no file.
     */
    @get:Internal("reported only; the task is untracked")
    var scopedDeclared: List<Pair<String, String>> = emptyList()

    /** The test task's project directory relative to the root, `""` for the root project: what its tags resolve against. */
    @get:Internal("resolves the last test run's depends-on tags; the task is untracked")
    var projectDir: String = ""

    /**
     * Set on a `yoriwakeQuery<Task>` task: it answers which tests the run would run into `query.json`
     * instead of writing `explain.json`, over the change plus what [query] adds. Null for an explanation.
     */
    @get:Internal("the query's own request, read from the project's yoriwakeQuery task; the task is untracked")
    var query: QueryOptions? = null

    /** What a `yoriwakeQuery<Task>` was asked, read from the project's `yoriwakeQuery` options. */
    class QueryOptions(
        val files: org.gradle.api.provider.Provider<List<String>>,
        val classes: org.gradle.api.provider.Provider<List<String>>,
        val patch: org.gradle.api.provider.Provider<String>,
        val outputDir: org.gradle.api.provider.Provider<String>,
        val limit: org.gradle.api.provider.Provider<Int>,
        /** `--variants`: the settings to decide besides the build's own, as [QueryReport.Variant.parse] reads them. */
        val variants: org.gradle.api.provider.Provider<String>,
        /** The build's `alwaysRun` patterns, which the run hands its test JVM. */
        val alwaysRun: List<String>,
        val classGranularity: Boolean,
        /** `--html`: whether the answer is asked for as a page too, and who holds its part of one. */
        val html: org.gradle.api.provider.Provider<Boolean>,
        val sections: org.gradle.api.provider.Provider<QuerySections>,
        /** Whether the project lists the answer on the console: then this task prints none, and writes one only into a directory it is given. */
        val listed: Boolean,
    )

    /**
     * What the test task's in-JVM parallelism is read from besides its classpath: its system
     * properties, JVM arguments and TestNG options. The classpath's `junit-platform.properties` is read
     * in the action, as the run reads it, once the test resources are processed.
     */
    @get:Internal("facts of the test task; the task is untracked")
    abstract val parallelProperties: org.gradle.api.provider.MapProperty<String, String>

    @get:Internal("a fact of the test task; the task is untracked")
    abstract val parallelJvmArgs: org.gradle.api.provider.ListProperty<String>

    @get:Internal("a fact of the test task; the task is untracked")
    abstract val testngParallel: Property<String>

    @get:Internal("a fact of the test task; the task is untracked")
    abstract val testngThreadCount: Property<Int>

    @get:Internal("a fact of the test task; the task is untracked")
    abstract val keepsParallelism: Property<Boolean>

    /** Set when the plugin declined the `Test` task, which leaves nothing to explain. */
    @get:Internal("the decline's sentence, printed as is")
    var declined: String? = null

    /** Why this task could not read how the tests start, in the words it prints ([UnstorableValues]); absent where it could. */
    @get:Internal("a fact of the test task; the task is untracked")
    abstract val unread: Property<String>

    /** The decline's kind token, printed beside [declined]. */
    @get:Internal("the decline's token, printed as is")
    var declinedKind: String? = null

    /** Why the scheduled full run is due, as the run decides it; null with no limit set. */
    private fun scheduled(): String? {
        val builds = values[SettingsCatalog.fullRunEveryBuilds]
        val days = values[SettingsCatalog.fullRunEveryDays]
        if (builds == null && days == null) return null
        return Schedule.dueIn(mapDir, builds, days)
    }

    @TaskAction
    fun explain() {
        requireUsableKey()
        val options = query ?: return answer()
        requestedVariants = options.variants.orNull?.let {
            try {
                QueryReport.Variant.parse(it)
            } catch (e: IllegalArgumentException) {
                throw org.gradle.api.InvalidUserDataException("[yoriwake] --variants: ${e.message}")
            }
        }
        // Whatever fails, the answer says every test runs: never an empty list that reads as none.
        try {
            asked = QueryInputs.resolve(
                rootDir, sourceDirs, options.files.getOrElse(emptyList()), options.classes.getOrElse(emptyList()),
                options.patch.orNull?.let { File(it).readText() }, ChangeDetection.directRunner(rootDir),
            )
            answer()
        } catch (failure: Exception) {
            variants = null
            answerEverything(values[SettingsCatalog.base], null, "the query failed, so every test is assumed to run: $failure", null)
        }
    }

    /** What a query was asked beyond the pending change, resolved once; null for an explanation. */
    private var asked: QueryInputs.Resolved? = null

    /** The variants a query was asked to decide besides its own answer; null when none. */
    private var requestedVariants: List<QueryReport.Variant>? = null

    /** Each requested variant's decision, once decided. */
    private var variants: Map<String, QueryReport.VariantAnswer>? = null

    /**
     * Whether a selecting run of this task runs every test because it is off the JUnit Platform:
     * only the Platform's filter deselects, and plain JUnit 4 only with `narrowPlainRunners`.
     */
    private fun offPlatformRunsEverything(narrowPlainRunners: Boolean): Boolean =
        !onPlatform.getOrElse(true) &&
            !(plainJUnit4.getOrElse(false) && (narrowPlainRunners || narrowsPlainJUnit4.getOrElse(false)))

    /** The refusal a run's test JVM makes under `nestedLauncherStrict`, told here from the same configuration; null for none. */
    private fun withoutListener(testRuntimeFiles: Collection<File>): Pair<String, String>? {
        if (!values[SettingsCatalog.nestedLauncherStrict] || plainJUnit4.getOrElse(false)) return null
        val start = start.orNull ?: return null
        val source = DeactivatedListener.source(parallelProperties.getOrElse(emptyMap()), start.options(), testRuntimeFiles) ?: return null
        return RefusalKind.LISTENERS_DEACTIVATED.token to DeactivatedListener.reason(source)
    }

    private fun offPlatformReason() =
        "${taskPath.get()} does not run on the JUnit Platform, so a selecting run runs every test" +
            (if (plainJUnit4.getOrElse(false)) " unless narrowPlainRunners is on" else "")

    private fun answer() {
        val taskPath = taskPath.get()
        declined?.let { detail ->
            if (query != null) {
                answerEverything(null, null, "the plugin declined $taskPath, $declinedKind: $detail", declinedKind, selectable = false)
                return
            }
            logger.lifecycle(
                "[yoriwake] $taskPath declined, $declinedKind: $detail. Nothing is captured or selected " +
                    "for this task, so " +
                    "there is no selection to explain."
            )
            return
        }
        unread.orNull?.let { reason ->
            if (query != null) {
                answerEverything(values[SettingsCatalog.base], null, "not known which tests would run: $reason", null)
                return
            }
            // An earlier answer is not this one's.
            explanation.orNull?.asFile?.delete()
            logger.lifecycle("[yoriwake] $taskPath: no explanation: $reason")
            return
        }
        // Before anything else, as the run declines before anything else.
        DevelocityDetection.decode(develocity.orNull)?.let { (kind, reason) ->
            logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
            unanswered(
                values[SettingsCatalog.base] ?: "",
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                reason,
                refusalKind = kind.token,
            )
            return
        }
        // Declined next, as the run declines before any selection action.
        namedTestsKind.orNull?.let { kind ->
            val reason = namedTestsReason.get()
            logger.lifecycle("[yoriwake] $taskPath would run every test the filter matches: $reason")
            unanswered(
                values[SettingsCatalog.base] ?: "",
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                reason,
                refusalKind = kind,
            )
            return
        }
        // The run's own last refusals, taken in its test task's first actions from what the task
        // settled at configuration, after every other: they stand over any reason found below.
        val testRuntimeFiles = facts!!.classpath.files
        if (testRuntimeFiles.none(::isAgentJar)) {
            val reason = "the agent is not on the test runtime classpath, so nothing is selected or captured"
            logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
            unanswered(values[SettingsCatalog.base] ?: "", io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED, reason, selectable = false)
            return
        }
        ParallelismDetector.detect(
            systemProperties = parallelProperties.getOrElse(emptyMap()),
            jvmArgs = parallelJvmArgs.getOrElse(emptyList()),
            testRuntimeFiles = testRuntimeFiles,
            testngParallel = testngParallel.orNull,
            testngThreadCount = testngThreadCount.orNull,
        )?.takeUnless { keepsParallelism.getOrElse(false) }?.let { source ->
            val reason = "in-JVM parallel execution is enabled via $source, so nothing is captured or selected here"
            logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
            unanswered(values[SettingsCatalog.base] ?: "", io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED, reason, RefusalKind.IN_JVM_PARALLELISM.token, selectable = false)
            return
        }
        val facts = facts!!
        val explicitBase = values[SettingsCatalog.base]
        val excluded = excluded.get()
        // Asked in the action, so builds that never run this task pay no git calls.
        val git = ChangeDetection.directRunner(rootDir)
        // Through the same fallback the real run uses.
        val resolvedBase = explicitBase?.let { ChangeDetection.Base(it, Settings.BASE) }
            ?: ChangeDetection.defaultBase(git)
            ?: noBaseFound()
        // Widened to the map's age through the rule the run applies, or this would report
        // a narrower change set than the run executes.
        val age = widenToMapAge(
            resolvedBase, readCaptureStamp(mapDir),
            mapPresent(mapDir),
            droppedInclude(mapDir),
        ) { a, b ->
            if (a.startsWith("-") || b.startsWith("-")) null
            else git.run(listOf("merge-base", "--end-of-options", a, b))
                ?.firstOrNull()?.takeIf(String::isNotBlank)
        }
        val drift = if (age is MapAge.Known) WorkingTree.drift(rootDir, mapDir, excluded) else null
        val unknown = (drift as? WorkingTree.Drift.Unknown)?.let { MapAge.Unknown(it.kind, it.reason) }
            ?: age as? MapAge.Unknown
        // As the run checks them, before the map's age refuses: a full run asked for, a listed
        // branch, then a commit asking for one, read over the range the run would select over.
        val (declines, notes, branch) = RunPlan.declines(
            values[SettingsCatalog.fullRun],
            values[SettingsCatalog.fullRunBranches],
            { ChangeDetection.checkedOut { ChangeDetection.rawGit(rootDir, it) } },
            unknown ?: age,
            { since -> ChangeDetection.scanCommitMessages({ ChangeDetection.rawGit(rootDir, it) }, since) },
            { scheduled() },
            fullRunFlag = "-P${Settings.FULL_RUN}",
        )
        notes.forEach { logger.lifecycle("[yoriwake] $taskPath: $it") }
        if (declines.isEmpty() && (values[SettingsCatalog.fullRunEveryBuilds] != null || values[SettingsCatalog.fullRunEveryDays] != null)) {
            Schedule.untilDue(
                Schedule.read(File(mapDir, Schedule.COUNT_FILE)), Schedule.read(File(mapDir, Schedule.TIME_FILE)),
                values[SettingsCatalog.fullRunEveryBuilds], values[SettingsCatalog.fullRunEveryDays],
            )?.let { logger.lifecycle("[yoriwake] $taskPath: $it") }
        }
        declines.firstOrNull()?.let { decline ->
            logger.lifecycle("[yoriwake] $taskPath would run everything: ${decline.reason}")
            unanswered(
                resolvedBase.ref,
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                decline.reason,
                refusalKind = decline.kind.token,
                branch = branch,
            )
            return
        }
        // Settled as the run settles it: the map's age, git's change set, then its size.
        val settled = SelectionSetup.settle(
            RunPlan.Widening(unknown ?: age, drift, resolvedBase),
            { ChangeDetection.changedPaths(git, rootDir, it, buildOutput.get()) },
            values[SettingsCatalog.largeChangeThreshold],
        ) { against, changed ->
            val ignore = ignoreDeclaration(changed) {
                ChangeDetection.outsideRoot(git, rootDir, against)?.toSet() ?: changed.toSet()
            }
            LargeChange.counted(changed, ignore, values[SettingsCatalog.notReadByTests])
        }
        val known = (age as? MapAge.Known)?.base
        // Printed first, because when it fires it explains every line below it.
        if (unknown == null && known != null) logger.lifecycle("[yoriwake] $taskPath: base ${known.ref} (${known.origin})")
        val selected = when (settled) {
            is SelectionSetup.Outcome.RunEverything -> {
                logger.lifecycle("[yoriwake] $taskPath would run everything: ${settled.reason}")
                unanswered(
                    if (unknown != null || known == null) resolvedBase.ref else known.ref,
                    io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                    settled.reason,
                    refusalKind = settled.kind.token,
                    branch = branch,
                )
                return
            }
            is SelectionSetup.Outcome.NoChangeSet -> {
                logger.lifecycle("[yoriwake] $taskPath: git could not report changes against ${settled.against}")
                // Recorded, not just printed, so a reader collating these files sees it.
                unanswered(
                    settled.against,
                    // The same finer token the run channel carries for this cause.
                    io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                    "git could not report changes against ${settled.against}, so there is no change set",
                    refusalKind = RefusalKind.NO_CHANGE_SET.token,
                    branch = branch,
                )
                return
            }
            is SelectionSetup.Outcome.Select -> settled
        }
        val base = selected.widened.ref
        val baseOrigin = selected.widened.origin
        val stamp = selected.stamp
        val gitPaths = selected.paths
        // As the run takes them: the paths only the drift since the capture names.
        val driftOnly = selected.moved
        // What a query adds joins the change; it never replaces it.
        val paths = asked?.let { (gitPaths + it.paths).distinct() } ?: gitPaths
        // Asked for and not edited yet: no byte rule may judge them unchanged.
        val unedited = asked?.paths.orEmpty().filterNot(gitPaths.toSet()::contains).toSet()
        asked = asked?.let { QueryInputs.Resolved(it.paths, it.inputs.withUnedited(unedited)) }
        // Checked by the run before anything narrows, so it explains every line below it.
        if (checksProvenance.getOrElse(false)) {
            MapProvenance.verify(mapDir, listedDigest.orNull).refusal?.let { (kind, reason) ->
                logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
                unanswered(
                    base,
                    io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                    reason,
                    refusalKind = kind.token,
                    branch = branch,
                )
                return
            }
        }
        val strictStart = StrictStart.of(values)
        // The run takes it last, over a refusal for the map's environment. What a `doFirst` adds is the run's to find.
        start.orNull?.refusal(strictStart) { testRuntimeFiles }?.let { (kind, reason) ->
            logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
            unanswered(
                base,
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                reason,
                refusalKind = kind.token,
                branch = branch,
            )
            return
        }
        // As the run checks it, before it selects.
        environment?.let { rules ->
            val (kind, reason) = environmentRefusal(checkEnvironment(mapDir, start.get().view(strictStart) { testRuntimeFiles }, rules).verdict) ?: run {
                if (mapPresent(mapDir)) {
                    EnvironmentFingerprint.uncomparedReads(mapDir, rules).forEach { logger.lifecycle("[yoriwake] $taskPath: $it") }
                }
                return@let
            }
            logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
            unanswered(
                base,
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                reason,
                refusalKind = kind.token,
                branch = branch,
            )
            return
        }
        withoutListener(testRuntimeFiles)?.let { (kind, reason) ->
            logger.lifecycle("[yoriwake] $taskPath would run everything: $reason")
            unanswered(
                base,
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                reason,
                refusalKind = kind,
                branch = branch,
            )
            return
        }
        val map = io.github.zeuspizza.yoriwake.agent.select.MapReader.read(mapDir, unionFilter.orNull)
        if (!map.isUsable) {
            logger.lifecycle("[yoriwake] $taskPath would run everything: ${map.unusableReason()}")
            if (io.github.zeuspizza.yoriwake.agent.select.MapReader.noMap(mapDir)) WorktreeMaps.hint(rootDir, mapDir, FetchMapTask.COMMAND)?.let { logger.lifecycle("[yoriwake] $taskPath: $it") }
            unanswered(
                base,
                io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.MAP_UNUSABLE,
                map.unusableReason(),
                branch = branch,
            )
            return
        }
        val mode = CoverageDecoder.captureMode(mapDir)
        val recorded = when (mode) {
            AgentContract.MODE_ISOLATED -> "with a fresh test JVM per test class"
            AgentContract.MODE_SHARED -> "in shared test JVMs"
            else -> "partly with a fresh test JVM per test class and partly in shared test JVMs"
        }
        logger.lifecycle("[yoriwake] $taskPath: the map was recorded $recorded ($mode)")
        if (mode != AgentContract.MODE_SHARED) {
            IsolatedPick.Stamp.read(File(mapDir, IsolatedPick.STAMP_FILE))?.takeIf { it.classes.isNotEmpty() }?.let {
                logger.lifecycle("[yoriwake] $taskPath: ${IsolatedPick.explain(it)}")
            }
        }
        // As the run applies it, with the same diffs to place paths outside the root.
        val outsideRoot by lazy {
            val outside = listOfNotNull(base, stamp).map { ChangeDetection.outsideRoot(git, rootDir, it) }
            if (null in outside) paths.toSet() else outside.flatMap { it.orEmpty() }.toSet()
        }
        val ignore = ignoreDeclaration(paths) { outsideRoot }
        val strictness = Strictness.of(values[SettingsCatalog.mode])
        // The selecting run's own step, on a copy: it writes the change set and the capture markers
        // beside the map it reads, and this task must leave the map as it was. A query's variants
        // each take the step again on a copy of their own, with their flags.
        fun selectingStep(
            copy: File,
            properties: Properties,
            strictness: Strictness,
            narrowDependencies: Boolean,
            narrowLineOnly: Boolean,
            host: ExplainingHost,
            declaration: PathIgnore.Declaration? = ignore,
        ): SelectingStep.Worked {
            copyMap(mapDir, copy)
            properties.setProperty(AgentContract.CHANGE_SET_FILE_PROPERTY, ChangeSetFile.of(copy).absolutePath)
            properties.setProperty(AgentContract.MODE_PROPERTY, strictness.token())
            val dependencyContext = dependencies?.let { held ->
                DependencyRule.Context(
                    git = git,
                    raw = { ChangeDetection.rawGit(rootDir, it) },
                    current = {
                        ClasspathRecord.of(facts.classpath.files, held.identities.get(), facts.buildDirs.values, rootDir, facts.dependencyHomes)
                    },
                    jvmArguments = { held.jvmArguments.get() },
                    modulePath = { modulePathOf(start.get().asksModulePath(held.untrustedAction.get()), held.infersModulePath.get(), facts.testOutputs.files) },
                    configurations = { held.configurations.get() },
                    ownBuildFile = ownBuildFile(facts),
                    moduleProperties = moduleProperties(facts.moduleDirs.keys),
                    buildDirs = facts.buildDirs.values.map(::File),
                    narrowDependencies = narrowDependencies,
                    effect = {
                        val read = held.testInputs?.orNull
                        val rules = environment
                        if (read == null || rules == null) DependencyRule.Effect.Unrecorded("what the test task runs its tests with could not be read")
                        else {
                            val (settings, written, untrusted) = read
                            // This task waits for the test task's classpath, not for its other inputs.
                            val inputs = testInputs?.let { earlyFiles(it, now = true) }
                            val owned = testOwned?.let { earlyFiles(it, now = true) }
                            if (untrusted.isEmpty() && (inputs == null || owned == null || !owned.projects.containsAll(inputs.projects))) {
                                DependencyRule.Effect.Unrecorded("the test task has an input that is known only once the tasks it depends on ran")
                            } else {
                                val view = testInputsView(settings.withVariables(start.get().environment()), rootDir, written, inputs?.files.orEmpty(), owned?.files.orEmpty())
                                DependencyRule.effectOf(untrusted.ifEmpty { null }, TestInputs.check(copy, view, rules))
                            }
                        }
                    },
                )
            }
            return SelectingStep.run(
                SelectingStep.Inputs(
                    copy, rootDir, paths, base, baseOrigin, sourceDirs, facts,
                    values[SettingsCatalog.notReadByTests], declaration, declared, observing = false,
                    protections = {
                        PathIgnore.Declaration(emptyList(), rootDir, sourceDirs, buildLogicDirs, emptySet(), moduleDirs = moduleDirs)
                    },
                    text = TrackedText(rootDir, byBytes = values[SettingsCatalog.lineEndingsStrict]),
                    dependencies = dependencyContext,
                    narrowLineOnlyChanges = narrowLineOnly,
                    editedTestClassStrict = values[SettingsCatalog.editedTestClassStrict],
                    otherModulesStrict = values[SettingsCatalog.otherModulesStrict],
                    loadedClassesStrict = values[SettingsCatalog.loadedClassesStrict],
                    ideStateStrict = values[SettingsCatalog.ideStateStrict],
                    buildOutputStrict = values[SettingsCatalog.buildOutputStrict],
                    taskInputs = { taskInputsOf(paths) },
                    testJvmArgs = { start.orNull?.settings?.jvmArgs.orEmpty() },
                    stamp = stamp,
                    moved = driftOnly,
                    unionFilter = unionFilter.orNull,
                    stampedFiles = values[SettingsCatalog.stampedFiles],
                    normalization = RuntimeNormalization(
                        normalizedResources.getOrElse(emptyList()), normalizedAttributes.getOrElse(emptyList()),
                    ).takeUnless { it.resources.isEmpty() && it.attributes.isEmpty() }?.filters(),
                    stampedConstants = values[SettingsCatalog.stampedConstants],
                    asked = unedited,
                ),
                host,
            )
        }
        val copy = Files.createTempDirectory("yoriwake-explain").toFile()
        try {
            val properties = Properties()
            val step = selectingStep(
                copy, properties, strictness, dependencies?.narrowDependencies ?: false, values[SettingsCatalog.narrowLineOnlyChanges],
                ExplainingHost(taskPath, properties) { logger.lifecycle(it) },
            )
            // What a query says of each changed class: of a run that runs everything too, as that is when it is asked why.
            // It decides only where nothing has: a decision reads the whole map.
            fun changedCode(decided: Pair<io.github.zeuspizza.yoriwake.agent.select.Selector.Decision, QueryAnswer>? = null, runsEverything: Boolean = false): List<ChangedCode.Entry>? {
                val (decision, answer) = decided ?: runCatching {
                    val inputs = FilterRule.resolveInputs { properties.getProperty(it) }
                    val decision = FilterRule.decisionFrom(inputs, copy, null)
                    decision to QueryAnswer.of(inputs, decision, map.entries().map { it.testId() })
                }.getOrNull() ?: return null
                return ChangedCode.judge(
                    taskPath, mapDir, facts, step, decision, answer, ChangedCode.modules(facts),
                    { commit -> ChangeDetection.changedPaths(git, rootDir, commit, buildOutput.get()) }, runsEverything,
                )
            }
            // A query's variants: each the build's own settings with its flags on, decided as a run
            // with those flags would decide it, from the same map and change set. Before the run's
            // own refusals below, since a variant's flags can lift one (a bump narrowDependencies
            // accepts).
            val ids by lazy { map.entries().map { it.testId() } }
            val testClasses by lazy { io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan.testClasses(facts.testOutputs.files) }
            variants = requestedVariants?.associate { variant ->
                val variantCopy = Files.createTempDirectory("yoriwake-variant").toFile()
                try {
                    val variantProperties = Properties()
                    val variantStep = selectingStep(
                        variantCopy, variantProperties,
                        if (variant.optimistic) Strictness.OPTIMISTIC else strictness,
                        variant.narrowDependencies || dependencies?.narrowDependencies == true,
                        variant.narrowLineOnlyChanges || values[SettingsCatalog.narrowLineOnlyChanges],
                        ExplainingHost(taskPath, variantProperties) {},
                        // The variant's own pathIgnore: its values in place of the build's.
                        if (!variant.setsPathIgnore) ignore else ignoreDeclaration(paths, variant.values(values)) { outsideRoot },
                    )
                    val variantRefused = variantProperties.getProperty(AgentContract.REFUSED_PROPERTY)
                    variant.name to if (variantRefused != null && !variantStep.widening.forces) {
                        QueryReport.VariantAnswer.everything(
                            io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED.token(),
                            variantRefused,
                            ids.size,
                        )
                    } else {
                        // In the order the answer above takes them: the decision, then the pins.
                        val variantDecision = FilterRule.decisionFrom(
                            FilterRule.resolveInputs { variantProperties.getProperty(it) }, variantCopy, null,
                        )
                        query!!.alwaysRun.takeIf { it.isNotEmpty() }?.let {
                            variantProperties.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, it.joinToString(","))
                        }
                        val variantInputs = FilterRule.resolveInputs { variantProperties.getProperty(it) }
                        if (offPlatformRunsEverything(variant.narrowPlainRunners)) {
                            QueryReport.VariantAnswer.everything(null, offPlatformReason(), ids.size)
                        } else {
                            QueryReport.VariantAnswer.of(
                                QueryAnswer.of(variantInputs, variantDecision, ids), variantStep.scoped, testClasses,
                                wholeClasses = plainJUnit4.getOrElse(false), mapIds = ids,
                            )
                        }
                    }
                } finally {
                    variantCopy.deleteRecursively()
                }
            }
            val scoped = step.scoped
            val widening = step.widening
            // A refusal of the inline widening keeps the full explanation, with what the scan found;
            // any other refusal of the run is its reason and kind alone.
            val refused = properties.getProperty(AgentContract.REFUSED_PROPERTY)
            if (refused != null && !widening.forces) {
                logger.lifecycle("[yoriwake] $taskPath would run everything: $refused")
                unanswered(
                    base,
                    io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind.DAEMON_REFUSED,
                    refused, refusalKind = properties.getProperty(AgentContract.REFUSED_KIND_PROPERTY), branch = branch,
                    changedCode = if (query == null) null else changedCode(),
                )
                return
            }
            // Named in the refusals so it prints and serialises beside every other reason.
            val established = if (widening.forces) {
                step.established.copy(refusals = step.established.refusals + (INLINE_REFUSAL_KEY to widening.refusal.orEmpty()))
            } else {
                step.established
            }
            val provable = established.provable + established.testClasses
            // The test JVM's own decision, from what the step handed it. Not its Java version: this
            // JVM is the build's, not the test task's.
            val decision = FilterRule.decisionFrom(FilterRule.resolveInputs { properties.getProperty(it) }, copy, null)
            val safe = decision.safe()
            val loosened = if (safe == null) emptyList() else loosenedTests(map, safe, decision, decision.rules())
            logger.lifecycle(
                "[yoriwake] $taskPath vs $base: ${scoped.change.classPrefixes.size} changed classes, " +
                    "${scoped.change.unmappablePaths.size} paths coverage cannot see, " +
                    "${scoped.dropped} off this task's classpath, " +
                    "${scoped.ideState} an IDE's state, ${scoped.notReadByTests} notReadByTests lists, " +
                    "${provable.size} the daemon could vouch for as untested " +
                    "(${established.testClasses.size} of them this task's own test classes, " +
                    "from ${facts.testOutputs.files.count { it.isDirectory }} test output dirs)"
            )
            // As the run applies it: optimistic mode never captures.
            val capture = if (strictness == Strictness.SAFE) step.capture else step.capture.copy(
                capture = false,
                reason = "optimistic mode never captures, so nothing is instrumented and the map is left exactly as it was.",
            )
            // The last run's, since only a test JVM can see it: the next recording run meets it again.
            val unconfirmed = Audit.TaskFacts.read(mapDir).parallelismUnconfirmed?.also {
                logger.lifecycle("[yoriwake] $taskPath: the last run captured nothing: its test JVM found that $it")
            }
            query?.let { options ->
                options.alwaysRun.takeIf { it.isNotEmpty() }?.let { properties.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, it.joinToString(",")) }
                val inputs = FilterRule.resolveInputs { properties.getProperty(it) }
                if (offPlatformRunsEverything(false)) {
                    answerEverything(base, null, offPlatformReason(), null, changedCode = changedCode(runsEverything = true))
                    return
                }
                val answer = QueryAnswer.of(inputs, decision, ids)
                answerDecided(options, base, stamp, strictness, scoped, answer, ids, changedCode(decision to answer)) { QueryHtml.changed(scoped, established, widening, decision, answer) }
                return
            }
            // Tags only a test JVM sees, so the last test run's; entries as the build declares them now.
            val unmatched = UnmatchedDeclarations.explain(
                taskPath, declared + scopedDeclared, mapDir, projectDir, { ChangeDetection.rawGit(rootDir, it) },
                logger::warn, logger::lifecycle, buildOutput.get(),
            )
            writeExplanation(
                mapDir, taskPath, base, scoped, established, decision, widening, capture, step.forcing, branch,
                PathIgnoreReport.evidence(scoped.ignore, mapDir, scoped.letterCase),
                unconfirmed,
                mode = strictness.token(),
                loosened = loosened,
                reachedBy = reachedByTests(map, decision),
                unmatchedEntries = unmatched.entries,
                unmatchedTags = unmatched.tags,
            )
            if (decision.isFullRun) {
                logger.lifecycle(
                    "[yoriwake] $taskPath would run everything: ${decision.fullRunReason()}"
                )
                // Naming why each class could not be vouched for is the point of this task.
                established.refusals.entries.sortedBy { it.key }.take(REPORTED_REFUSALS)
                    .forEach { (prefix, reason) ->
                        logger.lifecycle("[yoriwake]     $prefix: $reason")
                    }
            } else if (offPlatformRunsEverything(false)) {
                logger.lifecycle("[yoriwake] $taskPath would run everything: ${offPlatformReason()}")
            } else {
                val known = decision.knownTests()
                val selected = decision.selectedCount()
                logger.lifecycle(
                    "[yoriwake] $taskPath would run $selected of $known known tests " +
                        selectionShare(selected, known)
                )
                if (strictness != Strictness.SAFE) {
                    logger.lifecycle(
                        "[yoriwake] $taskPath in optimistic mode leaves out ${loosened.size} tests the safe rule runs " +
                            "(pins, declared dependencies and whole-class runners are judged when the tests run)" +
                            loosened.take(REPORTED_REFUSALS).joinToString("") { (test, rules) -> "\n[yoriwake]     $test ($rules)" } +
                            (if (loosened.size > REPORTED_REFUSALS) "\n[yoriwake]     and ${loosened.size - REPORTED_REFUSALS} more" else "")
                    )
                }
                if (narrowsPlainJUnit4.getOrElse(false)) {
                    val (leftOut, classes) = plainClassesLeftOut(map, decision)
                    val named = leftOut.sorted()
                    logger.lifecycle(
                        "[yoriwake] $taskPath runs plain JUnit 4, which leaves out whole classes: " +
                            "${leftOut.size} of $classes known classes" +
                            named.take(REPORTED_REFUSALS).joinToString("") { "\n[yoriwake]     $it" } +
                            (if (named.size > REPORTED_REFUSALS) "\n[yoriwake]     and ${named.size - REPORTED_REFUSALS} more" else "") +
                            "\n[yoriwake]   Every test of a class kept runs, so the run runs more than the count above; " +
                            "runners, new tests and pins are judged when the tests run, so it may keep more classes too."
                    )
                } else if (strictness == Strictness.SAFE) {
                    SharedJvmAdvice.line(taskPath, SharedJvmAdvice.countsOf(decision, testIdsOf(map)), copy, Doctor.Host.GRADLE, wouldRun = true)
                        ?.takeIf { advised.get().first() }?.let(logger::lifecycle)
                }
            }
        } finally {
            copy.deleteRecursively()
        }
    }

    /** Where every unanswered outcome goes: `explain.json`, or a query's full-run answer. */
    private fun unanswered(
        base: String,
        kind: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind,
        reason: String,
        refusalKind: String? = null,
        branch: String? = null,
        selectable: Boolean = true,
        changedCode: List<ChangedCode.Entry>? = null,
    ) {
        if (query == null) writeUnanswered(mapDir, taskPath.get(), base, kind, reason, refusalKind, branch)
        else answerEverything(base, kind, reason, refusalKind, selectable, changedCode)
    }

    private fun runCommand(): String =
        SelectingCommand.of(taskPath.get(), onDemand.getOrElse(false), values[SettingsCatalog.base])

    private fun answerEverything(
        base: String?,
        kind: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.FullRunKind?,
        reason: String,
        refusalKind: String?,
        selectable: Boolean = true,
        changedCode: List<ChangedCode.Entry>? = null,
    ) = writeQuery(
        QueryReport.Answer(
            task = taskPath.get(), pluginVersion = McpJar.bundledVersion(), runCommand = runCommand(),
            base = base?.ifEmpty { null }, selectable = selectable, fullRun = true, fullRunKind = kind?.token(),
            refusalKind = refusalKind, reason = reason, inputs = asked?.inputs ?: QueryReport.Inputs(),
            // Whatever made this answer everything makes every variant's too, unless each was decided.
            variants = variants ?: requestedVariants?.associate { it.name to QueryReport.VariantAnswer.everything(kind?.token(), reason) },
            mapCommit = if (changedCode == null) null else readCaptureStamp(mapDir),
            // A task without a test executes nothing, whatever settled its answer.
            changedCode = changedCode ?: facts?.takeIf { Audit.TaskFacts.noTestClasses(it.testOutputs.files) }?.let { emptyList() },
        )
    )

    private fun answerDecided(
        options: QueryOptions,
        base: String,
        mapCommit: String?,
        strictness: Strictness,
        scoped: io.github.zeuspizza.yoriwake.gradle.change.ScopedChange,
        answer: QueryAnswer,
        /** Every id of the map. */
        ids: List<String>,
        changedCode: List<ChangedCode.Entry>?,
        /** What the page says of each changed class; asked only where there is one. */
        classes: () -> List<QueryHtml.ChangedClass>,
    ) {
        val common = QueryReport.Answer(
            task = taskPath.get(), pluginVersion = McpJar.bundledVersion(), runCommand = runCommand(),
            base = base, mapCommit = mapCommit, mode = strictness.token(),
            fullRun = answer.fullRun, fullRunKind = answer.fullRunKind, refusalKind = answer.refusalKind, reason = answer.reason,
            inputs = asked?.inputs ?: QueryReport.Inputs(),
            variants = variants,
            changedClasses = scoped.change.classPrefixes.size,
            unmappablePathsSample = scoped.change.unmappablePaths.sorted(),
            known = answer.known,
            narrowings = SettingsCatalog.narrowings(strictness.token(), values[SettingsCatalog.narrowLineOnlyChanges]),
            changedCode = changedCode,
        )
        val facts = facts!!
        writeQuery(
            QueryReport.decided(
                common, answer, scoped, facts.testOutputs.files, facts.classpath.files, ::isAgentJar, options.alwaysRun,
                scopedDependsOn = scopedDeclared.map { it.second },
                platform = onPlatform.getOrElse(true), classGranularity = options.classGranularity, limit = options.limit.orNull,
                mapIds = ids, mainOutputs = mainOutputs?.files,
            ),
            classes,
        )
    }

    private fun writeQuery(answer: QueryReport.Answer, classes: (() -> List<QueryHtml.ChangedClass>)? = null) {
        val outputDir = query?.outputDir?.orNull?.let(::File)
        val file = QueryReport.fileFor(mapDir, outputDir, MapLocation.sanitize(answer.task))
        val listed = query?.takeIf { it.listed }
        listed?.sections?.get()?.leave(answer, namedTestsReason.orNull)
        if (listed == null || outputDir != null) QueryReport.write(file, answer, filter = namedTestsReason.orNull)
        query?.takeIf { it.html.getOrElse(false) }?.let { options ->
            val git = ChangeDetection.directRunner(rootDir)
            // The answer is written: a page that cannot say it must not turn it into a full run.
            runCatching { QueryHtml.section(answer, namedTestsReason.orNull, classes?.invoke()) { ChangeDetection.commitOf(git, it) } }
                .onSuccess { options.sections.get().leave(it) }
                .onFailure { logger.warn("[yoriwake] ${answer.task}: the page cannot show this answer: $it") }
        }
        if (listed == null) logger.lifecycle("[yoriwake] ${answer.task}: ${QueryReport.summary(answer)} ($file)")
    }

    /**
     * The declaration as the run builds it (`pathIgnoreDeclaration`): null when no path in [paths]
     * matches an entry or a default or lies in a project outside its `src`, and
     * `testWrittenPathsUnread` is off; [outsideRoot] only asked otherwise.
     */
    private fun ignoreDeclaration(
        paths: List<String>,
        values: SettingValues = this.values,
        outsideRoot: () -> Set<String>,
    ): PathIgnore.Declaration? {
        val entries = values[SettingsCatalog.pathIgnore]
        val defaults = values[SettingsCatalog.pathIgnoreDefaults]
        val pathIgnoreNodeStrict = values[SettingsCatalog.pathIgnoreNodeStrict]
        val probe = PathIgnore.Declaration(
            entries, rootDir, sourceDirs, buildLogicDirs, emptySet(), if (defaults) PathIgnore.DEFAULTS else emptyList(),
            moduleDirs = moduleDirs,
            includedBuildDirs = includedBuildDirs.takeIf { defaults },
            sourceSetNames = sourceSetNames,
            nodeStrict = pathIgnoreNodeStrict,
            untrackedUnread = values[SettingsCatalog.testWrittenPathsUnread],
        ).withLooseSources(LooseSources.forChange(rootDir, paths) { if (values[SettingsCatalog.looseSourcesUnread]) looseSources.orNull else null })
        if (paths.none { probe.untrackedUnread || probe.matches(it) || probe.mayBeLoose(it) }) return null
        return probe.withOutsideRoot(outsideRoot())
    }

    internal companion object {
        fun nameFor(testName: String) = "yoriwakeExplain${testName.replaceFirstChar(Char::uppercase)}"

        /** The extra property of a query task that names its answer's file; read by `yoriwake-pitest`. */
        const val ANSWER_FILE = "yoriwakeAnswer"

        /** The task that answers a query for [testName]; run through the project's `yoriwakeQuery`. */
        fun queryNameFor(testName: String) = askedNameFor(QueryTask.NAME, testName)

        /** The task that answers for [testName] what the project's task [asker] was asked. */
        fun askedNameFor(asker: String, testName: String) = asker + testName.replaceFirstChar(Char::uppercase)

        /**
         * Registers the task beside [testName]. Configured only when something asks for it, which
         * realises the `Test` task and so runs its wiring first; [outcome] reads what that decided.
         */
        fun register(
            project: Project,
            testName: String,
            settings: Settings,
            values: SettingValues,
            environment: EnvironmentFingerprint.Rules,
            declarations: List<Declarations.Declaration>,
            query: TaskProvider<QueryTask>,
            related: TaskProvider<QueryTask>,
            relatedBase: String,
            outcome: (Test) -> Triple<File, ScopeOutcome, TestPatterns?>,
        ) {
            fun configure(task: ExplainTask) {
                val test = project.tasks.named(testName, Test::class.java).get()
                // Looked up only where JaCoCo's agent argument cannot be read yet.
                val forkOptions = {
                    (project as org.gradle.api.internal.project.ProjectInternal).services
                        .get(org.gradle.process.internal.JavaForkOptionsFactory::class.java)
                }
                val (mapDir, scope, fromBuildScript) = outcome(test)
                task.taskPath.set(test.path)
                task.onDemand.set(SelectingCommand.onDemandByDefault(project))
                task.rootDir = project.rootDir
                task.mapDir = mapDir
                // Before the declined return: a required input left unset fails the task's validation. A
                // declined task reads no setting, so it reads none it would not have read otherwise.
                task.settingValues.set(SettingSnapshot.DEFAULTS)
                val narrowPlainRunners = values[SettingsCatalog.narrowPlainRunners]
                // Read when the entry is stored, after the build script chose the framework.
                task.narrowsPlainJUnit4.set(project.provider {
                    narrowPlainRunners && test.options is org.gradle.api.tasks.testing.junit.JUnitOptions
                })
                task.plainJUnit4.set(project.provider { test.options is org.gradle.api.tasks.testing.junit.JUnitOptions })
                task.onPlatform.set(project.provider { test.options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions })
                if (scope is ScopeOutcome.NotApplied) {
                    task.declined = scope.detail
                    task.declinedKind = scope.kind.token
                    return
                }
                task.settingValues.set(SettingSnapshot.of(values, ProjectSettings.ENTRIES).let {
                    if (task.query?.listed == true) SettingSnapshot(it.values + (SettingsCatalog.base.name to relatedBase)) else it
                })
                // Read when the entry is stored; the classpath's half is read in the action.
                task.parallelProperties.set(project.provider {
                    test.systemProperties.mapNotNull { (key, value) -> value?.let { key to it.toString() } }.toMap()
                })
                val ofTest = UnstorableValues.of(project, test, task)
                task.unread.set(ofTest.refusal)
                task.parallelJvmArgs.set(ofTest.reading { JacocoSwap.jvmArgsWithoutAgent(test) })
                task.testngParallel.set(project.provider { (test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions)?.parallel })
                task.testngThreadCount.set(project.provider { (test.options as? org.gradle.api.tasks.testing.testng.TestNGOptions)?.threadCount })
                val recordSequentially = values[SettingsCatalog.recordSequentially]
                task.keepsParallelism.set(project.provider {
                    recordSequentially && test.options is org.gradle.api.tasks.testing.junitplatform.JUnitPlatformOptions
                })
                (RuntimeNormalization.read(project) as? RuntimeNormalization.Read.Declared)?.normalization
                    ?.takeUnless { values[SettingsCatalog.normalizationStrict] }?.let {
                    task.normalizedResources.set(it.resources)
                    task.normalizedAttributes.set(it.attributes)
                }
                // An entry scoped to tests runs only them, judged when the tests run: never the task in full.
                task.declared = declarations.filter { it.task == testName && it.tests == null }.map { it.resolved to it.glob }
                task.scopedDeclared = declarations.filter { it.task == testName && it.tests != null }
                    .map { it.resolved to "${it.glob}{${it.tests!!.joinToString(",")}}" }
                task.projectDir = project.rootDir.toPath().relativize(project.projectDir.toPath()).joinToString("/")
                task.testInputs = test.inputs.files
                task.testOwned = test.classpath + test.testClassesDirs
                task.buildLogicDirs = buildLogicDirs(project)
                if (values[SettingsCatalog.pathIgnoreDefaults]) task.includedBuildDirs = includedBuildDirs(project)
                projectFacts(project, BuildMemo.of(project)).let { facts ->
                    task.moduleDirs = facts.moduleDirs.keys.toList()
                    task.sourceSetNames = facts.sourceSetNames
                }
                // Read when the entry is stored: a query's variants are options, known by then.
                task.looseSources.set(project.provider {
                    val on = values[SettingsCatalog.looseSourcesUnread] ||
                        SettingsCatalog.looseSourcesUnread.replayName in task.query?.variants?.orNull.orEmpty()
                    if (on) looseSources(project, values[SettingsCatalog.notReadByTests], BuildMemo.of(project)) else null
                })
                task.environment = environment
                task.start.set(ofTest.reading { StoredStart.of(project, test, JacocoSwap.allJvmArgsWithoutAgent(test, forkOptions)) })
                task.develocity.set(DevelocityDetection.provider(project, test))
                // Through a provider: Gradle applies `--tests`, and an init script's `whenReady` adds
                // patterns, after this runs. Both are seen when the configuration cache stores its
                // entry; a test launcher's patterns arrive later, but it never asks for this task.
                val buildScriptPatterns = fromBuildScript ?: TestPatterns.of(test.filter)
                val namedTestsDecline = project.provider<Pair<RefusalKind, String>> {
                    readFilterVerdict(test, buildScriptPatterns).namedTestsDecline()
                }
                task.namedTestsKind.set(namedTestsDecline.map { it.first.token })
                task.unionFilter.set(project.provider<String> { unionFilterOf(test) })
                task.namedTestsReason.set(namedTestsDecline.map { it.second })
                val trusted = trustedDigest(project, settings, mapDir)
                task.checksProvenance.set(trusted != null)
                trusted?.digest?.let(task.listedDigest::set)
                if (task.query == null) task.explanation.set(File(mapDir, YoriwakePlugin.EXPLANATION_FILE))
                // Unknown, not empty: the change set is computed when this task runs, and an empty
                // one could drop a changed sibling's sources. So this task always pays the full
                // resolution.
                val facts = classpathFacts(project, test, changedPaths = null, reading = ofTest)
                task.facts = facts
                task.mainOutputs = project.extensions.findByType(org.gradle.api.tasks.SourceSetContainer::class.java)
                    ?.findByName(org.gradle.api.tasks.SourceSet.MAIN_SOURCE_SET_NAME)?.output?.classesDirs
                TaskLookups.of(project).before(test, reporter = task)
                val outputs = dependencyOutputs(project, test)
                val rootDir = project.rootDir
                task.dependencies = DependencyFacts(
                    moduleIdentities(project),
                    classpathConfigurations(project),
                    ofTest.reading {
                        JacocoSwap.allJvmArgsWithoutAgent(test, forkOptions) +
                            test.systemProperties.values.map { it.toString() }
                    },
                    project.provider { test.modularity.inferModulePath.getOrElse(true) },
                    project.provider {
                        val jacoco = test.extensions.findByName("jacoco") as? org.gradle.testing.jacoco.plugins.JacocoTaskExtension
                        untrustedAction(test, jacoco?.isEnabled == true) != null
                    },
                    values[SettingsCatalog.narrowDependencies],
                    ofTest.reading {
                        val jacoco = test.extensions.findByName("jacoco") as? org.gradle.testing.jacoco.plugins.JacocoTaskExtension
                        val written = outputs.orNull
                        // Beside a selecting run whose inputs may not be asked for yet, not known.
                        if (written == null || hasContentJudgedByClasspath(test)) null
                        else Triple(
                            testInputsSettings(test, rootDir, values[SettingsCatalog.doFirstEnvironmentStrict], JacocoSwap.allJvmArgsWithoutAgent(test, forkOptions)) { home ->
                                project.providers.of(JdkInstallSource::class.java) { it.parameters.home.set(home.path) }.orNull
                            },
                            written,
                            (untrustedActionNamed(test, jacoco?.isEnabled == true, rootDir, values[SettingsCatalog.doFirstEnvironmentStrict])
                                ?: untrustedDependency(written)).orEmpty(),
                        )
                    },
                )
                // What the test task compiles, so a changed source is read as the run will read
                // it: stale class files would hide a changed constant and predict a narrower run.
                task.dependsOn(facts.classpath, facts.testOutputs)
                val projectFacts = projectFacts(project, BuildMemo.of(project))
                task.excluded.set(projectFacts.excludedPaths)
                task.buildOutput.set(projectFacts.buildOutput)
                val advised = AdvisedOnce.of(project)
                task.usesService(advised)
                task.advised.set(advised)
                task.sourceDirs = ForcingPaths.sourceDirs(
                    project.rootDir, projectFacts.allSourceDirs,
                )
            }
            project.tasks.register(nameFor(testName), ExplainTask::class.java) { task ->
                task.group = "verification"
                task.description = "Reports what predictive test selection would do, without running tests"
                configure(task)
            }
            // No group: run through the project's own task, which carries the options.
            fun answering(asker: String, query: TaskProvider<QueryTask>, about: String, listed: Boolean) = project.tasks.register(askedNameFor(asker, testName), ExplainTask::class.java) { task ->
                task.description = about
                val sections = QuerySections.of(project, asker)
                task.query = QueryOptions(
                    files = query.flatMap { it.askedFiles },
                    classes = query.flatMap { it.askedClasses },
                    patch = query.flatMap { it.askedPatch },
                    outputDir = query.flatMap { it.askedOutputDir },
                    // The list cuts itself, and counts all.
                    limit = if (listed) project.provider<Int> { null } else query.flatMap { it.limit }.map { it.toInt() },
                    variants = query.flatMap { it.variants },
                    alwaysRun = ProjectSettings.alwaysRun(values, settings),
                    classGranularity = settings.classGranularity,
                    html = query.flatMap { it.html },
                    sections = sections,
                    listed = listed,
                )
                task.usesService(sections)
                configure(task)
                // Where it answers unless asked for another directory, for the plugin that hands the answer to PIT.
                if (!listed) task.extensions.extraProperties.set(ANSWER_FILE, QueryReport.fileFor(task.mapDir, null, ""))
            }
            answering(QueryTask.NAME, query, "Answers which tests a selecting run of $testName would run, into query.json", listed = false)
            answering(QueryTask.RELATED, related, "Answers which tests of $testName the project's yoriwakeRelated lists", listed = true)
        }
    }
}

/**
 * The selecting step's answers for an explanation: kept in [properties] for the decision the test JVM
 * would make from them, and its console lines on the task's own.
 */
private class ExplainingHost(
    override val name: String,
    private val properties: Properties,
    private val log: (String) -> Unit,
) : SelectingStep.Host {
    override fun lifecycle(line: String) = log(line)

    override fun warn(line: String) = log(line)

    // As Gradle's own refusal does: the last one stands.
    override fun refuse(kind: RefusalKind, reason: String) {
        properties.setProperty(AgentContract.SELECT_PROPERTY, "false")
        properties.setProperty(AgentContract.REFUSED_PROPERTY, reason)
        properties.setProperty(AgentContract.REFUSED_KIND_PROPERTY, kind.token)
    }

    override fun property(name: String, value: String) {
        properties.setProperty(name, value)
    }

    // No action of the build's runs after an explanation, so there is nothing to look at last.
    override fun handOver(compared: Map<String, String>, leftOutUnder: Map<String, String>): Boolean = true

    override fun captureNothing() {
        properties.setProperty(AgentContract.RECORDS_DIR_PROPERTY, "")
    }

    override fun flag(name: String) = "-P$name"

    override val explain: String get() = ForcingPaths.explainTask(name)

    override val fetchMaps: String get() = FetchMapTask.COMMAND

    override val optimistic: Boolean
        get() = properties.getProperty(AgentContract.MODE_PROPERTY) == Strictness.OPTIMISTIC.token()
}

/** Whether a map is there to have recorded the variables its tests read. */
private fun mapPresent(mapDir: File) = File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile

/**
 * The plain JUnit 4 classes a selecting run would leave out, by name, and how many the map knows:
 * those whose every recorded test is skipped. Their runners are not known here.
 */
internal fun plainClassesLeftOut(
    map: io.github.zeuspizza.yoriwake.agent.select.MapReader.Result,
    decision: io.github.zeuspizza.yoriwake.agent.select.Selector.Decision,
): Pair<List<String>, Int> {
    val prefix = "[engine:junit4]/[class:"
    val byClass = map.entries().map { it.testId() }.filter { it.startsWith(prefix) }
        .groupBy { it.substring(prefix.length, it.indexOf(']', prefix.length)) }
    val skipped = io.github.zeuspizza.yoriwake.agent.select.Selector.Decision.Reason.SKIPPED
    val leftOut = byClass.filterValues { ids -> ids.all { decision.reasonForTest(it) == skipped } }.keys
    return leftOut.toList() to byClass.size
}

/** Enough to see the pattern; a 300-class refactor should not print 300 lines. */
private const val REPORTED_REFUSALS = 12
