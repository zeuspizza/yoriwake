package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import io.github.zeuspizza.yoriwake.gradle.report.MapReportFixture.Companion.jupiter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.StringWriter
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class RankTest {

    @TempDir
    lateinit var dir: File

    private fun fixture() = MapReportFixture(dir)

    private fun markdown(fixture: MapReportFixture, top: Int = 20): String {
        val map = fixture.map()
        return RankRender.markdown(fixture.asked(top = top), map, Rank.of(map, fixture.mapDir))
    }

    private fun failure(id: String, outcome: String = "FAILED", retried: Boolean = false) =
        "{ \"id\": ${Json.string(id)}, \"type\": \"test\", \"outcome\": \"$outcome\", \"passedOnRetry\": $retried }"

    private fun lastRun(vararg failures: String, complete: Boolean = true) =
        "{ \"version\": 1, \"commit\": \"fedcba9876543210\", \"complete\": $complete, \"failures\": [${failures.joinToString()}] }"

    @Test
    fun `tests rank one by one and classes by the sum of theirs`() {
        val template = "[engine:junit-jupiter]/[class:a.PTest]/[test-template:p(int)]/[test-template-invocation:"
        val rank = fixture()
            .test(jupiter("a.SlowTest", "s"), 300, "a.Adder")
            .test("$template#1]", 200, "a.Adder").test("$template#2]", 250, "a.Adder")
            .test(jupiter("a.QuickTest", "q"), 1, "a.Adder").rank()

        assertEquals(
            listOf("a.SlowTest.s()", "a.PTest.p(int) [#2]", "a.PTest.p(int) [#1]", "a.QuickTest.q()"), rank.tests.map { it.name },
        )
        assertEquals(
            listOf(Triple("a.PTest", 450_000_000L, 2), Triple("a.SlowTest", 300_000_000L, 1), Triple("a.QuickTest", 1_000_000L, 1)),
            rank.classes.map { Triple(it.name, it.nanos, it.tests) },
        )
    }

    @Test
    fun `a test without a duration is counted and never ranked as quick`() {
        val fixture = fixture()
            .test(jupiter("a.ATest", "timed"), 5, "a.Adder").test(jupiter("a.ATest", "not"), 0, "a.Adder")
            .raw("SUCCESSFUL\tx\ta.Adder\t${jupiter("a.BTest", "garbled")}")

        val rank = fixture.rank()
        assertEquals(listOf("a.ATest.timed()"), rank.tests.map { it.name })
        assertEquals(2, rank.testsWithoutDuration)
        assertEquals(listOf("a.ATest" to 1), rank.classes.map { it.name to it.timed })
        val text = markdown(fixture)
        assertContains(text, "Tests with no duration recorded, which are not ranked: 2.")
        assertContains(text, "| `a.ATest` | 5 ms | 2, 1 without a duration |")
    }

    @Test
    fun `a retried test has one duration, its longest`() {
        val id = jupiter("a.ATest", "a")
        val rank = fixture().test(id, 5, "a.Adder", outcome = "FLAKY").test(id, 9, "a.Adder", outcome = "FLAKY").rank()

        assertEquals(listOf(9_000_000L to "FLAKY"), rank.tests.map { it.nanos to it.outcome })
        assertEquals(9_000_000L, rank.classes.single().nanos)
    }

    @Test
    fun `a test's worst outcome is told, whichever record came first`() {
        val id = jupiter("a.ATest", "a")
        val rank = fixture().test(id, 5, "a.Adder").test(id, 9, "a.Adder", outcome = "FAILED").rank()

        assertEquals(listOf("FAILED"), rank.tests.map { it.outcome })
        assertEquals(listOf("a.ATest.a()"), rank.failed.map { it.name })
    }

    @Test
    fun `a feature that is timed with its iterations ranks once, and its class is not timed twice`() {
        val feature = "[engine:spock]/[spec:a.ASpec]/[feature:f]"
        val rank = fixture().test(feature, 180, "a.Adder").test("$feature/[iteration:0]", 30, "a.Adder").rank()

        assertEquals(listOf("a.ASpec.f"), rank.tests.map { it.name })
        assertEquals(Triple(180_000_000L, 2, 2), rank.classes.single().run { Triple(nanos, tests, timed) })
        assertEquals(180_000_000L, rank.recordedNanos)
    }

    @Test
    fun `a failing test whose name the map escapes is one row`() {
        val id = "[engine:kotest]/[spec:a.Spec]/[test:a\\b\tc]"
        val rank = fixture().test(id, 5, "a.Adder", outcome = "FAILED").lastRun(lastRun(failure(id))).rank()

        assertEquals(listOf(Triple("a.Spec.a\\b\tc", "failed", "FAILED")), rank.failed.map { Triple(it.name, it.lastRun, it.recorded) })
    }

    @Test
    fun `the first line says what a duration is, and none is a share or a saving`() {
        val text = markdown(fixture().test(jupiter("a.ATest", "a"), 1234, "a.Adder"))

        assertContains(text.lines()[2], "inside the instrumented test JVM")
        assertContains(text, "| `a.ATest.a()` | 1.2 s | SUCCESSFUL |")
        assertFalse("%" in text)
    }

    @Test
    fun `the test JVMs' own time is told only when every one of the one recording is known`() {
        fun jvms(vararg rows: String, second: String = "run1/worker-2"): Double? {
            val fixture = MapReportFixture(File(dir, "${rows.size}-${second.hashCode()}"))
                .test(jupiter("a.ATest", "a"), 5, "a.Adder").test(jupiter("a.BTest", "b"), 5, "a.Adder", jvm = second)
            File(fixture.mapDir, CoverageDecoder.JVM_SECONDS_FILE).writeText(rows.joinToString("") { "$it\n" })
            return fixture.rank().jvmSeconds
        }
        assertEquals(5.5, jvms("run1/worker-1\t2.5", "run1/worker-2\t3"))
        assertNull(jvms("run1/worker-1\t2.5"))
        assertNull(jvms("run1/worker-1\t2.5", "run2/worker-2\t3", second = "run2/worker-2"))
    }

    @Test
    fun `an isolated recording says that a class's first test carries the warm-up`() {
        val fixture = fixture().test(jupiter("a.ATest", "a"), 5, "a.Adder")
        assertFalse("warm-up" in markdown(fixture))

        File(fixture.mapDir, AgentContract.JVM_MODE_FILE).writeText("run1/worker-1\t${AgentContract.MODE_ISOLATED}\n")
        assertContains(markdown(fixture), "warm-up")
    }

    @Test
    fun `failures are those of the last run and those the map still holds, by where they stand`() {
        val fixture = fixture()
            .test(jupiter("a.ATest", "passes"), 5, "a.Adder")
            .test(jupiter("a.ATest", "breaks"), 5, "a.Adder")
            .test(jupiter("a.ATest", "stands"), 5, "a.Adder", outcome = "FAILED")
            .test(jupiter("a.ATest", "flaky"), 5, "a.Adder", outcome = "FLAKY")
            .lastRun(
                lastRun(
                    failure(jupiter("a.ATest", "breaks")), failure(jupiter("a.NewTest", "hangs"), "DID_NOT_FINISH"),
                    failure(jupiter("a.ATest", "again"), retried = true),
                ),
            )

        assertEquals(
            listOf(
                Triple("a.ATest.breaks()", "failed", "SUCCESSFUL"), Triple("a.NewTest.hangs()", "did not finish", null),
                Triple("a.ATest.stands()", null, "FAILED"),
                Triple("a.ATest.again()", "passed on retry", null), Triple("a.ATest.flaky()", null, "FLAKY"),
            ),
            fixture.rank().failed.map { Triple(it.name, it.lastRun, it.recorded) },
        )
        val text = markdown(fixture)
        assertContains(text, "Last run at commit `fedcba9876`")
        assertContains(text, "| `a.ATest.stands()` | not listed | FAILED |")
        assertContains(text, "how often a test failed is not known")
        assertFalse("most" in text.lowercase())
    }

    @Test
    fun `a last run that is absent, torn or of another version never reads as one without failures`() {
        fun section(json: String?): String {
            val fixture = MapReportFixture(File(dir, "${json.hashCode()}")).test(jupiter("a.ATest", "a"), 5, "a.Adder")
            json?.let(fixture::lastRun)
            return markdown(fixture).split("## Tests that failed\n").also { assertEquals(2, it.size) }[1]
        }
        val whole = lastRun(failure(jupiter("a.ATest", "a")))
        for ((json, why) in listOf(
            null to "no run has left a report", whole.dropLast(5) to "is not whole", "[]" to "is not whole", "" to "is not whole",
            "{ \"version\": 1 }" to "is not whole", whole.replace("\"version\": 1", "\"version\": 2") to "another version",
        )) {
            val text = section(json)
            assertContains(text, "What failed in the last run is not known: ", message = "$json")
            assertContains(text, why)
            assertContains(text, "The map holds no failed or flaky test.")
            assertFalse("None is listed" in text)
        }
        assertContains(section(lastRun(complete = false)), "may lack a failure")
        assertContains(section(lastRun()), "None is listed by the last run at commit `fedcba9876`, nor held by the map.")
    }

    @Test
    fun `the JSON holds every row and why the last run is not known`() {
        val fixture = fixture().apply { repeat(5) { test(jupiter("a.ATest", "a$it"), it + 1, "a.Adder") } }
        val map = fixture.map()
        val out = StringWriter()
        RankRender.json(fixture.asked(top = 2), map, Rank.of(map, fixture.mapDir), out)

        val json = Json.parse(out.toString()) as Map<*, *>
        assertEquals(5, (json["slowestTests"] as List<*>).size)
        assertEquals(1, (json["slowestTestClasses"] as List<*>).size)
        assertEquals(false, (json["lastRun"] as Map<*, *>)["known"])
        assertContains(markdown(fixture, top = 2), "3 more are in the JSON file")

        val several = MapReportFixture(File(dir, "several")).apply { repeat(4) { test(jupiter("a.T${it}Test", "t"), it + 1, "a.Adder", outcome = "FAILED") } }
        assertEquals(3, Regex("3 more are in the JSON file").findAll(markdown(several, top = 1)).count(), "every list is cut")
    }
}
