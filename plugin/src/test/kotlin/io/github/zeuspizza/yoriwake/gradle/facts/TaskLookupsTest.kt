package io.github.zeuspizza.yoriwake.gradle.facts

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.Callable
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** What tasks say of each other, kept from while Gradle fills the task graph for when it refuses to look a task up. */
class TaskLookupsTest {

    private var ready = false

    /** Names [task] until the graph is ready, as Gradle 9 does a path into another project. */
    private fun early(task: Task) = Callable { check(!ready) { "asked too late" }; task }

    private fun project(dir: File): Project = ProjectBuilder.builder().withProjectDir(dir.canonicalFile).build()

    /** A graph that holds [tasks], each of which Gradle asked what it runs after as it took it in. */
    private fun graphOf(vararg tasks: Task): TaskExecutionGraph {
        tasks.forEach { it.shouldRunAfter.getDependencies(it) }
        ready = true
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TaskExecutionGraph::class.java)) { _, method, arguments ->
            when (method.name) {
                "hasTask" -> arguments[0] in tasks
                "getAllTasks" -> tasks.toList()
                else -> error(method.name)
            }
        } as TaskExecutionGraph
    }

    @Test
    fun `the tasks a task runs after are those found as Gradle took it into the graph`(@TempDir dir: File) {
        val project = project(dir)
        val (must, should, finalized, outside) = listOf("must", "should", "finalized", "outside").map { project.tasks.register(it).get() }
        val test = project.tasks.register("tests").get()
        val lookups = TaskLookups.of(project).apply { follow(project); follow(project) }
        test.mustRunAfter(early(must), early(outside))
        test.shouldRunAfter(early(should))
        finalized.finalizedBy(early(test))
        val graph = graphOf(must, should, finalized, test)

        assertEquals(setOf(must, should, finalized), DependencyClosures(ModuleDirectories(emptySet()), lookups, readsNow = true).orderedBefore(test, graph))
        assertSame(lookups, TaskLookups.of(project))
    }

    @Test
    fun `a task outside the graph depends on what was found for the task that reports on it`(@TempDir dir: File) {
        val project = project(dir)
        val (first, second, test, report) = listOf("first", "second", "tests", "report").map { project.tasks.register(it).get() }
        second.dependsOn(early(first))
        test.dependsOn(early(second))
        val lookups = TaskLookups.of(project).apply { before(test, reporter = report) }
        val graph = graphOf(report)

        assertEquals(setOf(second), lookups.dependencies(test, graph))
        assertEquals(setOf(first), lookups.dependencies(second, graph))
    }
}
