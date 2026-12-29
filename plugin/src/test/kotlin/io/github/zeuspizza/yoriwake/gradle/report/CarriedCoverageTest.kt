package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.bytecode.EffectiveScope
import io.github.zeuspizza.yoriwake.gradle.bytecode.Recordability
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.capture.LineTable
import io.github.zeuspizza.yoriwake.gradle.capture.MapProvenance
import io.github.zeuspizza.yoriwake.gradle.capture.ProbeStore
import io.github.zeuspizza.yoriwake.gradle.change.ChangeSetFile
import io.github.zeuspizza.yoriwake.gradle.report.CarriedCoverage.Outcome
import io.github.zeuspizza.yoriwake.gradle.report.CarriedCoverage.Refusal
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.tools.ExecFileLoader
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Each condition under which recorded coverage may stand for a test that did not run, and what is left out without it. */
class CarriedCoverageTest {

    @TempDir lateinit var root: File
    private val map by lazy { File(root, "map").apply { mkdirs() } }
    private val out by lazy { File(root, "out") }
    private val exec by lazy { File(root, "test.exec") }

    private val a = "[engine:junit-jupiter]/[class:t.ATest]/[method:a()]"
    private val a2 = "[engine:junit-jupiter]/[class:t.ATest]/[method:a2()]"
    private val b = "[engine:junit-jupiter]/[class:t.BTest]/[test-template:b(int)]"
    private val c = "[engine:junit-jupiter]/[class:t.CTest]/[method:c()]"
    private val setUpA = "[yoriwake:class][engine:junit-jupiter]/[class:t.ATest]"

    private val one = "one".toByteArray()
    private val two = "two".toByteArray()

    @BeforeEach
    fun recorded() {
        File(map, "capture-commit").writeText("0123456789abcdef0123456789abcdef01234567\n")
        File(map, "positions.tsv").writeText("r/w\t1\t$a\n")
        File(map, "effective-scope").writeText(EffectiveScope(listOf("m.*"), emptyList()).serialize())
        exec.writeText("what ran")
        store()
        decided("$a\texcluded\tSKIPPED", "$a2\texcluded\tSKIPPED", "$b\texcluded\tSKIPPED", "$c\tincluded\tREACHES_CHANGE")
    }

    @Test
    fun `what the left-out tests covered is carried, a template's invocations and a class's setup with them`() {
        val carried = write() as Outcome.Carried

        assertEquals(Outcome.Carried(3, 2, "0123456789abcdef0123456789abcdef01234567", 0, 0), carried)
        assertEquals(mapOf("m/One" to "110", "m/Two" to "01"), hits())
        assertEquals("yoriwake-carried-0123456789ab", ExecFileLoader().apply { load(File(out, "carried.exec")) }.sessionInfoStore.infos.single().id)
    }

    @Test
    fun `what a test that ran covered at the recording is not carried`() {
        decided("$a\texcluded\tSKIPPED", "$a2\tincluded\tREACHES_CHANGE", "$b\texcluded\tSKIPPED", "$c\tincluded\tREACHES_CHANGE")
        write()
        assertEquals(mapOf("m/One" to "100", "m/Two" to "01"), hits())
        assertContains(list(), "$setUpA\tleft-out\tclass-partly-run")
    }

    @Test
    fun `a test decided twice, or left out by a looser mode, counts as run`() {
        decided("$a\texcluded\tSKIPPED", "$a\tincluded\tREACHES_CHANGE", "$a2\texcluded\tLOOSENED", "$b\texcluded\tSKIPPED")
        write()
        assertEquals(mapOf("m/Two" to "01"), hits())
    }

    @Test
    fun `a class that changed since, or that JaCoCo leaves out now, is not carried and is listed`() {
        val some = write(classes = mapOf("m.One" to "other".toByteArray(), "m.Two" to two))
        assertContains(CarriedCoverage.line(":test", some, out)!!, "Not carried: 0 records and 1 class; carried.tsv beside it says why.")
        assertEquals(mapOf("m/Two" to "01"), hits())
        assertContains(list(), "class\tm.One\tleft-out\tclass-not-matched\t3")

        write(scope = EffectiveScope(listOf("m.*"), listOf("m.Two")))
        assertEquals(mapOf("m/One" to "110"), hits())
        assertContains(list(), "class\tm.Two\tleft-out\tnot-instrumented\t1")
    }

