package io.github.zeuspizza.yoriwake.gradle.wiring

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.platform.Attestation
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.gradle.api.tasks.testing.Test as TestTask
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestResult
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** When the result of a run told to run no test may stand for another change's. */
class RefusedStoreTest {

    @TempDir
    lateinit var dir: File

    private class Named(private val name: String, private val parent: TestDescriptor?, private val inClass: String? = null, private val composite: Boolean = true) : TestDescriptor {
        override fun getName() = name
        override fun getDisplayName() = name
        override fun getClassName() = inClass
        override fun isComposite() = composite
        override fun getParent() = parent
    }

    private class Result(private val tests: Long) : TestResult {
        override fun getResultType() = TestResult.ResultType.SUCCESS
        override fun getException(): Throwable? = null
        override fun getExceptions() = emptyList<Throwable>()
        override fun getFailures() = emptyList<org.gradle.api.tasks.testing.TestFailure>()
        override fun getAssumptionFailure() = null
        override fun getStartTime() = 0L
        override fun getEndTime() = 0L
        override fun getTestCount() = tests
        override fun getSuccessfulTestCount() = tests
        override fun getFailedTestCount() = 0L
        override fun getSkippedTestCount() = 0L
    }

    private val run = Named("Gradle Test Run :test", null)
    private val test by lazy { ProjectBuilder.builder().withProjectDir(dir).build().tasks.register("t", TestTask::class.java).get() }

    /** Why a run is refused in which [workers] ran, each of which says [said], and [beside] happened. */
    private fun whyNot(workers: Int = 2, said: (Int) -> String? = { Attestation.ofNoTest("d") }, beside: RefusedStore.(TestDescriptor) -> Unit = {}): String? {
        val store = RefusedStore(File(dir, "said"), File(dir, "map"))
        store.expect(test)
        store.beforeSuite(run)
        (1..workers).forEach { number ->
            val worker = Named("Gradle Test Executor $number", run)
            store.beforeSuite(worker)
            said(number)?.let { File(test.systemProperties[AgentContract.ATTESTATION_DIR_PROPERTY].toString(), "$number").writeText(it) }
            if (number == 1) store.beside(worker)
            store.afterSuite(worker, Result(0))
        }
        store.afterSuite(run, Result(0))
        return store.whyNot("d")
    }

    @Test
    fun `a run is kept only where every test JVM shows that nothing started`() {
        assertNull(whyNot())
        assertEquals("Gradle named no test JVM", whyNot(workers = 0))
        // One that left no file, as a test JVM that died does.
        assertContains(whyNot(said = { if (it == 1) Attestation.ofNoTest("d") else null }).orEmpty(), "could not be told")
        val none = Attestation.ofNoTest("d")
        listOf(Attestation.ofNoTest("e"), none.replace("started false", "started true"), none.replace("path false", "path true"), "handed d\n").forEach { other ->
            assertContains(whyNot(said = { if (it == 1) none else other }).orEmpty(), "test JVM 2 said")
        }
        // What Gradle saw counts whatever the test JVM says.
        val started = "a test started"
        assertEquals(started, whyNot { beforeTest(Named("a()", it, "A", composite = false)) })
        assertEquals(started, whyNot { beforeSuite(Named("A", it, "A")) })
        assertEquals(started, whyNot { beforeSuite(Named("Gradle Test Executor 7", it)) })
        assertEquals(started, whyNot { afterSuite(it, Result(1)) })
    }

    @Test
    fun `what an earlier run's test JVMs said counts for no later one`() {
        whyNot()
        val store = RefusedStore(File(dir, "said"), File(dir, "map"))
        store.expect(test)
        store.beforeSuite(run)
        store.beforeSuite(Named("Gradle Test Executor 1", run))
        assertContains(store.whyNot("d").orEmpty(), "could not be told")
    }

    /** Each version in the list has its run of `RefusedStoreFunctionalTest`. */
    @Test
    fun `a result is refused on the Gradle versions tested alone`() {
        assertNull(RefusedStore.unavailable("8.14"))
        listOf("8.13", "8.14.1", "9.9.5", "9.10.0-milestone-3").forEach { assertContains(RefusedStore.unavailable(it).orEmpty(), "not tested on Gradle $it") }
        assertContains(RefusedStore.unavailable("8.14", refusal = null).orEmpty(), "cannot keep a result out")
    }
}
