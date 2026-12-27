package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.DEPENDS_ON_TESTS_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.JUNIT4_HOOK_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.REFUSED_PROPERTY
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUNNER_JUNIT4
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract.RUNNER_TESTNG
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.engines.JUnit4Events
import io.github.zeuspizza.yoriwake.agent.engines.TestNgEvents
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.rules.ErrorCollector
import org.junit.runner.Description
import org.junit.runner.Request
import org.junit.runner.RunWith
import org.junit.runner.notification.Failure
import org.junit.runner.notification.RunListener
import org.junit.runner.notification.RunNotifier
import org.junit.runners.MethodSorters
import org.junit.runners.Parameterized
import org.junit.runners.Suite
import org.testng.IRetryAnalyzer
import org.testng.ITestResult
import org.testng.SkipException
import org.testng.TestNG
import org.testng.annotations.DataProvider
import java.io.File
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What plain JUnit 4 and TestNG leave in a test JVM's journal, from runs of the real runners. */
class PlainRunnerJournalTest {

    @TempDir
    lateinit var dir: File

    private var journals = 0

    /** The last journal's file, a name of its own each, where a map keeps it: the list of failures goes beside `raw/`. */
    private val file get() = File(dir, "raw/outcomes/$journals-2.journal")

    @AfterEach
    fun clear() {
        System.clearProperty(GRADLE_FINISHED)
        System.clearProperty(JUNIT4_HOOK_PROPERTY)
    }

    /** Runs [work] with a journal of its own, closed as a JVM's end closes it. */
    private fun journaled(work: (OutcomeJournal) -> Unit): List<String> {
        journals++
        val journal = OutcomeJournal(file)
        val before = OutcomeJournal.use(journal)
        try {
            work(journal)
        } finally {
            OutcomeJournal.use(before)
        }
        journal.exit()
        journal.close()
        return events()
    }

    /** `outcome type id throwable` of all that started, in that order, and the other lines as they are. */
    private fun events(): List<String> {
        val out = mutableListOf<String>()
        val at = HashMap<String, Int>()
        val thrown = HashMap<String, String>()
        for (fields in file.readLines().map { Tsv.split(it).toList() }) {
            when (fields[0]) {
                "jvm", "exit", "depends-on" -> {}
                "start" -> { at[fields[1]] = out.size; out += "open ${fields[2]} ${fields[3]}" }
                "failure" -> thrown[fields[1]] = " " + fields[2].substringAfterLast('.')
                "end" -> at.getValue(fields[1]).let { out[it] = out[it].replaceFirst("open", fields[2]) + thrown[fields[1]].orEmpty() }
                else -> out += fields.joinToString(" ")
            }
        }
        return out
    }

    private fun junit4(type: Class<*>, method: String? = null) =
        "[engine:junit4]/[class:${type.name}]" + method?.let { "/[method:$it]" }.orEmpty()

    private fun testng(type: Class<*>, method: String? = null) =
        "[engine:testng]/[class:${type.name}]" + method?.let { "/[method:$it]" }.orEmpty()

    /** As the rewritten notifier: each event first to the agent. */
    private class Notifier : RunNotifier() {
        override fun fireTestStarted(description: Description) { JUnit4Events.started(description); super.fireTestStarted(description) }
        override fun fireTestFinished(description: Description) { JUnit4Events.finished(description); super.fireTestFinished(description) }
        override fun fireTestFailure(failure: Failure) { JUnit4Events.failed(failure); super.fireTestFailure(failure) }
        override fun fireTestAssumptionFailed(failure: Failure) { JUnit4Events.aborted(failure); super.fireTestAssumptionFailed(failure) }
    }

    private fun runJUnit4(vararg types: Class<*>, end: Boolean = true) {
        val notifier = Notifier()
        types.forEach { Request.aClass(it).runner.run(notifier) }
        if (end) JUnit4Events.runFinished(null)
    }

    private fun runTestNg(vararg types: Class<*>) {
        // The agent's listener comes by itself, from the service file beside its classes.
        TestNG(false).apply { setUseDefaultListeners(false); setVerbose(0); setTestClasses(types) }.run()
    }

