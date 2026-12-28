package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.ClassState
import io.github.zeuspizza.yoriwake.gradle.report.RecordedCode.Reason
import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

/** What one test task's map says of a class: that no recorded test runs it is said only when nothing takes it back. */
class RecordedCodeTest {

    private fun code(
        vararg rows: LineTable.Row, withoutCoverage: Int = 0, jvm: String? = null, partial: String? = null, testsChanged: Boolean = false,
        chosen: Boolean = false, atHead: Boolean = false, problem: Reason? = null, tests: Map<String, List<String>> = emptyMap(),
    ) = RecordedCode(":test", "c", atHead, problem, tests, LineTable.Table(mapOf("A" to rows.toList()).filterValues { it.isNotEmpty() }, withoutCoverage, jvm, partial), testsChanged, chosen)

    private fun because(reason: Reason) = ClassState.Unknown(reason)

    @Test
    fun `a class is said to be unexecuted only when nothing speaks against it`() {
        val none = LineTable.Unexecuted(1)
        assertEquals(ClassState.NotExecuted, code(none).stateOf("A"))
        assertEquals(because(Reason.RECORDS_WITHOUT_COVERAGE), code(none, withoutCoverage = 1).stateOf("A"))
        assertEquals(because(Reason.UNOBSERVED_JVM), code(none, jvm = "x").stateOf("A"))
        assertEquals(because(Reason.TESTS_CHANGED), code(none, testsChanged = true).stateOf("A"))
        assertEquals(ClassState.NotExecuted, code(none, testsChanged = true, atHead = true).stateOf("A"))
        assertEquals(because(Reason.TESTS_FILTERED), code(none, partial = LineTable.FILTERED).stateOf("A"))
        assertEquals(because(Reason.INTEGRATION_TESTS), code(none, partial = LineTable.INTEGRATION).stateOf("A"))
        assertEquals(ClassState.NotExecuted, code(none, partial = LineTable.FILTERED, chosen = true).stateOf("A"))
        assertEquals(because(Reason.UNOBSERVED_JVM), code(none, jvm = "x", chosen = true).stateOf("A"), "naming the task answers for no other process")
        assertEquals(because(Reason.CLASS_LOADED), code(LineTable.Loaded).stateOf("A"))
        assertEquals(because(Reason.OUTSIDE_SCOPE), code(LineTable.Outside).stateOf("A"))
        assertEquals(because(Reason.CLASS_NOT_MATCHED), code(LineTable.Unread).stateOf("A"))
        assertEquals(because(Reason.CLASS_NOT_MATCHED), code(tests = mapOf("A" to listOf("t"))).stateOf("A"), "a record names what the table lacks")
        assertEquals(because(Reason.MAP_AGE_UNKNOWN), code(none, problem = Reason.MAP_AGE_UNKNOWN).stateOf("A"))
        assertEquals(ClassState.Absent, code().stateOf("A"))
        assertEquals(ClassState.Executed, code(LineTable.Executed(1, setOf(1), emptyMap()), none, withoutCoverage = 1).stateOf("A"))
    }
}
