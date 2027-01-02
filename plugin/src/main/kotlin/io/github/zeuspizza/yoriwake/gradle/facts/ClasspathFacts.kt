package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.agent.select.LetterCase
import io.github.zeuspizza.yoriwake.gradle.YoriwakePlugin
import io.github.zeuspizza.yoriwake.gradle.capture.withoutKey
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathFiles
import io.github.zeuspizza.yoriwake.gradle.change.ClasspathScope
import io.github.zeuspizza.yoriwake.gradle.change.DigestMemo
import io.github.zeuspizza.yoriwake.gradle.wiring.HandedPaths
import io.github.zeuspizza.yoriwake.gradle.wiring.TestVariables
import io.github.zeuspizza.yoriwake.gradle.wiring.UnstorableValues
import io.github.zeuspizza.yoriwake.gradle.wiring.cacheDir
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.nio.file.Path

// What a task's classpath says about which modules a change can reach, held in
// configuration-cache-safe form.

/**
 * Everything the classpath rule needs, in a form a task action may hold: plain values and
 * providers only, because capturing a Project fails the build under the configuration cache.
 */
internal data class ClasspathFacts(
    override val rootDir: File,
    /** Repository-relative module directory to Gradle path, for every module in the build. */
    override val moduleDirs: Map<String, String>,
    /** Gradle path to build directory, so a classpath entry can be traced back to its module. */
    override val buildDirs: Map<String, String>,
    /**
     * Modules Gradle's resolution names; null means "could not be asked", not "none". The modules
     * the task reaches by [handed] and [closure] are added to it as [declaredModules] answers.
     */
    val declared: org.gradle.api.provider.Provider<Set<String>?>,
    /** Compile and annotation-processor classpaths, which the test runtime classpath omits. */
    val compileTime: org.gradle.api.file.FileCollection,
    /** The module under test, which is present whether or not it has produced output yet. */
    override val ownPath: String,
    /** This task's own compiled test classes, for the rule about changed test classes. */
    val testOutputs: org.gradle.api.file.FileCollection,
    /** The runtime classpath, held here because a Task reference cannot be configuration-cached. */
    val classpath: org.gradle.api.file.FileCollection,
    /**
     * The project's `jacoco.toolVersion`, absent when it cannot be read. Null only in tests of
     * other rules, which then leave JaCoCo's ceiling out.
     */
    val jacocoVersion: org.gradle.api.provider.Provider<String>? = null,
    /** The JaCoCo version whose agent captures the task's runs, absent when it is [jacocoVersion]'s. */
    val capturingJacocoVersion: org.gradle.api.provider.Provider<String>? = null,
    /** The test JVM's feature version as its launcher reports it, absent when nobody can tell. */
    val testJvm: org.gradle.api.provider.Provider<Int>? = null,
    /** A lower agent ceiling the task hands its test JVM, for tests on installed JDKs; else absent. */
    val agentCeiling: org.gradle.api.provider.Provider<String>? = null,
    /** Plain directories taken at configuration, so nothing resolves or reads a jar then. */
    override val dependencyHomes: Map<String, File> = emptyMap(),
    /** Gradle path to the project's build file, repository-relative. */
    override val buildFiles: Map<String, String> = emptyMap(),
    /** See [ClasspathView.handedPaths]; absent, or null here, when it cannot be told. */
    val handed: org.gradle.api.provider.Provider<HandedPaths>? = null,
    /** Set by [readingAtExecution] in place of [handed]; never stored. */
    private val handedNow: (() -> Set<File>?)? = null,
    /** See [ClasspathView.closureModules]; absent, or null here, when it cannot be told. */
    val closure: org.gradle.api.provider.Provider<Set<String>>? = null,
    /** What [closure] could not read before the tests' task ran; null beside no closure. */
    val closureLate: LateClosure? = null,
    /** The build's digests of transformed jars; null for a task that declares no use of the service. */
    val transformDigests: org.gradle.api.provider.Provider<TransformDigests>? = null,
    /** Module directory to its source sets ([ProjectFacts.sourceSets]); absent when it cannot be told. */
    val sourceSetLayouts: org.gradle.api.provider.Provider<Map<String, List<SourceSetLayout>>>? = null,
    /** This build's path in the build tree, which tells its projects from an included build's. */
    val buildPath: String = ":",
) : ClasspathView {
    override fun classpathFiles(): Set<File> = classpath.files

    /** The classpath for a task that does not depend on it, and so may run before the tasks that make it. */
    fun listedEarly(): Set<File> = checkNotNull(earlyFiles(classpath, now = true)) { "the test classpath could not be listed before it is built" }.files

    override fun sourceSets(): Map<String, List<SourceSetLayout>> = sourceSetLayouts.readOrNull() ?: emptyMap()

    override fun digestMemo(): DigestMemo? = transformDigests.memo()

    override fun testOutputFiles(): Set<File> = testOutputs.files

    /** Another suite's compile classpath is among them, whose tasks may not have run when this is asked. */
    override fun compileTimeFiles(): Set<File> {
        val early = checkNotNull(earlyFiles(compileTime, now = true)) { "the compile classpaths could not be listed" }
        return early.files + directoriesOf(early.projects.pathsIn(buildPath))
    }

    /** A file in each of [modules]' build directories, by which a rule that matches files finds the module. */
    private fun directoriesOf(modules: Set<String>): List<File> = modules.mapNotNull { buildDirs[it] }.map { File(it, "transformed") }

    /**
     * [declared] with the modules the task reaches by a path it hands its test JVM or a task it
     * depends on, as Maven counts the modules its fork values name; null when any part is unknown.
     */
    override fun declaredModules(): Set<String>? {
        val named = declared.getOrNull() ?: return null
        return named + (reachedModules() ?: return null)
    }

    override fun jacocoVersion(): String? = jacocoVersion?.let { it.readOrNull() ?: "" }

    override fun jacocoSetting(): String = "`jacoco.toolVersion`"

    override fun capturingJacocoVersion(): String? = capturingJacocoVersion.readOrNull() ?: jacocoVersion()

    override fun testJvm(): Int? = testJvm.readOrNull()

    override fun agentCeiling(): String? = agentCeiling.readOrNull()

    override fun handedPaths(): Set<File>? = if (handedNow != null) handedNow.invoke() else handed.readOrNull()?.now()

    /**
     * These facts for the action of [test] itself, which reads what the task hands its JVM as it runs,
     * where [classpathFacts] left that out. The directories of the [changed] files are known by name.
     */
    fun readingAtExecution(test: Test, changed: Collection<String>): ClasspathFacts {
        if (handed != null) return this
        val paths by lazy { runCatching { handedPaths(test, rootDir, moduleDirs, buildPath, changed) }.getOrNull() }
        return copy(handedNow = { paths })
    }

    override fun closureModules(): Set<String>? {
        val told = closure.readOrNull() ?: return null
        val late = closureLate ?: return told
        return late.modules(rootDir, moduleDirs, buildPath)?.let { told + it }
    }
}

