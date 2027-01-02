package io.github.zeuspizza.yoriwake.maven

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.gradle.RunPlan
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.SettingSnapshot
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.capture.CaptureDecision
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.capture.MapAge
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.capture.decideCapture
import io.github.zeuspizza.yoriwake.gradle.capture.Schedule
import io.github.zeuspizza.yoriwake.gradle.capture.SelectionRecord
import io.github.zeuspizza.yoriwake.gradle.capture.droppedInclude
import io.github.zeuspizza.yoriwake.gradle.capture.readCaptureStamp
import io.github.zeuspizza.yoriwake.gradle.capture.widenToMapAge
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.change.DependencyRule
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.LargeChange
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.RefusalKind
import io.github.zeuspizza.yoriwake.gradle.change.SelectingStep
import io.github.zeuspizza.yoriwake.gradle.change.SelectionSetup
import io.github.zeuspizza.yoriwake.gradle.change.TrackedText
import io.github.zeuspizza.yoriwake.gradle.change.WorkingTree
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathView
import io.github.zeuspizza.yoriwake.gradle.facts.DirectorySpelling
import io.github.zeuspizza.yoriwake.gradle.wiring.declinedLeftAloneMarker
import org.apache.maven.MavenExecutionException
import org.apache.maven.execution.MavenSession
import org.slf4j.Logger
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import io.github.zeuspizza.yoriwake.gradle.report.UnmatchedDeclarations
import java.io.File
import java.util.Properties
import java.util.UUID

/**
 * A selecting run on Maven (`-Dyoriwake.select`): the run plan, the base widened to the map's age, the
 * change set, and the steps a Gradle test task takes before its tests start, all settled once when
 * the execution starts. The answers reach the test JVM through its run file, as every other contract
 * property does.
 */
