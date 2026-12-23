package io.github.zeuspizza.yoriwake.agent.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.engines.TestNgEvents
import io.github.zeuspizza.yoriwake.agent.host.GradleHost
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The bookkeeping that decides which test owns which coverage window. A mistake here does not
 * throw: it writes a record under the wrong id, and a later run skips a test it should have run.
 */
class CaptureSessionTest {

    private val alpha = "[engine:junit-jupiter]/[class:com.acme.AlphaTest]/[method:one()]"
    private val beta = "[engine:junit-jupiter]/[class:com.acme.BetaTest]/[method:two()]"

    @TempDir
    lateinit var records: File

    private val sessions = mutableListOf<CaptureSession>()

    private val stubAgent = object : JacocoAgent {
        override fun version() = "stub"
        override fun takeExecutionData() = ByteArray(1)
    }

    private fun session(nestedRuns: Boolean = true): CaptureSession =
        CaptureSession.open(stubAgent, records, "0", nestedRuns).also { sessions += it }

    /** Ends every session: Windows will not delete a file a handle still holds. */
    @AfterEach
    fun release() {
        sessions.forEach { it.endAtShutdown(false) }
        JvmSession.reset()
    }

    private fun recorded(): List<Pair<String, String>> =
        File(records, "worker-0/${AgentContract.INDEX_FILE}").readLines().map {
            val columns = it.split('\t')
            columns[3] to columns[4]
        }

    @Test
    fun `a failure is on disk when its test finishes, not when the run ends`() {
        // Gradle's --fail-fast stops the JVM after the first failure. On Windows that is
        // TerminateProcess: no shutdown hook runs, and a buffered record would be lost, leaving the
        // map to say the test passed. This narrows the window, it cannot close it: Gradle may hear
        // of the failure and stop the JVM first, which is why the decode also reads Gradle's report.
        val session = session()
        session.started(alpha)
        session.finished(alpha, null)
        session.started(beta)
        session.failed(beta)
        session.finished(beta, null)

        // The tests' own rows; the session's class and unattributed windows ride along as NONE.
        assertEquals(listOf("SUCCESSFUL" to alpha, "FAILED" to beta), recorded().filter { it.first != "NONE" })
    }

    // An engine that starts a test and never finishes it, as kotest does under a container timeout.

    private val container = "[engine:kotest]/[spec:TimeoutSpec]/[test:context]"
    private val leftOpen = "$container/[test:timeout a]"
    private val later = "[engine:kotest]/[spec:LaterSpec]/[test:runs]"

    private fun complete() = File(records, "worker-0/${AgentContract.PLAN_COMPLETE_FILE}").isFile

    @Test
    fun `a test left open is closed not known to pass when its container finishes, and the next keeps its outcome`() {
        val session = session(nestedRuns = false)
        session.started(leftOpen)
        session.containerFinished(container)
        session.started(later)
        session.finished(later, null)
        session.endRun()

        assertEquals(listOf("UNKNOWN" to leftOpen, "SUCCESSFUL" to later), recorded().filter { it.first != "NONE" })
        assertTrue(complete(), "the worker was not marked complete")
    }

    @Test
    fun `a finish that comes after its container closed the test takes nothing from the next test`() {
        val session = session(nestedRuns = false)
        session.started(leftOpen)
        session.containerFinished(container)
        session.started(later)
        session.finished(leftOpen, null)
        session.finished(later, null)
        session.endRun()

        assertEquals(listOf("UNKNOWN" to leftOpen, "SUCCESSFUL" to later), recorded().filter { it.first != "NONE" })
    }

    @Test
    fun `a failed container over a test left open records it not known to pass, then failed`() {
        val session = session(nestedRuns = false)
        session.started(leftOpen)
        session.containerFinished(container)
        session.failedByContainer(container) { listOf(leftOpen) }
        session.endRun()

        assertEquals(listOf("UNKNOWN" to leftOpen, "FAILED" to leftOpen), recorded().filter { it.first != "NONE" })
    }

    @Test
    fun `a test still open when the plan finishes is closed not known to pass, and the worker completes`() {
        val session = session(nestedRuns = false)
        session.started(leftOpen)
        session.endRun()

        assertEquals(listOf("UNKNOWN" to leftOpen), recorded().filter { it.first != "NONE" })
        assertTrue(complete(), "the worker was not marked complete")
    }

