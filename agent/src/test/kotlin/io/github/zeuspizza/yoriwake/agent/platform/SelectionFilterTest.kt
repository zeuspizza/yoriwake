package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents.Place
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.FilterResult
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestSource
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.discovery.DiscoverySelectors
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.PostDiscoveryFilter
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherConfig
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.vintage.engine.VintageTestEngine
import java.io.File
import java.net.URLClassLoader
import java.util.Optional
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The filter that turns a decision into tests that do or do not run. It fails invisibly by
 * excluding a container (removing tests never decided about) or deselecting during a capture-only
 * run (freezing the map).
 */
class SelectionFilterTest {

    private val properties = listOf(
        AgentContract.MAP_DIR_PROPERTY,
        AgentContract.CHANGE_SET_MAP_PROPERTY,
        AgentContract.CHANGED_CLASSES_PROPERTY,
        AgentContract.UNMAPPABLE_PATHS_PROPERTY,
        AgentContract.SELECT_PROPERTY,
        AgentContract.CLASS_GRANULARITY_PROPERTY,
        AgentContract.OBSERVE_PROPERTY,
        AgentContract.COMPLEMENT_RECORD_PROPERTY,
        AgentContract.REFUSED_PROPERTY,
        AgentContract.ALWAYS_RUN_PROPERTY,
        AgentContract.CHANGED_PATHS_PROPERTY,
        AgentContract.PROJECT_DIR_PROPERTY,
        AgentContract.DEPENDS_ON_TESTS_PROPERTY,
        AgentContract.MODE_PROPERTY,
        AgentContract.NATIVE_TEST_IDS_PROPERTY,
        AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY,
        ListenerSwitch.PARAMETER,
    )

    @AfterEach
    fun clearProperties() = properties.forEach(System::clearProperty)

