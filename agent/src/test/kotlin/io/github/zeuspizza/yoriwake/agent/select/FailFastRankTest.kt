package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Where `failFastOrder` puts each test of a map, and that asking for it changes no decision. */
class FailFastRankTest {

    private class Row(val id: String, val classes: String, val nanos: Long, val outcome: String = AgentContract.OUTCOME_SUCCESSFUL)

    private fun id(type: String, method: String = "[method:t()]") = "[engine:junit-jupiter]/[class:dev.$type]/$method"

    /** The rows in one JVM, in this order, which first touched `dev.Calc` in its first test. */
    private fun decide(dir: File, vararg rows: Row, change: String = "dev.Calc", order: String? = "true"): Selector.Decision {
        File(dir, AgentContract.COVERAGE_FILE).writeText(rows.joinToString("") { "${it.outcome}\t${it.nanos}\t${it.classes}\t${it.id}\n" })
        File(dir, AgentContract.POSITIONS_FILE).writeText(rows.withIndex().joinToString("") { (i, row) -> "j\t${i + 1}\t${row.id}\n" })
        File(dir, AgentContract.FIRST_TOUCH_FILE).writeText("j\t1\tdev.Calc\n")
        File(dir, AgentContract.NAMED_TOUCH_FILE).writeText("")
        File(dir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        val values = mapOf(
            AgentContract.SELECT_PROPERTY to "true",
            AgentContract.CHANGED_CLASSES_PROPERTY to change,
            AgentContract.FAIL_FAST_ORDER_PROPERTY to order,
        )
        return FilterRule.decisionFrom({ values[it] }, dir)
    }

    private fun Selector.Decision.sorted(vararg types: String): List<String> {
        val rank = assertNotNull(failFastRank())
        return types.toList().sortedWith(compareBy { rank.ofClass("dev.$it") })
    }

    @Test
    fun `tests that reach the change come first, failed ones before short ones, and the rest keep their order`(@TempDir dir: File) {
        val decision = decide(
            dir,
            Row(id("Slow"), "dev.Calc", 2_000), Row(id("Window"), "dev.Other", 1), Row(id("Fast"), "dev.Calc", 1_000),
            Row(id("Failed"), "dev.Calc", 9_000, "FAILED"), Row(id("AlsoWindow"), "dev.Other", 0),
        )

        assertEquals(
            listOf("Failed", "Fast", "Slow", "Window", "AlsoWindow"),
            decision.sorted("Window", "Slow", "AlsoWindow", "Failed", "Fast"),
        )
        // A failed test the change does not reach stays where it was.
        assertEquals(listOf("AlsoWindow", "Window"), decision.sorted("AlsoWindow", "Window"))
    }

    @Test
    fun `a class or method the map does not hold comes early`(@TempDir dir: File) {
        val decision = decide(dir, Row(id("Slow"), "dev.Calc", 2_000), Row(id("Window"), "dev.Other", 1))

        assertEquals(listOf("New", "Slow", "Window"), decision.sorted("Window", "Slow", "New"))
        val rank = assertNotNull(decision.failFastRank())
        assertTrue(rank.ofMethod("dev.Window", "added()") < rank.ofMethod("dev.Window", "t()"))
    }

    @Test
    fun `a class weighs what it runs, nested classes and every invocation included`(@TempDir dir: File) {
        val template = "[test-template:p(int, java.lang.String)]"
        val decision = decide(
            dir,
            Row(id("Outer", "[nested-class:In]/[method:t()]"), "dev.Calc", 30),
            Row(id("Outer", "[method:t()]"), "dev.Calc", 30),
            Row(id("Params", "$template/[test-template-invocation:#1]"), "dev.Calc", 25),
            Row(id("Params", "$template/[test-template-invocation:#2]"), "dev.Calc", 25),
            Row(id("Array", "[method:other.Base%23t(%5BLjava.lang.String;)]"), "dev.Calc", 55),
        )
        val rank = assertNotNull(decision.failFastRank())

        assertEquals(listOf("Params", "Array", "Outer"), decision.sorted("Outer", "Array", "Params"))
        assertEquals(listOf("Outer\$In", "Outer"), decision.sorted("Outer", "Outer\$In"))
        assertTrue(rank.ofMethod("dev.Params", "p(int, java.lang.String)") > rank.ofMethod("dev.Outer", "t()"))
        assertTrue(rank.ofMethod("dev.Array", "t([Ljava.lang.String;)") > rank.ofMethod("dev.Params", "p(int, java.lang.String)"))
    }

    @Test
    fun `a nested class a test class inherits does not pass for a new one`(@TempDir dir: File) {
        val decision = decide(
            dir, Row(id("Slow"), "dev.Calc", 2_000), Row(id("Sub", "[nested-class:In]/[method:t()]"), "dev.Other", 1),
            Row(id("Sub", "[fq-nested-class:dev.Far${'$'}Full]/[method:t()]"), "dev.Calc", 1),
        )

        assertEquals(listOf("Far\$Full", "Slow", "Base\$In"), decision.sorted("Base\$In", "Slow", "Far\$Full"))
        assertEquals(listOf("Base\$New", "Slow"), decision.sorted("Slow", "Base\$New"))
    }

    @Test
    fun `a run that leaves nothing out, or did not ask, has no rank`(@TempDir dir: File) {
        val row = Row(id("Slow"), "dev.Calc", 2_000)

        assertNull(decide(dir, row, change = "").failFastRank())
        assertNull(decide(dir, row, order = null).failFastRank())
    }

    @Test
    fun `asking for the order decides nothing else`(@TempDir dir: File) {
        val rows = arrayOf(Row(id("Slow"), "dev.Calc", 2_000), Row(id("Window"), "dev.Other", 1), Row(id("Failed"), "dev.X", 1, "FAILED"))
        val plain = decide(dir, *rows, order = null)
        val ordered = decide(dir, *rows)

        rows.forEach { assertEquals(plain.reasonForTest(it.id), ordered.reasonForTest(it.id), it.id) }
        assertEquals(plain.selectedCount(), ordered.selectedCount())
    }
}
