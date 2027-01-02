package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.gradle.report.RunHistory.Run
import io.github.zeuspizza.yoriwake.gradle.report.Savings.Doubt
import io.github.zeuspizza.yoriwake.gradle.report.Savings.Match
import io.github.zeuspizza.yoriwake.gradle.tasks.SavingsTask
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the savings report may claim, and what it has to leave open. */
class SavingsTest {

    private val a = test("ATest")
    private val b = test("BTest")
    private val c = test("CTest")

    private fun test(type: String, method: String = "passes()") = "[engine:junit-jupiter]/[class:dev.$type]/[method:$method]"

    private var clock = 0L

    private fun run(
        status: RunStatus.Kind, commit: String? = "c1", clean: Boolean? = true, platform: String? = "Linux amd64, Java 21", selection: String? = null,
        completes: String? = null, refused: Boolean = false, heard: Boolean = true, cause: String? = null, whole: Boolean = true, plain: Int = 0,
        leftOut: Set<String> = emptySet(), loosened: Set<String> = emptySet(), ran: Set<String> = emptySet(), failed: Set<String> = emptySet(), kind: String = LastRun.RECORD, failedOnce: Set<String> = emptySet(),
    ): Run {
        clock += 1000
        return Run(
            "$clock-x", ":test", clock, kind, status.token, commit, clean, platform, selection, completes, refused, buildFilter = false, heard,
            cause, whole, plain, leftOut, loosened, ran, failed, failedOnce,
        )
    }

    /** Selected [a] alone; its record is `s1`. */
    private fun selected(commit: String = "c1", clean: Boolean = true, leftOut: Set<String> = setOf(b, c), ran: Set<String> = setOf(a)) =
        run(RunStatus.Kind.SAFE_SELECTION, commit, clean, selection = if (clean) "s1" else null, leftOut = leftOut, ran = ran, kind = LastRun.SELECT)

    private fun full(commit: String = "c1", ran: Set<String> = setOf(a, b, c), failed: Set<String> = emptySet(), clean: Boolean = true, platform: String? = "Linux amd64, Java 21", heard: Boolean = true) =
        run(RunStatus.Kind.FULL_RUN, commit, clean, platform, ran = ran, failed = failed, heard = heard)

    private fun of(vararg runs: Run, time: LeftOutTime? = null, own: Set<Run> = runs.toSet()) = Savings.of(runs.toList(), own, time)

    @Test
    fun `a left-out test that fails in the run that completes the selecting one is found, whatever its cause`() {
        val selecting = selected()
        val complement = run(RunStatus.Kind.COMPLEMENT, completes = "s1", ran = setOf(b, c), failed = setOf(b), kind = LastRun.COMPLEMENT)

        val savings = of(selecting, complement)

        val found = savings.found.single()
        assertEquals(b to Match.COMPLEMENT, found.id to found.match)
        assertEquals(1, savings.missed)
        assertEquals(listOf(1, 2, 2), listOf(savings.checked, savings.checkedLeftOut, savings.checkedRanAgain))
        assertTrue(savings.unexplained.isEmpty())
    }

    @Test
    fun `at another commit, or on a changed tree, a failure is no miss but one whose cause is not known`() {
        for (later in listOf({ full("c2", failed = setOf(b)) }, { full("c1", failed = setOf(b), clean = false) })) {
            val savings = of(selected(), later())
            assertTrue(savings.found.isEmpty())
            assertEquals(listOf(b to Doubt.LATER), savings.unexplained.map { it.id to it.doubt })
            assertEquals(0, savings.checked)
        }
        assertTrue(of(selected(clean = false), full("c1", failed = setOf(b))).found.isEmpty(), "the selecting run's own change is in no commit")
    }

    @Test
    fun `one commit is one state only on one system and Java version, and never for a run that found it differs`() {
        assertEquals(Match.SAME_COMMIT, of(selected(), full(failed = setOf(b))).found.single().match)
        val refused = { run(RunStatus.Kind.FULL_RUN, refused = true, ran = setOf(a, b, c), failed = setOf(b), kind = LastRun.COMPLEMENT) }
        for (other in listOf({ full(failed = setOf(b), platform = "Linux amd64, Java 17") }, { full(failed = setOf(b), platform = null) }, refused)) {
            val savings = of(selected(), other())
            assertTrue(savings.found.isEmpty())
            assertEquals(listOf(b to Doubt.NOT_COMPARABLE), savings.unexplained.map { it.id to it.doubt })
        }
    }

    @Test
    fun `a test that also passed at the same state is listed, and not counted as missed`() {
        val savings = of(selected(), full(failed = setOf(b)), full())
        assertTrue(savings.found.single().alsoPassed)
        assertEquals(0, savings.missed)
    }