    @Test
    fun `a recorded test the run did not decide is listed, and one whose class was lost stops the carry`() {
        decided("$a\texcluded\tSKIPPED", "$a2\texcluded\tSKIPPED")
        write()
        assertContains(list(), "test\t$b/[test-template-invocation:#1]\tleft-out\tnot-decided")
        refused(Refusal.DECISIONS_PARTIAL) { write(testClasses = setOf("t.BTest")) }
    }

    @Test
    fun `a left-out test whose coverage the recording could not read is listed`() {
        decided("$a\texcluded\tSKIPPED", "$c\texcluded\tSKIPPED")
        write()
        assertContains(list(), "test\t$c\tleft-out\tno-coverage-recorded")
    }

    @Test
    fun `a doubt about the whole run carries nothing`() {
        refused(Refusal.JACOCO_CHANGED) { write(jacoco = "0.8.14") }
        refused(Refusal.JACOCO_CHANGED) { write(jacoco = null) }
        refused(Refusal.FILTER_CHANGED) { write(filter = "f") }
        refused(Refusal.FORKING_CHANGED) { write(forking = "forkEvery=1") }
        refused(Refusal.SCOPE_UNKNOWN) { write(scope = null) }
        refused(Refusal.NOT_MEASURED) { write(execution = null) }
        refused(Refusal.EARLIER_COVERAGE) { write(earlier = true) }
        refused(Refusal.CLASSES_UNREADABLE) { write(finished = false) }
        File(map, "positions.tsv").appendText("other/w\t1\t$a\n")
        refused(Refusal.NO_STORE) { write() }
        recorded()
        File(map, "jvm-mode.tsv").writeText("r/w\tisolated\n")
        refused(Refusal.ISOLATED) { write() }
    }

    @Test
    fun `a decision record that is cut short carries nothing, whatever it still says`() {
        decided("$a\tincluded\tREACHES_CHANGE", rows = 2)
        refused(Refusal.DECISIONS_PARTIAL) { write() }
        decided("$a\texcluded\tSKIPPED", rules = "no-map")
        refused(Refusal.DECISIONS_PARTIAL) { write() }
    }

    @Test
    fun `a run that left nothing out writes nothing`() {
        decided("$a\tincluded\tFULL_RUN", rules = "no-map")
        assertEquals(Outcome.NothingLeftOut, write())
        assertFalse(File(out, "carried.exec").exists())
        // B's test JVM was killed: what it would have left out is no part of what ran.
        refused(Refusal.DECISIONS_PARTIAL) { write(testClasses = setOf("t.BTest")) }
    }

    @Test
    fun `classes left out whole on a plain runner are in no row, so a run that says so is not whole`() {
        decided("$a\tincluded\tREACHES_CHANGE", "#!plain-left-out\t2", rows = 1)
        refused(Refusal.DECISIONS_PARTIAL) { write(filter = "f") }
        decided("$a\tincluded\tREACHES_CHANGE", "#!plain-left-out\t0", rows = 1)
        assertEquals(Outcome.NothingLeftOut, write(filter = "f"))
    }

    @Test
    fun `without a decision record, or beside another build, nothing is known of what was left out`() {
        File(map, "decisions.tsv.1-1-1.part").delete()
        refused(Refusal.DECISIONS_PARTIAL) { write() }
        recorded()
        ChangeSetFile.overlapped(map).writeText("another build")
        refused(Refusal.DECISIONS_PARTIAL) { write() }
    }

    @Test
    fun `code no class owns, and a class that was not recorded, are listed as not carried`() {
        store { add("[yoriwake:unattributed]", listOf(run("m/Two", two, true, false))) }
        File(map, "effective-scope").writeText(EffectiveScope(listOf("m.*"), listOf("m.Three")).serialize())
        write(classes = mapOf("m.One" to one, "m.Two" to two, "m.Three" to "three".toByteArray()))
        assertContains(list(), "test\t[yoriwake:unattributed]\tleft-out\tno-owner")
        assertContains(list(), "class\tm.Three\tleft-out\tnot-recorded")
        assertEquals(mapOf("m/One" to "110", "m/Two" to "01"), hits())
    }

    @Test
    fun `a killed JVM of an engine that names no class is missed as well`() {
        val vintage = "[engine:junit-vintage]/[runner:t.OldTest]/[test:old(t.OldTest)]"
        store { add(vintage, listOf(run("m/Two", two, true, false))) }
        refused(Refusal.DECISIONS_PARTIAL) { write(testClasses = setOf("t.OldTest")) }
        // Moved to another engine, its tests are decided under that one.
        decided("$a\texcluded\tSKIPPED", "[engine:junit-jupiter]/[class:t.OldTest]/[method:old()]\tincluded\tNOT_IN_MAP")
        assertTrue(write(testClasses = setOf("t.OldTest")) is Outcome.Carried)
    }

