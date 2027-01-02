package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.agent.select.writeSoloOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestSource
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.launcher.TagFilter
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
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

    private val filters = RequestFilters()
    private val request = LauncherDiscoveryRequestBuilder.request().filters(TagFilter.excludeTags("slow")).build()
    private val properties = listOf(
        AgentContract.REPORT_DESELECTED_PROPERTY, AgentContract.MAP_DIR_PROPERTY, AgentContract.SELECT_PROPERTY,
        AgentContract.OBSERVE_PROPERTY, AgentContract.CHANGED_CLASSES_PROPERTY,
    )
    private val before = properties.associateWith { System.getProperty(it) }

    @BeforeEach
    fun discovering() {
        properties.forEach(System::clearProperty)
        filters.launcherDiscoveryStarted(request)
    }

    @AfterEach
    fun discovered() {
        filters.launcherDiscoveryFinished(request)
        before.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
    }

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
    fun `where the build's own filters are not known, no test is named`() {
        val plain = container(engine(), "Plain", "Plain", Plain::class.java)
        filters.launcherDiscoveryFinished(request)
        assertEquals(listOf("unnamed"), LeftOutName.of(test(plain)).toList())
        filters.launcherDiscoveryStarted(request)
    }

    @Test
    fun `the filter names what it leaves out, only when asked, and nothing that runs`(@TempDir dir: File) {
        fun tree() = container(engine(), "Plain", "Plain", Plain::class.java).let { plain ->
            listOf("a", "b").map { name ->
                Node("${plain.uniqueId}/[method:$name()]", name, "$name()", TestDescriptor.Type.TEST).also(plain::addChild)
            }
        }
        val map = File(dir, "map").apply { mkdirs() }
        File(map, "coverage.tsv").writeText(
            tree().joinToString("") { "SUCCESSFUL\t1000000\tcom.acme.${it.displayName.uppercase()}\t${it.uniqueId}\n" },
        )
        writeSoloOrder(map)
        File(map, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, map.path)
        System.setProperty(AgentContract.CHANGED_CLASSES_PROPERTY, "com.acme.A")
        System.setProperty(AgentContract.SELECT_PROPERTY, "true")
        fun record(asked: Boolean, observing: Boolean): List<String> {
            System.setProperty(AgentContract.REPORT_DESELECTED_PROPERTY, "$asked")
            System.setProperty(AgentContract.OBSERVE_PROPERTY, "$observing")
            val filter = SelectionFilter(false)
            val (a, b) = tree()
            // The container too, whose tests are judged one by one.
            listOf(a.parent.get(), a, b).forEach(filter::apply)
            val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }.get(filter) as SelectionRun
            val out = File(dir, "$asked-$observing")
            run.decisions().writeTo(out)
            return File(out, AgentContract.DECISIONS_FILE).readLines()
        }
        fun names(lines: List<String>) = lines.filter { it.startsWith(AgentContract.LEFT_OUT_NAME_LINE_PREFIX) }

        val named = names(record(asked = true, observing = false))
        assertEquals(listOf("b"), named.map { Tsv.split(it)[5] })
        assertEquals(emptyList(), names(record(asked = true, observing = true)))
        assertEquals(emptyList(), names(record(asked = false, observing = false)))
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