    @Test
    fun `a test still open at JVM shutdown leaves the worker incomplete`() {
        val session = session(nestedRuns = false)
        session.started(leftOpen)
        session.endAtShutdown(true)

        assertFalse(complete(), "a JVM that ended mid-test was marked complete")
    }

    @Test
    fun `a container finishing with nothing open beneath it records nothing`() {
        val session = session(nestedRuns = false)
        session.started(later)
        session.containerFinished(container)
        session.finished(later, null)
        session.endRun()

        assertEquals(listOf("SUCCESSFUL" to later), recorded().filter { it.first != "NONE" })
    }

    @Test
    fun `two tests overlapping, one never finished, are both not known to pass and the worker completes`() {
        val session = session(nestedRuns = false)
        session.started(leftOpen)
        session.started(later)
        session.finished(later, null)
        session.endRun()

        assertEquals(setOf("UNKNOWN" to leftOpen, "UNKNOWN" to later), recorded().filter { it.first != "NONE" }.toSet())
        assertTrue(complete(), "the worker was not marked complete")
    }

    @Test
    fun `a test that runs another test inside itself keeps its own window`() {
        // A test that hands a class to JUnitCore fires nested notifications; reading them flatly
        // would close the outer test's window at the inner test's start and lose its coverage.
        val session = session()
        session.started(alpha)
        session.started(beta)

        assertEquals(listOf(alpha, beta), session.inProgress())
        assertTrue(
            session.unattributable().isEmpty(),
            "same-thread nesting is ordinary, not a reason to give up on attribution",
        )

        session.finished(beta, null)
        session.finished(alpha, null)

        assertTrue(session.inProgress().isEmpty())
    }

    @Test
    fun `two tests open at once on different threads are both marked unattributable`() {
        // Not nesting: two tests sharing one JaCoCo window. Neither can be attributed, so both are
        // forced.
        val session = session()
        session.started(alpha)

        val onAnotherThread = CountDownLatch(1)
        Thread {
            runCatching { session.started(beta) }
            onAnotherThread.countDown()
        }.start()
        assertTrue(onAnotherThread.await(5, TimeUnit.SECONDS), "the second start never ran")

        val unattributable = session.unattributable()
        assertTrue(alpha in unattributable, "the enclosing test was left attributable: $unattributable")
        assertTrue(beta in unattributable, "the concurrent test was left attributable: $unattributable")
    }

    @Test
    fun `two overlapping tests in one thread record as unknown where no nested run can reach the events`() {
        // A Launcher's nested run has a listener of its own, so a Platform test starting inside
        // another that is not its parent shares its window: parallel execution, not nesting.
        val session = session(nestedRuns = false)
        session.started(alpha)
        session.started(beta)
        session.finished(beta, "SUCCESSFUL")
        session.finished(alpha, "SUCCESSFUL")
        session.endRun()

        val outcomes = recorded().filter { it.second == alpha || it.second == beta }
        assertEquals(listOf("UNKNOWN" to beta, "UNKNOWN" to alpha), outcomes)
    }

    @Test
    fun `a test the engine reports inside its parent keeps a window of its own`() {
        // A Spock iteration inside its feature: the selector reads the iterations' records.
        val feature = "[engine:spock]/[spec:com.acme.HandlerSpec]/[feature:f]"
        val session = session(nestedRuns = false)
        session.started(feature)
        session.started("$feature/[iteration:0]")
        session.finished("$feature/[iteration:0]", "SUCCESSFUL")
        session.finished(feature, "SUCCESSFUL")
        session.endRun()

        val tests = recorded().filter { it.first != AgentContract.OUTCOME_NOT_A_TEST }
        assertEquals(listOf("SUCCESSFUL" to "$feature/[iteration:0]", "SUCCESSFUL" to feature), tests)
    }

    @Test
    fun `a finish for a test that never started does not corrupt the stack`() {
        // Runners do surprising things, and a stray notification must not leave the bookkeeping in
        // a state where the NEXT test's coverage lands under a dead id.
        val session = session()
        session.finished(beta, null)

        assertTrue(session.inProgress().isEmpty())

        session.started(alpha)
        assertEquals(listOf(alpha), session.inProgress())
    }

