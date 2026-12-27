package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.SelectionRun
import io.github.zeuspizza.yoriwake.agent.select.writeSoloOrder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.FilterResult
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestSource
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.PostDiscoveryFilter
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.testng.TestNG
import java.io.File
import java.util.Optional
import kotlin.reflect.KClass
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The tests of the Platform's TestNG engine that run for the sake of another, over a real dry run of TestNG. */
class TestNgTestsTest {

    private val properties = listOf(
        AgentContract.MAP_DIR_PROPERTY, AgentContract.CHANGED_CLASSES_PROPERTY, AgentContract.SELECT_PROPERTY,
        AgentContract.CLASS_GRANULARITY_PROPERTY, AgentContract.OBSERVE_PROPERTY,
        AgentContract.COMPLEMENT_RECORD_PROPERTY, AgentContract.ALWAYS_RUN_PROPERTY,
    )

    private val heard = listOf(
        testngtrees.Login::class, testngtrees.Steps::class, testngtrees.Order::class, testngtrees.WholeClass::class,
        testngtrees.FirstSub::class, testngtrees.SecondSub::class, testngtrees.Overriding::class, testngtrees.Maker::class,
        testngtrees.Configured::class, testngtrees.SameName::class, testngtrees.SameNameInherited::class,
    )

    /** As the Platform's TestNG engine discovers: TestNG loads the agent's listener by itself. */
    @BeforeEach
    fun discover() {
        System.setProperty(DRY_RUN, "true")
        try {
            val testNg = TestNG(false)
            testNg.setVerbose(0)
            testNg.setTestClasses(heard.map { it.java }.toTypedArray())
            testNg.run()
        } finally {
            System.clearProperty(DRY_RUN)
        }
    }

    @AfterEach
    fun clearProperties() = properties.forEach(System::clearProperty)