internal class Selection(
    private val session: MavenSession,
    private val root: File,
    private val log: Logger,
    /** The mode a query's variant decides under instead of `-Dyoriwake.mode`; null for the invocation's own. */
    private val modeOverride: Strictness? = null,
    /** What the change is compared with where `-Dyoriwake.base` is not given; null for the branch base git finds. */
    private val otherwiseAgainst: ChangeDetection.Base? = null,
) {

    /**
     * This invocation's git: the answers that cannot move are asked once per session, every other
     * command once per asking. See [ChangeDetection.memoisingRunner].
     */
    val git = ChangeDetection.memoisingRunner(root, java.util.concurrent.ConcurrentHashMap())

    /**
     * The default base, asked once per invocation as Gradle asks it once per build. A base read before
     * HEAD moved is still safe: the selection widens it to its merge base with the capture commit, and
     * diffs from there to the work tree. Not kept when git found none, so a later execution asks again.
     */
    @Volatile private var defaultBase: ChangeDetection.Base? = null

    private fun defaultBase(): ChangeDetection.Base? =
        defaultBase ?: synchronized(this) { defaultBase ?: ChangeDetection.defaultBase(git).also { defaultBase = it } }

    private val settings by lazy { Settings.of(session) }

    /** `-Dyoriwake.mode`, read once per invocation. */
    private val mode by lazy { modeOverride ?: Settings.modeOf(session) }

    /** Whether this invocation asked for optimistic mode; only a selecting execution applies it. */
    val optimistic: Boolean get() = mode == Strictness.OPTIMISTIC

    /** Whether the POM lists a full-run branch or schedules full runs, which the optimistic warning names. */
    val fullRunPolicy: Boolean get() = settings.fullRunBranches.isNotEmpty() || settings.schedule.set

    /**
     * `-Dyoriwake.trustedMaps=<file>`'s digests by map directory name, or null when it is not set:
     * with a list, a map narrows only when the list names its digest. A list that cannot be read or
     * holds a malformed line fails the build, as on Gradle.
     */
    private val trusted: Map<String, String>? by lazy { trustedMaps(session, root) }

    /** What the trusted-map list names for [mapDir]'s map; null without a list, or when it names none. */
    fun listedDigest(mapDir: File): String? = trusted?.get(mapDir.name)

    /** Reads what can fail the build, so it fails when the build starts rather than at a test goal. */
    fun validate() {
        try {
            RunPlan.check(asked) { "-D$it" }
        } catch (rejected: RunPlan.Rejected) {
            throw MavenExecutionException(rejected.message, null as Throwable?)
        }
        trusted
        mode
        requireUsableKey()
    }

    /** Fails the build on a [ValueDigests.KEY_VARIABLE] too short or too uniform to protect anything. */
    fun requireUsableKey() {
        try {
            ValueDigests.key()
        } catch (short: IllegalArgumentException) {
            throw MavenExecutionException(short.message, null as Throwable?)
        }
    }

    /** Whether the POM schedules full runs, so the decode counts the builds since the last one. */
    val schedules: Boolean get() = settings.schedule.set

    /** Asked once per invocation: whether it selects, and the declines that hold, are the same for every execution. */
    private val asked: RunPlan.Asked by lazy {
        RunPlan.Asked(
            select = flag(SettingNames.SELECT),
            observe = flag(SettingNames.OBSERVE),
            complement = session.userProperties.getProperty(SettingNames.COMPLEMENT)?.let {
                when {
                    it.isEmpty() || it.equals("true", ignoreCase = true) -> ""
                    it.equals("false", ignoreCase = true) -> null
                    else -> it
                }
            },
            fullRun = flag(SettingNames.FULL_RUN),
        )
    }

    /** Whether this invocation asked to select; a recording run asks git nothing more. */
    val asksSelection: Boolean get() = asked.select

    /** Whether this invocation asked only to record: no select, observe or complement, whatever the run becomes. */
    val asksRecording: Boolean get() = !asked.select && !asked.observe && asked.complement == null

    /**
     * Settles one execution's run and writes what its test JVM needs into [properties]. Returns what
     * the run is: [RunPlan.Kind.SELECT] keeps no records unless it ran everything, and an
     * [RunPlan.Kind.OBSERVE] run records as a recording run does while its test JVM decides as a
     * selecting run would, except on a parallel suite under `recordSequentially`, which only a run
     * asked to record ([asksRecording]) records. [undated] is why this execution cannot date the map,
     * or null.
     */
    fun apply(
        name: String,
        mapDir: File,
        projectDir: String,
        view: ClasspathView,
        environment: Pair<EnvironmentFingerprint.View, EnvironmentFingerprint.Rules>?,
        undated: String?,
        isolatedCapture: Boolean,
        /** This execution's selection-record stamp, read where it starts. */
        stamp: () -> SelectionRecord.Reading,
        /** Whether Surefire stops after a failure, so a record could list a test whose outcome nobody saw. */
        stopsAfterFailure: Boolean,
        properties: Properties,
        /** The tests this execution always runs, from [Settings.alwaysRunOf]. */
        alwaysRun: List<String> = emptyList(),
        /** Why the execution runs only tests named for it (`-Dtest`), or null: a selecting run then declines. */
        namedTests: String? = null,
        /**
         * Explaining, not running: asks to select whatever the invocation asked, leaves no selection
         * record, compares no environment it was not given, and hands what the selecting step worked
         * out, with the base it compared against, to [worked].
         */
        explaining: Boolean = false,
        /** The map's name in a trusted-map list; differs from [mapDir]'s when explaining on a copy. */
        listedName: String = mapDir.name,
        /** The map directory to name in what is printed; differs from [mapDir] when explaining on a copy. */
        shownMapDir: File = mapDir,
        /** With the step's result, its base and the extra paths git does not report changed. */
        worked: (SelectingStep.Worked, String, Set<String>) -> Unit = { _, _, _ -> },
        /** What a dependency bump is judged against, with `narrowDependencies`; null leaves POMs forcing. */
        dependencies: DependencyRule.Context? = null,
        /** The module's settings, from [ModuleSettings]. */
        module: SettingValues = SettingSnapshot(mapOf(SettingsCatalog.pathIgnoreDefaults.name to false)),
        /** The execution's one reading of which copies of tracked text files git wrote with `\r\n`. */
        text: TrackedText = TrackedText(root, byBytes = module[SettingsCatalog.lineEndingsStrict]),
        /** Whether `narrowLineOnlyChanges` is on: the module's, or a query variant's. */
        narrowLineOnlyChanges: Boolean = module[SettingsCatalog.narrowLineOnlyChanges],
        /** The digest of the execution's own test filter, or null; see [Recording.unionFilterOf]. */
        unionFilter: String? = null,
        /** The refusal of a strict setting that finds its gap in how the fork starts ([StrictStart.refusal]), or null. */
        unseenStart: Pair<RefusalKind, String>? = null,
        /** The module's `dependsOn` entries naming this execution, from [Settings.dependsOnOf]. */
        dependsOn: List<Settings.DependsOn> = emptyList(),
        /** Root-relative paths a query adds to the change; they join it, never replace it. */
        extraPaths: List<String> = emptyList(),
    ): RunPlan.Kind {
        val ignore = Settings.Ignore(
            module[SettingsCatalog.pathIgnore], module[SettingsCatalog.pathIgnoreDefaults], module[SettingsCatalog.stampedFiles],
            module[SettingsCatalog.notReadByTests], module[SettingsCatalog.pathIgnoreNodeStrict],
            module[SettingsCatalog.testWrittenPathsUnread], module[SettingsCatalog.looseSourcesUnread],
        )
        val stampedConstants = module[SettingsCatalog.stampedConstants]
        val host = Host(name, properties) { line -> if (shownMapDir == mapDir) line else line.replace(mapDir.path, shownMapDir.path) }
        // Before anything here reads the map: another build can replace it until the fork has read it.
        val map = FilterRule.mapIdentity(mapDir)
        // Whatever the run kind, as on Gradle: an observing or complement run reports the pin too.
        if (alwaysRun.isNotEmpty()) host.property(AgentContract.ALWAYS_RUN_PROPERTY, alwaysRun.joinToString(","))
        val plan = try {
            RunPlan.resolve(
                if (explaining) RunPlan.Asked(select = true, observe = false, complement = null, fullRun = asked.fullRun) else asked,
                { "-D$it" },
                { widening(mapDir) },
                { since -> ChangeDetection.scanCommitMessages({ ChangeDetection.rawGit(root, it) }, since) },
                settings.fullRunBranches,
                // Not a build-wide git failure: a branch git cannot read declines this run alone.
                { ChangeDetection.checkedOut { ChangeDetection.rawGit(root, it) } },
                scheduled = {
                    settings.schedule.takeIf { it.set }?.let { Schedule.dueIn(mapDir, it.builds, it.days) }
                },
            )
        } catch (rejected: RunPlan.Rejected) {
            throw MavenExecutionException(rejected.message, null as Throwable?)
        }
        plan.notes.forEach { host.lifecycle("[yoriwake] $name: $it") }
        // Explaining reports them itself, beside the tags.
        if (plan.selecting && !plan.observing && !explaining && dependsOn.isNotEmpty()) {
            UnmatchedDeclarations.entries(dependsOn.map { it.resolved to it.glob }, Recording.buildOutput(session, root)) { ChangeDetection.rawGit(root, it) }
                .forEach { host.warn(UnmatchedDeclarations.entryLine(name, it)) }
        }
        if (plan.selecting && !plan.observing && module[SettingsCatalog.failFastOrder]) {
            host.property(AgentContract.FAIL_FAST_ORDER_PROPERTY, "true")
        }
        // In the run file only when this execution selects: absent, the fork applies the safe rule.
        if (optimistic) {
            val flag = "-D${SettingNames.MODE}=${Strictness.OPTIMISTIC.token()}"
            when {
                plan.selecting && namedTests == null && unseenStart == null -> host.property(AgentContract.MODE_PROPERTY, Strictness.OPTIMISTIC.token())
                plan.selecting || plan.declines.isNotEmpty() && !plan.observing ->
                    host.lifecycle("[yoriwake] $name: $flag is ignored: selection was declined, so this run records.")
                plan.observing -> host.lifecycle("[yoriwake] $name: $flag has no effect on an observing run, which runs every test.")
                plan.complementing -> host.lifecycle("[yoriwake] $name: $flag has no effect on a complement run.")
                else -> host.lifecycle(
                    "[yoriwake] $name: $flag has no effect without -D${SettingNames.SELECT}: this run runs every test and records."
                )
            }
        }
        // Never one of an earlier run's: a selecting run writes its own, a complement its own copy.
        File(mapDir, SelectionRecord.START_FILE).delete()
        ChangeSetFile.complementRecord(mapDir).delete()
        if (plan.complementing) return complement(host, mapDir, plan.complementFrom.orEmpty(), stamp, unseenStart)
        val observing = plan.observing
        // Beside the selecting properties below, or a decline's refusal.
        if (observing) host.property(AgentContract.OBSERVE_PROPERTY, "true")
        // As Gradle declines for --tests: narrowing tests someone named would leave some of them out.
        val declines = plan.declines +
            listOfNotNull(namedTests?.takeIf { plan.selecting || observing }?.let { RunPlan.Decline(RefusalKind.TESTS_NAMED, it) }) +
            listOfNotNull(unseenStart?.takeIf { plan.selecting || observing }?.let { (kind, reason) -> RunPlan.Decline(kind, reason) })
        if (declines.isNotEmpty()) {
            val first = declines.first()
            host.refuse(first.kind, first.reason)
            host.property(AgentContract.DECLINES_PROPERTY, declines.joinToString(",") { it.kind.token })
            declinedLeftAloneMarker(CoverageDecoder.recordsDir(mapDir)).delete()
            if (observing) {
                host.lifecycle(
                    "[yoriwake] $name: ${declines.joinToString("; ") { it.reason }}, so a selecting run would run " +
                        "every test, and that is what this run observes."
                )
                return RunPlan.Kind.OBSERVE
            }
            SelectingStep.declined(host, mapDir, declines.map { it.reason }, SettingNames.SELECT, isolatedCapture)
            return RunPlan.Kind.RECORD
        }
        if (!plan.selecting && !observing) return RunPlan.Kind.RECORD
        val kind = plan.kind
        if (plan.selecting && !explaining) startRecord(host, mapDir, stamp, stopsAfterFailure)

        val settled = SelectionSetup.settle(
            plan.widening!!,
            { ChangeDetection.changedPaths(git, root, it, Recording.buildOutput(session, root)) { path -> Recording.isBuildState(path) || ReplayWiring.wroteExtensions(session, root, path) } },
            settings.largeChangeThreshold,
        ) { base, changed -> LargeChange.counted(changed, declaration(ignore, listOf(base), changed), ignore.notReadByTests) }
        val selected = when (settled) {
            is SelectionSetup.Outcome.RunEverything -> {
                host.refuse(settled.kind, settled.reason)
                SelectingStep.runEverything(
                    host, mapDir, observing = observing, settled.reason, settled.cause, settled.clears, undated,
                )
                return kind
            }
            is SelectionSetup.Outcome.NoChangeSet -> {
                host.refuse(RefusalKind.NO_CHANGE_SET, settled.reason)
                SelectingStep.withoutChangeSet(host, mapDir, observing = observing, settled.against)
                return kind
            }
            is SelectionSetup.Outcome.Select -> settled
        }
        val widened = selected.widened
        val paths = (selected.paths + extraPaths).distinct()
        val unedited = extraPaths.filterNot(selected.paths.toSet()::contains).toSet()
        // First of the checks a selecting run makes once it has a change set, as on Gradle.
        trusted?.let { listed ->
            MapProvenance.verify(mapDir, listed[listedName]).refusal?.let { (refusal, reason) ->
                // First, as a map no recording finished is on no list either.
                SelectingStep.sayUnfinished(host, mapDir)
                host.lifecycle(
                    "[yoriwake] ${host.name}: $reason, so the whole suite runs and " +
                        (if (host.optimistic) "the map is left for a run without -D${SettingNames.MODE}=optimistic to record. "
                        else "records a new map. ") +
                        "A map narrows here only when -D${SettingNames.TRUSTED_MAPS} names its digest, as a run on the " +
                        "default branch recorded it."
                )
                host.refuse(refusal, reason)
                if (!explaining) {
                    // Optimistic mode never writes the map, so it leaves the untrusted one to a safe run to replace.
                    if (!host.optimistic) MapProvenance.clear(mapDir)
                    SelectingStep.applyCapture(
                        host, mapDir, observing,
                        decideCapture(mapDir, mapUsable = false, fullRun = true, learnable = emptySet()),
                    )
                }
                return kind
            }
        }
        // Written by the selecting step; a file it could not write reads as a refusal in the test JVM.
        host.property(AgentContract.CHANGE_SET_FILE_PROPERTY, ChangeSetFile.of(mapDir).absolutePath)
        host.property(AgentContract.SELECT_PROPERTY, "true")
        host.property(AgentContract.CHANGE_SET_MAP_PROPERTY, map)
        // A test's declared-dependency tag is relative to its module; the agent resolves it against this.
        host.property(AgentContract.PROJECT_DIR_PROPERTY, projectDir)
        // An entry scoped to tests selects them in the test JVM; only a plain one runs the execution in full.
        dependsOn.filter { it.tests != null }.takeIf { it.isNotEmpty() }?.let { scoped ->
            host.property(AgentContract.DEPENDS_ON_TESTS_PROPERTY, scoped.joinToString(",") { DependsOn.Declared.encode(it.resolved, it.tests!!) })
        }
        // As on Gradle, the environment is compared before the change set is looked at.
        if (environment == null && !explaining) {
            host.refuse(RefusalKind.ENVIRONMENT_UNRECORDED, "the test JVM's environment could not be read")
            SelectingStep.runEverything(
                host, mapDir, observing = observing, "the test JVM's environment could not be read",
                "A JVM nobody could describe cannot be compared with the one the map was recorded in", clears = true, undated,
            )
            return kind
        }
        if (environment != null) {
            SelectingStep.refuseAChangedEnvironment(
                host, mapDir, environment.first, environment.second, observing = observing,
            )
        }
        if (host.refused) return kind
        val done = SelectingStep.run(
            SelectingStep.Inputs(
                mapDir, root, paths, widened.ref, widened.origin, sourceDirs(), view.knowing(paths),
                notReadByTests = ignore.notReadByTests, ignore = declaration(ignore, listOfNotNull(widened.ref, selected.stamp), paths),
                protections = { declaration(ignore, emptySet(), paths) },
                declared = dependsOn.filter { it.tests == null }.map { it.resolved to it.glob }, observing = observing, text = text,
                dependencies = dependencies,
                narrowLineOnlyChanges = narrowLineOnlyChanges, stamp = selected.stamp, moved = selected.moved,
                editedTestClassStrict = module[SettingsCatalog.editedTestClassStrict],
                otherModulesStrict = module[SettingsCatalog.otherModulesStrict],
                loadedClassesStrict = module[SettingsCatalog.loadedClassesStrict],
                ideStateStrict = module[SettingsCatalog.ideStateStrict],
                buildOutputStrict = module[SettingsCatalog.buildOutputStrict],
                unionFilter = unionFilter,
                stampedFiles = ignore.stampedFiles,
                stampedConstants = stampedConstants,
                testJvmArgs = { environment?.first?.jvmArgs.orEmpty() },
                asked = unedited, shownMapDir = shownMapDir,
            ),
            host,
        )
        worked(done, widened.ref, unedited)
        return kind
    }

    /**
     * Every reactor module's source roots and resource directories, root-relative, as Gradle's
     * `allSource` holds both: what `pathIgnore` keeps and the forced-run remedy offers no glob for.
     * A resource directory that is a module's own directory is not one: [resourceFiles] judges its
     * files by the resource's includes. Read when asked: a plugin may add a source root as the build goes.
     */
    internal fun sourceDirs(): List<String> = ForcingPaths.sourceDirs(root, sourceRoots())

    private fun sourceRoots(): List<File> {
        val moduleDirs = session.allProjects.mapNotNull { it.basedir?.absoluteFile?.normalize() }.toSet()
        return session.allProjects.flatMap { module ->
            (module.compileSourceRoots + module.testCompileSourceRoots).map(::File) +
                configuredCompileRoots(module, session).map { if (it.isAbsolute) it else File(module.basedir, it.path) } +
                (module.resources + module.testResources).mapNotNull { it.directory?.let(::File) }
                    .filterNot { it.absoluteFile.normalize() in moduleDirs }
        }
    }

    /**
     * What `looseSourcesUnread` is judged by in this reactor: every module's source roots, and the POM of
     * each module and of its parents below the root, with the options `.mvn` keeps for each build.
     */
    internal fun looseSources(notReadByTests: List<String>): LooseSources {
        val top = root.absoluteFile.normalize()
        val poms = session.allProjects.flatMap { module ->
            generateSequence(module) { it.parent }.mapNotNull { it.file }.toList() +
                // The one git keeps, where a plugin such as flatten handed Maven another.
                listOfNotNull(module.basedir?.let { File(it, "pom.xml") }?.takeIf(File::isFile))
        }.map { it.absoluteFile.normalize() }.filter { it.startsWith(top) }
        val options = listOf("maven.config", "jvm.config").map { File(top, ".mvn/$it") }.filter(File::isFile)
        return LooseSources(sourceRoots(), poms = (poms + options).distinct(), notReadByTests = notReadByTests)
    }

    /** [looseSources] when [ignore] turns the setting on and one of [paths] may be loose; else null. */
    private fun looseSources(ignore: Settings.Ignore, paths: List<String>): LooseSources? =
        LooseSources.forChange(root, paths) { if (ignore.looseSourcesUnread) looseSources(ignore.notReadByTests) else null }

    /**
     * The files among [paths] a resource directory that is a module's own directory copies onto a
     * classpath, as commons-parent copies `NOTICE.txt` from the module's root: every file below it
     * when the resource lists no include, or one of its includes this grammar cannot read. A directory
     * git lists as one path, such as a submodule, counts when an include reaches below it, gone or not.
     */
    private fun resourceFiles(paths: List<String>): Set<String> {
        val absoluteRoot = root.absoluteFile.normalize()
        val spelling = DirectorySpelling(paths, LetterCase.of(root))
        val whole = session.allProjects.flatMap { module ->
            val dir = module.basedir?.absoluteFile?.normalize() ?: return@flatMap emptyList()
            (module.resources + module.testResources)
                .filter { resource -> resource.directory?.let { File(it).absoluteFile.normalize() } == dir }
                .mapNotNull { resource -> dir.relativeToOrNull(absoluteRoot)?.invariantSeparatorsPath?.let { it to resource.includes.orEmpty() } }
        }.flatMap { (dir, includes) -> spelling.of(dir).map { it to includes } }
        if (whole.isEmpty()) return emptySet()
        return paths.filter { path ->
            whole.any { (dir, includes) ->
                val relative = if (dir.isEmpty()) path else path.removePrefix("$dir/").takeIf { it != path }
                relative != null && (
                    includes.isEmpty() || includes.any { include ->
                        val pattern = include.trim().removePrefix("./")
                        PathIgnore.problem(pattern) != null || PathIgnore.matches(pattern, relative) ||
                            !File(root, path).isFile && PathIgnore.reachesBelow(pattern, relative)
                    }
                )
            }
        }.toSet()
    }

    /**
     * [ignore] as the run applies it, as Gradle's `pathIgnoreDeclaration` builds one: null when no
     * path in [paths] matches an entry or a default, so a build with nothing to leave out asks git
     * nothing more. Protected are [sourceDirs], [resourceFiles], Maven's build files, and every path
     * git reports outside the reactor root against any of [against]; all of [paths] when git cannot
     * answer.
     */
    private fun declaration(ignore: Settings.Ignore, against: List<String>, paths: List<String>): PathIgnore.Declaration? {
        val defaults = ignore.defaultEntries
        val moduleDirs = session.allProjects.mapNotNull { module -> module.basedir?.relativeToOrNull(root)?.invariantSeparatorsPath }
        val probe = PathIgnore.Declaration(
            ignore.entries, root, emptyList(), emptyList(), emptySet(), defaults, maven = true, moduleDirs = moduleDirs,
            includedBuildDirs = if (ignore.defaults) emptyList() else null,
        )
        if (paths.none { ignore.untrackedUnread || probe.matches(it) } && looseSources(ignore, paths) == null) return null
        val outside = against.map { ChangeDetection.outsideRoot(git, root, it) }
        return declaration(ignore, if (null in outside) paths.toSet() else outside.flatMap { it.orEmpty() }.toSet(), paths)
    }

    /**
     * [ignore] as the run applies it to [paths], with [outsideRoot] the paths git reports outside
     * the reactor root: what `mvn yoriwake:doctor` judges the defaults by, with none outside.
     */
    internal fun declaration(ignore: Settings.Ignore, outsideRoot: Set<String>, paths: List<String>): PathIgnore.Declaration =
        PathIgnore.Declaration(
            entries = ignore.entries,
            rootDir = root,
            sourceDirs = sourceDirs(),
            buildLogicDirs = emptyList(),
            outsideRoot = outsideRoot,
            defaults = ignore.defaultEntries,
            maven = true,
            moduleDirs = session.allProjects.mapNotNull { module -> module.basedir?.relativeToOrNull(root)?.invariantSeparatorsPath },
            sourceFiles = resourceFiles(paths),
            includedBuildDirs = if (ignore.defaults) emptyList() else null,
            nodeStrict = ignore.nodeStrict,
            untrackedUnread = ignore.untrackedUnread,
            looseSources = looseSources(ignore, paths),
        )

    /**
     * Begins the selection record a complement run reads: the stamp and a token the test JVM writes
     * into its decision records. The decode completes it, or removes it when it cannot vouch for it.
     */
    private fun startRecord(host: Host, mapDir: File, stamp: () -> SelectionRecord.Reading, stopsAfterFailure: Boolean) {
        if (stopsAfterFailure) {
            log.debug("[yoriwake] ${host.name}: Surefire stops after a failure, so this run leaves no selection record")
            return
        }
        val token = UUID.randomUUID().toString()
        host.property(AgentContract.RUN_TOKEN_PROPERTY, token)
        val notes = mutableListOf<String>()
        runCatching { SelectionRecord.writeStart(mapDir, SelectionRecord.Start(token, stamp().forStart(notes))) }
            .onSuccess { notes.forEach { host.lifecycle("[yoriwake] ${host.name}: $it") } }
            .onFailure { log.debug("[yoriwake] ${host.name}: the selection record's start could not be written ($it)") }
    }

    /**
     * A complement run (`-Dyoriwake.complement`, or `=<dir>` holding a copy of `.yoriwake/`): leaves out
     * every test the selecting run's record lists as ran, once the record's stamp equals this run's.
     * A record that is missing or does not match makes it a recording run, named; one that matches
     * captures nothing and leaves the map and the record as they are.
     */
    private fun complement(
        host: Host, mapDir: File, from: String, stamp: () -> SelectionRecord.Reading, unseenStart: Pair<RefusalKind, String>?,
    ): RunPlan.Kind {
        val record = if (from.isEmpty()) {
            File(mapDir, AgentContract.SELECTION_FILE)
        } else {
            File(File(from).let { if (it.isAbsolute) it else File(root, from) }, "${mapDir.name}/${AgentContract.SELECTION_FILE}")
        }
        val where = if (from.isEmpty()) "this build's map directory" else from
        val text = record.takeIf(File::isFile)?.let { runCatching { it.readText() }.getOrNull() }
        val read = SelectionRecord.read(text)
        val unusable = unseenStart ?: when {
            // A trusted-map list makes a restored map directory unreviewed input, and the record in it is
            // outside the map's digest: only a record handed over by the run that wrote it is used.
            from.isEmpty() && trusted != null -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to
                "the ${AgentContract.SELECTION_FILE} for ${host.name} in $where is not one the trusted-map list " +
                "vouches for, since a restored cache could have written it; with -D${SettingNames.TRUSTED_MAPS}, " +
                "pass the selecting run's own record as -D${SettingNames.COMPLEMENT}=<dir>"
            text == null && record.exists() -> RefusalKind.COMPLEMENT_NO_RECORD to
                "the ${AgentContract.SELECTION_FILE} for ${host.name} in $where cannot be read as a file"
            text == null -> RefusalKind.COMPLEMENT_NO_RECORD to
                "no ${AgentContract.SELECTION_FILE} for ${host.name} in $where: no selecting run that narrowed at a clean tree left one"
            read.failure() != null -> RefusalKind.COMPLEMENT_RECORD_MISMATCH to
                "the ${AgentContract.SELECTION_FILE} for ${host.name} in $where is unusable: ${read.failure()}"
            else -> null
        }
        val recorded = SelectionRecord.stampOf(read)
        val copy = ChangeSetFile.complementRecord(mapDir)
        val (kind, reason) = unusable
            ?: (stamp().mismatchWith(recorded)
                ?: runCatching { copy.parentFile.mkdirs(); writeAtomically(copy, text!!) }
                    .exceptionOrNull()?.let { "its copy could not be written ($it)" })
                ?.let {
                    RefusalKind.COMPLEMENT_RECORD_MISMATCH to
                        "the ${AgentContract.SELECTION_FILE} for ${host.name} in $where differs from this run in $it"
                }
            ?: (null to null)
        if (kind != null) {
            host.refuse(kind, reason!!)
            host.lifecycle("[yoriwake] ${host.name}: $reason, so every test runs and the map is recorded.")
            return RunPlan.Kind.RECORD
        }
        host.property(AgentContract.COMPLEMENT_RECORD_PROPERTY, copy.absolutePath)
        SelectingStep.applyCapture(
            host, mapDir, observing = false,
            CaptureDecision(
                capture = false, fullRun = false, mapCurrent = false,
                reason = "leaving out the ${read.ran().size} tests the selecting run at ${recorded.commit?.take(12)} ran; " +
                    "nothing is instrumented, and the map and ${AgentContract.SELECTION_FILE} are left as they are.",
            ),
        )
        return RunPlan.Kind.COMPLEMENT
    }

    /** The base, from `-Dyoriwake.base` or git, widened to the map's age, and the tree's drift since the capture. */
    private fun widening(mapDir: File): RunPlan.Widening {
        val base = session.userProperties.getProperty(SettingNames.BASE)?.let { ChangeDetection.Base(it, "-D${SettingNames.BASE}") }
            ?: otherwiseAgainst
            ?: defaultBase()
            ?: ChangeDetection.Base(
                "HEAD",
                "no branch base found, so the working tree only -- every run will be a full run until you pass " +
                    "-D${SettingNames.BASE}=<ref> (in CI, the pull request base or the commit you are comparing against)",
            )
        val stampAge = widenToMapAge(
            base, readCaptureStamp(mapDir), File(mapDir, AgentContract.MAP_SCHEMA_VERSION_FILE).isFile,
            droppedInclude(mapDir),
        ) { a, b ->
            if (a.startsWith("-") || b.startsWith("-")) null
            else git.run(listOf("merge-base", "--end-of-options", a, b))?.firstOrNull()?.takeIf(String::isNotBlank)
        }
        // Only for a map whose stamp stands; the drift is the part of the map's age a commit cannot state.
        val drift = if (stampAge is MapAge.Known) {
            // As the capture's start snapshot excluded them: build output and the maps themselves.
            val excluded = WorkingTree.excluded(root, session.allProjects.map { it.build.directory }) + Recording.BUILD_STATE
            WorkingTree.drift(root, mapDir, excluded)
        } else {
            null
        }
        val age = (drift as? WorkingTree.Drift.Unknown)?.let { MapAge.Unknown(it.kind, it.reason) } ?: stampAge
        return RunPlan.Widening(age, drift, base)
    }

    private fun flag(name: String): Boolean =
        session.userProperties.getProperty(name)?.let { Settings.parseFlag(name, it) } ?: false

    /** The test JVM's answers go into its run file; Maven runs no action of the build's after this. */
    private inner class Host(
        override val name: String,
        private val properties: Properties,
        private val shown: (String) -> String,
    ) : SelectingStep.Host {
        var refused = false
            private set

        override fun lifecycle(line: String) = log.info(RelatedRender.beside(shown(line)))

        override fun warn(line: String) = log.warn(RelatedRender.beside(shown(line)))

        override fun refuse(kind: RefusalKind, reason: String) {
            refused = true
            properties.setProperty(AgentContract.SELECT_PROPERTY, "false")
            properties.setProperty(AgentContract.REFUSED_PROPERTY, reason)
            properties.setProperty(AgentContract.REFUSED_KIND_PROPERTY, kind.token)
        }

        override fun property(name: String, value: String) {
            properties.setProperty(name, value)
        }

        override fun handOver(compared: Map<String, String>, leftOutUnder: Map<String, String>): Boolean = true

        override fun captureNothing() {
            properties.setProperty(AgentContract.RECORDS_DIR_PROPERTY, "")
            properties.setProperty(AgentContract.LOADED_DIR_PROPERTY, "")
        }

        override fun flag(name: String) = "-D$name"

        override val explain = packaged("explain")

        override val fetchMaps = packaged("fetch-map")

        // The run file's answer, so the fork and this step cannot disagree.
        override val optimistic: Boolean
            get() = properties.getProperty(AgentContract.MODE_PROPERTY) == Strictness.OPTIMISTIC.token()
    }
}

/** `-Dyoriwake.trustedMaps=<file>`'s digests by map directory name, or null when it is not set; see [Selection.trusted]. */
internal fun trustedMaps(session: MavenSession, root: File): Map<String, String>? {
    val path = session.userProperties.getProperty(SettingNames.TRUSTED_MAPS) ?: return null
    val flag = "-D${SettingNames.TRUSTED_MAPS}=$path"
    val file = File(path).let { if (it.isAbsolute) it else File(root, path) }
    val text = runCatching { file.readText() }.getOrElse {
        throw MavenExecutionException("[yoriwake] $flag: $file cannot be read.", null as Throwable?)
    }
    return try {
        MapProvenance.parseTrustedList(text, flag)
    } catch (malformed: IllegalArgumentException) {
        throw MavenExecutionException(malformed.message, null as Throwable?)
    }
}
