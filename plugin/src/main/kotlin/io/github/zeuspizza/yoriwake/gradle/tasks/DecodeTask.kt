package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.YoriwakeExtension
import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.InstrumentationScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.DecodeRun
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.change.BuildsAtOnce
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.SettingsTableService
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.report.Audit
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.Outcomes
import io.github.zeuspizza.yoriwake.gradle.report.RunAnswers
import io.github.zeuspizza.yoriwake.gradle.report.SettingsTable
import io.github.zeuspizza.yoriwake.gradle.wiring.AdvisedOnce
import io.github.zeuspizza.yoriwake.gradle.wiring.TestEnvironment
import io.github.zeuspizza.yoriwake.gradle.wiring.TaskFailures
import io.github.zeuspizza.yoriwake.gradle.wiring.failureOfNoTestMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.isolatedRunMarker
import io.github.zeuspizza.yoriwake.gradle.wiring.AfterTest
import io.github.zeuspizza.yoriwake.gradle.wiring.IsolatedArguments
import io.github.zeuspizza.yoriwake.gradle.wiring.IsolatedCompanion
import io.github.zeuspizza.yoriwake.gradle.wiring.RunningTasks
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import io.github.zeuspizza.yoriwake.gradle.wiring.StartScope
import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.testing.Test

/**
 * Decodes the run's records into the map the selector will read. A run that captured nothing
 * leaves the previous map untouched: an empty map would select nothing.
 *
 * A finalizer of its `Test` task, not a doLast: Gradle skips a failed task's own actions, and a
 * test task fails whenever a test does. Finalizers run either way.
 */
@UntrackedTask(because = "it merges this run's records into the map in place")
internal abstract class DecodeTask : DefaultTask() {

    @get:Input
    abstract val taskPath: Property<String>

    /** The applied or adopted scope, as package prefixes. */
    @get:Input
    abstract val patterns: ListProperty<String>

    @get:Input
    abstract val selecting: Property<Boolean>

    @get:Input
    abstract val observing: Property<Boolean>

    /** Whether the run was asked to select, and so leaves or removes a selection record. */
    @get:Input
    abstract val asksSelection: Property<Boolean>

    /** Whether the run leaves out what a selecting run's record lists as ran. */
    @get:Input
    abstract val complementing: Property<Boolean>

    @get:Input
    abstract val wholeTask: Property<Boolean>

    @get:Input
    abstract val loadedScope: ListProperty<String>

    /** Why the run is not the whole task, said when it keeps no union; empty when it is. */
    @get:Input
    abstract val notWholeTask: Property<String>

    /** The digest of the build-script filter the run runs under; empty when it runs unfiltered. */
    @get:Input
    abstract val unionFilter: Property<String>

    /** What the trusted-map list names for the map; see [DecodeRun]. */
    @get:Internal
    abstract val listedDigest: Property<String>

    /** Whether the test task leaves test classes out by their files, which [unionFilter] does not say. */
    @get:Internal
    abstract val leavesClassesOut: Property<Boolean>

    @get:Input
    abstract val datesTheMap: Property<Boolean>

    @get:Input
    abstract val undatedReason: Property<String>

    @get:Input
    abstract val isolated: Property<Boolean>

    /** Whether `fullRunEveryBuilds` or `fullRunEveryDays` is set, so the decode keeps their count. */
    @get:Input
    abstract val scheduleSet: Property<Boolean>

    /** Whether the run selected in optimistic mode, so the decode prints its warning. */
    @get:Input
    abstract val optimistic: Property<Boolean>

    /** Whether the build lists a full-run branch or sets a scheduled full run, which the warning names. */
    @get:Input
    abstract val fullRunPolicy: Property<Boolean>

    /** Whether the project's `ideStateStrict` is on. */
    @get:Input
    @get:Optional
    abstract val ideStateStrict: Property<Boolean>

    /** The source directories the build adds to the conventional ones, relative to its root. */
    @get:Input
    @get:Optional
    abstract val sourceRoots: ListProperty<String>

    /** Under the project's `carryCoverage`, how the build forks its test JVMs; unset without it. */
    @get:Input
    @get:Optional
    abstract val keepsProbesUnder: Property<String>

    /** Whether the project's `namedTestsHint` is on. */
    @get:Input
    @get:Optional
    abstract val namedTestsHint: Property<Boolean>

    /** The project's `secretNames`, whose values the map may not hold a guessable digest of. */
    @get:Input
    @get:Optional
    abstract val secretNames: ListProperty<String>

