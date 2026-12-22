package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.ChangeSet
import io.github.zeuspizza.yoriwake.agent.select.MapReader
import io.github.zeuspizza.yoriwake.agent.select.Selector
import org.jacoco.core.data.ExecutionData
import org.jacoco.core.data.ExecutionDataWriter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A test JVM that ran several test plans, as Surefire's reused forks do, read as the one JVM it is:
 * what a plan touched is there for every later plan's tests, and what no test touched counts for the
 * class that ran before it too.
 */
class SeveralPlansTest {

    @TempDir
    lateinit var dir: File

    private val root by lazy { File(dir, "project").apply { mkdirs() } }
    private val any = AgentContract.FIRST_TOUCH_ANY
    private val start = AgentContract.TOUCH_PLAN_STARTED to ""

    /** One record of a plan: the tests' own, or a window no test owns, with the classes it executed. */
    private class Row(val id: String, val outcome: String, val classes: List<String>, val blob: Boolean = true)

    private fun test(id: String, vararg classes: String) = Row(id, "SUCCESSFUL", classes.toList())
    private fun window(vararg classes: String) = Row(AgentContract.UNATTRIBUTED_RECORD_ID, "NONE", classes.toList())
    private fun failed(id: String, vararg classes: String) = Row(id, "FAILED", classes.toList())
    private fun skipped(id: String) = Row(id, "SKIPPED", emptyList(), blob = false)

    private fun jupiter(name: String, method: String = "t") =
        "[engine:junit-jupiter]/[class:com.acme.$name]/[method:$method()]"

    private fun vintage(name: String, method: String = "t") =
        "[engine:junit-vintage]/[runner:com.acme.$name]/[test:$method(com.acme.$name)]"

    private fun execData(classes: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val writer = ExecutionDataWriter(out)
        classes.forEach { writer.visitClassExecution(ExecutionData(it.hashCode().toLong(), it.replace('.', '/'), booleanArrayOf(true))) }
        return out.toByteArray()
    }

    private fun directory(worker: String, plan: Int): File =
        File(CoverageDecoder.recordsDir(dir), "worker-$worker" + if (plan == 1) "" else "${AgentContract.PLAN_DIR_SUFFIX}$plan")

    /** Writes one plan's records as the agent does: its rows, then its touches by the record they precede. */
    private fun plan(
        number: Int,
        rows: List<Row>,
        vararg touches: Pair<Int, Pair<String, String>>,
        worker: String = "1",
        touchesEnd: Boolean = true,
        complete: Boolean = true,
        properties: List<String>? = null,
        uptime: Long? = null,
    ): File {
        val plan = directory(worker, number).apply { mkdirs() }
        File(plan, AgentContract.INDEX_FILE).writeText(
            rows.withIndex().joinToString("") { (i, row) ->
                val blob = if (row.blob) execData(row.classes) else ByteArray(0)
                File(plan, AgentContract.EXEC_FILE_FORMAT.format(i + 1)).writeBytes(blob)
                Tsv.join("${i + 1}", "1000000", "${blob.size}", row.outcome, row.id) + "\n"
            },
        )
        val recorded = if (number > 1) emptyList() else listOf(
            1 to (AgentContract.TOUCH_RESOURCES_RECORDED to ""), 1 to (AgentContract.TOUCH_JARS_RECORDED to ""),
            1 to (AgentContract.TOUCH_STACKS_RECORDED to ""),
        )
        File(plan, AgentContract.TOUCHES_FILE).writeText(
            (recorded + touches).joinToString("") { (sequence, touch) -> Tsv.join("$sequence", touch.first, touch.second) + "\n" } +
                if (touchesEnd) AgentContract.TOUCHES_COMPLETE + "\n" else "",
        )
        File(plan, AgentContract.RAW_SCHEMA_VERSION_FILE).writeText("${AgentContract.RAW_SCHEMA_VERSION}\n")
        if (complete) File(plan, AgentContract.PLAN_COMPLETE_FILE).createNewFile()
        properties?.let { File(plan, AgentContract.PROPERTY_READS_FILE).writeText(it.joinToString("") { name -> "$name\n" }) }
        uptime?.let { File(plan, AgentContract.OVERHEAD_FILE).writeText("records=1 jvmMs=$it\n") }
        return plan
    }

    private fun decode(datesTheMap: Boolean = true) = CoverageDecoder.decode(
        dir, listOf("com.acme"), captureCommit = "c0ffee".padEnd(40, '0'), datesTheMap = datesTheMap, rootDir = root,
        jarModules = mapOf("/repo/lib.jar" to "org.lib:lib"),
    )

