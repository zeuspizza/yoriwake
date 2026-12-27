package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the tasks of a build say of each other, looked up while Gradle fills the task graph. Once the graph is
 * ready Gradle 9 refuses to look a task of another project up by its path (`mustRunAfter(":other:test")`), and
 * what cannot be told then runs the tests for every module.
 */
internal class TaskLookups {
    /** The tasks a task runs [after] by their order alone, and those that run after it as its [finalizers]. */
    class Order(val after: Set<Task>, val finalizers: Set<Task>)

    private val orders = ConcurrentHashMap<Task, Order>()
    private val asking = ConcurrentHashMap.newKeySet<Task>()
    private val following = AtomicBoolean()

    /**
     * Each task before one that a run only reports on, and does not have in its graph, to those it depends on:
     * found by [before], and by the doctor's own look ([LateInputs]).
     */
    val dependencies: MutableMap<Task, Set<Task>> = ConcurrentHashMap()

    /**
     * Has each task of [root]'s build tell its order as Gradle takes it into the graph: by a task it should run
     * after, looked up then and naming none. Called once every project is evaluated, and before any is asked for.
     */
    fun follow(root: Project) {
        if (!following.compareAndSet(false, true)) return
        root.allprojects { project ->
            project.tasks.configureEach { task ->
                task.shouldRunAfter(Callable {
                    // Looking up the order asks this again.
                    if (asking.add(task)) try {
                        // What cannot be told now is asked for again once the graph is ready.
                        runCatching { lookUp(task) }.onSuccess { orders[task] = it }
                    } finally {
                        asking.remove(task)
                    }
                    emptyList<Any>()
                })
            }
        }
    }

    /** Finds the tasks before [test], for [reporter], which reports on it and does not run it. */
    fun before(test: Task, reporter: Task) {
        reporter.shouldRunAfter(Callable {
            runCatching { tasksBefore(test, dependencies) }
            emptyList<Any>()
        })
    }

    fun order(task: Task): Order = orders[task] ?: lookUp(task)

    fun dependencies(task: Task, graph: TaskExecutionGraph): Set<Task> =
        if (graph.hasTask(task)) graph.getDependencies(task) else dependencies[task] ?: task.taskDependencies.getDependencies(task)

    private fun lookUp(task: Task) = Order(
        task.mustRunAfter.getDependencies(task) + task.shouldRunAfter.getDependencies(task),
        task.finalizedBy.getDependencies(task).toSet(),
    )

    companion object {
        /** The one of [project]'s build, for this copy of the plugin: a build may load several. */
        fun of(project: Project): TaskLookups {
            val extra = project.rootProject.extensions.extraProperties
            val key = "yoriwake.taskLookups.${System.identityHashCode(TaskLookups::class.java)}"
            return synchronized(TaskLookups::class.java) {
                if (extra.has(key)) extra.get(key) as TaskLookups else TaskLookups().also { extra.set(key, it) }
            }
        }
    }
}
