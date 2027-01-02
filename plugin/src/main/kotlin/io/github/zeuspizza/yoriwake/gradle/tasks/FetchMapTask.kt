package io.github.zeuspizza.yoriwake.gradle.tasks

import io.github.zeuspizza.yoriwake.gradle.SettingValues
import io.github.zeuspizza.yoriwake.gradle.SettingsCatalog
import io.github.zeuspizza.yoriwake.gradle.bytecode.TaskArtifacts
import io.github.zeuspizza.yoriwake.gradle.capture.EnvironmentFingerprint
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.capture.WorktreeMaps
import io.github.zeuspizza.yoriwake.gradle.change.ForcingPaths
import io.github.zeuspizza.yoriwake.gradle.change.PathIgnore
import io.github.zeuspizza.yoriwake.gradle.change.StrictStart
import io.github.zeuspizza.yoriwake.gradle.facts.TaskLookups
import io.github.zeuspizza.yoriwake.gradle.facts.BuildMemo
import io.github.zeuspizza.yoriwake.gradle.facts.ClasspathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.classpathFacts
import io.github.zeuspizza.yoriwake.gradle.facts.earlyFiles
import io.github.zeuspizza.yoriwake.gradle.facts.projectFacts
import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.wiring.JacocoSwap
import io.github.zeuspizza.yoriwake.gradle.wiring.ScopeOutcome
import io.github.zeuspizza.yoriwake.gradle.wiring.StoredStart
import io.github.zeuspizza.yoriwake.gradle.wiring.UnstorableValues
import io.github.zeuspizza.yoriwake.gradle.wiring.buildLogicDirs
import io.github.zeuspizza.yoriwake.gradle.wiring.cacheDir
import io.github.zeuspizza.yoriwake.gradle.wiring.extraTaskInputs
import io.github.zeuspizza.yoriwake.gradle.wiring.includedBuildDirs
import io.github.zeuspizza.yoriwake.gradle.wiring.requireUsableKey
import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.api.tasks.testing.Test
import java.io.File

/**
 * `yoriwakeFetchMap<Task>`: copies the map another git worktree of this clone holds for the test task, once
 * everything the map says of its worktree is known to hold here ([WorktreeMaps]). It never fails the build:
 * without a copy the next run runs every test and records, as in any new worktree.
 */
@UntrackedTask(because = "its answer depends on other worktrees, on git and on the machine, which Gradle cannot fingerprint")
internal abstract class FetchMapTask : DefaultTask() {

    @get:Input
    abstract val taskPath: Property<String>

    @get:Internal("where git runs, not a set of files this task reads")
    lateinit var rootDir: File

    @get:Internal("written only where the test task left nothing, and never tracked: the test task's own")
    lateinit var mapDir: File

    /** Gradle's project cache directory for this build, below [rootDir] unless the command line says otherwise. */
    @get:Internal("only names where maps lie; the task is untracked")
    lateinit var cacheDir: File

    /** Set when the plugin declined the test task, which has no map. */
    @get:Internal("the decline's sentence, printed as is")
    var declined: String? = null

    /** Why this task could not read how the tests start, in the words it prints ([UnstorableValues]); absent where it could. */
    @get:Internal("a fact of the test task; the task is untracked")
    abstract val unread: Property<String>

    /** Whether the test task runs in this build, read once the task graph is known. */
    @get:Internal("a fact of this build's graph; the task is untracked")
    abstract val testsRun: Property<Boolean>

    @get:Internal("compared with the map's fingerprint, which Gradle cannot fingerprint")
    abstract val start: Property<StoredStart>

    @get:Internal("the build's environmentInclude, systemPropertyIgnore and secretNames, and the paths they normalize")
    var environment: EnvironmentFingerprint.Rules? = null

    /** The settings that say what a map is compared by. */
    @get:Internal("read when this task is configured; the task is untracked")
    var strict: StrictStart = StrictStart()

    @get:Internal("the classpath this task reads, built by the tasks it depends on")
    var facts: ClasspathFacts? = null

    /** What a selecting run leaves out of its listing of the working tree. */
    @get:Internal("only names build output; the task is untracked")
    var excludedPaths: List<String> = emptyList()

    @get:Internal("where the test JVM starts; the task is untracked")
    abstract val workingDir: Property<String>

    /** How a selecting run tells another build's directory; null with `pathIgnoreDefaults` off. */
    @get:Internal("only names where source trees and builds lie; the task is untracked")
    var declaration: PathIgnore.Declaration? = null

    @get:Internal("read only when the source holds another worktree; the task is untracked")
    var testInputs: FileCollection? = null

    @get:Internal("read only when the source holds another worktree; the task is untracked")
    var testOwned: FileCollection? = null

    @get:Internal("a setting; the task is untracked")
    var testWrittenPathsUnread: Boolean = false

    @TaskAction
    fun fetch() {
        val name = taskPath.get()
        declined?.let {
            logger.lifecycle("[yoriwake] $name: declined, $it, so it has no map to copy")
            return
        }
        unread.orNull?.let {
            logger.lifecycle("[yoriwake] $name: nothing copied: $it")
            return
        }
        requireUsableKey()
        val outcome = WorktreeMaps.fetch(GradleHost())
        logger.lifecycle("[yoriwake] $name: ${outcome.result.token}: ${outcome.reason}")
        outcome.notes.forEach { logger.lifecycle("[yoriwake] $name: $it") }
    }

