package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * A decision is made once per test JVM. One that fails must fail once too: retried for each test,
 * a map too large for the heap ran out of memory again on every test and the tests with it.
 */
class SelectionRunTest {

    @Test
    fun `a failed decision is not attempted again for the next test`() {
        var attempts = 0
        val heap = OutOfMemoryError("Java heap space")
        val run = SelectionRun({ }) {
            attempts++
            throw heap
        }

        assertSame(heap, assertFailsWith<OutOfMemoryError> { run.decide() })
        val later = assertFailsWith<IllegalStateException> { run.decide() }
        assertFailsWith<IllegalStateException> { run.decide() }

        assertEquals(1, attempts)
        assertSame(heap, later.cause)
        assertContains(later.message!!, "Java heap space")
    }

    @Test
    fun `a decision asked for early is the one tests are judged by, and leaves a run that judged none undecided`(@TempDir dir: File) {
        var attempts = 0
        fun run() = SelectionRun({ }) { attempts++; Selector.decide(MapReader.read(dir), ChangeSet.of(emptyList(), emptyList()), emptyList()) }
        fun outcome(run: SelectionRun): List<String> {
            run.noteOutcome()
            run.decisions().writeTo(dir, null)
            return File(dir, AgentContract.DECISIONS_FILE).readLines().filter { "outcome" in it || "input." in it }
        }
        withProperty(AgentContract.SELECT_PROPERTY, "true") {
            val asked = run()
            val early = asked.decideEarly()
            assertEquals(listOf("#!outcome\t${AgentContract.RUN_NOT_DECIDED}"), outcome(asked))
            assertSame(early, asked.decide())
            assertSame(early, asked.decideEarly())
        }
        assertEquals(1, attempts)

        attempts = 0
        val failing = SelectionRun({ }) { attempts++; throw OutOfMemoryError("Java heap space") }
        assertFailsWith<IllegalStateException> { failing.decideEarly() }
        assertFailsWith<IllegalStateException> { failing.decideEarly() }
        assertFailsWith<OutOfMemoryError> { failing.decide() }
        assertEquals(1, attempts)
    }

    /** The notes [run] adds for the tests it counted. */
    private fun notes(run: SelectionRun, dir: File): List<String> {
        run.noteTally()
        run.decisions().writeTo(dir, null)
        return File(dir, AgentContract.DECISIONS_FILE).readLines()
            .filter { line -> listOf("tally", "pins", "always-run").any { line.startsWith("#!$it\t") } }
    }

    private fun <T> withProperty(name: String, value: String, body: () -> T): T {
        System.setProperty(name, value)
        try {
            return body()
        } finally {
            System.clearProperty(name)
        }
    }

    @Test
    fun `the record notes what the summary counts, pins and patterns included`(@TempDir dir: File) =
        withProperty(AgentContract.ALWAYS_RUN_PROPERTY, "com.acme.Pinned,com.acme.Typo*") {
            val run = SelectionRun({ }) { throw IllegalStateException("unused") }
            run.count(Selector.Decision.Reason.SKIPPED)
            run.count(Selector.Decision.Reason.SKIPPED)
            run.count(Selector.Decision.Reason.REACHES_CHANGE)
            run.countEngineRunsEverything()
            run.alwaysRun().matches("com.acme.Pinned")
            run.countPinned()

            assertEquals("[yoriwake] of 4 tests discovered: reaches-change=1 skipped=2 engine-runs-everything=1", run.consoleLines().first())
            assertEquals(3, run.consoleLines().size)
            assertEquals(
                listOf(
                    "#!tally\treaches-change=1,skipped=2,engine-runs-everything=1", "#!pins\t1\t2\t0",
                    "#!always-run\tcom.acme.Pinned\t1", "#!always-run\tcom.acme.Typo*\t0",
                ),
                notes(run, dir),
            )
        }

    @Test
    fun `a test JVM whose every test is pinned still notes the patterns it matched`(@TempDir dir: File) =
        withProperty(AgentContract.ALWAYS_RUN_PROPERTY, "com.acme.Pinned") {
            val run = SelectionRun({ }) { throw IllegalStateException("unused") }
            run.alwaysRun().matches("com.acme.Pinned")
            run.countPinned()

            assertEquals(emptyList(), run.consoleLines())
            assertEquals(listOf("#!pins\t1\t1\t0", "#!always-run\tcom.acme.Pinned\t1"), notes(run, dir))
        }

    @Test
    fun `a test JVM whose build prints the summary prints none, and still notes it`(@TempDir dir: File) =
        withProperty(AgentContract.TALLY_BY_DECODE_PROPERTY, "true") {
            val run = SelectionRun({ }) { throw IllegalStateException("unused") }
            run.count(Selector.Decision.Reason.SKIPPED)

            assertEquals(emptyList(), run.consoleLines())
            assertEquals(listOf("#!tally\tskipped=1"), notes(run, dir))
        }

    @Test
    fun `a run forced for want of coverage notes each class's check, an observing one too`(@TempDir dir: File) {
        val uncovered = java.util.TreeMap(mapOf("com.acme.Port" to AbsenceCheck.NO_PROBE, "com.acme.Limits" to AbsenceCheck.CONSTANT))
        fun noted(name: String, decision: Selector.Decision): List<String> {
            val run = SelectionRun({ }) { decision }
            run.decide()
            run.noteOutcome()
            run.decisions().writeTo(File(dir, name), null)
            return File(dir, "$name/${AgentContract.DECISIONS_FILE}").readLines().filter { it.startsWith("#!${AgentContract.UNCOVERED_NOTE}\t") }
        }
        val expected = listOf("#!uncovered\tcom.acme.Limits=constant,com.acme.Port=no-probe")

        withProperty(AgentContract.SELECT_PROPERTY, "true") {
            assertEquals(expected, noted("selecting", Selector.Decision.uncovered(uncovered, emptySet())))
            assertEquals(emptyList(), noted("narrowed", Selector.Decision.selecting(emptySet(), emptySet(), emptySet(), emptySet())))
            withProperty(AgentContract.OBSERVE_PROPERTY, "true") {
                assertEquals(expected, noted("observing", Selector.Decision.uncovered(uncovered, emptySet())))
            }
        }
    }

    @Test
    fun `a run that judged no test notes no count`(@TempDir dir: File) =
        withProperty(AgentContract.ALWAYS_RUN_PROPERTY, "com.acme.Pinned") {
            assertEquals(emptyList(), notes(SelectionRun({ }) { throw IllegalStateException("unused") }, dir))
        }
}