/**
 * The files tasks before the tests read whose place only a value source tells, which may not be computed
 * before the configuration cache stored its entry ([foreignValueIn]).
 */
internal class LateClosure {
    /** Set once the task graph is ready, before the entry is stored. */
    var files: List<FileCollection> = emptyList()

    /** The modules that hold one of the [files], asked in a task's action; null when one cannot be read, and the closure is then unknown. */
    fun modules(rootDir: File, moduleDirs: Map<String, String>, buildPath: String): Set<String>? {
        if (files.isEmpty()) return emptySet()
        val directories = ModuleDirectories.of(rootDir, moduleDirs.keys)
        val read = files.map { earlyFiles(it, directories, now = true) ?: return null }
        return modulesHolding(read.flatMapTo(mutableSetOf()) { it.files }, rootDir, moduleDirs) +
            moduleDirs.values.intersect(read.flatMapTo(mutableSetOf()) { it.projects.pathsIn(buildPath) })
    }
}

/** A provider's value, or null when it is absent, unset or throws. */
private fun <T : Any> org.gradle.api.provider.Provider<T>?.readOrNull(): T? =
    this?.let { runCatching { it.orNull }.getOrNull() }

/**
 * Whether the change set touches anything this module does not own.
 *
 * Ownership is the longest matching module directory, as in [ClasspathScope], never a raw path
 * prefix: nested modules (`:a`, `:a:b`) would otherwise drop `:a:b`'s changes as off-classpath.
 * Every uncertainty answers true: a root project at the repository root, or a path no module owns.
 */
