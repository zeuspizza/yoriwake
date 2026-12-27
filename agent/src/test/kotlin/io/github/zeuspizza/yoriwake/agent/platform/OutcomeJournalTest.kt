package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Instant
import java.util.Optional
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a test JVM writes of its tests as they happen, line by line. */
class OutcomeJournalTest {

    @TempDir
    lateinit var dir: File

    private val file get() = File(dir, "raw/outcomes/1-2.journal")

    private val journals = mutableListOf<OutcomeJournal>()

    private fun journal() = OutcomeJournal(file).also(journals::add)

    /** Before [dir] is deleted, which Windows refuses with a file in it open. */
    @AfterEach
    fun close() = journals.forEach(OutcomeJournal::close)

    /** Every line but the first and the last, which hold times. */
    private fun lines() = file.readLines().filterNot { it.startsWith("jvm\t") || it.startsWith("exit\t") }

    private val type = "[engine:junit-jupiter]/[class:dev.T]"

    @Test
    fun `a failing test is written with its throwable's class, every event with the number its start gave`() {
        val journal = journal()
        journal.planStart()
        journal.start(type, false)
        journal.start("$type/[method:a()]", true)
        journal.end("$type/[method:a()]", "FAILED", IllegalStateException("no"))
        journal.start("$type/[method:b()]", true)
        journal.end("$type/[method:b()]", "SUCCESSFUL", null)
        journal.end(type, "SUCCESSFUL", null)
        journal.planEnd()
        journal.exit()

        assertEquals(
            listOf(
                "plan-start", "start\t1\tcontainer\t$type", "start\t2\ttest\t$type/[method:a()]",
                "failure\t2\tjava.lang.IllegalStateException", "end\t2\tFAILED",
                "start\t3\ttest\t$type/[method:b()]", "end\t3\tSUCCESSFUL", "end\t1\tSUCCESSFUL", "plan-end",
            ),
            lines(),
        )
        val times = file.readLines().filter { it.startsWith("jvm\t") || it.startsWith("exit\t") }.map { it.split('\t')[1].toLong() }
        assertEquals(2, times.size)
        assertEquals(times.sorted(), times)
    }

    @Test
    fun `nothing of a message is written, and an id with a tab or a line break keeps its line whole`() {
        val journal = journal()
        journal.start("odd\tid\nof a test", true)
        journal.end("odd\tid\nof a test", "FAILED", AssertionError("expected\thunter2\nbut was hunter3"))

        assertFalse("hunter" in file.readText())
        assertEquals(listOf("start", "1", "test", "odd\tid\nof a test"), Tsv.split(lines().first()).toList())
        assertEquals(listOf("failure\t1\tjava.lang.AssertionError", "end\t1\tFAILED"), lines().drop(1))
    }

    @Test
    fun `a second plan in the same JVM goes on counting`() {
        val journal = journal()
        repeat(2) {
            journal.planStart()
            journal.start(type, false)
            journal.end(type, "SUCCESSFUL", null)
            journal.planEnd()
        }

        assertEquals(
            listOf("start\t1\tcontainer\t$type", "start\t2\tcontainer\t$type"),
            lines().filter { it.startsWith("start") },
        )
    }

    @Test
    fun `tests in several threads write whole lines and numbers of their own`() {
        val journal = journal()
        val go = CountDownLatch(1)
        val threads = (1..4).map { t ->
            thread {
                go.await()
                for (n in 1..200) {
                    journal.start("t$t-$n", true)
                    journal.end("t$t-$n", if (n % 2 == 0) "FAILED" else "SUCCESSFUL", if (n % 2 == 0) Error() else null)
                }
            }
        }
        go.countDown()
        threads.forEach(Thread::join)

        val started = lines().filter { it.startsWith("start\t") }.map { it.split('\t') }.associate { it[1] to it[3] }
        assertEquals(800, started.size)
        val failed = lines().filter { it.startsWith("end\t") && it.endsWith("FAILED") }.map { started.getValue(it.split('\t')[1]) }
        assertEquals((1..4).flatMap { t -> (1..200).filter { it % 2 == 0 }.map { "t$t-$it" } }.toSet(), failed.toSet())
        assertEquals(400, failed.size)
    }

    @Test
    fun `a directory that cannot be written is said once, and no event throws`() {
        File(dir, "raw").writeText("a file where the directory should be")
        val said = ByteArrayOutputStream()
        val before = System.out
        System.setOut(PrintStream(said, true))
        try {
            val journal = journal()
            journal.planStart()
            journal.start(type, false)
            journal.end(type, "FAILED", Error())
            journal.exit()
        } finally {
            System.setOut(before)
        }

        assertEquals(1, said.toString().lines().count { "could not write" in it }, said.toString())
        assertContains(said.toString(), "last-run.json may miss failures")
    }

