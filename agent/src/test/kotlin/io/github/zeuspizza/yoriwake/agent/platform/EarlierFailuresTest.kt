package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a test JVM reads of the failures in those before it, as their journals list them. */
class EarlierFailuresTest {

    @TempDir
    lateinit var dir: File

    private val outcomes get() = File(dir, "raw/outcomes")
    private val lists get() = File(dir, "failures-build-1")
    private val journals = mutableListOf<OutcomeJournal>()
    private var before: OutcomeJournal? = null

    @BeforeEach
    fun ofThisBuild() {
        // The build this test runs in may record: its journal is not the one asked about here.
        before = OutcomeJournal.use(null)
        System.setProperty(AgentContract.BUILD_PROPERTY, "build-1")
    }

    @AfterEach
    fun close() {
        OutcomeJournal.use(before)
        System.clearProperty(AgentContract.BUILD_PROPERTY)
        journals.forEach(OutcomeJournal::close)
    }

    private fun journal(name: String = "1-2") = OutcomeJournal(File(outcomes, "$name.journal")).also(journals::add)

    private fun earlier() = EarlierFailures.`in`(dir)

    private val type = "[engine:junit-jupiter]/[class:dev.T]"
    private val a = "$type/[method:a()]"
    private val b = "$type/[method:b()]"

    private fun OutcomeJournal.ran(id: String, status: String) {
        start(id, true)
        end(id, status, null)
    }

    @Test
    fun `a failed test is told from one that passed, was skipped or is run again by its own framework`() {
        journal().apply {
            ran(a, "FAILED")
            ran(b, "SUCCESSFUL")
            ran("$type/[method:c()]", "ABORTED")
            plainEnd("testng", "$type/[method:d()]", AgentContract.JOURNAL_RETRIED, null)
        }.exit()

        val earlier = earlier()
        assertNull(earlier.unknown())
        assertTrue(earlier.covers(a))
        assertEquals(listOf(false, false, false), listOf("b()", "c()", "d()").map { earlier.covers("$type/[method:$it]") })
    }

    @Test
    fun `a failed class covers its tests, and a failed invocation its method, but neither a name that begins alike`() {
        val row = "$type/[test-template:rows(int)]"
        journal().apply {
            start("[engine:junit-jupiter]/[class:dev.Setup]", false)
            end("[engine:junit-jupiter]/[class:dev.Setup]", "FAILED", null)
            ran("$row/[test-template-invocation:#2]", "FAILED")
        }

        val earlier = earlier()
        assertTrue(earlier.covers("[engine:junit-jupiter]/[class:dev.Setup]/[method:x()]"))
        assertFalse(earlier.covers("[engine:junit-jupiter]/[class:dev.SetupTest]/[method:x()]"))
        assertTrue(earlier.covers(row))
        assertFalse(earlier.covers("$type/[test-template:row(int)]"))
        assertFalse(earlier.covers(a))
    }

    @Test
    fun `plain JUnit 4's failed tests and classes are listed`() {
        val plain = "[engine:junit4]/[class:dev.T]"
        journal().apply {
            plainStart("junit4", "$plain/[method:a]")
            plainNotPassed("junit4", "$plain/[method:a]", "FAILED", null)
            plainEnd("junit4", "$plain/[method:a]", null, null)
            plainContainerFailed("junit4", "[engine:junit4]/[class:dev.Setup]", null)
            plainStart("junit4", "$plain/[method:b]")
            plainEnd("junit4", "$plain/[method:b]", null, null)
        }

        val earlier = earlier()
        assertTrue(earlier.covers("$plain/[method:a]"))
        assertTrue(earlier.covers("[engine:junit4]/[class:dev.Setup]/[method:x]"))
        assertFalse(earlier.covers("$plain/[method:b]"))
    }

    @Test
    fun `a test JVM without a failure leaves no file`() {
        journal().apply { ran(a, "SUCCESSFUL") }.exit()

        assertEquals(listOf("1-2.journal"), outcomes.list()!!.toList())
        assertFalse(earlier().covers(a))
    }

    @Test
    fun `the failures of another build that runs the task at once are not this run's`() {
        System.setProperty(AgentContract.BUILD_PROPERTY, "build-2")
        journal().ran(a, "FAILED")
        System.setProperty(AgentContract.BUILD_PROPERTY, "build-1")

        assertFalse(earlier().covers(a))
    }

