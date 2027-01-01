package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.CommitWindow
import io.github.zeuspizza.yoriwake.gradle.report.Doctor
import io.github.zeuspizza.yoriwake.gradle.report.DoctorConsole
import io.github.zeuspizza.yoriwake.gradle.report.DoctorFeatures
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.report.DoctorHistory
import io.github.zeuspizza.yoriwake.gradle.report.DoctorReplay
import io.github.zeuspizza.yoriwake.gradle.report.buildLines
import io.github.zeuspizza.yoriwake.gradle.report.historyLines
import io.github.zeuspizza.yoriwake.gradle.report.write
import io.github.zeuspizza.yoriwake.gradle.tasks.ReplayTask
import io.github.zeuspizza.yoriwake.gradle.wiring.McpJar
import io.github.zeuspizza.yoriwake.gradle.wiring.cacheDir
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.logging.Logger
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/**
 * The doctor's build-level answers (Gradle, git and the base, CI, the cache), worked out once per
 * build and printed once, however many `yoriwakeDoctor<Task>` tasks run, whichever project applies
 * the plugin.
 */
internal abstract class DoctorBuildService : BuildService<DoctorBuildService.Params>, AutoCloseable, OperationCompletionListener {

    interface Params : BuildServiceParameters {
        val rootDir: DirectoryProperty
        val mapRoot: DirectoryProperty
        val gradleVersion: Property<String>
        val explicitBase: Property<String>

        /** Where the replay writes and the doctor reads `replay.json`. */
        val replayDir: DirectoryProperty

        /** Whether [replayDir] is the replay's default output, which `clean` deletes. */
        val defaultReplayDir: Property<Boolean>

        /** The settings a replay would judge for this build, as `yoriwakeReplay` passes them; absent when unread. */
        val catalog: ListProperty<String>
        val cacheDir: DirectoryProperty
        val initScripts: ListProperty<String>
    }

    /** The base a selecting run diffs against and the paths changed since, for each task's forcing paths. */
    class ChangeSet(val base: String?, val changed: List<String>?)

    val console = DoctorConsole()

    private val printed = AtomicBoolean(false)

    private val replayed = AtomicBoolean(false)

    private val git by lazy { ChangeDetection.directRunner(parameters.rootDir.get().asFile) }

    /** Whether the root is a git checkout, so that an unlisted tracked tree is worth reporting. */
    val checkout: Boolean get() = gitFacts is Doctor.Git.Checkout

    /** The checked-out commit's id, read as the doctor runs and never stored with the configuration; null outside a checkout. */
    val head: String? by lazy { if (checkout) ChangeDetection.head(git) else null }

    private val gitFacts: Doctor.Git by lazy {
        Doctor.git(git, parameters.explicitBase.orNull?.let { ChangeDetection.Base(it, "-P${Settings.BASE}") })
    }

    private val changeSets = ConcurrentHashMap<List<String>, ChangeSet>()

    /**
     * What changed since the base, without untracked files below [buildOutput], which each task hands
     * over: this service's parameters are read where Gradle no longer tells the included builds.
     */
    fun changeSet(buildOutput: List<String>): ChangeSet = changeSets.computeIfAbsent(buildOutput) {
        val base = (gitFacts as? Doctor.Git.Checkout)?.base
        ChangeSet(base, base?.let { runCatching { ChangeDetection.changedPaths(git, parameters.rootDir.get().asFile, it, buildOutput) }.getOrNull() })
    }

    /**
     * The recent commits ([CommitWindow]), read once per build from a checkout with full history, and
     * why git could not list them when it did not.
     */
    val window: Pair<CommitWindow.Window?, String?> by lazy {
        val checkout = gitFacts as? Doctor.Git.Checkout
        if (checkout?.shallow != false) return@lazy null to null
        val replay = DoctorReplay.window(parameters.replayDir.get().asFile, McpJar.bundledVersion()) {
            git.run(listOf("merge-base", "--is-ancestor", it, "HEAD")) != null
        }
        val read = CommitWindow.read(git, replay?.first, replay?.second)
        read to (if (read == null) "git could not list them" else null)
    }

    /** The `pathIgnore` declaration the build's findings judge recent commits by: the first task's to print the build section. */
    @Volatile
    private var declaration: PathIgnore.Declaration? = null

