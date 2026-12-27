package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.report.Json
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.RunStatus
import io.github.zeuspizza.yoriwake.gradle.report.RunStatus.Kind
import io.github.zeuspizza.yoriwake.gradle.report.RunStatus.Reason
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a run says of itself: a partial one never reads as a safe one. */
class RunStatusTest {

    private val nothingLeftOut = RunStatus.NotRun(emptyMap(), 0)

    private fun of(
        kind: String, optimistic: Boolean = false, filter: String? = null, outcome: String? = "narrowed", mode: String? = null,
        notRun: RunStatus.NotRun? = nothingLeftOut, leftNothingOut: Boolean = false, plainLeftOut: Int? = null, executed: Int = 2, aborted: Int = 0, failures: Int = 0, incomplete: List<String> = emptyList(),
    ) = RunStatus.ofRun(
        RunStatus.Run(kind, optimistic, filter, leftNothingOut, taskFailed = false, beside = false, executed, aborted, failures, incomplete),
        RunStatus.Noted(outcome, mode, notRun, plainLeftOut),
    )

    @Test
    fun `each kind of run, and whether it can verify the change`() {
        val told = mapOf(
            Kind.SAFE_SELECTION to listOf(of("select"), of("select", outcome = null, notRun = null),
                // Another class loader's filter said it ran everything.
                of("select", outcome = "full-run", notRun = null, plainLeftOut = 2)),
            Kind.FULL_RUN to listOf(of("record"), of("observe"), of("select", outcome = "full-run"), of("complement", outcome = "full-run"),
                // The mode waived nothing.
                of("select", optimistic = true, outcome = "full-run"),
                // As off the JUnit Platform, where no test JVM leaves a record.
                of("select", optimistic = true, outcome = null, notRun = null, leftNothingOut = true),
                of("complement", outcome = null, notRun = null, leftNothingOut = true),
                of("select", outcome = "full-run", notRun = null, plainLeftOut = 0)),
            Kind.BYPASS to listOf(of("select", optimistic = true), of("select", optimistic = true, outcome = null, notRun = null),
                // The build did not know of it.
                of("select", mode = "optimistic")),
            Kind.COMPLEMENT to listOf(of("complement", outcome = "complemented")),
            Kind.FILTERED to listOf("record", "observe", "select", "complement").map { of(it, optimistic = true, filter = "--tests [A]", outcome = "full-run") },
        )
        for ((kind, runs) in told) for (run in runs) {
            assertEquals(kind, run.kind, run.statement)
            assertEquals(kind == Kind.SAFE_SELECTION || kind == Kind.FULL_RUN, run.taskPassed, run.statement)
            assertEquals(run.taskPassed == false, "does not verify the change" in run.statement, run.statement)
            assertTrue(run.statement.endsWith(RunStatus.ONE_TASK), run.statement)
            assertEquals("optimistic".takeIf { kind == Kind.BYPASS }, run.bypass)
        }
    }

    @Test
    fun `every verdict that leaves a test out has a reason, and no other has one`() {
        for (verdict in Verdict.entries) {
            if (verdict.included()) assertNull(Reason.of(verdict), verdict.name) else assertNotNull(Reason.of(verdict), verdict.name)
        }
    }

    @Test
    fun `the sentence of each kind`() {
        val left = RunStatus.NotRun(mapOf(Reason.NO_CHANGE_REACHES to 1, Reason.LOOSENED to 3), 0)
        fun said(status: RunStatus) = status.statement.removeSuffix(" ${RunStatus.ONE_TASK}")
        assertEquals("Safe selection: 2 tests ran and passed; 1 other was left out, as no change since the map reaches them.", said(of("select", notRun = left)))
        assertEquals("Safe selection: no test ran; how many were left out could not be counted.", said(of("select", notRun = null, executed = 0)))
        assertEquals("Full run: 1 test ran with 2 failures.", said(of("record", executed = 1, failures = 2)))
        assertEquals(
            "Full run: 2 tests ran, and a failure may be missing here (jvm-did-not-finish).",
            said(of("record", incomplete = listOf("jvm-did-not-finish", "jvm-did-not-finish"))),
        )
        assertEquals("Full run: what ran is not known (develocity).", said(of("record", executed = 0, incomplete = listOf("develocity"))))
        assertEquals(
            "BYPASS (optimistic): 2 tests ran and passed; left out are 3 tests the safe rule runs. This does not verify the change.",
            said(of("select", optimistic = true, notRun = left)),
        )
        assertEquals(
            "Filtered run (--tests [A B]): 2 tests ran and passed; the task's other tests did not run. This does not verify the change.",
            said(of("select", filter = "--tests [A\nB]")),
        )
        assertEquals("Full run: 5 tests ran: 3 passed, and an assumption ended 2.", said(of("record", executed = 5, aborted = 2)))
        assertEquals("Full run: 2 tests ran, and an assumption ended each of them.", said(of("record", aborted = 2)))
        assertContains(said(of("complement", outcome = "complemented")), "it left out what a selecting run had run at this commit")
    }

    private fun answer(selectable: Boolean = true, fullRun: Boolean = false, mode: String = "safe") = QueryReport.Answer(
        task = ":test", pluginVersion = "1", runCommand = "x", selectable = selectable, fullRun = fullRun, mode = mode,
        known = 5, tests = if (fullRun) emptyList() else listOf(QueryAnswer.Test("[engine:e]/[class:A]", "A", Verdict.REACHES_CHANGE, "")),
    )

    @Test
    fun `a query says that nothing ran, whatever it answers`() {
        val answers = mapOf(
            Kind.SAFE_SELECTION to answer(), Kind.BYPASS to answer(mode = "optimistic"), Kind.FULL_RUN to answer(fullRun = true),
            Kind.FILTERED to answer(), Kind.NOT_SELECTABLE to answer(selectable = false, fullRun = true),
        )
        for ((kind, answer) in answers) {
            val filter = "-Dgroups=fast".takeIf { kind == Kind.FILTERED }
            val status = RunStatus.ofQuery(answer, filter)
            assertEquals(kind, status.kind)
            assertTrue(status.statement.startsWith("Nothing has run yet. "), status.statement)
            @Suppress("UNCHECKED_CAST")
            val written = (Json.parse(answer.toJson(filter)) as Map<String, Any?>)["status"] as Map<String, Any?>
            assertEquals(listOf(kind.token, filter), listOf("kind", "filter").map(written::get))
            assertFalse("taskPassed" in written, "nothing ran, so nothing passed")
        }
        assertEquals("Nothing has run yet. 1 of 5 known tests would run.", RunStatus.ofQuery(answer(), null).statement)
    }
}
