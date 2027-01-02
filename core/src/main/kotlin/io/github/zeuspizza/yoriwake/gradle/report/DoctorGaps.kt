package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.AlwaysRun
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.bytecode.QueryScan
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.JavaAgents
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.ValueDigests
import io.github.zeuspizza.yoriwake.gradle.change.KeptSources
import io.github.zeuspizza.yoriwake.gradle.change.LooseSources
import io.github.zeuspizza.yoriwake.gradle.change.NotRead
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.report.Doctor.Finding
import java.io.File

/**
 * Which known gaps this build shows: for each catalog setting that closes one
 * ([SettingsCatalog.Entry.closes]), the detector that reads the evidence that setting would change
 * this build's outcome. The doctor offers a closing setting only on that evidence, and never when
 * the setting is already at its closing value.
 */
internal object DoctorGaps {

    /** Stands among [Evidence.roots] for a place only a run would show. No path of a commit lies under it. */
    const val UNTOLD_ROOT = "*"

    /**
     * What the tasks a Gradle test task depends on get to read after a run asked which modules they read:
     * [actions], those the build adds before a task's own, by task; [modules], by task the paths of those
     * a listener of the task graph gave it. [unread] says why it could not be told, when it could not.
     */
    data class LateInputs(
        val actions: List<String> = emptyList(), val modules: Map<String, List<String>> = emptyMap(), val unread: String? = null,
    ) : java.io.Serializable

    /** What a detector found: the evidence the gap applies here, or why it could not tell. */
    sealed interface Outcome

    /**
     * [sentence] says where the build shows the gap, [details] lists what it found, [roots] the
     * root-relative directories (or files) it found it in, which its per-commit [Condition] reads,
     * [UNTOLD_ROOT] among them for one it cannot tell.
     * [cost] is what the setting costs here, where that is not what it costs elsewhere.
     */
    data class Evidence(
        val sentence: String, val details: List<String> = emptyList(), val roots: List<String> = emptyList(), val cost: String? = null,
    ) : Outcome

    /** The facts a detector needs could not be read: [what] could not be checked, because of [cause]. */
    data class Unread(val what: String, val cause: String) : Outcome

    /**
     * What a build-level detector reads: the CI files at the root, null when they could not be listed, and
     * the settings of the first task or module the doctor looks at, null when it looks at none.
     */
    class BuildGapFacts(val ci: List<Doctor.CiFile>?, val host: Doctor.Host, val settings: SettingValues? = null)

    /** One gap's detector, at the level its gap is read at. */
    sealed interface Detector {
        val level: SettingsCatalog.Level

        class Task(val detect: (Doctor.TaskFacts) -> Outcome?) : Detector {
            override val level get() = SettingsCatalog.Level.TASK
        }

        class Build(val detect: (BuildGapFacts) -> Outcome?) : Detector {
            override val level get() = SettingsCatalog.Level.BUILD
        }
    }

    /** Every closing entry's detector; a test holds the keys to the catalog's closing entries both ways. */
    val DETECTORS: Map<SettingsCatalog.Entry<*>, Detector> = mapOf(
        SettingsCatalog.pathIgnoreNodeStrict to Detector.Task(::nodeProjects),
        SettingsCatalog.pathIgnoreDefaults to Detector.Task(::nestedBuilds),
        SettingsCatalog.trustedMaps to Detector.Build(::unvettedMaps),
        SettingsCatalog.loadedClassesStrict to Detector.Task(::outsideProcesses),
        SettingsCatalog.normalizationStrict to Detector.Task(::normalized),
        SettingsCatalog.nativeReviewedStrict to Detector.Task(::reviewedNatives),
        SettingsCatalog.editedTestClassStrict to Detector.Task(::discoveryHooks),
        SettingsCatalog.otherModulesStrict to Detector.Task(::otherModules),
        SettingsCatalog.secondEditStrict to Detector.Task(::secondEdits),
        SettingsCatalog.ideStateStrict to Detector.Task(::ideStateReads),
        SettingsCatalog.lineEndingsStrict to Detector.Task(::convertedResources),
        SettingsCatalog.javaAgentStrict to Detector.Task(::javaAgents),
        SettingsCatalog.nestedLauncherStrict to Detector.Task(::deactivatedListener),
        SettingsCatalog.wrappedActionsStrict to Detector.Task(::wrappedActions),
        SettingsCatalog.buildOutputStrict to Detector.Task(::buildOutputReads),
        SettingsCatalog.aliasReadsStrict to Detector.Task(::innerAliases),
        SettingsCatalog.jvmArgumentsStrict to Detector.Task(::jvmOptions),
        SettingsCatalog.zoneAndLocaleStrict to Detector.Task(::machineZone),
        SettingsCatalog.environmentReadsStrict to Detector.Task(::environmentReads),
        SettingsCatalog.doFirstEnvironmentStrict to Detector.Task(::doFirstActions),
        SettingsCatalog.complementStampStrict to Detector.Build(::unstampedComplements),
        SettingsCatalog.attributeReadsStrict to Detector.Task(::attributeQueries),
        SettingsCatalog.jdkInternalsStrict to Detector.Task(::jdkInternals),
    )