    private fun rows(name: String): List<List<String>> =
        File(dir, name).readLines().filter { it.isNotBlank() && !it.startsWith(AgentContract.DEBUG_TOUCH_STAMP) }.map { Tsv.split(it).toList() }

    private fun sequenceOf(test: String): Int =
        rows(AgentContract.POSITIONS_FILE).single { it[2] == test }[1].toInt()

    /** Where [table] dates [value], its last field; null when it has no such row. */
    private fun dated(table: String, value: String): Int? =
        rows(table).singleOrNull { it.last() == value }?.get(1)?.toInt()

    private fun jvms(table: String): Set<String> = rows(table).mapTo(HashSet()) { it[0].substringAfter('/') }

    private fun selected(change: ChangeSet): Set<String> {
        val decision = Selector.decide(MapReader.read(dir), change, emptyList())
        assertFalse(decision.isFullRun, decision.fullRunReason())
        return rows(AgentContract.POSITIONS_FILE).map { it[2] }.filterTo(HashSet(), decision::includes)
    }

    private fun changed(vararg classes: String) = ChangeSet.of(classes.toList(), emptyList())

    private val loaded = AgentContract.TOUCH_LOADED
    private val lookup = AgentContract.TOUCH_LOOKUP

    @Test
    fun `a JVM's test plans are decoded as one JVM, each after the one before it`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 1 to (loaded to "com.acme.Point"), 2 to start)
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start)

        decode()

        assertEquals(setOf("worker-1"), jvms(AgentContract.POSITIONS_FILE))
        assertTrue(sequenceOf(jupiter("ATest")) < sequenceOf(jupiter("BTest")))
        listOf(AgentContract.FIRST_TOUCH_FILE, AgentContract.NAMED_TOUCH_FILE, AgentContract.RESOURCE_TOUCH_FILE, AgentContract.JAR_TOUCH_FILE)
            .forEach { assertEquals(emptyList(), rows(it).filter { row -> row.last() == any }, it) }
        assertEquals(emptyList(), rows(CoverageDecoder.UNOBSERVED_CAUSE_FILE))
        // The second plan never mentions the class the first one loaded, and its tests have it.
        assertEquals(setOf(jupiter("ATest"), jupiter("BTest")), selected(changed("com.acme.Point")))
        assertEquals(setOf(jupiter("BTest")), selected(changed("com.acme.B")))
    }

    @Test
    fun `a class a test of the second plan is first to load leaves out the first plan's tests`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start, 2 to (loaded to "com.acme.B"))
        plan(3, listOf(window(), test(jupiter("CTest"), "com.acme.C")), 2 to start)

        decode()

        assertEquals(setOf(jupiter("BTest"), jupiter("CTest")), selected(changed("com.acme.B")))
        assertEquals(setOf(jupiter("CTest")), selected(changed("com.acme.C")))
    }

    /** Every kind of touch, filed under [sequence], with the table and value each is dated in. */
    private fun everyTouch(sequence: Int, name: String): List<Pair<Int, Pair<String, String>>> = listOf(
        sequence to (loaded to "com.acme.Loaded$name"),
        sequence to (lookup to "com.acme.Named$name"),
        sequence to (AgentContract.TOUCH_RESOURCE to File(root, "$name.txt").path),
        sequence to (AgentContract.TOUCH_JAR_REACHED to "/repo/lib.jar"),
        sequence to (AgentContract.TOUCH_MISSED to "com/missing"),
        sequence to (AgentContract.TOUCH_STACK to "com.acme.Stack$name"),
        sequence to (AgentContract.TOUCH_METADATA_READ to "com/acme/Meta$name.class"),
    )

    private fun assertEveryTableDates(name: String, at: Int) {
        assertEquals(
            List(8) { at },
            listOf(
                dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.Loaded$name"),
                dated(AgentContract.NAMED_TOUCH_FILE, "com.acme.Named$name"),
                dated(AgentContract.RESOURCE_TOUCH_FILE, "$name.txt"),
                dated(AgentContract.JAR_TOUCH_FILE, "org.lib:lib"),
                dated(AgentContract.MISS_TOUCH_FILE, "com/missing"),
                dated(AgentContract.DEBUG_TOUCH_FILE, "com.acme.Stack$name"),
                dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.Meta$name"),
                dated(AgentContract.NAMED_TOUCH_FILE, "com.acme.Meta$name"),
            ),
        )
    }

    @Test
    fun `a touch in a middle plan's teardown is dated at the class before it, in every table`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(vintage("BTest"), "com.acme.B"), window()), 2 to start, *everyTouch(3, "X").toTypedArray())
        plan(3, listOf(window(), test(vintage("CTest"), "com.acme.C")), 2 to start)

        decode()

        assertEveryTableDates("X", sequenceOf(vintage("BTest")))
    }

    @Test
    fun `a touch after the last plan's last record is dated at the class before it, in every table`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(vintage("BTest"), "com.acme.B"), window()), 2 to start, *everyTouch(4, "X").toTypedArray())

        decode()

        assertEveryTableDates("X", sequenceOf(vintage("BTest")))
    }

    @Test
    fun `a touch between two plans is dated at the class before it, in every table, startup record or not`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(test(vintage("BTest"), "com.acme.B")), 1 to start)
        // The start row stands under the same record as the touches: nothing was executed before it.
        plan(3, listOf(window(), test(vintage("CTest"), "com.acme.C")), *everyTouch(1, "X").toTypedArray(), 2 to start)

        decode()

        assertEveryTableDates("X", sequenceOf(vintage("BTest")))
    }

    @Test
    fun `a class executed outside every test is dated at the class before it`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A"), window("com.acme.Teardown")), 2 to start)
        plan(2, listOf(window("com.acme.Between"), test(vintage("BTest"), "com.acme.B")), 2 to start)

        decode()

        val a = sequenceOf(vintage("ATest"))
        assertEquals(listOf<Int?>(a, a), listOf("Teardown", "Between").map { dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.$it") })
        assertEquals(listOf<Int?>(a, a), listOf("Teardown", "Between").map { dated(AgentContract.NAMED_TOUCH_FILE, "com.acme.$it") })
    }

    @Test
    fun `a touch in a teardown is dated at its class's first test, for a runner as for a class`() {
        // A teardown can fail over what its class's first test left behind, so the last alone does not stand for it.
        for (id in listOf(::vintage, ::jupiter)) {
            CoverageDecoder.recordsDir(dir).deleteRecursively()
            plan(1, listOf(window(), test(id("ATest", "t"), "com.acme.A")), 2 to start)
            plan(
                2, listOf(
                    window(), test(id("AATest", "t"), "com.acme.AA"), test(id("BTest", "b1"), "com.acme.B"), failed(id("BTest", "b2"), "com.acme.B"),
                    test(id("BTest", "b3"), "com.acme.B"), window(), test(id("CTest", "t"), "com.acme.C"),
                ),
                2 to start, 6 to (loaded to "com.acme.X"),
            )

            decode()

            assertEquals(sequenceOf(id("BTest", "b1")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
        }
    }

    @Test
    fun `a teardown after two classes ran in turns is dated at its own class's first test`() {
        plan(1, listOf(window(), test(jupiter("OtherTest"), "com.acme.O")), 2 to start)
        plan(
            2, listOf(window()) + listOf("YTest" to "y", "ATest" to "a1", "BTest" to "b1", "ATest" to "a2").map { (name, method) -> test(jupiter(name, method), "com.acme.T") } +
                listOf(window(), test(jupiter("CTest"), "com.acme.C")),
            2 to start, 6 to (loaded to "com.acme.X"),
        )

        decode()

        assertEquals(sequenceOf(jupiter("ATest", "a1")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `a class whose last test was skipped keeps its own first test when another class ran in between`() {
        plan(
            1, listOf(
                window(), test(jupiter("BTest", "b1"), "com.acme.B"), test(jupiter("ATest", "a1"), "com.acme.A"),
                skipped(jupiter("BTest", "b2")), window(), test(jupiter("CTest"), "com.acme.C"),
            ),
            2 to start, 5 to (loaded to "com.acme.X"),
        )
        plan(2, listOf(window(), test(jupiter("CTest", "again"), "com.acme.C")), 2 to start)

        decode()

        assertEquals(sequenceOf(jupiter("BTest", "b1")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `what closes with a plan of several classes is dated at the plan's first test`() {
        // As when failing tests run again: the first plan ran every class, and its engine closes what any of them opened.
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A"), window(), test(jupiter("BTest"), "com.acme.B"), window("com.acme.Closed")), 2 to start, 5 to (loaded to "com.acme.X"))
        plan(2, listOf(window(), test(jupiter("BTest", "again"), "com.acme.B")), 1 to (loaded to "com.acme.Y"), 2 to start)

        decode()

        val a = sequenceOf(jupiter("ATest"))
        assertEquals(listOf<Int?>(a, a, a), listOf("X", "Y", "Closed").map { dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.$it") })
    }

    @Test
    fun `a suite's teardown is dated at the first test of its first member`() {
        val member = { name: String -> "[engine:junit-platform-suite]/[suite:com.acme.AllTests]/" + jupiter(name) }
        plan(1, listOf(window(), test(jupiter("ZTest"), "com.acme.Z")), 2 to start)
        plan(
            2, listOf(
                window(), test(jupiter("YTest"), "com.acme.Y"), test(member("ATest"), "com.acme.A"), test(member("BTest"), "com.acme.B"),
                window(), test(jupiter("CTest"), "com.acme.C"),
            ),
            2 to start, 5 to (loaded to "com.acme.X"),
        )

        decode()

        assertEquals(sequenceOf(member("ATest")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `an id that names no class dates a touch after its plan at the plan's first test`() {
        plan(1, listOf(window(), test("[engine:odd]/[test:a]", "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test("[engine:odd]/[test:b]", "com.acme.B"), test("[engine:odd]/[test:c]", "com.acme.C"), window()), 2 to start, 4 to (loaded to "com.acme.X"))

        decode()

        assertEquals(sequenceOf("[engine:odd]/[test:b]"), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `a failed or skipped test does not stand for the class before a touch`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), failed(vintage("BTest"), "com.acme.B")), 2 to start)
        plan(3, listOf(skipped(vintage("CTest")), window()), 1 to start, 2 to (loaded to "com.acme.X"))
        plan(4, listOf(window(), test(vintage("DTest"), "com.acme.D")), 2 to start)

        decode()

        assertEquals(sequenceOf(vintage("ATest")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `a touch filed under a skipped test is not that test's`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(skipped(vintage("BTest")), test(vintage("CTest"), "com.acme.C")), 1 to start, 1 to (loaded to "com.acme.X"))

        decode()

        assertEquals(sequenceOf(vintage("ATest")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `a test its container's end closed holds the teardown, so a touch there is the whole class's`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start)
        plan(
            2, listOf(window(), test(jupiter("BTest", "b1"), "com.acme.B"), Row(jupiter("BTest", "b2"), "UNKNOWN", listOf("com.acme.B"))),
            2 to start, 3 to (loaded to "com.acme.X"),
        )

        decode()

        assertEquals(sequenceOf(jupiter("BTest", "b1")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `a touch after tests none of which passed is dated at the JVM's start`() {
        plan(1, listOf(window(), failed(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(vintage("BTest"), "com.acme.B")), 1 to (loaded to "com.acme.X"), 2 to start)

        decode()

        assertEquals(0, dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
    }

    @Test
    fun `project code that ran between two plans may have kept every class the JVM had by then`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 1 to (loaded to "com.acme.CTest"), 2 to start)
        plan(2, listOf(window("com.acme.Orderer"), test(jupiter("BTest"), "com.acme.B")), 2 to start)
        plan(3, listOf(window(), test(jupiter("CTest"), "com.acme.C")), 2 to start)

        decode()

        assertEquals(sequenceOf(jupiter("ATest")), dated(AgentContract.NAMED_TOUCH_FILE, "com.acme.CTest"))
    }

    /** The causes of the JVM's touches of every class, by table, and the sequence each starts at. */
    private fun causes(): Map<String, Pair<Int, String>> =
        rows(CoverageDecoder.UNOBSERVED_CAUSE_FILE).associate { it[1] to (it[2].toInt() to it[3]) }

    private fun assertEveryClassFrom(at: Int, cause: String) {
        listOf(
            AgentContract.FIRST_TOUCH_FILE, AgentContract.NAMED_TOUCH_FILE, AgentContract.RESOURCE_TOUCH_FILE,
            AgentContract.JAR_TOUCH_FILE, AgentContract.MISS_TOUCH_FILE, AgentContract.DEBUG_TOUCH_FILE,
        ).forEach { assertEquals(at, dated(it, any), it) }
        listOf(CoverageDecoder.UNOBSERVED_FIRST, CoverageDecoder.UNOBSERVED_NAMED).forEach {
            assertEquals(at, causes().getValue(it).first)
            assertContains(causes().getValue(it).second, cause)
        }
    }

    private fun threePlans(without: Int? = null, touchesCut: Int? = null, incomplete: Int? = null) {
        listOf("ATest", "BTest", "CTest").forEachIndexed { i, name ->
            val number = i + 1
            if (number == without) return@forEachIndexed
            plan(
                number, listOf(window(), test(jupiter(name), "com.acme.${name.first()}")), 2 to start,
                2 to (loaded to "com.acme.In$name"), touchesEnd = number != touchesCut, complete = number != incomplete,
            )
        }
    }

    @Test
    fun `a missing plan touches every class from where it would have begun, and the plans before it keep their touches`() {
        threePlans(without = 2)

        decode()

        assertEveryClassFrom(sequenceOf(jupiter("ATest")), "test plan 2 are missing")
        assertEquals(sequenceOf(jupiter("ATest")), dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.InATest"))
    }

    @Test
    fun `a missing first plan touches every class from the JVM's start`() {
        threePlans(without = 1)

        decode()

        assertEveryClassFrom(0, "test plan 1 are missing")
        assertEquals(setOf("worker-1"), jvms(AgentContract.POSITIONS_FILE))
    }

    @Test
    fun `a later plan recorded alone touches every class from the JVM's start`() {
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start)

        decode()

        assertEveryClassFrom(0, "test plan 1 are missing")
        assertEquals(setOf("worker-1"), jvms(AgentContract.POSITIONS_FILE))
    }

    @Test
    fun `a later plan that never marked its start names every class from there`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")))

        decode()

        assertEquals(sequenceOf(jupiter("ATest")), dated(AgentContract.NAMED_TOUCH_FILE, any))
        assertEquals(null, dated(AgentContract.FIRST_TOUCH_FILE, any))
    }

    @Test
    fun `a plan whose touches were cut short touches every class from its start`() {
        threePlans(touchesCut = 2)

        decode()

        assertEveryClassFrom(sequenceOf(jupiter("ATest")), "were not all written")
    }

    @Test
    fun `a first plan whose touches were cut short touches every class from the JVM's start`() {
        threePlans(touchesCut = 1)

        decode()

        assertEveryClassFrom(0, "were not all written")
    }

    @Test
    fun `a plan that failed to record something touches every class from its start`() {
        // Its touches can still end with their marker: the agent marks only the plan incomplete.
        threePlans(incomplete = 2)

        decode()

        assertEveryClassFrom(sequenceOf(jupiter("ATest")), "test plan 2 are not complete")
    }

    @Test
    fun `an observation that stops in a later plan touches every class from there only`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start, 2 to (AgentContract.TOUCH_ALL to "a child process was started"))

        decode()

        assertEveryClassFrom(sequenceOf(jupiter("BTest")), "a child process")
    }

    @Test
    fun `the tenth plan comes after the ninth`() {
        (1..11).forEach { plan(it, listOf(window(), test(jupiter("T${it}Test"), "com.acme.C$it")), 2 to start) }

        decode()

        val order = rows(AgentContract.POSITIONS_FILE).sortedBy { it[1].toInt() }.map { it[2] }
        assertEquals((1..11).map { jupiter("T${it}Test") }, order)
        assertEquals(setOf(jupiter("T10Test"), jupiter("T11Test")), selected(changed("com.acme.C10")))
    }

    @Test
    fun `two JVMs with two plans each stay two JVMs`() {
        for (worker in listOf("1", "2")) {
            plan(1, listOf(window(), test(jupiter("A${worker}Test"), "com.acme.A$worker")), 2 to start, worker = worker)
            plan(2, listOf(window(), test(jupiter("B${worker}Test"), "com.acme.B$worker")), 2 to start, worker = worker)
        }

        decode()

        assertEquals(setOf("worker-1", "worker-2"), jvms(AgentContract.POSITIONS_FILE))
        assertEquals(setOf(jupiter("A1Test"), jupiter("B1Test")), selected(changed("com.acme.A1")))
    }

    @Test
    fun `each table about a JVM has one row for it, its clock the longest`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start, properties = listOf("a", "both"), uptime = 1000)
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start, properties = listOf("b", "both"), uptime = 2500)

        decode()

        assertEquals(listOf("worker-1" to "shared"), rows(AgentContract.JVM_MODE_FILE).map { it[0].substringAfter('/') to it[1] })
        assertEquals(listOf("2.5"), rows(CoverageDecoder.JVM_SECONDS_FILE).map { it[1] })
        assertEquals(listOf(listOf("a", "both", "b")), rows(AgentContract.PROPERTY_READS_FILE).map { it.drop(1) })
    }

    @Test
    fun `a JVM one of whose plans did not record its property reads recorded none`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start, properties = listOf("a"))
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start)

        decode()

        assertEquals(emptyList(), rows(AgentContract.PROPERTY_READS_FILE))
    }

    @Test
    fun `a JVM with one plan dates a teardown's touch where it was`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A"), window(), test(jupiter("BTest"), "com.acme.B")), 2 to start, 3 to (loaded to "com.acme.X"), complete = false)

        decode()

        assertEquals(3, dated(AgentContract.FIRST_TOUCH_FILE, "com.acme.X"))
        assertEquals(emptyList(), rows(CoverageDecoder.UNOBSERVED_CAUSE_FILE))
    }

    @Test
    fun `an older map's later plan keeps its touches of every class until its tests are recorded again`() {
        val old = "0ld/worker-9${AgentContract.PLAN_DIR_SUFFIX}2"
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start)
        decode()
        CoverageDecoder.recordsDir(dir).deleteRecursively()
        File(dir, AgentContract.COVERAGE_FILE).appendText(Tsv.join("SUCCESSFUL", "1", "com.acme.O", jupiter("OldTest")) + "\n")
        File(dir, AgentContract.POSITIONS_FILE).appendText(Tsv.join(old, "1", jupiter("OldTest")) + "\n")
        File(dir, AgentContract.FIRST_TOUCH_FILE).appendText(Tsv.join(old, "0", any) + "\n")

        plan(1, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start, worker = "2")
        decode(datesTheMap = false)

        assertContains(rows(AgentContract.FIRST_TOUCH_FILE), listOf(old, "0", any))
        assertContains(selected(changed("com.acme.B")), jupiter("OldTest"))
    }

    // What the selector does with such a map.

    /** Three classes of two tests, one plan each; [at] places [touch] in the named class's teardown. */
    private fun teardown(id: (String, String) -> String, owner: Int, touch: Pair<String, String>) {
        listOf("ATest", "BTest", "CTest").forEachIndexed { i, name ->
            val own = "com.acme.${name.first()}"
            val rows = listOf(window(), test(id(name, "t1"), own), window(), test(id(name, "t2"), own), window())
            plan(i + 1, rows, *listOfNotNull(2 to start, (5 to touch).takeIf { i + 1 == owner }).toTypedArray())
        }
    }

    @Test
    fun `a class whose teardown is first to touch what changed runs, wherever it stands in the JVM, and no earlier one does`() {
        val names = listOf("ATest", "BTest", "CTest")
        for (id in listOf(::vintage, ::jupiter)) for (owner in 1..3) {
            val kinds = listOf(
                (loaded to "com.acme.X") to changed("com.acme.X"),
                (AgentContract.TOUCH_RESOURCE to File(root, "x.txt").path) to changed().withAccountedFor(true).withMovedFiles(listOf("x.txt")),
                (AgentContract.TOUCH_JAR_REACHED to "/repo/lib.jar") to changed().withAccountedFor(true).withChangedJars(listOf("org.lib:lib"), emptyList()),
            )
            for ((touch, change) in kinds) {
                CoverageDecoder.recordsDir(dir).deleteRecursively()
                teardown(id, owner, touch)
                decode()

                val expected = names.drop(owner - 1).flatMap { listOf(id(it, "t1"), id(it, "t2")) }.toSet()
                assertEquals(expected, selected(change), "$touch in the teardown of class $owner")
            }
        }
    }

    @Test
    fun `a class whose teardown is first to load a class a later test executes runs when it changes`() {
        plan(1, listOf(window(), test(vintage("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(vintage("BTest"), "com.acme.B"), window()), 2 to start, 3 to (loaded to "com.acme.X"))
        plan(3, listOf(window(), test(vintage("CTest"), "com.acme.X")), 2 to start)

        decode()

        assertEquals(setOf(vintage("BTest"), vintage("CTest")), selected(changed("com.acme.X")))
    }

    @Test
    fun `a class that shared a JVM as a plan of its own can be picked to run alone`() {
        plan(1, listOf(window(), test(jupiter("ATest"), "com.acme.A")), 2 to start)
        plan(2, listOf(window(), test(jupiter("BTest"), "com.acme.B")), 2 to start)

        decode()

        val ranking = IsolatedPick.rank(dir)!!
        assertEquals(setOf("com.acme.ATest", "com.acme.BTest"), ranking.scores.keys)
        assertFalse(ranking.isolated.any(), ranking.isolated.toString())
    }
}