    @Test
    fun `an invocation stands for its parameterized test, and a set-up for the tests beneath it`() {
        val template = "[engine:junit-jupiter]/[class:dev.PTest]/[test-template:adds(int)]"
        val second = "$template/[test-template-invocation:#2]"
        val inPTest = of(selected(leftOut = setOf(template)), full(ran = setOf(second), failed = setOf(second)))
        assertEquals(1, inPTest.found.single().tests)
        assertEquals(1, inPTest.checkedRanAgain)

        val setUp = "[engine:junit-jupiter]/[class:dev.BTest]"
        val other = test("BTest", "other()")
        val ofSetUp = of(selected(leftOut = setOf(b, other, test("BTester"))), full(ran = setOf(a), failed = setOf(setUp)))
        assertEquals(setUp to 2, ofSetUp.found.single().let { it.id to it.tests })
        assertEquals(0, ofSetUp.checkedRanAgain, "tests under a set-up that failed did not run")
    }

    @Test
    fun `a run in which a failure may be missing finds one, and checks nothing`() {
        val savings = of(selected(), full(ran = setOf(b), failed = setOf(b), heard = false))
        assertEquals(1, savings.found.size)
        assertEquals(0, savings.checked)
    }

    @Test
    fun `only safe selections whose record is whole are in a figure`() {
        val savings = of(
            run(RunStatus.Kind.BYPASS, selection = "s1", leftOut = setOf(b), loosened = setOf(c)),
            run(RunStatus.Kind.FILTERED, selection = "s1", leftOut = setOf(b)),
            run(RunStatus.Kind.SAFE_SELECTION, selection = "s1", leftOut = setOf(b), whole = false),
            run(RunStatus.Kind.SAFE_SELECTION, selection = "s1", leftOut = setOf(b), plain = 3),
            full(failed = setOf(b, c)), time = LeftOutTime.of(mapOf(b to 5L, c to 7L)),
        )
        assertTrue(savings.found.isEmpty() && savings.unexplained.isEmpty())
        assertEquals(0, savings.leftOut)
        assertEquals(2, savings.notKnown.size)
        assertEquals(0L, savings.time!!.let { it.notRun + it.notComparable + it.ranAgain }.nanos)
    }

    @Test
    fun `the first failure after a test was left out is told once, with the run that saw it pass meanwhile`() {
        val passed = full("c2")
        val savings = of(selected(), passed, full("c3", failed = setOf(b)), full("c4", failed = setOf(b)))
        val only = savings.unexplained.single()
        assertEquals("c3" to passed, only.foundBy.commit to only.passedIn)

        val bySelection = of(selected(), run(RunStatus.Kind.SAFE_SELECTION, "c2", ran = setOf(b), failed = setOf(b)), full("c3", failed = setOf(b)))
        assertTrue(bySelection.unexplained.isEmpty())
        assertEquals("c2", bySelection.foundSelecting.single().foundBy.commit)
    }

    @Test
    fun `the order of another checkout's runs says nothing`() {
        val selecting = selected()
        val elsewhere = full("c2", failed = setOf(b))
        assertTrue(of(selecting, elsewhere, own = setOf(selecting)).unexplained.isEmpty())
        assertEquals(1, of(selecting, full("c1", failed = setOf(b)), own = setOf(selecting)).found.size)
    }

    @Test
    fun `time that another run spent at the same state is not in the estimate`() {
        val time = LeftOutTime.of(mapOf(b to 5L, c to 7L))
        val savings = of(selected(), full(ran = setOf(a, b)), selected("c2"), selected("c3", clean = false), time = time)
        assertEquals(listOf(7L + 12, 12L, 5L), savings.time!!.let { listOf(it.notRun.nanos, it.notComparable.nanos, it.ranAgain.nanos) })
    }

    @Test
    fun `time that a run at the same commit but another Java spent is told apart`() {
        val time = LeftOutTime.of(mapOf(b to 5L, c to 7L))
        val savings = of(selected(), full(ran = setOf(b), platform = "Linux amd64, Java 17"), time = time)
        assertEquals(7L to 5L, savings.time!!.let { it.notRun.nanos to it.notComparable.nanos })
    }

    @Test
    fun `a failure at one commit hides none at another, and what the complement of a mode's run saw is no run's choice`() {
        val windows = full("c5", failed = setOf(b), platform = "Windows amd64, Java 21")
        val both = of(selected(), full(failed = setOf(b)), selected("c5"), windows, own = emptySet())
        assertEquals(windows, both.unexplained.single().foundBy)

        val complement = run(RunStatus.Kind.COMPLEMENT, "c2", completes = "s2", ran = setOf(b), failed = setOf(b))
        val ofBypass = of(selected(), run(RunStatus.Kind.BYPASS, "c2", selection = "s2", loosened = setOf(b)), complement)
        assertEquals(listOf(complement), ofBypass.unexplained.map { it.foundBy })
    }

