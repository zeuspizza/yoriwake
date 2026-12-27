package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.gradle.Settings
import io.github.zeuspizza.yoriwake.gradle.capture.MapLocation
import io.github.zeuspizza.yoriwake.gradle.report.RunAnswers
import io.github.zeuspizza.yoriwake.gradle.tasks.QueryTask
import java.io.File
import java.util.Collections
import java.util.WeakHashMap
import org.gradle.api.Project
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.api.tasks.testing.Test
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFinishEvent
import org.gradle.tooling.events.task.TaskSkippedResult

/**
 * The test tasks no wiring knows: those of a project without the plugin, and those registered once every
 * project was evaluated. The done check runs them all the same, and each says what became of it, as only
 * the task itself knows whether its failures were ignored. In no other build is one touched.
 */
internal object UnwatchedTests {

    private const val ACTION = "yoriwake: a test task it does not watch"
    private const val DECLINE = "not-watched"

    /** Those that [project], whose wiring knows [testNames], is to speak for, each with its project. */
    fun of(project: Project, testNames: Collection<String>): List<Pair<Project, String>> =
        project.rootProject.allprojects.flatMap { each ->
            each.tasks.withType(Test::class.java).names.filter { isUnwatched(project, testNames, each, it) }.map { each to it }
        }

    private fun isUnwatched(project: Project, testNames: Collection<String>, of: Project, name: String) =
        if (of == project) name !in testNames && IsolatedCompanion.sourceOf(name) == name
        // One that has a query speaks for its own.
        else QueryTask.NAME !in of.tasks.names

    fun answerName(project: Project, name: String): String = MapLocation.sanitize(TaskFailures.treePath(project, name))

    /** In the done check's run alone, has each of them in the run leave its answer, and every skipped task its word. */
    fun tell(project: Project, testNames: Collection<String>) {
        if (!Settings.raw(project, RunAnswers.CHECKING).isPresent) return
        val dir = Settings.raw(project, RunAnswers.PROPERTY)
        SkippedTasks.listen(project, dir)
        project.gradle.taskGraph.whenReady { graph ->
            graph.allTasks.filterIsInstance<Test>()
                .filter { it.project.rootProject == project.rootProject && isUnwatched(project, testNames, it.project, it.name) }
                // Several projects of the plugin speak for one that lacks it.
                .filter { "Execute $ACTION" !in LastLook.actionNames(it) }
                .forEach { test ->
                    val name = answerName(test.project, test.name)
                    val patterns = TestPatterns.of(test.filter)
                    // Last: by now nothing changes what the build did with a failure, and a failed task does not come here.
                    test.doLast(ACTION) { leaveDeclined(test, dir.orNull, name, patterns, DECLINE) }
                }
        }
    }
}

/** Notes each task the build skipped, by its path in the build tree: a task that was left out of the run is not among them. */
internal abstract class SkippedTasks : BuildService<SkippedTasks.Params>, OperationCompletionListener {

    interface Params : BuildServiceParameters {
        val answers: Property<String>
    }

    override fun onFinish(event: FinishEvent) {
        val skipped = (event as? TaskFinishEvent)?.result as? TaskSkippedResult ?: return
        val dir = parameters.answers.orNull ?: return
        synchronized(this) { RunAnswers.skipped(File(dir), event.descriptor.taskPath, skipped.skipMessage) }
    }

    companion object {
        private val listening: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

        fun listen(project: Project, dir: Provider<String>) {
            // The root build's listener hears of every included build's tasks too.
            if (project.gradle.parent != null) return
            val service = project.gradle.sharedServices.registerIfAbsent(
                "yoriwakeSkippedTasks-" + Integer.toHexString(System.identityHashCode(SkippedTasks::class.java)), SkippedTasks::class.java,
            ) { it.parameters.answers.set(dir) }
            if (listening.add(project.gradle)) project.objects.newInstance(TaskFailures.Companion.Events::class.java).registry.onTaskCompletion(service)
        }
    }
}