    private class Node(id: String, private val type: TestDescriptor.Type, private val at: TestSource? = null) :
        AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() = type
        override fun getSource(): Optional<TestSource> = Optional.ofNullable(at)
    }

    /** The engine's tree of `Class.method`s, `method@0` for one of a factory's instances. */
    private fun engine(vararg tests: String, id: String = "[engine:testng]"): TestDescriptor {
        val engine = Node(id, TestDescriptor.Type.CONTAINER)
        tests.groupBy { it.substringBefore('.') }.forEach { (name, methods) ->
            val type = "testngtrees.$name"
            val node = Node("$id/[class:$type]", TestDescriptor.Type.CONTAINER, ClassSource.from(type)).also(engine::addChild)
            for (method in methods.map { it.substringAfter('.') }) {
                val instance = method.substringAfter('@', "").let { if (it.isEmpty()) "" else "@$it" }
                val named = method.substringBefore('@')
                node.addChild(Node("${node.uniqueId}/[method:$named()$instance]", TestDescriptor.Type.TEST, MethodSource.from(type, named)))
            }
        }
        return engine
    }

    private fun methods(type: KClass<*>, vararg names: String) = names.map { "${type.simpleName}.$it" }.toTypedArray()

    /** A selecting run whose change reaches the [reached] of [root]'s tests only. */
    private fun selecting(dir: File, root: TestDescriptor, vararg reached: String): SelectionFilter {
        dir.mkdirs()
        val tests = root.descendants.filter(TestDescriptor::isTest)
        File(dir, "coverage.tsv").writeText(
            (listOf("SUCCESSFUL\t1000000\tcom.acme.A\t[engine:junit-jupiter]/[class:Alpha]/[method:t()]") +
                tests.map { "SUCCESSFUL\t1000000\tcom.acme.${if (nameOf(it) in reached) "A" else "B"}\t${it.uniqueId}" })
                .joinToString("\n", postfix = "\n"),
        )
        writeSoloOrder(dir)
        File(dir, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        System.setProperty(AgentContract.CHANGED_CLASSES_PROPERTY, "com.acme.A")
        System.setProperty(AgentContract.SELECT_PROPERTY, "true")
        return SelectionFilter(false)
    }

    private fun nameOf(test: TestDescriptor): String {
        val (type, method) = test.uniqueId.segments.takeLast(2).map { it.value }
        return type.substringAfterLast('.') + "." + method.replace("()", "")
    }

    /** Filters [root] as the launcher does, removing each test as it is left out; the tests left. */
    private fun SelectionFilter.filter(root: TestDescriptor, own: PostDiscoveryFilter? = null): Set<String> {
        root.accept { test ->
            if (test.children.isEmpty() && !test.isRoot &&
                (apply(test).excluded() || own?.apply(test)?.excluded() == true)
            ) test.removeFromHierarchy()
        }
        return root.descendants.filter(TestDescriptor::isTest).map(::nameOf).toSet()
    }

    /** What of [tests] runs when a change reaches [reached] alone. */
    private fun ran(dir: File, reached: String, vararg tests: String): Set<String> {
        val root = engine(*tests)
        return selecting(dir, root, reached).filter(root)
    }

    private val all = arrayOf(
        *methods(testngtrees.Login::class, "logsIn", "looksAround"),
        *methods(testngtrees.Steps::class, "alone", "closes", "fills", "opens"),
        *methods(testngtrees.Order::class, "alone", "byGroupPattern", "byMethodPattern", "byOtherClass", "whateverHappens", "withOneMissing"),
        *methods(testngtrees.WholeClass::class, "inherits"),
    )

    @Test
    fun `a reached TestNG test keeps the tests it depends on, by method and group, in any class`(@TempDir dir: File) {
        val kept = mapOf(
            "Steps.closes" to setOf("Steps.closes", "Steps.fills", "Steps.opens"),
            "Order.byOtherClass" to setOf("Order.byOtherClass", "Steps.fills", "Steps.opens"),
            "Order.byGroupPattern" to setOf("Order.byGroupPattern", "Login.logsIn"),
            "Order.byMethodPattern" to setOf("Order.byMethodPattern", "Login.logsIn"),
            "Order.whateverHappens" to setOf("Order.whateverHappens", "Login.logsIn"),
            "Order.withOneMissing" to setOf("Order.withOneMissing", "Login.logsIn"),
            "WholeClass.inherits" to setOf("WholeClass.inherits", "Login.logsIn"),
        )
        for ((reached, wanted) in kept) assertEquals(wanted, ran(File(dir, reached), reached, *all), reached)
    }

    @Test
    fun `a reached TestNG test that depends on nothing keeps no other`(@TempDir dir: File) {
        assertEquals(setOf("Steps.opens"), ran(File(dir, "depended"), "Steps.opens", *all))
        assertEquals(setOf("Order.alone"), ran(File(dir, "alone"), "Order.alone", *all))
        assertEquals(setOf("Configured.runs"), ran(File(dir, "configured"), "Configured.runs", "Configured.runs", "Configured.other"))
    }

    @Test
    fun `an inherited TestNG test keeps what it depends on in its own class`(@TempDir dir: File) {
        val tests = arrayOf(
            "FirstSub.prepares", "FirstSub.uses", "SecondSub.prepares", "SecondSub.uses", "Overriding.prepares", "Overriding.uses",
        )
        for (type in listOf("FirstSub", "SecondSub", "Overriding")) {
            assertEquals(setOf("$type.prepares", "$type.uses"), ran(File(dir, type), "$type.uses", *tests))
        }
    }

    @Test
    fun `a TestNG test keeps the method it names in another class though its own class has one of that name`(@TempDir dir: File) {
        val kept = ran(File(dir, "own"), "SameName.pays", "SameName.opens", "SameName.pays", "Steps.alone", "Steps.opens")
        assertContains(kept, "Steps.opens")
        assertFalse("Steps.alone" in kept)

        val byPattern = ran(File(dir, "pattern"), "SameName.ships", "SameName.opens", "SameName.ships", "Steps.fills", "Steps.opens")
        assertEquals(setOf("SameName.opens", "SameName.ships", "Steps.fills", "Steps.opens"), byPattern)

        assertContains(
            ran(File(dir, "inherited"), "SameNameInherited.pays", "FirstSub.prepares", "SameNameInherited.pays", "SameNameInherited.prepares"),
            "FirstSub.prepares",
        )
    }

    @Test
    fun `a listener the engine loads only to run the tests, one that sets dependencies, runs all of them`(@TempDir dir: File) {
        fun ranWith(listener: String, vararg tests: String = arrayOf("Steps.alone", "Steps.opens")): Set<String> {
            val request = LauncherDiscoveryRequestBuilder.request().configurationParameter("testng.listeners", listener).build()
            val root = engine(*tests)
            val filter = selecting(File(dir, "${listener.substringAfterLast('.')}${tests.size}"), root, "Steps.alone")
            RequestFilters().launcherDiscoveryStarted(request)
            try {
                return filter.filter(root)
            } finally {
                RequestFilters().launcherDiscoveryFinished(request)
            }
        }

        assertEquals(setOf("Steps.alone", "Steps.opens"), ranWith("testngtrees.AddsNone, testngtrees.AddsDependencies"))
        assertEquals(setOf("Steps.alone"), ranWith("testngtrees.AddsNone"))
        assertEquals(setOf("Steps.alone"), ranWith("testngtrees.AddsGroups"))
        val oneDepends = arrayOf("Steps.alone", "Steps.opens", "Order.byGroupPattern")
        assertEquals(oneDepends.toSet(), ranWith("testngtrees.AddsGroups", *oneDepends))
    }

    @Test
    fun `a TestNG method inherited alone finds the class that has the one it depends on`(@TempDir dir: File) {
        assertEquals(
            setOf("FirstSub.uses", "SecondSub.prepares"),
            ran(dir, "FirstSub.uses", "FirstSub.uses", "SecondSub.prepares", "SecondSub.uses"),
        )
    }

    @Test
    fun `a factory's TestNG test keeps what it depends on in each instance`(@TempDir dir: File) {
        assertEquals(
            setOf("Made.first@0", "Made.first@1", "Made.second@1"),
            ran(dir, "Made.second@1", "Made.first@0", "Made.first@1", "Made.second@0", "Made.second@1"),
        )
    }

    @Test
    fun `a pinned TestNG test keeps what it depends on`(@TempDir dir: File) {
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "testngtrees.Steps.closes")

        assertEquals(setOf("Steps.closes", "Steps.fills", "Steps.opens"), ran(dir, "", *all))
    }

    @Test
    fun `a TestNG test pinned by its class or its Platform Suite keeps what it depends on in another class`(@TempDir dir: File) {
        val tests = arrayOf("WholeClass.inherits", "Login.logsIn", "Login.looksAround")
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "testngtrees.WholeClass")

        assertEquals(setOf("WholeClass.inherits", "Login.logsIn"), ran(File(dir, "class"), "", *tests))

        System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
        for ((suite, wanted) in listOf("PinnedSuite" to tests.toSet(), "PlainSuite" to emptySet())) {
            val root = engine(*tests, id = "[engine:junit-platform-suite]/[suite:annotated.Fixtures\$$suite]/[engine:testng]")
            val at = Node("[engine:junit-platform-suite]/[suite:annotated.Fixtures\$$suite]", TestDescriptor.Type.CONTAINER, ClassSource.from("annotated.Fixtures\$$suite"))
            at.addChild(root)
            assertEquals(wanted, selecting(File(dir, suite), root, "").filter(at), suite)
        }
    }

    @Test
    fun `a TestNG test kept for its class keeps what it depends on`(@TempDir dir: File) {
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")

        assertEquals(
            setOf("Steps.opens", "Order.alone", "Order.byOtherClass", "Steps.fills"),
            ran(dir, "Order.alone", "Steps.opens", "Steps.fills", "Order.alone", "Order.byOtherClass"),
        )
    }

    @Test
    fun `a TestNG test the build leaves out keeps none, and stays out for one that depends on it`(@TempDir dir: File) {
        fun without(name: String, reached: String): Set<String> {
            val own = PostDiscoveryFilter { FilterResult.includedIf(!it.isTest || nameOf(it) != name) }
            val request = LauncherDiscoveryRequestBuilder.request().filters(own).build()
            val root = engine("Steps.closes", "Steps.fills", "Steps.opens")
            val filter = selecting(File(dir, name), root, reached)
            RequestFilters().launcherDiscoveryStarted(request)
            try {
                return filter.filter(root, own)
            } finally {
                RequestFilters().launcherDiscoveryFinished(request)
            }
        }

        assertEquals(emptySet(), without("Steps.closes", "Steps.closes"))
        assertEquals(setOf("Steps.closes"), without("Steps.fills", "Steps.closes"))
    }

    @Test
    fun `each Platform Suite's TestNG tests are settled apart`(@TempDir dir: File) {
        val root = Node("[engine:junit-platform-suite]", TestDescriptor.Type.CONTAINER)
        // Classes there are: a suite whose class file cannot be read keeps its tests.
        val (one, two) = listOf("PlainSuite", "PlainInnerSuite").map { "annotated.Fixtures\$$it" }
        for (suite in listOf(one, two)) {
            val node = Node("${root.uniqueId}/[suite:$suite]", TestDescriptor.Type.CONTAINER).also(root::addChild)
            node.addChild(engine("Steps.opens", "Steps.fills", id = "${node.uniqueId}/[engine:testng]"))
        }
        val reached = root.descendants.last { it.isTest }
        val filter = selecting(dir, root)
        File(dir, "coverage.tsv").appendText("SUCCESSFUL\t1000000\tcom.acme.A\t${reached.uniqueId}\n")
        writeSoloOrder(dir)

        filter.filter(root)

        assertEquals(
            listOf(two to "opens()", two to "fills()"),
            root.descendants.filter(TestDescriptor::isTest).map { it.uniqueId.segments[1].value to it.uniqueId.lastSegment.value },
        )
    }

    @Test
    fun `a TestNG test another depends on is recorded and counted as such`(@TempDir dir: File) {
        val root = engine("Steps.alone", "Steps.fills", "Steps.opens")
        val filter = selecting(dir, root, "Steps.fills")
        filter.filter(root)

        val record = recordOf(filter, dir)
        assertContains(record, "[engine:testng]/[class:testngtrees.Steps]/[method:opens()]\tincluded\tDEPENDED_ON")
        assertContains(record, "[engine:testng]/[class:testngtrees.Steps]/[method:alone()]\texcluded\tSKIPPED")
        val run = runOf(filter)
        assertEquals(
            "[yoriwake] of 3 tests discovered: reaches-change=1 skipped=1 depended-on=1",
            SelectionRun::class.java.getDeclaredMethod("tallyLine").apply { isAccessible = true }.invoke(run),
        )
    }

    @Test
    fun `a TestNG test left out in one discovery runs in the next one that needs it`(@TempDir dir: File) {
        val whole = engine("Login.logsIn", "Order.byGroupPattern")
        val filter = selecting(dir, whole, "Order.byGroupPattern")

        assertEquals(emptySet(), filter.filter(engine("Login.logsIn")))
        assertEquals(setOf("Login.logsIn", "Order.byGroupPattern"), filter.filter(whole))
    }

    @Test
    fun `an observing run records the TestNG test another depends on as kept`(@TempDir dir: File) {
        val root = engine("Steps.fills", "Steps.opens")
        selecting(dir, root, "Steps.fills")
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")
        val filter = SelectionFilter(false)

        assertEquals(setOf("Steps.fills", "Steps.opens"), filter.filter(root))
        assertContains(
            recordOf(filter, dir),
            "${AgentContract.OBSERVATION_LINE_PREFIX}[engine:testng]/[class:testngtrees.Steps]/[method:opens()]\tincluded\tDEPENDED_ON",
        )
    }

    @Test
    fun `a complement run runs again what its TestNG tests depend on`(@TempDir dir: File) {
        val tests = arrayOf("Steps.alone", "Steps.closes", "Steps.fills", "Steps.opens")
        val ids = engine(*tests).descendants.filter(TestDescriptor::isTest).associate { nameOf(it) to it.uniqueId.toString() }
        val ran = listOf("Steps.alone", "Steps.fills", "Steps.opens").map(ids::getValue)
        val record = File(dir, "complement.record")
        record.writeText(
            (listOf("#!${AgentContract.VERSION_NOTE}\t${AgentContract.SELECTION_VERSION}") +
                AgentContract.JVM_IDENTITY_PROPERTIES.split(",").map { "#!${AgentContract.JVM_NOTE_PREFIX}$it\t${System.getProperty(it)}" } +
                "#!${AgentContract.ROWS_NOTE}\t${ran.size}" + ran.map { "$it\tSUCCESSFUL" }).joinToString("\n", postfix = "\n"),
        )
        System.setProperty(AgentContract.COMPLEMENT_RECORD_PROPERTY, record.absolutePath)
        val filter = SelectionFilter(false)

        assertEquals(setOf("Steps.closes", "Steps.fills", "Steps.opens"), filter.filter(engine(*tests)))
        val written = recordOf(filter, dir)
        assertContains(written, "${ids["Steps.opens"]}\tincluded\tDEPENDED_ON")
        assertContains(written, "${ids["Steps.alone"]}\texcluded\tALREADY_RAN")
    }

    @Test
    fun `where TestNG's listener heard nothing, a declared dependency runs all of its tests once one runs`(@TempDir dir: File) {
        val declaring = arrayOf("UnheardDeclaring.runs", "UnheardDeclaring.follows", "Login.looksAround")

        val said = java.io.ByteArrayOutputStream()
        val console = System.out
        System.setOut(java.io.PrintStream(said, true))
        try {
            assertEquals(declaring.toSet(), ran(File(dir, "one"), "Login.looksAround", *declaring))
        } finally {
            System.setOut(console)
        }
        assertContains(said.toString(), "what TestNG's tests depend on could not be read")
        assertEquals(emptySet(), ran(File(dir, "none"), "", *declaring))
        assertEquals(setOf("Unheard.runs"), ran(File(dir, "no dependency"), "Unheard.runs", "Unheard.runs", "Unheard.other"))
        // Heard, yet what depends on it, or what it depends on, may be the class not heard.
        assertEquals(setOf("Unheard.runs", "Steps.fills"), ran(File(dir, "mixed"), "Unheard.runs", "Unheard.runs", "Steps.fills"))
    }

    private fun runOf(filter: SelectionFilter): SelectionRun =
        SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }.get(filter) as SelectionRun

    private fun recordOf(filter: SelectionFilter, dir: File): String {
        val out = File(dir, "record").apply { mkdirs() }
        runOf(filter).decisions().writeTo(out)
        return File(out, AgentContract.DECISIONS_FILE).readText()
    }

    private companion object {
        const val DRY_RUN = "testng.mode.dryrun"
    }

    /** A retry's round: a new test JVM is handed [handed] alone, after [failed] failed in the one before. */
    private fun retried(dir: File, failed: String, vararg handed: String): Set<String> {
        val root = engine(*all)
        val filter = selecting(dir, root, "Order.byOtherClass")
        File(dir, "raw/outcomes/1-2.failures").run {
            parentFile.mkdirs()
            writeText("\t$failed\n")
        }
        return filter.filter(root) { test -> FilterResult.includedIf(nameOf(test) in handed) }
    }

    @Test
    fun `a retry handed a failed TestNG test without the one that depends on it runs it and what it depends on`(@TempDir dir: File) {
        val steps = "[engine:testng]/[class:testngtrees.Steps]"

        assertEquals(setOf("Steps.fills"), retried(File(dir, "test"), "$steps/[method:fills()]", "Steps.fills"))
        assertEquals(setOf("Steps.fills"), retried(File(dir, "row"), "$steps/[method:fills()]/[invoc:1]", "Steps.fills"))
        val whole = arrayOf("Steps.alone", "Steps.closes", "Steps.fills", "Steps.opens")
        assertEquals(whole.toSet(), retried(File(dir, "class"), steps, *whole))
    }
}