    /** That task's settings, which tell whether a build-wide setting is on already. */
    @Volatile
    private var settings: SettingValues? = null

    /** The tracked paths, listed once per build, for every task's gap detectors. */
    val tracked: DoctorGaps.Tracked? by lazy { DoctorGaps.tracked(git) }

    /** [DoctorGaps.convertedText] of [roots]; none where the root is no git checkout. */
    fun convertedText(roots: Collection<String>): List<String>? =
        if (checkout) DoctorGaps.convertedText(git, roots) else emptyList()

    private val rootPath get() = File(parameters.mapRoot.get().asFile, Doctor.DOCTOR_FILE)

    /**
     * The map root's `doctor.json`, which every task's closes and the replay section go to. Every
     * copy of the plugin in this build names it alike; [close] ends this one's hold on that name.
     */
    val rootFile: DoctorReplay.RootFile by lazy { DoctorReplay.RootFile(rootPath, hold.mark) }

    /** Taken when Gradle creates this service, as the build starts ([startWithBuild]), before a nested build can take its own. */
    private val hold = DoctorReplay.RootFile.join(rootPath)

    override fun onFinish(event: FinishEvent) = Unit

    override fun close() {
        hold.leave()
    }

    /** Whether the replay section told what each setting did, measured. */
    @Volatile
    var measured = false
        private set

    private val ci by lazy { Doctor.ciFiles(parameters.rootDir.get().asFile, Doctor.Host.GRADLE) }

    val build: Doctor.Build by lazy {
        Doctor.build(
            host = Doctor.Host.GRADLE,
            version = parameters.gradleVersion.get(),
            floor = YoriwakePlugin.MINIMUM_GRADLE,
            git = gitFacts,
            ci = ci,
            mapRoot = parameters.mapRoot.get().asFile,
            features = DoctorFeatures.build(window.first, window.second, declaration),
            settings = settings,
        ).also { rootFile.add(null, it.closes) }
    }

    /**
     * Prints the build section the first time any task asks, judging recent commits by that task's
     * [pathIgnore] and the build-wide settings by its [values]; later calls print nothing.
     */
    fun printOnce(logger: Logger, pathIgnore: PathIgnore.Declaration?, values: SettingValues) {
        synchronized(this) {
            if (declaration == null) declaration = pathIgnore
            if (settings == null) settings = values
        }
        if (printed.compareAndSet(false, true)) {
            Doctor.buildLines(build).forEach { logger.lifecycle("[yoriwake] $it") }
        }
    }

    /**
     * The replay section, printed once per build by the first `yoriwakeDoctor` to ask: with
     * [replay], the replay of the last [commits] runs first (refused outside 1-200, the quick
     * checks having run already); then the recommendation is read from its table and written to the
     * root `doctor.json`.
     */
    fun replayOnce(logger: Logger, replay: Boolean, commits: String?, yes: Boolean, resume: Boolean, gapHistory: Boolean = false) {
        if (!replayed.compareAndSet(false, true)) return
        val root = parameters.rootDir.get().asFile
        val dir = parameters.replayDir.get().asFile
        val catalog = parameters.catalog.orNull
        var stopped: String? = null
        var refused = false
        val started = System.currentTimeMillis()
        if (!replay && commits != null) logger.lifecycle("[yoriwake] --commits is for --replay; no replay was started")
        if (replay) {
            val refusal = DoctorReplay.refuseCommits(commits)
            when {
                refusal != null -> {
                    logger.lifecycle("[yoriwake] $refusal")
                    stopped = refusal
                    refused = true
                }
                catalog == null -> stopped = "the build's projects could not be read"
                else -> {
                    val launch = ReplayTask.Launch(
                        cacheDir = parameters.cacheDir.get().asFile, rootDir = root, output = dir,
                        commits = commits ?: DoctorReplay.DEFAULT_COMMITS.toString(), resume = resume, yes = yes,
                        initScripts = parameters.initScripts.getOrElse(emptyList()), catalog = catalog,
                    )
                    val exit = runCatching { ReplayTask.launch(launch) { logger.lifecycle(it) } }
                    stopped = exit.exceptionOrNull()?.let { "it did not start: ${it.message}" }
                        ?: exit.getOrNull()?.takeIf { it != 0 }?.let { "it stopped with exit $it, for the reason printed above" }
                }
            }
        }
        val section = stopped?.let { DoctorReplay.unfinished(dir, started, it, refused = refused) } ?: DoctorReplay.read(
            dir, McpJar.bundledVersion(),
            inHistory = { git.run(listOf("merge-base", "--is-ancestor", it, "HEAD")) != null },
            catalog = catalog?.let(DoctorReplay::catalog),
            defaultOutput = parameters.defaultReplayDir.getOrElse(false),
        )
        measured = section.state.measured
        val file = File(parameters.mapRoot.get().asFile, Doctor.DOCTOR_FILE)
        val named = runCatching { rootFile.write(section) }.getOrElse {
            logger.lifecycle("[yoriwake] could not write $file: $it")
            section.questions.isNotEmpty()
        }
        val wizard = if (named) wizardCommand() else null
        DoctorReplay.lines(section, wizard, rootFile.closes.isNotEmpty(), ci).forEach { logger.lifecycle("[yoriwake] $it") }
        if (gapHistory) histories(logger)
    }