    @Test
    fun `a failure recorded for an open test does not close it`() {
        val session = session()
        session.started(alpha)
        session.failed(alpha)

        assertEquals(listOf(alpha), session.inProgress())
    }

    // The window between two tests holds the earlier class's teardown and the next class's setup,
    // so it is filed under the classes either side; a side whose id names no class leaves it no
    // test's, or a change only that side reaches would never select its class.

    private val vintage = "[engine:junit-vintage]/[runner:com.acme.OldTest]/[test:t(com.acme.OldTest)]"
    private val kotest = "[engine:kotest]/[spec:com.acme.KoSpec]/[test:runs]"
    private val alphaClass = "[yoriwake:class][engine:junit-jupiter]/[class:com.acme.AlphaTest]"
    private val betaClass = "[yoriwake:class][engine:junit-jupiter]/[class:com.acme.BetaTest]"

    private val unattributed = AgentContract.UNATTRIBUTED_RECORD_ID

    /** The window ids recorded, in order, for tests run one after another after the plan's start. */
    private fun windowsAround(vararg tests: String): List<String> {
        val session = session()
        session.startupEnded()
        for (test in tests) {
            session.started(test)
            session.finished(test, "SUCCESSFUL")
        }
        session.endRun()
        return recorded().filter { it.first == AgentContract.OUTCOME_NOT_A_TEST }.map { it.second }
    }

    @Test
    fun `a window after a vintage test and before a Jupiter class belongs to no test`() {
        assertEquals(listOf(unattributed, unattributed, unattributed, alphaClass), windowsAround(vintage, alpha))
    }

    @Test
    fun `a window after a Kotest spec and before a Jupiter class belongs to no test`() {
        assertEquals(listOf(unattributed, unattributed, unattributed, alphaClass), windowsAround(kotest, alpha))
    }

    @Test
    fun `a window after a Jupiter class and before a vintage test belongs to no test`() {
        assertEquals(listOf(unattributed, alphaClass, unattributed, unattributed), windowsAround(alpha, vintage))
    }

    @Test
    fun `the window before the first test is its class's setup, and the tail its teardown`() {
        assertEquals(listOf(unattributed, alphaClass, alphaClass), windowsAround(alpha))
    }

    @Test
    fun `the windows around a lone vintage test belong to no test`() {
        assertEquals(listOf(unattributed, unattributed, unattributed), windowsAround(vintage))
    }

    @Test
    fun `a window between two classes names both`() {
        val both = "$alphaClass|${betaClass.removePrefix(AgentContract.CLASS_SCOPED_RECORD_PREFIX)}"
        assertEquals(listOf(unattributed, alphaClass, both, betaClass), windowsAround(alpha, beta))
    }

    @Test
    fun `a window between two tests of one class names it once`() {
        val alphaTwo = alpha.replace("one()", "three()")
        assertEquals(listOf(unattributed, alphaClass, alphaClass, alphaClass), windowsAround(alpha, alphaTwo))
    }

    @Test
    fun `the class scope of a test id is read to the closing bracket, and unknown shapes answer null`() {
        assertEquals("[engine:junit-jupiter]/[class:com.acme.AlphaTest]", CaptureSession.classScopeOf(alpha))
        assertEquals(null, CaptureSession.classScopeOf("no-class-segment-here"))
        assertEquals(null, CaptureSession.classScopeOf(null))
    }

    @Test
    fun `an id whose class segment is never closed answers null rather than running off the end`() {
        assertEquals(null, CaptureSession.classScopeOf("[engine:x]/[class:com.acme.Unterminated"))
    }

    @Test
    fun `nesting three deep unwinds in order`() {
        val gamma = "[engine:junit-jupiter]/[class:com.acme.GammaTest]/[method:three()]"
        val session = session()
        session.started(alpha)
        session.started(beta)
        session.started(gamma)

        assertEquals(listOf(alpha, beta, gamma), session.inProgress())

        session.finished(gamma, null)
        assertEquals(listOf(alpha, beta), session.inProgress())
        session.finished(beta, null)
        session.finished(alpha, null)
        assertTrue(session.inProgress().isEmpty())
    }

    private val completionMarker get() = File(records, "worker-0/${AgentContract.PLAN_COMPLETE_FILE}")