    @Test
    fun `an edited test class without a test left is not taken for one a killed JVM lost`() {
        decided("$a\texcluded\tSKIPPED", "$a2\texcluded\tSKIPPED")
        val bytes = javaClass.getResourceAsStream("/" + javaClass.name.replace('.', '/') + ".class")!!.readBytes()
        val outputs = File(root, "real").also { File(it, "t/BTest.class").run { parentFile.mkdirs(); writeBytes(bytes) } }
        File(map, "class-digests").writeText("t.BTest\tof other bytes\n")
        assertTrue(write(outputs = outputs) is Outcome.Carried)
        File(map, "class-digests").writeText("t.BTest\t${Recordability.classDigest(bytes).value}\n")
        refused(Refusal.DECISIONS_PARTIAL) { write(outputs = outputs) }
    }

    @Test
    fun `a torn store reads as none, and the map's digest covers the one it has`() {
        val file = File(map, ProbeStore.FILE)
        val digest = MapProvenance.digest(map)
        val whole = file.readBytes()
        file.writeBytes(whole.copyOf(whole.size - 9))
        assertNull(CoverageDecoder.readProbeStore(map))
        assertNotEquals(digest, MapProvenance.digest(map))
        file.delete()
        assertEquals(MapProvenance.digest(map, MapProvenance.DIGESTED), MapProvenance.digest(map))
    }

    @Test
    fun `equal probes are stored once, and a class outside the build's is not`() {
        val held = CoverageDecoder.readProbeStore(map)!!
        assertEquals(listOf(a, a2, "$b/[test-template-invocation:#1]", setUpA), held.windows.map { it.id })
        assertEquals(listOf(1, 1, 1, 1), held.windows.map { it.probes.size })
        assertEquals(held.windows[0].probes.single(), held.windows[3].probes.single())
    }

    private fun store(more: ProbeStore.Builder.() -> Unit = {}) = ProbeStore.Builder().run {
        more()
        add(a, listOf(run("m/One", one, true, false, false)))
        add(a2, listOf(run("m/One", one, false, true, false), run("t/ATest", "test".toByteArray(), true)))
        add("$b/[test-template-invocation:#1]", listOf(run("m/Two", two, false, true)))
        add(setUpA, listOf(run("m/One", one, true, false, false)))
        write(map, CoverageDecoder.recordsStamp(map)!!, "0.8.13", null, "forkEvery=0", { it.startsWith("m.") }, now = 1)
    }

    private fun run(name: String, bytes: ByteArray, vararg hits: Boolean) = ExecutionData(LineTable.idOf(bytes), name, hits)

    private fun decided(vararg lines: String, rows: Int = lines.size, rules: String = "complete") =
        File(map, "decisions.tsv.1-1-1.part").writeText("#!rows\t$rows\n#!rules\t$rules\n" + lines.joinToString("") { "$it\n" })

    private fun write(
        jacoco: String? = "0.8.13", filter: String? = null, forking: String = "forkEvery=0", scope: EffectiveScope? = EffectiveScope(listOf("m.*"), emptyList()), execution: File? = exec,
        earlier: Boolean = false, finished: Boolean = true, testClasses: Set<String> = emptySet(), outputs: File = classesOf(testClasses), classes: Map<String, ByteArray> = mapOf("m.One" to one, "m.Two" to two),
    ) = CarriedCoverage.write(
        CarriedCoverage.Run(map, null, execution, jacoco, filter, forking, scope, listOf(outputs), earlier) { visit -> classes.forEach(visit); finished }, out,
    )

    /** A test output directory with [names]. */
    private fun classesOf(names: Set<String>) = File(root, "classes").apply {
        deleteRecursively()
        names.forEach { File(this, it.replace('.', '/') + ".class").run { parentFile.mkdirs(); writeText("class") } }
    }

    private fun refused(refusal: Refusal, run: () -> Outcome) {
        assertEquals(Outcome.Refused(refusal), run())
        assertFalse(File(out, "carried.exec").exists() || File(out, "carried.tsv").exists())
    }

    private fun list() = File(out, "carried.tsv").readText()

    private fun hits() = ExecFileLoader().apply { load(File(out, "carried.exec")) }.executionDataStore.contents
        .associate { each -> each.name to each.probes.joinToString("") { if (it) "1" else "0" } }
}
