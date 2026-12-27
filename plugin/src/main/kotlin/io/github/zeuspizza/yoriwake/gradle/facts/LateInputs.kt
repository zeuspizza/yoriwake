package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import io.github.zeuspizza.yoriwake.gradle.wiring.ActionOrigin
import org.gradle.api.Describable
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import java.io.File

/**
 * What the build gives a task before the tests to read only after a run has asked which modules those tasks
 * read ([dependencyClosure], as the task graph is ready): in a `doFirst` of the task, or in a listener of
 * the graph that runs after yoriwake's. For the doctor tasks of one build, which run none of these tasks.
 *
 * Asked twice, both times for all of them together. The first look is registered where a run registers its
 * own, before Gradle configures the tasks it was asked for: one of those may register a listener. The second
 * comes behind the listeners of every task before the tests.
 */
internal class LateInputs(private val graph: TaskExecutionGraph, private val rootDir: File, moduleDirs: () -> Map<String, String>) {

    private val moduleDirs by lazy(moduleDirs)

    /** One test [task]'s answer; null until the graph is ready with its doctor task in it. */
    inner class Of(private val task: Task) {
        var found: DoctorGaps.LateInputs? = null
            private set

        private var asked = false
        private var before: Seen? = null

        /**
         * Has every task before the tests configured while the graph fills, so that a graph listener one
         * registers runs in this build too. The second look is not left for the doctor task to take: a task
         * before the tests may have run by then, and its action added what it adds.
         */
        fun configure() {
            if (asked) return
            asked = true
            // What fails here fails the look too, which says so.
            runCatching { Look().before(task) }
            waiting += this
            graph.whenReady { lookAgain() }
        }

        fun first(look: Look) {
            before = runCatching { look.seen(task) }.getOrNull()
        }

        fun second(look: Look) {
            found = runCatching { added(checkNotNull(before) { UNREAD }, look.seen(task)) }
                .getOrElse { DoctorGaps.LateInputs(unread = it.message ?: it.toString()) }
        }

        private fun added(then: Seen, now: Seen): DoctorGaps.LateInputs {
            val actions = now.inputs.keys.flatMap { each -> beforeItsOwn(each).map { "${each.path}: ${ActionOrigin.of(it, rootDir)}" } }
            val late = now.inputs.mapValues { (each, inputs) -> then.inputs[each]?.let(inputs::minus) ?: inputs }.filterValues { !it.isEmpty() }
            if (actions.isEmpty() && late.isEmpty()) return DoctorGaps.LateInputs()
            // A module a run reaches anyway needs no setting. An included build's project may have the path of one of this build's.
            val reached = modulesOf(then.inputs.values.fold(Inputs(), Inputs::plus)) + task.project.path +
                now.inputs.keys.filter { it.project.rootProject == task.project.rootProject }.map { it.project.path }
            if ((moduleDirs.filterKeys(String::isNotEmpty).values - reached).isEmpty()) return DoctorGaps.LateInputs()
            return DoctorGaps.LateInputs(
                actions.distinct().sorted(),
                late.mapValues { (_, inputs) -> (modulesOf(inputs) - reached).sorted() }.filterValues { it.isNotEmpty() }
                    .mapKeys { it.key.path }.toSortedMap(),
            )
        }

        private fun modulesOf(inputs: Inputs): Set<String> = modulesHolding(inputs.files, rootDir, moduleDirs) +
            moduleDirs.values.intersect(inputs.projects.pathsIn(task.project.rootProject.buildTreePath))
    }

    class Inputs(val files: Set<File> = emptySet(), val projects: Set<TransformedProject> = emptySet()) {
        fun isEmpty() = files.isEmpty() && projects.isEmpty()
        operator fun minus(other: Inputs) = Inputs(files - other.files, projects - other.projects)
        operator fun plus(other: Inputs) = Inputs(files + other.files, projects + other.projects)
    }

    /** Each task before a test task to what it reads. */
    class Seen(val inputs: Map<Task, Inputs>)

    /** What the tasks read at one moment, each asked once however many test tasks it comes before. */
    inner class Look {
        private val directories = ModuleDirectories(moduleDirs.keys.filter(String::isNotEmpty).mapTo(mutableSetOf()) { rootDir.resolve(it).normalize() })
        private val dependencies = mutableMapOf<Task, Set<Task>>()
        private val inputs = mutableMapOf<Task, Inputs>()

        /** Every task [test] depends on, directly or not. */
        fun before(test: Task): Set<Task> {
            val seen = linkedSetOf<Task>()
            val pending = ArrayDeque(listOf(test))
            while (pending.isNotEmpty()) {
                val task = pending.removeFirst()
                dependencies.getOrPut(task) { task.taskDependencies.getDependencies(task) }.forEach { if (seen.add(it)) pending += it }
            }
            return seen
        }

        fun seen(test: Task) = Seen(
            before(test).associateWith { task ->
                inputs.getOrPut(task) { checkNotNull(earlyFiles(task.inputs.files, directories)) { UNREAD }.let { Inputs(it.files, it.projects) } }
            },
        )
    }

    /** Those whose doctor task is in the graph: in any other build there is nothing to look for. */
    private val waiting = mutableListOf<Of>()
    private var second = 0

    init {
        graph.whenReady { if (waiting.isNotEmpty()) Look().let { look -> waiting.forEach { it.first(look) } } }
    }

    private fun lookAgain() {
        if (++second == waiting.size) Look().let { look -> waiting.forEach { it.second(look) } }
    }

    companion object {
        private const val UNREAD = "what the tasks before the tests read could not be listed"

        /** The actions Gradle makes of a task type's own `@TaskAction` methods. */
        private const val OWN = "org.gradle.api.internal.project.taskfactory."

        /**
         * Whose actions are in nearly every build that has the plugin, and read no other module: Gradle's, the
         * Kotlin and Android plugins', and the ones the Spring Boot and Error Prone plugins add to each compilation.
         */
        private val READ = listOf("org.gradle.", "org.jetbrains.kotlin.", "com.android.", "org.springframework.boot.gradle.", "net.ltgt.gradle.")

        /**
         * The actions of [task] that run before its type's own, but those of [READ] and yoriwake. None for a
         * task of actions alone, of which none comes before another kind.
         */
        fun beforeItsOwn(task: Task): List<Any> {
            val actions = task.actions.toList()
            val own = actions.indexOfFirst { it.javaClass.name.startsWith(OWN) }
            return actions.take(own.coerceAtLeast(0)).filterNot { action ->
                (action as? Describable)?.displayName.orEmpty().startsWith("Execute yoriwake") ||
                    ActionOrigin.codeOf(action)?.let { code -> READ.any(code::startsWith) } == true
            }
        }
    }
}