    @FixMethodOrder(MethodSorters.NAME_ASCENDING)
    class Mixed {
        @get:Rule
        val errors = ErrorCollector()

        @org.junit.Test fun aPasses() {}
        @org.junit.Test fun bFails() { throw IllegalStateException("password hunter2") }
        @org.junit.Test fun cTwice() { errors.addError(IllegalArgumentException("hunter2")); errors.addError(IllegalStateException("hunter2")) }
        @org.junit.Test fun dAssumes() = assumeTrue("hunter2", false)
    }

    @Test
    fun `junit4 - each test ends as it did, one with two failures by its first, and no message is written`() {
        assertEquals(
            listOf(
                "plan-start junit4",
                "SUCCESSFUL test ${junit4(Mixed::class.java, "aPasses")}",
                "FAILED test ${junit4(Mixed::class.java, "bFails")} IllegalStateException",
                "FAILED test ${junit4(Mixed::class.java, "cTwice")} IllegalArgumentException",
                "ABORTED test ${junit4(Mixed::class.java, "dAssumes")}",
                "plan-end",
            ),
            journaled { runJUnit4(Mixed::class.java) },
        )
        assertFalse("hunter" in file.readText())
    }

    class SetUpFails {
        companion object {
            @JvmStatic @org.junit.BeforeClass fun setUp() { throw IllegalStateException("no") }
        }
        @org.junit.Test fun never() {}
    }

    class TearDownFails {
        companion object {
            @JvmStatic @org.junit.AfterClass fun tearDown() { throw IllegalStateException("no") }
        }
        @org.junit.Test fun passes() {}
    }

    class NoRunner {
        @org.junit.Test fun takes(@Suppress("UNUSED_PARAMETER") argument: String) {}
    }

    class Passes {
        @org.junit.Test fun passes() {}
    }

    @RunWith(Suite::class)
    @Suite.SuiteClasses(Passes::class)
    class SuiteFails {
        companion object {
            @JvmStatic @org.junit.BeforeClass fun setUp() { throw IllegalStateException("no") }
        }
    }

    @RunWith(Parameterized::class)
    class PerParameter(@Suppress("unused") private val secret: String) {
        companion object {
            @JvmStatic @Parameterized.Parameters(name = "{0}") fun data() = listOf("hunter2")
            @JvmStatic @Parameterized.BeforeParam fun before() { throw IllegalStateException("no") }
        }
        @org.junit.Test fun never() {}
    }

    @Test
    fun `junit4 - a class or suite that fails as a whole is one container of its class`() {
        val events = journaled {
            runJUnit4(SetUpFails::class.java, TearDownFails::class.java, NoRunner::class.java, SuiteFails::class.java, PerParameter::class.java)
        }

        assertEquals(
            listOf(
                "plan-start junit4",
                "FAILED container ${junit4(SetUpFails::class.java)} IllegalStateException",
                "SUCCESSFUL test ${junit4(TearDownFails::class.java, "passes")}",
                "FAILED container ${junit4(TearDownFails::class.java)} IllegalStateException",
                "FAILED container ${junit4(NoRunner::class.java)} InvalidTestClassError",
                "FAILED container ${junit4(SuiteFails::class.java)} IllegalStateException",
                "FAILED container ${junit4(PerParameter::class.java)} IllegalStateException",
                "plan-end",
            ),
            events,
        )
        assertFalse("hunter" in file.readText(), "the name of a parameter run is a text of the test")
    }

    @Test
    fun `junit4 - a failure nothing names is listed without its name, and the journal says it may lack more`() {
        val failure = Failure(Description.createSuiteDescription("password hunter2"), IllegalStateException())

        assertEquals(
            listOf("plan-start junit4", "FAILED container [engine:junit4] IllegalStateException", "unseen junit4"),
            journaled { JUnit4Events.failed(failure) },
        )
        assertFalse("hunter" in file.readText())
    }

    class RunsAnother {
        @org.junit.Test fun outer() {
            runJUnit4Inside(Mixed::class.java)
            JUnit4Events.runFinished(null)
        }
    }

