package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.capture.ClassFileSupport
import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The selector's contract, rule by rule. Every rule that forces a full run is evaluated before any
 * rule that narrows.
 */
class SelectorTest {

    private fun map(
        dir: File,
        vararg entries: Triple<String, String, String>,
        version: Int? = AgentContract.MAP_SCHEMA_VERSION,
        scope: List<String>? = null,
        loaded: List<String>? = null,
        loadedBy: String = "full",
        loadedScope: List<String>? = listOf("com.acme"),
        /** `jvm\tsequence\ttestId` rows; null gives every record a JVM of its own. */
        positions: List<String>? = null,
        /** `jvm\tsequence\tclass` rows, used with [positions]. */
        firstTouches: List<String> = emptyList(),
        /** As [firstTouches], for the named-touch table. */
        namedTouches: List<String> = emptyList(),
        /** `jvm\tsequence\tkind\tpath` rows of the resource-read table; null writes none. */
        resourceTouches: List<String>? = null,
        /** `jvm\tsequence\tkind\tvalue` rows of the listings table; null writes none. */
        listings: List<String>? = null,
        /** The duration a line records, by its place in [entries]; a millisecond for the rest. */
        nanos: Map<Int, Long> = emptyMap(),
    ): MapReader.Result {
        dir.mkdirs()
        scope?.let { File(dir, "scope").writeText(it.joinToString("\n", postfix = "\n")) }
        loaded?.let {
            File(dir, "loaded.txt").writeText(it.joinToString("\n", postfix = "\n"))
            File(dir, "loaded-provenance").writeText("$loadedBy\n")
            loadedScope?.let { scopes ->
                File(dir, "loaded-scope").writeText(scopes.joinToString("\n", postfix = "\n"))
            }
        }
        File(dir, "coverage.tsv").writeText(
            entries.withIndex().joinToString("\n", postfix = "\n") { (index, entry) ->
                val (id, outcome, classes) = entry
                "$outcome\t${nanos[index] ?: 1000000}\t$classes\t$id"
            }
        )
        writeSoloOrder(dir)
        positions?.let {
            File(dir, AgentContract.POSITIONS_FILE).writeText(it.joinToString("") { row -> "$row\n" })
            File(dir, AgentContract.FIRST_TOUCH_FILE).writeText(firstTouches.joinToString("") { row -> "$row\n" })
            File(dir, AgentContract.NAMED_TOUCH_FILE).writeText(namedTouches.joinToString("") { row -> "$row\n" })
        }
        resourceTouches?.let {
            File(dir, AgentContract.RESOURCE_TOUCH_FILE).writeText(it.joinToString("") { row -> "$row\n" })
        }
        listings?.let { File(dir, AgentContract.LISTING_TOUCH_FILE).writeText(it.joinToString("") { row -> "$row\n" }) }
        version?.let { File(dir, "schema-version").writeText("$it\n") }
        return MapReader.read(dir)
    }

    private fun test(name: String, classes: String, outcome: String = "SUCCESSFUL") =
        Triple("[engine:junit-jupiter]/[class:$name]/[method:t()]", outcome, classes)

    private fun decide(
        map: MapReader.Result,
        changed: List<String> = emptyList(),
        exempt: List<String> = emptyList(),
        own: List<String> = exempt,
        unmappable: List<String> = emptyList(),
        discovered: List<String> = emptyList(),
        provable: List<String> = emptyList(),
        bytes: List<String> = emptyList(),
        accounted: Boolean = false,
        moved: List<String> = emptyList(),
        ignored: List<String> = emptyList(),
    ) = Selector.decide(
        map,
        ChangeSet.of(changed, unmappable).withAbsenceProvable(provable)
            .withChangedBytes(bytes).withAccountedFor(accounted).withExemptTestClasses(exempt)
            .withOwnTestClasses(own).withMovedFiles(moved).withIgnoredPaths(ignored),
        discovered,
    )

    // A Spock data-driven feature is reported as a TEST but has its own record holding only
    // framework machinery, while the coverage that reaches the change sits on its iterations.

    private fun feature(spec: String) =
        "[engine:spock]/[spec:$spec]/[feature:\$spock_feature_0_0]"

    @Test
    fun `a parameterised feature whose iterations reach the change is not skipped`(@TempDir dir: File) {
        val id = feature("com.acme.HandlerTest")
        val decision = decide(
            map(
                dir,
                // The container's own record touched none of the classes its iterations did.
                Triple(id, "SUCCESSFUL", "org.junit.platform.engine.TestDescriptor"),
                Triple("$id/[iteration:0]", "SUCCESSFUL", "com.acme.Handler"),
                Triple("$id/[iteration:1]", "SUCCESSFUL", "com.acme.Handler"),
            ),
            changed = listOf("com.acme.Handler"),
        )

        // On its own the exact-id rule answers SKIPPED here.
        assertEquals(Selector.Decision.Reason.SKIPPED, decision.reasonFor(id))

        // `reasonForTest` is what the filter acts on for a descriptor that says it is a test.
        assertEquals(
            Selector.Decision.Reason.REACHES_CHANGE,
            decision.reasonForTest(id),
            "the iterations' coverage reaches the change, so the feature must run",
        )
    }

    @Test
    fun `includes agrees with the rule the filter applies, on every shape`(@TempDir dir: File) {
        // `includes` has no production caller, so a divergence from `reasonForTest` would go
        // unnoticed until a new caller skipped tests with a green suite.
        val feature = "[engine:spock]/[spec:com.acme.HandlerTest]/[feature:\$spock_feature_0_0]"
        val decision = decide(
            map(
                dir,
                Triple(feature, "SUCCESSFUL", "org.junit.platform.engine.TestDescriptor"),
                Triple("$feature/[iteration:0]", "SUCCESSFUL", "com.acme.Handler"),
                test("com.acme.ATest", "com.acme.Handler"),
                test("com.acme.BTest", "com.acme.Other"),
            ),
            changed = listOf("com.acme.Handler"),
        )

        for (id in listOf(feature, "$feature/[iteration:0]",
                          "[engine:junit-jupiter]/[class:com.acme.ATest]/[method:t()]",
                          "[engine:junit-jupiter]/[class:com.acme.BTest]/[method:t()]",
                          "[engine:junit-jupiter]/[class:com.acme.Unseen]/[method:t()]")) {
            assertEquals(
                decision.reasonForTest(id) != Selector.Decision.Reason.SKIPPED,
                decision.includes(id),
                "includes and the filter's own rule disagree about $id",
            )
        }
        // And the container specifically, which is the shape they disagreed on.
        assertTrue(decision.includes(feature), "its iterations reach the change, so it must run")
    }

    private val growing = "[engine:junit-vintage]/[runner:com.acme.GrowingTest]"

    @Test
    fun `a leaf beneath a runner that reported a test at run time runs whole, reached or not`(@TempDir dir: File) {
        for ((name, reached) in listOf("reached" to "com.acme.A", "unreached" to "com.acme.Other")) {
            val decision = decide(
                map(
                    File(dir, name),
                    Triple("$growing/[test:listed(com.acme.GrowingTest)]", "SUCCESSFUL", "com.acme.Other"),
                    Triple("$growing/[dynamic:grown(com.acme.GrowingTest)]", "SUCCESSFUL", reached),
                    test("com.acme.ATest", "com.acme.A"),
                ),
                changed = listOf("com.acme.A"),
            )

            assertTrue(decision.reportsAtRunTime("$growing/[test:listed(com.acme.GrowingTest)]"), name)
            assertTrue(decision.reportsAtRunTime(growing), name)
            assertFalse(decision.reportsAtRunTime("[engine:junit-vintage]/[runner:com.acme.Plain]/[test:m(com.acme.Plain)]"), name)
            assertFalse(decision.reportsAtRunTime("[engine:junit-vintage]/[runner:com.acme.GrowingTestTwo]/[test:m(x)]"), name)
        }
    }

    @Test
    fun `a runner that reported a test at run time under a suite of its class runs whole`(@TempDir dir: File) {
        // Vintage files the run-time test under the suite its runner lists for the test's class,
        // not under the runner, while a test outside that suite may be the one that reports it.
        val suite = "$growing/[test:com.acme.GrowingTest]"
        val decision = decide(
            map(
                dir,
                Triple("$growing/[test:feature(com.acme.Other)]", "SUCCESSFUL", "com.acme.Other"),
                Triple("$suite/[test:listed(com.acme.Other)]", "SUCCESSFUL", "com.acme.Other"),
                Triple("$suite/[dynamic:reverses(com.acme.GrowingTest)]", "SUCCESSFUL", "com.acme.A"),
                test("com.acme.ATest", "com.acme.A"),
            ),
            changed = listOf("com.acme.A"),
        )

        assertTrue(decision.reportsAtRunTime("$growing/[test:feature(com.acme.Other)]"))
        assertTrue(decision.reportsAtRunTime("$suite/[test:listed(com.acme.Other)]"))
        assertFalse(decision.reportsAtRunTime("[engine:junit-vintage]/[runner:com.acme.Plain]/[test:m(com.acme.Plain)]"))
    }