    /**
     * Whether a gap's case came up in one commit: the paths of [changed] that lie under a root the
     * detector found ([Evidence.roots]), none when it did not come up.
     */
    fun interface Condition {
        fun matched(evidence: Evidence, changed: List<String>): List<String>
    }

    private val UNDER_A_ROOT = Condition { evidence, changed ->
        changed.filter { path -> evidence.roots.any { root -> path == root || path.startsWith("${root.trimEnd('/')}/") } }
    }

    /**
     * The per-commit condition of each gap whose case a commit's changed paths show, by gap token;
     * `--gap-history` counts the commits that meet it. A test holds every closing token to one of
     * these or to [NOT_PER_COMMIT].
     */
    val CONDITIONS: Map<String, Condition> = mapOf(
        SettingsCatalog.pathIgnoreNodeStrict.closes!!.token to UNDER_A_ROOT,
        SettingsCatalog.pathIgnoreDefaults.closes!!.token to UNDER_A_ROOT,
        SettingsCatalog.editedTestClassStrict.closes!!.token to UNDER_A_ROOT,
        SettingsCatalog.otherModulesStrict.closes!!.token to UNDER_A_ROOT,
        // Its roots are the files themselves.
        SettingsCatalog.ideStateStrict.closes!!.token to
            Condition { evidence, changed -> changed.filter { it in evidence.roots } },
    )

    /** Why a gap's case cannot be told from a commit's changed paths, by gap token. */
    val NOT_PER_COMMIT: Map<String, String> = mapOf(
        SettingsCatalog.trustedMaps.closes!!.token to "every pull-request run restores the map",
        SettingsCatalog.complementStampStrict.closes!!.token to
            "a commit's paths do not show what differs between the job that selects and the one that complements it",
        SettingsCatalog.loadedClassesStrict.closes!!.token to
            "a commit's paths do not show whether a process outside the test JVMs loads a changed class",
        SettingsCatalog.normalizationStrict.closes!!.token to
            "what the normalization leaves out is a file the build writes, which a commit's paths do not show; " +
                "a changed resource of the sources counts by its own path, ignored or not, unless notReadByTests lists it",
        SettingsCatalog.nativeReviewedStrict.closes!!.token to
            "a commit's paths do not show whether a reviewed native library reads a changed class or file",
        SettingsCatalog.secondEditStrict.closes!!.token to
            "the case is a second edit before a commit, which no commit's paths show",
        SettingsCatalog.lineEndingsStrict.closes!!.token to
            "a commit's paths do not show which checkout the map or selection record comes from",
        SettingsCatalog.javaAgentStrict.closes!!.token to
            "a commit's paths do not show what a Java agent rewrites",
        SettingsCatalog.nestedLauncherStrict.closes!!.token to
            "a commit's paths do not show whether a test starts a JUnit launcher",
        SettingsCatalog.wrappedActionsStrict.closes!!.token to
            "a commit's paths do not show what a wrapper around the test task's actions does",
        SettingsCatalog.buildOutputStrict.closes!!.token to
            "a file under a build directory is no commit's, so its paths do not show when one changed",
        SettingsCatalog.aliasReadsStrict.closes!!.token to
            "a commit's paths do not show the mounts and drives of the machine its tests run on",
        SettingsCatalog.doFirstEnvironmentStrict.closes!!.token to
            "a commit's paths do not show what the build's own actions set as they run",
        SettingsCatalog.environmentReadsStrict.closes!!.token to
            "a commit's paths do not show the environment a run is given",
        SettingsCatalog.zoneAndLocaleStrict.closes!!.token to
            "a commit's paths do not show the time zone or locale of the machine a run is on",
        SettingsCatalog.jvmArgumentsStrict.closes!!.token to
            "a commit's paths do not show the options a run's machine or command line gives the test JVM",
        SettingsCatalog.attributeReadsStrict.closes!!.token to
            "a commit's paths do not show whether a test only asks after a changed file",
        SettingsCatalog.jdkInternalsStrict.closes!!.token to
            "a commit's paths do not show whether a test reaches a changed class through the JDK's internals",
    )

    /**
     * A level's closes and the facts its detectors could not read, as `not-checked` findings, with
     * each close's evidence by gap token.
     */
    class Found(val closes: List<Finding>, val notChecked: List<Finding>, val evidence: Map<String, Evidence> = emptyMap())

    /** The task-level gaps [facts] shows, none for a task a run declines. */
    fun task(facts: Doctor.TaskFacts): Found {
        if (facts.declined) return Found(emptyList(), emptyList())
        return collect(SettingsCatalog.Level.TASK, facts.host) { entry, detector ->
            if (closed(entry, facts.settings)) null else (detector as Detector.Task).detect(facts)
        }
    }