    /** The JVM-wide session's shutdown hook, run in place. */
    private fun shutDown(session: CaptureSession) {
        JvmSession.install(session)
        JvmSession.shutdown()
    }

    @Test
    fun `a JVM that shuts down without the runner saying it finished is not marked complete`() {
        // The shutdown hook runs on System.exit mid-run as readily as at the end, so it must not
        // write the marker unconditionally.
        val session = session()
        session.started(alpha)
        session.finished(alpha, null)
        shutDown(session)

        assertFalse(completionMarker.exists(), "a run nobody said finished was marked complete")
    }

    @Test
    fun `TestNG's end of execution marks the run complete`() {
        val session = session()
        JvmSession.install(session)
        session.started(alpha)
        session.finished(alpha, null)
        TestNgEvents().onExecutionFinish()
        shutDown(session)

        assertTrue(completionMarker.isFile, "a finished TestNG run wrote no completion marker")
    }

    @Test
    fun `a TestNG dry run reaches no capture`() {
        // The Platform's TestNG engine discovers by a dry run, before the plan starts. Taken as a
        // real run, it hands TestNG's listener the JVM's capture, and the Platform's listener, the
        // one that sees every engine, records nothing.
        val session = session()
        JvmSession.install(session)
        val events = TestNgEvents()
        val gamma = testNgResult("com.acme.GammaTest", "three")
        System.setProperty("testng.mode.dryrun", "true")
        try {
            events.onTestStart(gamma)
            events.onTestSuccess(gamma)
            events.onExecutionFinish()
        } finally {
            System.clearProperty("testng.mode.dryrun")
        }
        shutDown(session)

        assertTrue(recorded().none { it.second.contains("GammaTest") }, "a dry run recorded a test: ${recorded()}")
        assertFalse(completionMarker.exists(), "a dry run's end marked the run complete")
    }

