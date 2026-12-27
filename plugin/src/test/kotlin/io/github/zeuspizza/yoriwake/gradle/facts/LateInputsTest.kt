package io.github.zeuspizza.yoriwake.gradle.facts

import io.github.zeuspizza.yoriwake.gradle.report.DoctorGaps
import org.gradle.api.Action
import org.gradle.api.Project
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.tasks.Copy
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.gradle.api.tasks.testing.Test as TestTask

/** What a task before the tests is given to read late: by an action before its own, or between two looks. */
class LateInputsTest {

    private val modules = mapOf("" to ":", "app" to ":app", "beta" to ":beta", "gamma" to ":gamma")

    /** `app` of a build of three modules, whose test task depends on `ready` and through it on a copy of the license. */
    private fun app(given: File, copy: Copy.() -> Unit = {}): Project {
        // As Gradle has the root project's.
        val dir = given.canonicalFile
        val root = ProjectBuilder.builder().withProjectDir(dir).build()
        listOf("beta", "gamma").forEach { File(dir, "$it/notes.txt").apply { parentFile.mkdirs() }.writeText(it) }
        val app = ProjectBuilder.builder().withName("app").withParent(root).withProjectDir(File(dir, "app").apply { mkdirs() }).build()
        app.pluginManager.apply("java")
        val copied = app.tasks.register("copied", Copy::class.java) {
            it.from("../LICENSE")
            it.into(app.layout.buildDirectory.dir("copied"))
            it.copy()
        }
        val ready = app.tasks.register("ready") { it.dependsOn(copied) }
        app.tasks.named("test") { it.dependsOn(ready) }
        return app
    }

    /** A task graph that keeps its listeners, to be run in the order Gradle runs them. */
    private class Graph {
        val listeners = mutableListOf<Action<TaskExecutionGraph>>()
        val graph = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TaskExecutionGraph::class.java)) { _, method, arguments ->
            check(method.name == "whenReady") { method.name }
            @Suppress("UNCHECKED_CAST")
            listeners += arguments[0] as Action<TaskExecutionGraph>
            null
        } as TaskExecutionGraph

        fun ready() = listeners.toList().forEach { it.execute(graph) }
    }

    private fun Project.copied() = tasks.getByName("copied") as Copy

    private fun Graph.lateInputs(app: Project) = LateInputs(graph, app.rootDir) { modules }

    /** What is found where a task before the tests registers [meanwhile] as a graph listener while it is configured. */
    private fun found(app: Project, meanwhile: () -> Unit = {}): DoctorGaps.LateInputs = Graph().run {
        val late = lateInputs(app).Of(app.tasks.getByName("test"))
        listeners += Action { meanwhile() }
        late.configure()
        ready()
        assertNotNull(late.found)
    }

    @Test
    fun `an action before the own one of a task before the tests is named, and no other`(@TempDir dir: File) {
        val app = app(dir) {
            doLast { }
            doFirst { }
            doFirst("stamp") { }
        }
        // It declares nothing to read, so nothing is added to it.
        app.tasks.named("ready") { ready -> ready.doFirst { } }
        app.tasks.register("unrelated", Copy::class.java) { it.doFirst { } }

        val actions = found(app).actions

        assertEquals(listOf(":app:copied: Execute doFirst {} action", ":app:copied: Execute stamp"), actions.map { it.substringBefore(", from") })
        assertContains(actions.first(), LateInputsTest::class.java.name)
    }

    @Test
    fun `an action of Gradle's own before a task's own is not named`(@TempDir dir: File) {
        val app = app(dir)
        // Of a class of Gradle's, as an action one of its plugins adds.
        val own = org.gradle.internal.Actions.doNothing<org.gradle.api.Task>()
        app.tasks.named("copied") { it.doFirst(own) }

        assertEquals(DoctorGaps.LateInputs(), found(app))
    }

    @Test
    fun `a module a task reads only after the first look is named, by task`(@TempDir dir: File) {
        val app = app(dir)

        val late = found(app) { app.copied().from("../beta") }

        assertEquals(DoctorGaps.LateInputs(modules = mapOf(":app:copied" to listOf(":beta"))), late)
    }

    @Test
    fun `a module some task read before is reached anyway, and so is the tests' own`(@TempDir dir: File) {
        val app = app(dir) { from("../beta") }
        val other = app.tasks.register("other", Copy::class.java) { it.into("build/other") }
        app.tasks.named("test") { it.dependsOn(other) }

        assertEquals(DoctorGaps.LateInputs(), found(app) { other.get().from("../beta", "src/notes") })
    }

    @Test
    fun `an action is not named where the tests reach every other module`(@TempDir dir: File) {
        val app = app(dir) {
            from("../beta", "../gamma")
            doFirst { }
        }

        assertEquals(DoctorGaps.LateInputs(), found(app))
    }

    @Test
    fun `an action a Groovy script adds by name is its own, not Gradle's`(@TempDir dir: File) {
        val app = app(dir)
        groovy.lang.GroovyShell(javaClass.classLoader, groovy.lang.Binding(mapOf("copied" to app.copied()))).evaluate("copied.doFirst('late') { }")

        assertEquals(listOf(":app:copied: Execute late"), found(app).actions)
    }

    @Test
    fun `tasks that cannot be listed are told as such`(@TempDir dir: File) {
        val app = app(dir)
        app.tasks.named("ready") { it.dependsOn("gone") }

        assertNotNull(found(app).unread)
    }

    @Test
    fun `the tasks before the tests are found while the graph fills, and not looked up again`(@TempDir dir: File) = Graph().run {
        val app = app(dir)
        var lookups = 0
        app.tasks.named("ready") { it.dependsOn(java.util.concurrent.Callable { lookups++; "copied" }) }
        val late = lateInputs(app).Of(app.tasks.getByName("test"))
        late.configure()
        val then = lookups
        ready()

        assertEquals(setOf(":app:ready", ":app:copied"), late.tasks.orEmpty().map { it.path }.toSet().intersect(setOf(":app:ready", ":app:copied")))
        assertTrue(then > 0)
        assertEquals(then, lookups)
    }

    @Test
    fun `where nothing late matters only the tasks are found`(@TempDir dir: File) = Graph().run {
        val late = LateInputs(graph, dir) { error("asked") }.Of(app(dir).tasks.getByName("test"), looks = false)
        late.configure()
        ready()

        assertNotNull(late.tasks)
        assertNull(late.found)
    }

    @Test
    fun `a doctor task out of the graph asks nothing`(@TempDir dir: File) = Graph().run {
        val app = app(dir)
        app.tasks.named("ready") { it.dependsOn(java.util.concurrent.Callable { error("asked") }) }
        val late = lateInputs(app).Of(app.tasks.getByName("test"))
        ready()

        assertNull(late.found)
    }

    @Test
    fun `two test tasks that share a copy are told alike`(@TempDir dir: File) = Graph().run {
        val app = app(dir)
        val other = app.tasks.register("integrationTest", TestTask::class.java) { it.dependsOn("copied") }.get()
        val ofBuild = lateInputs(app)
        val one = ofBuild.Of(app.tasks.getByName("test"))
        listeners += Action { app.copied().from("../beta") }
        one.configure()
        // Its doctor is configured once the copy has registered its listener.
        val two = ofBuild.Of(other).apply { configure() }
        ready()

        for (late in listOf(one, two)) assertEquals(mapOf(":app:copied" to listOf(":beta")), late.found?.modules)
    }
}