    @Test
    fun `junit4 - a run a test starts on its own thread is part of that test`() {
        assertEquals(
            listOf("plan-start junit4", "SUCCESSFUL test ${junit4(RunsAnother::class.java, "outer")}", "plan-end"),
            journaled { runJUnit4(RunsAnother::class.java) },
        )
    }

    /** JUnit 4's own way to run a class from a `suite()`: its notifier hands each event on to the host's. */
    @Test
    fun `junit4 - a test two notifiers report ends once, and as it did`() {
        val once = journaled { runJUnit4(Mixed::class.java) }

        val twice = journaled {
            val outer = Notifier()
            val inner = Notifier().apply {
                addListener(object : RunListener() {
                    override fun testStarted(description: Description) = outer.fireTestStarted(description)
                    override fun testFinished(description: Description) = outer.fireTestFinished(description)
                    override fun testFailure(failure: Failure) = outer.fireTestFailure(failure)
                    override fun testAssumptionFailure(failure: Failure) = outer.fireTestAssumptionFailed(failure)
                })
            }
            Request.aClass(Mixed::class.java).runner.run(inner)
            JUnit4Events.runFinished(null)
        }

        assertEquals(once, twice)
    }

    @Test
    fun `a run that left every class out is whole, and a JVM that ended before its first test has none`() {
        assertEquals(listOf("plan-start junit4", "plan-end"), journaled { JUnit4Events.runFinished(null) })
        assertEquals(emptyList(), journaled { })
        System.setProperty(GRADLE_FINISHED, "true")
        assertEquals(emptyList(), journaled { }, "Gradle says so of a JUnit Platform run too")
        System.setProperty(JUNIT4_HOOK_PROPERTY, "true")
        assertEquals(listOf("plan-start junit4", "plan-end"), journaled { })
        // Ended within a set-up, which TestNG reports no start of.
        System.clearProperty(GRADLE_FINISHED)
        assertEquals(listOf("plan-start testng"), journaled { TestNgEvents().onExecutionStart() })
    }

    @Test
    fun `junit4 - the host's end of the run ends it as the JVM exits, and never with a test open`() {
        val id = junit4(Passes::class.java, "passes")
        System.setProperty(JUNIT4_HOOK_PROPERTY, "true")
        System.setProperty(GRADLE_FINISHED, "true")
        assertEquals(
            listOf("plan-start junit4", "SUCCESSFUL test $id", "plan-end"),
            journaled { runJUnit4(Passes::class.java, end = false) },
        )
        assertEquals(
            listOf("plan-start junit4", "open test $id"),
            journaled { JUnit4Events.started(Description.createTestDescription(Passes::class.java, "passes")) },
        )
        System.clearProperty(GRADLE_FINISHED)
        assertEquals(listOf("plan-start junit4", "SUCCESSFUL test $id"), journaled { runJUnit4(Passes::class.java, end = false) })
    }

    @Test
    fun `what the build declares per test is said once, and not on a run that was refused`() {
        fun said() = file.readLines().filter { it.startsWith("depends-on") }
        journaled { repeat(2) { runJUnit4(Passes::class.java) } }
        assertEquals(listOf("depends-on\t"), said())

        System.setProperty(DEPENDS_ON_TESTS_PROPERTY, "dev.ATest=db/*.sql")
        try {
            journaled { runJUnit4(Passes::class.java) }
            assertEquals(listOf("depends-on\tdev.ATest=db/*.sql"), said())
            System.setProperty(REFUSED_PROPERTY, "no")
            journaled { runJUnit4(Passes::class.java) }
            assertEquals(emptyList(), said())
        } finally {
            System.clearProperty(DEPENDS_ON_TESTS_PROPERTY)
            System.clearProperty(REFUSED_PROPERTY)
        }
    }

    @Test
    fun `junit4 - a test that starts after the end of a run takes the end back`() {
        assertEquals(
            listOf("plan-start junit4", "SUCCESSFUL test ${junit4(Passes::class.java, "passes")}", "plan-end").let { it + it },
            journaled { repeat(2) { runJUnit4(Passes::class.java) } },
        )
    }