internal fun reachesOutsideModule(
    ownDir: String,
    ownPath: String,
    changedPaths: Collection<String>,
    moduleDirs: Map<String, String>,
): Boolean =
    ownDir.isEmpty() || changedPaths.map { it.normalizeSeparators() }.let { paths ->
        paths.any { ClasspathScope.ownerOf(it, moduleDirs)?.second != ownPath } ||
            // Another module below this one, whose directory the build spells in another letter case than git.
            DirectorySpelling(paths, LetterCase.IGNORED).of(moduleDirs).let { spelled -> paths.any { ClasspathScope.ownerOf(it, spelled)?.second != ownPath } }
    }

/**
 * `\` to `/` on every host, since a change set may come from another OS. A POSIX name that really
 * contains a backslash is misattributed, but git quotes such names rather than emitting them raw.
 */
internal fun String.normalizeSeparators(): String = replace('\\', '/')

/**
 * @param changedPaths the change set, used only to decide whether the expensive part is needed.
 *   Null means unknown and resolves the complete answer. Empty lets `declared` come back empty,
 *   which is safe only for callers whose facts never reach [modulesOnClasspath]. No default: the
 *   choice belongs at the call site.
 * @param storesHanded false leaves out what the task hands its test JVM, for an action of the task
 *   that reads it by [ClasspathFacts.readingAtExecution]: read here, the configuration cache would
 *   store the value of every environment variable of the build, secrets included.
 * @param reading how a task other than [test] may read of it what it hands its test JVM.
 */
internal fun classpathFacts(
    project: Project,
    test: Test,
    changedPaths: Collection<String>?,
    storesHanded: Boolean = true,
    reading: UnstorableValues? = null,
): ClasspathFacts {
    val memo = BuildMemo.of(project)
    // Counted, not timed: the walk inside `projectFacts` is timed, and nested timers would
    // overlap.
    memo?.count(YoriwakePlugin.CLASSPATH_FACTS_COUNTER)
    val facts = projectFacts(project, memo)
    val ownPath = project.path
    // What `declared` asks, for the facts read beside it; an empty change set reads none of them.
    val reaches = changedPaths == null || changedPaths.isNotEmpty() && reachesOutsideModule(
        project.projectDir.relativeTo(project.rootDir).invariantSeparatorsPath.trim('/'), ownPath, changedPaths, facts.moduleDirs,
    )
    val closureLate = LateClosure()
    return ClasspathFacts(
    rootDir = project.rootDir,
    moduleDirs = facts.moduleDirs,
    buildDirs = facts.buildDirs,
    // Resolved only when the change set reaches outside this module: Gradle resolves it while
    // storing the configuration-cache entry, which is the most expensive thing the selecting path
    // does. A smaller `declared` drops more changes, so ownership follows
    // [reachesOutsideModule].
    declared = project.provider {
        val ownDir = project.projectDir.relativeTo(project.rootDir).invariantSeparatorsPath.trim('/')
        // Null is unknown and resolves: `yoriwakeExplain` computes its change set in its own
        // action.
        if (changedPaths == null ||
            reachesOutsideModule(ownDir, ownPath, changedPaths, facts.moduleDirs)
        ) {
            withSourceRootModules(project, facts.moduleDirs, resolvedProjectDependencies(project))
        } else {
            emptySet()
        }
    },
    compileTime = project.files(
        project.provider {
            project.tasks.withType(org.gradle.api.tasks.compile.JavaCompile::class.java).flatMap { compile ->
                listOfNotNull(compile.classpath, compile.options.annotationProcessorPath)
            }
        }
    ),
    ownPath = ownPath,
    testOutputs = test.testClassesDirs,
    // Read when used: a build may set the task's classpath after this task is configured, and the run reads its last.
    classpath = project.files(java.util.concurrent.Callable { test.classpath }),
    jacocoVersion = project.provider {
        project.extensions.findByType(org.gradle.testing.jacoco.plugins.JacocoPluginExtension::class.java)?.toolVersion
    },
    capturingJacocoVersion = project.provider { io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap.versionFor(project) },
    // Absent, never thrown, when the launcher cannot be probed (an `executable` that is a script):
    // the configuration cache resolves this when it stores, and the test JVM then judges itself.
    testJvm = test.javaLauncher.let { launcher ->
        project.provider { runCatching { launcher.get().metadata.languageVersion.asInt() }.getOrNull() }
    },
    agentCeiling = test.systemProperties.let { properties ->
        project.provider { properties[io.github.zeuspizza.yoriwake.agent.contract.AgentContract.AGENT_ASM_CEILING_PROPERTY]?.toString() }
    },
    dependencyHomes = dependencyHomes(project),
    buildFiles = facts.buildFiles,
    // Read when the change set reaches outside this module, as `declared` is.
    // Absent, never thrown, when an input cannot be resolved: the configuration cache stores it.
    handed = when {
        !reaches -> project.provider { HandedPaths(emptySet()) }
        storesHanded -> {
            val read = { runCatching { storedHandedPaths(project, test, facts.moduleDirs) }.getOrNull() }
            reading?.reading(read) ?: project.provider(read)
        }
        else -> null
    },
    closure = if (reaches) dependencyClosure(project, test, facts, memo, closureLate) else project.provider { emptySet<String>() },
    closureLate = closureLate,
    buildPath = project.rootProject.buildTreePath,
    // Read when the change set reaches outside this module, as `declared` is: resolving every
    // source set's output may configure the tasks that compile it.
    sourceSetLayouts = project.provider {
        if (!reaches) emptyMap() else runCatching {
            facts.sourceSets.mapValues { (_, sets) -> sets.map { SourceSetLayout(it.name, it.sourceDirs, it.output.files.toList()) } }
        }.getOrNull()
    },
    )
}

