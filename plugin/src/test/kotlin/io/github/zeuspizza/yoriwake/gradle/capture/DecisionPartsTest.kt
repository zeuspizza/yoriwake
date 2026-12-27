package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One task's decision record out of every test JVM's own part. */
class DecisionPartsTest {

    private var written = 0

    /** A part as a test JVM writes it, each later than the one before. */
    private fun part(
        dir: File,
        name: String,
        rows: List<String>,
        vararg notes: String,
        token: String? = "token-1",
        declaredRows: Int = rows.size,
        marked: List<String> = emptyList(),
    ) {
        val lines = listOf("# test\tverdict\treason", "#!record-version\t2", "#!rows\t$declaredRows", "#!writer\t1 of 1") +
            listOfNotNull(token?.let { "#!run-token\t$it" }) + notes.map { "#!$it" } + rows + marked
        File(dir, "${AgentContract.DECISIONS_FILE}.$name${AgentContract.DECISIONS_PART_SUFFIX}").apply {
            writeText(lines.joinToString("\n", postfix = "\n"))
            setLastModified(1_000_000_000_000 + 1000L * written++)
        }
    }

    private fun row(test: String, reason: String = "REACHES_CHANGE") =
        "$test\t${if (reason == "SKIPPED") "excluded" else "included"}\t$reason"

    private fun merge(dir: File, token: String? = "token-1", warnings: MutableList<String> = mutableListOf()) =
        DecisionParts.merge(dir, token, warnings::add)

    private fun lines(dir: File) = File(dir, AgentContract.DECISIONS_FILE).readLines()

    /** Every value the merged file notes under [key], one per line. */
    private fun noted(dir: File, key: String) = lines(dir).filter { it.startsWith("#!$key\t") }.map { it.substringAfter('\t') }

    private fun rows(dir: File) = lines(dir).filter { !it.startsWith("#") }

    @Test
    fun `the tests that ran only because their JVM met the change are counted over the task`(@TempDir dir: File) {
        val shares = "SHARES_JVM_WITH_CHANGE"
        part(
            dir, "20-1", listOf(row("a", shares), row("b", shares), row("c")), "tally\tshares-jvm-with-change=2,reaches-change=1",
            marked = listOf("#+a\tshares-jvm-changed-class", "#+b\tshares-jvm-unobserved", "#+c\treaches-change,shares-jvm-changed-class"),
        )
        // A pinned test is in no tally, and one kept for another is judged twice: both ran.
        part(
            dir, "3-1", listOf(row("d", shares), row("e", "SKIPPED"), row("f", "ALWAYS_RUN"), row("g", "SKIPPED"), row("g", "DEPENDED_ON")),
            "tally\tshares-jvm-with-change=1,skipped=2",
            marked = listOf("#+d\tshares-jvm-changed-bytes,shares-jvm-unobserved", "#+e\tnone"),
        )

        val counts = assertNotNull(assertNotNull(merge(dir)).sharedJvm)

        assertEquals(listOf(2, 6, 7), listOf(counts.shared, counts.ran, counts.discovered))
    }

    @Test
    fun `an observing run's counts are of what a selecting run would have run`(@TempDir dir: File) {
        fun observed(test: String, reason: String) = "#?" + row(test, reason)
        part(
            dir, "20-1", listOf("a", "b", "c").map { row(it, "OBSERVING") }, "tally\treaches-change=1,shares-jvm-with-change=1,skipped=1",
            marked = listOf(
                "#+a\treaches-change", "#+b\tshares-jvm-changed-class", "#+c\tnone",
                observed("a", "REACHES_CHANGE"), observed("b", "SHARES_JVM_WITH_CHANGE"), observed("c", "SKIPPED"),
            ),
        )

        val counts = assertNotNull(assertNotNull(merge(dir)).sharedJvm)

        assertEquals(listOf(1, 2, 3), listOf(counts.shared, counts.ran, counts.discovered))
    }

    @Test
    fun `a record that does not hold the whole task counts nothing`(@TempDir dir: File) {
        part(dir, "20-1", listOf(row("a", "SHARES_JVM_WITH_CHANGE")), "tally\tshares-jvm-with-change=1", marked = listOf("#+a\tshares-jvm-changed-class"))
        part(dir, "3-1", listOf(row("b")), "tally\treaches-change=1", declaredRows = 2)

        assertNull(assertNotNull(merge(dir)).sharedJvm)
    }

