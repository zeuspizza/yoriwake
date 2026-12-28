package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.report.MapReportFixture.Companion.jupiter
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.StringWriter
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SurveyTest {

    @TempDir
    lateinit var dir: File

    private fun fixture() = MapReportFixture(dir)

    private fun markdown(fixture: MapReportFixture, testClasses: List<File> = emptyList(), top: Int = 20): String {
        val asked = fixture.asked(testClasses, top)
        val map = fixture.map()
        return SurveyRender.markdown(asked, map, Survey.of(map, fixture.mapDir, testClasses))
    }

    private fun MapReportFixture.fillers(count: Int = 10) = apply {
        repeat(count) { test(jupiter("a.FillerTest", "f$it"), 1, "a.Filler") }
    }

    @Test
    fun `tests are told apart by who else ran their classes`() {
        val survey = fixture()
            .test(jupiter("a.ATest", "a1"), 5, "a.Adder")
            .test(jupiter("a.ATest", "a2"), 7, "a.Adder", "a.Parser")
            .test(jupiter("a.BTest", "b1"), 9, "a.Adder", "a.Parser")
            .test(jupiter("a.CTest", "c1"), 3, "a.Clock").survey()

        assertEquals(
            listOf(Triple("a.ATest.a1()", 1, 3), Triple("a.ATest.a2()", 2, 2), Triple("a.BTest.b1()", 2, 2)),
            survey.shared.map { Triple(it.test, it.classes, it.fewest) },
        )
        assertEquals(listOf("a.Clock" to "a.CTest.c1()"), survey.single.map { it.className to it.coverer })
        val parser = survey.slowest.single { it.className == "a.Parser" }
        assertEquals(listOf("a.BTest.b1()", "a.ATest.a2()"), parser.slowest.map { it.test })
        assertEquals("a.ATest.a2()", parser.fastest.test)
        assertEquals(listOf("a.Adder", "a.Parser"), survey.slowest.map { it.className })
    }

    @Test
    fun `a slowest list holds three tests of a class and counts them all`() {
        val survey = fixture().apply { repeat(5) { test(jupiter("a.ATest", "a$it"), it + 1, "a.Adder") } }.survey()

        val adder = survey.slowest.single()
        assertEquals(5, adder.tests)
        assertEquals(listOf("a.ATest.a4()", "a.ATest.a3()", "a.ATest.a2()"), adder.slowest.map { it.test })
        assertEquals("a.ATest.a0()", adder.fastest.test)
    }

    @Test
    fun `test classes, their helpers and generated classes are no covered classes`() {
        val classes = File(dir, "classes").also { File(it, "a").mkdirs() }
        File(classes, "a/Fakes\$Clock.class").writeText("")
        val fixture = fixture()
            .test(jupiter("a.ATest", "a1"), 5, "a.Adder", "a.ATest\$1", "a.ATestKt", "a.Fakes\$Clock", "a.Port\$MockitoMock\$12", "a.Dao\$\$EnhancerBySpringCGLIB\$\$1")

        assertEquals(listOf("a.Adder"), fixture.survey(listOf(classes)).single.map { it.className })
        assertTrue(fixture.survey(listOf(classes)).testClassesKnown)
        // Without the compiled test classes a helper cannot be told from a class under test, and the report says so.
        val unknown = fixture.survey()
        assertEquals(listOf("a.Adder", "a.Fakes"), unknown.single.map { it.className })
        assertFalse(unknown.testClassesKnown)
        assertContains(markdown(fixture), "The test classes are not compiled here")
        assertFalse("not compiled here" in markdown(fixture, listOf(classes)))
    }

    @Test
    fun `a class Kotlin inlined into is no generated one`() {
        val survey = fixture().test(jupiter("a.ATest", "a1"), 5, "a.Flow\$map\$\$inlined\$transform\$1").survey()

        assertEquals(listOf("a.Flow"), survey.single.map { it.className })
    }

    @Test
    fun `a nested class counts as the class it is in`() {
        val survey = fixture()
            .test(jupiter("a.ATest", "a1"), 5, "a.Order\$Line")
            .test(jupiter("a.BTest", "b1"), 5, "a.Order\$Total").survey()

        assertEquals(emptyList(), survey.single)
        assertEquals(listOf("a.ATest.a1()", "a.BTest.b1()"), survey.shared.map { it.test })
    }

    @Test
    fun `a test of test classes only shares none, and is counted apart`() {
        val fixture = fixture().test(jupiter("a.DTest", "d1"), 5, "a.DTest").test(jupiter("a.ATest", "a1"), 5, "a.Adder")

        val survey = fixture.survey()
        assertEquals(emptyList(), survey.shared)
        assertEquals(emptyList(), survey.uncovered)
        assertEquals(1, survey.testClassesOnly)
        assertContains(markdown(fixture), "Tests that ran test classes only, so have none to share: 1.")
    }

    @Test
    fun `a test without coverage is listed, the timed ones first`() {
        val fixture = fixture()
            .test(jupiter("a.DTest", "disabled"), 0, outcome = "UNKNOWN")
            .test(jupiter("a.DTest", "skipped"), 0, outcome = "SKIPPED")
            .test(jupiter("a.DTest", "process"), 40, outcome = "UNKNOWN")
            // Ran a library's class of the recorded packages and none of the build's.
            .test(jupiter("a.DTest", "library"), 60, "a.lib.Dep", outcome = "UNKNOWN")
            .test(jupiter("a.ATest", "a1"), 5, "a.Adder")

        assertEquals(
            listOf("a.DTest.library()" to 60_000_000L, "a.DTest.process()" to 40_000_000L, "a.DTest.disabled()" to null, "a.DTest.skipped()" to null),
            fixture.survey().uncovered.map { it.test to it.nanos },
        )
        val text = markdown(fixture)
        assertContains(text, "| `a.DTest.disabled()` | no duration | 1 of 1 |")
        assertContains(text, "| `a.DTest.skipped()` | skipped | 1 of 1 |")
        assertContains(text, "every selecting run runs them")
    }

    @Test
    fun `the invocations of one method are one test`() {
        val template = "[engine:junit-jupiter]/[class:a.PTest]/[test-template:p(int)]"
        val survey = fixture()
            .test("$template/[test-template-invocation:#1]", 5, "a.Parser")
            .test("$template/[test-template-invocation:#2]", 6, "a.Parser")
            .test("$template/[test-template-invocation:#3]", 7, outcome = "UNKNOWN").survey()

        assertEquals("a.PTest.p(int)" to 18_000_000L, survey.single.single().run { coverer to nanos })
        assertEquals(1 to 3, survey.uncovered.single().run { records to of })
        // What the third ran is not known, so nothing is claimed of the method's classes.
        assertEquals(emptyList(), survey.shared)
    }

    @Test
    fun `a test class's set-up goes with its own tests and stands beside another's`() {
        val survey = fixture()
            .test(jupiter("a.ATest", "a1"), 5, "a.Own", "a.Other")
            .setup("a.ATest", "a.Own").setup("a.BTest", "a.Other", "a.Alone").survey()

        assertEquals(
            listOf(Triple("a.Alone", "a.BTest", true), Triple("a.Own", "a.ATest.a1()", false)),
            survey.single.map { Triple(it.className, it.coverer, it.setup) },
        )
        assertEquals(emptyList(), survey.shared, "a.Own is a1's own")
    }

    @Test
    fun `another class's set-up makes a class shared`() {
        val survey = fixture().test(jupiter("a.ATest", "a1"), 5, "a.Other").setup("a.BTest", "a.Other").survey()

        assertEquals(listOf("a.ATest.a1()" to 2), survey.shared.map { it.test to it.fewest })
        assertEquals(emptyList(), survey.single)
    }

    @Test
    fun `classes that ran where no test class could be named are counted, and marked where one test ran them too`() {
        val fixture = fixture().test(jupiter("a.ATest", "a1"), 5, "a.Adder", "a.Parser").outsideTests("a.Boot", "a.Adder")

        assertEquals(1, fixture.survey().outsideTestsOnly)
        assertEquals(mapOf("a.Adder" to true, "a.Parser" to false), fixture.survey().single.associate { it.className to it.outsideTests })
        val text = markdown(fixture)
        assertContains(text, "as a test JVM started or between tests, and are in no list: 1.")
        assertContains(text, "| `a.Adder` | `a.ATest.a1()` | 5 ms | `also-outside-tests` |")
    }

    @Test
    fun `a class that ran between two test classes is called neither shared nor one test's`() {
        val fixture = fixture()
            .test(jupiter("a.ATest", "a1"), 5, "a.Closed").setup(listOf("a.ATest", "a.BTest"), "a.Closed", "a.Neither")

        val survey = fixture.survey()
        assertEquals(emptyList(), survey.shared)
        assertEquals(emptyList(), survey.single)
        assertEquals(2, survey.eithers)
        assertContains(markdown(fixture), "neither shared nor one test's: 2.")
        // One of two classes that are both others is certainly another's.
        val other = MapReportFixture(File(dir, "other")).test(jupiter("a.CTest", "c1"), 5, "a.Closed").setup(listOf("a.ATest", "a.BTest"), "a.Closed")
        assertEquals(listOf("a.CTest.c1()"), other.survey().shared.map { it.test })
        assertEquals(0, other.survey().eithers)
    }

    @Test
    fun `a test with a record that names no class is called neither shared nor a test of test classes only`() {
        val template = "[engine:junit-jupiter]/[class:a.PTest]/[test-template:p(int)]"
        val survey = fixture()
            .test("$template/[test-template-invocation:#1]", 5, "a.Parser").test("$template/[test-template-invocation:#2]", 7, outcome = "UNKNOWN")
            .test(jupiter("a.ATest", "a1"), 5, "a.Parser").test(jupiter("a.DTest", "d"), 5, outcome = "UNKNOWN").survey()

        assertEquals(listOf("a.ATest.a1()"), survey.shared.map { it.test })
        assertEquals(0, survey.testClassesOnly)
        assertEquals(listOf("a.PTest.p(int)", "a.DTest.d()"), survey.uncovered.map { it.test })
    }

    @Test
    fun `a feature that is timed with its iterations is not timed twice`() {
        val feature = "[engine:spock]/[spec:a.ASpec]/[feature:\$spock_feature_0_0]"
        val survey = fixture().test(feature, 180, "a.Adder")
            .test("$feature/[iteration:0]", 30, "a.Adder").test("$feature/[iteration:1]", 30, "a.Adder").survey()

        assertEquals(180_000_000L, survey.single.single().nanos)
    }

    @Test
    fun `the lists of single and slow classes say that tests without coverage may run them too`() {
        val without = fixture().fillers()
        assertFalse("may run any of them too" in markdown(without))

        val with = MapReportFixture(File(dir, "with")).fillers().test(jupiter("a.DTest", "d"), 5, outcome = "UNKNOWN")
        assertEquals(2, Regex("no coverage recorded \\(1\\) may run any of them too").findAll(markdown(with)).count())
    }

    @Test
    fun `a class first touched while its one test ran is marked`() {
        val survey = fixture()
            .test(jupiter("a.A1Test", "a"), 5, "a.Rates")
            .test(jupiter("a.A2Test", "a"), 5, "a.Later")
            .touched("a.Rates\$Table", 0).touched("a.Later", 0).survey()

        assertEquals(mapOf("a.Rates" to true, "a.Later" to false), survey.single.associate { it.className to it.firstInItsJvm })
    }

    @Test
    fun `a JVM whose touches were not all observed marks nothing`() {
        val survey = fixture().test(jupiter("a.A1Test", "a"), 5, "a.Rates")
            .touched("a.Rates", 0).touched(AgentContract.FIRST_TOUCH_ANY, 3).survey()

        assertFalse(survey.single.single().firstInItsJvm)
    }

    @Test
    fun `a first touch counts in the test JVM it was in`() {
        val survey = fixture()
            .test(jupiter("a.A1Test", "a"), 5, "a.Other").test(jupiter("a.A2Test", "a"), 5, "a.Other")
            .test(jupiter("a.B1Test", "b"), 5, "a.Other", jvm = "run1/worker-2").test(jupiter("a.B2Test", "b"), 5, "a.Rates", jvm = "run1/worker-2")
            .touched("a.Rates", 1).touched("a.Rates", 0, jvm = "run1/worker-2").survey()

        assertFalse(survey.single.single { it.className == "a.Rates" }.firstInItsJvm)
    }

    @Test
    fun `a class is of slow tests only when its every test is one`() {
        val survey = fixture().fillers(18)
            .test(jupiter("a.SlowTest", "s1"), 900, "a.Report", "a.Filler")
            .test(jupiter("a.SlowTest", "s2"), 800, "a.Report").survey()

        assertEquals(1_000_000L, survey.slowNanos, "nine tenths of twenty tests took no longer")
        // One that takes as long as nine tenths of the tests do is no slow one.
        assertEquals(listOf("a.Report"), survey.slowOnly!!.map { it.className })
        assertEquals("a.SlowTest.s2()", survey.slowOnly!!.single().fastest.test)
    }

    @Test
    fun `a quicker test of the class whose set-up ran it, or an unknown duration, keeps it out`() {
        fun MapReportFixture.graded() = apply { repeat(20) { test(jupiter("a.FillerTest", "f$it"), it + 1, "a.Filler") } }
        val slow = jupiter("a.SlowTest", "s1")

        val quickSibling = MapReportFixture(File(dir, "1")).graded().test(slow, 900, "a.Report")
            .test(jupiter("a.SlowTest", "quick"), 1, "a.Other").setup("a.SlowTest", "a.Report").survey()
        assertFalse(quickSibling.slowOnly!!.any { it.className == "a.Report" })

        val untimed = MapReportFixture(File(dir, "2")).graded().test(slow, 900, "a.Report").test(jupiter("a.XTest", "x"), 0, "a.Report").survey()
        assertFalse(untimed.slowOnly!!.any { it.className == "a.Report" })
        assertEquals(1, untimed.slowUnjudged)

        val partly = MapReportFixture(File(dir, "4")).graded().test(slow, 900, "a.Report").test("$slow/[iteration:1]", 900, "a.Report", outcome = "UNKNOWN").survey()
        assertFalse(partly.slowOnly!!.any { it.className == "a.Report" })
        assertEquals(1, partly.slowUnjudged)

        val alone = MapReportFixture(File(dir, "3")).graded().test(slow, 900, "a.Report").survey()
        assertEquals(listOf("a.Report"), alone.slowOnly!!.map { it.className })
        assertEquals(0, alone.slowUnjudged)
    }

    @Test
    @Timeout(60)
    fun `a large suite whose every test class sets up the same classes is surveyed in time`() {
        val common = (1..200).map { "a.C$it" }.toTypedArray()
        val fixture = fixture()
        for (type in 1..1000) {
            fixture.setup("a.T${type}Test", *common)
            repeat(5) { fixture.raw("SUCCESSFUL\t${type + it}\t${common.joinToString(",")}\t${jupiter("a.T${type}Test", "m$it")}") }
        }
        val map = fixture.map()

        val started = System.nanoTime()
        val survey = Survey.of(map, fixture.mapDir, emptyList())

        assertEquals(5000, survey.shared.size)
        assertTrue(System.nanoTime() - started < 15_000_000_000, "the survey took ${(System.nanoTime() - started) / 1_000_000} ms")
    }

    @Test
    fun `too few timed tests say nothing of what is slow`() {
        val fixture = fixture().fillers(9)

        assertNull(fixture.survey().slowOnly)
        assertContains(markdown(fixture), "Fewer than 10 tests have a duration")
    }

    @Test
    fun `no text calls a test worthless, and each list says what it cannot see`() {
        val text = markdown(
            fixture().fillers().test(jupiter("a.ATest", "a1"), 5, "a.Adder").test(jupiter("a.DTest", "d"), 0, outcome = "UNKNOWN")
                .test(jupiter("a.BTest", "b1"), 50, "a.Filler"),
        )

        val worded = text.replace(Regex("`[^`]*`"), "")
        for (word in listOf("unused", "redundant", "useless", "dead", "delet", "remov", "obsolete", "duplicate", "unnecessary", "safe to")) {
            assertFalse(word in worded.lowercase(), "\"$word\" in $worded")
        }
        assertContains(text, "its own assertions and inputs")
        assertContains(text, "one test, with its class's set-up, would catch a regression")
        assertContains(text, "Coverage is per class")
        assertEquals(5, Regex("(?m)^## ").findAll(text).count())
    }

    @Test
    fun `the note on shared test JVMs names the setting, and an isolated map has none`() {
        val fixture = fixture().test(jupiter("a.ATest", "a1"), 5, "a.Adder")
        assertContains(markdown(fixture), "`-Pyoriwake.isolatedCapture`")

        File(fixture.mapDir, AgentContract.JVM_MODE_FILE).writeText("run1/worker-1\t${AgentContract.MODE_ISOLATED}\n")
        val isolated = markdown(fixture)
        assertFalse("isolatedCapture" in isolated)
        assertContains(isolated, "In this recording that is a test of the same test class.")
        assertContains(isolated, "each test class in a test JVM of its own")

        fixture.test(jupiter("a.BTest", "b1"), 5, "a.Adder", jvm = "run1/worker-2")
        assertContains(markdown(fixture), "some test classes sharing test JVMs, some in one of their own")
        assertContains(markdown(fixture), "isolatedCapture")
    }

    @Test
    fun `the header names the commit, several recordings and unreadable lines`() {
        val fixture = fixture()
            .test(jupiter("a.ATest", "a1"), 5, "a.Adder").test(jupiter("a.BTest", "b1"), 5, "a.Adder", jvm = "run2/worker-1")
            .raw("SUCCESSF\t5\ta.Adder\tt")

        val text = markdown(fixture)
        assertContains(text, "Recorded at commit `0123456789`")
        assertContains(text, "2 recordings")
        assertContains(text, "Unreadable lines of the map, in no figure here: 1.")
    }

    @Test
    fun `the Markdown holds the rows asked for and the JSON all of them`() {
        val fixture = fixture().apply { repeat(8) { test(jupiter("a.ATest", "a$it"), it + 1, "a.C$it") } }
        val text = markdown(fixture, top = 3)
        assertContains(text, "5 more are in the JSON file")
        assertFalse("`a.C3`" in text)

        val map = fixture.map()
        val out = StringWriter()
        SurveyRender.json(fixture.asked(), map, Survey.of(map, fixture.mapDir, emptyList()), out)
        val json = Json.parse(out.toString()) as Map<*, *>
        assertEquals("ok", json["status"])
        assertEquals(8, (json["classesOfOneTest"] as List<*>).size)
        assertNull(json["classesOfSlowTestsOnly"])
        assertEquals(emptyList<Any>(), json["testsWithNoCoverage"])
    }

    @Test
    fun `a test's name cannot break the table it stands in`() {
        val id = "[engine:kotest]/[spec:a.Spec]/[test:a|b\n`c` <x>]"
        val row = markdown(fixture().test(id, 5, "a.Adder")).lines().single { it.startsWith("| `a.Adder`") }

        assertEquals("| `a.Adder` | `` a.Spec.a\\|b `c` <x> `` | 5 ms |  |", row)
    }
}