/** What [test] hands its test JVM by path; see [ClasspathView.handedPaths]. */
internal fun handedPaths(test: Test, rootDir: File, moduleDirs: Map<String, String>, buildPath: String, changed: Collection<String> = emptyList()): Set<File> =
    HandedPlaces(rootDir, moduleDirs.keys, changed).let { places ->
        handedPathsButVariables(test, rootDir, moduleDirs, buildPath, places) + handedVariables(test, places)
    }

/** The paths [test] hands its test JVM in an argument, a system property, a variable or as its working directory, as it stands now. */
internal fun handedAtStart(test: Test, places: HandedPlaces): Set<File> = handedArguments(test, places) + handedVariables(test, places)

private fun handedArguments(test: Test, places: HandedPlaces): Set<File> =
    handedPathTokens(io.github.zeuspizza.yoriwake.gradle.capture.JvmArgFiles.expand(test.allJvmArgs, test.workingDir), test.workingDir, places) + test.workingDir

/** Without the key, which names no path. */
private fun handedVariables(test: Test, places: HandedPlaces): Set<File> =
    handedPathTokens(test.environment.withoutKey().values.map { it?.toString().orEmpty() }, test.workingDir, places)

/** [handedPaths] as another task may keep them: what a variable names is read when it is asked. */
internal fun storedHandedPaths(project: Project, test: Test, moduleDirs: Map<String, String>) = HandedPlaces(project.rootDir, moduleDirs.keys).let { places ->
    HandedPaths(
        handedPathsButVariables(test, project.rootDir, moduleDirs, project.rootProject.buildTreePath, places),
        TestVariables.of(project, test), test.workingDir, places,
    )
}

private fun handedPathsButVariables(test: Test, rootDir: File, moduleDirs: Map<String, String>, buildPath: String, places: HandedPlaces): Set<File> {
    // Asked in an action, or of a test task none of whose values must wait for one ([UnstorableValues]).
    val inputs = checkNotNull(earlyFiles(test.inputs.files, now = true)) { "the test task's inputs could not be listed" }
    // The classpath's own are told by its resolution; another input's by the project's directory.
    val others = (inputs.projects - checkNotNull(earlyFiles(test.classpath, now = true)) { "the test classpath could not be listed" }.projects)
        .pathsIn(buildPath)
    return handedArguments(test, places) + inputs.files +
        moduleDirs.filterValues { it in others }.keys.map(rootDir::resolve)
}