    @Test
    fun `each test JVM's failure to list what it left out is kept`(@TempDir dir: File) {
        val note = AgentContract.NATIVE_TEST_IDS_NOTE
        part(dir, "20-1", listOf(row("a", "SKIPPED")), "$note\t/ids\tfull")
        part(dir, "3-1", listOf(row("b", "SKIPPED")), "$note\t/ids\tdenied")

        merge(dir)

        assertEquals(listOf("/ids\tfull", "/ids\tdenied"), noted(dir, note))
    }

    @Test
    fun `the order line says ordered where one test JVM was, and why not where none was`(@TempDir dir: File) {
        fun line(name: String, vararg notes: String): String? {
            val at = File(dir, name).apply { mkdirs() }
            notes.forEachIndexed { i, note -> part(at, "$i-1", listOf(row("t$i")), "outcome\tnarrowed", "order\t$note") }
            return assertNotNull(merge(at)).orderLine(":test")
        }

        assertContains(assertNotNull(line("both", "off:no-jupiter", "fail-fast")), ":test fail-fast order: ")
        val reasons = mapOf(
            AgentContract.ORDER_OFF_RECORDING to "this run records", AgentContract.ORDER_OFF_RUNS_EVERYTHING to "this run does not narrow",
            AgentContract.ORDER_OFF_BUILD_ORDER to "the build or the suite sets", AgentContract.ORDER_OFF_NESTED_STRICT to "it does not work with nestedLauncherStrict",
            AgentContract.ORDER_OFF_LISTENERS_OFF to "yoriwake's JUnit Platform listener is switched off",
            AgentContract.ORDER_OFF_NO_JUPITER to "JUnit Jupiter ordered no test by it", AgentContract.ORDER_OFF_FAILED to "the order could not be worked out",
        )
        reasons.forEach { (token, why) ->
            assertContains(assertNotNull(line(token.substringAfter(':'), token)), ":test fail-fast order off: $why")
        }
        assertContains(assertNotNull(line("mixed", "off:no-jupiter", "off:build-order")), reasons.getValue(AgentContract.ORDER_OFF_BUILD_ORDER))
        val plain = File(dir, "plain").apply { mkdirs() }
        part(plain, "1-1", listOf(row("a")), "outcome\tnarrowed")
        assertNull(assertNotNull(merge(plain)).orderLine(":test"))
    }

    @Test
    fun `classes that ran every test for want of coverage are one line, five of them by name`(@TempDir dir: File) {
        val limits = "com.acme.Limits=constant"
        part(dir, "20-1", listOf(row("a", "FULL_RUN")), "outcome\tfull-run", "uncovered\t$limits")
        part(dir, "3-1", listOf(row("b", "FULL_RUN")), "outcome\tfull-run", "uncovered\t$limits")
        assertEquals(
            "[yoriwake] :test every test ran: the map has no coverage for com.acme.Limits (it declares a compile-time constant)",
            merge(dir)?.uncoveredLine(":test"),
        )

        val many = File(dir, "many").apply { mkdirs() }
        part(many, "20-1", listOf(row("a", "FULL_RUN")), "outcome\tfull-run", "uncovered\t" + (1..7).joinToString(",") { "com.acme.C$it=kotlin" })
        val line = assertNotNull(merge(many)?.uncoveredLine(":test"))
        assertContains(line, "com.acme.C5 (it is Kotlin")
        assertFalse("C6" in line, line)
        assertTrue(line.endsWith(" and 2 more"), line)

        val narrowed = File(dir, "narrowed").apply { mkdirs() }
        part(narrowed, "20-1", listOf(row("a")), "outcome\tnarrowed")
        assertNull(assertNotNull(merge(narrowed)).uncoveredLine(":test"))
    }