    /** Each task's report and map directory, as its `yoriwakeDoctor<Task>` wrote them, for `--gap-history`. */
    private val reports = mutableListOf<Pair<Doctor.Report, File>>()

    /** Each task's evidence roots by gap token, for the root file's union. */
    private val evidence = HashMap<String, Map<String, List<String>>>()

    /** Set once `--gap-history` read its inputs: then a task that reports later gets its history at once. */
    private var history: Pair<DoctorHistory.Inputs, Logger>? = null

    /**
     * Keeps [report], written to [mapDir], for `--gap-history`; a task of another project can run
     * after the aggregate that read the history, so it gets its history here.
     */
    fun offer(report: Doctor.Report, mapDir: File) = synchronized(reports) {
        reports += report to mapDir
        history?.let { (inputs, logger) -> historyOf(report, mapDir, inputs, logger) }
    }

    /**
     * `--gap-history`: each offered setting's history, after the replay of this invocation ran or
     * was read; added to each task's `doctor.json` and the root one, and printed per task.
     */
    private fun histories(logger: Logger) {
        val root = parameters.rootDir.get().asFile
        val dir = parameters.replayDir.get().asFile
        val inHistory = { sha: String -> git.run(listOf("merge-base", "--is-ancestor", sha, "HEAD")) != null }
        val checkout = gitFacts as? Doctor.Git.Checkout
        val inputs = if (checkout?.shallow != false) null else runCatching {
            DoctorHistory.Inputs.read(git, dir, DoctorReplay.window(dir, McpJar.bundledVersion(), inHistory), root, Doctor.Host.GRADLE)
        }.getOrNull()
        if (inputs == null) {
            logger.lifecycle("[yoriwake] --gap-history: the recent commits could not be read from a checkout with full history, so no history is given")
            return
        }
        historyLines("Build", buildCloses(inputs), strict = false).forEach { logger.lifecycle("[yoriwake] $it") }
        synchronized(reports) {
            history = inputs to logger
            reports.sortedBy { it.first.task }.forEach { (report, mapDir) -> historyOf(report, mapDir, inputs, logger) }
        }
    }

    private fun buildCloses(inputs: DoctorHistory.Inputs) = DoctorHistory.closes(build.closes, emptyMap(), emptySet(), inputs)

    /** [report]'s closes with their history: written to its `doctor.json`, printed, and the root file's histories redone. */
    private fun historyOf(report: Doctor.Report, mapDir: File, inputs: DoctorHistory.Inputs, logger: Logger) {
        evidence[report.task] = report.evidence.mapValues { it.value.roots }
        val updated = report.copy(closes = DoctorHistory.closes(report.closes, report.evidence, setOf(report.task), inputs))
        runCatching { Doctor.write(mapDir, build.copy(closes = buildCloses(inputs)), updated) }
        historyLines(report.task, updated.closes, strict = updated.strict != null).forEach { logger.lifecycle("[yoriwake] $it") }
        // The root file's closes: the union of the tasks that offered each, its cost summed over them.
        rootFile.shownCloses.forEach { (close, by) ->
            val roots = by.flatMap { task -> evidence[task]?.get(close.gap).orEmpty() }.distinct()
            val history = DoctorHistory.of(
                close, roots.takeIf { by.isNotEmpty() }, inputs.window, inputs.steps, inputs.replayUnread, by, inputs.safetyNet, inputs.host,
            )
            runCatching { rootFile.history(close, history) }
        }
    }