    @Test
    fun `tests of one id at once in two threads each end as they did`() {
        val id = testng(Passes::class.java, "row")
        val events = journaled {
            OutcomeJournal.testStarted(RUNNER_TESTNG, id)
            thread {
                OutcomeJournal.testStarted(RUNNER_TESTNG, id)
                OutcomeJournal.testFinished(RUNNER_TESTNG, id, "FAILED", IllegalStateException())
            }.join()
            OutcomeJournal.testFinished(RUNNER_TESTNG, id, "SUCCESSFUL", null)
        }

        assertEquals(listOf("plan-start testng", "SUCCESSFUL test $id", "FAILED test $id IllegalStateException"), events)
    }

    @Test
    fun `a failure of a test that never started is written, but not one of a run inside an open test`() {
        val open = junit4(Mixed::class.java, "aPasses")
        val sibling = junit4(Mixed::class.java, "bFails")
        val events = journaled {
            OutcomeJournal.testNotPassed(RUNNER_JUNIT4, sibling, "FAILED", Error())
            OutcomeJournal.testStarted(RUNNER_JUNIT4, open)
            OutcomeJournal.testNotPassed(RUNNER_JUNIT4, junit4(Passes::class.java, "passes"), "FAILED", Error())
            OutcomeJournal.containerFailed(RUNNER_JUNIT4, junit4(Passes::class.java), Error())
            OutcomeJournal.containerFailed(RUNNER_JUNIT4, junit4(Mixed::class.java), Error())
            OutcomeJournal.testFinished(RUNNER_JUNIT4, open, null, null)
        }

        assertEquals(
            listOf("plan-start junit4", "FAILED test $sibling Error", "SUCCESSFUL test $open", "FAILED container ${junit4(Mixed::class.java)} Error"),
            events,
        )
    }

    @Test
    fun `the first runner owns the journal, and another inside its test or plan adds nothing`() {
        val plain = junit4(Passes::class.java, "passes")
        val ng = testng(Passes::class.java, "passes")
        assertEquals(
            listOf("plan-start junit4", "SUCCESSFUL test $plain", "SUCCESSFUL test $plain"),
            journaled { journal ->
                OutcomeJournal.testStarted(RUNNER_JUNIT4, plain)
                journal.planStart(); journal.start("[engine:x]", true); journal.end("[engine:x]", "FAILED", Error()); journal.planEnd()
                OutcomeJournal.testFinished(RUNNER_TESTNG, ng, "FAILED", Error())
                OutcomeJournal.testFinished(RUNNER_JUNIT4, plain, null, null)
                OutcomeJournal.testStarted(RUNNER_JUNIT4, plain)
                OutcomeJournal.testFinished(RUNNER_JUNIT4, plain, null, null)
            },
        )
        assertEquals(
            listOf("plan-start", "SUCCESSFUL test [engine:x]", "plan-end"),
            journaled { journal ->
                journal.planStart()
                journal.start("[engine:x]", true)
                OutcomeJournal.testStarted(RUNNER_TESTNG, ng)
                OutcomeJournal.testFinished(RUNNER_TESTNG, ng, "FAILED", Error())
                OutcomeJournal.runFinished(RUNNER_TESTNG)
                journal.end("[engine:x]", "SUCCESSFUL", null)
                journal.planEnd()
            },
        )
    }

    @Test
    fun `a second runner outside the first one's tests is said`() {
        val ng = testng(Passes::class.java, "passes")
        assertEquals(
            listOf("plan-start testng", "FAILED test $ng Error", "unseen junit-platform"),
            journaled { journal ->
                OutcomeJournal.testFinished(RUNNER_TESTNG, ng, "FAILED", Error())
                journal.planStart()
                journal.start("[engine:x]", true)
            },
        )
    }

    class Again : IRetryAnalyzer {
        private var left = 2
        override fun retry(result: ITestResult) = left-- > 0
    }