    /** Those of every project of the build, for the files of the root. */
    @get:Input
    @get:Optional
    abstract val secretFiles: ListProperty<String>

    /** The directories whose untracked files are no change. */
    @get:Input
    @get:Optional
    abstract val buildOutput: ListProperty<String>

    /** Under `environmentReadsStrict`, where the test task leaves what its JVMs' environment was. */
    @get:Internal
    abstract val testEnvironment: Property<TestEnvironment>

    /** The build's `stampedConstants`, under which a capture records masked digests. */
    @get:Input
    @get:Optional
    abstract val stampedConstants: ListProperty<String>

    @get:Internal("where git runs, not a set of files this task reads")
    lateinit var rootDir: File

    /** The test task's project directory relative to [rootDir], `""` for the root project. */
    @get:Internal("resolves the run's depends-on tags; not a set of files this task reads")
    var projectDir: String? = null

    @get:Internal("the map directory, read, merged and rewritten in place")
    lateinit var mapDir: File

    /** Says over what the test task failed. */
    @get:Internal
    abstract val failures: Property<TaskFailures>

    /** The test task's path in the build tree, by which [failures] knows it. */
    @get:Input
    @get:Optional
    abstract val treePath: Property<String>

    /** Whether the command it names has to turn configure on demand off. */
    @get:Internal
    abstract val onDemand: Property<Boolean>

    /** Whether the build stops the run at its first failure. */
    @get:Input
    @get:Optional
    abstract val stopsAtFirstFailure: Property<Boolean>

    /** Whether the build runs a test that failed again. */
    @get:Input
    @get:Optional
    abstract val retries: Property<Boolean>

    /** Whether the build may fail over a test that passed on a retry. */
    @get:Input
    @get:Optional
    abstract val failsOnRetryPass: Property<Boolean>

    /** Below how many failures the build surely runs each failed test again; 0 when it may leave one out. */
    @get:Input
    @get:Optional
    abstract val retriesAllBelow: Property<Int>

    @get:Internal("the classpath the digests read without depending on the tasks that build it")
    lateinit var facts: ClasspathFacts

    @get:Internal("work its test task's own doLast did not reach when a test failed")
    lateinit var afterTest: AfterTest

    @get:Internal("Gradle's JUnit XML for the run, read for failures a stopped test JVM never recorded")
    var junitXml: File? = null

    /** Lets one task of the build print the advice on tests that share a JVM. */
    @get:Internal
    abstract val advised: Property<AdvisedOnce>

    @get:Internal("whether the build excludes the isolated task by name")
    var companionExcluded: Boolean = false

    @get:Internal("what the test task handed the isolated one in this build; unset without a budget")
    abstract val handedOver: Property<IsolatedArguments>

    /** Where whoever started the build reads what each task's run answers; unset when nobody asked. */
    @get:Internal
    abstract val runAnswers: Property<String>

    /** The settings the project already has on, which the table of settings leaves out. */
    @get:Internal
    var settingsOn: SettingsTable.On = SettingsTable.On()

    /** Prints what each setting would change as the build ends, after a first recording. */
    @get:Internal
    abstract val settingsTable: Property<SettingsTableService>

    @TaskAction
    fun decode() {
        try {
            decodeRun()
            runCatching {
                if (!SettingsTable.hasMap(mapDir) && Audit.TaskFacts.read(mapDir).noTests != true) settingsTable.get().board.recordedNothing(tableTask())
            }
        } finally {
            requireNothingLeftOut()
        }
    }

    /**
     * Fails a build that left test classes to the isolated task and never started it, as one a build
     * script switches off: it would pass without them. Not one that excludes it by name with `-x`,
     * which leaves them out on purpose.
     */
    private fun requireNothingLeftOut() {
        if (!leftOut()) return
        throw GradleException(
            "[yoriwake] ${taskPath.get()} left test classes to ${IsolatedCompanion.nameFor(taskPath.get())}, which did not run, so " +
                "they ran nowhere in this build. Let that task run, or pass -P${Settings.ISOLATED_CAPTURE_BUDGET}=1x"
        )
    }

    private fun tableTask() = SettingsTable.Task(taskPath.get(), mapDir, settingsOn)

    /** Whether this build's test task handed test classes over that the isolated task never took. */
    private fun leftOut() = !companionExcluded && handedOver.orNull?.has(mapDir) == true

