package io.github.zeuspizza.yoriwake.agent.select

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A metadata read (a Spring scan reading a class file) dates a class only when what the reader can
 * see of it changed. A class of changed bytes only such a read saw, unchanged as the reader sees
 * it, does not force where the daemon proved the rest of its absence.
 *
 * Two JVMs of one capture: `a` runs A1 and A2, and loads the controller A1 covers; `b` runs B1 and B2, after its
 * context's scan read the controller and the generated class at sequence 1.
 */
class MetadataReadSelectorTest {

    @TempDir
    lateinit var dir: File

    private val controller = "com.acme.OwnerController"
    private val generated = "com.acme.Owner__TestContext001_BeanDefinitions"
    private val tests = listOf("A1", "A2", "B1", "B2")

    private fun id(name: String) = "[engine:junit-jupiter]/[class:com.acme.$name]/[method:t()]"

    private fun map(
        firstTouches: List<String> = listOf("r/b\t1\t$controller", "r/b\t1\t$generated", "r/a\t1\t$controller"),
        metadata: List<String>? = listOf("r/b\t-\t$controller", "r/b\t-\t$generated"),
        loaded: List<String> = listOf(controller),
    ): MapReader.Result {
        File(dir, AgentContract.COVERAGE_FILE).writeText(
            "SUCCESSFUL\t1\t$controller\t${id("A1")}\n" +
                "SUCCESSFUL\t1\tcom.acme.Other\t${id("A2")}\n" +
                "SUCCESSFUL\t1\tcom.acme.Vet\t${id("B1")}\n" +
                "SUCCESSFUL\t1\tcom.acme.Vet\t${id("B2")}\n",
        )
        File(dir, AgentContract.POSITIONS_FILE).writeText(
            "r/a\t1\t${id("A1")}\nr/a\t2\t${id("A2")}\nr/b\t2\t${id("B1")}\nr/b\t3\t${id("B2")}\n",
        )
        File(dir, AgentContract.FIRST_TOUCH_FILE).writeText(firstTouches.joinToString("") { "$it\n" })
        File(dir, AgentContract.NAMED_TOUCH_FILE).writeText("")
        val metadataFile = File(dir, AgentContract.METADATA_FIRST_TOUCH_FILE)
        if (metadata == null) metadataFile.delete() else metadataFile.writeText(metadata.joinToString("") { "$it\n" })
        File(dir, "loaded.txt").writeText(loaded.joinToString("\n", postfix = "\n"))
        File(dir, "loaded-provenance").writeText("full\n")
        File(dir, "loaded-scope").writeText("com.acme\n")
        File(dir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        return MapReader.read(dir)
    }

    private fun change(
        changed: List<String> = emptyList(),
        bytes: List<String> = emptyList(),
        unchanged: List<String> = emptyList(),
        provable: List<String> = emptyList(),
    ) = ChangeSet.of(changed, emptyList()).withAccountedFor(changed.isEmpty())
        .withChangedBytes(bytes).withMetadata(unchanged, provable)

    /** Runs [change] through both `decide` and `rules`, and checks they agree on what runs. */
    private fun ran(map: MapReader.Result, change: ChangeSet): Set<String> {
        val decision = Selector.decide(map, change, emptyList())
        assertFalse(decision.isFullRun, decision.fullRunReason())
        val rules = Selector.rules(map, change, true)
        assertEquals(AgentContract.RULE_NONE, rules.forcingKinds())
        val ran = tests.filter { decision.includes(id(it)) }.toSet()
        assertEquals(ran, tests.filter { rules.rulesFor(id(it), Verdict.REACHES_CHANGE).isNotEmpty() }.toSet())
        return ran
    }

    private fun forced(map: MapReader.Result, change: ChangeSet, kind: Selector.Decision.FullRunKind) {
        val decision = Selector.decide(map, change, emptyList())
        assertTrue(decision.isFullRun)
        assertEquals(kind, decision.fullRunKind())
        assertTrue(kind.token() in Selector.rules(map, change, true).forcingKinds())
    }

    @Test
    fun `a body change runs the tests that load the class, not those whose scan only read it`() {
        assertEquals(setOf("A1", "A2"), ran(map(), change(changed = listOf(controller), unchanged = listOf(controller))))
    }

    @Test
    fun `a change the reader can see runs every test after the read`() {
        assertEquals(setOf("A1", "A2", "B1", "B2"), ran(map(), change(changed = listOf(controller))))
    }

    @Test
    fun `a later load in the same JVM dates the class from the load`() {
        val map = map(metadata = listOf("r/b\t3\t$controller", "r/b\t-\t$generated"))
        assertEquals(setOf("A1", "A2", "B2"), ran(map, change(changed = listOf(controller), unchanged = listOf(controller))))
    }

    @Test
    fun `a map recorded before metadata reads dates the class by the read`() {
        val map = map(metadata = null)
        assertEquals(setOf("A1", "A2", "B1", "B2"), ran(map, change(changed = listOf(controller), unchanged = listOf(controller))))
    }

    @Test
    fun `a metadata file that cannot be read dates every class by the read`() {
        val map = map(metadata = listOf("r/b\t-\t$generated", "r/b\tsoon\t$controller"))
        assertEquals(setOf("A1", "A2", "B1", "B2"), ran(map, change(changed = listOf(controller), unchanged = listOf(controller))))
    }

    @Test
    fun `a changed class no test recorded keeps its read's window, as before`() {
        val unrecorded = "com.acme.VetController"
        val map = map(
            firstTouches = listOf("r/b\t1\t$unrecorded", "r/a\t1\t$controller"),
            metadata = listOf("r/b\t-\t$unrecorded"),
        )
        assertEquals(setOf("B1", "B2"), ran(map, change(changed = listOf(unrecorded), unchanged = listOf(unrecorded))))
    }

    @Test
    fun `generated bytes only a scan read, unchanged to it, force nothing and run nothing`() {
        val change = change(bytes = listOf(generated), unchanged = listOf(generated), provable = listOf(generated))
        assertEquals(emptySet(), ran(map(), change))
    }

    @Test
    fun `the same bytes force when no scan read them`() {
        forced(
            map(firstTouches = listOf("r/a\t1\t$controller"), metadata = listOf("r/b\t-\t$controller")),
            change(bytes = listOf(generated), unchanged = listOf(generated), provable = listOf(generated)),
            Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES,
        )
    }

    @Test
    fun `the same bytes force when the daemon could not prove the rest of their absence`() {
        forced(
            map(), change(bytes = listOf(generated), unchanged = listOf(generated)),
            Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES,
        )
    }

    @Test
    fun `the same bytes force when the reader can see the change`() {
        forced(map(), change(bytes = listOf(generated), provable = listOf(generated)), Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES)
    }

    @Test
    fun `the same bytes force when a capturing JVM loaded the class`() {
        forced(
            map(loaded = listOf(controller, generated)),
            change(bytes = listOf(generated), unchanged = listOf(generated), provable = listOf(generated)),
            Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES,
        )
    }

    @Test
    fun `the same bytes force when anything but the reader read them`() {
        // A scan read them in one JVM; something else read them first in the other.
        forced(
            map(
                firstTouches = listOf("r/b\t1\t$controller", "r/b\t1\t$generated", "r/a\t1\t$controller", "r/a\t1\t$generated"),
                metadata = listOf("r/b\t-\t$controller", "r/a\t-\t$generated"),
            ),
            change(bytes = listOf(generated), unchanged = listOf(generated), provable = listOf(generated)),
            Selector.Decision.FullRunKind.NO_COVERAGE_FOR_CHANGED_BYTES,
        )
    }

    @Test
    fun `a JVM that touched every class does not force, and runs from that touch on`() {
        val map = map(
            firstTouches = listOf("r/b\t1\t$controller", "r/b\t1\t$generated", "r/a\t1\t$controller", "r/b\t3\t${AgentContract.FIRST_TOUCH_ANY}"),
        )
        val change = change(bytes = listOf(generated), unchanged = listOf(generated), provable = listOf(generated))
        assertEquals(setOf("B2"), ran(map, change))
    }
}
