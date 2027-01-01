package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestSource
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What a record says a build's report calls a left-out test. */
class LeftOutNameTest {

    private class Node(id: String, display: String, private val legacy: String, private val type: TestDescriptor.Type, source: TestSource? = null) :
        AbstractTestDescriptor(UniqueId.parse(id), display, source) {
        override fun getType() = type
        override fun getLegacyReportingName() = legacy
    }

    @DisplayName("A shown class")
    private class Shown

    private class Plain

    private fun engine() = Node("[engine:e]", "E", "E", TestDescriptor.Type.CONTAINER)

    private fun container(parent: TestDescriptor, name: String, display: String, type: Class<*>?) =
        Node("${parent.uniqueId}/[class:$name]", display, "legacy $name", TestDescriptor.Type.CONTAINER, type?.let(ClassSource::from)).also(parent::addChild)

    private fun test(parent: TestDescriptor, type: TestDescriptor.Type = TestDescriptor.Type.TEST, source: TestSource? = null) =
        Node("${parent.uniqueId}/[method:m()]", "shown m", "m()", type, source).also(parent::addChild)

    @Test
    fun `a test is named with its class, and the class's title is its annotation or its legacy name`() {
        val shown = container(engine(), "Shown", "A shown class", Shown::class.java)
        assertEquals(
            listOf("named", Shown::class.java.name, "A shown class", "A shown class", "shown m", "m()"), LeftOutName.of(test(shown)).toList(),
        )
        val plain = container(shown, "Plain", "generated", Plain::class.java)
        assertEquals(listOf("named", Plain::class.java.name, "generated", "legacy Plain", "shown m", "m()"), LeftOutName.of(test(plain)).toList())
    }

    @Test
    fun `a container without a class, or that repeats the one above it, does not own a test`() {
        val plain = container(engine(), "Plain", "Plain", Plain::class.java)
        val repeated = container(container(plain, "0", "[0]", null), "again", "again", Plain::class.java)
        assertEquals("Plain", LeftOutName.of(test(repeated))[2])
    }

    @Test
    fun `what has no name of its own says so`() {
        val plain = container(engine(), "Plain", "Plain", Plain::class.java)
        assertEquals(listOf("template"), LeftOutName.of(test(plain, TestDescriptor.Type.CONTAINER)).toList())
        assertEquals(listOf("template"), LeftOutName.of(test(plain, TestDescriptor.Type.CONTAINER_AND_TEST)).toList())
        assertEquals(listOf("unnamed"), LeftOutName.of(test(engine())).toList())
        assertEquals(listOf("unnamed"), LeftOutName.of(test(plain, source = ClassSource.from(Plain::class.java))).toList())
        assertEquals(listOf("not-reported"), LeftOutName.of(engine()).toList())
    }

    @Test
    fun `a record names the tests it leaves out alone, after everything it says without the names`(@TempDir dir: File) {
        fun written(name: String, names: Boolean): List<String> {
            val record = DecisionRecord()
            record.add("left", Verdict.SKIPPED)
            record.add("ran", Verdict.REACHES_CHANGE)
            if (names) listOf("left", "ran").forEach { record.nameLeftOut(it, arrayOf("named", "a\tb")) }
            record.writeTo(File(dir, name))
            return File(dir, "$name/${AgentContract.DECISIONS_FILE}").readLines().filterNot { "writer" in it }
        }
        val without = written("without", names = false)
        assertFalse(without.any { it.startsWith(AgentContract.LEFT_OUT_NAME_LINE_PREFIX) })
        assertEquals(without + (AgentContract.LEFT_OUT_NAME_LINE_PREFIX + Tsv.join("left", "named", "a\tb")), written("with", names = true))
    }
}