    private fun decodeRun() {
        val taskPath = taskPath.get()
        val recordsDir = CoverageDecoder.recordsDir(mapDir)
        val ownFailed = afterTest.failed()
        val isolatedFailed = isolatedRunMarker(recordsDir).isFile
        // First, so a report that runs after this task reads the restored file.
        val began = BuildsAtOnce.began(mapDir)
        // Without it, what waits to be restored is another build's.
        if (began) {
            afterTest.runIfPending(taskPath, logger)
        }
        val facts = facts
        val scope = if (began) StartScope.take(mapDir) else null
        DecodeRun(
            taskPath = taskPath,
            patterns = StartScope.patterns(patterns.get(), scope),
            selecting = selecting.get(),
            observing = observing.getOrElse(false),
            asksSelection = asksSelection.getOrElse(false),
            complementing = complementing.getOrElse(false),
            // A union is scoped to packages only the test task's start knows.
            wholeTask = wholeTask.getOrElse(false) && scope != null,
            loadedScope = scope?.let { InstrumentationScope.ownedPackages(loadedScope.getOrElse(emptyList()), it.packages) }.orEmpty(),
            datesTheMap = datesTheMap.getOrElse(false),
            undatedReason = undatedReason.getOrElse(""),
            // What JaCoCo instrumented, read off the agent as the test JVMs started; null leaves the map without one.
            effectiveScope = scope?.effective?.serialize(),
            isolated = isolated.getOrElse(false),
            scheduleSet = scheduleSet.getOrElse(false),
            rootDir = rootDir,
            projectDir = projectDir,
            mapDir = mapDir,
            facts = facts,
            taskArtifacts = { TaskArtifacts(facts.classpath.files, facts.buildDirs.values, facts.testOutputs.files) },
            junitXml = junitXml,
            unionDiscarded = UNION_DISCARDED,
            logger = object : DecodeRun.Log {
                override fun lifecycle(message: String) = logger.lifecycle(message)
                override fun warn(message: String) = logger.warn(message)
                override fun info(message: String) = logger.info(message)
            },
            optimistic = optimistic.getOrElse(false),
            fullRunPolicy = fullRunPolicy.getOrElse(false),
            stampedConstants = stampedConstants.getOrElse(emptyList()),
            ideStateStrict = ideStateStrict.getOrElse(false),
            secretNames = secretNames.getOrElse(emptyList()),
            secretFiles = secretFiles.getOrElse(emptyList()),
            environmentReads = testEnvironment.orNull?.let { { it.take(mapDir) } },
            notWholeTask = if (scope == null && wholeTask.getOrElse(false)) "the scope its test JVMs started with was not recorded"
            else notWholeTask.getOrElse(""),
            unionFilter = unionFilter.getOrElse("").takeIf(String::isNotEmpty),
            leavesClassesOut = leavesClassesOut.getOrElse(false),
            listedDigest = listedDigest.orNull,
            keepsProbesUnder = keepsProbesUnder.orNull,
            mergesDecisions = true,
            buildOutput = buildOutput.getOrElse(emptyList()),
            taskFailed = ownFailed || isolatedFailed,
            unaccounted = {
                val failed = listOfNotNull(
                    treePath.orNull.takeIf { ownFailed },
                    treePath.orNull?.let(IsolatedCompanion::nameFor).takeIf { isolatedFailed },
                )
                // Asked only of a task that failed: its failure is told of beside the build.
                val overTests = !failureOfNoTestMarker(recordsDir).isFile && failed.all { failures.orNull?.isOverTestsAlone(it) == true }
                // The classes it was to run may hold failures nobody saw.
                if (leftOut()) "${IsolatedCompanion.nameFor(taskPath)} did not run"
                else if (overTests) null else "Gradle reports a failure that is no test's"
            },
            filter = {
                "-x ${IsolatedCompanion.nameFor(taskPath)}, which was to run some of its classes"
                    .takeIf { companionExcluded && handedOver.orNull?.has(mapDir) == true }
            },
            // By its place in the whole build: an included build's `:test` is another than this one's.
            answers = runAnswers.orNull?.let { File(it) to MapLocation.sanitize(treePath.getOrElse(taskPath)) },
            narrowsPlainRunners = SettingsCatalog.narrowPlainRunners.property in settingsOn.settings,
            // By its path in the build tree, which reaches an included build's task too.
            selectCommand = if (namedTestsHint.getOrElse(true)) SelectingCommand.of(treePath.getOrElse(taskPath), onDemand.getOrElse(false)) else null,
            savingsCommand = SavingsTask.commandFor(treePath.getOrElse(taskPath)),
            sourceRoots = sourceRoots.getOrElse(emptyList()),
            failurePolicy = Outcomes.Policy(
                stopsAfter = if (stopsAtFirstFailure.getOrElse(false)) 1 else 0, stopEndsJvms = true,
                retries = retries.getOrElse(false), failsOnRetryPass = failsOnRetryPass.getOrElse(false),
                retriesAllBelow = retriesAllBelow.getOrElse(0), everyJvmRuns = true,
            ),
            host = Doctor.Host.GRADLE,
            heapSetting = "org.gradle.jvmargs (gradle.properties)",
            budgetBeside = settingsOn.budget != null,
            includedBuild = treePath.orNull.let { it != null && it != taskPath },
            firstToAdvise = { advised.get().first() },
            recorded = { first -> runCatching { settingsTable.get().board.recorded(tableTask(), first) } },
        ).run()
    }