    fun build(facts: BuildGapFacts): Found = collect(SettingsCatalog.Level.BUILD, facts.host) { entry, detector ->
        if (facts.settings?.let { closed(entry, it) } == true) null else (detector as Detector.Build).detect(facts)
    }

    private fun <T> closed(entry: SettingsCatalog.Entry<T>, settings: SettingValues): Boolean =
        entry.closes?.closed(settings[entry]) == true

    private fun collect(
        level: SettingsCatalog.Level,
        host: Doctor.Host,
        detect: (SettingsCatalog.Entry<*>, Detector) -> Outcome?,
    ): Found {
        val closes = mutableListOf<Finding>()
        val unread = mutableListOf<Finding>()
        val evidence = LinkedHashMap<String, Evidence>()
        SettingsCatalog.ENTRIES.forEach { entry ->
            val gap = entry.closes ?: return@forEach
            if (gap.level != level) return@forEach
            val detector = DETECTORS[entry] ?: return@forEach
            when (val outcome = runCatching { detect(entry, detector) }.getOrElse { Unread(entry.name, it.toString()) }) {
                null -> Unit
                is Unread -> unread += Doctor.notChecked(outcome.what, outcome.cause)
                is Evidence -> closes += Finding(
                    Doctor.Token.CLOSES_GAP.token, Doctor.Severity.INFO,
                    "${entry.name} closes a gap: ${if (host == Doctor.Host.MAVEN) gap.whyOnMaven else gap.why}",
                    remedy = outcome.cost ?: gap.cost,
                    details = listOf(outcome.sentence) + outcome.details,
                    line = if (level == SettingsCatalog.Level.TASK) Doctor.settingLine(entry, gap.shown, host) else null,
                    setting = entry.name,
                    gap = gap.token,
                ).also { evidence[gap.token] = outcome }
            }
        }
        return Found(closes, unread.distinct(), evidence)
    }

    /**
     * Which of the given root-relative paths a compiled class on [classpath] names by its file name,
     * as a selecting run asks before leaving a path out ([PathIgnore.apply]).
     */
    fun namedInClasses(
        classpath: Collection<File>, buildDirs: Collection<String>, testOutputs: Collection<File>, rootDir: File,
    ): (Collection<String>) -> Set<String>? {
        val artifacts by lazy { TaskArtifacts(classpath, buildDirs, testOutputs) }
        return { candidates ->
            // As a run, which asks so of files alone: a directory's name or a tool's is in too many classes.
            val (files, others) = candidates.partition { LetterCase.of(rootDir).ignored() && File(rootDir, it).isFile }
            artifacts.pathsNamedInClasses(others, TaskArtifacts.Naming.FILE_NAME) +
                artifacts.pathsNamedInClasses(files, TaskArtifacts.Naming.FILE_NAME, ignoringCase = true)
        }
    }

    /** Whether the task runs code in JVMs the agent cannot see, as a selecting run tells it. */
    fun unobservedJvms(classpath: Collection<File>, buildDirs: Collection<String>, testOutputs: Collection<File>): () -> Boolean =
        { TaskArtifacts(classpath, buildDirs, testOutputs).runsCodeInUnobservedJvms() }

    /** The tracked paths the detectors read: one per directory, every IDE file, and every class source under no `src`. */
    class Tracked(val dirs: List<String>, val ideFiles: List<String>, val sources: List<String> = emptyList())

    /** What is tracked below the directory [git] runs in, or null when git could not list it. */
    fun tracked(git: io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.Runner): Tracked? =
        git.run(listOf("-c", "core.quotePath=false", "ls-files"))?.let { Tracked(perDirectory(it), it.filter(NotRead::isIdeState), it.filter(LooseSources::shaped)) }

    /**
     * The tracked files under [roots], root-relative directories, that git keeps with `\n` and this
     * checkout holds with `\r\n`, except files `.gitattributes` pins (`eol=`, `-text`), which every
     * checkout writes alike, and git's own files, which no build copies. Null when git could not say.
     */
    fun convertedText(git: io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.Runner, roots: Collection<String>): List<String>? {
        // No path at all would list the whole repository.
        if (roots.isEmpty()) return emptyList()
        val command = listOf("-c", "core.quotepath=off", "--literal-pathspecs", "ls-files", "--eol", "--")
        val listed = git.run(command + roots.map { it.ifEmpty { "." } }) ?: return null
        // `i/<index> w/<working tree> attr/<attributes>`, a tab, the path.
        return listed.mapNotNull { line ->
            val (index, workingTree, attributes) = line.substringBefore('\t').split(WHITESPACE, limit = 3)
                .takeIf { it.size == 3 && '\t' in line } ?: return@mapNotNull null
            val pinned = "eol=" in attributes || "-text" in attributes
            line.substringAfter('\t')
                .takeIf { index == "i/lf" && workingTree in CRLF_HERE && !pinned && it.substringAfterLast('/') !in GIT_FILES }
        }.distinct().sorted()
    }