    @Test
    fun `a journal that cannot say it was lost throws nothing either`() {
        File(dir, "raw").writeText("a file where the directory should be")
        val before = System.out
        System.setOut(object : PrintStream(ByteArrayOutputStream()) {
            override fun println(line: String?) = throw SecurityException()
        })
        try {
            journal().start(type, false)
        } finally {
            System.setOut(before)
        }
    }

    private class Process(private val pid: Long, private val started: Long) : ProcessHandle by ProcessHandle.current() {
        var above: ProcessHandle? = null
        override fun pid() = pid
        override fun parent(): Optional<ProcessHandle> = Optional.ofNullable(above)
        override fun info() = object : ProcessHandle.Info by ProcessHandle.current().info() {
            override fun startInstant() = Optional.of(Instant.ofEpochMilli(started))
        }
    }

    @Test
    fun `a process that started after its child is not its parent, and no circle of them is followed`() {
        val outcomes = File(dir, "outcomes").apply { mkdirs() }
        File(outcomes, "30-1.journal").writeText("")
        val daemon = Process(10, started = 100)
        val self = Process(20, started = 200).apply { above = daemon }
        // The pid of the client that started the daemon and ended, now another test JVM's.
        daemon.above = Process(30, started = 300).apply { above = daemon }
        assertFalse(OutcomeJournal.startedByATest(self, outcomes))

        // Started in the same millisecond, where the order cannot tell.
        daemon.above = Process(40, started = 100).apply { above = daemon }
        assertFalse(OutcomeJournal.startedByATest(self, outcomes))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "there is no sh to start it through")
    fun `a process a test starts through a shell script is part of that test`() {
        val shell = ProcessBuilder("sh", "-c", "sleep 60; :").start()
        try {
            val started = generateSequence { Thread.sleep(20); shell.descendants().findFirst().orElse(null) ?: Unit }
                .take(500).firstNotNullOf { it as? ProcessHandle }
            val outcomes = File(dir, "outcomes").apply { mkdirs() }
            File(outcomes, "${shell.pid()}0-1.journal").writeText("")
            assertFalse(OutcomeJournal.startedByATest(started, outcomes))

            File(outcomes, "${ProcessHandle.current().pid()}-1.journal").writeText("")
            assertTrue(OutcomeJournal.startedByATest(started, outcomes))
            assertTrue(OutcomeJournal.startedByATest(shell.toHandle(), outcomes))
        } finally {
            shell.descendants().forEach(ProcessHandle::destroy)
            shell.destroy()
        }
    }
}

/**
 * What the agent's listener journals of the plan that runs these very tests, the outermost one of
 * this JVM. The order matters: the last test reads what the earlier ones left.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JournaledPlanTest {

    private val dir = java.nio.file.Files.createTempDirectory("yoriwake-journal").toFile()
    private val file = File(dir, "raw/outcomes/own.journal")
    private var before: OutcomeJournal? = null
    private var own: OutcomeJournal? = null

    @AfterAll
    fun restore() {
        if (before != null || file.isFile) OutcomeJournal.use(before)
        own?.close()
        assertTrue(dir.deleteRecursively(), "$dir is still there")
    }

    @Test
    @Order(1)
    fun `takes the journal over`() {
        before = OutcomeJournal.use(OutcomeJournal(file).also { own = it })
    }

    @Test
    @Order(2)
    fun `starts a launcher of its own`() {
        val summary = SummaryGeneratingListener()
        System.setProperty(FIXTURE, "true")
        try {
            LauncherFactory.create().execute(
                LauncherDiscoveryRequestBuilder.request()
                    .selectors(DiscoverySelectors.selectClass(Fixture::class.java)).build(),
                summary,
            )
        } finally {
            System.clearProperty(FIXTURE)
        }
        assertEquals(1, summary.summary.testsFailedCount, "the nested launcher ran nothing")
    }

    @Test
    @Order(3)
    fun `the task's own test is journaled, and nothing of a launcher it starts`() {
        val events = file.readLines().map { Tsv.split(it).toList() }
        val nested = events.filter { it[0] == "start" && "starts a launcher" in it[3] }.single()
        assertEquals("test", nested[2])
        assertContains(events, listOf("end", nested[1], "SUCCESSFUL"))
        assertFalse(events.any { Fixture::class.java.name in it.joinToString() || it[0] == "failure" || it[0].startsWith("plan") }, events.toString())
    }

    /** Run only by the nested launcher above; the outer plan skips it. */
    @EnabledIfSystemProperty(named = FIXTURE, matches = "true")
    class Fixture {
        @Test
        fun fails() {
            throw IllegalStateException("on purpose")
        }
    }

    private companion object {
        const val FIXTURE = "yoriwake.test.journalFixture"
    }
}