    /** What the `Test` task's wiring decided that the decode reads back. */
    internal class Inputs(
        val mapDir: File,
        val scope: ScopeOutcome,
        val selecting: Boolean,
        /** Whether this run observes selection, and so writes `observation.json`. */
        val observing: Boolean,
        /** Whether this run was asked to select, declined or not. */
        val asksSelection: Boolean,
        /** Whether this run complements a selecting run. */
        val complementing: Boolean,
        val wholeTask: Provider<Boolean>,
        val loadedScope: Provider<List<String>>,
        val datesTheMap: Provider<Boolean>,
        /** Why a run that cannot date the map does not; empty when it can. */
        val undatedReason: Provider<String>,
        /** Whether this run forked a JVM per test class while it captured. */
        val isolated: Boolean,
        val afterTest: AfterTest,
        /** Whether a scheduled full run is configured, so the decode keeps its count. */
        val scheduleSet: Boolean = false,
        /** Whether the run selects in optimistic mode. */
        val optimistic: Boolean = false,
        /** Whether the build lists a full-run branch or sets a scheduled full run. */
        val fullRunPolicy: Boolean = false,
        /** Why the run is not the whole task, when it is not. */
        val notWholeTask: Provider<String>? = null,
        /** The digest of the build-script filter the run runs under; empty when unfiltered. */
        val unionFilter: Provider<String>? = null,
        val leavesClassesOut: Provider<Boolean>? = null,
        val listedDigest: String? = null,
        /** Whether this run may record the classes a budget picked in JVMs of their own. */
        val isolatedWithinBudget: Boolean = false,
        /** Whether `ideStateStrict` is on. */
        val ideStateStrict: Boolean = false,
        /** Under `carryCoverage`, how the build forks its test JVMs. */
        val keepsProbesUnder: Provider<String>? = null,
        /** Whether `namedTestsHint` is on. */
        val namedTestsHint: Boolean = true,
        /** The project's `secretNames`. */
        val secretNames: List<String> = emptyList(),
        /** The `secretNames` of every project of the build. */
        val secretFiles: Provider<List<String>>? = null,
        /** Whether `environmentReadsStrict` is on. */
        val environmentReads: Boolean = false,
        /** Whether the build stops the run at its first failure. */
        val stopsAtFirstFailure: Provider<Boolean>? = null,
        /** Whether the build runs a test that failed again. */
        val retries: Provider<Boolean>? = null,
        /** Whether the build may fail over a test that passed on a retry. */
        val failsOnRetryPass: Provider<Boolean>? = null,
        val retriesAllBelow: Provider<Int>? = null,
        /** The settings the project already has on, for the table of settings. */
        val settingsOn: SettingsTable.On = SettingsTable.On(),
    )