    private val WHITESPACE = Regex("\\s+")

    /** A file with `\r\n` on some lines only, as an editor may leave it, compares with them aside too. */
    private val CRLF_HERE = setOf("w/crlf", "w/mixed")

    private val GIT_FILES = setOf(".gitattributes", ".gitignore")

    /** One path per directory of [tracked], root-relative paths: the defaults are matched by directory. */
    fun perDirectory(tracked: List<String>): List<String> =
        tracked.filter { '/' in it }.groupBy { it.substringBeforeLast('/') }.map { (_, paths) -> paths.min() }.sorted()

    private const val PATHS_UNREAD = "Whether a default of pathIgnore leaves out a file a test reaches"

    /**
     * The change set a selecting run keeps from [paths] under [declaration], with the run's own
     * protections and its task-input gate. The map's read evidence is taken as complete: a map not
     * recorded yet would hide the gap that opens once it is.
     */
    private fun applied(facts: Doctor.TaskFacts, paths: List<String>, declaration: PathIgnore.Declaration): PathIgnore.Applied =
        PathIgnore.gated(
            PathIgnore.apply(paths, declaration, { facts.handed }, facts.namedInClasses),
            { true },
            { facts.taskInputs },
        )

    /** [find] over the tracked paths and the run's declaration, when the host read them. */
    private fun withPaths(facts: Doctor.TaskFacts, find: (List<String>, PathIgnore.Declaration) -> Outcome?): Outcome? {
        facts.pathIgnoreUnread?.let { return Unread(PATHS_UNREAD, it) }
        val paths = facts.trackedDirs ?: return null
        val declaration = facts.pathIgnore ?: return null
        return find(paths, declaration)
    }

    /**
     * A Node project the defaults leave out that `pathIgnoreNodeStrict` would keep: a compiled class
     * names `node` and none names another Node tool.
     */
    private fun nodeProjects(facts: Doctor.TaskFacts): Outcome? = withPaths(facts) { paths, declaration ->
        fun leftOut(d: PathIgnore.Declaration) = applied(facts, paths, d).ignored
            .filter { it.default && it.entry == PathIgnore.NODE_PROJECT }
            .mapNotNullTo(sortedSetOf()) { PathIgnore.nodeProjectRoot(it.path, d) }
        val roots = leftOut(declaration) - leftOut(declaration.withNodeStrict(true))
        if (roots.isEmpty()) null else Evidence(
            "${roots.joinToString(", ") { "$it/" }} ${if (roots.size == 1) "is a Node project" else "are Node projects"} " +
                "the defaults leave out, and a compiled class of this task names `node`",
            roots = roots.toList(),
        )
    }

    /** A build kept beside this one that the defaults leave out, with no test-task input putting them back. */
    private fun nestedBuilds(facts: Doctor.TaskFacts): Outcome? = withPaths(facts) { paths, declaration ->
        val roots = applied(facts, paths, declaration).ignored
            .filter { it.default && it.entry == PathIgnore.NESTED_BUILD }
            .mapNotNullTo(sortedSetOf()) { it.nestedRoot }
        if (roots.isEmpty()) null else Evidence(
            "${roots.joinToString(", ") { "$it/" }} ${if (roots.size == 1) "is a build" else "are builds"} this one " +
                "neither includes nor builds, which no compiled class names and the test task is not handed; until " +
                "a map records every test JVM's reads, a run keeps its files anyway",
            roots = roots.toList(),
        )
    }

    /**
     * A CI file that runs the build on pull requests and restores the map by a cache step of its
     * own, with no trusted-maps list: the action passes one on pull requests itself.
     */
    private fun unvettedMaps(facts: BuildGapFacts): Outcome? {
        val ci = facts.ci ?: return null
        val restoring = ci.filter { it.runsBuild && it.cachesMap && !it.viaAction && !it.trustsMaps }
        val files = restoring.filter { it.pullRequests == true }
        if (files.isEmpty()) {
            val unknown = restoring.filter { it.pullRequests == null }
            return if (unknown.isEmpty()) null else Unread(
                "Whether ${unknown.joinToString(", ") { it.path }} restores the map on pull requests without a trusted list",
                "the doctor reads pull-request triggers on GitHub and GitLab only",
            )
        }
        return Evidence(
            "${files.joinToString(", ") { it.path }} ${if (files.size == 1) "restores" else "restore"} the map on pull " +
                "requests with no trusted list",
            listOfNotNull(
                "write the list from the map digests a default-branch run records, and pass " +
                    "${facts.host.flag}${SettingsCatalog.trustedMaps.property}=<file> on pull-request runs only",
                "on GitHub Actions, zeuspizza/yoriwake-action does this itself".takeIf { facts.host.action && ci.any { it.github } },
                "see ${Doctor.REFERENCE}#who-can-write-the-map-you-restore",
            ),
        )
    }