    private class Descriptor(id: String, private val test: Boolean) :
        AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() =
            if (test) TestDescriptor.Type.TEST else TestDescriptor.Type.CONTAINER
        override fun getSource(): Optional<TestSource> = Optional.empty()
    }

    /** A descriptor carrying the test source its engine gives it at discovery. */
    private class Sourced(id: String, private val test: Boolean, private val source: TestSource) :
        AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() =
            if (test) TestDescriptor.Type.TEST else TestDescriptor.Type.CONTAINER
        override fun getSource(): Optional<TestSource> = Optional.of(source)
    }

    private fun writeMap(dir: File, vararg lines: String): File {
        dir.mkdirs()
        File(dir, "coverage.tsv").writeText(lines.joinToString("\n", postfix = "\n"))
        io.github.zeuspizza.yoriwake.agent.select.writeSoloOrder(dir)
        File(dir, "schema-version").writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        return dir
    }

    private fun record(cls: String, covered: String, outcome: String = "SUCCESSFUL") =
        "$outcome\t1000000\t$covered\t[engine:junit-jupiter]/[class:$cls]/[method:t()]"

    private fun testId(cls: String) = "[engine:junit-jupiter]/[class:$cls]/[method:t()]"

    /** A record for a NAMED method, so a sibling can be genuinely SKIPPED and not NOT_IN_MAP. */
    private fun methodRecord(cls: String, method: String, covered: String) =
        "SUCCESSFUL\t1000000\t$covered\t[engine:junit-jupiter]/[class:$cls]/[method:$method]"

    private fun selectingAgainst(dir: File, changed: String) {
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        System.setProperty(AgentContract.CHANGED_CLASSES_PROPERTY, changed)
        System.setProperty(AgentContract.SELECT_PROPERTY, "true")
    }

    @Test
    fun `a parameterised test whose iterations reach the change is included`(@TempDir dir: File) {
        // A Spock data-driven feature reports itself as a TEST while containing iterations, and its
        // own record holds only what the container touched; the iterations' coverage must count.
        // A leaf, because at discovery time the iterations do not exist yet.
        val feature = "[engine:spock]/[spec:com.acme.HandlerTest]/[feature:\$spock_feature_0_0]"
        writeMap(
            dir,
            "SUCCESSFUL\t1000000\torg.junit.platform.engine.TestDescriptor\t$feature",
            "SUCCESSFUL\t1000000\tcom.acme.Handler\t$feature/[iteration:0]",
            "SUCCESSFUL\t1000000\tcom.acme.Handler\t$feature/[iteration:1]",
        )
        selectingAgainst(dir, "com.acme.Handler")

        val result = SelectionFilter(false).apply(Descriptor(feature, test = true))

        assertTrue(
            result.included(),
            "its iterations record the changed class, so the feature must run",
        )
    }

    @Test
    fun `a parameterised test whose iterations reach nothing is still excluded`(@TempDir dir: File) {
        // Same shape with nothing under it touching the change: inclusion is not blanket.
        val feature = "[engine:spock]/[spec:com.acme.OtherTest]/[feature:\$spock_feature_0_0]"
        writeMap(
            dir,
            "SUCCESSFUL\t1000000\torg.junit.platform.engine.TestDescriptor\t$feature",
            "SUCCESSFUL\t1000000\tcom.acme.Other\t$feature/[iteration:0]",
            record("Alpha", "com.acme.Handler"),
        )
        selectingAgainst(dir, "com.acme.Handler")

        assertFalse(SelectionFilter(false).apply(Descriptor(feature, test = true)).included())
    }

    /**
     * Whether [pattern] pins [descriptor], whose test the change cannot reach: excluded without the
     * pin, so an inclusion is the pin's alone.
     */
    private fun pins(dir: File, pattern: String, descriptor: TestDescriptor): Boolean {
        System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
        writeMap(
            dir,
            "SUCCESSFUL\t1000000\tcom.acme.B\t${descriptor.uniqueId}",
            record("Alpha", "com.acme.A"),
        )
        selectingAgainst(dir, "com.acme.A")
        assertTrue(SelectionFilter(false).apply(descriptor).excluded(), "unpinned, it must be left out")
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, pattern)
        return SelectionFilter(false).apply(descriptor).included()
    }

    @Test
    fun `a pin on an enclosing class keeps a nested class's test`(@TempDir dir: File) {
        val inner = Sourced(
            "[engine:junit-jupiter]/[class:com.acme.OuterTest]/[nested-class:Inner]/[method:t()]",
            test = true,
            MethodSource.from("com.acme.OuterTest\$Inner", "t", ""),
        )

        assertTrue(pins(dir, "com.acme.OuterTest", inner))
    }

    @Test
    fun `a pin on a class keeps its vintage tests`(@TempDir dir: File) {
        val test = Sourced(
            "[engine:junit-vintage]/[runner:com.acme.OldTest]/[test:passes(com.acme.OldTest)]",
            test = true,
            MethodSource.from("com.acme.OldTest", "passes", ""),
        )

        assertTrue(pins(dir, "com.acme.OldTest", test))
    }

    @Test
    fun `a pin on a specification or on a feature by its name keeps the Spock feature`(@TempDir dir: File) {
        // Spock names its feature in the source and only by an internal method name in the id.
        val feature = Sourced(
            "[engine:spock]/[spec:com.acme.HandlerSpec]/[feature:\$spock_feature_0_0]",
            test = true,
            MethodSource.from("com.acme.HandlerSpec", "handles a request", ""),
        )

        assertTrue(pins(dir, "com.acme.HandlerSpec", feature))
        assertTrue(pins(File(dir, "feature"), "com.acme.HandlerSpec.handles a request", feature))
    }

    @Test
    fun `a pin on a test factory method keeps the factory and so its dynamic tests`(@TempDir dir: File) {
        val factory = Sourced(
            "[engine:junit-jupiter]/[class:com.acme.FactoryTest]/[test-factory:cases()]",
            test = false,
            MethodSource.from("com.acme.FactoryTest", "cases", ""),
        )

        assertTrue(pins(dir, "com.acme.FactoryTest.cases", factory))
    }

    @Test
    fun `without the select flag every test is included`(@TempDir dir: File) {
        // A capture-only run must not deselect: the map it builds would otherwise only ever
        // describe the tests the previous map already knew about.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        System.setProperty(AgentContract.CHANGED_CLASSES_PROPERTY, "com.acme.A")

        val result = SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true))

        assertTrue(result.included())
    }

    @Test
    fun `a filter created while a test plan executes serves a nested launcher and includes everything`(
        @TempDir dir: File,
    ) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        val events = io.github.zeuspizza.yoriwake.agent.engines.PlatformEvents()

        events.testPlanExecutionStarted(null)
        val nested = try {
            SelectionFilter()
        } finally {
            events.testPlanExecutionFinished(null)
        }

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).excluded())
        assertTrue(nested.apply(Descriptor(testId("Beta"), test = true)).included(), "a nested launcher's test was deselected")
    }

    @Test
    fun `under nestedLauncherStrict a filter whose run has no listener includes everything, saying why`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        fun beta(filter: SelectionFilter = SelectionFilter(false)) = filter.apply(Descriptor(testId("Beta"), test = true))
        System.setProperty(ListenerSwitch.PARAMETER, "*")

        assertTrue(beta().excluded(), "without the setting")
        System.setProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, "true")
        val refusing = SelectionFilter(false)
        val printed = java.io.ByteArrayOutputStream()
        val console = System.out
        System.setOut(java.io.PrintStream(printed, true))
        try {
            assertTrue(beta(refusing).included())
        } finally {
            System.setOut(console)
        }
        assertTrue("listener is switched off (the system property ${ListenerSwitch.PARAMETER}=*)" in printed.toString(), printed.toString())
        assertTrue(beta(refusing).included(), "the second test as the first")
        System.setProperty(ListenerSwitch.PARAMETER, "org.acme.*")
        assertTrue(beta().excluded(), "a pattern that spares the listener")
    }

    @Test
    fun `under nestedLauncherStrict a filter made early includes everything once its launcher runs nested`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        var place = Place.NESTED
        fun beta(filter: SelectionFilter) = filter.apply(Descriptor(testId("Beta"), test = true))

        assertTrue(beta(SelectionFilter(false) { place }).excluded(), "without the setting")
        System.setProperty(AgentContract.NESTED_LAUNCHER_STRICT_PROPERTY, "true")
        assertTrue(beta(SelectionFilter(false) { place }).included(), "inside a test or another's discovery")
        place = Place.OUTER
        assertTrue(beta(SelectionFilter(false) { place }).excluded(), "the task's own launcher")
        place = Place.UNKNOWN
        assertTrue(beta(SelectionFilter(false) { place }).included(), "a Platform that loaded no discovery listener")
    }

    @Test
    fun `an observing run includes a test the change cannot reach`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).included())
        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Alpha"), test = true)).included())
    }

    /** A test carrying JUnit Platform tags, as `@Tag` gives them. */
    private class Tagged(id: String, private val tags: Set<String>) :
        AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() = TestDescriptor.Type.TEST
        override fun getSource(): Optional<TestSource> = Optional.empty()
        override fun getTags(): Set<org.junit.platform.engine.TestTag> =
            tags.map { org.junit.platform.engine.TestTag.create(it) }.toSet()
    }

    /** Whether [tag] on Beta, which the change cannot reach, selects it when [paths] changed in [projectDir]. */
    private fun declares(dir: File, tag: String, paths: String, projectDir: String = ""): Boolean {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, paths)
        System.setProperty(AgentContract.PROJECT_DIR_PROPERTY, projectDir)
        assertTrue(SelectionFilter(false).apply(Tagged(testId("Beta"), emptySet())).excluded(), "untagged, it must be left out")
        return SelectionFilter(false).apply(Tagged(testId("Beta"), setOf(tag))).included()
    }

    /** A tagged test whose engine names its class and method. */
    private class TaggedMethod(cls: String, method: String, private val tags: Set<String>) :
        AbstractTestDescriptor(UniqueId.parse("[engine:junit-jupiter]/[class:$cls]/[method:$method]"), method) {
        private val source = MethodSource.from(cls, method)
        override fun getType() = TestDescriptor.Type.TEST
        override fun getSource(): Optional<TestSource> = Optional.of(source)
        override fun getTags(): Set<org.junit.platform.engine.TestTag> =
            tags.map { org.junit.platform.engine.TestTag.create(it) }.toSet()
    }

    /** The depends-on-tag notes [filter] would write, each as its fields. */
    private fun tagNotes(filter: SelectionFilter, dir: File): List<List<String>> {
        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
            .get(filter) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun
        val out = File(dir, "record").apply { mkdirs() }
        run.decisions().writeTo(out)
        return File(out, AgentContract.DECISIONS_FILE).readLines()
            .filter { it.startsWith(AgentContract.NOTE_PREFIX + AgentContract.DEPENDS_ON_TAG_NOTE + "\t") }
            .map { io.github.zeuspizza.yoriwake.agent.contract.Tsv.split(it.removePrefix(AgentContract.NOTE_PREFIX)).drop(1) }
    }

    @Test
    fun `a depends-on tag is noted once per test class, resolved when the run knows its project`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "src/main/java/com/acme/A.java")
        System.setProperty(AgentContract.PROJECT_DIR_PROPERTY, "app")
        val tag = setOf("yoriwake-depends-on:db/migrations/**")
        val filter = SelectionFilter(false)

        listOf("a()", "b()", "c()").forEach { filter.apply(TaggedMethod("dev.OneTest", it, tag)) }
        listOf("a()", "b()", "c()").forEach { filter.apply(TaggedMethod("dev.TwoTest", it, tag)) }

        assertEquals(
            listOf(
                listOf("db/migrations/**", "dev.OneTest", "app/db/migrations/**"),
                listOf("db/migrations/**", "dev.TwoTest", "app/db/migrations/**"),
            ),
            tagNotes(filter, dir).sortedBy { it[1] },
        )
    }

    @Test
    fun `a recording run notes its tags too, unresolved`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"))
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        val filter = SelectionFilter(false)

        filter.apply(TaggedMethod("dev.OneTest", "a()", setOf("yoriwake-depends-on:/docker/compose.yml")))

        assertEquals(listOf(listOf("/docker/compose.yml", "dev.OneTest")), tagNotes(filter, dir))
    }

    @Test
    fun `a test whose declared dependency matches a changed path is selected`(@TempDir dir: File) {
        assertTrue(declares(dir, "yoriwake-depends-on:/docker/**", "src/main/java/com/acme/A.java,docker/db/init.sql"))
    }

    @Test
    fun `a changed path with a comma or a percent in its name matches a declared dependency`(@TempDir dir: File) {
        // Escaped as the daemon hands them over. A tag cannot hold a comma, so only a wildcard
        // meets one, and one that also matched the escaped form would prove nothing.
        val changed = "docker/users%2Cv2.json,docker/100%25.json"
        assertTrue(declares(dir, "yoriwake-depends-on:/docker/users?v2.json", changed))
        assertTrue(declares(dir, "yoriwake-depends-on:/docker/100%.json", changed))
    }

    @Test
    fun `a declared dependency no changed path matches selects nothing`(@TempDir dir: File) {
        assertFalse(declares(dir, "yoriwake-depends-on:/docker/**", "src/main/java/com/acme/A.java,dockerfile"))
    }

    @Test
    fun `a declared dependency is relative to the test's project, or to the root with a slash`(@TempDir dir: File) {
        assertTrue(declares(dir, "yoriwake-depends-on:src/main/resources/db/**", "app/src/main/resources/db/V2.sql", "app"))
        assertFalse(declares(dir, "yoriwake-depends-on:src/main/resources/db/**", "src/main/resources/db/V2.sql", "app"))
    }

    @Test
    fun `a declared dependency that cannot be read selects its test`(@TempDir dir: File) {
        assertTrue(declares(dir, "yoriwake-depends-on:**", "src/main/java/com/acme/A.java"))
    }

    /** Whether the build's scoped entries [declared] select Beta, which the change cannot reach, when [paths] changed. */
    private fun scoped(dir: File, declared: String, paths: String): Boolean {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, paths)
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, declared)
        return SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).included()
    }

    private fun entry(glob: String, vararg patterns: String) = DependsOn.Declared.encode(glob, patterns.toList())

    @Test
    fun `a build entry scoped to tests selects the tests it names when its glob matches a changed path`(@TempDir dir: File) {
        assertTrue(scoped(dir, entry("app/db/**", "Be*"), "src/A.java,app/db/V2.sql"))
    }

    @Test
    fun `a build entry scoped to tests selects nothing when no changed path matches, or names another test`(@TempDir dir: File) {
        assertFalse(scoped(dir, entry("app/db/**", "Beta"), "src/A.java"))
        assertFalse(scoped(File(dir, "two"), entry("app/db/**", "Alpha"), "app/db/V2.sql"))
    }

    @Test
    fun `a build entry's glob with a comma or a percent matches a changed path with one`(@TempDir dir: File) {
        val entries = entry("docker/users,v2.json", "Beta") + "," + entry("docker/100%.json", "Beta")
        assertTrue(scoped(File(dir, "comma"), entries, "docker/users%2Cv2.json"))
        assertTrue(scoped(File(dir, "percent"), entries, "docker/100%25.json"))
        // Read, not refused as unreadable: a path neither glob matches selects nothing.
        assertFalse(scoped(File(dir, "other"), entries, "docker/other.json"))
    }

    @Test
    fun `an annotation entry pins a test whose class carries it, and a class that cannot be read`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "@annotated.Fixtures\$Container")

        val annotated = Sourced(testId("Beta"), true, ClassSource.from("annotated.Fixtures\$Direct"))
        val plain = Sourced(testId("Beta"), true, ClassSource.from("annotated.Fixtures\$Plain"))
        val unreadable = Sourced(testId("Beta"), true, ClassSource.from("dev.sample.NoSuchClass"))

        assertTrue(SelectionFilter(false).apply(annotated).included())
        assertTrue(SelectionFilter(false).apply(plain).excluded())
        assertTrue(SelectionFilter(false).apply(unreadable).included())
    }

    /** The test of a `@Nested` class [declaring] declares, run under its subclass [ran] and named by [segment]. */
    private fun inheritedNested(ran: String, declaring: String, segment: String = "nested-class:Save"): TestDescriptor {
        val outer = Sourced("[engine:junit-jupiter]/[class:$ran]", false, ClassSource.from(ran))
        val nested = Sourced("${outer.uniqueId}/[$segment]", false, ClassSource.from("$declaring\$Save"))
        val test = Sourced("${nested.uniqueId}/[method:saves()]", true, MethodSource.from("$declaring\$Save", "saves", ""))
        outer.addChild(nested)
        nested.addChild(test)
        return test
    }

    @Test
    fun `an annotation on a class pins the nested tests it inherits`(@TempDir dir: File) {
        val test = inheritedNested("annotated.Fixtures\$Direct", "annotated.Fixtures\$Inheritable")
        assertTrue(pins(dir, "@annotated.Fixtures\$Container", test))
    }

    @Test
    fun `an annotation on a suite pins its members' tests`(@TempDir dir: File) {
        val suite = Sourced(
            "[engine:junit-platform-suite]/[suite:annotated.Fixtures\$Direct]", false, ClassSource.from("annotated.Fixtures\$Direct"),
        )
        val member = Sourced(
            "${suite.uniqueId}/[engine:junit-jupiter]/[class:annotated.Fixtures\$Plain]/[method:t()]", true,
            MethodSource.from("annotated.Fixtures\$Plain", "t", ""),
        )
        suite.addChild(member)
        assertTrue(pins(dir, "@annotated.Fixtures\$Container", member))
    }

    @Test
    fun `a class's name reaches the nested tests it inherits, in a pin and in a scoped build entry`(@TempDir dir: File) {
        val test = inheritedNested("com.acme.PgRepoTest", "com.acme.RepoContract")
        assertTrue(pins(File(dir, "pin"), "*PgRepoTest", test))

        System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "server/Main.java")
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("server/**", "*PgRepoTest"))
        assertTrue(SelectionFilter(false).apply(test).included())
    }

    @Test
    fun `an inherited nested class's own name reaches its tests, however JUnit writes its id`(@TempDir dir: File) {
        for ((at, segment) in listOf("nested-class:Save", "fq-nested-class:com.acme.RepoContract\$Save").withIndex()) {
            val test = inheritedNested("com.acme.PgRepoTest", "com.acme.RepoContract", segment)
            assertFalse(pins(File(dir, "other$at"), "com.acme.MyRepoTest\$Save", test), "another subclass's on $segment")
            for ((which, pattern) in listOf("com.acme.PgRepoTest\$Save", "com.acme.PgRepoTest.Save.saves", "Save.saves").withIndex()) {
                assertTrue(pins(File(dir, "$at$which"), pattern, test), "$pattern on $segment")

                System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
                System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "server/Main.java")
                System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("server/**", pattern))
                assertTrue(SelectionFilter(false).apply(test).included(), "dependsOn $pattern on $segment")
                System.clearProperty(AgentContract.CHANGED_PATHS_PROPERTY)
                System.clearProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY)
            }
        }
    }

    @Test
    fun `build entries that cannot be read select the test`(@TempDir dir: File) {
        assertTrue(scoped(dir, "no-equals-sign", "src/A.java"))
    }

    @Test
    fun `each scoped pattern is noted with whether it named a test, a pinned one included`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "src/A.java")
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "Beta")
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("db/**", "Beta", "Typo"))
        val filter = SelectionFilter(false)

        filter.apply(Descriptor(testId("Beta"), test = true))

        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
            .get(filter) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun
        val noted = run.javaClass.getDeclaredMethod("noteDeclared").apply { isAccessible = true }
        noted.invoke(run)
        val out = File(dir, "record").apply { mkdirs() }
        run.decisions().writeTo(out)
        assertEquals(
            listOf(listOf("db/**", "Beta", "1"), listOf("db/**", "Typo", "0")),
            File(out, AgentContract.DECISIONS_FILE).readLines()
                .filter { it.startsWith(AgentContract.NOTE_PREFIX + AgentContract.DEPENDS_ON_TESTS_NOTE + "\t") }
                .map { io.github.zeuspizza.yoriwake.agent.contract.Tsv.split(it.removePrefix(AgentContract.NOTE_PREFIX)).drop(1) },
        )
    }

    @Test
    fun `a run that judged no test notes no scoped pattern, so none reads as naming nothing`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("db/**", "Beta"))
        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
            .get(SelectionFilter(false)) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun

        run.javaClass.getDeclaredMethod("noteDeclared").apply { isAccessible = true }.invoke(run)
        val out = File(dir, "record").apply { mkdirs() }
        run.decisions().writeTo(out)

        assertFalse(File(out, AgentContract.DECISIONS_FILE).readText().contains(AgentContract.DEPENDS_ON_TESTS_NOTE))
    }

    @Test
    fun `a test the change cannot reach is excluded`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).excluded())
    }

    @Test
    fun `a map the change set was not computed for runs every test and tallies none`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CHANGE_SET_MAP_PROPERTY, "another,7,sha256:a")
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).included())
        assertTrue(filter.apply(Descriptor(testId("Alpha"), test = true)).included())

        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
            .get(filter) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun
        kotlin.test.assertNull(run.javaClass.getDeclaredMethod("tallyLine").apply { isAccessible = true }.invoke(run))
    }

    @Test
    fun `the recorded inputs alone reproduce the filter's own verdicts`(@TempDir dir: File) {
        // The decision rebuilt from only the properties in INPUTS must give every test the filter's
        // verdict; a property read but not recorded would make offline reproduction drift.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        val recorded = FilterRule.INPUTS.associateWith { System.getProperty(it) ?: "" }
        val replayed = FilterRule.decisionFrom({ recorded[it] ?: "" }, dir)

        for ((cls, expected) in listOf("Alpha" to "included", "Beta" to "excluded", "Gamma" to "included")) {
            val filter = SelectionFilter(false).apply(Descriptor(testId(cls), test = true))
            val verdict = FilterRule.verdictFor({ recorded[it] ?: "" }, replayed, testId(cls), true)
            kotlin.test.assertEquals(expected, verdict.inclusionToken(), "$cls replayed as $verdict")
            kotlin.test.assertEquals(filter.included(), verdict.included(), "$cls disagrees with the filter")
        }
    }

    @Test
    fun `a Kotest spec the change cannot reach is still included`(@TempDir dir: File) {
        // Kotest runs its own spec list, and runs nothing at all once one spec is excluded.
        val alpha = "[engine:kotest]/[spec:com.acme.AlphaSpec]"
        val beta = "[engine:kotest]/[spec:com.acme.BetaSpec]"
        writeMap(
            dir,
            "SUCCESSFUL\t1000000\tcom.acme.A\t$alpha/[test:t]",
            "SUCCESSFUL\t1000000\tcom.acme.B\t$beta/[test:t]",
            record("Alpha", "com.acme.A"),
        )
        selectingAgainst(dir, "com.acme.B")
        val decision = FilterRule.decisionFrom(System::getProperty, dir)

        assertTrue(SelectionFilter(false).apply(Descriptor(alpha, test = false)).included())
        kotlin.test.assertEquals(
            io.github.zeuspizza.yoriwake.agent.select.Verdict.ENGINE_RUNS_EVERYTHING,
            FilterRule.verdictFor(System::getProperty, decision, alpha, false),
        )
        kotlin.test.assertEquals(
            io.github.zeuspizza.yoriwake.agent.select.Verdict.SKIPPED,
            FilterRule.verdictFor(System::getProperty, decision, testId("Alpha"), true),
            "only the engines that need it are exempt from exclusion",
        )
    }

    private val growing = "[engine:junit-vintage]/[runner:com.acme.GrowingTest]"

    private fun vintage(runner: String, test: String, covered: String) =
        "SUCCESSFUL\t1000000\t$covered\t$runner/$test"

    /** What the filter answers, and why, for a vintage leaf the change cannot reach on its own. */
    private fun vintageLeaf(dir: File, leaf: String, vararg records: String): Pair<Boolean, String?> {
        writeMap(dir, *records, record("Alpha", "com.acme.A"))
        selectingAgainst(dir, "com.acme.A")
        val result = SelectionFilter(false).apply(Descriptor(leaf, test = true))
        return result.included() to result.reason.orElse(null)
    }

    @Test
    fun `a vintage runner's listed test is kept when a test it reported at run time reaches the change`(
        @TempDir dir: File,
    ) {
        val kept = vintageLeaf(
            dir, "$growing/[test:listed(com.acme.GrowingTest)]",
            vintage(growing, "[test:listed(com.acme.GrowingTest)]", "com.acme.Other"),
            vintage(growing, "[dynamic:reverses(com.acme.GrowingTest)]", "com.acme.A"),
        )

        assertEquals(true to "CLASS_RUNS_WHOLE", kept)
    }

    @Test
    fun `a vintage runner's listed test kept for its run-time test is counted as running whole`(@TempDir dir: File) {
        writeMap(
            dir,
            vintage(growing, "[test:listed(com.acme.GrowingTest)]", "com.acme.Other"),
            vintage(growing, "[dynamic:reverses(com.acme.GrowingTest)]", "com.acme.A"),
            record("Alpha", "com.acme.A"),
        )
        selectingAgainst(dir, "com.acme.A")
        val filter = SelectionFilter(false)
        filter.apply(Descriptor("$growing/[test:listed(com.acme.GrowingTest)]", test = true))
        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }.get(filter)
        val line = run.javaClass.getDeclaredMethod("tallyLine").apply { isAccessible = true }.invoke(run) as String

        assertEquals("[yoriwake] of 1 tests discovered: ${AgentContract.RULE_CLASS_RUNS_WHOLE}=1", line)
    }

    @Test
    fun `a vintage runner's listed test is kept when its run-time test reaches nothing`(@TempDir dir: File) {
        // A run-time test the map has never seen can reach the change; only its runner can run it.
        val kept = vintageLeaf(
            dir, "$growing/[test:listed(com.acme.GrowingTest)]",
            vintage(growing, "[test:listed(com.acme.GrowingTest)]", "com.acme.Other"),
            vintage(growing, "[dynamic:reverses(com.acme.GrowingTest)]", "com.acme.Other"),
        )

        assertEquals(true to "CLASS_RUNS_WHOLE", kept)
    }

    @Test
    fun `a vintage runner with static records only is still narrowed`(@TempDir dir: File) {
        val kept = vintageLeaf(
            dir, "$growing/[test:listed(com.acme.GrowingTest)]",
            vintage(growing, "[test:listed(com.acme.GrowingTest)]", "com.acme.Other"),
            vintage(growing, "[test:other(com.acme.GrowingTest)]", "com.acme.Other"),
        )

        assertEquals(false, kept.first)
    }

    @Test
    fun `a suite runs whole when a member class reported a test at run time`(@TempDir dir: File) {
        // The map cannot tell which listed test reported it: vintage files it under its own class.
        val suite = "[engine:junit-vintage]/[runner:com.acme.AllTests]"
        val records = arrayOf(
            vintage(suite, "[test:com.acme.Inner]/[test:m(com.acme.Inner)]", "com.acme.Other"),
            vintage(suite, "[test:com.acme.Inner]/[dynamic:grown(com.acme.Inner)]", "com.acme.A"),
            vintage(suite, "[test:com.acme.Plain]/[test:m(com.acme.Plain)]", "com.acme.Other"),
        )

        assertEquals(
            true to "CLASS_RUNS_WHOLE",
            vintageLeaf(dir, "$suite/[test:com.acme.Inner]/[test:m(com.acme.Inner)]", *records),
        )
        assertEquals(
            true to "CLASS_RUNS_WHOLE",
            vintageLeaf(File(dir, "plain"), "$suite/[test:com.acme.Plain]/[test:m(com.acme.Plain)]", *records),
        )
    }

    /**
     * A vintage leaf below the runner of [runner], through the containers [suites] (one naming a
     * class carries it as its source, as vintage gives a suite member), its test `one` of
     * [testClass]; the map holds it, reaching nothing the change touches. The vintage engine is
     * below [platformSuites], outermost first, each a Platform `@Suite` class, as that engine nests it.
     */
    private fun underRunner(
        dir: File, runner: Class<*>, testClass: Class<*>, vararg suites: String,
        platformSuites: List<Class<*>> = emptyList(),
    ): TestDescriptor {
        var prefix = ""
        var above: AbstractTestDescriptor? = null
        fun nest(descriptor: AbstractTestDescriptor) {
            above?.addChild(descriptor)
            above = descriptor
        }
        for (suite in platformSuites) {
            nest(Descriptor("$prefix[engine:junit-platform-suite]", test = false))
            prefix += "[engine:junit-platform-suite]/[suite:${suite.name}]/"
            nest(Sourced(prefix.removeSuffix("/"), test = false, ClassSource.from(suite)))
        }
        nest(Descriptor("$prefix[engine:junit-vintage]", test = false))
        val runnerId = "$prefix[engine:junit-vintage]/[runner:${runner.name}]"
        var parent: AbstractTestDescriptor = Sourced(runnerId, test = false, ClassSource.from(runner))
        above?.addChild(parent)
        var id = runnerId
        for (suite in suites) {
            id += "/[test:$suite]"
            val member = runCatching { Class.forName(suite) }.getOrNull()
            val child = if (member != null) Sourced(id, test = false, ClassSource.from(member)) else Descriptor(id, test = false)
            parent.addChild(child)
            parent = child
        }
        val method = if (junit.framework.TestCase::class.java.isAssignableFrom(testClass)) "testOne" else "one"
        val leaf = Sourced("$id/[test:$method(${testClass.name})]", test = true, MethodSource.from(testClass.name, method))
        parent.addChild(leaf)
        writeMap(dir, "SUCCESSFUL\t1000000\tcom.acme.Other\t${leaf.uniqueId}", record("Alpha", "com.acme.A"))
        selectingAgainst(dir, "com.acme.A")
        return leaf
    }

    /** What a selecting run answers for [leaf], and why. */
    private fun answer(leaf: TestDescriptor): Pair<Boolean, String?> =
        SelectionFilter(false).apply(leaf).let { it.included() to it.reason.orElse(null) }

    @Test
    fun `a vintage test a JUnit 3 suite runs whatever the filter answers is kept and recorded so`(@TempDir dir: File) {
        val case = VintageSuites.Case::class.java
        val junit4 = VintageSuites.JUnit4Case::class.java
        for ((index, shape) in listOf(
            Triple(VintageSuites.Nested::class.java, case, arrayOf("Top", "Sub", case.name)),
            Triple(VintageSuites.Nested::class.java, case, arrayOf<String>()),
            Triple(VintageSuites.Inherited::class.java, case, arrayOf("Top", "Sub", case.name)),
            Triple(VintageSuites.UnderAllTests::class.java, case, arrayOf("Top", "Sub", case.name)),
            Triple(VintageSuites.UnderSuiteMethod::class.java, case, arrayOf("Top", "Sub", case.name)),
            Triple(VintageSuites.UnderSuiteMethod::class.java, case, arrayOf<String>()),
            Triple(VintageSuites.Adapter::class.java, junit4, arrayOf(junit4.name)),
            Triple(VintageSuites.AdapterInSuite::class.java, junit4, arrayOf(junit4.name)),
            // A member of a Suite: its sub-suites carry no class.
            Triple(VintageSuites.Members::class.java, case, arrayOf("Top", "Sub", case.name)),
            Triple(VintageSuites.Members::class.java, junit4, arrayOf("Top", junit4.name)),
        ).withIndex()) {
            val (runner, testClass, suites) = shape
            val leaf = underRunner(File(dir, "$index"), runner, testClass, *suites)
            assertEquals(true to "CLASS_RUNS_WHOLE", answer(leaf), "${runner.simpleName} at depth ${suites.size}")
        }
    }

    @Test
    fun `a vintage test whose runner cannot be filtered is kept`(@TempDir dir: File) {
        val runner = VintageSuites.NotFilterable::class.java

        assertEquals(true to "CLASS_RUNS_WHOLE", answer(underRunner(dir, runner, runner)))
        assertEquals(
            true to "CLASS_RUNS_WHOLE",
            answer(underRunner(File(dir, "member"), VintageSuites.Members::class.java, runner, runner.name)),
        )
    }

    @Test
    fun `vintage inside a Platform Suite is judged as vintage on its own`(@TempDir dir: File) {
        val case = VintageSuites.Case::class.java
        val nested = VintageSuites.Nested::class.java
        // The suite class itself has a suite() method: only what vintage runs may decide.
        for ((index, platformSuites) in listOf(listOf(nested), listOf(nested, nested)).withIndex()) {
            assertEquals(
                true to "CLASS_RUNS_WHOLE",
                answer(underRunner(File(dir, "whole$index"), nested, case, platformSuites = platformSuites)),
                "${platformSuites.size} deep",
            )
            assertEquals(
                false,
                answer(underRunner(File(dir, "plain$index"), case, case, platformSuites = platformSuites)).first,
                "${platformSuites.size} deep",
            )
        }
    }

    @Test
    fun `a vintage test its runner does leave out stays left out`(@TempDir dir: File) {
        val junit4 = VintageSuites.JUnit4Case::class.java
        val case = VintageSuites.Case::class.java
        // Suites of JUnit 4 and JUnit 3 classes, a classless container of a JUnit 4 runner (as
        // Parameterized's), and a test class nothing can load.
        val runner = Sourced("[engine:junit-vintage]/[runner:com.acme.Missing]", test = false, ClassSource.from("com.acme.Missing"))
        val missing = Sourced(
            "[engine:junit-vintage]/[runner:com.acme.Missing]/[test:testOne(com.acme.Missing)]",
            test = true, MethodSource.from("com.acme.Missing", "testOne"),
        )
        runner.addChild(missing)

        assertEquals(false, answer(underRunner(File(dir, "s"), VintageSuites.JUnit4Suite::class.java, junit4, junit4.name)).first)
        assertEquals(false, answer(underRunner(File(dir, "m"), VintageSuites.Members::class.java, junit4, junit4.name)).first)
        assertEquals(false, answer(underRunner(File(dir, "c"), VintageSuites.CaseSuite::class.java, case, case.name)).first)
        assertEquals(false, answer(underRunner(File(dir, "p"), VintageSuites.JUnit4Suite::class.java, junit4, "params-0")).first)
        assertEquals(false, answer(underRunner(File(dir, "n"), VintageSuites.Members::class.java, junit4, junit4.name, "params-0")).first)
        assertEquals(false, answer(underRunner(File(dir, "t"), case, case)).first)
        writeMap(File(dir, "x"), "SUCCESSFUL\t1000000\tcom.acme.Other\t${missing.uniqueId}", record("Alpha", "com.acme.A"))
        selectingAgainst(File(dir, "x"), "com.acme.A")
        assertEquals(false, answer(missing).first)
    }

    private val unknownRunners = listOf(
        VintageSuites.Unnamed::class.java, VintageSuites.OwnFilter::class.java,
        VintageSuites.OwnStatement::class.java, VintageSuites.SpringLike::class.java,
        VintageSuites.OwnSuite::class.java, VintageSuites.OwnParent::class.java,
        VintageSuites.OwnParameters::class.java, VintageSuites.PowerMockedInParts::class.java,
        VintageSuites.PowerMockedOwnFilter::class.java,
    )

    /** The tests [names] a vintage runner of [type] lists, in the tree vintage builds. */
    private fun listedBy(type: Class<*>, vararg names: String): List<TestDescriptor> {
        val runner = Sourced("[engine:junit-vintage]/[runner:${type.name}]", test = false, ClassSource.from(type))
        Descriptor("[engine:junit-vintage]", test = false).addChild(runner)
        return names.map { name ->
            Sourced("${runner.uniqueId}/[test:$name(${type.name})]", test = true, MethodSource.from(type.name, name)).also(runner::addChild)
        }
    }

    @Test
    fun `a vintage test under a runner not known to drop one test at a time is kept`(@TempDir dir: File) {
        for (runner in unknownRunners) {
            val tests = listedBy(runner, "first", "reached", "last")
            val filter = reachingOnly(File(dir, runner.simpleName), tests[1], tests)

            assertEquals(
                listOf(true to "CLASS_RUNS_WHOLE", true to "REACHES_CHANGE", true to "CLASS_RUNS_WHOLE"),
                tests.map { filter.apply(it).let { answer -> answer.included() to answer.reason.orElse(null) } }, runner.simpleName,
            )
        }
    }

    @Test
    fun `a class under a runner not known to drop one test at a time is left out when none of its tests runs`(@TempDir dir: File) {
        for (runner in unknownRunners) {
            val at = File(dir, runner.simpleName)
            val filter = reachingOnly(at, null, listedBy(runner, "first", "last"))

            // Surefire discovers it twice, each time as a new tree.
            repeat(2) {
                for (test in listedBy(runner, "first", "last")) {
                    assertTrue(filter.apply(test).excluded(), "$test")
                    test.removeFromHierarchy()
                }
            }
            assertContains(recordOf(filter, at), "excluded\tSKIPPED")
        }
    }

    @Test
    fun `each class under a runner not known to drop one test at a time is judged by its own tests`(@TempDir dir: File) {
        val skipped = listedBy(VintageSuites.OwnFilter::class.java, "first", "last")
        val reached = listedBy(VintageSuites.SpringLike::class.java, "first", "last")
        val all = skipped + reached
        val filter = reachingOnly(dir, reached[1], all)

        assertEquals(listOf(false, false, true, true), all.map { filter.apply(it).included() })
    }

    @Test
    fun `a new, pinned, declared or failed test keeps its class under a runner not known to drop one test at a time`(@TempDir dir: File) {
        val type = VintageSuites.OwnFilter::class.java
        fun first(name: String, tests: List<TestDescriptor>, vararg recorded: String): Pair<Boolean, String?> {
            val at = File(dir, name)
            writeMap(at, record("Alpha", "com.acme.A"), *recorded)
            selectingAgainst(at, "com.acme.A")
            return answer(tests[0])
        }
        fun row(test: TestDescriptor, outcome: String = "SUCCESSFUL") = "$outcome\t1000000\tcom.acme.B\t${test.uniqueId}"
        val whole = true to "CLASS_RUNS_WHOLE"

        val tests = listedBy(type, "first", "last")
        assertEquals(false, first("none", tests, row(tests[0]), row(tests[1])).first)
        assertEquals(whole, first("new", tests, row(tests[0])))
        assertEquals(whole, first("failed", tests, row(tests[0]), row(tests[1], "FAILED")))
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "*.last")
        assertEquals(whole, first("pinned", tests, row(tests[0]), row(tests[1])))
        System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "db/V2.sql")
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("db/**", "*.last"))
        assertEquals(whole, first("declared", tests, row(tests[0]), row(tests[1])))
    }

    @Test
    fun `a vintage test under a runner known to drop one test at a time is left out`(@TempDir dir: File) {
        for (runner in listOf(
            VintageSuites.Parameters::class.java, VintageSuites.DefaultFactory::class.java,
            VintageSuites.Enclosing::class.java, VintageSuites.JUnit4Suite::class.java,
            VintageSuites.Spring::class.java, VintageSuites.PowerMocked::class.java,
            VintageSuites.PowerMockedSpring::class.java,
        )) {
            val tests = listedBy(runner, "first", "reached")
            val filter = reachingOnly(File(dir, runner.simpleName), tests[1], tests)

            assertEquals(listOf(false, true), tests.map { filter.apply(it).included() }, runner.simpleName)
        }
    }

    /** The tree of a vintage runner of [top], a `Suite`, over [members]: the classes, by path below it, whose test `one` each holds. */
    private fun suiteOf(top: Class<*>, vararg members: Pair<String, Class<*>>): Pair<TestDescriptor, List<TestDescriptor>> {
        val engine = Descriptor("[engine:junit-vintage]", test = false)
        val runner = Sourced("[engine:junit-vintage]/[runner:${top.name}]", test = false, ClassSource.from(top))
        engine.addChild(runner)
        return engine to members.map { (path, type) ->
            val id = "${runner.uniqueId}/[test:$path]"
            val member = Sourced(id, test = false, ClassSource.from(type))
            runner.addChild(member)
            Sourced("$id/[test:one(${type.name})]", test = true, MethodSource.from(type.name, "one")).also(member::addChild)
        }
    }

    /** A run whose change reaches only [reached] of [tests]. */
    private fun reachingOnly(dir: File, reached: TestDescriptor?, tests: List<TestDescriptor>): SelectionFilter {
        writeMap(
            dir, record("Alpha", "com.acme.A"),
            *tests.map { "SUCCESSFUL\t1000000\t${if (it === reached) "com.acme.A" else "com.acme.B"}\t${it.uniqueId}" }.toTypedArray(),
        )
        selectingAgainst(dir, "com.acme.A")
        return SelectionFilter(false)
    }

    @Test
    fun `a member no one knows how to filter keeps the other members of its suite`(@TempDir dir: File) {
        val suite = VintageSuites.JUnit4Suite::class.java
        val case = VintageSuites.JUnit4Case::class.java
        val (_, mixed) = suiteOf(suite, "a" to case, "b" to VintageSuites.OwnFilter::class.java)
        val (_, known) = suiteOf(suite, "a" to case, "b" to VintageSuites.Spring::class.java)

        assertEquals(listOf(true, true), mixed.map(reachingOnly(File(dir, "mixed"), mixed[1], mixed)::apply).map { it.included() })
        assertEquals(listOf(true, true), mixed.map(reachingOnly(File(dir, "other"), mixed[0], mixed)::apply).map { it.included() })
        assertEquals(listOf(false, false), mixed.map(reachingOnly(File(dir, "none"), null, mixed)::apply).map { it.included() })
        assertEquals(listOf(false, false), known.map(reachingOnly(File(dir, "known"), null, known)::apply).map { it.included() })
    }

    @Test
    fun `a member whose runner names it its own way is known by its tests' class`(@TempDir dir: File) {
        val own = VintageSuites.OwnFilter::class.java
        val (_, tests) = suiteOf(VintageSuites.JUnit4Suite::class.java, "a" to VintageSuites.JUnit4Case::class.java)
        // No class of its own: vintage finds none by the name the runner gives.
        val member = Descriptor("${tests[0].parent.get().parent.get().uniqueId}/[test:a nice name]", test = false)
        (tests[0].parent.get().parent.get() as AbstractTestDescriptor).addChild(member)
        val hidden = Sourced("${member.uniqueId}/[test:one(${own.name})]", test = true, MethodSource.from(own.name, "one"))
        member.addChild(hidden)

        assertEquals(listOf(true, true), (tests + hidden).map(reachingOnly(dir, hidden, tests + hidden)::apply).map { it.included() })
    }

    @Test
    fun `a suite is judged by the classes it holds, whatever names its tests carry`(@TempDir dir: File) {
        fun keepsAll(suite: Class<*>): Boolean {
            val (_, tests) = suiteOf(suite, "a" to VintageSuites.JUnit4Case::class.java, "b" to VintageSuites.Spring::class.java)
            val filter = reachingOnly(File(dir, suite.simpleName), tests[1], tests)
            return tests.map { filter.apply(it).included() } == listOf(true, true)
        }

        for (unknown in listOf(
            VintageSuites.HoldsUnknown::class.java, VintageSuites.HoldsUnknownBelow::class.java,
            VintageSuites.EnclosesUnknown::class.java, VintageSuites.HoldsInner::class.java,
        )) assertTrue(keepsAll(unknown), unknown.simpleName)
        for (known in listOf(VintageSuites.JUnit4Suite::class.java, VintageSuites.HoldsNested::class.java)) {
            assertFalse(keepsAll(known), known.simpleName)
        }
    }

    @Test
    fun `a vintage test a suite lists twice runs in both places when it runs in one`(@TempDir dir: File) {
        val case = VintageSuites.JUnit4Case::class.java
        val (_, tests) = suiteOf(
            VintageSuites.JUnit4Suite::class.java, "First" to case, "Second" to case, "Third" to VintageSuites.Spring::class.java,
        )
        fun answers(name: String, reached: TestDescriptor?) =
            tests.map(reachingOnly(File(dir, name), reached, tests)::apply).map { it.included() to it.reason.orElse(null) }

        val skipped = false to "not reachable from the change"
        assertEquals(listOf(true to "CLASS_RUNS_WHOLE", true to "REACHES_CHANGE", skipped), answers("second", tests[1]))
        assertEquals(listOf(true to "REACHES_CHANGE", true to "CLASS_RUNS_WHOLE", skipped), answers("first", tests[0]))
        assertEquals(listOf(skipped, skipped, skipped), answers("none", null))
    }

    @Test
    fun `a vintage test equal to one that is pinned by its suite, or listed twice by its runner, is kept`(@TempDir dir: File) {
        val case = VintageSuites.JUnit4Case::class.java
        // Only the second suite carries the annotation the entry names.
        val (_, tests) = suiteOf(VintageSuites.JUnit4Suite::class.java, "First" to case, "Second" to VintageSuites.Ordered::class.java)
        val second = tests[1].parent.get()
        val pinned = Sourced("${second.uniqueId}/[test:one(${case.name})]", test = true, MethodSource.from(case.name, "one"))
        second.addChild(pinned)
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "@org.junit.FixMethodOrder")
        assertEquals(true to "CLASS_RUNS_WHOLE", reachingOnly(File(dir, "pinned"), null, tests + pinned).apply(tests[0]).let { it.included() to it.reason.orElse(null) })
        System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)

        val runner = Sourced("[engine:junit-vintage]/[runner:${case.name}]", test = false, ClassSource.from(case))
        val twice = List(2) { index ->
            Sourced("${runner.uniqueId}/[test:one(${case.name})%5B$index%5D]", test = true, MethodSource.from(case.name, "one"))
                .also(runner::addChild)
        }
        assertEquals(listOf(true, true), twice.map(reachingOnly(File(dir, "twice"), twice[1], twice)::apply).map { it.included() })
    }

    @Test
    fun `a complement run runs a vintage test again when an equal one did not run`(@TempDir dir: File) {
        val case = VintageSuites.JUnit4Case::class.java
        val (_, tests) = suiteOf(VintageSuites.JUnit4Suite::class.java, "First" to case, "Second" to case)
        fun answers(vararg ran: TestDescriptor): List<Boolean> {
            complementing(dir, *ran.map { it.uniqueId.toString() }.toTypedArray())
            val filter = SelectionFilter(false)
            return tests.map { filter.apply(it).included() }
        }

        assertEquals(listOf(true, true), answers(tests[0]))
        assertEquals(listOf(false, false), answers(*tests.toTypedArray()))

        // A retry asks for both, as nothing tells them apart, and one was the one that failed.
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        failedEarlier(dir, tests[0].uniqueId.toString())
        assertEquals(listOf(true, true), answers(*tests.toTypedArray()))
    }

    /** The decision record [filter] would write. */
    private fun recordOf(filter: SelectionFilter, dir: File): String {
        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
            .get(filter) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun
        val out = File(dir, "record").apply { mkdirs() }
        run.decisions().writeTo(out)
        return File(out, AgentContract.DECISIONS_FILE).readText()
    }

    @Test
    fun `an observing run records a vintage test its JUnit 3 suite runs whole as such`(@TempDir dir: File) {
        val case = VintageSuites.Case::class.java
        val leaf = underRunner(dir, VintageSuites.Nested::class.java, case, "Top", "Sub", case.name)
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(leaf).included())
        assertContains(recordOf(filter, dir), "${leaf.uniqueId}\tincluded\tCLASS_RUNS_WHOLE")
    }

    @Test
    fun `a complement run runs a vintage test its JUnit 3 suite runs whole though the record lists it`(@TempDir dir: File) {
        val case = VintageSuites.Case::class.java
        val leaf = underRunner(dir, VintageSuites.Nested::class.java, case, "Top", "Sub", case.name)
        complementing(dir, leaf.uniqueId.toString())
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(leaf).included())
        assertContains(recordOf(filter, dir), "${leaf.uniqueId}\tincluded\tNOT_ALREADY_RAN")
    }

    @Test
    fun `the console tally counts each test once, a test its runner runs whole under its own key`(@TempDir dir: File) {
        val case = VintageSuites.Case::class.java
        val leaf = underRunner(dir, VintageSuites.Nested::class.java, case, "Top", "Sub", case.name)
        val filter = SelectionFilter(false)
        filter.apply(leaf)
        filter.apply(Descriptor(testId("Alpha"), test = true))
        filter.apply(Descriptor(testId("Beta"), test = true))
        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }.get(filter)
        val line = run.javaClass.getDeclaredMethod("tallyLine").apply { isAccessible = true }.invoke(run) as String

        assertTrue(line.startsWith("[yoriwake] of 3 tests discovered:"), line)
        assertContains(line, " ${AgentContract.RULE_CLASS_RUNS_WHOLE}=1")
        assertEquals(3, Regex("=(\\d+)").findAll(line).sumOf { it.groupValues[1].toInt() }, line)
    }

    /** A vintage runner whose removal does [removal]: vintage's own always lets it go. */
    private class Stuck(id: String, private val source: TestSource, private val removal: () -> Unit) :
        AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() = TestDescriptor.Type.CONTAINER
        override fun getSource(): Optional<TestSource> = Optional.of(source)
        override fun removeFromHierarchy() = removal()
    }

    /**
     * The tree of a vintage runner of [top], a JUnit 3 suite, over [tests], each a class and a method
     * below the sub-suite `Sub`; below [prefix], a Platform `@Suite`'s id. Its engine is the parent.
     */
    private fun suiteTree(
        vararg tests: Pair<Class<*>, String>, top: Class<*> = VintageSuites.Nested::class.java, prefix: String = "",
        removal: (() -> Unit)? = null,
    ): TestDescriptor {
        val engine = Descriptor("$prefix[engine:junit-vintage]", test = false)
        val id = "${engine.uniqueId}/[runner:${top.name}]"
        val runner = removal?.let { Stuck(id, ClassSource.from(top), it) } ?: Sourced(id, test = false, ClassSource.from(top))
        engine.addChild(runner)
        val sub = Descriptor("$id/[test:Sub]", test = false).also(runner::addChild)
        for ((type, method) in tests) {
            sub.addChild(Sourced("${sub.uniqueId}/[test:$method(${type.name})]", test = true, MethodSource.from(type.name, method)))
        }
        return runner
    }

    /**
     * Asks the filter of each descriptor below and including [runner], as the launcher does: it ignores
     * the exclusion of one that still has children, and vintage drops none of the suite's tests.
     */
    private fun SelectionFilter.visit(runner: TestDescriptor): Map<String, Pair<Boolean, String?>> {
        val answers = LinkedHashMap<String, Pair<Boolean, String?>>()
        runner.accept { at -> answers[at.uniqueId.toString()] = apply(at).let { it.included() to it.reason.orElse(null) } }
        return answers
    }

    private val case = VintageSuites.Case::class.java
    private val twoTests = arrayOf<Pair<Class<*>, String>>(case to "testOne", case to "testTwo")

    /** Whether a run that leaves out [asked] notes that the build, with [own] as its filters, runs one of them. */
    private fun notesABuiltTest(
        dir: File, asked: TestDescriptor, tests: List<TestDescriptor>, vararg own: PostDiscoveryFilter, known: Boolean = true,
    ): Boolean {
        val filter = reachingOnly(dir, null, tests)
        val request = LauncherDiscoveryRequestBuilder.request().filters(*own).build()
        if (known) RequestFilters().launcherDiscoveryStarted(request)
        try {
            filter.visit(asked)
        } finally {
            if (known) RequestFilters().launcherDiscoveryFinished(request)
        }
        return "#!${AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE}\t1" in recordOf(filter, dir).lines()
    }

    @Test
    fun `a test left out counts for the build only when each of the build's own filters keeps it`(@TempDir dir: File) {
        val test = Descriptor(testId("Beta"), test = true).also(Descriptor("[engine:junit-jupiter]", test = false)::addChild)
        val keeps = PostDiscoveryFilter { FilterResult.included("") }
        val excludes = PostDiscoveryFilter { FilterResult.excluded("") }
        val fails = PostDiscoveryFilter { throw NoClassDefFoundError("cannot judge") }
        fun noted(name: String, vararg own: PostDiscoveryFilter, known: Boolean = true) =
            notesABuiltTest(File(dir, name), test, listOf(test), *own, known = known)

        assertTrue(noted("none"))
        assertTrue(noted("keeps", keeps))
        assertFalse(noted("excludes", keeps, excludes))
        assertFalse(noted("fails", fails))
        assertFalse(noted("unknown", known = false))
    }

    @Test
    fun `a test with children found is not left out of the build by its own answer`(@TempDir dir: File) {
        val parent = Descriptor(testId("Beta"), test = true).also(Descriptor("[engine:junit-jupiter]", test = false)::addChild)
        val child = Descriptor("${testId("Beta")}/[iteration:1]", test = true).also(parent::addChild)
        val childless = PostDiscoveryFilter { FilterResult.includedIf(it.children.isNotEmpty()) }

        assertFalse(notesABuiltTest(dir, parent, listOf(parent, child), childless))
    }

    @Test
    fun `an engine that found no test is not a test left out of the build`(@TempDir dir: File) {
        val engine = Descriptor("[engine:archunit]", test = false)

        assertFalse(notesABuiltTest(dir, engine, listOf(engine)))
        assertContains(recordOf(reachingOnly(dir, null, listOf(engine)).also { it.visit(engine) }, dir), "[engine:archunit]\texcluded")
    }

    /** Takes the tests out of their sub-suite: the runner drops such a test when the build excludes it. */
    private fun flatten(runner: TestDescriptor) {
        val sub = runner.children.single()
        runner.removeChild(sub)
        sub.children.toList().forEach(runner::addChild)
    }

    @Test
    fun `a JUnit 3 suite left out counts for the build unless the build excludes every test in it`(@TempDir dir: File) {
        fun noted(name: String, vararg excluded: String, flat: Boolean = true): Boolean {
            val runner = suiteTree(*twoTests)
            if (flat) flatten(runner)
            val own = PostDiscoveryFilter { test -> FilterResult.includedIf(excluded.none { it in "${test.uniqueId}" }) }
            return notesABuiltTest(File(dir, name), runner, leavesOf(runner), own)
        }

        assertTrue(noted("one", "testOne"))
        assertFalse(noted("both", "testOne", "testTwo"))
        assertTrue(noted("sub", "testOne", "testTwo", flat = false))
    }

    class ExcludesOne : PostDiscoveryFilter {
        override fun apply(test: TestDescriptor): FilterResult = FilterResult.includedIf("testOne" !in "${test.uniqueId}")
    }

    class ExcludesAll : PostDiscoveryFilter {
        override fun apply(test: TestDescriptor): FilterResult = FilterResult.excluded("")
    }

    /** Excludes the first test each instance is asked about. */
    class ExcludesFirst : PostDiscoveryFilter {
        private var mine = 0

        init {
            made++
        }

        override fun apply(test: TestDescriptor): FilterResult {
            asked++
            return FilterResult.includedIf(mine++ > 0)
        }

        companion object {
            var made = 0
            var asked = 0
        }
    }

    class CannotBeMade : PostDiscoveryFilter {
        init {
            error("cannot be made")
        }

        override fun apply(test: TestDescriptor): FilterResult = FilterResult.included("")
    }

    /** Runs [block] where the launcher would find [registered] beside yoriwake's own filter, which the agent's resources register. */
    private fun <T> withRegistered(dir: File, vararg registered: Class<*>, block: () -> T): T {
        val services = File(dir, "META-INF/services").apply { mkdirs() }
        File(services, PostDiscoveryFilter::class.java.name).writeText(registered.joinToString("\n") { it.name })
        val thread = Thread.currentThread()
        val before = thread.contextClassLoader
        return URLClassLoader(arrayOf(dir.toURI().toURL()), before).use { loader ->
            thread.contextClassLoader = loader
            try {
                block()
            } finally {
                thread.contextClassLoader = before
            }
        }
    }

    @Test
    fun `a JUnit 3 suite left out counts for the build unless a filter a library registered excludes every test in it`(@TempDir dir: File) {
        fun noted(name: String, vararg registered: Class<*>): Boolean {
            val runner = suiteTree(*twoTests).also { flatten(it) }
            return withRegistered(File(dir, "$name-registered"), *registered) {
                notesABuiltTest(File(dir, name), runner, leavesOf(runner))
            }
        }

        assertTrue(noted("none"))
        assertTrue(noted("one", ExcludesOne::class.java))
        assertFalse(noted("all", ExcludesOne::class.java, ExcludesAll::class.java))
        assertFalse(noted("broken", CannotBeMade::class.java))
        // Yoriwake's own is registered here too, by the agent's resources.
        val asked = withRegistered(File(dir, "registered"), ExcludesOne::class.java) { RequestFilters.registered() }
        assertEquals(listOf<Class<*>>(ExcludesOne::class.java), asked.map { it.javaClass })
    }

    @Test
    fun `a retry's filter and a library's together can leave a JUnit 3 suite no test, with and without class granularity`(@TempDir dir: File) {
        fun noted(name: String, retried: String): Boolean {
            val runner = suiteTree(*twoTests).also { flatten(it) }
            val retry = PostDiscoveryFilter { test -> FilterResult.includedIf(retried in "${test.uniqueId}") }
            return withRegistered(File(dir, "$name-registered"), ExcludesOne::class.java) {
                notesABuiltTest(File(dir, name), runner, leavesOf(runner), retry)
            }
        }

        for (whole in listOf(false, true)) {
            if (whole) System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
            // The library's filter leaves testOne out, the retry's testTwo.
            assertFalse(noted("one-$whole", "testOne"), "class granularity $whole")
            assertTrue(noted("two-$whole", "testTwo"), "class granularity $whole")
        }
    }

    @Test
    fun `a library's filter is made once, and asked nothing by an observing run or once a test counted`(@TempDir dir: File) {
        fun asked(name: String, observing: Boolean): Pair<Int, Int> {
            ExcludesFirst.made = 0
            ExcludesFirst.asked = 0
            val runners = List(3) { suiteTree(case to "test$it").also(::flatten) }
            val filter = reachingOnly(File(dir, name), null, runners.flatMap(::leavesOf))
            val request = LauncherDiscoveryRequestBuilder.request().build()
            if (observing) System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")
            RequestFilters().launcherDiscoveryStarted(request)
            try {
                withRegistered(File(dir, "$name-registered"), ExcludesFirst::class.java) { runners.forEach { filter.apply(it) } }
            } finally {
                RequestFilters().launcherDiscoveryFinished(request)
                System.clearProperty(AgentContract.OBSERVE_PROPERTY)
            }
            return ExcludesFirst.made to ExcludesFirst.asked
        }

        // The first suite's only test is excluded, the second's counts, the third's is not asked about.
        assertEquals(1 to 2, asked("selecting", observing = false))
        assertEquals(0 to 0, asked("observing", observing = true))
    }

    @Test
    fun `a JUnit 3 suite none of whose tests runs is left out whole, each test recorded once`(@TempDir dir: File) {
        val tests = leavesOf(suiteTree(*twoTests))
        val filter = reachingOnly(dir, null, tests)

        // Surefire discovers it twice, each time as a new tree.
        repeat(2) {
            val runner = suiteTree(*twoTests)
            val engine = runner.parent.get()

            assertEquals(mapOf(runner.uniqueId.toString() to (false to "not reachable from the change")), filter.visit(runner))
            assertEquals(emptySet(), engine.children)
        }

        for (test in tests.map { it.uniqueId.toString() }) assertEquals(listOf("$test\texcluded\tSKIPPED"), rowsOf(filter, dir, test))
        assertEquals("[yoriwake] of 2 tests discovered: skipped=2", tallyOf(filter))
    }

    /** Excludes the tests whose ids hold one of [names]; finds a test by the class above it, as a tag on that class does. */
    private fun excluding(vararg names: String) = PostDiscoveryFilter { test ->
        FilterResult.includedIf(!test.parent.flatMap { it.parent }.isPresent || names.none { "[test:$it(" in "${test.uniqueId}" })
    }

    private fun namesOf(ids: List<String>): List<String> = ids.map { it.substringAfterLast("[test:").substringBefore('(') }

    /** The ids of the tests a launcher runs of [type] under the build's [own] filter, [selection] asked first when given. */
    private fun ranOf(type: Class<*>, own: PostDiscoveryFilter, selection: SelectionFilter? = null): List<String> {
        val ran = mutableListOf<String>()
        val request = LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(type)).filters(own).build()
        val config = LauncherConfig.builder().apply { selection?.let { addPostDiscoveryFilters(it) } }.build()
        LauncherFactory.create(config).execute(request, object : TestExecutionListener {
            override fun executionStarted(test: TestIdentifier) {
                if (test.isTest) ran += test.uniqueId
            }
        })
        return ran.sorted()
    }

    /** Runs [body] in a test JVM whose native test image, when one [isMade], is listed in [ids]. */
    private fun <T> listingIn(ids: File, isMade: Boolean = true, body: () -> T): T {
        val keys = listOf(NativeTestIds.LISTENER_ENABLED, NativeTestIds.LISTENER_DIR)
        val before = keys.associateWith(System::getProperty)
        System.setProperty(AgentContract.NATIVE_TEST_IDS_PROPERTY, "$isMade")
        System.setProperty(NativeTestIds.LISTENER_ENABLED, "true")
        System.setProperty(NativeTestIds.LISTENER_DIR, ids.path)
        try {
            return body()
        } finally {
            before.forEach { (key, value) -> if (value == null) System.clearProperty(key) else System.setProperty(key, value) }
        }
    }

    private fun listedIn(ids: File): List<String> = ids.listFiles().orEmpty().flatMap(File::readLines).sorted()

    /** A filter that reaches none of [tests], given by id. */
    private fun reachingNone(dir: File, tests: List<String>): SelectionFilter {
        writeMap(dir, record("Alpha", "com.acme.A"), *tests.map { "SUCCESSFUL\t1000000\tcom.acme.B\t$it" }.toTypedArray())
        selectingAgainst(dir, "com.acme.A")
        return SelectionFilter(false)
    }

    @Test
    fun `the tests of a JUnit 3 suite left out are listed for the native test image, one the build excludes only if the suite runs it`(
        @TempDir dir: File,
    ) {
        val member = arrayOf("testOne", "testTwo")
        val filters = listOf(emptyArray(), arrayOf("testOne"), member, member + "testThree")
        val shapes = listOf(
            VintageSuites.Flat::class.java, VintageSuites.InSub::class.java, VintageSuites.Wrapped::class.java,
            VintageSuites.WrappedInSub::class.java, VintageSuites.WrapsItselfInSuite::class.java,
        )
        val listed = shapes.associateWith { shape ->
            val tests = ranOf(shape, excluding())
            filters.mapIndexed { index, excluded ->
                val own = excluding(*excluded)
                val at = File(dir, "${shape.simpleName}-$index")
                val ids = File(at, "ids")
                listingIn(ids) {
                    val filter = reachingNone(at, tests)
                    assertEquals(emptyList(), ranOf(shape, own, filter))
                    recordOf(filter, at)
                }
                assertEquals(ranOf(shape, own), listedIn(ids), "$shape without ${excluded.toList()}")
                namesOf(listedIn(ids)).sorted()
            }
        }

        val two = listOf("testOne", "testTwo")
        val all = listOf("testOne", "testThree", "testTwo")
        // Vintage drops a test of the suite itself, none of a sub-suite or under a TestSetup, and a
        // suite whose every test is excluded.
        assertEquals(listOf(two, listOf("testTwo"), emptyList(), emptyList()), listed[VintageSuites.Flat::class.java])
        assertEquals(listOf(two, two, two, two), listed[VintageSuites.InSub::class.java])
        assertEquals(listOf(two, two, emptyList(), emptyList()), listed[VintageSuites.Wrapped::class.java])
        assertEquals(listOf(two, two, two, two), listed[VintageSuites.WrappedInSub::class.java])
        assertEquals(listOf(all, all, all, two), listed[VintageSuites.WrapsItselfInSuite::class.java])
    }

    @Test
    fun `a test the build keeps is listed for the native test image though its unnamed JUnit 3 suite is renamed`(@TempDir dir: File) {
        val shape = VintageSuites.NoNameInSuite::class.java
        val tests = ranOf(shape, excluding())
        val ids = File(dir, "ids")
        listingIn(ids) {
            val filter = reachingNone(dir, tests)
            assertEquals(emptyList(), ranOf(shape, excluding("testOne"), filter))
            recordOf(filter, dir)
        }

        assertEquals(listOf("testThree", "testTwo"), namesOf(listedIn(ids)).sorted())
    }

    @Test
    fun `every test of a JUnit 3 suite left out is listed for the native test image when vintage cannot tell`(@TempDir dir: File) {
        val stuck = object : AbstractTestDescriptor(UniqueId.parse("[engine:e]/[test:testOne(X)]"), "testOne") {
            override fun getType() = TestDescriptor.Type.TEST
            override fun removeFromHierarchy() = error("boom")
        }
        val runner = suiteTree(*twoTests)
        runner.addChild(stuck)
        val tests = leavesOf(runner)
        val request = LauncherDiscoveryRequestBuilder.request().filters(excluding("testOne", "testTwo")).build()
        RequestFilters().launcherDiscoveryStarted(request)
        try {
            assertEquals(tests, VintageRunners.runWithoutSelection(runner, tests))
        } finally {
            RequestFilters().launcherDiscoveryFinished(request)
        }
    }

    @Test
    fun `only a selecting run that makes the native test image takes a JUnit 3 suite's excluded tests off the tree`(@TempDir dir: File) {
        val shape = VintageSuites.WrapsItselfInSuite::class.java
        val own = excluding("testThree")

        /** The tests left below the suite's runner once the filter is asked of it, and what is listed. */
        fun left(name: String, image: Boolean, observing: Boolean): Pair<List<String>, List<String>> {
            val at = File(dir, name)
            val request = LauncherDiscoveryRequestBuilder.request().selectors(DiscoverySelectors.selectClass(shape)).filters(own).build()
            // Kept by the test: a runner left out may no longer hold them.
            val runner = VintageTestEngine().discover(request, UniqueId.forEngine("junit-vintage")).children.single()
            val tests = leavesOf(runner)
            System.setProperty(AgentContract.OBSERVE_PROPERTY, "$observing")
            return listingIn(File(at, "ids"), image) {
                val filter = reachingNone(at, tests.map { "${it.uniqueId}" })
                RequestFilters().launcherDiscoveryStarted(request)
                try {
                    assertEquals(observing, filter.apply(runner).included())
                } finally {
                    RequestFilters().launcherDiscoveryFinished(request)
                }
                recordOf(filter, at)
                assertEquals(observing, runner.parent.isPresent)
                namesOf(tests.filter { it.parent.isPresent }.map { "${it.uniqueId}" }).sorted() to namesOf(listedIn(File(at, "ids"))).sorted()
            }
        }
        val all = listOf("testOne", "testThree", "testTwo")

        assertEquals(listOf("testOne", "testTwo") to listOf("testOne", "testTwo"), left("image", image = true, observing = false))
        assertEquals(all to emptyList(), left("no-image", image = false, observing = false))
        assertEquals(all to emptyList(), left("observing", image = true, observing = true))
    }

    private fun leavesOf(at: TestDescriptor): List<TestDescriptor> = at.descendants.filter(TestDescriptor::isTest)

    @Test
    fun `a JUnit 3 suite with a reached, new or failed test runs whole`(@TempDir dir: File) {
        val whole = true to "CLASS_RUNS_WHOLE"
        fun answers(name: String, reached: Int?, vararg recorded: String): List<Pair<Boolean, String?>> {
            val runner = suiteTree(*twoTests)
            val tests = leavesOf(runner)
            val filter = reachingOnly(File(dir, name), reached?.let(tests::get), tests)
            if (recorded.isNotEmpty()) writeMap(File(dir, name), record("Alpha", "com.acme.A"), *recorded)
            val answers = filter.visit(runner)
            assertTrue(runner.parent.isPresent, name)
            return tests.map { answers.getValue(it.uniqueId.toString()) }
        }
        val ids = leavesOf(suiteTree(*twoTests)).map { it.uniqueId }

        assertEquals(listOf(true to "REACHES_CHANGE", whole), answers("first", 0))
        assertEquals(listOf(whole, true to "REACHES_CHANGE"), answers("last", 1))
        val one = "SUCCESSFUL\t1000000\tcom.acme.B\t${ids[0]}"
        assertEquals(listOf(whole, true to "NOT_IN_MAP"), answers("new", null, one))
        assertEquals(
            listOf(whole, true to "NOT_KNOWN_TO_PASS"),
            answers("failed", null, one, "FAILED\t1000000\tcom.acme.B\t${ids[1]}"),
        )
        // One it reported while running is listed nowhere: only the suite can run it.
        assertEquals(
            listOf(whole, whole),
            answers("grown", null, one, one.replace("testOne", "testTwo"), one.replace("[test:testOne", "[dynamic:grown")),
        )
    }

    @Test
    fun `a vintage class that lists a reached test only when discovered again runs whole then`(@TempDir dir: File) {
        val three = twoTests + (case to "testThree")
        val tests = leavesOf(suiteTree(*three))
        val filter = reachingOnly(File(dir, "suite"), tests[2], tests)
        assertTrue(filter.visit(suiteTree(*twoTests)).values.none { it.first })
        val again = suiteTree(*three)
        val answers = filter.visit(again)
        assertTrue(again.parent.isPresent)
        assertEquals(List(3) { true }, leavesOf(again).map { answers.getValue(it.uniqueId.toString()).first })

        val own = VintageSuites.OwnFilter::class.java
        val listed = listedBy(own, "first", "second", "reached")
        val other = reachingOnly(File(dir, "runner"), listed[2], listed)
        assertEquals(listOf(false, false), listedBy(own, "first", "second").map { other.apply(it).included() })
        assertEquals(listOf(true, true, true), listed.map { other.apply(it).included() })
    }

    @Test
    fun `a pin or a declared dependency on one test or on the class keeps a JUnit 3 suite`(@TempDir dir: File) {
        val suite = VintageSuites.Nested::class.java.name
        fun answers(name: String): Set<Pair<Boolean, String?>> {
            val runner = suiteTree(*twoTests)
            val tests = leavesOf(runner)
            val answers = reachingOnly(File(dir, name), null, tests).visit(runner)
            assertTrue(runner.parent.isPresent, name)
            return tests.map { answers.getValue(it.uniqueId.toString()) }.toSet()
        }
        val pinned = true to "always-run by configuration"
        val declared = true to "the build declares it depends on a changed path"

        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "*.testTwo")
        assertEquals(setOf(true to "CLASS_RUNS_WHOLE", pinned), answers("test"))
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, suite)
        assertEquals(setOf(pinned), answers("class"))
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, suite.replace('$', '.'))
        assertEquals(setOf(pinned), answers("source name"))
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "@org.junit.FixMethodOrder")
        val annotated = suiteTree(*twoTests, top = VintageSuites.OrderedSuite::class.java)
        assertEquals(true, reachingOnly(File(dir, "annotation"), null, leavesOf(annotated)).visit(annotated).values.all { it.first })
        System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "db/V2.sql")
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("db/**", "*.testTwo"))
        assertEquals(setOf(true to "CLASS_RUNS_WHOLE", declared), answers("declared test"))
        System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("db/**", suite))
        assertEquals(setOf(declared), answers("declared class"))
    }

    @Test
    fun `a JUnit 3 suite holding a test an assumption may have aborted runs whole`(@TempDir dir: File) {
        val junit4 = VintageSuites.JUnit4Case::class.java
        val unfiltered = VintageSuites.NotFilterable::class.java
        for ((index, held) in listOf(
            VintageSuites.Adapter::class.java to arrayOf(junit4 to "one"),
            VintageSuites.AdapterInSuite::class.java to arrayOf(case to "testOne", junit4 to "one"),
            VintageSuites.Nested::class.java to arrayOf(case to "testOne", VintageSuites.AdaptedCase::class.java to "testOne"),
            VintageSuites.Nested::class.java to arrayOf(case to "testOne", VintageSuites.MarkedCase::class.java to "testOne"),
            VintageSuites.Nested::class.java to arrayOf(case to "testOne", String::class.java to "unknown"),
            unfiltered to arrayOf(unfiltered to "one"),
            unfiltered to arrayOf(case to "testOne"),
            VintageSuites.OwnRunnerSuite::class.java to arrayOf(case to "testOne"),
        ).withIndex()) {
            val runner = suiteTree(*held.second, top = held.first)
            val answers = reachingOnly(File(dir, "$index"), null, leavesOf(runner)).visit(runner)

            assertTrue(runner.parent.isPresent, "$index")
            assertEquals(List(held.second.size) { true to "CLASS_RUNS_WHOLE" }, leavesOf(runner).map { answers.getValue(it.uniqueId.toString()) }, "$index")
        }
    }

    @Test
    fun `a class a JUnit 3 suite adapts as a member of a Suite is kept, a plain member is not`(@TempDir dir: File) {
        val junit4 = VintageSuites.JUnit4Case::class.java
        val (_, adapted) = suiteOf(VintageSuites.AdapterMember::class.java, "Adapted" to junit4, "Case" to case)
        val (_, plain) = suiteOf(VintageSuites.JUnit4Suite::class.java, "Plain" to junit4)

        assertEquals(listOf(true, false), adapted.map(reachingOnly(File(dir, "adapted"), null, adapted)::apply).map { it.included() })
        assertEquals(listOf(false), plain.map(reachingOnly(File(dir, "plain"), null, plain)::apply).map { it.included() })
    }

    /**
     * Run by the real engine: it names a member after the `TestSuite` its `suite()` returns, so by the
     * one class in it, a name of its own or none, and never by the class that is pinned.
     */
    @Test
    fun `a pin or a declared dependency on a JUnit 3 suite keeps the Suite it is a member of`(@TempDir dir: File) {
        for ((shape, member) in listOf<Pair<Class<*>, Class<*>>>(
            VintageSuites.FlatInSuite::class.java to VintageSuites.Flat::class.java,
            VintageSuites.NestedAndPlain::class.java to VintageSuites.Nested::class.java,
            VintageSuites.NoNameInSuite::class.java to VintageSuites.NoName::class.java,
            VintageSuites.WrapsItselfInSuite::class.java to VintageSuites.WrapsItself::class.java,
        )) {
            System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
            System.clearProperty(AgentContract.CHANGED_PATHS_PROPERTY)
            System.clearProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY)
            val all = ranOf(shape, excluding())
            fun ran(name: String) = ranOf(shape, excluding(), reachingNone(File(dir, "${shape.simpleName}-$name"), all))
            assertTrue(all.size > 1, "$shape")
            assertEquals(emptyList(), ran("none"), "$shape")

            System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "com.acme.Elsewhere")
            assertEquals(emptyList(), ran("elsewhere"), "$shape")
            for ((which, pin) in listOf(member.name, member.name.replace('$', '.')).withIndex()) {
                System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, pin)
                assertEquals(all, ran("pinned-$which"), "$shape pinned as $pin")
            }
            System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)
            System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "db/V2.sql")
            for ((which, name) in listOf(member.name, member.name.replace('$', '.')).withIndex()) {
                System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("db/**", name))
                assertEquals(all, ran("declared-$which"), "$shape declared as $name")
            }
            System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("web/**", member.name))
            assertEquals(emptyList(), ran("declared elsewhere"), "$shape")
        }
    }

    @Test
    fun `an annotation on a JUnit 3 suite pins the Suite it is a member of`(@TempDir dir: File) {
        val shape = VintageSuites.AnnotatedInSuite::class.java
        val all = ranOf(shape, excluding())
        assertEquals(2, all.size)

        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "@org.junit.Ignore")
        assertEquals(emptyList(), ranOf(shape, excluding(), reachingNone(File(dir, "another"), all)))
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "@org.junit.FixMethodOrder")
        assertEquals(all, ranOf(shape, excluding(), reachingNone(File(dir, "pinned"), all)))
    }

    /** A `Suite` of a JUnit 3 suite and a plain JUnit 4 class, one test each; the runner and the two tests. */
    private fun mixedSuite(): Pair<TestDescriptor, List<TestDescriptor>> {
        val (engine, tests) = suiteOf(
            VintageSuites.NestedAndPlain::class.java, "Nested" to VintageSuites.Nested::class.java, "Plain" to VintageSuites.JUnit4Case::class.java,
        )
        val member = tests[0].parent.get()
        val held = Sourced("${member.uniqueId}/[test:testOne(${case.name})]", test = true, MethodSource.from(case.name, "testOne"))
        member.removeChild(tests[0])
        (member as AbstractTestDescriptor).addChild(held)
        return engine.children.single() to listOf(held, tests[1])
    }

    @Test
    fun `a Suite holding a JUnit 3 suite goes whole, or keeps it and still leaves out its plain members' tests`(@TempDir dir: File) {
        val (whole, all) = mixedSuite()
        reachingOnly(File(dir, "none"), null, all).visit(whole)
        assertFalse(whole.parent.isPresent)

        val (kept, tests) = mixedSuite()
        val answers = reachingOnly(File(dir, "one"), tests[0], tests).visit(kept)
        assertEquals(listOf(true to "REACHES_CHANGE", false to "not reachable from the change"), tests.map { answers.getValue(it.uniqueId.toString()) })

        val (other, others) = mixedSuite()
        val opposite = reachingOnly(File(dir, "other"), others[1], others).visit(other)
        assertEquals(listOf(true to "CLASS_RUNS_WHOLE", true to "REACHES_CHANGE"), others.map { opposite.getValue(it.uniqueId.toString()) })
    }

    @Test
    fun `a JUnit 3 suite left out takes the Platform Suite it leaves empty`(@TempDir dir: File) {
        fun visited(name: String, vararg beside: String): TestDescriptor {
            val suite = Registering(platformSuite)
            Descriptor("[engine:junit-platform-suite]", test = false).addChild(suite)
            val runner = suiteTree(*twoTests, prefix = "$platformSuite/")
            suite.addChild(runner.parent.get())
            beside.forEach { suite.addChild(Descriptor(it, test = true)) }
            val filter = reachingOnly(File(dir, name), null, leavesOf(runner))
            assertTrue(filter.apply(runner).excluded())
            return suite
        }

        assertFalse(visited("alone").parent.isPresent)
        assertTrue(visited("beside", "$platformSuite/[method:kept()]").parent.isPresent)
    }

    @Test
    fun `an observing run keeps a JUnit 3 suite and records what a selecting run would leave out`(@TempDir dir: File) {
        val runner = suiteTree(*twoTests)
        val tests = leavesOf(runner)
        reachingOnly(dir, null, tests)
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")
        val filter = SelectionFilter(false)

        assertTrue(filter.visit(runner).values.all { it.first })

        assertTrue(runner.parent.isPresent)
        for (test in tests.map { it.uniqueId.toString() }) {
            assertEquals(listOf("#?$test\texcluded\tSKIPPED"), rowsOf(filter, dir, "#?$test"))
        }
        assertEquals("[yoriwake] of 2 tests discovered: skipped=2", tallyOf(filter))
    }

    @Test
    fun `optimistic mode leaves out a JUnit 3 suite, a test it waives a rule for recorded so`(@TempDir dir: File) {
        val runner = suiteTree(*twoTests)
        val (first, second) = leavesOf(runner)
        reachingOnly(dir, null, listOf(first, second))
        // The second ran after the changed class was first loaded in its JVM.
        val alpha = testId("Alpha")
        File(dir, AgentContract.POSITIONS_FILE).writeText("k\t1\t${first.uniqueId}\nj\t1\t$alpha\nj\t2\t${second.uniqueId}\n")
        File(dir, AgentContract.FIRST_TOUCH_FILE).writeText("j\t1\tcom.acme.A\n")
        System.setProperty(AgentContract.MODE_PROPERTY, "optimistic")
        val filter = SelectionFilter(false)

        filter.visit(runner)

        assertFalse(runner.parent.isPresent)
        assertEquals(listOf("${first.uniqueId}\texcluded\tSKIPPED"), rowsOf(filter, dir, "${first.uniqueId}"))
        assertEquals(listOf("${second.uniqueId}\texcluded\tLOOSENED"), rowsOf(filter, dir, "${second.uniqueId}"))
    }

    @Test
    fun `a JUnit 3 suite that cannot be removed runs, and is recorded so`(@TempDir dir: File) {
        for ((index, removal) in listOf<() -> Unit>({ throw IllegalStateException("boom") }, {}).withIndex()) {
            val runner = suiteTree(*twoTests, removal = removal)
            val filter = reachingOnly(File(dir, "$index"), null, leavesOf(runner))

            assertTrue(filter.visit(runner).values.all { it.first })
            for (test in leavesOf(runner)) {
                assertEquals(listOf("${test.uniqueId}\tincluded\tCLASS_RUNS_WHOLE"), rowsOf(filter, File(dir, "$index"), "${test.uniqueId}"))
            }
        }
    }

    @Test
    fun `a full run runs a JUnit 3 suite none of whose tests is reached`(@TempDir dir: File) {
        val runner = suiteTree(*twoTests)
        reachingOnly(dir, null, leavesOf(runner))
        System.setProperty(AgentContract.UNMAPPABLE_PATHS_PROPERTY, "build.gradle.kts")

        assertTrue(SelectionFilter(false).visit(runner).values.all { it.first })
        assertTrue(runner.parent.isPresent)
    }

    @Test
    fun `a complement run runs a JUnit 3 suite the selecting run left out`(@TempDir dir: File) {
        complementing(dir)
        val runner = suiteTree(*twoTests)

        assertTrue(SelectionFilter(false).visit(runner).values.all { it.first })
        assertTrue(runner.parent.isPresent)
    }

    private val hiddenIn = "[engine:junit-platform-suite]/[suite:com.acme.S]/[engine:junit-jupiter]"

    /** What a run whose change reaches [reached] answers for a class template [id] whose test `a` the map holds. */
    private fun template(dir: File, id: String, reached: String = "com.acme.Z"): Pair<Boolean, String?> {
        writeMap(
            dir, "SUCCESSFUL\t1000000\tcom.acme.B\t$id/[class-template-invocation:#1]/[method:a()]",
            record("Alpha", "com.acme.Z"),
        )
        selectingAgainst(dir, reached)
        return answer(Sourced(id, test = false, ClassSource.from("com.acme.One")))
    }

    @Test
    fun `a class template whose tests a Platform Suite hides is kept`(@TempDir dir: File) {
        // One of them may be pinned or declare a changed path, and only the class can be seen.
        val whole = true to "CLASS_RUNS_WHOLE"
        assertEquals(whole, template(File(dir, "class"), "$hiddenIn/[class-template:com.acme.One]"))
        assertEquals(
            whole, template(File(dir, "nested"), "$hiddenIn/[class:com.acme.Two]/[nested-class-template:One]"),
        )
        assertEquals(
            whole,
            template(File(dir, "inherited"), "$hiddenIn/[class:com.acme.Two]/[fq-nested-class-template:com.acme.Base\$One]"),
        )
    }

    @Test
    fun `a class template a Platform Suite holds keeps the reason it is selected for`(@TempDir dir: File) {
        val id = "$hiddenIn/[class-template:com.acme.One]"

        assertEquals(true to "REACHES_CHANGE", template(File(dir, "reached"), id, reached = "com.acme.B"))
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "com.acme.One")
        assertEquals(true to "always-run by configuration", template(File(dir, "pinned"), id))
    }

    @Test
    fun `a class template's listed test runs, since the map holds only its invocations`(@TempDir dir: File) {
        val id = "[engine:junit-jupiter]/[class-template:com.acme.One]"
        template(dir, id)

        assertEquals(true to "NOT_IN_MAP", answer(Descriptor("$id/[method:a()]", test = true)))
    }

    /** The rows [filter] would write for [id], notes and rule lines left out. */
    private fun rowsOf(filter: SelectionFilter, dir: File, id: String): List<String> =
        recordOf(filter, dir).lines().filter { it.startsWith("$id\t") }

    private fun tallyOf(filter: SelectionFilter): String {
        val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }.get(filter)
        return run.javaClass.getDeclaredMethod("tallyLine").apply { isAccessible = true }.invoke(run) as String
    }

    @Test
    fun `a test discovered twice is judged and recorded once`(@TempDir dir: File) {
        // Surefire discovers every class to find those with tests, then again to run them.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        val filter = SelectionFilter(false)

        val passes = List(2) {
            listOf("Alpha", "Beta").map { filter.apply(Descriptor(testId(it), test = true)).included() }
        }

        assertEquals(List(2) { listOf(true, false) }, passes)
        for (cls in listOf("Alpha", "Beta")) {
            assertEquals(1, rowsOf(filter, dir, testId(cls)).size, recordOf(filter, dir))
        }
        assertTrue(tallyOf(filter).startsWith("[yoriwake] of 2 tests discovered:"), tallyOf(filter))
    }

    @Test
    fun `an observing run observes a test discovered twice once`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")
        val filter = SelectionFilter(false)

        repeat(2) { assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).included()) }

        assertEquals(1, rowsOf(filter, dir, testId("Beta")).size, recordOf(filter, dir))
        assertEquals(1, rowsOf(filter, dir, "#?${testId("Beta")}").size, recordOf(filter, dir))
    }

    @Test
    fun `a test whose judgment fails is recorded once however often it is discovered`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        val failing = object : TestDescriptor by Descriptor(testId("Beta"), test = true) {
            override fun getTags(): Set<org.junit.platform.engine.TestTag> = throw IllegalStateException("boom")
        }
        val filter = SelectionFilter(false)

        repeat(2) { assertTrue(filter.apply(failing).included()) }

        assertEquals(listOf("${testId("Beta")}\tincluded\tSELECTION_FAILED"), rowsOf(filter, dir, testId("Beta")))
    }

    @Test
    fun `a container left out as a leaf is kept once it is discovered with children`(@TempDir dir: File) {
        // The earlier answer was for the container alone; leaving it out now would drop its tests undecided.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        val filter = SelectionFilter(false)
        val id = "[engine:junit-jupiter]/[class:Beta]"

        assertTrue(filter.apply(Descriptor(id, test = false)).excluded())
        val container = Descriptor(id, test = false).apply { addChild(Descriptor(testId("Gamma"), test = true)) }

        assertTrue(filter.apply(container).included())
    }

    private val platformSuite = "[engine:junit-platform-suite]/[suite:annotated.Fixtures\$PlainSuite]"
    private val innerSuite = "$platformSuite/[engine:junit-platform-suite]/[suite:annotated.Fixtures\$PlainInnerSuite]"

    /** A container that may register tests while it runs: a repeated method, or a suite, which always says so. */
    private open class Registering(id: String) : AbstractTestDescriptor(UniqueId.parse(id), id) {
        override fun getType() = TestDescriptor.Type.CONTAINER
        override fun mayRegisterTests() = true
    }

    /** The tree of the tests [ids], each with the containers its id names, as the engines build it. */
    private fun treeOf(vararg ids: String, suite: (String) -> AbstractTestDescriptor = ::Registering): TestDescriptor {
        val nodes = LinkedHashMap<String, AbstractTestDescriptor>()
        fun nodeOf(id: String): AbstractTestDescriptor = nodes.getOrPut(id) {
            val type = id.substringAfterLast("/[").removePrefix("[").substringBefore(":")
            val node = when (type) {
                "suite" -> suite(id)
                "test-template" -> Registering(id)
                else -> Descriptor(id, test = type == "method")
            }
            id.substringBeforeLast("/[", "").takeIf(String::isNotEmpty)?.let { nodeOf(it).addChild(node) }
            node
        }
        ids.forEach(::nodeOf)
        return nodes.values.single(TestDescriptor::isRoot)
    }

    /** Filters the tree as the launcher does; returns the suites and tests it still holds. */
    private fun SelectionFilter.discover(root: TestDescriptor): Set<String> {
        root.accept { descriptor ->
            val answer = apply(descriptor)
            if (!descriptor.isRoot && descriptor.children.isEmpty() && answer.excluded()) descriptor.removeFromHierarchy()
        }
        root.accept(TestDescriptor::prune)
        return root.descendants.filter(TestDescriptor::containsTests).map { it.uniqueId.toString() }
            .filter { Regex("\\[(suite|method|test-template):[^/]*]$").containsMatchIn(it) }.toSet()
    }

    /** A selecting run whose change reaches `reached()` of a test class only. */
    private fun selectingInSuites(dir: File, vararg tests: String): SelectionFilter {
        writeMap(dir, *tests.map { "SUCCESSFUL\t1000000\t${if ("reached" in it) "com.acme.A" else "com.acme.B"}\t$it" }.toTypedArray(),
            record("Alpha", "com.acme.A"))
        selectingAgainst(dir, "com.acme.A")
        return SelectionFilter(false)
    }

    @Test
    fun `a Platform Suite goes with the last of its tests left out`(@TempDir dir: File) {
        val tests = arrayOf(
            "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]",
            "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:b()]",
            "$platformSuite/[engine:junit-vintage]/[runner:com.acme.Three]/[method:c()]",
        )
        val filter = selectingInSuites(dir, *tests)
        val root = treeOf(*tests)
        val suite = root.children.single()

        root.accept { descriptor ->
            assertEquals(root, suite.parent.orElse(null), "the suite left before its last test")
            if (filter.apply(descriptor).excluded()) {
                // The suite stays until its last test is left out.
                assertEquals(descriptor.uniqueId.toString() != tests.last(), suite.parent.isPresent, "$descriptor")
                if (suite.parent.isPresent) descriptor.removeFromHierarchy()
            }
        }

        assertEquals(emptySet(), root.children)
        for (test in tests) assertEquals(listOf("$test\texcluded\tSKIPPED"), rowsOf(filter, dir, test))
    }

    @Test
    fun `a Platform Suite goes though its vintage runner did not drop a test left out`(@TempDir dir: File) {
        val tests = arrayOf(
            "$platformSuite/[engine:junit-vintage]/[runner:com.acme.One]/[method:a()]",
            "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:b()]",
        )
        val filter = selectingInSuites(dir, *tests)
        val root = treeOf(*tests)

        // Left in the tree, as vintage leaves it until the launcher prunes its class.
        root.accept { filter.apply(it) }

        assertEquals(emptySet(), root.children)
    }

    /** Filters [root] while the build's own filter, asked after this one, leaves out the ids holding `slow`; the suites and tests left. */
    private fun SelectionFilter.discoverWithoutSlow(root: TestDescriptor): Set<String> {
        val own = PostDiscoveryFilter { FilterResult.includedIf("slow" !in "${it.uniqueId}") }
        val request = LauncherDiscoveryRequestBuilder.request().filters(own).build()
        RequestFilters().launcherDiscoveryStarted(request)
        try {
            root.accept { descriptor ->
                val out = apply(descriptor).excluded() || own.apply(descriptor).excluded()
                if (!descriptor.isRoot && descriptor.children.isEmpty() && out) descriptor.removeFromHierarchy()
            }
        } finally {
            RequestFilters().launcherDiscoveryFinished(request)
        }
        return root.descendants.filter(TestDescriptor::isTest).map { it.uniqueId.toString() }.toSet() +
            root.children.map { it.uniqueId.toString() }
    }

    @Test
    fun `a Platform Suite goes though the build's own filter leaves out its last test`(@TempDir dir: File) {
        val left = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val slow = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:slow()]"
        val reached = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:reached()]"
        for ((index, order) in listOf(arrayOf(left, slow), arrayOf(slow, left)).withIndex()) {
            // The build never runs `slow`, so the map does not hold it.
            assertEquals(emptySet(), selectingInSuites(File(dir, "$index"), left).discoverWithoutSlow(treeOf(*order)), "${order.toList()}")
        }
        assertEquals(setOf(reached, platformSuite), selectingInSuites(File(dir, "kept"), left, reached).discoverWithoutSlow(treeOf(left, slow, reached)))
    }

    @Test
    fun `a Platform Suite stays for a test vintage runs though the build's own filter leaves it out`(@TempDir dir: File) {
        val case = VintageSuites.Case::class.java
        val slow = underRunner(File(dir, "tree"), VintageSuites.Nested::class.java, case, "slow", "Sub", case.name, platformSuites = listOf(VintageSuites.Nested::class.java))
        val suite = generateSequence(slow) { it.parent.orElse(null) }.first { "${it.uniqueId}".endsWith("[suite:${VintageSuites.Nested::class.java.name}]") }
        val left = "${suite.uniqueId}/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val one = Descriptor(left, test = true)
        suite.addChild(one)

        // Judged alone, as when it is visited before the other.
        val request = LauncherDiscoveryRequestBuilder.request().filters(PostDiscoveryFilter { FilterResult.includedIf("slow" !in "${it.uniqueId}") }).build()
        val filter = selectingInSuites(File(dir, "map"), left)
        RequestFilters().launcherDiscoveryStarted(request)
        try {
            assertTrue(filter.apply(one).excluded())
        } finally {
            RequestFilters().launcherDiscoveryFinished(request)
        }

        assertTrue(suite.parent.isPresent)
    }

    @Test
    fun `a Platform Suite goes again when it is discovered again`(@TempDir dir: File) {
        val test = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val filter = selectingInSuites(dir, test)

        repeat(2) { assertEquals(emptySet(), filter.discover(treeOf(test))) }

        assertEquals(1, rowsOf(filter, dir, test).size)
    }

    @Test
    fun `a Platform Suite with a test left keeps it, wherever it is`(@TempDir dir: File) {
        val one = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]"
        val skipped = "$one/[method:a()]"
        for ((index, kept) in listOf(
            "$one/[method:reached()]",
            "$one/[nested-class:Inner]/[method:reached()]",
            "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:reached()]",
            "$platformSuite/[engine:junit-vintage]/[runner:com.acme.Three]/[method:reached()]",
            "$one/[test-template:reached()]",
            "$innerSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:reached()]",
        ).withIndex()) {
            for (tests in listOf(arrayOf(skipped, kept), arrayOf(kept, skipped))) {
                val filter = selectingInSuites(File(dir, "$index-${tests[0] == kept}"), *tests)
                val left = filter.discover(treeOf(*tests))

                assertContains(left, kept)
                assertContains(left, platformSuite)
                assertFalse(skipped in left, left.toString())
            }
        }
    }

    @Test
    fun `a Platform Suite with a test the map has never seen keeps it`(@TempDir dir: File) {
        val skipped = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val new = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:added()]"

        assertEquals(setOf(platformSuite, new), selectingInSuites(dir, skipped).discover(treeOf(skipped, new)))
    }

    @Test
    fun `a suite inside a Platform Suite goes on its own, and takes the outer one when nothing is left`(@TempDir dir: File) {
        val inner = "$innerSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val outer = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]"
        val reached = "$outer/[method:reached()]"

        assertEquals(
            setOf(platformSuite, reached),
            selectingInSuites(File(dir, "kept"), inner, reached).discover(treeOf(inner, reached)),
        )
        for ((index, tests) in listOf(
            arrayOf(inner),
            arrayOf(inner, "$outer/[method:b()]"),
            arrayOf("$outer/[method:b()]", inner),
        ).withIndex()) {
            assertEquals(emptySet(), selectingInSuites(File(dir, "$index"), *tests).discover(treeOf(*tests)))
        }
    }

    @Test
    fun `a Platform Suite that held no test to begin with stays, and keeps the suite around it`(@TempDir dir: File) {
        val skipped = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"

        assertEquals(setOf(platformSuite), selectingInSuites(File(dir, "alone")).discover(treeOf(platformSuite)))
        assertEquals(
            setOf(platformSuite, innerSuite),
            selectingInSuites(File(dir, "inner"), skipped).discover(treeOf(skipped, innerSuite)),
        )
    }

    @Test
    fun `a test with children of its own keeps its Platform Suite`(@TempDir dir: File) {
        // The launcher ignores the exclusion of a descriptor with children, so the test runs.
        val feature = "$platformSuite/[engine:other]/[method:whole()]"
        val step = "$feature/[method:step()]"
        val before = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val filter = selectingInSuites(dir, before, feature, step)

        // Discovered again, the step is known to be left out before the walk reaches the test.
        repeat(2) { assertEquals(setOf(platformSuite, feature), filter.discover(treeOf(before, feature, step))) }
    }

    @Test
    fun `a container that may register tests keeps its Platform Suite though its listed ones are left out`(@TempDir dir: File) {
        val template = "$platformSuite/[engine:other]/[test-template:grows()]"
        val listed = "$template/[method:a()]"
        val before = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val filter = selectingInSuites(dir, before, listed)

        repeat(2) { assertEquals(setOf(platformSuite, template), filter.discover(treeOf(before, listed))) }
    }

    @Test
    fun `a Platform Suite whose tests a complement run leaves out goes, and one with a test to run stays`(@TempDir dir: File) {
        val ran = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val notRun = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:b()]"
        complementing(dir, ran)

        assertEquals(emptySet(), SelectionFilter(false).discover(treeOf(ran)))
        assertEquals(setOf(platformSuite, notRun), SelectionFilter(false).discover(treeOf(ran, notRun)))
    }

    @Test
    fun `an observing run leaves a Platform Suite whole`(@TempDir dir: File) {
        val test = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        selectingInSuites(dir, test)
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")

        assertEquals(setOf(platformSuite, test), SelectionFilter(false).discover(treeOf(test)))
    }

    @Test
    fun `a Platform Suite that cannot be removed still has its test left out`(@TempDir dir: File) {
        val inner = "$innerSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        for ((index, removal) in listOf<() -> Unit>({ throw IllegalStateException("boom") }, {}).withIndex()) {
            val filter = selectingInSuites(File(dir, "$index"), inner)
            val stuck = { id: String ->
                if (id != innerSuite) Registering(id)
                else object : Registering(id) {
                    override fun removeFromHierarchy() = removal()
                }
            }

            assertEquals(setOf(platformSuite, innerSuite), filter.discover(treeOf(inner, suite = stuck)))
            assertEquals(listOf("$inner\texcluded\tSKIPPED"), rowsOf(filter, File(dir, "$index"), inner))
        }
    }

    /**
     * The tests kept of three the change cannot reach: `own` of the suite [outer], `inner` of the suite
     * [inner] inside it, and `alone`, the class of `own` run outside them.
     */
    private fun keptUnder(dir: File, outer: String = "PlainSuite", inner: String = "PlainInnerSuite", then: (SelectionFilter) -> Unit = {}): Set<String> {
        val suite = "[engine:junit-platform-suite]/[suite:annotated.Fixtures\$$outer]"
        val within = arrayOf(
            "$suite/[engine:junit-jupiter]/[class:com.acme.One]/[method:own()]",
            "$suite/[engine:junit-platform-suite]/[suite:annotated.Fixtures\$$inner]/[engine:junit-jupiter]/[class:com.acme.Two]/[method:inner()]",
        )
        val alone = "[engine:junit-jupiter]/[class:com.acme.One]/[method:alone()]"
        val filter = selectingInSuites(dir, *within, alone)
        val left = listOf(treeOf(*within, suite = ::suiteNode), treeOf(alone)).flatMap { filter.discover(it) }
        then(filter)
        return left.filter { "[method:" in it }.map { it.substringAfterLast("[method:").removeSuffix("()]") }.toSet()
    }

    /** A suite as its engine describes it: its class as its source, and no tag. */
    private fun suiteNode(id: String): AbstractTestDescriptor = object : Registering(id) {
        override fun getSource(): Optional<TestSource> =
            Optional.of(ClassSource.from(id.substringAfterLast("[suite:").removeSuffix("]")))
    }

    @Test
    fun `an always-run tag on a Platform Suite keeps every test under it, and no other`(@TempDir dir: File) {
        assertEquals(emptySet(), keptUnder(File(dir, "none")))
        assertEquals(setOf("own", "inner"), keptUnder(File(dir, "outer"), outer = "PinnedSuite"))
        assertEquals(setOf("inner"), keptUnder(File(dir, "inner"), inner = "PinnedSuite"))
        assertEquals(setOf("own", "inner"), keptUnder(File(dir, "meta"), outer = "MetaPinnedSuite"))
        assertEquals(setOf("own", "inner"), keptUnder(File(dir, "inherited"), outer = "InheritingSuite"))
    }

    @Test
    fun `a depends-on tag on a Platform Suite selects every test under it when its path changed, and is noted`(@TempDir dir: File) {
        System.setProperty(AgentContract.PROJECT_DIR_PROPERTY, "app")
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "db/V2.sql")
        val noted = mutableListOf<List<String>>()
        val at = File(dir, "outer")
        assertEquals(setOf("own", "inner"), keptUnder(at, outer = "DeclaringSuite") { noted += tagNotes(it, at) })
        assertEquals(listOf(listOf("/db/**", "annotated.Fixtures\$DeclaringSuite", "db/**")), noted)
        assertEquals(setOf("inner"), keptUnder(File(dir, "inner"), inner = "DeclaringSuite"))

        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "src/A.java")
        assertEquals(emptySet(), keptUnder(File(dir, "other"), outer = "DeclaringSuite"))
    }

    @Test
    fun `a pin or a scoped build entry naming a Platform Suite keeps every test under it, one naming a member that member`(@TempDir dir: File) {
        System.setProperty(AgentContract.CHANGED_PATHS_PROPERTY, "server/Main.java")
        fun runOf(filter: SelectionFilter) = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
            .get(filter) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun
        for ((index, named) in listOf(
            "annotated.Fixtures\$PlainSuite" to setOf("own", "inner"),
            "annotated.Fixtures.PlainSuite" to setOf("own", "inner"),
            "*PlainInnerSuite" to setOf("inner"),
            "com.acme.Two" to setOf("inner"),
            "com.acme.One.own" to setOf("own"),
            "com.acme.NoSuite" to emptySet(),
        ).withIndex()) {
            val (pattern, kept) = named
            System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, pattern)
            assertEquals(kept, keptUnder(File(dir, "pin$index")) {
                assertEquals(if (kept.isEmpty()) setOf(pattern) else emptySet(), runOf(it).alwaysRun().unmatched())
            }, "pin $pattern")
            System.clearProperty(AgentContract.ALWAYS_RUN_PROPERTY)

            System.setProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY, entry("server/**", pattern))
            assertEquals(kept, keptUnder(File(dir, "entry$index")), "dependsOn $pattern")
            System.clearProperty(AgentContract.DEPENDS_ON_TESTS_PROPERTY)
        }
    }

    @Test
    fun `a Platform Suite whose class file cannot be read keeps its tests, and is counted`(@TempDir dir: File) {
        val unread = mutableSetOf<String>()
        assertEquals(setOf("own", "inner"), keptUnder(dir, outer = "NoSuchSuite") {
            val run = SelectionFilter::class.java.getDeclaredField("run").apply { isAccessible = true }
                .get(it) as io.github.zeuspizza.yoriwake.agent.select.SelectionRun
            unread += run.alwaysRun().unreadable()
            assertEquals(2, recordOf(it, dir).lines().count { row -> row.endsWith("\tincluded\tALWAYS_RUN") })
        })
        assertEquals(setOf("annotated.Fixtures\$NoSuchSuite"), unread)
    }

    @Test
    fun `a pinned Platform Suite leaves out no test of the build, and one pinned test the build excludes does not hold its suite`(@TempDir dir: File) {
        val left = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.One]/[method:a()]"
        val slow = "$platformSuite/[engine:junit-jupiter]/[class:com.acme.Two]/[method:slow()]"
        fun kept(name: String, pin: String): Pair<Set<String>, Boolean> {
            System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, pin)
            val filter = selectingInSuites(File(dir, name), left, slow)
            return filter.discoverWithoutSlow(treeOf(left, slow, suite = ::suiteNode)) to
                ("#!${AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE}\t1" in recordOf(filter, File(dir, name)).lines())
        }

        assertEquals(setOf(left, platformSuite) to false, kept("suite", "annotated.Fixtures\$PlainSuite"))
        assertEquals(emptySet<String>() to true, kept("member", "com.acme.Two"))
    }

    @Test
    fun `a JUnit 3 suite in a pinned Platform Suite keeps its tests on the tree when a native test image is made`(@TempDir dir: File) {
        val own = excluding("testThree")

        /** Whether the JUnit 3 suite stays, the tests left on the tree below it, and what is listed for the image. */
        fun left(outer: String): Triple<Boolean, List<String>, List<String>> {
            val at = File(dir, outer)
            val request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(VintageSuites.WrapsItselfInSuite::class.java)).filters(own).build()
            val suite = suiteNode("[engine:junit-platform-suite]/[suite:annotated.Fixtures\$$outer]")
            val engine = VintageTestEngine().discover(request, suite.uniqueId.appendEngine("junit-vintage"))
            suite.addChild(engine)
            val runner = engine.children.single()
            val tests = leavesOf(runner)
            return listingIn(File(at, "ids")) {
                val filter = reachingNone(at, tests.map { "${it.uniqueId}" })
                RequestFilters().launcherDiscoveryStarted(request)
                try {
                    filter.apply(runner)
                } finally {
                    RequestFilters().launcherDiscoveryFinished(request)
                }
                recordOf(filter, at)
                Triple(
                    runner.parent.isPresent, namesOf(tests.filter { it.parent.isPresent }.map { "${it.uniqueId}" }).sorted(),
                    namesOf(listedIn(File(at, "ids"))).sorted(),
                )
            }
        }

        assertEquals(Triple(true, listOf("testOne", "testThree", "testTwo"), emptyList()), left("PinnedSuite"))
        val two = listOf("testOne", "testTwo")
        assertEquals(Triple(false, two, two), left("PlainSuite"))
    }

    @Test
    fun `a container another engine calls a suite is no Platform Suite`(@TempDir dir: File) {
        val own = "[engine:other]/[suite:com.acme.PlatformSuite]"
        val test = "$own/[method:a()]"

        assertEquals(setOf(own), selectingInSuites(dir, test).discover(treeOf(test)))
    }

    @Test
    fun `a test the change reaches is included`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Alpha"), test = true)).included())
    }

    @Test
    fun `class granularity includes a skipped test whose sibling is selected`(@TempDir dir: File) {
        // Order-dependent tests usually share a class and its static state, so selection rounds up
        // to the class. `other()` is in the map so it is genuinely SKIPPED, not NOT_IN_MAP.
        writeMap(dir, record("Alpha", "com.acme.A"),
                 methodRecord("Alpha", "other()", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")

        val cls = Descriptor("[engine:junit-jupiter]/[class:Alpha]", test = false)
        val reaching = Descriptor(testId("Alpha"), test = true)
        val skipped = Descriptor("[engine:junit-jupiter]/[class:Alpha]/[method:other()]", test = true)
        cls.addChild(reaching)
        cls.addChild(skipped)

        assertTrue(SelectionFilter(false).apply(skipped).included())
    }

    /**
     * Whether `other()`, which the change does not reach, runs beside [container], which lists no test:
     * the map holds two it made as it ran, and the second covers [covered]. [container] is in the same
     * class, or in a nested class of it.
     */
    private fun runsBeside(container: String, dir: File, covered: String = "com.acme.A", nested: Boolean = false): Boolean {
        val cls = "[engine:junit-jupiter]/[class:Alpha]"
        val inner = Descriptor("$cls/[nested-class:Holder]", test = false)
        val leaf = if (nested) "${inner.uniqueId}/$container" else "$cls/$container"
        val other = Descriptor("$cls/[method:other()]", test = true)
        writeMap(
            dir, methodRecord("Alpha", "other()", "com.acme.B"),
            record("Elsewhere", "com.acme.A"), // a change no record covers runs everything
            "SUCCESSFUL\t1000000\tcom.acme.B\t$leaf/[made:#1]", "SUCCESSFUL\t1000000\t$covered\t$leaf/[made:#2]",
        )
        selectingAgainst(dir, "com.acme.A")
        Descriptor(cls, test = false).apply {
            addChild(other)
            if (nested) addChild(inner)
            (if (nested) inner else this).addChild(Descriptor(leaf, test = false))
        }
        return SelectionFilter(false).apply(other).included()
    }

    @Test
    fun `class granularity includes a skipped test beside a selected container of each kind`(@TempDir dir: File) {
        val kinds = listOf(
            "[test-template:cases(int)]", // @ParameterizedTest, @RepeatedTest, @TestTemplate
            "[test-factory:cases()]",
            "[method:cases(int)]", // TestNG, with a data provider
            "[nested-class:Inner]",
        )
        for (kind in kinds) {
            assertFalse(runsBeside(kind, dir), "$kind without the flag")
            System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
            assertTrue(runsBeside(kind, dir), kind)
            assertTrue(runsBeside(kind, dir, nested = true), "$kind in a nested class")
            System.clearProperty(AgentContract.CLASS_GRANULARITY_PROPERTY)
        }
    }

    @Test
    fun `class granularity does not include a test beside a container nothing selects`(@TempDir dir: File) {
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")

        assertFalse(runsBeside("[test-template:cases(int)]", dir, covered = "com.acme.B"))
        assertFalse(runsBeside("[test-factory:cases()]", dir, covered = "com.acme.B"))
    }

    @Test
    fun `class granularity asks a class's listed tests, not one the map still holds`(@TempDir dir: File) {
        writeMap(dir, methodRecord("Alpha", "deleted()", "com.acme.A"), methodRecord("Alpha", "other()", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
        val other = Descriptor("[engine:junit-jupiter]/[class:Alpha]/[method:other()]", test = true)
        Descriptor("[engine:junit-jupiter]/[class:Alpha]", test = false).addChild(other)

        assertTrue(SelectionFilter(false).apply(other).excluded())
    }

    @Test
    fun `without the flag the same test is still excluded`(@TempDir dir: File) {
        // Proves the flag, not something else, included it above.
        writeMap(dir, record("Alpha", "com.acme.A"),
                 methodRecord("Alpha", "other()", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")

        val cls = Descriptor("[engine:junit-jupiter]/[class:Alpha]", test = false)
        val reaching = Descriptor(testId("Alpha"), test = true)
        val skipped = Descriptor("[engine:junit-jupiter]/[class:Alpha]/[method:other()]", test = true)
        cls.addChild(reaching)
        cls.addChild(skipped)

        assertTrue(SelectionFilter(false).apply(skipped).excluded())
    }

    @Test
    fun `class granularity does not include a class nothing selects`(@TempDir dir: File) {
        // It rounds a selection up; it does not turn selection off.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")

        val cls = Descriptor("[engine:junit-jupiter]/[class:Beta]", test = false)
        val skipped = Descriptor(testId("Beta"), test = true)
        cls.addChild(skipped)

        assertTrue(SelectionFilter(false).apply(skipped).excluded())
    }

    @Test
    fun `rounding is to the outermost class, so a nested sibling is included`(@TempDir dir: File) {
        // Rounding to the immediate parent would leave the enclosing class's other tests skipped,
        // though they share its static state.
        writeMap(dir, record("Outer", "com.acme.A"),
                 "SUCCESSFUL\t1000000\tcom.acme.B\t" +
                     "[engine:junit-jupiter]/[class:Outer]/[nested-class:Inner]/[method:t()]")
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")

        val outer = Descriptor("[engine:junit-jupiter]/[class:Outer]", test = false)
        val reaching = Descriptor(testId("Outer"), test = true)
        val nested = Descriptor(
            "[engine:junit-jupiter]/[class:Outer]/[nested-class:Inner]", test = false)
        val skipped = Descriptor(
            "[engine:junit-jupiter]/[class:Outer]/[nested-class:Inner]/[method:t()]", test = true)
        outer.addChild(reaching)
        outer.addChild(nested)
        nested.addChild(skipped)

        assertTrue(SelectionFilter(false).apply(skipped).included())
    }

    /**
     * The tests left of [root] in a retry's round, which runs only [failed]: JUnit asks this filter
     * first, then the retry's, and removes a test as soon as one of them leaves it out. A filter that
     * comes before this one leaves out the ids ending in [dropped], about which this one is not asked.
     */
    private fun retried(root: TestDescriptor, failed: String, dropped: String? = null): List<String> {
        val filter = SelectionFilter(false)
        root.accept { descriptor ->
            val id = "${descriptor.uniqueId}"
            val out = dropped != null && id.endsWith(dropped) || filter.apply(descriptor).excluded() || id != failed
            if (descriptor.children.isEmpty() && out) descriptor.removeFromHierarchy()
        }
        return root.descendants.filter { it.children.isEmpty() }.map { it.uniqueId.toString() }
    }

    /** `Flip`, whose test the change reaches comes before [failed], which it does not reach. */
    private fun flipClass(dir: File, vararg failed: TestDescriptor): TestDescriptor {
        val recorded = failed.map {
            // A template is recorded by its invocations.
            val id = if (it.isTest) "${it.uniqueId}" else "${it.uniqueId}/[test-template-invocation:#1]"
            "SUCCESSFUL\t1000000\tcom.acme.B\t$id"
        }
        writeMap(dir, methodRecord("Flip", "aSibling()", "com.acme.A"), *recorded.toTypedArray())
        selectingAgainst(dir, "com.acme.A")
        return Descriptor("[engine:junit-jupiter]/[class:Flip]", test = false).apply {
            addChild(Descriptor("$uniqueId/[method:aSibling()]", test = true))
            failed.forEach { addChild(it) }
        }
    }

    @Test
    fun `class granularity runs a failed test again after its selected sibling left the tree`(@TempDir dir: File) {
        val flips = "[engine:junit-jupiter]/[class:Flip]/[method:flips()]"
        val template = "[engine:junit-jupiter]/[class:Flip]/[test-template:flips(int)]"
        fun tree() = flipClass(dir, Descriptor(flips, test = true), Descriptor(template, test = false))

        assertEquals(emptyList(), retried(tree(), flips), "without the flag")
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
        assertEquals(listOf(flips), retried(tree(), flips))
        assertEquals(listOf(template), retried(tree(), template))
    }

    @Test
    fun `class granularity runs a failed test again after its selected template or factory left the tree`(@TempDir dir: File) {
        val cls = "[engine:junit-jupiter]/[class:Flip]"
        val flips = "$cls/[method:flips()]"
        for (selected in listOf("$cls/[test-template:cases(int)]", "$cls/[test-factory:cases()]")) {
            writeMap(dir, "SUCCESSFUL\t1000000\tcom.acme.A\t$selected/[made:#1]", "SUCCESSFUL\t1000000\tcom.acme.B\t$flips")
            selectingAgainst(dir, "com.acme.A")
            fun tree() = Descriptor(cls, test = false).apply {
                addChild(Descriptor(selected, test = false))
                addChild(Descriptor(flips, test = true))
            }

            assertEquals(emptyList(), retried(tree(), flips), "$selected without the flag")
            System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
            assertEquals(listOf(flips), retried(tree(), flips), selected)
            System.clearProperty(AgentContract.CLASS_GRANULARITY_PROPERTY)
        }
    }

    @Test
    fun `class granularity runs a nested class's failed test again after the selected one outside it left the tree`(
        @TempDir dir: File,
    ) {
        val inner = "[engine:junit-jupiter]/[class:Flip]/[nested-class:Inner]"
        val flips = "$inner/[method:flips()]"
        writeMap(dir, methodRecord("Flip", "aSibling()", "com.acme.A"), "SUCCESSFUL\t1000000\tcom.acme.B\t$flips")
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
        val outer = Descriptor("[engine:junit-jupiter]/[class:Flip]", test = false)
        outer.addChild(Descriptor("[engine:junit-jupiter]/[class:Flip]/[method:aSibling()]", test = true))
        outer.addChild(Descriptor(inner, test = false).apply { addChild(Descriptor(flips, test = true)) })

        assertEquals(listOf(flips), retried(outer, flips))
    }

    @Test
    fun `class granularity runs a failed test again though another filter drops its selected sibling first`(
        @TempDir dir: File,
    ) {
        val flips = "[engine:junit-jupiter]/[class:Flip]/[method:flips()]"
        val tree = flipClass(dir, Descriptor(flips, test = true))
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")

        assertEquals(listOf(flips), retried(tree, flips, dropped = "[method:aSibling()]"))
    }

    @Test
    fun `class granularity runs a failed test again after a selected sibling that is pinned too left the tree`(
        @TempDir dir: File,
    ) {
        val flips = "[engine:junit-jupiter]/[class:Flip]/[method:flips()]"
        val tree = flipClass(dir, Descriptor(flips, test = true))
        System.setProperty(AgentContract.CLASS_GRANULARITY_PROPERTY, "true")
        System.setProperty(AgentContract.ALWAYS_RUN_PROPERTY, "Flip.aSibling")

        assertEquals(listOf(flips), retried(tree, flips))
    }

    @Test
    fun `a container with children is included even when none of them would be`(@TempDir dir: File) {
        // Excluding a container removes its children wholesale, without the selector ever having
        // decided about them individually.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")

        val container = Descriptor("[engine:junit-jupiter]/[class:Beta]", test = false)
        container.addChild(Descriptor(testId("Beta"), test = true))

        assertTrue(SelectionFilter(false).apply(container).included())
    }

    @Test
    fun `a leaf container the change cannot reach is excluded`(@TempDir dir: File) {
        // A parameterised test's invocations do not exist until execution, so nothing downstream
        // judges them; waving every leaf container through would defeat selection.
        val template = "[engine:junit-jupiter]/[class:Beta]/[test-template:t()]"
        writeMap(
            dir,
            record("Alpha", "com.acme.A"),
            "SUCCESSFUL	1000000	com.acme.B	$template/[test-template-invocation:#1]",
        )
        selectingAgainst(dir, "com.acme.A")

        assertTrue(SelectionFilter(false).apply(Descriptor(template, test = false)).excluded())
    }

    @Test
    fun `a leaf container whose invocations reach the change is included`(@TempDir dir: File) {
        val template = "[engine:junit-jupiter]/[class:Alpha]/[test-template:t()]"
        writeMap(
            dir,
            "SUCCESSFUL	1000000	com.acme.A	$template/[test-template-invocation:#1]",
            record("Beta", "com.acme.B"),
        )
        selectingAgainst(dir, "com.acme.A")

        assertTrue(SelectionFilter(false).apply(Descriptor(template, test = false)).included())
    }

    @Test
    fun `a leaf container the map has never seen is included`(@TempDir dir: File) {
        // A newly added parameterised test: no record exists, so no change can intersect it.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")

        val template = "[engine:junit-jupiter]/[class:Brand]/[test-template:t()]"

        assertTrue(SelectionFilter(false).apply(Descriptor(template, test = false)).included())
    }

    @Test
    fun `a missing map includes everything and says why`(@TempDir dir: File) {
        selectingAgainst(File(dir, "absent"), "com.acme.A")

        val result = SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true))

        assertTrue(result.included())
        assertTrue(result.getReason().orElse("").contains("no map"))
    }

    @Test
    fun `an unmappable path includes everything`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.UNMAPPABLE_PATHS_PROPERTY, "build.gradle.kts")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).included())
    }

    @Test
    fun `a newly added test absent from the map is included`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Brand"), test = true)).included())
    }

    @Test
    fun `a failing test is included though the change does not reach it`(@TempDir dir: File) {
        writeMap(
            dir,
            record("Alpha", "com.acme.A"),
            record("Beta", "com.acme.B", outcome = "FAILED"),
        )
        selectingAgainst(dir, "com.acme.A")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).included())
    }

    @Test
    fun `an empty change set runs everything`(@TempDir dir: File) {
        // Empty cannot be told apart from "we never got a change set", and the default base makes a
        // committed tree look exactly like this.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        System.setProperty(AgentContract.SELECT_PROPERTY, "true")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).included())
    }

    @Test
    fun `a broken selection includes the test rather than failing the build`(@TempDir dir: File) {
        // A filter that throws aborts discovery for the whole host build. A bug here must cost
        // selectivity, never availability.
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        System.setProperty(AgentContract.SELECT_PROPERTY, "true")

        val exploding = object : TestDescriptor by Descriptor(testId("Beta"), test = true) {
            override fun getUniqueId(): UniqueId = throw IllegalStateException("boom")
        }

        val result = SelectionFilter(false).apply(exploding)

        assertTrue(result.included())
    }

    @Test
    fun `blank entries in the change property are ignored rather than matched`(@TempDir dir: File) {
        // A trailing comma from a joined empty list must not become a prefix that matches nothing
        // and forces a full run for a reason nobody can read.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A, ,")

        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(testId("Alpha"), test = true)).included())
        assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).excluded())
    }

    @Test
    fun `the decision survives a map that disappears mid-run`(@TempDir dir: File) {
        // Discovery calls the filter once per descriptor; recomputing per call would put the whole
        // map on the hot path and make the answer depend on when the file was read.
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(testId("Alpha"), test = true)).included())
        File(dir, "coverage.tsv").delete()

        assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).excluded())
    }
    /** A selection record listing [ran], written on this JVM unless [identity] says otherwise. */
    private fun complementing(dir: File, vararg ran: String, identity: Map<String, String> = emptyMap()) {
        val notes = AgentContract.JVM_IDENTITY_PROPERTIES.split(",")
            .map { it to (identity[it] ?: System.getProperty(it)) }
        val record = File(dir, "complement.record")
        record.writeText(
            (listOf("#!${AgentContract.VERSION_NOTE}\t${AgentContract.SELECTION_VERSION}") +
                notes.map { (key, value) -> "#!${AgentContract.JVM_NOTE_PREFIX}$key\t$value" } +
                "#!${AgentContract.ROWS_NOTE}\t${ran.size}" +
                ran.map { "$it\tSUCCESSFUL" }).joinToString("\n", postfix = "\n")
        )
        System.setProperty(AgentContract.COMPLEMENT_RECORD_PROPERTY, record.absolutePath)
    }

    @Test
    fun `a complement run leaves out exactly the tests the record lists as ran`(@TempDir dir: File) {
        complementing(dir, testId("Alpha"))
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(testId("Alpha"), test = true)).excluded())
        assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).included())
        assertTrue(
            filter.apply(Descriptor("[engine:junit-jupiter]/[class:Alpha]/[method:other()]", test = true)).included(),
            "a test of a class the record names was left out without its own entry",
        )
    }

    @Test
    fun `a complement run runs a leaf container whatever the record lists`(@TempDir dir: File) {
        val template = "[engine:junit-jupiter]/[class:Alpha]/[test-template:each(int)]"
        complementing(dir, template)

        assertTrue(SelectionFilter(false).apply(Descriptor(template, test = false)).included())
    }

    @Test
    fun `a complement run runs a leaf that is both container and test whatever the record lists`(@TempDir dir: File) {
        val feature = "[engine:spock]/[spec:com.acme.AlphaSpec]/[feature:\$spock_feature_0_0]"
        complementing(dir, feature)
        val descriptor = object : AbstractTestDescriptor(UniqueId.parse(feature), feature) {
            override fun getType() = TestDescriptor.Type.CONTAINER_AND_TEST
            override fun getSource(): Optional<TestSource> = Optional.empty()
        }

        assertTrue(SelectionFilter(false).apply(descriptor).included())
    }

    @Test
    fun `a complement run runs every test of an engine that runs everything`(@TempDir dir: File) {
        val spec = "[engine:kotest]/[spec:com.acme.AlphaSpec]/[test:doubles]"
        complementing(dir, spec)

        assertTrue(SelectionFilter(false).apply(Descriptor(spec, test = true)).included())
    }

    @Test
    fun `a complement run on another Java runtime than the record's runs everything`(@TempDir dir: File) {
        complementing(dir, testId("Alpha"), identity = mapOf("java.vendor" to "Another Vendor"))

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Alpha"), test = true)).included())
    }

    @Test
    fun `a complement record that cannot be read runs everything`(@TempDir dir: File) {
        complementing(dir, testId("Alpha"))
        File(dir, "complement.record").appendText("${testId("Beta")}\tSUCCESSFUL\n")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Alpha"), test = true)).included())
    }

    @Test
    fun `a refusal beside a complement record runs everything`(@TempDir dir: File) {
        complementing(dir, testId("Alpha"))
        System.setProperty(AgentContract.REFUSED_PROPERTY, "tests were named")

        assertTrue(SelectionFilter(false).apply(Descriptor(testId("Alpha"), test = true)).included())
    }

    /** What an earlier test JVM of the run into [dir] leaves of its [failed] tests, an id each. */
    private fun failedEarlier(dir: File, vararg failed: String) = File(dir, "raw/outcomes/1-2.failures").run {
        parentFile.mkdirs()
        writeText(failed.joinToString("") { "\t$it\n" })
    }

    @Test
    fun `a test that failed in an earlier test JVM of the run is run again though nothing selects it now`(@TempDir dir: File) {
        val again = true to "NOT_KNOWN_TO_PASS"

        // The retry's filter keeps one test, and a runner not known to drop one listed both at first.
        val own = File(dir, "own")
        val alone = listedBy(VintageSuites.OwnFilter::class.java, "first")
        val unknown = reachingOnly(own, null, alone)
        failedEarlier(own, alone[0].uniqueId.toString())
        assertEquals(again, unknown.apply(alone[0]).let { it.included() to it.reason.orElse(null) })
        assertContains(tallyOf(unknown), "not-known-to-pass=1")

        val suite = File(dir, "suite")
        val runner = suiteTree(case to "testOne")
        val held = leavesOf(runner)
        val filter = reachingOnly(suite, null, held)
        failedEarlier(suite, held[0].uniqueId.toString())
        assertEquals(again, filter.visit(runner).getValue(held[0].uniqueId.toString()))
        assertTrue(runner.parent.isPresent, "the suite was left out")
    }

    @Test
    fun `a method is run again for its failed row, a class's tests for its failed set-up, and one that passed is judged as before`(
        @TempDir dir: File,
    ) {
        val rows = "[engine:junit-jupiter]/[class:Rows]/[test-template:rows(int)]"
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"), record("Setup", "com.acme.B"),
            "SUCCESSFUL\t1000000\tcom.acme.B\t$rows/[test-template-invocation:#1]")
        selectingAgainst(dir, "com.acme.A")
        failedEarlier(dir, "$rows/[test-template-invocation:#2]", "[engine:junit-jupiter]/[class:Setup]")
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(rows, test = false)).included())
        assertTrue(filter.apply(Descriptor(testId("Setup"), test = true)).included())
        assertFalse(filter.apply(Descriptor(testId("Beta"), test = true)).included())
    }

    @Test
    fun `an observing run judges a test that failed earlier in it as before`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        System.setProperty(AgentContract.OBSERVE_PROPERTY, "true")
        failedEarlier(dir, testId("Beta"))
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).included())
        assertContains(recordOf(filter, dir), "SKIPPED")
    }

    @Test
    fun `a complement run runs a test again that failed earlier in it, though the record lists it`(@TempDir dir: File) {
        complementing(dir, testId("Alpha"), testId("Beta"))
        System.setProperty(AgentContract.MAP_DIR_PROPERTY, dir.absolutePath)
        failedEarlier(dir, testId("Alpha"))
        val filter = SelectionFilter(false)

        assertTrue(filter.apply(Descriptor(testId("Alpha"), test = true)).included())
        assertTrue(filter.apply(Descriptor(testId("Beta"), test = true)).excluded())
    }

    @Test
    fun `a selecting run whose listener is switched off leaves nothing out in a later test JVM`(@TempDir dir: File) {
        writeMap(dir, record("Alpha", "com.acme.A"), record("Beta", "com.acme.B"))
        selectingAgainst(dir, "com.acme.A")
        fun runs(jvm: String): Boolean {
            val journal = OutcomeJournal(File(dir, "raw/outcomes/$jvm.journal"))
            val before = OutcomeJournal.use(journal)
            try {
                return SelectionFilter(false).apply(Descriptor(testId("Beta"), test = true)).included()
            } finally {
                OutcomeJournal.use(before)
                journal.close()
            }
        }
        assertEquals(listOf(false, false), listOf(runs("1-1"), runs("2-1")))

        System.setProperty(ListenerSwitch.PARAMETER, "*")
        assertEquals(listOf(false, true), listOf(runs("3-1"), runs("4-1")))
    }
}