    @Test
    fun `each failure stands beside a run it was found against, whatever others left the test out`() {
        val first = selected("c1")
        val second = run(RunStatus.Kind.SAFE_SELECTION, "c2", selection = "s2", leftOut = setOf(b), ran = setOf(a))
        val fullRun = full("c1", failed = setOf(b))
        val complement = run(RunStatus.Kind.COMPLEMENT, "c2", completes = "s2", ran = setOf(b), failed = setOf(b))
        val savings = of(first, fullRun, second, complement)
        assertEquals(setOf(listOf(first) to fullRun, listOf(second) to complement), savings.found.map { it.leftOutBy to it.foundBy }.toSet())
        assertEquals(1, savings.missed)
    }

    @Test
    fun `a pass excuses a failure only at its state, and only where as much was compared`() {
        val complement = run(RunStatus.Kind.COMPLEMENT, completes = "s1", ran = setOf(b), failed = setOf(b))
        assertEquals(1, of(selected(), complement, full()).missed)

        val elsewhere = run(RunStatus.Kind.SAFE_SELECTION, "c2", selection = "s2", leftOut = setOf(b))
        val savings = of(selected(), full(failed = setOf(b)), elsewhere, full("c2", failed = setOf(b)), full("c2"))
        assertEquals(1 to 0, savings.missed to savings.flaky)
        assertEquals(listOf("c1" to false, "c2" to true), savings.found.map { it.foundBy.commit to it.alsoPassed })

        val retried = of(selected(), run(RunStatus.Kind.FULL_RUN, ran = setOf(b), failedOnce = setOf(b)))
        assertEquals(0 to 1, retried.missed to retried.flaky)
    }

    @Test
    fun `a parameterized test counts once, left out or run`() {
        val cases = (1..5).mapTo(HashSet()) { "[engine:junit-jupiter]/[class:dev.P]/[test-template:t]/[test-template-invocation:#$it]" }
        assertEquals(1, of(selected(ran = cases)).ranBeside)
    }

    @Test
    fun `a left-out test's time is its own, else its invocations', and never both`() {
        val template = "[engine:e]/[class:P]/[test-template:t]"
        val feature = "[engine:spock]/[spec:S]/[feature:f]"
        val time = LeftOutTime.of(
            mapOf("$template/[test-template-invocation:#1]" to 2L, "$template/[test-template-invocation:#2]" to 3L, feature to 10L, "$feature/[iteration:0]" to 4L),
        )
        assertEquals(5L, time.of(setOf(template)).nanos)
        assertEquals(10L, time.of(setOf(feature, "$feature/[iteration:0]")).nanos)
        assertEquals(10L, time.of(setOf("[engine:spock]/[spec:S]")).nanos)
        assertEquals(1, time.of(setOf(a)).untimed)
    }

    @Test
    fun `the durations are the map's, a test recorded twice by its longer one`(@TempDir dir: File) {
        assertNull(LeftOutTime.read(dir))
        File(dir, "coverage.tsv").writeText("SUCCESSFUL\t5\tdev.A,dev.B\t$a\nSUCCESSFUL\t9\t\t$a\nNONE\t99\tdev.A\t$b\nSKIPPED\t0\t\t$c\nSUCCESSFUL\t4\tdev.A\t[engine:e]/[class:T]/[method:a\\tb]\n")
        val time = LeftOutTime.read(dir)!!
        assertEquals(9L, time.of(setOf(a)).nanos)
        assertEquals(2, time.of(setOf(b, c)).untimed)
        assertEquals(4L, time.of(setOf("[engine:e]/[class:T]/[method:a\tb]")).nanos)
    }

    private fun markdown(savings: Savings) = SavingsRender.markdown(SavingsRequest(File("maps/yoriwake/test"), File("."), ":test", 30, emptyList()), savings, RunHistory.Read(savings.runs, 0, savings.runs.toSet()), emptyList())

    @Test
    fun `nothing found is said only beside how much was looked at`() {
        assertContains(markdown(of(selected())), "Not known. Of 1 selecting run that left tests out, 0 had some of them run at the same state, by a run none of whose failures can be missing.")
        assertContains(markdown(of(selected(), full(ran = setOf(a, b)))), "None found. Of 1 selecting run that left tests out, 1 had some of them run at the same state, by a run none of whose failures can be missing: 1 of 2.")
        assertContains(markdown(of(full())), "No selecting run is known to have left out a test, so none could be found.")
    }