/**
 * The modules owning a task [test] depends on, directly or not, or one that runs before such a task by their
 * order alone ([DependencyClosures.orderedBefore]), those holding a file such a
 * task reads (a copy from a sibling's `src`), and those whose jar a transform rewrites for an input of
 * [test] or of such a task, as the task graph has them once it is ready: before
 * the configuration cache stores its entry, and never from a task action. A task not in the graph,
 * as the test task is when only `yoriwakeExplain` runs, was asked for its own dependencies before ([TaskLookups]).
 * Unset, so unknown, when the graph never becomes ready for it or a walk fails. What may not be read yet
 * goes into [late].
 */
internal fun dependencyClosure(
    project: Project,
    test: Test,
    facts: ProjectFacts,
    memo: BuildMemo?,
    late: LateClosure,
): org.gradle.api.provider.Provider<Set<String>> {
    val closure = project.objects.setProperty(String::class.java)
    closure.set(null as Iterable<String>?)
    val build = project.rootProject
    val rootDir = project.rootDir
    val moduleDirs = facts.moduleDirs
    val lookups = TaskLookups.of(project)
    val listener = facts.closures.add(project.gradle.taskGraph, { closure.set(it) }) { graph ->
        runCatching {
            val read = mutableSetOf<File>()
            val unread = mutableListOf<LateFiles>()
            // Here, not as the test task runs: loaded from the configuration cache's entry, a provider of a
            // transform's output no longer names the project it comes of.
            val transformed = transformedInputs(test).toMutableSet()
            val behind = producersOf(transformed.pathsIn(build.buildTreePath), build, graph)
            modulesDependedOn(test, build) { task ->
                if (task != test) {
                    val inputs = checkNotNull(earlyFiles(task.inputs.files, facts.moduleDirectories, unread, facts.readsNow)) { "the inputs of ${task.path} could not be listed" }
                    read += inputs.files
                    transformed += inputs.projects
                }
                lookups.dependencies(task, graph) +
                    if (task == test) behind + writersFor(test, facts.closures.orderedBefore(test, graph), graph, facts)
                    else facts.closures.orderedBefore(task, graph)
            }.also {
                // Gradle stores a function that holds its own task for that task alone, and a file of a transform loses its project's name.
                check(unread.all { late -> foreignValueIn(late.collection).let { it.source != null && !it.tied } }) { "a value source's files could not be kept for the tests' task" }
                late.files = unread.map(LateFiles::collection)
            } +
                modulesHolding(read, rootDir, moduleDirs) + moduleDirs.values.intersect(transformed.pathsIn(build.buildTreePath))
        }.getOrNull()
    }
    project.gradle.taskGraph.whenReady { graph ->
        listener(graph)
        memo?.writeCountsAgain()
    }
    return closure
}

/**
 * Those of [ordered], and of the tasks they depend on, with an output where [test] has an input, but for what
 * [test] depends on. Tests are often ordered after another module's without reading anything of them, unlike a
 * task before the tests. What cannot be listed counts, and so does a task that names no output where [test] has
 * an input in a build directory that no task of the build says it makes.
 */
private fun writersFor(test: Test, ordered: Set<Task>, graph: TaskExecutionGraph, facts: ProjectFacts): Set<Task> {
    if (ordered.isEmpty()) return emptySet()
    // What the test task depends on is in its closure already, whatever it writes.
    val before = withDependencies(ordered, graph) - withDependencies(setOf(test), graph, graph::hasTask)
    // A tree is told by a path in it, so that it counts before anything is there. Told with nothing left to
    // compare too: the last look at the trees knows only those that were.
    val inputs = earlyFiles(test.inputs.files, facts.moduleDirectories, now = facts.readsNow)?.files.orEmpty()
        .map { if (it.name == ANY) it.parentFile else it }.mapNotNull { pathOf(it)?.let(::anyCase) }
    if (inputs.isEmpty()) return ordered
    fun touches(a: Path, b: Path) = a.startsWith(b) || b.startsWith(a)
    val madeByNobody by lazy {
        val built = facts.buildDirs.values.mapNotNull { pathOf(File(it))?.let(::anyCase) }
        inputs.any { input -> built.any(input::startsWith) && !facts.closures.isMade(input, graph) }
    }
    return before.filterTo(mutableSetOf()) { task ->
        val outputs = outputPaths(task, facts.readsNow) ?: return@filterTo true
        if (outputs.isEmpty()) task.actions.isNotEmpty() && madeByNobody else outputs.any { made -> inputs.any { touches(made, it) } }
    }
}