    private inner class GradleHost : WorktreeMaps.Host {
        override val rootDir: File get() = this@FetchMapTask.rootDir
        override val mapDir: File get() = this@FetchMapTask.mapDir
        override val workingDir: File get() = File(this@FetchMapTask.workingDir.get())
        override val runsTests: Boolean get() = testsRun.getOrElse(true)
        override val testWrittenPathsUnread: Boolean get() = this@FetchMapTask.testWrittenPathsUnread
        private val classpath by lazy { facts!!.classpath.files }
        override val excluded get() = excludedPaths

        override fun mapIn(top: File, linked: Boolean): File {
            val inside = cacheDir.absoluteFile.normalize().relativeToOrNull(rootDir.absoluteFile.normalize())
                ?.takeUnless { it.invariantSeparatorsPath.startsWith("..") }
            val home = if (inside != null) File(top, inside.path) else MapLocation.homeFor(top, cacheDir, linked)
            return MapLocation.forTask(home, taskPath.get())
        }

        override fun environment() = start.get().view(strict) { classpath } to environment!!

        override fun ownClasses(): Pair<Collection<File>, Collection<File>> =
            TaskArtifacts(classpath, facts!!.buildDirs.values, facts!!.testOutputs.files).let { it.ownRoots() to it.ownJars }

        override fun leavesOutNested(source: File, path: String, copy: File): Boolean {
            val declaration = declaration?.rootedAt(source) ?: return false
            val inputs = earlyFiles(testInputs ?: return false, now = true) ?: return false
            val owned = earlyFiles(testOwned ?: return false, now = true) ?: return false
            return WorktreeMaps.leavesOutNested(
                path, copy, rootDir, declaration, facts!!.handedPaths(), extraTaskInputs(rootDir, inputs.files, owned.files),
                DoctorGaps.namedInClasses(classpath, facts!!.buildDirs.values, facts!!.testOutputs.files, rootDir),
            )
        }
    }

    internal companion object {
        const val NAME = "yoriwakeFetchMaps"

        /** What a person runs. */
        const val COMMAND = "./gradlew $NAME"

        fun nameFor(testName: String) = "yoriwakeFetchMap${testName.replaceFirstChar(Char::uppercase)}"

        /** Registers the project's `yoriwakeFetchMaps`, over those of [testNames] that are [wired]. */
        fun registerAll(project: Project, testNames: List<String>, wired: (String) -> Boolean) {
            project.tasks.register(NAME) { task ->
                task.group = "verification"
                task.description = "Copies the maps another git worktree of this clone recorded, for a new worktree's first selecting run"
                task.dependsOn(project.provider { testNames.filter(wired).map(::nameFor) })
            }
        }

        /** As [registerAll] and [register], in a build whose test tasks all are declined with [refusal]: no other project is read. */
        fun registerDeclined(project: Project, testNames: List<String>, refusal: ScopeOutcome.NotApplied) {
            registerAll(project, testNames) { true }
            val sentence = "${refusal.kind.token}: ${refusal.detail}" + refusal.remedy?.let { "; $it" }.orEmpty().removeSuffix(".")
            testNames.forEach { testName ->
                project.tasks.register(nameFor(testName), FetchMapTask::class.java) { task ->
                    task.taskPath.set(project.tasks.named(testName).get().path)
                    task.declined = sentence
                }
            }
        }

        /** Registers the task beside [testName]; [outcome] reads what the wiring of the `Test` task decided. */
        fun register(
            project: Project, testName: String, values: SettingValues, environment: EnvironmentFingerprint.Rules,
            outcome: (Test) -> Pair<File, ScopeOutcome>,
        ) {
            project.tasks.register(nameFor(testName), FetchMapTask::class.java) { task ->
                task.group = "verification"
                task.description = "Copies the map another git worktree of this clone recorded for $testName"
                val test = project.tasks.named(testName, Test::class.java).get()
                val (mapDir, scope) = outcome(test)
                task.taskPath.set(test.path)
                task.rootDir = project.rootDir
                task.mapDir = mapDir
                task.cacheDir = project.cacheDir()
                if (scope is ScopeOutcome.NotApplied) {
                    task.declined = "${scope.kind.token}: ${scope.detail}"
                    return@register
                }
                val graph = project.gradle.taskGraph
                task.testsRun.set(project.provider { graph.hasTask(test) })
                val forkOptions = {
                    (project as org.gradle.api.internal.project.ProjectInternal).services
                        .get(org.gradle.process.internal.JavaForkOptionsFactory::class.java)
                }
                val ofTest = UnstorableValues.of(project, test, task)
                task.unread.set(ofTest.refusal)
                task.start.set(ofTest.reading { StoredStart.of(project, test, JacocoSwap.allJvmArgsWithoutAgent(test, forkOptions)) })
                task.workingDir.set(project.provider { test.workingDir.absolutePath })
                task.environment = environment
                task.strict = StrictStart.of(values)
                task.testWrittenPathsUnread = values[SettingsCatalog.testWrittenPathsUnread]
                val facts = classpathFacts(project, test, changedPaths = null, reading = ofTest)
                task.facts = facts
                TaskLookups.of(project).before(test, reporter = task)
                task.testInputs = test.inputs.files
                task.testOwned = test.classpath + test.testClassesDirs
                val projects = projectFacts(project, BuildMemo.of(project))
                task.excludedPaths = projects.excludedPaths
                if (values[SettingsCatalog.pathIgnoreDefaults]) {
                    task.declaration = PathIgnore.Declaration(
                        emptyList(), project.rootDir, ForcingPaths.sourceDirs(project.rootDir, projects.allSourceDirs), buildLogicDirs(project),
                        emptySet(), PathIgnore.DEFAULTS, moduleDirs = projects.moduleDirs.keys.toList(), includedBuildDirs = includedBuildDirs(project),
                    )
                }
                // The compiled classes say which places outside the worktree they name.
                task.dependsOn(facts.classpath, facts.testOutputs)
            }
        }
    }
}