    /** A CI file that runs a complement whose stamp leaves out what the two jobs can differ in. */
    private fun unstampedComplements(facts: BuildGapFacts): Outcome? {
        val files = facts.ci.orEmpty().filter { it.runsBuild && it.complementsUnstamped }
        return if (files.isEmpty()) null else Evidence(
            "${files.joinToString(", ") { it.path }} ${if (files.size == 1) "runs" else "run"} a complement, which compares " +
                "neither the working directory, the variables tests read nor the untracked files they read by path with the " +
                "selecting run's",
            listOf("pass ${facts.host.flag}${SettingsCatalog.complementStampStrict.property} to both the selecting and the complement run"),
        )
    }

    /**
     * A process outside the test JVMs the tests may call, which can load the build's classes where
     * no test JVM does: a task or execution the host runs before the tests that starts one, or
     * Testcontainers on the classpath.
     */
    private fun outsideProcesses(facts: Doctor.TaskFacts): Outcome? {
        val found = facts.hostEvidence[SettingsCatalog.loadedClassesStrict.closes!!.token].orEmpty() +
            listOfNotNull("Testcontainers is on the test runtime classpath".takeIf { facts.scan?.testcontainers == true })
        if (found.isEmpty() && facts.tasksBeforeUnread) {
            return Unread("Whether a task before these tests starts a process of its own", "the tasks they depend on could not be listed")
        }
        return if (found.isEmpty()) null else Evidence(
            "the tests may call a process outside the test JVMs, which can load a class of the build no test JVM loads",
            found,
        )
    }

    /** A runtime classpath normalization the build declares, whose ignores a selecting run honours. */
    private fun normalized(facts: Doctor.TaskFacts): Outcome? {
        val ignores = facts.hostEvidence[SettingsCatalog.normalizationStrict.closes!!.token].orEmpty()
        return if (ignores.isEmpty()) null else Evidence(
            "a change to only what the build's runtime classpath normalization ignores runs no test, even one that reads it",
            ignores,
        )
    }

    /** A reviewed native library on the test runtime classpath, which narrows as its review allows. */
    private fun reviewedNatives(facts: Doctor.TaskFacts): Outcome? {
        val reviewed = facts.scan?.natives.orEmpty()
            .filter { it.verdict.standing == io.github.zeuspizza.yoriwake.agent.capture.ReviewedLibraries.Standing.REVIEWED }
            .map { "${it.fileName} in ${it.holder}" }.distinct()
        return if (reviewed.isEmpty()) null else Evidence(
            "the test runtime classpath ships ${if (reviewed.size == 1) "a reviewed native library" else "reviewed native libraries"}, " +
                "whose loads narrow as the review allows",
            reviewed,
        )
    }

    /** A dependency jar's code JUnit hands every test class at discovery: a launcher listener, a filter or a class orderer. */
    private fun discoveryHooks(facts: Doctor.TaskFacts): Outcome? {
        val hooks = facts.scan?.discoveryHooks.orEmpty()
        return if (hooks.isEmpty()) null else Evidence(
            "a jar on the test runtime classpath registers code JUnit hands every test class during discovery, which " +
                "an edited test class can reach unseen",
            hooks,
            roots = facts.testSourceDirs,
        )
    }

    /** Test classes that query a file's attributes and name a class file, a classes directory or a source root. */
    private fun attributeQueries(facts: Doctor.TaskFacts): Outcome? {
        val asking = facts.attributeQueries() ?: return Unread("Whether a test asks a class file's size or existence", "the task's test classes could not be read")
        return if (asking.isEmpty()) null else Evidence(
            "a test class of this task asks after a file's size, time or existence and names class or source files, which " +
                "it depends on unseen where it does not open them",
            listOf(asking.take(5).joinToString() + if (asking.size > 5) ", and ${asking.size - 5} more" else ""),
        )
    }

    /** What the map's test JVMs were let into of the JDK's loading internals; none without a map. */
    private fun jdkInternals(facts: Doctor.TaskFacts): Outcome? {
        val reached = facts.jdkInternals() ?: return Unread(
            "Whether a test reaches a class through the JDK's class- or library-loading internals", "the map holds no record of it, as one an older yoriwake wrote; run the tests once without selecting, then the doctor again",
        )
        return if (reached.isEmpty()) null else Evidence(
            "a test JVM of the last recording was let into the JDK's class- or library-loading internals, which reach a " +
                "class by calls the capture does not see",
            reached.take(5) + if (reached.size > 5) listOf("and ${reached.size - 5} more test classes") else emptyList(),
        )
    }

    /** Another module's file the task reaches with no path a run could see: named in a class, or read by a task before it. */
    private fun otherModules(facts: Doctor.TaskFacts): Outcome? {
        val named = namedModules(facts)
        val late = lateInputs(facts)
        if (named is Evidence && late is Unread) return named.copy(details = named.details + "${late.what} could not be checked: ${late.cause}")
        if (named !is Evidence || late !is Evidence) return late.takeIf { it is Evidence } ?: named ?: late
        return named.copy(
            details = named.details + late.sentence + late.details,
            roots = (named.roots + late.roots).distinct(),
        )
    }