/**
 * [tasks] and all they depend on, of those [asked]. Gradle refuses for one the [graph] does not have, such as a
 * task left out with `-x` or an included build's: what lies behind it is then unknown.
 */
private fun withDependencies(tasks: Set<Task>, graph: TaskExecutionGraph, asked: (Task) -> Boolean = { true }): Set<Task> {
    val all = tasks.toMutableSet()
    val pending = ArrayDeque(tasks)
    while (pending.isNotEmpty()) {
        val task = pending.removeFirst()
        if (asked(task)) graph.getDependencies(task).forEach { if (all.add(it)) pending += it }
    }
    return all
}

/** Null where they cannot be told, or are not to be asked for while the configuration cache stores ([now] is false). */
private fun outputPaths(task: Task, now: Boolean): List<Path>? =
    if (!now && foreignOutputOf(task) != null) null else earlyFiles(task.outputs.files)?.files?.mapNotNull { pathOf(it)?.let(::anyCase) }

/**
 * The closures of a build's test tasks, each told as its own listener of the task graph runs. The last of
 * them looks again at the trees they shared: where a listener of the build's own has put a file into another
 * module meanwhile, each closure gains what is there by now. A test task that asked before that listener ran
 * gains it too, as the task that reads the tree will. None is set before that look, so one it never came to
 * stays unknown.
 */
internal class DependencyClosures(private val modules: ModuleDirectories, private val lookups: TaskLookups, private val readsNow: Boolean) {
    private class One(val set: (Set<String>?) -> Unit, val tell: (TaskExecutionGraph) -> Set<String>?, val told: Set<String>?)

    private val asked = mutableListOf<One>()
    private var waiting = 0

    /** What the tasks of the graph say they make, and every directory above it; listed once, as each test task asks. */
    private var made: Pair<Set<Path>, Set<Path>>? = null

    /** Whether a task of [graph] says it makes [path], a file below it or a directory above it. */
    fun isMade(path: Path, graph: TaskExecutionGraph): Boolean {
        fun upwards(from: Path) = generateSequence(from) { it.parent }
        val (outputs, above) = synchronized(this) {
            made ?: graph.allTasks.flatMapTo(HashSet()) { outputPaths(it, readsNow).orEmpty() }.let { it to it.flatMapTo(HashSet(), ::upwards) }.also { made = it }
        }
        return path in above || upwards(path).any(outputs::contains)
    }

    /** Each finalizer in the graph to the tasks it finalizes. */
    private var finalized: Map<Task, Set<Task>>? = null

    /**
     * The tasks of [graph] that run before [task] though it depends on none of them, but for those that only
     * delete. Gradle lets a task read what another made with only `mustRunAfter` or `finalizedBy` between them,
     * and with `shouldRunAfter` where no output is declared; none of it is there yet when the graph is ready.
     */
    fun orderedBefore(task: Task, graph: TaskExecutionGraph): Set<Task> {
        if (!graph.hasTask(task)) return emptySet()
        val finalizers = synchronized(this) {
            finalized ?: mutableMapOf<Task, MutableSet<Task>>().also { found ->
                graph.allTasks.forEach { each -> lookups.order(each).finalizers.forEach { found.getOrPut(it, ::mutableSetOf) += each } }
                finalized = found
            }
        }
        return (lookups.order(task).after + finalizers[task].orEmpty())
            .filterTo(mutableSetOf()) { it !is Delete && graph.hasTask(it) }
    }