    @Test
    fun `the time is an estimate and nothing is a percentage, and without durations no time is printed`() {
        val with = markdown(of(selected(), time = LeftOutTime.of(mapOf(b to 90_000_000_000L, c to 60_000_000_000L))))
        assertContains(with, "An estimate: those tests take about **2.5 min** of test time")
        assertFalse('%' in with, with)
        val without = markdown(of(selected()))
        assertContains(without, "How long they take is not known")
        assertFalse("estimate" in without, without)
        assertTrue(with.indexOf("## Failures in tests selection had left out") < with.indexOf("## Tests left out"))
    }

    @Test
    fun `the line of one run is an estimate of test time, and is not there without one`() {
        fun line(tests: Int, time: LeftOutTime.Sum, buildFilter: Boolean = false) = SavingsRender.line(":test", tests, time, buildFilter, "./gradlew :yoriwakeSavingsTest")

        assertEquals(
            "[yoriwake] :test: the 3 tests left out would take about 1.5 s of test time (1 of them has no duration in the map): an estimate from the " +
                "map's durations, added up, and not how much sooner the build ended. yoriwake's own work is not taken off. " +
                "The last 30 days: ./gradlew :yoriwakeSavingsTest",
            line(3, LeftOutTime.Sum(1_500_000_000, 2, 1)),
        )
        assertContains(line(1, LeftOutTime.Sum(1_500_000_000, 1, 0), buildFilter = true)!!, "the test left out would take about 1.5 s of test time: an estimate")
        assertContains(line(1, LeftOutTime.Sum(1_500_000_000, 1, 0), buildFilter = true)!!, "The build's own filter may have dropped some of them anyway.")
        assertContains(line(3, LeftOutTime.Sum(900_000, 1, 2))!!, "would take under 1 ms of test time (2 of them have no duration in the map)")
        assertNull(line(3, LeftOutTime.Sum(0, 0, 3)))
    }

    @Test
    fun `the report's command reaches the test task's own, an included build's and one whose name a shell would split`() {
        assertEquals("./gradlew :yoriwakeSavingsTest", SavingsTask.commandFor(":test"))
        assertEquals("./gradlew :tools:app:yoriwakeSavingsIntegrationTest", SavingsTask.commandFor(":tools:app:integrationTest"))
        assertEquals("./gradlew ':my app:yoriwakeSavingsTest'", SavingsTask.commandFor(":my app:test"))
    }

    @Test
    fun `every failure found is in the Markdown, those of unknown cause up to fifty`() {
        val many = (1..60).mapTo(LinkedHashSet()) { test("T$it") }
        val rows = { text: String -> text.lines().count { it.startsWith("| `dev.T") } }
        assertEquals(60, rows(markdown(of(selected(leftOut = many), full(ran = many, failed = many)))))
        val later = markdown(of(selected(leftOut = many), full("c2", ran = many, failed = many)))
        assertEquals(50, rows(later))
        assertContains(later, "10 more are in the JSON file")
    }

    @Test
    fun `a test is named as the ranking names it, whatever its engine`() {
        val second = "[engine:junit-jupiter]/[class:dev.P]/[test-template:adds(int%5B%5D)]/[test-template-invocation:#2]"
        val text = markdown(of(selected(leftOut = setOf(second)), full(ran = setOf(second), failed = setOf(second))))
        assertContains(text, "| `dev.P.adds(int[]) [#2]` |")
        assertEquals(listOf("0 s", "1.5 s", "100 s", "2 min", "3.3 h"), listOf(0L, 1_500_000_000, 100_000_000_000, 120_000_000_000, 12_000_000_000_000).map(SavingsRender::duration))
    }

    @Test
    fun `two tasks whose names differ in case alone have a file each`() {
        assertEquals("test", SavingsRender.fileOf("test", listOf("test", "it")))
        assertEquals(3, listOf("Test", "test", "it").map { SavingsRender.fileOf(it, listOf("Test", "test", "it")).lowercase() }.toSet().size)
    }

    @Test
    fun `the JSON is one`() {
        val savings = of(selected(), full(failed = setOf(b)), full("c2", failed = setOf(c)), time = LeftOutTime.of(mapOf(b to 5L)))
        val text = SavingsRender.json(SavingsRequest(File("maps/yoriwake/test"), File("."), ":test", 30, emptyList()), savings, RunHistory.Read(savings.runs, 0, savings.runs.toSet()), emptyList())
        val read = Json.parse(text) as Map<*, *>
        assertEquals("ok", read["status"])
        assertEquals(b, ((read["foundAtSameState"] as List<*>).single() as Map<*, *>)["id"])
        assertEquals(1, (read["causeNotKnown"] as List<*>).size)
    }
}
