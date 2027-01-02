package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.agent.select.QueryAnswer
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.gradle.report.QueryReport
import io.github.zeuspizza.yoriwake.gradle.report.RelatedRender
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelatedRenderTest {

    private fun answer(
        fullRun: Boolean = false, selectable: Boolean = true, classes: List<String> = emptyList(), also: QueryReport.AlsoRuns = QueryReport.AlsoRuns(),
    ) = QueryReport.Answer(
        task = ":test", pluginVersion = "1.0.0", runCommand = "", selectable = selectable, fullRun = fullRun, known = 99,
        reason = if (fullRun || !selectable) "changed paths: build.gradle" else null, alsoRuns = also,
        tests = classes.map { QueryAnswer.Test("$it.works", it, Verdict.REACHES_CHANGE, "") },
    )

    @Test
    fun `a full or declined run says so with its reason, and counts no test`() {
        for (everything in listOf(answer(fullRun = true), answer(selectable = false))) {
            assertEquals(listOf("[yoriwake] :test: every test runs: changed paths: build.gradle"), RelatedRender.lines(everything))
            assertTrue(RelatedRender.runsTests(everything))
        }
    }

    @Test
    fun `tests are counted by class with their verdicts, and a long list says what it leaves out`() {
        val lines = RelatedRender.lines(answer(classes = listOf("a.ATest", "a.ATest") + (1..24).map { "b.B${it}Test" }))

        assertEquals("[yoriwake] :test: 26 of 99 known tests related", lines.first())
        assertEquals("[yoriwake]     a.ATest: 2 (${Verdict.REACHES_CHANGE.reasonToken()})", lines[1])
        assertEquals("[yoriwake]     and 5 more classes", lines.last())
        assertEquals(22, lines.size)
    }

    @Test
    fun `what only the run can add is named, and keeps its task in the command`() {
        val open = answer(also = QueryReport.AlsoRuns(notInMapClasses = (1..21).map { "a.New$it" }, alwaysRunPatterns = listOf("a.Pin")))
        val lines = RelatedRender.lines(open)

        assertContains(lines[1], "may run more: ${QueryReport.NOT_IN_MAP}: a.New1, a.New2")
        assertTrue(lines[1].endsWith("a.New20 and 1 more"), lines[1])
        assertContains(lines[2], "always-run patterns")
        assertTrue(RelatedRender.runsTests(open))
        assertFalse(RelatedRender.runsTests(answer()))
    }

    @Test
    fun `the changed and the partly recorded classes are named too, each by its reason`() {
        val lines = RelatedRender.lines(answer(also = QueryReport.AlsoRuns(changedTestClasses = listOf("a.Edited"), partlyRecordedClasses = (1..20).map { "a.Part$it" })))

        assertTrue(lines[1].endsWith("${QueryReport.CHANGED_TESTS}: a.Edited"), lines[1])
        assertTrue(lines[2].startsWith("[yoriwake]     may run more: ${QueryReport.PARTLY_RECORDED}: a.Part1, ") && lines[2].endsWith("a.Part20"), lines[2])
    }

    @Test
    fun `a filter beside the build's own is named`() =
        assertEquals("[yoriwake] :test: then filtered: --tests A", RelatedRender.lines(answer(), "--tests A").last())
}