    /** [tell] gives null where it cannot be told, and is asked again for what may have moved. Returns the listener for [graph]. */
    fun add(graph: TaskExecutionGraph, set: (Set<String>?) -> Unit, tell: (TaskExecutionGraph) -> Set<String>?): (TaskExecutionGraph) -> Unit {
        // Gradle does not run a listener added while the others run, as when one of them configures
        // every task: waited for, it would keep the last look from ever coming.
        val runs = graph.allTasks.isEmpty()
        synchronized(this) { if (runs) waiting++ }
        return { ready -> synchronized(this) { ask(One(set, tell, tell(ready)), runs, ready) } }
    }

    private fun ask(one: One, awaited: Boolean, graph: TaskExecutionGraph) {
        asked += one
        if (awaited) waiting--
        if (waiting > 0) return
        val moved = modules.moved()
        asked.forEach { each -> each.set(if (moved) each.told?.let { before -> each.tell(graph)?.plus(before) } else each.told) }
        asked.clear()
    }
}

/** The projects whose transformed output [test] has as an input off its classpath, whose own are told by its resolution. Throws where that cannot be told. */
private fun transformedInputs(test: Test): Set<TransformedProject> =
    checkNotNull(transformedProjects(test.inputs.files)) { "the test task's inputs could not be told" } -
        checkNotNull(transformedProjects(test.classpath)) { "the test classpath could not be told" }

/**
 * The tasks that make what [modules] publish, which the task graph does not give for a task that takes it
 * through a transform: a jar may hold another module's classes that no resolution names. Those the build
 * runs, or all where it runs none, as when only `yoriwakeExplain` runs. An artifact made by a task its build
 * names by path in another project cannot be told here on Gradle 9: the closure is then unknown, which only
 * widens.
 */
private fun producersOf(modules: Set<String>, build: Project, graph: TaskExecutionGraph): Set<org.gradle.api.Task> {
    val all = modules.map { build.project(it) }.flatMapTo(mutableSetOf()) { module ->
        module.configurations.flatMap { made -> listOf(made.outgoing.artifacts) + made.outgoing.variants.map { it.artifacts } }
            .flatMap { it.buildDependencies.getDependencies(null) }
    }
    return all.filterTo(mutableSetOf()) { graph.hasTask(it) }.ifEmpty { all }
}

/** The modules of [build] owning a task [test] depends on, through [dependencies], directly or not. */
internal fun modulesDependedOn(
    test: org.gradle.api.Task,
    build: Project,
    dependencies: (org.gradle.api.Task) -> Set<org.gradle.api.Task>,
): Set<String> {
    val seen = mutableSetOf<org.gradle.api.Task>()
    val pending = ArrayDeque(listOf(test))
    while (pending.isNotEmpty()) {
        dependencies(pending.removeFirst()).forEach { if (seen.add(it)) pending += it }
    }
    // A task of another build has a project of that build, whose paths are not this build's modules.
    return seen.mapNotNullTo(mutableSetOf()) { task ->
        runCatching { task.project.takeIf { it.rootProject == build }?.path }.getOrNull()
    }
}

/** Where a Gradle test classpath takes dependencies from; see [ClasspathView.dependencyHomes]. */
internal fun dependencyHomes(project: Project): Map<String, File> = mapOf(
    ClasspathFiles.GRADLE_USER_HOME to project.gradle.gradleUserHomeDir,
    ClasspathFiles.PROJECT_CACHE_DIR to project.cacheDir(),
    ClasspathFiles.USER_HOME to File(System.getProperty("user.home").orEmpty()),
)

/**
 * Modules this project depends on, across every classpath that matters. Null when no
 * configuration could be asked; matched by shape because Android's classpaths are per-variant.
 */