    @Test
    fun `a runner with static records only does not run whole`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                Triple("$growing/[test:listed(com.acme.GrowingTest)]", "SUCCESSFUL", "com.acme.Other"),
                test("com.acme.ATest", "com.acme.A"),
            ),
            changed = listOf("com.acme.A"),
        )

        assertFalse(decision.reportsAtRunTime("$growing/[test:listed(com.acme.GrowingTest)]"))
    }

    @Test
    fun `the shared rule gives a vintage runner's listed test the verdict the filter records`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                Triple("$growing/[test:listed(com.acme.GrowingTest)]", "SUCCESSFUL", "com.acme.Other"),
                Triple("$growing/[dynamic:grown(com.acme.GrowingTest)]", "SUCCESSFUL", "com.acme.A"),
                test("com.acme.BTest", "com.acme.Other"),
                test("com.acme.ATest", "com.acme.A"),
            ),
            changed = listOf("com.acme.A"),
        )
        val select = java.util.function.UnaryOperator<String> { if (it == AgentContract.SELECT_PROPERTY) "true" else null }

        assertEquals(
            Verdict.CLASS_RUNS_WHOLE,
            FilterRule.verdictFor(select, decision, "$growing/[test:listed(com.acme.GrowingTest)]", true),
        )
        assertEquals(
            Verdict.SKIPPED,
            FilterRule.verdictFor(select, decision, "[engine:junit-jupiter]/[class:com.acme.BTest]/[method:t()]", true),
        )
    }

    @Test
    fun `a leaf with no recorded children never consults the subtree`(@TempDir dir: File) {
        // For every id the map holds with no children, the short-circuit and the exact rule agree.
        val map = map(dir, test("com.acme.ATest", "com.acme.A"), test("com.acme.BTest", "com.acme.B"),
                      test("com.acme.CTest", "com.acme.C"))
        val decision = decide(map, changed = listOf("com.acme.A"))

        for (cls in listOf("ATest", "BTest", "CTest")) {
            val id = "[engine:junit-jupiter]/[class:com.acme.$cls]/[method:t()]"
            assertEquals(
                decision.reasonFor(id), decision.reasonForTest(id),
                "$cls has no recorded children, so both rules must answer the same",
            )
        }
    }

    @Test
    fun `an ordinary test with no children in the map is decided exactly as before`(@TempDir dir: File) {
        // A leaf with no descendants in the map gets the same answer from both rules.
        val decision = decide(
            map(dir, test("com.acme.ATest", "com.acme.A"), test("com.acme.BTest", "com.acme.B")),
            changed = listOf("com.acme.A"),
        )
        val reached = "[engine:junit-jupiter]/[class:com.acme.ATest]/[method:t()]"
        val untouched = "[engine:junit-jupiter]/[class:com.acme.BTest]/[method:t()]"

        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonForTest(reached))
        assertEquals(Selector.Decision.Reason.SKIPPED, decision.reasonForTest(untouched))
        assertEquals(decision.reasonFor(untouched), decision.reasonForTest(untouched))
    }

    @Test
    fun `a feature the map has never seen is still NOT_IN_MAP rather than skipped`(@TempDir dir: File) {
        // A container with no record and no recorded children is unknown, and unknown runs.
        val decision = decide(
            map(dir, test("com.acme.ATest", "com.acme.A")),
            changed = listOf("com.acme.A"),
        )

        assertEquals(
            Selector.Decision.Reason.NOT_IN_MAP,
            decision.reasonForTest(feature("com.acme.UnseenTest")),
        )
    }

    @Test
    fun `every forcing rule names itself, so nothing downstream matches English for it`(
        @TempDir dir: File,
    ) {
        // Each forcing rule has a different remedy, so each needs a token a script can branch on.
        val m = map(dir, test("A", "com.acme.A"), test("Startup", "com.acme.Boot"))

        assertEquals(
            Selector.Decision.FullRunKind.MAP_UNUSABLE,
            decide(MapReader.read(File(dir, "absent")), changed = listOf("com.acme.A")).fullRunKind(),
        )
        assertEquals(
            Selector.Decision.FullRunKind.UNMAPPABLE_PATHS,
            decide(m, changed = listOf("com.acme.A"), unmappable = listOf("build.gradle.kts"))
                .fullRunKind(),
        )
        assertEquals(
            Selector.Decision.FullRunKind.EMPTY_CHANGE_SET,
            decide(m, changed = emptyList()).fullRunKind(),
        )
        assertEquals(
            Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED,
            decide(m, changed = listOf("com.acme.Ghost")).fullRunKind(),
        )
        assertEquals(
            Selector.Decision.FullRunKind.DAEMON_REFUSED,
            Selector.decide(
                m, ChangeSet.of(listOf("com.acme.A"), emptyList()).withDaemonRefusal("the daemon already refused"),
                emptyList(),
            ).fullRunKind(),
        )
    }

    @Test
    fun `a run that narrows names no forcing kind`(@TempDir dir: File) {
        // The token is the machine-readable half of `fullRunReason`, so it has to be absent in
        // exactly the same case: a selecting run has no forcing reason to report.
        val decision = decide(map(dir, test("A", "com.acme.A")), changed = listOf("com.acme.A"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(null, decision.fullRunKind())
    }

    @Test
    fun `an unusable map forces a full run and says why`(@TempDir dir: File) {
        val decision = decide(MapReader.read(File(dir, "absent")), changed = listOf("com.acme.A"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "no map at")
    }

    @Test
    fun `a wrong-version map forces a full run`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"), version = AgentContract.MAP_SCHEMA_VERSION + 1)

        assertTrue(decide(m, changed = listOf("com.acme.A")).isFullRun)
    }

    @Test
    fun `an unmappable path forces a full run before anything else is considered`(@TempDir dir: File) {
        // Build scripts, resources and dependency versions: coverage says nothing about them, so
        // nothing can be ruled out.
        val m = map(dir, test("A", "com.acme.A"))

        val decision = decide(m, changed = listOf("com.acme.A"), unmappable = listOf("build.gradle.kts"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "build.gradle.kts")
    }

    // Startup work is a first touch of each JVM that ran it. It runs that JVM's tests, and forces
    // only when no touch names it or every test would run.

    private val startup = Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.Startup")

    /** A0 and A1 in JVM a, whose startup window (sequence 1) ran Startup, and B0 in JVM b. */
    private fun startupInJvmA(dir: File, startupTouch: String = "com.acme.Startup", bTouches: List<String> = emptyList()) = map(
        dir,
        test("com.acme.A0", "com.acme.A0"),
        test("com.acme.A1", "com.acme.A1"),
        test("com.acme.B0", "com.acme.B0"),
        test("com.acme.B1", "com.acme.B1"),
        startup,
        positions = listOf(
            "a\t2\t${placed("com.acme.A0")}",
            "a\t3\t${placed("com.acme.A1")}",
            "b\t2\t${placed("com.acme.B0")}",
            "b\t3\t${placed("com.acme.B1")}",
        ),
        firstTouches = listOf("a\t1\t$startupTouch") + bTouches,
    )

    @Test
    fun `a change touching startup coverage forces a full run when it reaches every test`(@TempDir dir: File) {
        val m = map(
            dir,
            test("A", "com.acme.A"),
            startup,
            positions = listOf("j\t2\t${placed("A")}"),
            firstTouches = listOf("j\t1\tcom.acme.Startup"),
        )

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertTrue(decision.isFullRun)
        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "every test depends on")
        assertContains(Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true).forcingKinds(),
            Selector.Decision.FullRunKind.STARTUP_COVERAGE.token())
    }

    @Test
    fun `a change touching startup coverage runs only the tests of the JVM that ran it`(@TempDir dir: File) {
        val m = startupInJvmA(dir)

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.A0")))
        assertTrue(decision.includes(placed("com.acme.A1")))
        assertFalse(decision.includes(placed("com.acme.B0")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true)
        assertEquals(AgentContract.RULE_NONE, rules.forcingKinds())
        assertTrue(Rule.SHARES_JVM_CHANGED_CLASS in rules.rulesFor(placed("com.acme.A0"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `changed bytes in startup coverage run only the tests of the JVM that ran them`(@TempDir dir: File) {
        val m = startupInJvmA(dir)

        val decision = decide(m, changed = listOf("com.acme.A1"), bytes = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.A0")))
        assertFalse(decision.includes(placed("com.acme.B0")))
    }

    @Test
    fun `a change touching startup coverage that no JVM's first touches date forces a full run`(@TempDir dir: File) {
        // The startup record outlived the touches a later full run wrote, so no JVM vouches for it.
        val m = startupInJvmA(dir, startupTouch = "com.acme.Elsewhere")

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "which no JVM's first touches name")
        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE.token(),
            Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true).forcingKinds())
    }

    @Test
    fun `a change touching a class no test owns first run after a test of its JVM runs every test of that JVM`(@TempDir dir: File) {
        // A teardown between classes, or a shutdown tail, is recorded as no test's: A0's class may
        // have run Startup after A0, so A0 runs although its JVM touched Startup after it.
        val m = startupInJvmA(dir, startupTouch = "com.acme.Other", bTouches = listOf("a\t4\tcom.acme.Startup"))

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.A0")))
        assertTrue(decision.includes(placed("com.acme.A1")))
        assertFalse(decision.includes(placed("com.acme.B0")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true)
        assertEquals(AgentContract.RULE_NONE, rules.forcingKinds())
        assertTrue(Rule.SHARES_JVM_CHANGED_CLASS in rules.rulesFor(placed("com.acme.A0"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `changed bytes in startup coverage first run after a test of its JVM run every test of that JVM`(@TempDir dir: File) {
        val m = startupInJvmA(dir, startupTouch = "com.acme.Other", bTouches = listOf("a\t4\tcom.acme.Startup"))

        val decision = decide(m, changed = listOf("com.acme.A1"), bytes = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.A0")))
        assertFalse(decision.includes(placed("com.acme.B0")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.A1"), emptyList()).withChangedBytes(listOf("com.acme.Startup")), true)
        assertTrue(Rule.SHARES_JVM_CHANGED_BYTES in rules.rulesFor(placed("com.acme.A0"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `a startup change touched between two classes of a JVM runs the class before the touch`(@TempDir dir: File) {
        // The touch at 3 may be C1's class teardown: C1's tests run although they came before it.
        val m = map(
            dir,
            test("com.acme.C1", "com.acme.C1"),
            test("com.acme.C1b", "com.acme.C1"),
            test("com.acme.C2", "com.acme.C2"),
            test("com.acme.B0", "com.acme.B0"),
            startup,
            positions = listOf(
                "a\t1\t${placed("com.acme.C1")}",
                "a\t2\t${placed("com.acme.C1b")}",
                "a\t4\t${placed("com.acme.C2")}",
                "b\t1\t${placed("com.acme.B0")}",
            ),
            firstTouches = listOf("a\t3\tcom.acme.Startup"),
        )

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.C1")))
        assertTrue(decision.includes(placed("com.acme.C1b")))
        assertTrue(decision.includes(placed("com.acme.C2")))
        assertFalse(decision.includes(placed("com.acme.B0")))
    }

    @Test
    fun `a change no test owns touched after a vintage test runs that test's class`(@TempDir dir: File) {
        // A JUnit 4 class's @AfterClass before a Jupiter class: the vintage id names no class, so
        // the window is no test's and its JVM's tests run, the class whose teardown it was included.
        val vintage = "[engine:junit-vintage]/[runner:com.acme.A1]/[test:t(com.acme.A1)]"
        val m = map(
            dir,
            test("com.acme.A0", "com.acme.Other"),
            Triple(vintage, "SUCCESSFUL", "com.acme.Other"),
            test("com.acme.A2", "com.acme.Other"),
            test("com.acme.B0", "com.acme.Other"),
            Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.Codec"),
            positions = listOf(
                "a\t1\t${placed("com.acme.A0")}",
                "a\t2\t$vintage",
                "a\t4\t${placed("com.acme.A2")}",
                "b\t1\t${placed("com.acme.B0")}",
            ),
            firstTouches = listOf("a\t3\tcom.acme.Codec"),
        )

        val decision = decide(m, changed = listOf("com.acme.Codec"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(vintage))
        assertFalse(decision.includes(placed("com.acme.B0")))
    }

    @Test
    fun `a startup change runs every test of a JVM that touched every class after its first test`(@TempDir dir: File) {
        // From its touch of every class on, b's touches no longer say what it ran, Startup included.
        // B1's class is the last before the touch, which its teardown may have taken; B0's is not.
        val m = startupInJvmA(dir, startupTouch = "com.acme.Other",
            bTouches = listOf("b\t4\t${AgentContract.FIRST_TOUCH_ANY}"))

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.B0")))
        assertFalse(decision.includes(placed("com.acme.A0")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true)
        assertTrue(Rule.SHARES_JVM_UNOBSERVED in rules.rulesFor(placed("com.acme.B0"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `a startup change in changed bytes runs every test of a JVM that touched every class after its first test`(@TempDir dir: File) {
        val m = startupInJvmA(dir, startupTouch = "com.acme.Other",
            bTouches = listOf("b\t4\t${AgentContract.FIRST_TOUCH_ANY}"))

        val decision = decide(m, changed = listOf("com.acme.A1"), bytes = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.B0")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.A1"), emptyList()).withChangedBytes(listOf("com.acme.Startup")), true)
        assertTrue(Rule.SHARES_JVM_UNOBSERVED in rules.rulesFor(placed("com.acme.B0"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `an edited test class in startup coverage a named touch dates after its first test runs every test of that JVM`(@TempDir dir: File) {
        val m = map(
            dir,
            test("com.acme.EarlierTest", "com.acme.EarlierTest"),
            test("com.acme.EditedTest", "com.acme.EditedTest"),
            test("com.acme.ElsewhereTest", "com.acme.ElsewhereTest"),
            Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.EditedTest"),
            positions = listOf(
                "j\t2\t${placed("com.acme.EarlierTest")}",
                "j\t3\t${placed("com.acme.EditedTest")}",
                "k\t2\t${placed("com.acme.ElsewhereTest")}",
            ),
            namedTouches = listOf("j\t4\tcom.acme.EditedTest"),
        )

        val decision = decide(m, changed = listOf("com.acme.EditedTest"), exempt = listOf("com.acme.EditedTest"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.EarlierTest")))
        assertFalse(decision.includes(placed("com.acme.ElsewhereTest")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.EditedTest"), emptyList())
            .withExemptTestClasses(listOf("com.acme.EditedTest")).withOwnTestClasses(listOf("com.acme.EditedTest")), true)
        assertTrue(Rule.SHARES_JVM_CHANGED_CLASS in rules.rulesFor(placed("com.acme.EarlierTest"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `a startup change one JVM first ran after its first test runs every test without saying every test depends on it`(@TempDir dir: File) {
        val m = map(
            dir,
            test("A", "com.acme.A"),
            startup,
            positions = listOf("j\t2\t${placed("A")}"),
            firstTouches = listOf("j\t3\tcom.acme.Startup"),
        )

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "of com.acme.Startup, and the shared-JVM windows select every test")
        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE.token(),
            Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true).forcingKinds())
    }

    @Test
    fun `changed bytes in startup coverage that no JVM's first touches date force a full run`(@TempDir dir: File) {
        val decision = decide(
            startupInJvmA(dir, startupTouch = "com.acme.Elsewhere"),
            changed = listOf("com.acme.A1"),
            bytes = listOf("com.acme.Startup"),
        )

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
    }

    @Test
    fun `an edited test class in startup coverage that no named touch dates forces a full run`(@TempDir dir: File) {
        // Its discovery load is no date for it: only named touches and its own tests are.
        val m = map(
            dir,
            test("com.acme.EarlierTest", "com.acme.EarlierTest"),
            test("com.acme.EditedTest", "com.acme.EditedTest"),
            test("com.acme.ElsewhereTest", "com.acme.ElsewhereTest"),
            Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.EditedTest"),
            positions = listOf(
                "j\t2\t${placed("com.acme.EarlierTest")}",
                "j\t3\t${placed("com.acme.EditedTest")}",
                "k\t2\t${placed("com.acme.ElsewhereTest")}",
            ),
            firstTouches = listOf("j\t0\tcom.acme.EditedTest", "k\t0\tcom.acme.EditedTest"),
        )

        val decision = decide(m, changed = listOf("com.acme.EditedTest"), exempt = listOf("com.acme.EditedTest"))

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
    }

    @Test
    fun `a change touching startup coverage forces a full run when another JVM touched every class`(@TempDir dir: File) {
        // b's touch of every class says its touches are incomplete, not that it ran Startup.
        val m = startupInJvmA(dir, bTouches = listOf("b\t0\t${AgentContract.FIRST_TOUCH_ANY}"))

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "the shared-JVM windows select every test")
        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE.token(),
            Selector.rules(m, ChangeSet.of(listOf("com.acme.Startup"), emptyList()), true).forcingKinds())
    }

    @Test
    fun `a change touching startup coverage under the optimistic mode forces a full run`(@TempDir dir: File) {
        // The mode drops the very windows that stand in for the force.
        val decision = Selector.decide(
            startupInJvmA(dir), ChangeSet.of(listOf("com.acme.Startup"), emptyList()), emptyList(), Strictness.OPTIMISTIC,
        )

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
    }

    @Test
    fun `a test with no position runs when a change touches startup coverage`(@TempDir dir: File) {
        val m = map(
            dir,
            test("com.acme.A0", "com.acme.A0"),
            test("com.acme.B0", "com.acme.B0"),
            test("com.acme.Unplaced", "com.acme.Unplaced"),
            startup,
            positions = listOf("a\t2\t${placed("com.acme.A0")}", "b\t2\t${placed("com.acme.B0")}"),
            firstTouches = listOf("a\t1\tcom.acme.Startup"),
        )

        val decision = decide(m, changed = listOf("com.acme.Startup"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.Unplaced")))
        assertFalse(decision.includes(placed("com.acme.B0")))
    }

    @Test
    fun `an edited test class whose code ran at startup runs every test of that JVM`(@TempDir dir: File) {
        // A window no test owns names every class it ran, so the edited class is dated at its start.
        val m = map(
            dir,
            test("com.acme.EarlierTest", "com.acme.EarlierTest"),
            test("com.acme.EditedTest", "com.acme.EditedTest"),
            test("com.acme.ElsewhereTest", "com.acme.ElsewhereTest"),
            Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.EditedTest"),
            positions = listOf(
                "j\t2\t${placed("com.acme.EarlierTest")}",
                "j\t3\t${placed("com.acme.EditedTest")}",
                "k\t2\t${placed("com.acme.ElsewhereTest")}",
            ),
            firstTouches = listOf("j\t0\tcom.acme.EditedTest", "k\t0\tcom.acme.EditedTest"),
            namedTouches = listOf("j\t1\tcom.acme.EditedTest"),
        )

        val decision = decide(m, changed = listOf("com.acme.EditedTest"), exempt = listOf("com.acme.EditedTest"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.EarlierTest")))
        assertFalse(decision.includes(placed("com.acme.ElsewhereTest")))
    }

    @Test
    fun `a change to a class the map has never seen forces a full run`(@TempDir dir: File) {
        // Uncovered and unrecorded are indistinguishable, and only one of them is safe to act on.
        val m = map(dir, test("A", "com.acme.A"))

        val decision = decide(m, changed = listOf("com.acme.Ghost"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "com.acme.Ghost")
    }

    @Test
    fun `one unknown class among known ones is enough`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"))

        assertTrue(decide(m, changed = listOf("com.acme.A", "com.acme.Ghost")).isFullRun)
    }

    @Test
    fun `a nested type of a class the change names does not force a full run`(@TempDir dir: File) {
        // A file declaring `private class Inner` inside `Outer` yields the prefix com.acme.Inner,
        // while the class compiles to com.acme.Outer$Inner.
        val m = map(dir, test("A", "com.acme.Outer\$Inner"))

        val decision = decide(m, changed = listOf("com.acme.Outer", "com.acme.Inner"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes("[engine:junit-jupiter]/[class:A]/[method:t()]"))
    }

    @Test
    fun `an unrelated class's nested type cannot certify a prefix as known`(@TempDir dir: File) {
        // Why the nested match is anchored on the outer class: com.acme.Other$Comment is coverage
        // of an unrelated file, and matching the simple name alone would skip the full run that
        // an uncovered com.acme.Comment requires.
        val m = map(dir, test("A", "com.acme.Other\$Comment"))

        val decision = decide(m, changed = listOf("com.acme.Comment"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "com.acme.Comment")
    }

    @Test
    fun `a same-named class in another package still forces a full run`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.Outer\$Inner"))

        assertTrue(decide(m, changed = listOf("com.other.Outer", "com.other.Inner")).isFullRun)
    }

    @Test
    fun `a package sharing a name prefix is not the same package`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acmecorp.Outer\$Inner"))

        assertTrue(decide(m, changed = listOf("com.acme.Outer", "com.acme.Inner")).isFullRun)
    }

    @Test
    fun `a deeper package is not matched by a shorter one`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.Outer\$Inner"))

        assertTrue(decide(m, changed = listOf("com.acme.rules.Outer", "com.acme.rules.Inner")).isFullRun)
    }

    @Test
    fun `a deeply nested type is matched at any level`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.Outer\$Mid\$Inner"))

        assertFalse(decide(m, changed = listOf("com.acme.Outer", "com.acme.Mid")).isFullRun)
        assertFalse(decide(m, changed = listOf("com.acme.Outer", "com.acme.Inner")).isFullRun)
    }

    @Test
    fun `a trailing dollar does not match an empty simple name`(@TempDir dir: File) {
        // Java's split drops trailing empty segments and Kotlin's keeps them; scanning avoids the
        // divergence, and an empty simple name must match nothing in either language.
        val m = map(dir, test("A", "com.acme.Outer\$"))

        assertTrue(decide(m, changed = listOf("com.acme.")).isFullRun)
    }

    @Test
    fun `a full run includes tests the map has never seen`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"))

        val decision = decide(m, unmappable = listOf("build.gradle.kts"), discovered = listOf("brand-new"))

        assertTrue(decision.includes("brand-new"))
    }

    @Test
    fun `a class in the recorded scope but absent from the map still forces a full run`(
        @TempDir dir: File,
    ) {
        // The scope cannot prove a class untested: a file may declare a differently named type,
        // JaCoCo excludes are not in the scope, interfaces carry no probes, and records merge from
        // runs with an older scope.
        val m = map(dir, test("A", "com.acme.A"), scope = listOf("com.acme"))

        val decision = decide(m, changed = listOf("com.acme.Untested"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "com.acme.Untested")
    }

    @Test
    fun `the recorded scope is readable, because it is provenance worth keeping`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"), scope = listOf("com.acme", "org.other"))

        assertEquals(listOf("com.acme", "org.other"), m.instrumentationScope())
    }

    @Test
    fun `an empty change set forces a full run rather than selecting nothing`(@TempDir dir: File) {
        // The default base is HEAD, so committing and then running tests yields exactly this;
        // reading it as "nothing changed" would run almost nothing.
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B"))

        val decision = decide(m)

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "empty")
    }

    @Test
    fun `a path the daemon said nothing about keeps forcing`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"))

        assertTrue(
            decide(m, changed = listOf("com.acme.A"), unmappable = listOf("README.md")).isFullRun
        )
    }

    @Test
    fun `a class nothing loaded and nothing executed is untested, when the daemon proved the rest`(
        @TempDir dir: File,
    ) {
        // The only rule that reasons from absence, so it needs every condition: the daemon proved
        // the class instrumented, recordable and named in no resource, and nothing loaded it.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A", "com.acme.Helper"))

        val decision = decide(
            m,
            changed = listOf("com.acme.NeverLoaded"),
            provable = listOf("com.acme.NeverLoaded"),
        )

        assertFalse(decision.isFullRun)
    }

    @Test
    fun `a class the daemon could not vouch for still forces, however absent it is`(
        @TempDir dir: File,
    ) {
        // Absent from the union and absent from coverage, and it still forces: the daemon said
        // nothing about whether it was instrumented, recordable, or named in a resource.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A", "com.acme.Helper"))

        val decision = decide(m, changed = listOf("com.acme.NeverLoaded"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "com.acme.NeverLoaded")
    }

    @Test
    fun `a class something loaded but nothing executed forces, even when the daemon vouched for it`(
        @TempDir dir: File,
    ) {
        // A test can reflect over a class's fields, annotations and enum constants without
        // executing a line of it. Coverage sees nothing; the loaded union sees the load.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A", "com.acme.Introspected"))

        val decision = decide(
            m,
            changed = listOf("com.acme.Introspected"),
            provable = listOf("com.acme.Introspected"),
        )

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "com.acme.Introspected")
    }

    @Test
    fun `without a union, a vouched-for class still forces`(@TempDir dir: File) {
        // Presence in the union is the evidence; its absence is only the last of several
        // conditions. With no union at all there is no evidence of anything.
        val m = map(dir, test("A", "com.acme.A"))

        assertTrue(
            decide(
                m,
                changed = listOf("com.acme.NeverLoaded"),
                provable = listOf("com.acme.NeverLoaded"),
            ).isFullRun
        )
    }

    @Test
    fun `a union recorded under a build-script filter narrows only a run under the same filter`(@TempDir dir: File) {
        // Recorded with tests left out, it lacks what they load: a run that runs them, under another
        // filter or none, would skip them for a class only they load.
        map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A"), loadedBy = MapReader.loadedProvenance("tags"))
        fun fullRunUnder(filter: String?) = decide(
            MapReader.read(dir, filter),
            changed = listOf("com.acme.NeverLoaded"),
            provable = listOf("com.acme.NeverLoaded"),
        ).isFullRun

        assertFalse(fullRunUnder("tags"), "the run under the same filter did not trust its union")
        assertTrue(fullRunUnder("other tags"), "a run under another filter trusted the union")
        assertTrue(fullRunUnder(null), "an unfiltered run trusted a filtered union")
    }

    @Test
    fun `an unfiltered union narrows only an unfiltered run`(@TempDir dir: File) {
        map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A"))

        assertTrue(
            decide(
                MapReader.read(dir, "tags"),
                changed = listOf("com.acme.NeverLoaded"),
                provable = listOf("com.acme.NeverLoaded"),
            ).isFullRun
        )
    }

    @Test
    fun `a union from a selecting run cannot license the narrowing either`(@TempDir dir: File) {
        val m = map(
            dir,
            test("A", "com.acme.A"),
            loaded = listOf("com.acme.A"),
            loadedBy = "selecting",
        )

        assertTrue(
            decide(
                m,
                changed = listOf("com.acme.NeverLoaded"),
                provable = listOf("com.acme.NeverLoaded"),
            ).isFullRun
        )
    }

    @Test
    fun `a class outside what the union recorded forces, because absence there means we were not looking`(
        @TempDir dir: File,
    ) {
        val m = map(
            dir,
            test("A", "com.acme.A"),
            loaded = listOf("com.acme.A"),
            loadedScope = listOf("com.acme"),
        )

        assertTrue(
            decide(
                m,
                changed = listOf("org.other.NeverLoaded"),
                provable = listOf("org.other.NeverLoaded"),
            ).isFullRun
        )
    }

    @Test
    fun `a sibling class of the changed file counts as loaded`(@TempDir dir: File) {
        // One source file compiles to several classes. The union holds their runtime names, so
        // `Foo$Inner` being loaded means `Foo.kt` was loaded, and the rule must refuse.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A", "com.acme.Thing" + "$" + "Inner"))

        assertTrue(
            decide(
                m,
                changed = listOf("com.acme.Thing"),
                provable = listOf("com.acme.Thing"),
            ).isFullRun
        )
    }

    @Test
    fun `a class the task loaded but never executed still forces`(@TempDir dir: File) {
        // Interfaces, annotations and constant holders carry no probes, so they can be used without
        // appearing in coverage.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A", "com.acme.Marker"))

        val decision = decide(m, changed = listOf("com.acme.Marker"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "com.acme.Marker")
    }

    @Test
    fun `a class excluded from instrumentation is loaded, so it still forces`(@TempDir dir: File) {
        // The host's JaCoCo excludes keep a class out of coverage, but the JVM still loads it.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.A", "com.acme.Excluded"))

        assertTrue(decide(m, changed = listOf("com.acme.Excluded")).isFullRun)
    }

    @Test
    fun `a union recorded by a selecting run is refused`(@TempDir dir: File) {
        // Such a run loaded only what its selected tests needed, so believing it would let the
        // selector skip more on the strength of less.
        val m = map(
            dir,
            test("A", "com.acme.A"),
            loaded = listOf("com.acme.A"),
            loadedBy = "selecting",
        )

        assertTrue(decide(m, changed = listOf("com.acme.NeverLoaded")).isFullRun)
    }

    @Test
    fun `no union recorded means the old answer`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"))

        assertTrue(decide(m, changed = listOf("com.acme.NeverLoaded")).isFullRun)
    }

    @Test
    fun `a class outside the scope the union was recorded under still forces`(@TempDir dir: File) {
        // The union is filtered before it is written, so outside the filter its silence means only
        // that nobody was looking.
        val m = map(
            dir,
            test("A", "com.acme.A"),
            loaded = listOf("com.acme.A"),
            loadedScope = listOf("com.acme"),
        )

        val decision = decide(m, changed = listOf("org.elsewhere.Thing"))

        assertTrue(decision.isFullRun)
        assertContains(decision.fullRunReason(), "org.elsewhere.Thing")
    }

    @Test
    fun `a union with no recorded scope proves nothing`(@TempDir dir: File) {
        // Maps without a recorded scope keep the safe answer.
        val m = map(
            dir,
            test("A", "com.acme.A"),
            loaded = listOf("com.acme.A"),
            loadedScope = null,
        )

        assertTrue(decide(m, changed = listOf("com.acme.NeverLoaded")).isFullRun)
    }

    @Test
    fun `a loaded class is matched by source file, not by exact name`(@TempDir dir: File) {
        // One file compiles to several classes: nested types, and the FileKt class Kotlin puts
        // top-level declarations in. Matching by equality would call a loaded class never-loaded.
        val m = map(dir, test("A", "com.acme.A"), loaded = listOf("com.acme.UtilsKt\u0024doThing\u00241"))

        assertTrue(decide(m, changed = listOf("com.acme.Utils")).isFullRun)
    }

    @Test
    fun `a new test method in a class the map already knows is still run`(@TempDir dir: File) {
        // Matching at class granularity would read a brand new test as known, so it would never run.
        val cls = "[engine:junit-jupiter]/[class:Alpha]"
        val m = map(
            dir,
            Triple("$cls/[method:existing()]", "SUCCESSFUL", "com.acme.A"),
            test("Beta", "com.acme.B"),
        )

        val decision = decide(m, changed = listOf("com.acme.B"))

        assertFalse(decision.isFullRun)
        assertTrue(decision.includes("$cls/[method:brandNew()]"))
    }

    @Test
    fun `a template whose invocations are recorded is not treated as unseen`(@TempDir dir: File) {
        // Capture records one id per iteration while discovery yields the template, and those ids
        // are children of the template's own.
        val template = "[engine:junit-jupiter]/[class:Alpha]/[test-template:t()]"
        val m = map(
            dir,
            Triple("$template/[test-template-invocation:#1]", "SUCCESSFUL", "com.acme.A"),
            test("Beta", "com.acme.B"),
        )

        val decision = decide(m, changed = listOf("com.acme.B"))

        assertFalse(decision.isFullRun)
        assertFalse(decision.includes(template))
    }

    @Test
    fun `a test whose coverage intersects the change is selected`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B"))

        val decision = decide(m, changed = listOf("com.acme.A"))

        assertFalse(decision.isFullRun)
        assertTrue(decision.includes("[engine:junit-jupiter]/[class:A]/[method:t()]"))
        assertFalse(decision.includes("[engine:junit-jupiter]/[class:B]/[method:t()]"))
    }

    @Test
    fun `a kotlin file of top-level functions selects the tests covering its FileKt class`(
        @TempDir dir: File,
    ) {
        // Matching only `Utils` and `Utils$Nested` would select nothing.
        val m = map(dir, test("A", "com.acme.UtilsKt"), test("B", "com.acme.Other"))

        assertTrue(decide(m, changed = listOf("com.acme.Utils")).includes("[engine:junit-jupiter]/[class:A]/[method:t()]"))
    }

    @Test
    fun `a lambda inside a top-level function is still matched`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.UtilsKt\$doThing\$1"))

        assertEquals(1, decide(m, changed = listOf("com.acme.Utils")).selectedCount())
    }

    @Test
    fun `an unrelated class sharing a name prefix is not matched`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.Utils"), test("B", "com.acme.UtilsHelper"))

        val decision = decide(m, changed = listOf("com.acme.Utils"))

        assertEquals(1, decision.selectedCount())
    }

    @Test
    fun `setup coverage selects its own class and not its siblings`(@TempDir dir: File) {
        val alpha = "[engine:junit-jupiter]/[class:Alpha]"
        val m = map(
            dir,
            Triple("$alpha/[method:a()]", "SUCCESSFUL", "com.acme.A"),
            Triple("$alpha/[method:b()]", "SUCCESSFUL", "com.acme.A"),
            Triple("[engine:junit-jupiter]/[class:Beta]/[method:c()]", "SUCCESSFUL", "com.acme.B"),
            Triple("${AgentContract.CLASS_SCOPED_RECORD_PREFIX}$alpha", "NONE", "com.acme.Setup"),
        )

        val decision = decide(m, changed = listOf("com.acme.Setup"))

        assertFalse(decision.isFullRun)
        assertEquals(2, decision.selectedCount())
        assertTrue(decision.includes("$alpha/[method:a()]"))
        assertFalse(decision.includes("[engine:junit-jupiter]/[class:Beta]/[method:c()]"))
    }

    @Test
    fun `a boundary window between two classes selects both`(@TempDir dir: File) {
        val alpha = "[engine:junit-jupiter]/[class:Alpha]"
        val beta = "[engine:junit-jupiter]/[class:Beta]"
        val m = map(
            dir,
            Triple("$alpha/[method:a()]", "SUCCESSFUL", "com.acme.A"),
            Triple("$beta/[method:b()]", "SUCCESSFUL", "com.acme.B"),
            Triple("[engine:junit-jupiter]/[class:Gamma]/[method:c()]", "SUCCESSFUL", "com.acme.C"),
            Triple("${AgentContract.CLASS_SCOPED_RECORD_PREFIX}$alpha|$beta", "NONE", "com.acme.Boundary"),
        )

        assertEquals(2, decide(m, changed = listOf("com.acme.Boundary")).selectedCount())
    }

    @Test
    fun `a window a Spock specification shares selects its features and their iterations`(@TempDir dir: File) {
        val alpha = "[engine:spock]/[spec:dev.AlphaSpec]"
        val beta = "[engine:spock]/[spec:dev.BetaSpec]"
        val m = map(
            dir,
            Triple("$alpha/[feature:a]", "SUCCESSFUL", "com.acme.A"),
            Triple("$beta/[feature:b]/[iteration:0]", "SUCCESSFUL", "com.acme.B"),
            Triple("[engine:spock]/[spec:dev.GammaSpec]/[feature:c]", "SUCCESSFUL", "com.acme.C"),
            Triple("${AgentContract.CLASS_SCOPED_RECORD_PREFIX}$alpha|$beta", "NONE", "com.acme.Boundary"),
        )

        val decision = decide(m, changed = listOf("com.acme.Boundary"))

        assertTrue(decision.includes("$alpha/[feature:a]"))
        assertTrue(decision.includes("$beta/[feature:b]/[iteration:0]"))
        assertFalse(decision.includes("[engine:spock]/[spec:dev.GammaSpec]/[feature:c]"))
    }

    @Test
    fun `class-scoped and unattributed records are not counted as tests`(@TempDir dir: File) {
        val m = map(
            dir,
            test("A", "com.acme.A"),
            Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.Startup"),
            Triple("${AgentContract.CLASS_SCOPED_RECORD_PREFIX}[engine:junit-jupiter]/[class:A]", "NONE", "com.acme.Setup"),
        )

        assertEquals(1, decide(m, changed = listOf("com.acme.A")).knownTests())
    }

    @Test
    fun `a test not known to have passed runs even when its coverage is untouched`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B", outcome = "FAILED"))

        val decision = decide(m, changed = listOf("com.acme.A"))

        assertTrue(decision.includes("[engine:junit-jupiter]/[class:B]/[method:t()]"))
    }

    @Test
    fun `an unrecognised outcome resolves toward running the test`(@TempDir dir: File) {
        // Every other ambiguity in this file resolves that way; an outcome we cannot read must too.
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B", outcome = "UNKNOWN"))

        assertTrue(decide(m, changed = listOf("com.acme.A")).includes("[engine:junit-jupiter]/[class:B]/[method:t()]"))
    }

    @Test
    fun `a discovered test absent from the map is selected`(@TempDir dir: File) {
        // A newly added test has no record, so no change can ever intersect it.
        val m = map(dir, test("A", "com.acme.A"))
        val newTest = "[engine:junit-jupiter]/[class:Brand]/[method:new()]"

        assertTrue(decide(m, changed = listOf("com.acme.A"), discovered = listOf(newTest)).includes(newTest))
    }

    @Test
    fun `a parameterised invocation is not treated as unmapped when its class is known`(
        @TempDir dir: File,
    ) {
        // Capture records invocations per iteration while discovery yields template ids, so a naive
        // comparison would mark every parameterised test unmapped forever.
        val cls = "[engine:junit-jupiter]/[class:Alpha]"
        val m = map(
            dir,
            Triple("$cls/[test-template:t()]/[test-template-invocation:#1]", "SUCCESSFUL", "com.acme.A"),
            test("Beta", "com.acme.B"),
        )

        // com.acme.B is known to the map, so nothing forces a full run; the template's own coverage
        // is untouched, so the only reason it could be selected is being mistaken for unmapped.
        val decision = decide(m, changed = listOf("com.acme.B"), discovered = listOf("$cls/[test-template:t()]"))

        assertFalse(decision.isFullRun)
        assertFalse(decision.includes("$cls/[test-template:t()]"))
    }

    @Test
    fun `a passing test whose coverage is untouched is not selected`(@TempDir dir: File) {
        // The always-run rules must not quietly become "select everything". Asserted by identity as
        // well as count: a count alone is satisfied by selecting the wrong test.
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B"))

        val decision = decide(m, changed = listOf("com.acme.A"))

        assertEquals(1, decision.selectedCount())
        assertTrue(decision.includes("[engine:junit-jupiter]/[class:A]/[method:t()]"))
        assertFalse(decision.includes("[engine:junit-jupiter]/[class:B]/[method:t()]"))
    }

    @Test
    fun `no change at all is not a reason to skip`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B", outcome = "FAILED"))

        assertTrue(decide(m).isFullRun)
    }

    @Test
    fun `a full run is distinguishable from having selected every test`(@TempDir dir: File) {
        // They run the same tests for entirely different reasons; conflating them hides staleness.
        val m = map(dir, test("A", "com.acme.A"))

        val forced = decide(m, unmappable = listOf("build.gradle.kts"))
        val selected = decide(m, changed = listOf("com.acme.A"))

        assertTrue(forced.isFullRun)
        assertFalse(selected.isFullRun)
        assertEquals(forced.selectedCount(), selected.selectedCount())
    }

    // Classes whose compiled bytes changed with no source change: a weaver's or post-processor's
    // output, which `git diff` cannot see.

    private fun id(name: String) = "[engine:junit-jupiter]/[class:$name]/[method:t()]"

    @Test
    fun `a class whose bytes changed selects the tests that recorded it and no others`(@TempDir dir: File) {
        val m = map(
            dir, test("A", "com.acme.Woven"), test("B", "com.acme.Other"), test("C", "com.acme.Third"),
        )

        val decision = decide(m, changed = listOf("com.acme.Other"), bytes = listOf("com.acme.Woven"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(id("A")))
        assertTrue(decision.includes(id("B")))
        assertFalse(decision.includes(id("C")), "a class nobody rewrote selected an unrelated test")
    }

    @Test
    fun `a class whose bytes changed and that no test recorded forces a full run`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.Other"))

        val decision = decide(m, changed = listOf("com.acme.Other"), bytes = listOf("com.acme.Ghost"))

        assertTrue(decision.isFullRun)
        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "com.acme.Ghost")
    }

    @Test
    fun `changed bytes never anchor the nested-class rule`(@TempDir dir: File) {
        // com.acme.Other$Comment certifies com.acme.Comment only if com.acme.Other is in the change
        // set. Rewritten bytes of Other must select Other's tests without becoming that anchor, or
        // an uncovered com.acme.Comment narrows where it has to force.
        val m = map(dir, test("A", "com.acme.Other\$Comment"), test("B", "com.acme.Other"))

        val decision = decide(m, changed = listOf("com.acme.Comment"), bytes = listOf("com.acme.Other"))

        assertTrue(decision.isFullRun, "changed bytes reached the anchor set of the nested-class rule")
        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, decision.fullRunKind())
    }

    @Test
    fun `no changed bytes leaves the decision exactly as it was`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B"))
        val before = Selector.decide(m, ChangeSet.of(listOf("com.acme.A"), emptyList()), emptyList())

        val after = decide(m, changed = listOf("com.acme.A"), bytes = emptyList())

        for (name in listOf("A", "B")) {
            assertEquals(before.reasonFor(id(name)), after.reasonFor(id(name)))
        }
        assertEquals(before.selectedCount(), after.selectedCount())
    }

    @Test
    fun `changed bytes a changed source accounts for are left to the change set`(@TempDir dir: File) {
        // A recompiled source moves its own bytes too. Its unexecuted anonymous class is the change
        // set's to judge, and must not force as bytes nobody recorded.
        val m = map(dir, test("A", "com.acme.A"), test("B", "com.acme.B"))

        val decision = decide(m, changed = listOf("com.acme.A"), bytes = listOf("com.acme.A", "com.acme.A\$1"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(1, decision.selectedCount())
    }

    @Test
    fun `changed bytes in startup coverage force a full run`(@TempDir dir: File) {
        val m = map(
            dir,
            test("A", "com.acme.A"),
            Triple(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", "com.acme.Startup"),
        )

        val decision = decide(m, changed = listOf("com.acme.A"), bytes = listOf("com.acme.Startup"))

        assertEquals(Selector.Decision.FullRunKind.STARTUP_COVERAGE, decision.fullRunKind())
    }

    @Test
    fun `changed bytes in a class's setup coverage select that class's tests`(@TempDir dir: File) {
        val alpha = "[engine:junit-jupiter]/[class:Alpha]"
        val m = map(
            dir,
            Triple("$alpha/[method:a()]", "SUCCESSFUL", "com.acme.A"),
            test("B", "com.acme.B"),
            Triple("${AgentContract.CLASS_SCOPED_RECORD_PREFIX}$alpha", "NONE", "com.acme.Setup"),
        )

        val decision = decide(m, changed = listOf("com.acme.B"), bytes = listOf("com.acme.Setup"))

        assertTrue(decision.includes("$alpha/[method:a()]"))
    }

    @Test
    fun `changed bytes select on a change set that was accounted for and emptied`(@TempDir dir: File) {
        // Only a path nothing reads changed, so the change set is empty and still means "nothing".
        val m = map(dir, test("A", "com.acme.Woven"), test("B", "com.acme.B"))

        val decision = decide(m, bytes = listOf("com.acme.Woven"), accounted = true)

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(id("A")))
        assertFalse(decision.includes(id("B")))
        // And an empty change set nobody accounted for still forces, whatever the bytes say.
        assertEquals(
            Selector.Decision.FullRunKind.EMPTY_CHANGE_SET,
            decide(m, bytes = listOf("com.acme.Woven")).fullRunKind(),
        )
    }

    @Test
    fun `an empty change set names the base flag the change set file spells, and Gradle's without one`(@TempDir dir: File) {
        val mapDir = File(dir, "map")
        map(mapDir, test("A", "com.acme.A"))
        // Maven's own JVM decides an explanation from this file, where no host property is set.
        val changeSet = File(dir, AgentContract.CHANGE_SET_FILE).apply {
            writeText("${AgentContract.BASE_FLAG_PROPERTY}=-Dyoriwake.base\n${AgentContract.CHANGE_SET_END}\n")
        }
        val properties = mapOf(
            AgentContract.SELECT_PROPERTY to "true",
            AgentContract.CHANGE_SET_FILE_PROPERTY to changeSet.path,
        )

        val maven = FilterRule.decisionFrom(FilterRule.resolveInputs { properties[it] }, mapDir)
        val gradle = decide(MapReader.read(mapDir))

        assertEquals(Selector.Decision.FullRunKind.EMPTY_CHANGE_SET, maven.fullRunKind())
        assertContains(maven.fullRunReason(), "pass -Dyoriwake.base=<ref> to select against a specific base")
        assertContains(gradle.fullRunReason(), "pass -Pyoriwake.base=<ref> to select against a specific base")
    }

    // Code a JVM runs once is credited to the first test that triggers it, so a later test in the
    // same JVM can depend on a class without recording it.

    private fun placed(name: String) = test(name, "").first

    @Test
    fun `a test that ran after its JVM first loaded a changed class is selected`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.FirstTest", "com.acme.Rates"),
                test("com.acme.LaterTest", "com.acme.Other"),
                positions = listOf("j\t2\t${placed("com.acme.FirstTest")}", "j\t4\t${placed("com.acme.LaterTest")}"),
                firstTouches = listOf("j\t2\tcom.acme.Rates"),
            ),
            changed = listOf("com.acme.Rates"),
        )

        assertTrue(decision.includes(placed("com.acme.LaterTest")))
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.LaterTest")))
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(placed("com.acme.FirstTest")))
    }

    // A build-produced classpath file that moved since the capture reaches the tests from its
    // first read on in each JVM that read it.

    private fun recorded(jvm: String) = "$jvm\t0\t${AgentContract.RESOURCE_RECORDED}\t"

    private fun read(jvm: String, sequence: Int, path: String, kind: String = AgentContract.RESOURCE_READ) =
        "$jvm\t$sequence\t$kind\t$path"

    private fun stampMap(dir: File, resourceTouches: List<String>?, listings: List<String>? = null) = map(
        dir,
        test("com.acme.EarlierTest", "com.acme.Other"),
        test("com.acme.ReaderTest", "com.acme.Other"),
        test("com.acme.LaterTest", "com.acme.Other"),
        test("com.acme.ChangedTest", "com.acme.Rates"),
        positions = listOf(
            "j\t2\t${placed("com.acme.EarlierTest")}", "j\t4\t${placed("com.acme.ReaderTest")}",
            "j\t6\t${placed("com.acme.LaterTest")}", "k\t2\t${placed("com.acme.ChangedTest")}",
        ),
        firstTouches = listOf("k\t2\tcom.acme.Rates"),
        resourceTouches = resourceTouches,
        listings = listings,
    )

    @Test
    fun `a moved file runs the tests from its first read on in the JVM that read it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "build/info.properties"))),
            changed = listOf("com.acme.Rates"),
            moved = listOf("build/info.properties"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a test the map holds no position for runs on a moved file`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.PlacedTest", "com.acme.Other"),
                test("com.acme.UnplacedTest", "com.acme.Other"),
                positions = listOf("j\t2\t${placed("com.acme.PlacedTest")}"),
                resourceTouches = listOf(recorded("j")),
            ),
            // The moved file alone: no changed class whose window would place the test too.
            accounted = true,
            moved = listOf("build/info.properties"),
        )

        assertFalse(decision.includes(placed("com.acme.PlacedTest")))
        assertTrue(decision.includes(placed("com.acme.UnplacedTest")))
    }

    @Test
    fun `a moved file no JVM read runs nothing more`(@TempDir dir: File) {
        val decision = decide(
            stampMap(
                dir,
                listOf(
                    recorded("j"), recorded("k"),
                    read("j", 2, "lib.jar!/META-INF/MANIFEST.MF", AgentContract.RESOURCE_LOADER),
                    read("j", 2, "other.properties"),
                ),
            ),
            changed = listOf("com.acme.Rates"),
            moved = listOf("lib.jar!/META-INF/MANIFEST.MF"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertFalse(decision.includes(placed("com.acme.LaterTest")))
        assertTrue(decision.includes(placed("com.acme.ChangedTest")))
    }

    @Test
    fun `a read of the archive holding a moved file reads it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "lib.jar"))),
            changed = listOf("com.acme.Rates"),
            moved = listOf("lib.jar!/META-INF/MANIFEST.MF"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a read of an entry of a moved file reads it`(@TempDir dir: File) {
        // A zip behind a launch script is recorded by its entries; once it is no longer a zip, it
        // moves as a plain file.
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "build/launcher!/greeting.txt"))),
            changed = listOf("com.acme.Rates"),
            moved = listOf("build/launcher"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a JVM that read every file from a point runs from there`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 6, AgentContract.FIRST_TOUCH_ANY))),
            changed = listOf("com.acme.Rates"),
            moved = listOf("build/info.properties"),
        )

        assertFalse(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a JVM whose reads were not recorded runs whole on a moved file`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("k"))),
            changed = listOf("com.acme.Rates"),
            moved = listOf("build/info.properties"),
        )

        assertTrue(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a map without the read table runs every test on a moved file`(@TempDir dir: File) {
        val decision = decide(stampMap(dir, null), changed = listOf("com.acme.Rates"), moved = listOf("build/info.properties"))

        assertTrue(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a malformed read table runs every test on a moved file`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), "j\tnot-a-number\tread\tbuild/info.properties")),
            changed = listOf("com.acme.Rates"),
            moved = listOf("build/info.properties"),
        )

        assertTrue(decision.includes(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `the moved file's window is named as its own rule`(@TempDir dir: File) {
        val rules = Selector.rules(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "build/info.properties"))),
            ChangeSet.of(listOf("com.acme.Rates"), emptyList()).withMovedFiles(listOf("build/info.properties")),
            true,
        )

        assertTrue(Rule.SHARES_JVM_MOVED_CLASSPATH_FILE in rules.rulesFor(placed("com.acme.ReaderTest"), Verdict.SHARES_JVM_WITH_CHANGE))
        assertFalse(Rule.SHARES_JVM_MOVED_CLASSPATH_FILE in rules.rulesFor(placed("com.acme.EarlierTest"), Verdict.SKIPPED))
    }

    // A moved entry that ends in a slash is a directory whose listing answers otherwise.

    private fun listed(jvm: String, sequence: Int, directory: String) = "$jvm\t$sequence\t${AgentContract.LISTING_DIRECTORY}\t$directory"

    private fun listingsOf(jvm: String) = "$jvm\t0\t${AgentContract.LISTINGS_RECORDED}\t"

    private fun afterListings(dir: File, listings: List<String>?, vararg directories: String) = decide(
        stampMap(dir, listOf(recorded("j"), recorded("k")), listings),
        changed = listOf("com.acme.Rates"), moved = directories.toList(),
    )

    @Test
    fun `a changed directory runs the tests from its first listing on in the JVM that listed it`(@TempDir dir: File) {
        val decision = afterListings(dir, listOf(listingsOf("j"), listingsOf("k"), listed("j", 4, "src/test/java")), "./", "src/test/java/")

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a listing of another directory runs nothing more`(@TempDir dir: File) {
        val decision = afterListings(dir, listOf(listingsOf("j"), listingsOf("k"), listed("j", 4, "src/test/resources")), "src/test/java/")

        assertFalse(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.ChangedTest")))
    }

    @Test
    fun `a changed archive runs the tests from its first listing on`(@TempDir dir: File) {
        fun after(archive: String) = afterListings(
            File(dir, archive.filter(Char::isLetter) + "-map"), listOf(listingsOf("j"), listingsOf("k"), "j\t4\t${AgentContract.LISTING_ARCHIVE}\t$archive"), "./", "build/tests.jar!/",
        )

        for (archive in listOf("build/tests.jar", AgentContract.FIRST_TOUCH_ANY)) {
            assertFalse(after(archive).includes(placed("com.acme.EarlierTest")), archive)
            assertTrue(after(archive).includes(placed("com.acme.ReaderTest")), archive)
        }
        assertFalse(after("build/other.jar").includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a JVM that could have listed any directory runs from there`(@TempDir dir: File) {
        val decision = afterListings(dir, listOf(listingsOf("j"), listingsOf("k"), listed("j", 6, AgentContract.FIRST_TOUCH_ANY)), "src/test/java/")

        assertFalse(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a JVM whose listings were not recorded runs whole on a changed directory`(@TempDir dir: File) {
        assertTrue(afterListings(File(dir, "one"), listOf(listingsOf("k")), "src/test/java/").includes(placed("com.acme.EarlierTest")))
        assertTrue(afterListings(File(dir, "none"), null, "src/test/java/").includes(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `a changed directory outside the root project runs every test`(@TempDir dir: File) {
        val decision = afterListings(dir, listOf(listingsOf("j"), listingsOf("k")), AgentContract.FIRST_TOUCH_ANY + "/")

        assertTrue(decision.includes(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `a new class's file asked for before runs the tests from there on`(@TempDir dir: File) {
        val rows = listOf(listingsOf("j"), listingsOf("k"), "j\t4\t${AgentContract.LISTING_NAME}\tcom/acme/NewTest.class")
        val decision = afterListings(File(dir, "asked"), rows, "/newTest.class")

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
        assertFalse(afterListings(File(dir, "other"), rows, "src/test/java/", "/Test.class").includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a moved file alone asks nothing of the listings`(@TempDir dir: File) {
        val decision = afterListings(dir, null, "build/info.properties")

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
    }

    // A path the build declares no test reads, which a test read at capture, runs the tests from
    // that read on in its JVM: evidence adds tests to a declaration, never removes them.

    @Test
    fun `a read ignored path runs the tests from its first read on in the JVM that read it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs/snippets.md"))),
            accounted = true,
            ignored = listOf("docs/snippets.md"),
        )

        assertFalse(decision.isFullRun)
        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
        assertFalse(decision.includes(placed("com.acme.ChangedTest")))
    }

    @Test
    fun `an ignored path no JVM read runs nothing more`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs/other.md"))),
            accounted = true,
            ignored = listOf("docs/snippets.md"),
        )

        assertFalse(decision.isFullRun)
        assertEquals(0, decision.selectedCount())
    }

    @Test
    fun `a read of a directory above an ignored path reads it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs"))),
            accounted = true,
            ignored = listOf("docs/snippets.md"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a read below an ignored path reads it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs/link/a.txt"))),
            accounted = true,
            ignored = listOf("docs/link"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a read inside an ignored clone git lists with a trailing slash reads it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "vendor/clone/a.txt"))),
            accounted = true,
            ignored = listOf("vendor/clone/"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a read beside an ignored path does not read it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs/linkage.txt"))),
            accounted = true,
            ignored = listOf("docs/link"),
        )

        assertFalse(decision.includes(placed("com.acme.ReaderTest")))
    }

    @Test
    fun `a JVM that read every file from a point runs from there on an ignored path`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 6, AgentContract.FIRST_TOUCH_ANY))),
            accounted = true,
            ignored = listOf("docs/snippets.md"),
        )

        assertFalse(decision.includes(placed("com.acme.ReaderTest")))
        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `without recorded reads an ignored path stays left out as declared`(@TempDir dir: File) {
        val unrecorded = decide(
            stampMap(dir, listOf(recorded("k"), read("j", 4, "docs/snippets.md"))),
            accounted = true,
            ignored = listOf("docs/snippets.md"),
        )
        assertEquals(0, unrecorded.selectedCount())

        val noTable = decide(stampMap(File(dir, "none"), null), accounted = true, ignored = listOf("docs/snippets.md"))
        assertFalse(noTable.isFullRun)
        assertEquals(0, noTable.selectedCount())
    }

    @Test
    fun `a test the map holds no position for runs once a JVM read an ignored path`(@TempDir dir: File) {
        val placedOnly = map(
            dir,
            test("com.acme.PlacedTest", "com.acme.Other"),
            test("com.acme.UnplacedTest", "com.acme.Other"),
            positions = listOf("j	2	${placed("com.acme.PlacedTest")}"),
            resourceTouches = listOf(recorded("j"), read("j", 2, "docs/snippets.md")),
        )
        val read = decide(placedOnly, accounted = true, ignored = listOf("docs/snippets.md"))
        assertTrue(read.includes(placed("com.acme.UnplacedTest")))

        val unread = decide(placedOnly, accounted = true, ignored = listOf("docs/other.md"))
        assertFalse(unread.includes(placed("com.acme.UnplacedTest")))
    }

    @Test
    fun `a read of an entry of an ignored archive reads it`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs/x.zip!/e"))),
            accounted = true,
            ignored = listOf("docs/x.zip"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
    }

    private fun recordedSources(jvm: String) = "$jvm\t0\t${AgentContract.RESOURCE_RECORDED}\t${AgentContract.RESOURCE_RECORDED_SOURCES}"

    @Test
    fun `an ignored source file runs every test of a JVM whose record leaves out the sources it opened`(@TempDir dir: File) {
        val before = decide(
            stampMap(dir, listOf(recorded("j"), recordedSources("k"))),
            accounted = true,
            ignored = listOf("docs/snippets/Example.kt"),
        )
        assertTrue(before.includes(placed("com.acme.EarlierTest")))
        assertTrue(before.includes(placed("com.acme.LaterTest")))
        assertFalse(before.includes(placed("com.acme.ChangedTest")))

        val noTable = decide(stampMap(File(dir, "none"), null), accounted = true, ignored = listOf("docs/snippets/Example.kt"))
        assertTrue(noTable.includes(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `an ignored source file no JVM that records its sources read runs nothing more`(@TempDir dir: File) {
        val decision = decide(
            stampMap(dir, listOf(recordedSources("j"), recordedSources("k"))),
            accounted = true,
            ignored = listOf("docs/snippets/Example.kt"),
        )

        assertEquals(0, decision.selectedCount())
    }

    @Test
    fun `an ignored path alone claims no unobserved window`(@TempDir dir: File) {
        val rules = Selector.rules(
            map(
                dir,
                test("com.acme.EarlierTest", "com.acme.Other"),
                positions = listOf("j\t2\t${placed("com.acme.EarlierTest")}"),
                firstTouches = listOf("j\t0\t${AgentContract.FIRST_TOUCH_ANY}"),
                resourceTouches = listOf(recorded("j")),
            ),
            ChangeSet.of(emptyList(), emptyList()).withAccountedFor(true).withIgnoredPaths(listOf("docs/a.md")),
            true,
        )

        assertFalse(Rule.SHARES_JVM_UNOBSERVED in rules.rulesFor(placed("com.acme.EarlierTest"), Verdict.SKIPPED))
    }

    @Test
    fun `the ignored path's window is named as its own rule`(@TempDir dir: File) {
        val rules = Selector.rules(
            stampMap(dir, listOf(recorded("j"), recorded("k"), read("j", 4, "docs/snippets.md"))),
            ChangeSet.of(emptyList(), emptyList()).withAccountedFor(true).withIgnoredPaths(listOf("docs/snippets.md")),
            true,
        )

        assertTrue(Rule.SHARES_JVM_IGNORED_PATH in rules.rulesFor(placed("com.acme.ReaderTest"), Verdict.SHARES_JVM_WITH_CHANGE))
        assertFalse(Rule.SHARES_JVM_IGNORED_PATH in rules.rulesFor(placed("com.acme.EarlierTest"), Verdict.SKIPPED))
    }

    @Test
    fun `a test that ran before its JVM first touched a changed class stays skipped`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.EarlierTest", "com.acme.Other"),
                test("com.acme.FirstTest", "com.acme.Rates"),
                positions = listOf("j\t2\t${placed("com.acme.EarlierTest")}", "j\t4\t${placed("com.acme.FirstTest")}"),
                firstTouches = listOf("j\t4\tcom.acme.Rates"),
            ),
            changed = listOf("com.acme.Rates"),
        )

        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertTrue(decision.includes(placed("com.acme.FirstTest")))
    }

    @Test
    fun `a first touch in one JVM selects nothing that ran in another`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.FirstTest", "com.acme.Rates"),
                test("com.acme.ElsewhereTest", "com.acme.Other"),
                positions = listOf("a\t2\t${placed("com.acme.FirstTest")}", "b\t9\t${placed("com.acme.ElsewhereTest")}"),
                firstTouches = listOf("a\t2\tcom.acme.Rates"),
            ),
            changed = listOf("com.acme.Rates"),
        )

        assertFalse(decision.includes(placed("com.acme.ElsewhereTest")))
    }

    @Test
    fun `a JVM whose touches were not all observed selects every test that ran in it`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.FirstTest", "com.acme.Rates"),
                test("com.acme.UnrelatedTest", "com.acme.Other"),
                positions = listOf("j\t2\t${placed("com.acme.FirstTest")}", "j\t4\t${placed("com.acme.UnrelatedTest")}"),
                firstTouches = listOf("j\t0\t${AgentContract.FIRST_TOUCH_ANY}"),
            ),
            changed = listOf("com.acme.Rates"),
        )

        assertTrue(decision.includes(placed("com.acme.UnrelatedTest")))
    }

    @Test
    fun `a test the map holds no position for runs whenever something changed`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.FirstTest", "com.acme.Rates"),
                test("com.acme.UnplacedTest", "com.acme.Other"),
                positions = listOf("j\t2\t${placed("com.acme.FirstTest")}"),
            ),
            changed = listOf("com.acme.Rates"),
        )

        assertTrue(decision.includes(placed("com.acme.UnplacedTest")))
    }

    @Test
    fun `a class whose bytes changed opens the window at its first touch too`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.FirstTest", "com.acme.Woven"),
                test("com.acme.LaterTest", "com.acme.Other"),
                positions = listOf("j\t2\t${placed("com.acme.FirstTest")}", "j\t4\t${placed("com.acme.LaterTest")}"),
                firstTouches = listOf("j\t2\tcom.acme.Woven"),
            ),
            bytes = listOf("com.acme.Woven"),
            accounted = true,
        )

        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a class some JVM only read the class file of runs the reader, not every test`(@TempDir dir: File) {
        // A class-file reader parses the bytes and loads nothing, so the loaded union lacks it.
        val decision = decide(
            map(
                dir,
                test("com.acme.EarlierTest", "com.acme.Other"),
                test("com.acme.ReaderTest", "com.acme.ReaderTest"),
                loaded = listOf("com.acme.Other", "com.acme.ReaderTest"),
                positions = listOf("j\t1\t${placed("com.acme.EarlierTest")}", "j\t2\t${placed("com.acme.ReaderTest")}"),
                firstTouches = listOf("j\t2\tcom.acme.Codec"),
            ),
            changed = listOf("com.acme.Codec"),
            provable = listOf("com.acme.Codec"),
        )

        assertFalse(decision.isFullRun)
        assertTrue(decision.includes(placed("com.acme.ReaderTest")))
        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `a class some JVM read the class file of, or may have, is not proven untested by its absence`(
        @TempDir dir: File,
    ) {
        // A class-file reader parses the bytes and loads nothing, so the loaded union lacks it.
        val read = map(
            File(dir, "read"),
            test("com.acme.ReaderTest", "com.acme.ReaderTest"),
            loaded = listOf("com.acme.ReaderTest"),
            positions = listOf("j\t2\t${placed("com.acme.ReaderTest")}"),
            firstTouches = listOf("j\t2\tcom.acme.Codec"),
        )
        assertFalse(Selector.leftNoTrace(read, "com.acme.Codec", listOf("com.acme.Codec")))

        // A JVM whose reads were not all observed may have read it, and names nothing to date it by.
        val decision = decide(
            map(
                File(dir, "unobserved"),
                test("com.acme.ReaderTest", "com.acme.ReaderTest"),
                loaded = listOf("com.acme.ReaderTest"),
                positions = listOf("j\t2\t${placed("com.acme.ReaderTest")}"),
                firstTouches = listOf("j\t0\t${AgentContract.FIRST_TOUCH_ANY}"),
            ),
            changed = listOf("com.acme.Codec"),
            provable = listOf("com.acme.Codec"),
        )
        assertTrue(decision.isFullRun)
        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, decision.fullRunKind())
    }

    // A class the tests loaded but never executed (an interface, a mocked collaborator, an exception
    // never thrown) has no coverage, but its first touches date it as they date any changed class.

    @Test
    fun `a changed class no test executed runs the tests from its first touch on in each JVM`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.BeforeTest", "com.acme.Other"),
                test("com.acme.LoaderTest", "com.acme.Other"),
                test("com.acme.AfterTest", "com.acme.Other"),
                test("com.acme.KBeforeTest", "com.acme.Other"),
                test("com.acme.KAfterTest", "com.acme.Other"),
                test("com.acme.ElsewhereTest", "com.acme.Other"),
                positions = listOf(
                    "r/j\t2\t${placed("com.acme.BeforeTest")}", "r/j\t3\t${placed("com.acme.LoaderTest")}",
                    "r/j\t4\t${placed("com.acme.AfterTest")}", "r/k\t4\t${placed("com.acme.KBeforeTest")}",
                    "r/k\t6\t${placed("com.acme.KAfterTest")}", "r/m\t9\t${placed("com.acme.ElsewhereTest")}",
                ),
                firstTouches = listOf("r/j\t3\tcom.acme.Port", "r/k\t6\tcom.acme.Port"),
            ),
            changed = listOf("com.acme.Port"),
        )

        assertFalse(decision.isFullRun)
        for (name in listOf("LoaderTest", "AfterTest", "KAfterTest")) {
            assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.$name")))
        }
        for (name in listOf("BeforeTest", "KBeforeTest", "ElsewhereTest")) {
            assertFalse(decision.includes(placed("com.acme.$name")), name)
        }
    }

    @Test
    fun `a changed class no test executed is dated by a touch of its nested class`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.BeforeTest", "com.acme.Other"),
                test("com.acme.AfterTest", "com.acme.Other"),
                positions = listOf("j\t1\t${placed("com.acme.BeforeTest")}", "j\t2\t${placed("com.acme.AfterTest")}"),
                firstTouches = listOf("j\t2\tcom.acme.Port\$Failure"),
            ),
            changed = listOf("com.acme.Port"),
        )

        assertFalse(decision.isFullRun)
        assertTrue(decision.includes(placed("com.acme.AfterTest")))
        assertFalse(decision.includes(placed("com.acme.BeforeTest")))
    }

    @Test
    fun `a changed class no test executed forces on a map merged from two captures`(@TempDir dir: File) {
        // The other capture's JVM may have run under a scope that left the class out of its touches.
        val decision = decide(
            map(
                dir,
                test("com.acme.LoaderTest", "com.acme.Other"),
                test("com.acme.RetainedTest", "com.acme.Other"),
                positions = listOf(
                    "r1/j\t1\t${placed("com.acme.LoaderTest")}", "r2/j\t1\t${placed("com.acme.RetainedTest")}",
                ),
                firstTouches = listOf("r1/j\t1\tcom.acme.Port"),
            ),
            changed = listOf("com.acme.Port"),
        )

        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, decision.fullRunKind())
    }

    @Test
    fun `a changed class first touched between tests runs the tests of the class before the touch`(@TempDir dir: File) {
        // A teardown between classes runs after the tests of its class, which the window alone would leave out.
        val m = map(
            dir,
            test("com.acme.EarlierTest", "com.acme.Other"),
            test("com.acme.TornDownTest", "com.acme.Other"),
            test("com.acme.NextTest", "com.acme.Other"),
            positions = listOf(
                "j\t1\t${placed("com.acme.EarlierTest")}", "j\t2\t${placed("com.acme.TornDownTest")}",
                "j\t4\t${placed("com.acme.NextTest")}",
            ),
            firstTouches = listOf("j\t3\tcom.acme.Port"),
        )
        val decision = decide(m, changed = listOf("com.acme.Port"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.TornDownTest")))
        assertTrue(decision.includes(placed("com.acme.NextTest")))
        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.Port"), emptyList()), true)
        assertTrue(Rule.SHARES_JVM_CHANGED_CLASS in
            rules.rulesFor(placed("com.acme.TornDownTest"), Verdict.SHARES_JVM_WITH_CHANGE))
    }

    @Test
    fun `a changed class first touched after a skipped test runs the class that ran before it`(@TempDir dir: File) {
        // A skipped test is recorded without running, so it can stand between a teardown and the class it tears down.
        val decision = decide(
            map(
                dir,
                test("com.acme.TornDownTest", "com.acme.Other"),
                test("com.acme.NextTest", "", outcome = "SKIPPED"),
                test("com.acme.LaterTest", "com.acme.Other"),
                positions = listOf(
                    "j\t1\t${placed("com.acme.TornDownTest")}", "j\t2\t${placed("com.acme.NextTest")}",
                    "j\t4\t${placed("com.acme.LaterTest")}",
                ),
                firstTouches = listOf("j\t3\tcom.acme.Port"),
            ),
            changed = listOf("com.acme.Port"),
        )

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.TornDownTest")))
    }

    @Test
    fun `a changed class no test executed forces when a JVM first touched it after its last test`(@TempDir dir: File) {
        // A shutdown hook runs there, and no test runs it again.
        val decision = decide(
            map(
                dir,
                test("com.acme.EarlierTest", "com.acme.Other"),
                test("com.acme.LastTest", "com.acme.Other"),
                positions = listOf("j\t1\t${placed("com.acme.EarlierTest")}", "j\t2\t${placed("com.acme.LastTest")}"),
                firstTouches = listOf("j\t3\tcom.acme.Port"),
            ),
            changed = listOf("com.acme.Port"),
        )

        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, decision.fullRunKind())
    }

    /**
     * Two JVMs of a map: one that dates Port, loading it between BeforeTest and LoaderTest, and one of [other]'s
     * entries in order, which touches Port at [touchedAt]. [nanos] is by place in [other].
     */
    private fun besideADatingJvm(
        dir: File, vararg other: Triple<String, String, String>, nanos: Map<Int, Long>, touchedAt: Int = other.size + 1,
        dated: Boolean = true,
    ) = map(
        dir,
        *other,
        test("com.acme.BeforeTest", "com.acme.Other"),
        test("com.acme.LoaderTest", "com.acme.Other"),
        positions = other.mapIndexed { index, entry -> "r/j\t${index + 1}\t${entry.first}" } +
            listOf("r/k\t1\t${placed("com.acme.BeforeTest")}", "r/k\t2\t${placed("com.acme.LoaderTest")}"),
        firstTouches = listOf("r/j\t$touchedAt\tcom.acme.Port") + if (dated) listOf("r/k\t2\tcom.acme.Port") else emptyList(),
        nanos = nanos,
    )

    // A disabled test's class still runs its setup and teardown, which may start a whole application after
    // the JVM's last test. The test is not known to pass, so every selecting run repeats both.

    @Test
    fun `a JVM in which no test ran leaves a changed class to the JVMs that date it`(@TempDir dir: File) {
        // The decoder writes a disabled test UNKNOWN; the others are a failed setup and an assumption of the class.
        for (outcome in listOf("UNKNOWN", "FAILED", "ABORTED")) {
            val m = besideADatingJvm(
                File(dir, outcome),
                test("com.acme.OffTest", "", outcome), test("com.acme.OffTooTest", "", "UNKNOWN"),
                nanos = mapOf(0 to 0L, 1 to 0L),
            )
            val decision = decide(m, changed = listOf("com.acme.Port"))

            assertFalse(decision.isFullRun, "$outcome: ${decision.fullRunReason()}")
            for (off in listOf("OffTest", "OffTooTest")) {
                assertEquals(Selector.Decision.Reason.NOT_KNOWN_TO_PASS, decision.reasonFor(placed("com.acme.$off")), outcome)
            }
            assertTrue(decision.includes(placed("com.acme.LoaderTest")), outcome)
            assertFalse(decision.includes(placed("com.acme.BeforeTest")), outcome)
            val rules = Selector.rules(m, ChangeSet.of(listOf("com.acme.Port"), emptyList()), true)
            assertEquals(AgentContract.RULE_NONE, rules.forcingKinds(), outcome)
        }
    }

    @Test
    fun `a touch between two tests that did not run and name no class leaves the changed class to the other JVMs`(@TempDir dir: File) {
        val (one, two) = listOf("one", "two").map { "[engine:other]/[test:$it]" }
        fun decided(name: String, outcome: String, nanos: Map<Int, Long>) = decide(
            map(
                File(dir, name),
                Triple(one, outcome, ""), Triple(two, "UNKNOWN", ""),
                test("com.acme.BeforeTest", "com.acme.Other"), test("com.acme.LoaderTest", "com.acme.Other"),
                positions = listOf(
                    "r/j\t1\t$one", "r/j\t3\t$two",
                    "r/k\t1\t${placed("com.acme.BeforeTest")}", "r/k\t2\t${placed("com.acme.LoaderTest")}",
                ),
                firstTouches = listOf("r/j\t2\tcom.acme.Port", "r/k\t2\tcom.acme.Port"),
                nanos = nanos,
            ),
            changed = listOf("com.acme.Port"),
        )

        val decision = decided("off", "UNKNOWN", mapOf(0 to 0L, 1 to 0L))
        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(listOf(one, two, placed("com.acme.LoaderTest")).all(decision::includes))
        assertFalse(decision.includes(placed("com.acme.BeforeTest")))
        // One of them ran: whose teardown took the touch is unknown.
        assertTrue(decided("ran", "SUCCESSFUL", mapOf(1 to 0L)).isFullRun)
    }

    @Test
    fun `a changed class only a JVM in which no test ran touched after its last test forces`(@TempDir dir: File) {
        val off = test("com.acme.OffTest", "", "UNKNOWN")
        val after = besideADatingJvm(File(dir, "after"), off, nanos = mapOf(0 to 0L), dated = false)
        val setup = besideADatingJvm(File(dir, "setup"), off, nanos = mapOf(0 to 0L), touchedAt = 1, dated = false)

        assertEquals(
            Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED,
            decide(after, changed = listOf("com.acme.Port")).fullRunKind(),
        )
        // No later than its first test, the touch opens a window as in any JVM, and the window holds the test.
        val decision = decide(setup, changed = listOf("com.acme.Port"))
        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("com.acme.OffTest")))
    }

    @Test
    fun `a touch after the last test of a JVM in which one ran forces, a disabled last test or not`(@TempDir dir: File) {
        val off = test("com.acme.OffTest", "", "UNKNOWN")
        val passed = test("com.acme.PassedTest", "com.acme.Other")
        val maps = mapOf(
            "disabled last" to besideADatingJvm(File(dir, "last"), passed, off, nanos = mapOf(1 to 0L)),
            "disabled first" to besideADatingJvm(File(dir, "first"), off, passed, nanos = mapOf(0 to 0L)),
            "aborted by an assumption" to besideADatingJvm(File(dir, "aborted"), test("com.acme.OffTest", "", "ABORTED"), nanos = emptyMap()),
            "failed" to besideADatingJvm(File(dir, "failed"), test("com.acme.OffTest", "", "FAILED"), nanos = emptyMap()),
            "of no known duration" to besideADatingJvm(File(dir, "unknown"), off, nanos = mapOf(0 to -1L)),
            "of no duration, but with coverage" to
                besideADatingJvm(File(dir, "covered"), test("com.acme.OffTest", "com.acme.Other", "UNKNOWN"), nanos = mapOf(0 to 0L)),
            "of no duration, but passed" to
                besideADatingJvm(File(dir, "instant"), test("com.acme.OffTest", "", "SUCCESSFUL"), nanos = mapOf(0 to 0L)),
            // Whichever of its records comes last.
            "recorded twice, run first" to besideADatingJvm(File(dir, "ran-off"), passed, passed.copy(second = "UNKNOWN", third = ""), nanos = mapOf(1 to 0L)),
            "recorded twice, run last" to besideADatingJvm(File(dir, "off-ran"), passed.copy(second = "UNKNOWN", third = ""), passed, nanos = mapOf(0 to 0L)),
        )
        for ((name, m) in maps) {
            assertEquals(
                Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED,
                decide(m, changed = listOf("com.acme.Port")).fullRunKind(), name,
            )
        }
    }

    @Test
    fun `a changed class no test executed forces under the optimistic mode`(@TempDir dir: File) {
        // The mode drops the window that is the class's only selector.
        val m = map(
            dir,
            test("com.acme.LoaderTest", "com.acme.Other"),
            positions = listOf("j\t1\t${placed("com.acme.LoaderTest")}"),
            firstTouches = listOf("j\t1\tcom.acme.Port"),
        )

        val optimistic = Selector.decide(
            m, ChangeSet.of(listOf("com.acme.Port"), emptyList()), emptyList(), Strictness.OPTIMISTIC,
        )

        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, optimistic.fullRunKind())
        assertFalse(decide(m, changed = listOf("com.acme.Port")).isFullRun)
    }

    /** The one uncovered class of this decision with the check that refused it, as the record spells it. */
    private fun Selector.Decision.check(name: String): String? {
        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, fullRunKind())
        assertEquals(setOf(name), uncovered().keys)
        assertContains(fullRunReason(), "$name (${uncovered().getValue(name).phrase()})")
        return uncovered().getValue(name).token()
    }

    @Test
    fun `a full run for want of coverage names the check that refused each class`(@TempDir dir: File) {
        val port = "com.acme.Port"
        val covered = test("com.acme.ATest", "com.acme.Other")
        fun forced(name: String, map: MapReader.Result, changed: String = port, change: ChangeSet.() -> ChangeSet = { this }) =
            Selector.decide(map, ChangeSet.of(listOf(changed), emptyList()).withAbsenceProvable(listOf(changed)).change(), emptyList())
                .check(changed).also { assertTrue(it != null, name) }
        val loaded = listOf("com.acme.ATest")
        val whole = map(File(dir, "whole"), covered, loaded = loaded)

        assertFalse(
            Selector.decide(whole, ChangeSet.of(listOf(port), emptyList()).withAbsenceProvable(listOf(port)), emptyList()).isFullRun,
            "every check passed",
        )
        assertEquals("not-judged", forced("no verdict", whole) { withAbsenceProvable(emptyList()) })
        assertEquals("kotlin", forced("the build's", whole) { withAbsenceProvable(emptyList()).withAbsenceRefused(mapOf(port to "kotlin")) })
        for (check in AbsenceCheck.values()) {
            assertEquals(
                check.token(),
                forced(check.name, whole) { withAbsenceProvable(emptyList()).withAbsenceRefused(mapOf(port to check.token())) },
            )
        }
        assertEquals("not-judged", forced("a later release's", whole) { withAbsenceProvable(emptyList()).withAbsenceRefused(mapOf(port to "x")) })
        assertEquals("loaded-classes-unrecorded", forced("no list", map(File(dir, "none"), covered)))
        assertEquals("loaded-classes-silent", forced("elsewhere", whole, changed = "org.other.Port"))
        assertEquals("loaded", forced("listed", map(File(dir, "listed"), covered, loaded = loaded + "$port\$Inner")))
        assertEquals(
            "loaded-or-read",
            forced(
                "touched by a JVM that could have read anything",
                map(
                    File(dir, "touched"), covered, loaded = loaded, positions = listOf("j\t1\t${placed("com.acme.ATest")}"),
                    firstTouches = listOf("j\t0\t${AgentContract.FIRST_TOUCH_ANY}"),
                ),
            ),
        )
    }

    @Test
    fun `a check the build refused a class by decides nothing`(@TempDir dir: File) {
        val m = map(dir, test("com.acme.ATest", "com.acme.Other"), loaded = listOf("com.acme.ATest"))
        val change = ChangeSet.of(listOf("com.acme.Port"), emptyList()).withAbsenceProvable(listOf("com.acme.Port"))

        val decision = Selector.decide(m, change.withAbsenceRefused(mapOf("com.acme.Port" to "constant")), emptyList())

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(emptyMap(), decision.uncovered())
    }

    @Test
    fun `the change set file hands over the check that refused each class`(@TempDir dir: File) {
        val mapDir = File(dir, "map")
        map(mapDir, test("com.acme.ATest", "com.acme.Other"))
        val properties = mapOf(
            AgentContract.CHANGED_CLASSES_PROPERTY to "com.acme.Limits,com.acme.Port",
            AgentContract.ABSENCE_REFUSED_PROPERTY to "com.acme.Limits=constant,com.acme.Port=no-probe",
        )

        val decision = FilterRule.decisionFrom({ properties[it] }, mapDir)

        assertEquals(
            listOf("com.acme.Limits" to AbsenceCheck.CONSTANT, "com.acme.Port" to AbsenceCheck.NO_PROBE),
            decision.uncovered().toList(),
        )
        assertTrue(AgentContract.ABSENCE_REFUSED_PROPERTY in FilterRule.INPUTS, "a recorded decision could not be explained again")
        assertTrue(AgentContract.ABSENCE_REFUSED_PROPERTY in FilterRule.CHANGE_SET_INPUTS, "the change set file is not read for it")
    }

    @Test
    fun `a full run for changed classes no JVM touched names only those`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.LoaderTest", "com.acme.Other"),
                positions = listOf("j\t1\t${placed("com.acme.LoaderTest")}"),
                firstTouches = listOf("j\t1\tcom.acme.Port"),
            ),
            changed = listOf("com.acme.Port", "com.acme.Unseen"),
        )

        assertEquals(Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "com.acme.Unseen")
        assertFalse(decision.fullRunReason().contains("com.acme.Port"))
    }

    // A test class nothing else names is dated by its own first test and by named touches: its
    // discovery-time load, which every test class has, opens no window.

    private val editedTestFirst = listOf("j\t1\tcom.acme.EditedTest")

    @Test
    fun `an exempt test class opens its window at its own first test, not at its discovery load`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.EarlierTest", "com.acme.EarlierTest"),
                test("com.acme.EditedTest", "com.acme.EditedTest"),
                test("com.acme.LaterTest", "com.acme.LaterTest"),
                test("com.acme.ElsewhereTest", "com.acme.ElsewhereTest"),
                positions = listOf(
                    "j\t2\t${placed("com.acme.EarlierTest")}",
                    "j\t3\t${placed("com.acme.EditedTest")}",
                    "j\t4\t${placed("com.acme.LaterTest")}",
                    // Another JVM, which never ran the edited class's tests.
                    "k\t5\t${placed("com.acme.ElsewhereTest")}",
                ),
                firstTouches = editedTestFirst + "k\t1\tcom.acme.EditedTest",
            ),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertTrue(decision.includes(placed("com.acme.EditedTest")))
        assertFalse(decision.includes(placed("com.acme.EarlierTest")))
        assertFalse(decision.includes(placed("com.acme.ElsewhereTest")))
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.LaterTest")))
    }

    @Test
    fun `an edited Spock specification runs its own features and those after it, not those before it`(@TempDir dir: File) {
        val edited = "[engine:spock]/[spec:com.acme.EditedSpec]/[feature:f]"
        val earlier = "[engine:spock]/[spec:com.acme.EarlierSpec]/[feature:f]"
        val later = "[engine:spock]/[spec:com.acme.LaterSpec]/[feature:f]"
        val decision = decide(
            map(
                dir,
                Triple(earlier, "SUCCESSFUL", "com.acme.EarlierSpec"),
                Triple(edited, "SUCCESSFUL", "com.acme.EditedSpec"),
                Triple(later, "SUCCESSFUL", "com.acme.LaterSpec"),
                positions = listOf("j\t2\t$earlier", "j\t3\t$edited", "j\t4\t$later"),
                firstTouches = listOf("j\t1\tcom.acme.EditedSpec"),
            ),
            changed = listOf("com.acme.EditedSpec"),
            exempt = listOf("com.acme.EditedSpec"),
        )

        assertFalse(decision.isFullRun)
        assertTrue(decision.includes(edited))
        assertFalse(decision.includes(earlier))
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(later))
    }

    @Test
    fun `a Kotest spec is not its tests' own class`(@TempDir dir: File) {
        // Only Spock's spec segment names a class; a Kotest spec's load at discovery still dates it.
        val edited = "[engine:kotest]/[spec:com.acme.EditedSpec]/[test:t]"
        val earlier = "[engine:kotest]/[spec:com.acme.EarlierSpec]/[test:t]"
        val decision = decide(
            map(
                dir,
                Triple(earlier, "SUCCESSFUL", "com.acme.EarlierSpec"),
                Triple(edited, "SUCCESSFUL", "com.acme.EditedSpec"),
                positions = listOf("j\t2\t$earlier", "j\t3\t$edited"),
                firstTouches = listOf("j\t1\tcom.acme.EditedSpec"),
            ),
            changed = listOf("com.acme.EditedSpec"),
            exempt = listOf("com.acme.EditedSpec"),
        )

        assertTrue(decision.includes(earlier))
    }

    @Test
    fun `an exempt test class opens its window at its first named touch`(@TempDir dir: File) {
        val decision = decide(
            map(
                dir,
                test("com.acme.LookupTest", "com.acme.LookupTest"),
                test("com.acme.EditedTest", "com.acme.EditedTest"),
                positions = listOf("j\t2\t${placed("com.acme.LookupTest")}", "j\t4\t${placed("com.acme.EditedTest")}"),
                firstTouches = editedTestFirst,
                namedTouches = listOf("j\t2\tcom.acme.EditedTest"),
            ),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertTrue(decision.includes(placed("com.acme.LookupTest")))
    }

    @Test
    fun `a class called exempt that the map holds no test of is dated like any class`(@TempDir dir: File) {
        // A helper in the test output: its code may build state later tests consume.
        val decision = decide(
            map(
                dir,
                test("com.acme.FirstTest", "com.acme.Helper"),
                test("com.acme.LaterTest", "com.acme.LaterTest"),
                positions = listOf("j\t2\t${placed("com.acme.FirstTest")}", "j\t4\t${placed("com.acme.LaterTest")}"),
                firstTouches = listOf("j\t2\tcom.acme.Helper"),
            ),
            changed = listOf("com.acme.Helper"),
            exempt = listOf("com.acme.Helper"),
        )

        assertTrue(decision.includes(placed("com.acme.LaterTest")))
    }

    // An edited test class runs its known tests by a rule of its own: JaCoCo may have left the class
    // uninstrumented, and then its tests' coverage holds nothing of it.

    private fun edited(method: String) = "[engine:junit-jupiter]/[class:com.acme.EditedTest]/[method:$method()]"

    /** EarlierTest, EditedTest's two tests, then [extra], in one JVM that loaded EditedTest at discovery. */
    private fun earlierThenEdited(dir: File, editedCovers: String, vararg extra: Triple<String, String, String>) = map(
        dir,
        Triple(edited("a"), "SUCCESSFUL", editedCovers),
        Triple(edited("b"), "SUCCESSFUL", editedCovers),
        test("com.acme.EarlierTest", "com.acme.Other"),
        *extra,
        positions = listOf("j\t2\t${placed("com.acme.EarlierTest")}", "j\t3\t${edited("a")}", "j\t4\t${edited("b")}") +
            extra.mapIndexed { i, (id, _, _) -> "j\t${5 + i}\t$id" },
        firstTouches = editedTestFirst,
    )

    @Test
    fun `an edited test class with no coverage of itself runs its known tests`(@TempDir dir: File) {
        val decision = decide(
            earlierThenEdited(dir, "com.acme.Calc"),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertFalse(decision.isFullRun)
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("a")))
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("b")))
        assertEquals(Selector.Decision.Reason.SKIPPED, decision.reasonFor(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `an own test class whose bytes moved with no source change runs its known tests`(@TempDir dir: File) {
        // A constant it copied changed: its source did not, its class file did, and no test
        // recorded loading it. The JVM loaded it at discovery, which dates EarlierTest as sharing
        // the JVM with it: a cost, where forcing was the whole suite.
        val decision = decide(
            earlierThenEdited(dir, "com.acme.Calc"),
            bytes = listOf("com.acme.EditedTest"),
            own = listOf("com.acme.EditedTest"),
            accounted = true,
        )

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("a")))
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("b")))
        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `an edited test class whose tests recorded it selects as through its coverage alone`(@TempDir dir: File) {
        val decision = decide(
            earlierThenEdited(dir, "com.acme.Calc,com.acme.EditedTest"),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("a")))
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("b")))
        assertEquals(Selector.Decision.Reason.SKIPPED, decision.reasonFor(placed("com.acme.EarlierTest")))
    }

    @Test
    fun `an edited test class another class names runs its known tests whatever its JVM recorded`(
        @TempDir dir: File,
    ) {
        // Not exempt, so dated like any class; here nothing recorded touching it at all.
        val decision = decide(
            map(
                dir,
                Triple(edited("a"), "SUCCESSFUL", "com.acme.Calc"),
                test("com.acme.LaterTest", "com.acme.Other"),
                positions = listOf("j\t2\t${edited("a")}", "j\t4\t${placed("com.acme.LaterTest")}"),
            ),
            changed = listOf("com.acme.EditedTest"),
            own = listOf("com.acme.EditedTest"),
        )

        assertTrue(decision.includes(edited("a")))
        assertFalse(decision.includes(placed("com.acme.LaterTest")))
    }

    @Test
    fun `a test added to an edited test class runs as new beside its known ones`(@TempDir dir: File) {
        val decision = Selector.decide(
            earlierThenEdited(dir, "com.acme.Calc"),
            ChangeSet.of(listOf("com.acme.EditedTest"), emptyList())
                .withOwnTestClasses(listOf("com.acme.EditedTest"))
                .withExemptTestClasses(listOf("com.acme.EditedTest")),
            listOf(placed("com.acme.EarlierTest"), edited("a"), edited("b"), edited("c")),
        )

        assertEquals(Selector.Decision.Reason.NOT_IN_MAP, decision.reasonFor(edited("c")))
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("a")))
        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(edited("b")))
    }

    @Test
    fun `a nested class's test is a test of the edited outer class`(@TempDir dir: File) {
        val nested = "[engine:junit-jupiter]/[class:com.acme.EditedTest]/[nested-class:Inner]/[method:t()]"
        val decision = decide(
            earlierThenEdited(dir, "com.acme.Calc", Triple(nested, "SUCCESSFUL", "com.acme.Calc")),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertTrue(decision.includes(nested))
    }

    @Test
    fun `a static nested class's test is a test of the edited outer class`(@TempDir dir: File) {
        // Discovered as a class of its own, so its id names the binary name, not the outer class.
        val inner = "[engine:junit-jupiter]/[class:com.acme.EditedTest\$Inner]/[method:t()]"
        val decision = decide(
            earlierThenEdited(dir, "com.acme.Calc", Triple(inner, "SUCCESSFUL", "com.acme.Calc")),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertEquals(Selector.Decision.Reason.REACHES_CHANGE, decision.reasonFor(inner))
    }

    @Test
    fun `a test id with no class segment is dated by its class's discovery load as before`(@TempDir dir: File) {
        val vintage = "[engine:junit-vintage]/[runner:com.acme.EditedTest]/[test:t(com.acme.EditedTest)]"
        val decision = decide(
            map(
                dir,
                Triple(vintage, "SUCCESSFUL", "com.acme.Calc"),
                positions = listOf("j\t2\t$vintage"),
                firstTouches = editedTestFirst,
            ),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
        )

        assertEquals(Selector.Decision.Reason.SHARES_JVM_WITH_CHANGE, decision.reasonFor(vintage))
    }

    @Test
    fun `an edited test class beside a path the map cannot see still runs everything`(@TempDir dir: File) {
        val decision = decide(
            earlierThenEdited(dir, "com.acme.Calc"),
            changed = listOf("com.acme.EditedTest"),
            exempt = listOf("com.acme.EditedTest"),
            unmappable = listOf("src/test/resources/fixture.json"),
        )

        assertTrue(decision.isFullRun)
        assertEquals(Selector.Decision.FullRunKind.UNMAPPABLE_PATHS, decision.fullRunKind())
    }

    @Test
    fun `an over-ceiling JVM runs every test`(@TempDir dir: File) {
        val map = map(dir, test("com.acme.FooTest", "com.acme.Foo"), test("com.acme.BarTest", "com.acme.Bar"))
        // A JVM below the agent's ceiling, judged against one lowered beneath it.
        val reason = ClassFileSupport.testJvmUnsupported("21", "60")
        val change = ChangeSet.of(listOf("com.acme.Foo"), emptyList()).withTestJvmUnsupported(reason)

        val decision = Selector.decide(map, change, emptyList())

        assertTrue(decision.isFullRun)
        assertEquals(Selector.Decision.FullRunKind.TEST_JVM_UNSUPPORTED, decision.fullRunKind())
        assertContains(decision.fullRunReason(), "this test JVM runs Java 21")
        assertContains(Selector.rules(map, change, true).forcingKinds(), AgentContract.TEST_JVM_UNSUPPORTED_KIND)
    }


    // A file of only inline functions: its inlining classes stand in for it, so it may leave the
    // change set only where nothing in the map shows a test depending on its own class.

    @Test
    fun `an inline-only file nothing covered, touched or loaded left no trace, with or without a union`(
        @TempDir dir: File,
    ) {
        val noUnion = map(File(dir, "none"), test("A", "com.acme.Caller"))
        val union = map(File(dir, "union"), test("A", "com.acme.Caller"), loaded = listOf("com.acme.Caller"))

        assertTrue(Selector.leftNoTrace(noUnion, "com.acme.Inlines", listOf("com.acme.Inlines")))
        assertTrue(Selector.leftNoTrace(union, "com.acme.Inlines", listOf("com.acme.Inlines")))
    }

    @Test
    fun `an inline-only file whose class a test covered keeps its place in the change set`(@TempDir dir: File) {
        // A Java caller runs the class's own copy of the function, with no SMAP to name it.
        val m = map(dir, test("A", "com.acme.InlinesKt"))

        assertFalse(Selector.leftNoTrace(m, "com.acme.Inlines", listOf("com.acme.Inlines")))
    }

    @Test
    fun `an inline-only file whose class a capturing JVM touched keeps its place in the change set`(
        @TempDir dir: File,
    ) {
        val m = map(
            dir, test("A", "com.acme.Caller"),
            positions = listOf("j\t1\t${id("A")}"),
            firstTouches = listOf("j\t1\tcom.acme.InlinesKt"),
        )

        assertFalse(Selector.leftNoTrace(m, "com.acme.Inlines", listOf("com.acme.Inlines")))
    }

    @Test
    fun `an inline-only file whose class the union holds keeps its place in the change set`(@TempDir dir: File) {
        val m = map(dir, test("A", "com.acme.Caller"), loaded = listOf("com.acme.Caller", "com.acme.InlinesKt"))

        assertFalse(Selector.leftNoTrace(m, "com.acme.Inlines", listOf("com.acme.Inlines")))
    }

    @Test
    fun `a test that read a dotted Kotlin source file runs when that file changes`(@TempDir dir: File) {
        // A source read records the file's dotted name; the change names it as Kotlin names its
        // class, Platform_jvmKt. A test that only read the file must still be selected.
        val m = map(
            dir,
            test("dev.jvm.A0Test", "dev.jvm.Other"),
            test("dev.jvm.B1ReadsSourceTest", "dev.jvm.Other"),
            test("dev.jvm.PlatformTest", "dev.jvm.Platform_jvmKt"),
            positions = listOf(
                "j\t2\t${placed("dev.jvm.A0Test")}",
                "j\t4\t${placed("dev.jvm.B1ReadsSourceTest")}",
                "k\t2\t${placed("dev.jvm.PlatformTest")}",
            ),
            firstTouches = listOf("j\t4\tdev.jvm.Platform.jvm", "k\t2\tdev.jvm.Platform_jvmKt"),
        )

        val decision = decide(m, changed = listOf("dev.jvm.Platform_jvm"))

        assertFalse(decision.isFullRun, decision.fullRunReason())
        assertTrue(decision.includes(placed("dev.jvm.B1ReadsSourceTest")))
        assertFalse(decision.includes(placed("dev.jvm.A0Test")))
        assertTrue(Selector.leftNoTrace(m, "dev.jvm.Platform_jvm", listOf("dev.jvm.Platform_jvm")).not(),
            "a read of the file is a trace")
    }

    @Test
    fun `a read of a dotted Kotlin file whose name already holds an underscore is a trace of it`(@TempDir dir: File) {
        // Foo_bar.jvm.kt compiles to Foo_bar_jvmKt; its read records dev.jvm.Foo_bar.jvm.
        val m = map(
            dir, test("dev.jvm.A0Test", "dev.jvm.Other"),
            positions = listOf("j\t2\t${placed("dev.jvm.A0Test")}"),
            firstTouches = listOf("j\t1\tdev.jvm.Foo_bar.jvm"),
        )

        assertFalse(Selector.leftNoTrace(m, "dev.jvm.Foo_bar_jvm", listOf("dev.jvm.Foo_bar_jvm")))
        assertTrue(Selector.leftNoTrace(m, "dev.jvm.Foo_baz_jvm", listOf("dev.jvm.Foo_baz_jvm")))
    }
}
