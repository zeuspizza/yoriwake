package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.Claim
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.FileReport
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.ModuleReport
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.State
import io.github.zeuspizza.yoriwake.gradle.report.ChangedCoverage.Status
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import org.junit.jupiter.api.Test

class ChangedCoverageRenderTest {

    private val head = "a".repeat(40)
    private val older = "b".repeat(40)

    private fun task(atHead: Boolean) =
        RecordedCode(":test", if (atHead) head else older, atHead, null, emptyMap(), LineTable.Table(emptyMap(), 0, null), false)

    private fun report(threshold: Int?, atHead: Boolean = true, reaching: List<ChangedCoverage.Reaching> = emptyList(), vararg claims: Pair<Claim, Set<Int>>) =
        ChangedCoverage.Report(
            Status.JUDGED, null, head, older, listOf(task(atHead)),
            listOf(ModuleReport(":", listOf(FileReport("src/A.java", claims.toMap(), claims.associate { it.first to setOf("m") }, reaching)), threshold)),
            emptyList(), ChangedCoverage.REACHING_CAP,
        )

    private val missed = Claim(State.NOT_EXECUTED, atHead = true)

    @Test
    fun `the gate counts only what no test executes at this commit`() {
        val before = Claim(State.METHOD_NOT_ENTERED, atHead = false)
        val unjudged = Claim(State.UNJUDGED, RecordedCode.Reason.INLINED)
        val ran = Claim(State.EXECUTED, atHead = true)
        val mixed = report(1, true, emptyList(), missed to setOf(3), before to setOf(4, 5), unjudged to setOf(6), ran to setOf(7))
        assertNull(ChangedCoverageRender.failure(mixed), "one line at this commit is within a limit of one")
        assertContains(ChangedCoverageRender.markdown(mixed), "**Coverage gate: passed.** No recorded test executes 1 changed line at this commit, 1 allowed. 3 more are not counted")
        val failure = ChangedCoverageRender.failure(report(0, true, emptyList(), missed to setOf(3), before to setOf(4)))!!
        assertContains(failure, "src/A.java:3 (not-executed)")
        assertFalse("src/A.java:4" in failure, failure)
    }

    @Test
    fun `a gate that judged nothing at this commit is not evaluated and fails nothing`() {
        val before = report(0, false, emptyList(), Claim(State.CLASS_NOT_EXECUTED) to setOf(1, 2))
        assertNull(ChangedCoverageRender.failure(before))
        assertContains(ChangedCoverageRender.json(before, "1"), "\"verdict\": \"not-evaluated\", \"threshold\": 0, \"counted\": 0, \"notCounted\": 2")
        assertContains(ChangedCoverageRender.markdown(before), "recorded before this change")
    }

    @Test
    fun `a module nothing was judged of passes no gate`() {
        val unread = ModuleReport(":", listOf(FileReport("src/A.java", emptyMap(), emptyMap(), emptyList(), unread = true)), 0)
        assertEquals(ChangedCoverage.Gate.NOT_EVALUATED, unread.gate(Status.JUDGED))
        assertEquals(ChangedCoverage.Gate.NOT_EVALUATED, ModuleReport(":", emptyList(), 0).gate(Status.NOT_JUDGED))
        assertEquals(ChangedCoverage.Gate.PASSED, ModuleReport(":", emptyList(), 0).gate(Status.JUDGED))
        val report = ChangedCoverage.Report(Status.JUDGED, null, head, older, listOf(task(true)), listOf(unread), emptyList(), 20)
        assertContains(ChangedCoverageRender.markdown(report), "No compiled class with line numbers was found for `src/A.java`, so it is not judged.")
    }

    @Test
    fun `the tests that executed a class are dated in the heading of their list`() {
        val ids = (1..4).map { "[engine:junit-jupiter]/[class:dev.ATest]/[method:t$it()]" }
        val reached = ChangedCoverage.Reaching("dev.A", listOf(ChangedCoverage.TaskTests(":test", older, 30, ids, mapOf(ids[0] to "edited"))))
        val text = ChangedCoverageRender.markdown(report(null, false, listOf(reached)))
        assertContains(text, "**Recorded tests that executed each changed class at `${older.take(12)}`:**")
        assertContains(text, "| `dev.A` | `:test` | 30 | `dev.ATest.t1()` (edited in this change), `dev.ATest.t2()`, `dev.ATest.t3()`, ... |")
        assertContains(text, "<summary>dev.A, :test: the first 4 of 30 tests</summary>")
        assertFalse("%" in text)
        // What cuts a long report to a comment's size takes out whole blocks of this shape.
        assertContains(text, Regex("\n<details><summary>.*</summary>\n(?s:.*?)\n</details>\n"))
    }

    @Test
    fun `a name from the change stays inside one code span`() {
        assertEquals("``a`<b> c``", ChangedCoverageRender.code("a`<b>\nc"))
        assertEquals("`` ` ``", ChangedCoverageRender.code("`"))
    }

    @Test
    fun `the report is JSON whatever a path holds`() {
        val file = FileReport("a\"\\\n.java", mapOf(missed to setOf(1)), mapOf(missed to setOf("m")), emptyList())
        val report = ChangedCoverage.Report(Status.JUDGED, null, head, null, emptyList(), listOf(ModuleReport(":", listOf(file), 0)), listOf("T.java"), 20)
        val parsed = Json.parse(ChangedCoverageRender.json(report, null)) as Map<*, *>
        val module = (parsed["modules"] as List<*>).single() as Map<*, *>
        assertEquals("a\"\\\n.java", ((module["files"] as List<*>).single() as Map<*, *>)["path"])
        assertEquals("failed", (module["gate"] as Map<*, *>)["verdict"])
        assertContains(ChangedCoverageRender.console(report, File("out")).last(), "changed-coverage.md")
    }
}