internal fun resolvedProjectDependencies(project: Project): Set<String>? {
    // Declared dependencies first, without resolving: they cover kapt and KSP configurations the
    // classpath shapes below miss, and cannot under-report a dependency the build script states.
    // Resolution is added on top.
    val declared = runCatching {
        project.configurations.flatMap { configuration ->
            configuration.dependencies
                .filterIsInstance<org.gradle.api.artifacts.ProjectDependency>()
                .map { it.path }
        }
    }.getOrDefault(emptyList())

    val candidates = runCatching {
        project.configurations.filter { configuration ->
            configuration.isCanBeResolved && isClasspathLike(configuration.name)
        }
    }.getOrElse { return null }
    if (candidates.isEmpty()) {
        return declared.toSet().ifEmpty { null }
    }
    val paths = declared.toMutableSet()
    // Any failure makes the answer unknown: a module reachable only through the configuration that
    // failed would look absent, and absent licenses a drop.
    var complete = true
    candidates.forEach { configuration ->
        val ok = runCatching {
            configuration.incoming.resolutionResult.allComponents.forEach { component ->
                val id = component.id
                if (id is org.gradle.api.artifacts.component.ProjectComponentIdentifier) {
                    paths += id.projectPath
                }
            }
        }.isSuccess
        if (!ok) complete = false
    }
    return if (complete) paths else null
}

/**
 * [declared] with every module whose directory holds, or lies in, a source directory of [project]
 * or of a module already named, until no new one is named: a sibling's sources compiled in that
 * way end up in classes whose source file names no path to them. A name counts in any letter case
 * ([anyCase]). Null when either side is unknown.
 */
internal fun withSourceRootModules(project: Project, moduleDirs: Map<String, String>, declared: Set<String>?): Set<String>? {
    val named = (declared ?: return null).toMutableSet()
    val dirs = moduleDirs.map { (dir, path) -> anyCase(project.rootDir.resolve(dir).toPath().normalize()) to path }
    val unread = ArrayDeque(listOf(project.path))
    val read = mutableSetOf<String>()
    while (unread.isNotEmpty()) {
        val path = unread.removeFirst()
        if (!read.add(path)) continue
        // A module of another build is not in [moduleDirs], so none of its paths can drop.
        val module = project.rootProject.findProject(path) ?: continue
        for (source in sourceDirectories(module) ?: return null) {
            val root = anyCase(source.toPath().normalize())
            dirs.filter { (dir, _) -> root.startsWith(dir) || dir.startsWith(root) }.forEach { (_, holder) -> named += holder }
        }
        unread += named - read
    }
    return named
}

/**
 * Every source and resource directory of [project]'s source sets: Java's, and those the Kotlin and
 * Android plugins keep, read by name since neither is on this plugin's classpath. Null when one
 * cannot be read, or when either plugin's sets yield no directory, so a renamed property never
 * reads as "no directories".
 */
internal fun sourceDirectories(project: Project): List<File>? = runCatching {
    val found = mutableListOf<File>()
    project.extensions.findByType(org.gradle.api.tasks.SourceSetContainer::class.java)?.forEach { found += it.allSource.srcDirs }
    listOf("kotlin", "android").mapNotNull { project.extensions.findByName(it) }.forEach { extension ->
        val sets = getter(extension, "getSourceSets") as? Iterable<*> ?: return null
        val dirs = sets.flatMap { set ->
            listOf("getKotlin", "getJava", "getResources").flatMap { kind ->
                getter(set!!, kind)?.let { getter(it, "getSrcDirs") as Set<*> }.orEmpty().map { it as File }
            }
        }
        if (dirs.isEmpty()) return null
        found += dirs
    }
    found
}.getOrNull()

/** What [target]'s public getter [name] returns, or null when it has none. */
private fun getter(target: Any, name: String): Any? {
    val method = runCatching { target.javaClass.getMethod(name) }.getOrNull() ?: return null
    method.trySetAccessible()
    return method.invoke(target)
}

/**
 * Whether a configuration name is one whose resolution names the modules this project depends on.
 * Suffix matching covers every variant; resolving every configuration would be too costly.
 */
internal fun isClasspathLike(name: String): Boolean =
    name.endsWith("RuntimeClasspath", ignoreCase = true) ||
        name.endsWith("CompileClasspath", ignoreCase = true) ||
        name.endsWith("AnnotationProcessor", ignoreCase = true) ||
        name.endsWith("AnnotationProcessorClasspath", ignoreCase = true) ||
        // No common suffix for kapt and KSP configurations, so matched by prefix.
        name.startsWith("kapt", ignoreCase = true) ||
        name.startsWith("ksp", ignoreCase = true)