    /** A TestNG result for one method, without running TestNG. */
    private fun testNgResult(className: String, methodName: String): org.testng.ITestResult {
        fun <T> proxy(type: Class<T>, answer: (String) -> Any?): T = type.cast(
            java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
                answer(method.name)
            }
        )
        val testClass = proxy(org.testng.ITestClass::class.java) { if (it == "getName") className else null }
        val method = proxy(org.testng.ITestNGMethod::class.java) { if (it == "getMethodName") methodName else null }
        return proxy(org.testng.ITestResult::class.java) {
            when (it) {
                "getTestClass" -> testClass
                "getMethod" -> method
                else -> null
            }
        }
    }

    @Test
    fun `Gradle's JUnit 4 processor stopping marks the run complete`() {
        val session = session()
        session.started(alpha)
        session.finished(alpha, null)
        System.setProperty(GradleHost.RUN_FINISHED_PROPERTY, "true")
        try {
            shutDown(session)
        } finally {
            System.clearProperty(GradleHost.RUN_FINISHED_PROPERTY)
        }

        assertTrue(completionMarker.isFile, "a finished JUnit 4 run wrote no completion marker")
    }

    @Test
    fun `an end of run inside an open test is a nested run's, not this one's`() {
        val session = session()
        session.started(alpha)
        session.runFinished()
        shutDown(session)

        assertFalse(completionMarker.exists(), "a nested run's end marked the outer run complete")
    }

    @Test
    fun `a class-level failure with no test open records every test beneath it failed`() {
        // A teardown that throws after its tests passed: each is now known not to pass.
        val session = session()
        session.started(alpha)
        session.finished(alpha, null)
        session.failedByContainer("[engine:junit4]/[class:com.acme.AlphaTest]") { listOf(alpha, beta) }

        assertEquals(
            listOf("FAILED" to alpha, "FAILED" to beta),
            recorded().filter { it.first == "FAILED" },
        )
    }

    @Test
    fun `a test an assumption skipped is aborted, one that failed too is failed, and the next run of either starts clean`() {
        val session = session()
        session.started(alpha)
        session.aborted(alpha)
        session.finished(alpha, null)
        session.started(beta)
        session.failed(beta)
        session.aborted(beta)
        session.finished(beta, null)
        session.started(alpha)
        session.finished(alpha, null)
        session.started(beta)
        session.finished(beta, null)
        shutDown(session)

        assertEquals(
            listOf("ABORTED" to alpha, "FAILED" to beta, "SUCCESSFUL" to alpha, "SUCCESSFUL" to beta),
            recorded().filter { it.first != "NONE" },
        )
    }

    @Test
    fun `a class-level assumption records every test beneath it aborted, and leaves a failed one its record`() {
        val session = session()
        session.started(alpha)
        session.failed(alpha)
        session.finished(alpha, null)
        session.abortedByContainer("[engine:junit4]/[class:com.acme.AlphaTest]") { listOf(alpha, beta) }

        assertEquals(
            listOf("FAILED" to alpha, "ABORTED" to alpha, "ABORTED" to beta),
            recorded().filter { it.first != "NONE" },
        )
    }

    @Test
    fun `a class-level failure inside an open test is a nested run's, and records nothing`() {
        // A runner test that hands a fixture class with a failing teardown to JUnitCore.
        val session = session()
        session.started(alpha)
        session.failedByContainer("[engine:junit4]/[class:com.acme.Fixture]") { listOf(beta) }
        session.finished(alpha, null)
        session.endAtShutdown(false)

        assertEquals(listOf("SUCCESSFUL" to alpha), recorded().filter { it.first != "NONE" })
    }

    @Test
    fun `a test that starts after the run said it finished makes it unfinished again`() {
        val session = session()
        session.started(alpha)
        session.finished(alpha, null)
        session.runFinished()
        session.started(beta)
        session.finished(beta, null)
        shutDown(session)

        assertFalse(completionMarker.exists(), "a run that went on after finishing was marked complete")
    }

    @Test
    fun `the JVM-wide session does not capture while another capture holds the claim`() {
        // TestNG on the Platform reports every test to the Platform's listener and to TestNG's
        // own; two captures resetting one JVM's coverage would each record windows that are wrong.
        System.setProperty(AgentContract.RECORDS_DIR_PROPERTY, records.path)
        val held = CaptureClaim.take(CaptureSessionTest::class.java)!!
        try {
            JvmSession.EVENTS.started(alpha)
            JvmSession.EVENTS.finished(alpha, null)
        } finally {
            held.release()
            System.clearProperty(AgentContract.RECORDS_DIR_PROPERTY)
        }

        assertTrue(records.listFiles().orEmpty().isEmpty(), "a second capture wrote ${records.list()?.toList()}")
    }

    /** Touches handed out one batch per drain, observation complete unless [incomplete] says not. */
    private class ScriptedTouches(
        vararg batches: List<Array<String>>,
        val incomplete: String? = null,
        val lookups: String? = null,
    ) : CaptureSession.Touches {
        private val pending = ArrayDeque(batches.toList())
        var started = false
        override fun drain(): List<Array<String>> = pending.removeFirstOrNull() ?: emptyList()
        override fun incomplete(): String? = incomplete
        override fun lookupsIncomplete(): String? = lookups
        override fun planStarted() { started = true }
    }

    private fun touchLines(): List<String> =
        File(records, "worker-0/${AgentContract.TOUCHES_FILE}").readLines()

    @Test
    fun `a class first loaded inside a test is filed under that test's record`() {
        val session = CaptureSession.open(
            stubAgent, records, "0", true,
            ScriptedTouches(
                emptyList(),
                listOf(arrayOf(AgentContract.TOUCH_LOADED, "com.acme.Rates")),
            ),
        ).also { sessions += it }
        session.started(alpha)
        session.finished(alpha, null)
        session.endRun()

        val alphaSequence = File(records, "worker-0/${AgentContract.INDEX_FILE}").readLines()
            .map { it.split('\t') }.single { it[4] == alpha }[0]
        assertEquals(
            listOf(
                "2\t${AgentContract.TOUCH_PLAN_STARTED}\t",
                "$alphaSequence\t${AgentContract.TOUCH_LOADED}\tcom.acme.Rates",
                AgentContract.TOUCHES_COMPLETE,
            ),
            touchLines(),
        )
    }

    @Test
    fun `an observation that is not complete says so once, at the first record`() {
        val session = CaptureSession.open(
            stubAgent, records, "0", true, ScriptedTouches(incomplete = "no hooks"),
        ).also { sessions += it }
        session.started(alpha)
        session.finished(alpha, null)
        session.endRun()

        assertEquals(
            listOf("1\t${AgentContract.TOUCH_ALL}\tno hooks", "2\t${AgentContract.TOUCH_PLAN_STARTED}\t", AgentContract.TOUCHES_COMPLETE),
            touchLines(),
        )
    }

    @Test
    fun `touches from a run that never ended are not marked complete`() {
        // Ended only by the teardown, after the assertion: the JVM died, so nothing may vouch for
        // what it did not report.
        val session = CaptureSession.open(stubAgent, records, "0", true, ScriptedTouches()).also { sessions += it }
        session.started(alpha)
        session.finished(alpha, null)

        assertFalse(File(records, "worker-0/${AgentContract.TOUCHES_FILE}").readLines().contains(AgentContract.TOUCHES_COMPLETE))
    }

    @Test
    fun `the plan's start is marked once, after what discovery touched`() {
        val touches = ScriptedTouches(listOf(arrayOf(AgentContract.TOUCH_LOOKUP, "com.acme.AlphaTest")))
        val session = CaptureSession.open(stubAgent, records, "0", true, touches).also { sessions += it }
        session.started(alpha)
        session.finished(alpha, null)
        session.endRun()

        assertTrue(touches.started)
        assertEquals(
            listOf("1\t${AgentContract.TOUCH_LOOKUP}\tcom.acme.AlphaTest", "2\t${AgentContract.TOUCH_PLAN_STARTED}\t"),
            touchLines().take(2),
        )
    }

    @Test
    fun `lookups the agent could not observe are filed as a lookup of every class`() {
        val session = CaptureSession.open(
            stubAgent, records, "0", true, ScriptedTouches(lookups = "no lookup hooks"),
        ).also { sessions += it }
        session.started(alpha)
        session.finished(alpha, null)
        session.endRun()

        assertTrue(touchLines().contains("1\t${AgentContract.TOUCH_LOOKUP}\t${AgentContract.FIRST_TOUCH_ANY}"), "${touchLines()}")
    }

    @Test
    fun `a capture whose agent finds another started by its end is not marked complete`() {
        val agent = object : JacocoAgent {
            override fun version() = "stub"
            override fun takeExecutionData() = ByteArray(1)
            override fun anotherStarted() = "a second JaCoCo agent, internal_0c3, started during the run"
        }
        val session = CaptureSession.open(agent, records, "0", true).also { sessions += it }
        session.started(alpha)
        session.finished(alpha, null)
        session.endRun()

        assertFalse(complete(), "the worker was marked complete")
    }

    @Test
    fun `what is read as one plan closes and before the next starts is in the next plan's touches, before its start`(@TempDir root: File) {
        fun file(name: String) = File(root, name).apply { writeText(name) }
        val (inTest, closing, between, again) = listOf("in-test.txt", "closing.txt", "between.txt", "again.txt").map(::file)
        val recorder = TouchRecorder(root.path)
        val agent = object : JacocoAgent {
            override fun version() = "stub"
            override fun takeExecutionData() = ByteArray(1)
            // Asked once the plan's last touches are drained.
            override fun anotherStarted(): String? = null.also { recorder.read(closing) }
        }
        fun plan(worker: String, id: String, read: File): List<List<String>> {
            val session = CaptureSession.open(agent, records, worker, false, recorder).also { sessions += it }
            session.startupEnded()
            session.started(id)
            recorder.read(read)
            recorder.read(again)
            session.finished(id, "SUCCESSFUL")
            session.endRun()
            return File(records, "worker-$worker/${AgentContract.TOUCHES_FILE}").readLines().map { it.split('\t') }
        }

        val first = plan("0", alpha, inTest)
        recorder.read(between)
        val second = plan("0${AgentContract.PLAN_DIR_SUFFIX}2", beta, inTest)

        fun reads(rows: List<List<String>>) = rows.filter { it.getOrNull(1) == AgentContract.TOUCH_RESOURCE }.map { File(it[2]).name }
        assertEquals(listOf("in-test.txt", "again.txt"), reads(first))
        assertEquals(listOf("closing.txt", "between.txt"), reads(second), "the recorder keeps the first read only")
        assertEquals(listOf("closing.txt", "between.txt"), reads(second.takeWhile { it.getOrNull(1) != AgentContract.TOUCH_PLAN_STARTED }))
    }
}