    @Test
    fun `every test JVM's rows, lines and counts are one record`(@TempDir dir: File) {
        part(dir, "20-1", listOf(row("a"), row("b", "SKIPPED")), "outcome\tnarrowed", "tally\treaches-change=1,skipped=1",
            marked = listOf("#+a\treaches-change", "#+b\tnone", "#=a\tSUCCESSFUL"))
        part(dir, "3-1", listOf(row("c", "SKIPPED")), "outcome\tnarrowed", "tally\tskipped=1", marked = listOf("#+c\tnone"))

        val merged = assertNotNull(merge(dir))

        assertEquals(
            listOf(
                "# test\tverdict\treason", "#!record-version\t2", "#!rows\t3", "#!jvms\t2", "#!writers\t2",
                "#!run-token\ttoken-1", "#!outcome\tnarrowed", "#!tally\treaches-change=1,skipped=2",
                row("a"), row("b", "SKIPPED"), row("c", "SKIPPED"),
                "#+a\treaches-change", "#+b\tnone", "#+c\tnone", "#=a\tSUCCESSFUL",
            ),
            lines(dir),
        )
        assertEquals(
            "[yoriwake] :test of 3 tests discovered in 2 test JVMs: reaches-change=1 skipped=2", merged.line(":test"),
        )
    }

    @Test
    fun `one test JVM's record and line are its own, but for the merge's notes`(@TempDir dir: File) {
        part(dir, "7-1", listOf(row("a")), "outcome\tnarrowed", "tally\treaches-change=1")

        assertEquals("[yoriwake] :test of 1 tests discovered: reaches-change=1", merge(dir)?.line(":test"))
        assertEquals(listOf(row("a")), rows(dir))
        assertEquals(listOf("1"), noted(dir, "jvms"))
        assertEquals(emptyList(), noted(dir, "writer"))
    }