    /** What a task before the tests gets to read after a run asked which modules it reads. */
    private fun lateInputs(facts: Doctor.TaskFacts): Outcome? {
        val late = facts.lateInputs ?: return null
        late.unread?.let { return Unread("Whether a task before these tests gets another module's files late", it) }
        val action = "an action the build or a plugin adds before a task's own (`doFirst`), on a task these tests depend on, may give it a file " +
            "of another module to read. A run has asked by then, and leaves out a change to that file. If the action reads no other module, " +
            "this setting is not needed for it"
        val listener = "a listener of the task graph (`taskGraph.whenReady`) gives a task these tests depend on files of another module. " +
            "It runs after a run has asked, which leaves out a change to them"
        val given = late.modules.map { (task, modules) -> "$task may read ${firstOf(modules)}" }
        val dirs = facts.moduleDirs.filterValues { path -> late.modules.values.any { path in it } }.keys.sorted()
        return when {
            late.actions.isEmpty() && given.isEmpty() -> null
            late.actions.isEmpty() -> Evidence(listener, given, roots = dirs)
            // Which module the action reads only shows as it runs.
            else -> Evidence(action, listOf(firstOf(late.actions)) + if (given.isEmpty()) emptyList() else listOf(listener) + given, roots = dirs + UNTOLD_ROOT)
        }
    }

    /**
     * Other modules whose directory a compiled class of the task names, as a test does that joins a
     * module's path from single names: their changed files a selecting run leaves out where the
     * task can neither load nor name the file itself. On Maven those are its POM and the files under
     * its `src/`; any other counts.
     */
    private fun namedModules(facts: Doctor.TaskFacts): Outcome? {
        val modules = facts.hostEvidence[SettingsCatalog.otherModulesStrict.closes!!.token].orEmpty()
        if (modules.isEmpty()) return null
        val named = facts.namedInClasses(modules)?.sorted()
            ?: return Unread("Whether a class names another module's directory", "the task's classes could not be read")
        val maven = facts.host == Doctor.Host.MAVEN
        return if (named.isEmpty()) null else Evidence(
            if (maven) {
                "a class of these tests names the directory of another module: a selecting run leaves out a change to that " +
                    "module's POM, or to a file under its `src/`, where these tests can neither load nor name the file itself"
            } else {
                "a compiled class of this task names the directory of another module, whose changed files, in and " +
                    "outside its `src/`, a selecting run leaves out where the task can neither load nor name the file itself"
            },
            listOf(firstOf(named)),
            roots = if (maven) named.flatMap { listOf("$it/src", "$it/pom.xml") } else named,
        )
    }

    /**
     * In a build of several modules, a test that runs whatever changed, or one the map records reading another module's
     * class source: a second edit of such a source leaves the task up to date. Not under `otherModulesStrict`, whose
     * key holds each such file.
     */
    private fun secondEdits(facts: Doctor.TaskFacts): Outcome? {
        if (facts.host == Doctor.Host.MAVEN || facts.moduleDirs.values.distinct().size < 2 || facts.settings[SettingsCatalog.otherModulesStrict]) return null
        val own = facts.taskPath.substringBeforeLast(':').ifEmpty { ":" }
        fun ofOthers(paths: Collection<String>) = KeptSources.among(paths, facts.moduleDirs, own)
        // An empty root project beside the one with the code has no source to edit.
        if (facts.trackedDirs?.let(::ofOthers)?.isEmpty() == true) return null
        val read = ofOthers(facts.mapReads().orEmpty().distinct())
        val found = listOfNotNull(facts.runsWhateverChanged(), read.takeIf { it.isNotEmpty() }?.let { "a test JVM of the last recording read ${firstOf(it)}" })
        return if (found.isEmpty()) null else Evidence(
            "if a test of this task reads another module's source, a second edit of it before a commit leaves the task up to date, and the test does not run",
            found,
        )
    }

    /** Why a test of the map at [mapDir] runs whatever changed, pinned by [alwaysRun] or a tag in [testOutputs] among them; null where none is known to. */
    fun runsWhateverChanged(mapDir: File, alwaysRun: List<String>, testOutputs: Collection<File>): String? {
        if (MapReader.noMap(mapDir)) return null
        val none = mapOf(
            AgentContract.SELECT_PROPERTY to "true", AgentContract.ACCOUNTED_PROPERTY to "true", AgentContract.CHANGED_CLASSES_PROPERTY to "",
            AgentContract.ABSENCE_PROVABLE_PROPERTY to "", AgentContract.ALWAYS_RUN_PROPERTY to alwaysRun.joinToString(","),
        )
        val decision = FilterRule.decisionFrom({ none[it] }, mapDir, null)
        // A map that cannot be used says nothing of its tests.
        if (decision.isFullRun) return null
        if (decision.selectedCount() > 0) return "${decision.selectedCount()} recorded test(s) run whatever changed, as none of them is known to pass or to cover a class"
        QueryAnswer.pinned({ none[it] }, decision, MapReader.read(mapDir).entries().map { it.testId() })?.let { return "$it runs whatever changed" }
        if (AlwaysRun.from(alwaysRun.joinToString(",")).hasAnnotations()) return "alwaysRun names an annotation, whose tests run whatever changed"
        return "a test class holds the ${AlwaysRun.TAG} tag".takeIf { QueryScan.declared(testOutputs)?.alwaysRun == true }
    }