    /**
     * Adds [task]'s closes to the map root's `doctor.json`; when they are the first to arrive after
     * the replay section was printed without the wizard, names it now.
     */
    fun addCloses(logger: Logger, task: String, closes: List<Doctor.Finding>) {
        val name = runCatching { rootFile.add(task, closes) }.getOrElse {
            logger.lifecycle("[yoriwake] could not write the map root's doctor.json: $it")
            false
        }
        if (name) wizardCommand()?.let { logger.lifecycle("[yoriwake] ${DoctorReplay.CLOSES_WIZARD}$it") }
    }

    /** The command that runs the wizard over the map root's `doctor.json`, or null when its jar could not be extracted. */
    private fun wizardCommand(): String? = runCatching {
        val file = File(parameters.mapRoot.get().asFile, Doctor.DOCTOR_FILE)
        McpJar.extractTo(parameters.cacheDir.get().asFile)?.let {
            McpJar.command(it, listOf("doctor", "--interactive", file.absolutePath))
                .joinToString(" ") { arg -> if (arg.any(Char::isWhitespace)) "\"$arg\"" else arg }
        }
    }.getOrNull()

    companion object {
        private const val NAME = "yoriwakeDoctorBuild"

        /** What Gradle injects only into an object it creates. */
        internal abstract class Events @Inject constructor(val registry: BuildEventsListenerRegistry)

        private val listening: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

        /**
         * Has Gradle create [service] as the build starts executing, once per build, so that it holds
         * the root file's mark before a build nested in this one (a `GradleBuild` task) takes one.
         */
        fun startWithBuild(project: Project, service: Provider<DoctorBuildService>) {
            if (listening.add(project.gradle)) project.objects.newInstance(Events::class.java).registry.onTaskCompletion(service)
        }

        /**
         * One per build, or one per copy of the plugin when the build loads it through several
         * classloaders (a project applying its own beside the init script's): the name is then
         * registered against another class, and this copy keeps a service of its own.
         */
        fun register(project: Project, mapRoot: File, crossProject: Boolean): Provider<DoctorBuildService> =
            // Gradle answers a name already registered with that service, whatever class it is of; its
            // parameters tell whose it is without creating the service.
            if (project.gradle.sharedServices.registrations.findByName(NAME).let { it == null || (it.parameters as Any?) is Params }) {
                register(project, mapRoot, crossProject, NAME)
            } else {
                register(project, mapRoot, crossProject, NAME + "-" + Integer.toHexString(System.identityHashCode(DoctorBuildService::class.java)))
            }

        private fun register(project: Project, mapRoot: File, crossProject: Boolean, name: String): Provider<DoctorBuildService> =
            project.gradle.sharedServices.registerIfAbsent(name, DoctorBuildService::class.java) { spec ->
                spec.parameters.rootDir.set(project.rootDir)
                spec.parameters.mapRoot.set(mapRoot)
                spec.parameters.gradleVersion.set(project.gradle.gradleVersion)
                Settings.of(project).base?.let(spec.parameters.explicitBase::set)
                val explicitReplay = Settings.raw(project, SettingNames.REPLAY).orNull
                // Under Isolated Projects the root's build directory and the other projects' tasks
                // cannot be read from here: the replay's default is then the conventional one, and
                // which settings it would judge is reported as not checked.
                val defaultReplay = if (crossProject) {
                    project.rootProject.layout.buildDirectory.dir("yoriwake-replay").get().asFile
                } else {
                    File(project.rootDir, "build/yoriwake-replay")
                }
                spec.parameters.replayDir.set(explicitReplay?.let { File(it).let { f -> if (f.isAbsolute) f else File(project.rootDir, it) } } ?: defaultReplay)
                spec.parameters.defaultReplayDir.set(explicitReplay == null)
                if (crossProject) {
                    spec.parameters.catalog.set(project.provider { runCatching { ReplayTask.catalogLines(project.rootProject) }.getOrNull() })
                }
                spec.parameters.cacheDir.set(project.cacheDir())
                spec.parameters.initScripts.set(project.gradle.startParameter.initScripts.map { it.absolutePath })
            }
    }
}
