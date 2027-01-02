package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.platform.Attestation
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import org.gradle.api.Task
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestResult
import org.gradle.util.GradleVersion
import java.io.File
import java.lang.reflect.Method

/**
 * Keeps the result of a run told to run no test only when Gradle saw nothing start, and every test JVM says that it was
 * handed what the key says, that nothing started in it, and that no changed path was asked for: the result then stands
 * for every other change that runs none. Any doubt refuses it: it is neither stored in the build
 * cache nor up to date, and the next build runs the task again.
 */
internal class RefusedStore(private val directory: File, private val mapDir: File) : TestListener {

    /** The workers Gradle named, and whether it named anything below one. */
    private val workers = HashSet<String>()
    private var started = false

    @Synchronized
    override fun beforeSuite(suite: TestDescriptor) {
        // The run itself is the one suite without a parent.
        if (suite.parent == null) return
        val worker = workerOf(suite)
        if (worker == null) started = true else workers += worker
    }

    @Synchronized
    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        if (result.testCount > 0) started = true
    }

    @Synchronized
    override fun beforeTest(testDescriptor: TestDescriptor) {
        started = true
    }

    @Synchronized
    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
        started = true
    }

    /** As the run starts: a new directory for its test JVMs to say in what they ran. */
    @Synchronized
    fun expect(test: Test) {
        workers.clear()
        started = false
        directory.deleteRecursively()
        directory.mkdirs()
        test.systemProperty(AgentContract.ATTESTATION_DIR_PROPERTY, directory.absolutePath)
    }

    /** As the run ends: why its result may not stand for another change's, whose tests were handed [digest]; null when it may. */
    @Synchronized
    fun whyNot(digest: String): String? = runCatching {
        val expected = Attestation.ofNoTest(digest)
        when {
            started -> "a test started"
            workers.isEmpty() -> "Gradle named no test JVM"
            else -> workers.sorted().firstNotNullOfOrNull { worker ->
                // One that said nothing has no file to read.
                val said = File(directory, worker).readText()
                if (said == expected) null else "test JVM $worker said ${said.trim().replace('\n', ',')}"
            }
        }
    }.getOrElse { "what ran could not be told ($it)" }

    /**
     * Has Gradle not store the result, and notes that no run over this map is to be told to run none again. In this checkout
     * the result itself keeps the next one from that ([RunsNone]); the note does where `build` is gone, which Gradle does
     * not always see, and would then take the run refused here for up to date.
     */
    fun refuse(task: Task) {
        // Where nothing can be written beside the map, a selecting run has no change set to hand over and runs every test.
        runCatching { note(mapDir).apply { parentFile.mkdirs() }.writeText(FilterRule.mapIdentity(mapDir)) }
        // Throws where Gradle does: a task that fails stores nothing either.
        checkNotNull(METHOD).invoke(task.outputs)
    }

    companion object {
        /** In the project's cache directory, not with the maps: it has to live as long as what Gradle remembers of the run there. */
        private fun note(mapDir: File) = File(mapDir.absoluteFile.parentFile.resolveSibling(MAY_RUN), mapDir.name)

        /** Whether an earlier run over this very map was told to run none and could not show it. */
        fun isRefused(mapDir: File): Boolean = note(mapDir).run { isFile && readText() == FilterRule.mapIdentity(mapDir) }

        /** The test JVM that [suite] stands for; null for one below it, of which code has run. */
        fun workerOf(suite: TestDescriptor): String? =
            WORKER.matchEntire(suite.name)?.groupValues?.get(1).takeIf { suite.className == null && suite.parent?.parent == null }

        private val WORKER = Regex("Gradle Test Executor (\\d+)")
        private const val MAY_RUN = "yoriwake-may-run"

        /** The Gradle versions whose refusal a test of this build has seen work, by exact number. */
        private val TESTED = setOf("8.14", "9.4.1", "9.8.0", "9.9.4")

        /** Gradle's own way to keep a result out of the build cache after the run; internal to it. */
        private val METHOD = runCatching {
            Class.forName("org.gradle.api.internal.TaskOutputsEnterpriseInternal", false, Test::class.java.classLoader)
                .getMethod("doNotStoreInCache").takeIf { it.returnType == Void.TYPE }
        }.getOrNull()

        /** Why no result can be refused here, or null. */
        fun unavailable(version: String = GradleVersion.current().version, refusal: Method? = METHOD): String? = when {
            version !in TESTED -> "to take another change's result was not tested on Gradle $version"
            refusal == null -> "this Gradle cannot keep a result out of the build cache after the run"
            else -> null
        }
    }
}