    /**
     * Committed IDE files the map records a test JVM reading, whose change a selecting run leaves
     * out. A map that records every file read (`*`) says nothing of these in particular.
     */
    private fun ideStateReads(facts: Doctor.TaskFacts): Outcome? {
        val files = facts.hostEvidence[SettingsCatalog.ideStateStrict.closes!!.token].orEmpty()
        if (files.isEmpty()) return null
        val reads = facts.mapReads() ?: return Unread(
            "Whether a test reads a committed IDE file (${firstOf(files)})", "no map here records what every test JVM read",
        )
        if (AgentContract.FIRST_TOUCH_ANY in reads) return null
        val letterCase = facts.pathIgnore?.let { LetterCase.of(it.rootDir) } ?: LetterCase.TOLD_APART
        val read = PathIgnore.readLocations(reads, files, letterCase).sorted()
        return if (read.isEmpty()) null else Evidence(
            "a test JVM of this task read a committed IDE file, whose change a selecting run leaves out",
            listOf(firstOf(read)),
            roots = read,
        )
    }

    /**
     * Tracked text resources this checkout holds with `\r\n` and another may not: the digests a map
     * or selection record keeps of their copies leave the line endings out.
     */
    private fun convertedResources(facts: Doctor.TaskFacts): Outcome? {
        val files = facts.convertedText()
            ?: return Unread("Whether git converts the line endings of this task's text resources", "git could not list them")
        return if (files.isEmpty()) null else Evidence(
            "git writes tracked text resources of this task with `\\r\\n` in this checkout (`core.autocrlf`, or its like); a map " +
                "or selection record from a checkout without it treats them as unchanged",
            listOf(firstOf(files)),
        )
    }

    /** Java agents the test JVM starts with besides yoriwake's, JaCoCo's and the reviewed ones, as the build configures them. */
    private fun javaAgents(facts: Doctor.TaskFacts): Outcome? {
        val (unnamed, agents) = facts.hostEvidence[SettingsCatalog.javaAgentStrict.closes!!.token].orEmpty()
            .partition { it.startsWith(JavaAgents.UNNAMED) }
        if (agents.isEmpty()) return if (unnamed.isEmpty()) null else Unread(
            "which Java agent the test JVM starts with",
            "its -javaagent names no jar; a property a build phase sets is known after that phase: run mvn package -DskipTests yoriwake:doctor",
        )
        return Evidence(
            "the test JVM starts with ${if (agents.size == 1) "a Java agent" else "Java agents"} yoriwake does not know, " +
                "which can rewrite JDK methods unseen",
            agents,
        )
    }

    /** A pattern that switches yoriwake's JUnit Platform listener off, on a task that runs on the Platform. */
    private fun deactivatedListener(facts: Doctor.TaskFacts): Outcome? {
        val found = facts.hostEvidence[SettingsCatalog.nestedLauncherStrict.closes!!.token].orEmpty()
        return if (found.isEmpty() || facts.framework != Audit.TaskFacts.PLATFORM) null else Evidence(
            "the build switches yoriwake's JUnit Platform listener off, so a launcher a test starts cannot be told from the task's own",
            found,
        )
    }

    /** Test task actions the build wrapped by the time the task graph was ready, yoriwake's own among them (Gradle only). */
    private fun wrappedActions(facts: Doctor.TaskFacts): Outcome? =
        if (facts.hostEvidence[SettingsCatalog.wrappedActionsStrict.closes!!.token].isNullOrEmpty()) null else Evidence(
            "the build wraps the test task's actions, yoriwake's last look at the task among them, so what the wrapper " +
                "sets or writes after it is not seen",
        )

    /** Files under a build directory, off the classpath, the map records a test JVM reading by path. */
    private fun buildOutputReads(facts: Doctor.TaskFacts): Outcome? {
        val files = facts.buildOutputReads()
            ?: return Unread("Whether a test reads a file under a build directory by its path", "no map here records what every test JVM read")
        return if (files.isEmpty()) null else Evidence(
            "a test JVM of this task read a file under a build directory that is not on its classpath, whose change a selecting run does not see",
            listOf(firstOf(files)),
        )
    }

