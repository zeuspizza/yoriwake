package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Verdict
import io.github.zeuspizza.yoriwake.agent.select.writeSoloOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.RepeatedTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.junit.platform.engine.DiscoverySelector
import org.junit.platform.engine.FilterResult
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.launcher.PostDiscoveryFilter
import org.junit.platform.launcher.TagFilter
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherConfig
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The tests a run leaves out, listed for GraalVM's native test image as JUnit's own listener lists
 * those that ran. An id missing here is a test the image never runs, and nothing says so.
 */
class NativeTestIdsTest {

    private val properties = listOf(
        AgentContract.NATIVE_TEST_IDS_PROPERTY, NativeTestIds.LISTENER_ENABLED, NativeTestIds.LISTENER_DIR,
        NativeTestIds.LISTENER_PREFIX, AgentContract.MAP_DIR_PROPERTY, AgentContract.SELECT_PROPERTY,
        AgentContract.OBSERVE_PROPERTY, AgentContract.CHANGED_CLASSES_PROPERTY, OUTER,
    )

    // The host's own, when this suite runs under one of these: put back after each test.
    private val before = properties.associateWith { System.getProperty(it) }

    @BeforeEach
    fun clear() = properties.forEach(System::clearProperty)

    @AfterEach
    fun restore() = before.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }

    private fun listening(dir: File) {
        System.setProperty(AgentContract.NATIVE_TEST_IDS_PROPERTY, "true")
        System.setProperty(NativeTestIds.LISTENER_ENABLED, "true")
        System.setProperty(NativeTestIds.LISTENER_DIR, dir.path)
    }

    /** What GraalVM's plugin reads: the lines of every file whose name starts with the listener's prefix. */
    private fun listed(dir: File, prefix: String = NativeTestIds.DEFAULT_PREFIX): List<String> =
        dir.listFiles { file -> file.name.startsWith(prefix) }.orEmpty().sorted().flatMap(File::readLines)

    private class Judged(id: String) : AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() = TestDescriptor.Type.TEST
    }

    /** A test under its engine, as JUnit hands it to a filter. */
    private fun judged(id: String): TestDescriptor = Judged(id).also { Judged("[engine:e]").addChild(it) }

    private fun id(name: String) = "[engine:e]/[test:$name]"

    /** A record written with the list of [names], left out by selection. */
    private fun leavingOut(vararg names: String): DecisionRecord {
        val ids = NativeTestIds.ofThisJvm()
        names.forEach { ids?.leaveOut(judged(id(it))) }
        return DecisionRecord().apply { writeWith(ids) }
    }

    @Test
    fun `each test left out is listed once, in one file`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        leavingOut("a", "b", "a").writeTo(File(dir, "map"))

        assertEquals(listOf(id("a"), id("b")), listed(ids))
        assertEquals(1, ids.list().orEmpty().size, "something else was left in the directory")
    }

    @Test
    fun `the listener's configured prefix is kept, since the image reads no other file`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        System.setProperty(NativeTestIds.LISTENER_PREFIX, "ours")
        leavingOut("a").writeTo(File(dir, "map"))

        assertEquals(listOf(id("a")), listed(ids, "ours"))
    }

    @Test
    fun `two writers in one test JVM keep a list each`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        leavingOut("a").writeTo(File(dir, "map"))
        leavingOut("b").writeTo(File(dir, "map"))

        assertEquals(setOf(id("a"), id("b")), listed(ids).toSet())
        assertEquals(2, ids.list().orEmpty().size)
    }

    @Test
    fun `nothing is listed when no image is made, the listener is off or it names no directory`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        for (missing in listOf(AgentContract.NATIVE_TEST_IDS_PROPERTY, NativeTestIds.LISTENER_ENABLED, NativeTestIds.LISTENER_DIR)) {
            listening(ids)
            System.clearProperty(missing)
            leavingOut("a").writeTo(File(dir, "map"))
            assertFalse(ids.exists(), "without $missing a list was written")
        }
    }

    @Test
    fun `the selection filter lists what it leaves out and nothing it runs, observing or not`(@TempDir dir: File) {
        val map = File(dir, "map").apply { mkdirs() }
        File(map, "coverage.tsv").writeText(
            listOf("a", "b").joinToString("") { "SUCCESSFUL\t1000000\tcom.acme.${it.uppercase()}\t${id(it)}\n" },
        )
        writeSoloOrder(map)
        File(map, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        for (observing in listOf(false, true)) {
            val ids = File(dir, "ids-$observing")
            listening(ids)
            System.setProperty(AgentContract.MAP_DIR_PROPERTY, map.path)
            System.setProperty(AgentContract.CHANGED_CLASSES_PROPERTY, "com.acme.A")
            System.setProperty(AgentContract.SELECT_PROPERTY, "true")
            System.setProperty(AgentContract.OBSERVE_PROPERTY, "$observing")
            val list = assertNotNull(NativeTestIds.ofThisJvm())
            val filter = SelectionFilter(false, list)

            assertTrue(filter.apply(judged(id("a"))).included())
            assertEquals(observing, filter.apply(judged(id("b"))).included())
            list.write("1")

            assertEquals(if (observing) emptyList() else listOf(id("b")), listed(ids))
        }
    }

    @Test
    fun `a test that replaces the system properties does not lose the list`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        val record = leavingOut("a")
        clear()
        // As at exit: the map directory is read from the properties the test took away.
        record.writeTo(null)

        assertEquals(listOf(id("a")), listed(ids))
    }

    @Test
    fun `a list that cannot be put in place leaves no file behind`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        System.setProperty(NativeTestIds.LISTENER_PREFIX, "absent/ids")
        leavingOut("a").writeTo(File(dir, "map"))

        assertEquals(emptyList(), ids.list().orEmpty().toList())
    }

    @Test
    fun `a list that cannot be written is noted with its directory`(@TempDir dir: File) {
        val ids = File(dir, "ids").apply { writeText("a file, not a directory") }
        listening(ids)
        leavingOut("a").apply { add("a", Verdict.SKIPPED) }.writeTo(File(dir, "map"))

        val record = File(dir, "map/${AgentContract.DECISIONS_FILE}").readLines()
        val note = record.single { it.startsWith("${AgentContract.NOTE_PREFIX}${AgentContract.NATIVE_TEST_IDS_NOTE}\t") }
        // As the record writes a field: a Windows path's backslashes are escaped.
        assertContains(note, Tsv.escape(ids.path))
        assertTrue(record.any { it.startsWith("a\texcluded") }, "the record was lost with the list")
    }

    /**
     * What a launcher given [selectors] and [filters] runs. [leaveOut] stands where the selection filter
     * does: among the service-loaded filters, which JUnit asks before the request's.
     */
    private fun run(
        selectors: List<DiscoverySelector>, vararg filters: PostDiscoveryFilter, leaveOut: PostDiscoveryFilter? = null,
    ): Set<String> {
        val ran = sortedSetOf<String>()
        val request = LauncherDiscoveryRequestBuilder.request().selectors(selectors).filters(*filters).build()
        val config = LauncherConfig.builder().apply { leaveOut?.let { addPostDiscoveryFilters(it) } }.build()
        LauncherFactory.create(config).execute(request, object : TestExecutionListener {
            override fun executionStarted(test: TestIdentifier) {
                if (test.isTest) ran += test.uniqueId.substringAfter(Shapes::class.java.name)
            }
        })
        return ran
    }

    /** What the ids select that are listed when every test is left out of a run under the build's [filters]. */
    private fun selectedByTheList(dir: File, vararg filters: PostDiscoveryFilter): Set<String> {
        val ids = File(dir, "ids")
        listening(ids)
        val list = assertNotNull(NativeTestIds.ofThisJvm())
        val ran = run(listOf(DiscoverySelectors.selectClass(Shapes::class.java)), *filters, leaveOut = { test ->
            if (test.children.isEmpty()) {
                list.leaveOut(test)
                FilterResult.excluded("")
            } else {
                FilterResult.included("")
            }
        })
        assertEquals(emptySet(), ran)
        list.write("1")
        return run(listed(ids).map(DiscoverySelectors::selectUniqueId))
    }

    @Test
    fun `the listed ids select every shape of test left out`(@TempDir dir: File) {
        System.setProperty(OUTER, "true")
        val all = run(listOf(DiscoverySelectors.selectClass(Shapes::class.java)))

        assertEquals(9, all.size, "the fixture ran $all")
        assertEquals(all, selectedByTheList(dir))
    }

    @Test
    fun `a test the build's own filter leaves out is not listed`(@TempDir dir: File) {
        System.setProperty(OUTER, "true")
        val tags = TagFilter.excludeTags("slow")
        val all = run(listOf(DiscoverySelectors.selectClass(Shapes::class.java)), tags)

        assertEquals(8, all.size, "the tag left out nothing of $all")
        assertEquals(all, selectedByTheList(dir, tags))
    }

    @Test
    fun `a test is listed when a filter of the build cannot judge it, or no discovery is known`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        val list = assertNotNull(NativeTestIds.ofThisJvm())
        list.leaveOut(judged(id("unknown")))
        val filters = RequestFilters()
        fun request(filter: PostDiscoveryFilter) = LauncherDiscoveryRequestBuilder.request().filters(filter).build()
        val outer = request { FilterResult.excluded("") }
        val inner = request { error("cannot judge") }
        filters.launcherDiscoveryStarted(outer)
        filters.launcherDiscoveryStarted(inner)
        list.leaveOut(judged(id("failing")))
        filters.launcherDiscoveryFinished(inner)
        list.leaveOut(judged(id("excluded")))
        filters.launcherDiscoveryFinished(outer)
        list.write("1")

        assertEquals(listOf(id("unknown"), id("failing")), listed(ids))
    }

    @Test
    fun `an engine that found no test in this JVM is not listed`(@TempDir dir: File) {
        val ids = File(dir, "ids")
        listening(ids)
        val list = assertNotNull(NativeTestIds.ofThisJvm())
        list.leaveOut(Judged("[engine:archunit]"))
        list.write("1")

        assertEquals(emptyList(), listed(ids))
    }

    /** Run only by the launchers above; the outer plan skips it. */
    @EnabledIfSystemProperty(named = OUTER, matches = "true")
    internal class Shapes {
        @Test
        @Tag("slow")
        fun plain() = Unit

        @Test
        fun `named with spaces, a comma and an ünusual letter`() = Unit

        @ParameterizedTest
        @ValueSource(strings = ["one", "two"])
        fun parameterized(value: String) = check(value.isNotEmpty())

        @RepeatedTest(2)
        fun repeated() = Unit

        @TestFactory
        fun factory() = listOf(DynamicTest.dynamicTest("one") {}, DynamicTest.dynamicTest("two") {})

        @Nested
        inner class Inside {
            @Test
            fun nested() = Unit
        }
    }

    private companion object {
        const val OUTER = "yoriwake.test.native-test-ids"
    }
}