    @Test
    fun `what another build of the task clears as it starts holds no list of failures`() {
        journal().apply { ran(a, "FAILED") }.apply(OutcomeJournal::exit).close()
        assertTrue(File(dir, "raw").deleteRecursively())

        assertTrue(earlier().covers(a))
    }

    @Test
    fun `this test JVM's own failures are not earlier ones`() {
        OutcomeJournal.use(journal("7-8").apply { ran(a, "FAILED") })
        journal("7-81").ran(b, "FAILED")

        val earlier = earlier()
        assertFalse(earlier.covers(a))
        assertTrue(earlier.covers(b))
    }

    @Test
    fun `no run yet and no directory hold no failure`() {
        assertFalse(earlier().covers(a))
        assertFalse(EarlierFailures.`in`(null).covers(a))
    }

    @Test
    fun `a failure that could not be written at first is written once it can be`() {
        val blocked = File(lists, "1-2.failures").apply { mkdirs() }
        val journal = journal()
        journal.ran(a, "FAILED")
        blocked.delete()
        journal.exit()

        val earlier = earlier()
        assertNull(earlier.unknown())
        assertTrue(earlier.covers(a))
    }

    @Test
    fun `failures that cannot be written to the end cover every test`() {
        File(lists, "1-2.failures/x").mkdirs()
        val journal = journal()
        journal.ran(a, "FAILED")
        journal.exit()

        // Told by its name, whether or not a later test JVM can read what is in it.
        assertTrue(File(lists, "1-2.failures.lost").exists(), lists.list()!!.toList().toString())
        assertNotNull(earlier().unknown())
        assertTrue(earlier().covers(b))
    }

    @Test
    fun `a line that a write left half done never hides a failure`() {
        val journal = journal()
        val list = File(lists, "1-2.failures")
        for (half in listOf("bui", "build-1", "build-1\t", "build-1\t[engine:jun")) {
            list.writeText(half)
            assertNotNull(earlier().unknown(), "$half, and then the test JVM was killed")

            journal.ran(a, "FAILED")
            assertTrue(earlier().covers(a), half)
        }
    }

    @Test
    fun `the list is open before any test, which may refuse it later`() {
        val journal = journal()
        journal.ran(a, "FAILED")

        assertTrue(earlier().covers(a), "listed as it happens, not as the test JVM ends")
        assertTrue(File(lists, "3-4.failures").let { list -> journal("3-4"); list.isFile })
        assertFalse(earlier().covers(b), "an empty list covers nothing")
    }

    @Test
    fun `a list cut short, a lost journal and one that cannot be read cover every test`() {
        for ((name, make) in mapOf<String, (File) -> Unit>(
            "failures-build-1/1-2.failures" to { it.writeText("build-1") },
            "raw/outcomes/1-3.journal.lost" to { it.writeText("") },
            "failures-build-1/1-4.failures" to { it.mkdirs() },
        )) {
            val file = File(dir, name).also { it.parentFile.mkdirs() }.also(make)
            assertTrue(earlier().covers(b), name)
            file.deleteRecursively()
        }
        assertFalse(earlier().covers(b))
    }

    @Test
    fun `a test JVM that cannot write its own journal or list knows of no earlier one's failures`() {
        for (blocked in listOf("raw", "failures-build-1")) {
            val file = File(dir, blocked).apply { deleteRecursively() }
            file.writeText("a file where the directory should be")
            OutcomeJournal.use(journal())

            assertTrue(earlier().covers(a), blocked)
            OutcomeJournal.use(null)
            journals.forEach(OutcomeJournal::close)
            file.delete()
        }

        // No file system makes a directory of so long a name, and none is there: nothing but this JVM's own list,
        // which it cannot write, says that an earlier one's is missing.
        System.setProperty(AgentContract.BUILD_PROPERTY, "b".repeat(300))
        assertFalse(earlier().covers(a), "not told by the name alone")
        OutcomeJournal.use(journal("3-4"))
        assertTrue(File(outcomes, "3-4.journal").isFile, "the journal itself can be written")
        assertTrue(earlier().covers(a), "a list no test JVM of this build can write")
    }

    @Test
    fun `failures plain JUnit 4 may not report cover every test, TestNG's do not`() {
        OutcomeJournal.use(journal())
        OutcomeJournal.unseen(AgentContract.RUNNER_TESTNG)
        OutcomeJournal.use(null)
        assertFalse(earlier().covers(a))

        OutcomeJournal.use(journal())
        OutcomeJournal.unseen(AgentContract.RUNNER_JUNIT4)
        OutcomeJournal.use(null)
        assertTrue(earlier().covers(a))
    }
}