    @Test
    fun `counts each writer made are summed, and facts about the run are written once`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "outcome\tnarrowed", "lines-only\t3", "paths-ignored\t2", "complement\t4\t1",
            "class-runs-whole\tjunit4-runner=1,junit4-shape=2")
        part(dir, "2-1", listOf(row("b")), "outcome\tfull-run", "lines-only\t3", "paths-ignored\t2", "complement\t1\t5",
            "class-runs-whole\tjunit4-shape=3")
        part(dir, "3-1", emptyList(), "outcome\tnot-decided", "lines-only\t3", "paths-ignored\t2")

        merge(dir)

        assertEquals(listOf("3"), noted(dir, "lines-only"), "each test JVM is handed the same changed classes")
        assertEquals(listOf("2"), noted(dir, "paths-ignored"))
        assertEquals(listOf("5\t6"), noted(dir, "complement"))
        assertEquals(listOf("junit4-runner=1,junit4-shape=5"), noted(dir, "class-runs-whole"))
        assertEquals(listOf("narrowed,full-run"), noted(dir, "outcome"), "a test JVM handed no test decided nothing")
    }

    @Test
    fun `a pattern is unmatched only when no test JVM matched it, and pins are summed`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a", "ALWAYS_RUN")), "pins\t1\t3\t1\tcom.acme.Odd", "always-run\tA\t1", "always-run\tB\t0",
            "always-run\tC\t0", "depends-on-tests\tg\tP\t0", "depends-on-tag\tg\tcom.acme.One")
        part(dir, "2-1", listOf(row("b")), "tally\treaches-change=1", "pins\t2\t3\t0", "always-run\tA\t0", "always-run\tB\t1",
            "always-run\tC\t0", "depends-on-tests\tg\tP\t1", "depends-on-tag\tg\tcom.acme.Two")

        val merged = assertNotNull(merge(dir))

        assertEquals(listOf("A\t1", "B\t1", "C\t0"), noted(dir, "always-run"))
        assertEquals(listOf("g\tP\t1"), noted(dir, "depends-on-tests"))
        assertEquals(listOf("g\tcom.acme.One", "g\tcom.acme.Two"), noted(dir, "depends-on-tag"))
        assertContains(merged.pinnedLine(":test")!!, "[yoriwake] :test 3 tests always-run by configuration, not by selection (3 patterns")
        assertContains(merged.pinnedLine(":test")!!, "1 test classes pinned because their annotations could not be read, first com.acme.Odd")
        assertContains(merged.unmatchedPinsLine(":test")!!, "matched NO test, so they are protecting nothing: [C].")
    }

    @Test
    fun `patterns matched by different test JVMs raise no warning`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "always-run\tA\t1", "always-run\tB\t0")
        part(dir, "2-1", listOf(row("b")), "always-run\tA\t0", "always-run\tB\t1")

        assertNull(merge(dir)?.unmatchedPinsLine(":test"))
    }

    @Test
    fun `a retry round that decides every test again adds no row and no count`(@TempDir dir: File) {
        // The later round has the lower process id, as after the ids wrap around.
        part(dir, "900-1", listOf(row("a"), row("b", "SKIPPED")), "tally\treaches-change=1,skipped=1", marked = listOf("#=a\tFAILED"))
        part(dir, "12-1", listOf(row("a"), row("b", "SKIPPED")), "tally\treaches-change=1,skipped=1", marked = listOf("#=a\tSUCCESSFUL"))

        val merged = assertNotNull(merge(dir))

        assertEquals(listOf(row("a"), row("b", "SKIPPED")), rows(dir))
        assertEquals("[yoriwake] :test of 2 tests discovered in 2 test JVMs: reaches-change=1 skipped=1", merged.line(":test"))
        assertContains(lines(dir), "#=a\tFAILED")
        assertContains(lines(dir), "#=a\tSUCCESSFUL")
    }

    @Test
    fun `a test JVM that decided nothing does not speak for what an observing run would have done`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "observed-outcome\tnot-decided")
        part(dir, "2-1", listOf(row("b")), "observed-outcome\tnarrowed")

        merge(dir)

        assertEquals(listOf("narrowed"), noted(dir, "observed-outcome"))
    }

    @Test
    fun `the classes behind a test are ordered by what they reach over the whole task`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), marked = listOf("#>a\tBar,Foo"))
        part(dir, "2-1", listOf(row("b"), row("c", "SKIPPED")), marked = listOf("#>b\tFoo", "#>c\tBar"))
        part(dir, "3-1", listOf(row("a"), row("d")), marked = listOf("#>a\tFoo,Bar"))

        merge(dir)

        assertEquals(listOf("#>a\tFoo,Bar", "#>b\tFoo", "#>c\tBar"), lines(dir).filter { it.startsWith("#>") })
    }

    @Test
    fun `test JVMs that decided one test differently keep both rows`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")))
        part(dir, "2-1", listOf(row("a", "SKIPPED"), row("b")))

        val merged = merge(dir)

        assertEquals(listOf(row("a"), row("a", "SKIPPED"), row("b")), rows(dir))
        assertEquals("1 tests were decided by two test JVMs, so the counts may hold them twice", merged?.partial)
    }

    @Test
    fun `a retry round that judges a test otherwise keeps the first round's decision`(@TempDir dir: File) {
        // Plain JUnit 4 judges a class by the methods its runner holds, which a retry filters.
        part(dir, "1-5-1", listOf(row("a"), row("b", "CLASS_GRANULARITY")), "tally\treaches-change=1,skipped=1", "plain-left-out\t1",
            "class-runs-whole\tjunit4-shape=1", "class-runs-whole-first\tjunit4-shape\tcom.acme.Odd")
        part(dir, "1-6-1", listOf(row("b", "SKIPPED")), "tally\tskipped=1", "plain-left-out\t1", marked = listOf("#+b\tnone"))

        val merged = assertNotNull(merge(dir))

        assertEquals(listOf(row("a"), row("b", "CLASS_GRANULARITY")), rows(dir))
        assertEquals("[yoriwake] :test of 2 tests discovered in 2 test JVMs: reaches-change=1 skipped=1", merged.line(":test"))
        assertEquals(
            "[yoriwake] :test plain JUnit 4 selects whole classes: 1 left out; 1 ran whole (junit4-shape, first com.acme.Odd)",
            merged.plainLine(":test"),
        )
        assertEquals(emptyList(), lines(dir).filter { it.startsWith("#+") })
    }

    @Test
    fun `an unmatched pattern is not claimed while a test JVM's record is missing`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "always-run\tA\t0")
        part(dir, "2-1", listOf(row("b")), declaredRows = 2)

        assertNull(assertNotNull(merge(dir)).unmatchedPinsLine(":test"))
    }

    @Test
    fun `a part cut short or of another run is left out, and the record and the line say so`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "tally\treaches-change=1")
        part(dir, "2-1", listOf(row("b")), "tally\treaches-change=2", declaredRows = 2)
        part(dir, "3-1", listOf(row("c")), "tally\treaches-change=1", token = "token-0")

        val merged = assertNotNull(merge(dir))

        val why = "decisions.tsv.2-1.part was cut short; decisions.tsv.3-1.part was not written by this run"
        assertEquals(listOf(why), noted(dir, "partial"))
        assertEquals(listOf(row("a")), rows(dir))
        assertEquals("[yoriwake] :test of 1 tests discovered: reaches-change=1. Partial: $why.", merged.line(":test"))
    }

    @Test
    fun `without a known token every part is kept, and parts naming different runs are partial`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")))
        part(dir, "2-1", listOf(row("b")))
        assertNull(merge(dir, token = null)?.partial)

        part(dir, "3-1", listOf(row("c")), token = null)

        assertNotNull(merge(dir, token = null)?.partial)
        assertEquals(3, rows(dir).size)
    }

    @Test
    fun `a test JVM that captured and left no record makes the record partial`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")))
        for (worker in 1..2) File(dir, "${AgentContract.RAW_DIR}/${AgentContract.WORKER_DIR_PREFIX}$worker").mkdirs()

        merge(dir)

        assertEquals(listOf("1 of 2 test JVMs left no decision record"), noted(dir, "partial"))
    }

    @Test
    fun `a test JVM that ran several test plans is one, and its record is whole`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "tally\treaches-change=1")
        for (plan in listOf("worker-1", "worker-1-p2", "worker-1-p3")) File(dir, "raw/$plan").mkdirs()

        assertNotNull(merge(dir))

        assertEquals(emptyList(), noted(dir, AgentContract.PARTIAL_NOTE))
    }

    @Test
    fun `test JVMs that only pinned tests have no summary line`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a", "ALWAYS_RUN")), "pins\t1\t1\t0", "always-run\tA\t1")

        assertNull(assertNotNull(merge(dir)).line(":test"))
    }

    @Test
    fun `a record that cannot be written says so, and what the parts say is still returned`(@TempDir dir: File) {
        part(dir, "1-1", listOf(row("a")), "tally\treaches-change=1")
        // A directory with a file in it can be neither replaced nor deleted.
        File(dir, "${AgentContract.DECISIONS_FILE}/occupied").apply { parentFile.mkdirs() }.writeText("x")
        val warnings = mutableListOf<String>()

        assertEquals("[yoriwake] :test of 1 tests discovered: reaches-change=1", merge(dir, warnings = warnings)?.line(":test"))
        assertContains(warnings.single(), "could not write decisions.tsv for the whole task")
    }

    @Test
    fun `with no part to read the file stays as the last test JVM wrote it`(@TempDir dir: File) {
        val file = File(dir, AgentContract.DECISIONS_FILE).apply { writeText("as it was\n") }
        val warnings = mutableListOf<String>()
        assertNull(merge(dir, warnings = warnings))
        assertEquals(emptyList(), warnings)

        part(dir, "1-1", listOf(row("a")), declaredRows = 5)

        assertNull(merge(dir, warnings = warnings))
        assertEquals("as it was\n", file.readText())
        assertContains(warnings.single(), "was cut short")
    }

    @Test
    fun `any test JVM's note that the build would have run a test counts, no row alone does`(@TempDir dir: File) {
        assertFalse(DecisionParts.leftOutOfTheBuild(dir))

        part(dir, "1-1", listOf(row("a", "SKIPPED")))
        assertFalse(DecisionParts.leftOutOfTheBuild(dir))

        part(dir, "2-1", listOf(row("b", "SKIPPED")), "${AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE}\t1")
        assertTrue(DecisionParts.leftOutOfTheBuild(dir))
        assertEquals(listOf("1"), assertNotNull(merge(dir)).let { noted(dir, AgentContract.LEFT_OUT_OF_THE_BUILD_NOTE) })
    }
}
