package io.github.zeuspizza.yoriwake.gradle.wiring

import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import org.gradle.build.event.BuildEventsListenerRegistry
import org.gradle.tooling.Failure
import org.gradle.tooling.events.FinishEvent
import org.gradle.tooling.events.OperationCompletionListener
import org.gradle.tooling.events.task.TaskFailureResult
import org.gradle.tooling.events.task.TaskFinishEvent

/**
 * Why each failed task of the build failed, for a decode to tell a test task whose tests failed from one
 * whose test process did: one that could not start, or ended before the agent started in it, leaves
 * nothing else to find. Gradle hands a finalizer no failure of the task it follows, only this event.
 */
internal abstract class TaskFailures : BuildService<BuildServiceParameters.None>, OperationCompletionListener {

    /** By the task's path in the build tree: whether failing tests are all it failed over. */
    private val overTests = ConcurrentHashMap<String, CompletableFuture<Boolean>>()

    override fun onFinish(event: FinishEvent) {
        val failed = (event as? TaskFinishEvent)?.result as? TaskFailureResult ?: return
        of(event.descriptor.taskPath).complete(failed.failures.let { it.isNotEmpty() && it.all(::isOfTests) })
    }

    /**
     * Whether failing tests are all the failed task at [treePath] failed over. False too when Gradle did
     * not say in time: it tells of a task's end beside the build, which has gone on to the finalizer.
     */
    fun isOverTestsAlone(treePath: String): Boolean =
        runCatching { of(treePath).get(WAIT_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)

    private fun of(path: String) = overTests.computeIfAbsent(path) { CompletableFuture() }

    companion object {
        private const val WAIT_SECONDS = 5L

        /** How Gradle's test task words it. A version that words it otherwise reads as a failure of no test. */
        private const val FAILING_TESTS = "There were failing tests"

        /** The causes decide: around them stands "Execution failed for task ...". */
        internal fun isOfTests(failure: Failure): Boolean {
            val causes = failure.causes.orEmpty()
            return if (causes.isEmpty()) failure.message.orEmpty().startsWith(FAILING_TESTS) else causes.all(::isOfTests)
        }

        /** What Gradle injects only into an object it creates. */
        internal abstract class Events @Inject constructor(val registry: BuildEventsListenerRegistry)

        private val listening: MutableSet<Any> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

        /** One per build and copy of the plugin, as [TestEnvironment.of], and told of every task's end. */
        fun of(project: Project): Provider<TaskFailures> = project.gradle.sharedServices.registerIfAbsent(
            "yoriwakeTaskFailures-" + Integer.toHexString(System.identityHashCode(TaskFailures::class.java)),
            TaskFailures::class.java,
        ) {}.also { service ->
            if (listening.add(project.gradle)) project.objects.newInstance(Events::class.java).registry.onTaskCompletion(service)
        }

        /** The path the event names the task [name] of [project] by: that of an included build's starts at the root build. */
        fun treePath(project: Project, name: String): String = project.buildTreePath.removeSuffix(":") + ":" + name
    }
}