    /** Mounts or drives of this machine that show a directory of the task's built classpath, or one around it. */
    private fun innerAliases(facts: Doctor.TaskFacts): Outcome? {
        val aliases = facts.innerAliases()
        return if (aliases.isEmpty()) null else Evidence(
            "this machine gives a directory of this task's classpath a second name, and a file a test reads through it is not " +
                "recorded as the project's; the machine that records the map may differ",
            listOf(firstOf(aliases)),
        )
    }

    /** Options the build gives the test JVM besides its system properties, or a variable the JVM takes options from. */
    private fun jvmOptions(facts: Doctor.TaskFacts): Outcome? {
        val options = facts.hostEvidence[SettingsCatalog.jvmArgumentsStrict.closes!!.token].orEmpty()
        return if (options.isEmpty()) null else Evidence(
            "the test JVM starts with options a selecting run does not compare with the recording's",
            listOf(firstOf(options)),
        )
    }

    /**
     * What [jvmOptions] says of the [arguments] the build gives the test JVM, agents of yoriwake and
     * JaCoCo left out, and of its [environment]: each cut at its `=` or `:`, as what follows can hold a secret.
     */
    fun jvmOptionsOf(arguments: List<String>, environment: Set<String>): List<String> = (
        arguments.filter { it.startsWith("-") && !it.startsWith("-D") }.map { argument ->
            argument.substringBefore('=').let { if (it.startsWith("-XX:")) it else it.substringBefore(':') }
        } + EnvironmentFingerprint.OPTION_VARIABLES.filter { it in environment }
        ).distinct()

    /** A test JVM whose time zone, or on Maven locale, nothing the build gives it sets. */
    private fun machineZone(facts: Doctor.TaskFacts): Outcome? {
        val left = facts.hostEvidence[SettingsCatalog.zoneAndLocaleStrict.closes!!.token].orEmpty()
        return if (left.isEmpty()) null else Evidence(
            "the tests take ${left.joinToString(" and ")} of the machine they run on, which a selecting run does not compare",
        )
    }

    /**
     * Variables the map's tests read by name that no run compares. Not one whose name is a secret's: without
     * a key the setting compares it only by whether it is set.
     */
    private fun environmentReads(facts: Doctor.TaskFacts): Outcome? {
        val names = facts.variableReads()
            ?: return Unread("Whether a test reads an environment variable the build does not list", "no map here records what every test JVM read")
        val include = facts.settings[SettingsCatalog.environmentInclude]
        val secret = ValueDigests.Protection(facts.settings[SettingsCatalog.secretNames], null)
        val read = names.filter { name ->
            name != AgentContract.ENV_READ_WHOLE && !EnvironmentFingerprint.listsVariable(name, include) &&
                secret.secretName(listOf(name), comparedBefore = false) == null
        }
        return if (read.isEmpty()) null else Evidence(
            "the tests read environment variables by name that environmentInclude does not list, so no selecting run compares them",
            listOf(firstOf(read)),
        )
    }

    /** An action or a listener the build or a plugin adds to the test task, which may set or write what no run compares. */
    private fun doFirstActions(facts: Doctor.TaskFacts): Outcome? {
        val listeners = facts.hostEvidence[SettingsCatalog.doFirstEnvironmentStrict.closes!!.token].orEmpty()
        val action = ownAction(facts) ?: return if (listeners.isEmpty()) null else Evidence(
            "the test task has a listener of the build's or a plugin's own, and an edit to a build file that changes only what it writes " +
                "for a test to read leaves that test out",
            listeners,
            cost = "a commit that changes a build file then runs every test of this task. Without the setting, write such a file in a " +
                "task the test task depends on instead",
        )
        return action.copy(details = action.details + listeners)
    }

    private fun ownAction(facts: Doctor.TaskFacts): Evidence? = facts.untrustedAction?.takeUnless { it.startsWith("Execute doLast") }?.let { action ->
        val ownType = action.startsWith("Execute executeTests")
        Evidence(
            if (ownType) "the test task's type has code of its own (`$action`), and what it sets for the test JVM no selecting run compares"
            else "the test task has an action of the build's or a plugin's own (`$action`), and what it sets for the test JVM no selecting run compares",
            cost = if (ownType) OWN_TYPE_COST else null,
        )
            // Another method of a test task type is asked before the comparison, not as the tests run.
            .takeUnless { action.startsWith("Execute executeTests") && !action.endsWith("overrides executeTests") }
    }

    private const val OWN_TYPE_COST =
        "every selecting run of this task then runs every test, whatever its type sets, so selection saves nothing here. " +
            "Without the setting it still leaves tests out, and one that depends on what the type sets is skipped when only that " +
            "changed. To have both, set it on the task or in a jvmArgumentProviders entry, with a type that overrides nothing"

    /** The first five of [names], and how many more there are. */
    private fun firstOf(names: List<String>): String =
        names.take(5).joinToString() + if (names.size > 5) ", and ${names.size - 5} more" else ""
}