    class Ng {
        @DataProvider fun rows() = arrayOf(arrayOf(1), arrayOf(2))
        @org.testng.annotations.Test(dataProvider = "rows", priority = 1) fun eachRow(row: Int) { check(row == 2) { "hunter2" } }
        @org.testng.annotations.Test(priority = 2) fun skips() { throw SkipException("hunter2") }
        @org.testng.annotations.Test(priority = 3, groups = ["first"]) fun fails() { throw IllegalArgumentException("hunter2") }
        @org.testng.annotations.Test(priority = 4, dependsOnGroups = ["first"]) fun depends() {}
        @org.testng.annotations.Test(priority = 5, successPercentage = 50, invocationCount = 2) fun percentage() { check(count++ > 0) { "hunter2" } }
        @org.testng.annotations.Test(priority = 6, retryAnalyzer = Again::class) fun retried() { check(tries++ == 2) { "hunter2" } }
        @org.testng.annotations.Test(priority = 7, retryAnalyzer = Again::class) fun retriedInVain() { check(false) { "hunter2" } }
        private var count = 0
        private var tries = 0
    }

    @Test
    fun `testng - each invocation ends as it did, a skip is no failure and a retried attempt says so`() {
        fun id(method: String) = testng(Ng::class.java, method)
        assertEquals(
            listOf(
                "plan-start testng",
                "FAILED test ${id("eachRow")} IllegalStateException", "SUCCESSFUL test ${id("eachRow")}",
                "ABORTED test ${id("skips")}",
                "FAILED test ${id("fails")} IllegalArgumentException",
                "ABORTED test ${id("depends")}",
                "SUCCESSFUL test ${id("percentage")}", "SUCCESSFUL test ${id("percentage")}",
                "RETRIED test ${id("retried")} IllegalStateException", "RETRIED test ${id("retried")} IllegalStateException", "SUCCESSFUL test ${id("retried")}",
                "RETRIED test ${id("retriedInVain")} IllegalStateException", "RETRIED test ${id("retriedInVain")} IllegalStateException",
                "FAILED test ${id("retriedInVain")} IllegalStateException",
                "plan-end",
            ),
            journaled { runTestNg(Ng::class.java) },
        )
        assertFalse("hunter" in file.readText())
    }

    class NgSetUp {
        @org.testng.annotations.BeforeMethod fun setUp() { throw IllegalStateException("no") }
        @org.testng.annotations.Test fun a() {}
        @org.testng.annotations.Test fun b() {}
        @org.testng.annotations.Test fun c() {}
    }

    class NgTearDown {
        @org.testng.annotations.AfterMethod fun tearDown() { throw IllegalStateException("no") }
        @org.testng.annotations.Test fun a() {}
    }

    @Test
    fun `testng - a configuration method that fails is one container of its class, and the tests it skips are no failures`() {
        assertEquals(
            listOf("plan-start testng", "FAILED container ${testng(NgSetUp::class.java)} IllegalStateException") +
                listOf("a", "b", "c").map { "ABORTED test ${testng(NgSetUp::class.java, it)}" } + "plan-end",
            journaled { runTestNg(NgSetUp::class.java) },
        )
        assertEquals(
            setOf("plan-start testng", "SUCCESSFUL test ${testng(NgTearDown::class.java, "a")}", "FAILED container ${testng(NgTearDown::class.java)} IllegalStateException", "plan-end"),
            journaled { runTestNg(NgTearDown::class.java) }.toSet(),
        )
    }

    class NgInside {
        @org.testng.annotations.Test fun outer() {
            TestNG(false).apply { setUseDefaultListeners(false); setVerbose(0); setTestClasses(arrayOf(NgSetUp::class.java, Ng::class.java)) }.run()
        }
    }

    @Test
    fun `testng - a run a test starts on its own thread is part of that test`() {
        assertEquals(
            listOf("plan-start testng", "SUCCESSFUL test ${testng(NgInside::class.java, "outer")}", "plan-end"),
            journaled { runTestNg(NgInside::class.java) },
        )
    }

    /** An event no runner of this version sends, whose every answer throws. */
    @Test
    fun `an event that cannot be read ends nothing and is said`() {
        class Broken { @Suppress("unused") fun getDescription(): Any = throw IllegalStateException() }
        assertEquals(listOf("unseen junit4"), journaled { JUnit4Events.failed(Broken()) })
        assertEquals(listOf("unseen testng"), journaled { TestNgEvents().onConfigurationFailure(null) })
    }

    private companion object {
        const val GRADLE_FINISHED = "yoriwake.junit4.runFinished"

        fun runJUnit4Inside(type: Class<*>) = Request.aClass(type).runner.run(Notifier())
    }
}
