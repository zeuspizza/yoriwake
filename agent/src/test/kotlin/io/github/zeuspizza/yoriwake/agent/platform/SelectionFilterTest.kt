package io.github.zeuspizza.yoriwake.agent.platform

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.DependsOn
import io.github.zeuspizza.yoriwake.agent.select.FilterRule
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.platform.engine.TestDescriptor
import org.junit.platform.engine.TestSource
import org.junit.platform.engine.UniqueId
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor
import org.junit.platform.engine.support.descriptor.ClassSource
import org.junit.platform.engine.support.descriptor.MethodSource
import java.io.File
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
        val filter = SelectionFilter(false)

        val annotated = Sourced(testId("Beta"), true, ClassSource.from("annotated.Fixtures\$Direct"))
        val plain = Sourced(testId("Beta"), true, ClassSource.from("annotated.Fixtures\$Plain"))
        val unreadable = Sourced(testId("Beta"), true, ClassSource.from("dev.sample.NoSuchClass"))

        assertTrue(filter.apply(annotated).included())
        assertTrue(filter.apply(plain).excluded())
        assertTrue(filter.apply(unreadable).included())
    }

    /** The test of a `@Nested` class [declaring] declares, run under its subclass [ran]. */
    private fun inheritedNested(ran: String, declaring: String): TestDescriptor {
        val outer = Sourced("[engine:junit-jupiter]/[class:$ran]", false, ClassSource.from(ran))
        val nested = Sourced("${outer.uniqueId}/[nested-class:Save]", false, ClassSource.from("$declaring\$Save"))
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
}