    internal companion object {
        /** What a capture that keeps no loaded-class union costs, and until when; printed after why. */
        const val UNION_DISCARDED = "Changes to code no test executes will force a full run until a capture " +
            "of the whole task keeps one."

        fun nameFor(testName: String) = "yoriwakeDecode${testName.replaceFirstChar(Char::uppercase)}"

        /**
         * Registers the finalizer beside [testName]; the wiring attaches it. [inputs] answers null
         * for a `Test` task the plugin declined, which leaves this task nothing to do.
         */
        fun register(project: Project, testName: String, inputs: (Test) -> Inputs?) {
            project.tasks.register(nameFor(testName), DecodeTask::class.java) { task ->
                val test = project.tasks.named(testName, Test::class.java).get()
                val wired = inputs(test)
                task.taskPath.set(test.path)
                task.runAnswers.set(Settings.raw(project, RunAnswers.PROPERTY))
                if (wired == null) {
                    // Attached to nothing, so this runs only if asked for by name.
                    task.enabled = false
                    return@register
                }
                task.mapDir = wired.mapDir
                task.patterns.set(
                    when (val scope = wired.scope) {
                        is ScopeOutcome.Applied -> scope.patterns
                        is ScopeOutcome.AdoptedFromHost -> scope.patterns
                        is ScopeOutcome.NotApplied -> emptyList()
                    }.map(EffectiveScope::prefixOf).filter(String::isNotEmpty)
                )
                task.selecting.set(wired.selecting)
                task.observing.set(wired.observing)
                task.asksSelection.set(wired.asksSelection)
                task.complementing.set(wired.complementing)
                task.wholeTask.set(wired.wholeTask)
                task.loadedScope.set(wired.loadedScope)
                wired.notWholeTask?.let(task.notWholeTask::set) ?: task.notWholeTask.set("")
                wired.unionFilter?.let(task.unionFilter::set) ?: task.unionFilter.set("")
                wired.leavesClassesOut?.let(task.leavesClassesOut::set)
                wired.listedDigest?.let(task.listedDigest::set)
                task.datesTheMap.set(wired.datesTheMap)
                task.undatedReason.set(wired.undatedReason)
                wired.stopsAtFirstFailure?.let(task.stopsAtFirstFailure::set)
                wired.retries?.let(task.retries::set)
                wired.failsOnRetryPass?.let(task.failsOnRetryPass::set)
                wired.retriesAllBelow?.let(task.retriesAllBelow::set)
                task.isolated.set(wired.isolated)
                if (wired.isolatedWithinBudget) {
                    val companion = IsolatedCompanion.nameFor(testName)
                    val arguments = IsolatedArguments.of(project)
                    task.usesService(arguments)
                    task.handedOver.set(arguments)
                    task.companionExcluded = project.gradle.startParameter.excludedTaskNames.any { it.substringAfterLast(':') == companion }
                }
                task.scheduleSet.set(wired.scheduleSet)
                task.optimistic.set(wired.optimistic)
                task.fullRunPolicy.set(wired.fullRunPolicy)
                task.ideStateStrict.set(wired.ideStateStrict)
                task.namedTestsHint.set(wired.namedTestsHint)
                wired.keepsProbesUnder?.let(task.keepsProbesUnder::set)
                task.buildOutput.set(project.provider { projectFacts(project, BuildMemo.of(project)).buildOutput })
                if (wired.namedTestsHint) {
                    task.sourceRoots.set(project.provider { projectFacts(project, BuildMemo.of(project)).ownSourceRoots })
                }
                task.secretNames.set(wired.secretNames)
                wired.secretFiles?.let(task.secretFiles::set)
                if (wired.environmentReads) {
                    val environment = TestEnvironment.of(project)
                    task.usesService(environment)
                    task.testEnvironment.set(environment)
                }
                project.extensions.findByType(YoriwakeExtension::class.java)?.let { task.stampedConstants.set(it.stampedConstants) }
                task.usesService(RunningTasks.of(project))
                val advised = AdvisedOnce.of(project)
                task.usesService(advised)
                task.advised.set(advised)
                task.settingsOn = wired.settingsOn
                val table = SettingsTableService.of(project)
                task.usesService(table)
                task.settingsTable.set(table)
                val failures = TaskFailures.of(project)
                task.usesService(failures)
                task.failures.set(failures)
                task.treePath.set(TaskFailures.treePath(project, testName))
                task.onDemand.set(SelectingCommand.onDemandByDefault(project))
                task.afterTest = wired.afterTest
                // A File, not the property: wired as a property it carries the test task as its
                // producer, which the configuration cache cannot store on this task. None when the
                // report is off, since a directory left from an earlier run would then never change.
                task.junitXml = test.reports.junitXml.outputLocation.asFile.orNull
                    ?.takeIf { test.reports.junitXml.required.getOrElse(true) }
                task.rootDir = project.rootDir
                task.projectDir = project.rootDir.toPath().relativize(project.projectDir.toPath()).joinToString("/")
                // Empty, stated rather than defaulted: these facts never reach
                // `modulesOnClasspath`, so resolving `declared` would buy nothing.
                task.facts = classpathFacts(project, test, changedPaths = emptyList())
                // Its test task's, and so made by now: Gradle 9 warns of a task that reads a transform's output undeclared.
                task.dependsOn(task.facts.classpath)
            }
        }
    }
}
