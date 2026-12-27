package io.github.zeuspizza.yoriwake.gradle.capture

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IsolatedPickTest {

    private fun id(testClass: String, method: String) =
        "[engine:junit-jupiter]/[class:dev.sample.$testClass]/[method:$method()]"

    /**
     * One shared JVM running ATest, BTest, then CTest's two tests, each class touching one class
     * of its own first; CTest's second test covers nothing in scope. A second JVM, isolated, runs
     * DTest alone. ATest and BTest take a second each, CTest two, DTest one.
     */
    private fun map(dir: File, cTestAlone: Boolean = false, cJvmLabel: String = "isolated", cNanos: Long = 1000000000): File {
        val shared = "run/worker-1"
        val alone = "run/worker-2"
        val cJvm = if (cTestAlone) "run/worker-3" else shared
        File(dir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        File(dir, AgentContract.SCOPE_FILE).writeText("dev.sample\n")
        File(dir, AgentContract.COVERAGE_FILE).writeText(
            listOf(
                "SUCCESSFUL\t1000000000\tdev.sample.Alpha\t${id("ATest", "a")}",
                "SUCCESSFUL\t1000000000\tdev.sample.Beta\t${id("BTest", "b")}",
                "SUCCESSFUL\t$cNanos\tdev.sample.Other\t${id("CTest", "c1")}",
                "SUCCESSFUL\t$cNanos\t\t${id("CTest", "c2")}",
                "SUCCESSFUL\t1000000000\tdev.sample.Delta\t${id("DTest", "d")}",
            ).joinToString("\n", postfix = "\n"),
        )
        File(dir, AgentContract.POSITIONS_FILE).writeText(
            listOf(
                "$shared\t1\t${id("ATest", "a")}",
                "$shared\t2\t${id("BTest", "b")}",
                "$cJvm\t3\t${id("CTest", "c1")}",
                "$cJvm\t4\t${id("CTest", "c2")}",
                "$alone\t1\t${id("DTest", "d")}",
            ).joinToString("\n", postfix = "\n"),
        )
        File(dir, AgentContract.FIRST_TOUCH_FILE).writeText(
            listOf(
                "$shared\t1\tdev.sample.Alpha",
                "$shared\t1\torg.junit.Outside",
                "$shared\t2\tdev.sample.Beta",
                "$cJvm\t3\tdev.sample.Other",
                "$alone\t1\tdev.sample.Delta",
            ).joinToString("\n", postfix = "\n"),
        )
        File(dir, AgentContract.JVM_MODE_FILE).writeText(
            listOfNotNull("$shared\tshared", "$alone\tisolated", "$cJvm\t$cJvmLabel".takeIf { cTestAlone })
                .joinToString("\n", postfix = "\n"),
        )
        return dir
    }

    private fun pick(
        ranking: IsolatedPick.Ranking,
        budget: Double,
        forks: Int = 1,
        previous: IsolatedPick.Stamp? = null,
    ) = IsolatedPick.pick(ranking, previous, budget, hostForks = 1, isolatedForks = forks, processors = 8) { true }

    @Test
    fun `a class scores what its shared JVM touched first at or before each of its tests, less its own coverage`(
        @TempDir dir: File,
    ) {
        val ranking = IsolatedPick.rank(map(dir))!!

        // CTest: 3 - 1, then 3 - 0. BTest: 2 - 1. ATest: 1 - 1. DTest ran alone, so it has no score.
        assertEquals(mapOf("dev.sample.ATest" to 0L, "dev.sample.BTest" to 1L, "dev.sample.CTest" to 5L), ranking.scores)
        assertEquals(setOf("dev.sample.DTest"), ranking.isolated)
        assertEquals(2.0, ranking.seconds["dev.sample.CTest"])
    }

    @Test
    fun `a test with several rows adds up its time and covers the classes of each`(@TempDir dir: File) {
        map(dir)
        File(dir, AgentContract.COVERAGE_FILE).appendText("FAILED\t500000000\tdev.sample.Beta,dev.sample.Alpha\t${id("CTest", "c1")}\n\nshort\trow\n")

        val ranking = IsolatedPick.rank(dir)!!

        // CTest: 3 - 3, then 3 - 0.
        assertEquals(3L, ranking.scores["dev.sample.CTest"])
        assertEquals(2.5, ranking.seconds["dev.sample.CTest"])
    }

    @Test
    fun `no map ranks nothing`(@TempDir dir: File) {
        assertNull(IsolatedPick.rank(dir))
    }

    @Test
    fun `the pick stops at the budget`(@TempDir dir: File) {
        val ranking = IsolatedPick.rank(map(dir))!!

        // Shared: 5 s on one JVM, so 2.2x allows 6 s more. CTest costs a JVM start and twice its 2 s; BTest
        // 2 s more, which fits only spread over four JVMs.
        assertEquals(listOf("dev.sample.CTest"), pick(ranking, 2.2).classes.keys.toList())
        assertEquals(listOf("dev.sample.CTest", "dev.sample.BTest"), pick(ranking, 2.2, forks = 4).classes.keys.toList())
        // A class that ranks 0 gains nothing alone, however much the budget allows.
        assertEquals(listOf("dev.sample.CTest", "dev.sample.BTest"), pick(ranking, 10.0).classes.keys.toList())
    }

    /** [map] with its JVMs measured: the shared one took [sharedJvm] s, and CTest's own, when alone, [cJvm] s. */
    private fun measuredMap(dir: File, sharedJvm: Double, cJvm: Double? = null): File {
        map(dir, cTestAlone = cJvm != null)
        File(dir, CoverageDecoder.JVM_SECONDS_FILE).writeText(
            listOfNotNull("run/worker-1\t$sharedJvm", "run/worker-2\t3.0", cJvm?.let { "run/worker-3\t$it" })
                .joinToString("\n", postfix = "\n"),
        )
        return dir
    }

    @Test
    fun `a class costs a shared JVM's measured start and twice its tests, within the budget`(@TempDir dir: File) {
        // The shared JVM took 20 s for 4 s of tests: a 16 s start overhead; the baseline is 20 s.
        val ranking = IsolatedPick.rank(measuredMap(dir, sharedJvm = 20.0))!!
        assertEquals(16.0, ranking.startOverhead)
        assertEquals(20.0, ranking.sharedJvmSeconds)
        assertEquals(mapOf("dev.sample.DTest" to 3.0), ranking.isolatedSeconds)

        for (budget in listOf(1.5, 2.0, 3.0, 5.0)) {
            for (forks in listOf(1, 4)) {
                val pick = pick(ranking, budget, forks)
                val spent = pick.classSeconds.values.sum()
                assertTrue(spent / forks <= (budget - 1) * 20.0, "$budget x, $forks forks: $spent s")
            }
        }
        // CTest costs 16 + 2 x 2 s: over 1.5x's 10 s, within 2x's 20 s.
        assertEquals(emptyMap(), pick(ranking, 1.5).classes)
        assertEquals(mapOf("dev.sample.CTest" to 20.0), pick(ranking, 2.0).classSeconds)
    }

    @Test
    fun `a class the map measured alone costs what its own JVM took`(@TempDir dir: File) {
        val first = pick(IsolatedPick.rank(measuredMap(dir, sharedJvm = 20.0))!!, 2.0)
        val next = IsolatedPick.rank(measuredMap(File(dir, "next").apply { mkdirs() }, sharedJvm = 12.0, cJvm = 30.0))!!

        // Picked from scratch (a stamp that predates the sticky pick): alone it took 30 s, more than
        // the 20 s the budget allows over the 20 s it was picked against, so BTest, next by score, is
        // taken in its place.
        val older = first.copy(candidateClasses = null)
        assertEquals(mapOf("dev.sample.BTest" to 1L), pick(next, 2.0, previous = older).classes)
        assertEquals(mapOf("dev.sample.CTest" to 5L), pick(next, 2.6, previous = older).classes)
    }

    private fun ranking(vararg seconds: Double, isolatedSeconds: Map<String, Double> = emptyMap()) = IsolatedPick.Ranking(
        scores = seconds.indices.associate { "dev.sample.T$it" to (if (it < seconds.size - 1) 100L - it else 0L) },
        isolated = isolatedSeconds.keys,
        seconds = seconds.indices.associate { "dev.sample.T$it" to seconds[it] },
        isolatedSeconds = isolatedSeconds,
        startOverhead = 1.0,
        sharedJvmSeconds = 10.0,
    )

    @Test
    fun `fewer classes than JVMs are predicted at the slowest of them`() {
        // Estimated at 3, 5 and 7 seconds; the fourth class scores 0 and stays shared.
        val pick = pick(ranking(1.0, 2.0, 3.0, 1.0), 10.0, forks = 4)
        assertEquals(3, pick.classes.size)
        assertEquals(7.0, pick.predictedExtra)
    }

    /**
     * Budgeted recordings in a row, on 4 JVMs, of 40 classes with 0.4 s of tests each, whose own JVMs
     * report 2 s and each take 5 s of an isolated JVM's wall time. The shared recording takes 20 s,
     * 4 s of it outside its JVMs; a class recorded alone takes its tests out of it. Returns each
     * pick's size and its recording's wall time.
     */
    private fun stickyRecordings(count: Int = 5): List<Pair<Int, Double>> {
        val names = (0 until 40).map { "dev.sample.T${it.toString().padStart(2, '0')}" }
        var previous: IsolatedPick.Stamp? = null
        var wall = IsolatedPick.Wall(sharedSeconds = 20.0)
        return (1..count).map {
            val alone = previous?.classes?.keys.orEmpty()
            val ranking = IsolatedPick.Ranking(
                scores = names.filter { it !in alone }.associateWith { 100L - names.indexOf(it) },
                isolated = alone,
                seconds = names.associateWith { 0.4 },
                isolatedSeconds = alone.associateWith { 2.0 },
                startOverhead = 1.0,
                sharedJvmSeconds = 16.0,
            )
            val pick = IsolatedPick.pick(ranking, previous, 2.0, hostForks = 1, isolatedForks = 4, processors = 8, wall = wall) { true }
            val isolatedWall = 5.0 * Math.ceil(pick.classes.size / 4.0)
            val took = 20.0 - 0.4 * pick.classes.size + isolatedWall
            previous = if (pick.classes.isEmpty()) pick else IsolatedPick.measured(pick, isolatedWall, 4)
            wall = if (pick.classes.isEmpty()) wall else wall.copy(budgetedSeconds = took, predictedExtra = pick.predictedExtra, isolatedWallSeconds = isolatedWall)
            pick.classes.size to took
        }
    }

    @Test
    fun `after a first recording over the budget, the pick settles within it and stays`() {
        val runs = stickyRecordings(6)
        assertTrue(runs.first().second > 40.0, "the first recording is expected over the budget: $runs")
        runs.drop(1).forEach { (_, took) -> assertTrue(took <= 40.0 + 1e-9, "over budget: $runs") }
        // It may still grow within the budget, never shrink, and ends where it was.
        runs.drop(1).zipWithNext().forEach { (a, b) -> assertTrue(b.first >= a.first, "drops: $runs") }
        runs.takeLast(3).zipWithNext().forEach { (a, b) -> assertEquals(a.first, b.first, "moves: $runs") }
        assertTrue(runs.last().first > 0, "picks nothing: $runs")
    }

    /**
     * Three picked classes of a 10 s shared recording under 2x, D left shared, after a recording that
     * took [took], [isolatedWall] of it in the isolated task.
     */
    private fun after(took: Double, slot: Double? = null, candidates: Int = 4, isolatedWall: Double = 12.0, forks: Int = 4): IsolatedPick.Stamp {
        val previous = IsolatedPick.Stamp(
            budget = 2.0, startSeconds = 1.0, pickedSeconds = 3.0,
            classes = mapOf("dev.sample.A" to 100L, "dev.sample.B" to 100L, "dev.sample.C" to 50L),
            sharedSeconds = 10.0, overheadSeconds = 0.0, isolatedWallSeconds = isolatedWall, slotSeconds = slot, candidateClasses = candidates,
        )
        val ranking = IsolatedPick.Ranking(
            scores = mapOf("dev.sample.D" to 10L, "dev.sample.E" to 5L),
            isolated = previous.classes.keys,
            seconds = (previous.classes.keys + listOf("dev.sample.D", "dev.sample.E")).associateWith { 1.0 },
            isolatedSeconds = mapOf("dev.sample.A" to 1.0, "dev.sample.B" to 4.0, "dev.sample.C" to 1.0),
            startOverhead = 1.0,
            sharedJvmSeconds = 10.0,
        )
        val wall = IsolatedPick.Wall(sharedSeconds = 10.0, budgetedSeconds = took, isolatedWallSeconds = isolatedWall)
        return IsolatedPick.pick(ranking, previous, 2.0, 1, forks, 8, wall) { true }
    }

    @Test
    fun `over the budget, the classes that free the fewest changes per second go first`() {
        // On one isolated JVM, B frees as many changes as A but took four times as long: it goes
        // first, then C, which frees half A's in as long. Then 21.9 s is predicted 17.9 s, within the
        // 20 s budget less its headroom.
        assertEquals(setOf("dev.sample.A"), after(took = 21.9, isolatedWall = 6.0, forks = 1).classes.keys)
    }

    @Test
    fun `within the budget, the pick stays as it was`() {
        assertEquals(setOf("dev.sample.A", "dev.sample.B", "dev.sample.C"), after(took = 19.0, slot = 2.0).classes.keys)
    }

    @Test
    fun `well within the budget, a class is added by score`() {
        assertEquals(setOf("dev.sample.A", "dev.sample.B", "dev.sample.C", "dev.sample.D"), after(took = 15.0, slot = 2.0, candidates = 5).classes.keys)
    }

    @Test
    fun `a pick whose isolated run was never measured is picked from scratch`() {
        val previous = after(took = 19.0, slot = 2.0)
        val unmeasured = previous.copy(isolatedWallSeconds = null, candidateClasses = 5, beyondSeconds = null)
        val ranking = IsolatedPick.Ranking(
            scores = mapOf("dev.sample.D" to 10L, "dev.sample.E" to 5L),
            isolated = unmeasured.classes.keys,
            seconds = (unmeasured.classes.keys + listOf("dev.sample.D", "dev.sample.E")).associateWith { 1.0 },
            startOverhead = 1.0,
            sharedJvmSeconds = 10.0,
        )
        // From scratch at 1 to 4 s a class, four fit the 10 s allowance; kept as it was, three would stay.
        assertEquals(4, IsolatedPick.pick(ranking, unmeasured, 2.0, 1, 4, 8, IsolatedPick.Wall(sharedSeconds = 10.0)) { true }.classes.size)
    }

    @Test
    fun `a task whose classes changed by more than a quarter is picked from scratch`() {
        val scratch = after(took = 19.0, slot = 2.0, candidates = 40)
        assertEquals(5, scratch.candidateClasses)
    }

    @Test
    fun `a pick of nothing is stamped, and the next recording starts from it`(@TempDir dir: File) {
        val empty = IsolatedPick.Stamp(budget = 2.0, startSeconds = 1.0, pickedSeconds = 0.0, classes = emptyMap(), sharedSeconds = 10.0, slotSeconds = 8.0, candidateClasses = 4)
        IsolatedPick.commit(dir, empty)
        val stamped = IsolatedPick.Stamp.read(File(dir, IsolatedPick.STAMP_FILE))!!
        assertEquals(empty, stamped)

        // A shared recording at half the budget adds one class at 8 s over 4 JVMs, where a pick from
        // scratch would take three, one a JVM.
        val ranking = ranking(0.0, 0.0, 0.0, 0.0)
        val next = IsolatedPick.pick(ranking, stamped, 2.0, 1, 4, 8, IsolatedPick.Wall(sharedSeconds = 10.0)) { true }
        assertEquals(1, next.classes.size)
    }

    @Test
    fun `a recording's wall time is recorded as the shared reference or as the budgeted one`(@TempDir dir: File) {
        IsolatedPick.recordWall(dir, null, 20.0)
        assertEquals(IsolatedPick.Wall(sharedSeconds = 20.0), IsolatedPick.Wall.read(dir))

        val pick = IsolatedPick.Stamp(2.0, 1.0, 1.0, mapOf("dev.sample.A" to 1L), predictedExtra = 3.0, isolatedWallSeconds = 9.0)
        IsolatedPick.recordWall(dir, pick, 18.0)
        assertEquals(IsolatedPick.Wall(20.0, 27.0, 3.0, 9.0), IsolatedPick.Wall.read(dir))
    }

    @Test
    fun `the wall time of a recording whose test task ran the pick itself holds the picked classes' already`(@TempDir dir: File) {
        val pick = IsolatedPick.Stamp(2.0, 1.0, 1.0, mapOf("dev.sample.A" to 1L), predictedExtra = 3.0, inTestTask = true)
        val stamp = IsolatedPick.Stamp.read(File(dir, "stamp").apply { writeText(IsolatedPick.measured(pick, 9.0, 1).encode()) })!!
        IsolatedPick.recordWall(dir, null, 20.0)

        IsolatedPick.recordWall(dir, stamp, 27.0)

        assertEquals(IsolatedPick.Wall(20.0, 27.0, 3.0, 9.0), IsolatedPick.Wall.read(dir))
    }

    @Test
    fun `the pick leaves the test task a class to run`() {
        val ranking = IsolatedPick.Ranking(mapOf("dev.sample.X" to 2L, "dev.sample.Y" to 1L), emptySet(), mapOf("dev.sample.X" to 1.0, "dev.sample.Y" to 1.0))

        assertEquals(listOf("dev.sample.X"), pick(ranking, 100.0).classes.keys.toList())
    }

    @Test
    fun `a class the test task no longer runs is not picked`(@TempDir dir: File) {
        val ranking = IsolatedPick.rank(map(dir))!!

        val pick = IsolatedPick.pick(ranking, null, 2.2, hostForks = 1, isolatedForks = 1, processors = 8) { it != "dev.sample.CTest" }

        assertEquals(listOf("dev.sample.BTest"), pick.classes.keys.toList())
    }

    @Test
    fun `a test id names its outermost class, a JUnit 4 runner's included`() {
        assertEquals("dev.sample.ATest", IsolatedPick.classOf("[engine:junit-vintage]/[runner:dev.sample.ATest]/[test:a(dev.sample.ATest)]"))
        assertEquals("dev.sample.ATest", IsolatedPick.classOf("[engine:junit-jupiter]/[class:dev.sample.ATest]/[nested-class:Inner]/[method:a()]"))
        assertEquals("dev.sample.ATest", IsolatedPick.classOf("[engine:junit-vintage]/[runner:dev.sample.ATest\$Inner]/[test:a]"))
        assertNull(IsolatedPick.classOf("[yoriwake:unattributed]"))
    }

    @Test
    fun `the measured start cost counts no more JVMs than there were classes`() {
        val stamp = IsolatedPick.Stamp(2.0, 1.0, pickedSeconds = 4.0, classes = mapOf("dev.sample.A" to 3L, "dev.sample.B" to 1L))

        // Two classes on 16 forks ran on two JVMs: 5 s each, less their 4 s, over two classes.
        assertEquals(3.0, IsolatedPick.measured(stamp, wallSeconds = 5.0, forks = 16).measuredStartSeconds)
    }

    @Test
    fun `the isolated JVMs write JaCoCo's data to a file of their own`() {
        val given = listOf(
            "-Dx=,destfile=a/b", "-javaagent:/x/agent.jar", "-javaagent:/x/jacocoagent.jar=destfile=build/jacoco/test.exec,append=true",
            "-javaagent:C:\\x\\jacocoagent.jar=append=true,destfile=C:\\b\\test.exec",
            "-javaagent:/x/jacocoagent.jar=destfile=/a,b/jacoco.exec,append=true", "-javaagent:/x/jacocoagent.jar=output=tcpserver,port=6300",
        )
        val expected = listOf(
            "-Dx=,destfile=a/b", "-javaagent:/x/agent.jar", "-javaagent:/x/jacocoagent.jar=destfile=build/jacoco/alone.exec,append=true",
            "-javaagent:C:\\x\\jacocoagent.jar=append=true,destfile=C:\\b\\alone.exec",
            "-javaagent:/x/jacocoagent.jar=destfile=/a,b/alone.exec,append=true", "-javaagent:/x/jacocoagent.jar=output=tcpserver,port=6300",
        )
        assertEquals(expected, IsolatedPick.ownCoverageFile(given, "alone"))
    }

    @Test
    fun `the isolated JVMs start without a debugger agent`() {
        assertEquals(
            listOf("-Xmx1g", "-javaagent:a.jar"),
            IsolatedPick.withoutDebugger(listOf("-Xmx1g", "-agentlib:jdwp=transport=dt_socket,server=y,address=5005", "-Xrunjdwp:x", "-javaagent:a.jar")),
        )
    }

    @Test
    fun `a budget of 1x picks nothing`(@TempDir dir: File) {
        assertEquals(emptyMap(), pick(IsolatedPick.rank(map(dir))!!, 1.0).classes)
    }

    @Test
    fun `a class the previous map recorded alone keeps the score it was picked with`(@TempDir dir: File) {
        val first = pick(IsolatedPick.rank(map(dir))!!, 2.2)
        val stamped = File(dir, "stamp").apply { writeText(IsolatedPick.measured(first, wallSeconds = 3.5, forks = 4).encode()) }
        val again = IsolatedPick.Stamp.read(stamped)!!
        assertEquals(1.5, again.measuredStartSeconds)

        val ranking = IsolatedPick.rank(map(File(dir, "next").apply { mkdirs() }, cTestAlone = true))!!
        val second = pick(ranking, 2.2, previous = again)

        assertEquals(mapOf("dev.sample.CTest" to 5L), second.classes)
        // The measured start cost is kept for the record, not fed back into the next pick.
        assertEquals(IsolatedPick.DEFAULT_START_SECONDS, second.startSeconds)
    }

    @Test
    fun `a class that ran alone in a JVM labelled shared keeps the score it was picked with`(@TempDir dir: File) {
        val first = pick(IsolatedPick.rank(map(dir))!!, 2.2)

        // A parameterized class's test ids name no class, so the decoder labels its own JVM shared.
        val ranking = IsolatedPick.rank(map(File(dir, "next").apply { mkdirs() }, cTestAlone = true, cJvmLabel = "shared"))!!
        val second = pick(ranking, 2.2, previous = first)

        assertEquals(mapOf("dev.sample.CTest" to 5L), second.classes)
    }

    @Test
    fun `a class recorded alone, slower than it ran shared, costs what it did when picked`(@TempDir dir: File) {
        val first = pick(IsolatedPick.rank(map(dir))!!, 2.2)
        val stamped = IsolatedPick.Stamp.read(File(dir, "stamp").apply { writeText(first.encode()) })!!

        // Alone and cold, CTest's tests took three times as long.
        val ranking = IsolatedPick.rank(map(File(dir, "next").apply { mkdirs() }, cTestAlone = true, cNanos = 3000000000))!!
        val second = pick(ranking, 2.2, previous = stamped)

        assertEquals(first.classes, second.classes)
        assertEquals(first.sharedSeconds, second.sharedSeconds)
        assertEquals(first.classSeconds, second.classSeconds)
    }

    /**
     * The pick after a budgeted recording of 2x a [shared] s shared one, on one host fork and 4
     * isolated JVMs: the classes it picked ran alone ([own], each its own JVM's seconds, [cold] its
     * tests' seconds there, [warm] as a shared JVM had recorded them), the test task took [testTask]
     * s and the isolated task [isolatedWall] s. [candidates] ran shared, each with its score and
     * test seconds; a class scoring 0 stays shared too.
     */
    private fun afterBudgeted(
        own: Map<String, Double>,
        scores: Map<String, Long>,
        warm: Map<String, Double>,
        cold: Map<String, Double>,
        shared: Double,
        testTask: Double,
        isolatedWall: Double,
        candidates: Map<String, Pair<Long, Double>> = emptyMap(),
        coldSeconds: Double? = null,
        warmTotalSeconds: Double? = null,
        idle: List<Double> = emptyList(),
        fromScratch: Boolean = false,
        budget: Double = 2.0,
    ): IsolatedPick.Stamp {
        val previous = IsolatedPick.Stamp(
            fromScratch = fromScratch,
            budget = budget, startSeconds = 1.0, pickedSeconds = cold.values.sum(), classes = scores,
            sharedSeconds = shared, overheadSeconds = 0.0, isolatedWallSeconds = isolatedWall,
            slotSeconds = isolatedWall * minOf(4, own.size) / own.size, candidateClasses = own.size + candidates.size + 1,
            warmSeconds = warm, coldSeconds = coldSeconds, warmTotalSeconds = warmTotalSeconds,
        )
        val ranking = IsolatedPick.Ranking(
            scores = candidates.mapValues { it.value.first } + ("dev.sample.Z" to 0L),
            isolated = own.keys,
            seconds = cold + candidates.mapValues { it.value.second } + ("dev.sample.Z" to 1.0),
            isolatedSeconds = own,
            startOverhead = 1.0,
            sharedJvmSeconds = shared,
            idleJvmSeconds = idle,
        )
        val wall = IsolatedPick.Wall(sharedSeconds = shared, budgetedSeconds = testTask + isolatedWall, isolatedWallSeconds = isolatedWall)
        return IsolatedPick.pick(ranking, previous, budget, hostForks = 1, isolatedForks = 4, processors = 8, wall = wall) { true }
    }

    private fun names(count: Int) = (0 until count).map { "dev.sample.T${it.toString().padStart(2, '0')}" }

    @Test
    fun `after a first recording far over the budget, the drop keeps the classes that fit`() {
        // 54 classes, each 3.6 s in its own JVM for 0.26 s of tests in a shared one, took 198 s on 4
        // JVMs: about 14.7 s a class. The recording took 4.4 times the 52 s shared one.
        val picked = names(54)
        val pick = afterBudgeted(
            own = picked.associateWith { 3.6 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.26 },
            cold = picked.associateWith { 2.7 }, shared = 52.1, testTask = 32.7, isolatedWall = 198.2,
        )
        assertTrue(pick.classes.isNotEmpty() && pick.classes.size < 54, "${pick.classes.size} classes kept")
        assertTrue(52.1 + pick.predictedExtra!! <= 2 * 52.1 * 0.9, "predicted ${pick.predictedExtra}")
    }

    @Test
    fun `a drop takes the JVMs that ran no test to shrink with the pick`() {
        // 40 classes of 6 s each, then a retry's round that started 40 more JVMs of 5 s for one failed
        // test: 110 s on 4 JVMs, over a budget of 120 s with the test task's 35. Were the round's 50 s
        // to come back whatever is kept, nothing would fit.
        val picked = names(40)
        val pick = afterBudgeted(
            own = picked.associateWith { 6.0 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.75 },
            cold = picked.associateWith { 5.0 }, shared = 60.0, testTask = 35.0, isolatedWall = 110.0,
            idle = picked.map { 5.0 },
        )
        // 20 kept: 35 s, 15 s of tests back in the test task, and 20 x (6 + 5) s on 4 JVMs.
        assertEquals(20, pick.classes.size)
        assertEquals(35.0 + 20 * 0.75 + 55.0, 60.0 + pick.predictedExtra!!, 1e-6)
    }

    @Test
    fun `the recording after a pick from scratch settles it, a later one within the budget keeps it`() {
        // 20 classes of 8 s on 4 JVMs, 40 s, beside the test task's 57: 97 s under a budget of 100 s.
        val picked = names(20)
        val pick = { fromScratch: Boolean ->
            afterBudgeted(
                own = picked.associateWith { 8.0 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.0 },
                cold = picked.associateWith { 7.0 }, shared = 50.0, testTask = 57.0, isolatedWall = 40.0, fromScratch = fromScratch,
            ).classes.size
        }
        assertEquals(16, pick(true))
        assertEquals(20, pick(false))
    }

    @Test
    fun `a budget little over 1x keeps the classes that fit half of it`() {
        // 100 s shared under 1.1x, 112 s taken: ten classes of 4 s on 4 JVMs beside 100 s. A tenth under
        // 110 s would be 99 s, less than any pick or none can take; 105 s keeps four.
        val picked = names(10)
        val pick = afterBudgeted(
            own = picked.associateWith { 4.0 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.0 },
            cold = picked.associateWith { 3.0 }, shared = 100.0, testTask = 100.0, isolatedWall = 12.0, budget = 1.1,
        )
        assertEquals(4, pick.classes.size)
    }

    @Test
    fun `a drop leaves room for two recordings of one pick to differ`() {
        // 20 classes of 10 s on 4 JVMs: 50 s beside the test task's 52, over the 100 s budget. 16 kept
        // are predicted 92 s, which a recording 9% slower than the last would take over it.
        val picked = names(20)
        val pick = afterBudgeted(
            own = picked.associateWith { 10.0 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.0 },
            cold = picked.associateWith { 9.0 }, shared = 50.0, testTask = 52.0, isolatedWall = 50.0,
        )
        assertEquals(12, pick.classes.size)
    }

    @Test
    fun `a drop ends predicted within the budget, its classes' tests back in the test task at their shared seconds`() {
        // Each class's tests took 8 s alone, 0.5 s shared: the test task gets 0.5 s back for each
        // class dropped, not the 4 s half of what they took alone would give.
        val picked = names(10)
        val pick = afterBudgeted(
            own = picked.associateWith { 2.0 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.5 },
            cold = picked.associateWith { 8.0 }, shared = 20.0, testTask = 26.0, isolatedWall = 20.0,
        )
        assertEquals(4, pick.classes.size)
        assertTrue(20.0 + pick.predictedExtra!! <= 36.0, "predicted ${pick.predictedExtra}")
    }

    @Test
    fun `from an older stamp, a drop takes back half what the dropped classes' tests took alone`() {
        val picked = names(10)
        val pick = afterBudgeted(
            own = picked.associateWith { 2.0 }, scores = picked.associateWith { 10L }, warm = emptyMap(),
            cold = picked.associateWith { 1.0 }, shared = 20.0, testTask = 26.0, isolatedWall = 20.0,
        )
        assertEquals(4, pick.classes.size)
    }

    @Test
    fun `a test task over the budget on its own does not empty the pick`() {
        // The test task alone took the whole 2x: no drop shortens the recording, so none is made.
        val picked = names(4)
        val pick = afterBudgeted(
            own = picked.associateWith { 2.0 }, scores = picked.associateWith { 10L }, warm = picked.associateWith { 0.5 },
            cold = picked.associateWith { 1.0 }, shared = 20.0, testTask = 40.0, isolatedWall = 3.0,
        )
        assertEquals(picked.toSet(), pick.classes.keys)
    }

    @Test
    fun `a drop predicts the classes it keeps by the slowest isolated JVM, not by their shares of its time`() {
        // One class took the isolated task's whole 12 s; three more took 2 s beside it. Dropping the
        // three shortens nothing; dropping the long one leaves 2 s.
        val short = listOf("dev.sample.S1", "dev.sample.S2", "dev.sample.S3")
        val all = short + "dev.sample.L"
        val pick = afterBudgeted(
            own = short.associateWith { 2.0 } + ("dev.sample.L" to 12.0),
            scores = short.associateWith { 5L } + ("dev.sample.L" to 100L),
            warm = all.associateWith { 0.2 }, cold = all.associateWith { 0.4 },
            shared = 10.0, testTask = 9.5, isolatedWall = 12.0,
        )
        assertEquals(short.toSet(), pick.classes.keys)
    }

    @Test
    fun `an added class is charged its own tests, at how much slower tests ran alone, not the last class's share`() {
        // K took 11 s alone for 2.5 s of tests shared: 4 times as slow, after a 1 s start. C has 20 s
        // of tests: about 81 s alone, far over what the budget leaves.
        val pick = afterBudgeted(
            own = mapOf("dev.sample.K" to 11.0), scores = mapOf("dev.sample.K" to 100L), warm = mapOf("dev.sample.K" to 2.5),
            cold = mapOf("dev.sample.K" to 10.0), shared = 30.8, testTask = 28.3, isolatedWall = 11.5,
            candidates = mapOf("dev.sample.C" to (50L to 20.0)),
        )
        assertEquals(setOf("dev.sample.K"), pick.classes.keys)
    }

    @Test
    fun `how much slower tests run alone is measured over every class recorded alone under the budget`() {
        // A 54-class pick measured 540 s alone for 54 s shared; the two classes kept since took 2.6 s
        // alone (beyond a 1 s start) for 0.08 s shared. Together, 10 times as slow, not 32: C, with 1 s
        // of tests, costs about 11 s and fits.
        val kept = listOf("dev.sample.A", "dev.sample.B")
        val pick = afterBudgeted(
            own = kept.associateWith { 3.6 }, scores = kept.associateWith { 10L }, warm = kept.associateWith { 0.08 },
            cold = kept.associateWith { 2.6 }, shared = 20.0, testTask = 19.84, isolatedWall = 3.7,
            candidates = mapOf("dev.sample.C" to (50L to 1.0)), coldSeconds = 540.0, warmTotalSeconds = 54.0,
        )
        assertEquals(setOf("dev.sample.A", "dev.sample.B", "dev.sample.C"), pick.classes.keys)
        assertEquals(545.2, pick.coldSeconds!!, 1e-9)
        assertEquals(54.16, pick.warmTotalSeconds!!, 1e-9)
    }

    @Test
    fun `an empty pick adds a class only if it fits with the test task's time outside its JVMs`() {
        // The shared recording took 13.5 s, 4.5 s of it outside its JVMs. A class with 8 s of tests
        // costs 1 + 2 x 8 s alone, 8 s back in the test task, and 4.5 s for its task: 27 s in all,
        // over 2x less the headroom. One with 4 s of tests fits.
        val empty = IsolatedPick.Stamp(budget = 2.0, startSeconds = 1.0, pickedSeconds = 0.0, classes = emptyMap(), sharedSeconds = 13.5, candidateClasses = 2)
        val wall = IsolatedPick.Wall(sharedSeconds = 13.5)
        val ranking = { seconds: Double ->
            IsolatedPick.Ranking(
                scores = mapOf("dev.sample.C" to 50L, "dev.sample.Z" to 0L), isolated = emptySet(),
                seconds = mapOf("dev.sample.C" to seconds, "dev.sample.Z" to 1.0), startOverhead = 1.0, sharedJvmSeconds = 9.0,
            )
        }
        assertEquals(emptyMap(), IsolatedPick.pick(ranking(8.0), empty, 2.0, 1, 4, 8, wall) { true }.classes)
        assertEquals(setOf("dev.sample.C"), IsolatedPick.pick(ranking(4.0), empty, 2.0, 1, 4, 8, wall) { true }.classes.keys)
    }

    @Test
    fun `from scratch, a class that does not fit leaves room for the cheaper ones after it`() {
        // T0 costs 1 + 2 x 10 s, over the 10 s 2x allows; T1 costs 3 s.
        assertEquals(listOf("dev.sample.T1"), pick(ranking(10.0, 1.0, 1.0), 2.0).classes.keys.toList())
    }

    @Test
    fun `a stamp keeps each class's shared seconds and the cold sums, and one without them still reads`(@TempDir dir: File) {
        val stamp = IsolatedPick.Stamp(
            2.0, 1.0, 3.0, mapOf("dev.sample.A" to 3L, "dev.sample.B" to 1L), classSeconds = mapOf("dev.sample.A" to 4.0, "dev.sample.B" to 5.0),
            warmSeconds = mapOf("dev.sample.A" to 0.5), coldSeconds = 30.0, warmTotalSeconds = 3.0, beyondSeconds = 1.5,
        )
        val file = File(dir, "stamp").apply { writeText(stamp.encode()) }
        assertEquals(stamp, IsolatedPick.Stamp.read(file))

        file.writeText("budget\t2.0\nstart-seconds\t1.0\npicked-seconds\t1.0\nclass\t5\tdev.sample.A\t3.0\n")
        val older = IsolatedPick.Stamp.read(file)!!
        assertEquals(mapOf("dev.sample.A" to 3.0), older.classSeconds)
        assertEquals(emptyMap(), older.warmSeconds)
        assertNull(older.coldSeconds)
        assertNull(older.version)
    }

    @Test
    fun `a class's nested test classes are kept, and scanned by name only`(@TempDir dir: File) {
        File(dir, AgentContract.MAP_SCHEMA_VERSION_FILE).writeText("${AgentContract.MAP_SCHEMA_VERSION}\n")
        File(dir, AgentContract.COVERAGE_FILE).writeText(
            listOf(
                "SUCCESSFUL\t1000\t\t${id("Foo", "a")}",
                "SUCCESSFUL\t1000\t\t${id("Foo\$Inner", "b")}",
                // A non-static nested class runs from its outer class: its tests are the outer class's.
                "SUCCESSFUL\t1000\t\t[engine:junit-jupiter]/[class:dev.sample.Foo]/[nested-class:Deep]/[method:c()]",
                // JUnit 4: a static nested class run by itself, and an Enclosed member run by its outer class's runner.
                "SUCCESSFUL\t1000\t\t[engine:junit-vintage]/[runner:dev.sample.Foo\$Static]/[test:d(dev.sample.Foo\$Static)]",
                "SUCCESSFUL\t1000\t\t[engine:junit-vintage]/[runner:dev.sample.Bar]/[runner:dev.sample.Bar\$A]/[test:e(dev.sample.Bar\$A)]",
            ).joinToString("\n", postfix = "\n"),
        )
        val ranking = IsolatedPick.rank(dir)!!
        assertEquals(mapOf("dev.sample.Foo" to setOf("dev.sample.Foo\$Inner", "dev.sample.Foo\$Static")), ranking.nested)

        assertEquals(
            listOf("dev/sample/Foo.class", "dev/sample/Foo\$Inner.class"),
            IsolatedPick.scanPatterns("dev.sample.Foo", setOf("dev.sample.Foo\$Inner", "dev.sample.Foobar\$Inner")),
        )
        val pick = IsolatedPick.pick(
            IsolatedPick.Ranking(mapOf("dev.sample.Foo" to 5L, "dev.sample.Z" to 0L), emptySet(), mapOf("dev.sample.Foo" to 1.0), nested = ranking.nested),
            null, 10.0, 1, 1, 8,
        ) { true }
        assertEquals(setOf("dev.sample.Foo\$Inner", "dev.sample.Foo\$Static"), pick.nested)
        assertEquals(pick, IsolatedPick.Stamp.read(File(dir, "stamp").apply { writeText(pick.encode()) }))
    }

    @Test
    fun `a class measured alone and dropped is charged what it took alone`() {
        // Alone it took 17 s, of which the model would charge 1 + 2 x 1 s; the shared recording took
        // 10 s, so 2x leaves room for 3 s more, not 17.
        val empty = IsolatedPick.Stamp(
            budget = 2.0, startSeconds = 1.0, pickedSeconds = 0.0, classes = emptyMap(), sharedSeconds = 10.0, candidateClasses = 2,
            beyondSeconds = 0.0, measuredSeconds = mapOf("dev.sample.G" to 17.0),
        )
        val ranking = IsolatedPick.Ranking(
            scores = mapOf("dev.sample.G" to 50L, "dev.sample.Z" to 0L), isolated = emptySet(),
            seconds = mapOf("dev.sample.G" to 1.0, "dev.sample.Z" to 1.0), startOverhead = 1.0, sharedJvmSeconds = 10.0,
        )
        val next = IsolatedPick.pick(ranking, empty, 2.0, 1, 4, 8, IsolatedPick.Wall(sharedSeconds = 10.0)) { true }
        assertEquals(emptyMap(), next.classes)
        assertEquals(mapOf("dev.sample.G" to 17.0), next.measuredSeconds)
        assertEquals(setOf("dev.sample.G"), IsolatedPick.pick(ranking, empty.copy(measuredSeconds = emptyMap()), 2.0, 1, 4, 8, IsolatedPick.Wall(sharedSeconds = 10.0)) { true }.classes.keys)
    }

    @Test
    fun `a stamp from before one JVM per test class is picked from scratch`(@TempDir dir: File) {
        // An empty pick whose overshoot left 8.7 s per JVM, over the 6.1 s the budget allows.
        val file = File(dir, "stamp").apply {
            writeText("budget\t2.0\nstart-seconds\t1.0\npicked-seconds\t0.0\nshared-seconds\t6.1\ncandidate-classes\t3\nbeyond-seconds\t8.7\n")
        }
        val older = IsolatedPick.Stamp.read(file)!!
        val ranking = IsolatedPick.Ranking(
            scores = mapOf("dev.sample.A" to 10L, "dev.sample.B" to 5L, "dev.sample.Z" to 0L), isolated = emptySet(),
            seconds = mapOf("dev.sample.A" to 0.5, "dev.sample.B" to 0.5, "dev.sample.Z" to 0.5), startOverhead = 1.0, sharedJvmSeconds = 6.1,
        )
        val wall = IsolatedPick.Wall(sharedSeconds = 6.1)
        val pick = IsolatedPick.pick(ranking, older, 2.0, 1, 4, 8, wall) { true }
        assertEquals(setOf("dev.sample.A", "dev.sample.B"), pick.classes.keys)
        assertNull(pick.beyondSeconds)
        assertEquals(IsolatedPick.STAMP_VERSION, pick.version)
        // The same stamp in today's format keeps its charge, and the pick stays empty.
        assertEquals(emptyMap(), IsolatedPick.pick(ranking, older.copy(version = IsolatedPick.STAMP_VERSION), 2.0, 1, 4, 8, wall) { true }.classes)
    }

    @Test
    fun `a class an older stamp picked keeps its score, not the time its class files took alone`() {
        // A ran alone under the older scan: 17 s over its class files' JVMs, and no shared JVM left to score it.
        val older = IsolatedPick.Stamp(
            budget = 2.0, startSeconds = 1.0, pickedSeconds = 0.5, classes = mapOf("dev.sample.A" to 99L), sharedSeconds = 6.1,
            isolatedWallSeconds = 17.0, candidateClasses = 3, version = null,
        )
        val ranking = IsolatedPick.Ranking(
            scores = mapOf("dev.sample.B" to 5L, "dev.sample.Z" to 0L), isolated = setOf("dev.sample.A"),
            seconds = mapOf("dev.sample.A" to 0.5, "dev.sample.B" to 0.5, "dev.sample.Z" to 0.5),
            isolatedSeconds = mapOf("dev.sample.A" to 17.0), startOverhead = 1.0, sharedJvmSeconds = 6.1,
        )
        val pick = IsolatedPick.pick(ranking, older, 2.0, 1, 4, 8, IsolatedPick.Wall(sharedSeconds = 6.1)) { true }
        assertEquals(listOf("dev.sample.A", "dev.sample.B"), pick.classes.keys.toList())
        assertEquals(99L, pick.classes["dev.sample.A"])
        assertEquals(2.0, pick.classSeconds["dev.sample.A"])
        assertEquals(emptyMap(), pick.measuredSeconds)
    }

    @Test
    fun `a map an older stamp's picks are missing from does not charge their time as overhead`() {
        // 600 s of shared JVMs and 20 s outside them; the four picked classes took 240 s of it.
        val picked = (1..4).associate { "dev.sample.P$it" to 100L - it }
        val older = IsolatedPick.Stamp(
            budget = 1.5, startSeconds = 1.0, pickedSeconds = 240.0, classes = picked, sharedSeconds = 620.0,
            overheadSeconds = 20.0, isolatedWallSeconds = 130.0, candidateClasses = 10,
            warmSeconds = picked.mapValues { 60.0 }, version = null,
        )
        val rest = (1..6).map { "dev.sample.R$it" }
        val ranking = IsolatedPick.Ranking(
            scores = rest.associateWith { 1L }, isolated = picked.keys,
            seconds = picked.mapValues { 120.0 } + rest.associateWith { 60.0 }, startOverhead = 1.0, sharedJvmSeconds = 360.0,
        )
        val pick = IsolatedPick.pick(ranking, older, 1.5, 1, 4, 8, IsolatedPick.Wall(sharedSeconds = 620.0)) { true }
        assertEquals(20.0, pick.overheadSeconds)
        assertTrue(pick.classes.keys.containsAll(picked.keys), pick.classes.toString())
        assertEquals(60.0, pick.warmSeconds["dev.sample.P1"])
    }

    @Test
    fun `the explain line counts isolated JVMs that ran no test, when there were any`() {
        val stamp = IsolatedPick.Stamp(2.0, 1.0, 1.0, mapOf("dev.sample.A" to 1L), idleJvms = 2)
        assertEquals(
            "1 test classes recorded in their own JVM, picked under budget 2x; 2 isolated JVMs of the recording before ran no test",
            IsolatedPick.explain(stamp),
        )
        assertEquals("1 test classes recorded in their own JVM, picked under budget 2x", IsolatedPick.explain(stamp.copy(idleJvms = 0)))
    }

    @Test
    fun `isolated JVMs that ran no test are counted, and not charged to the picked classes`(@TempDir dir: File) {
        measuredMap(dir, sharedJvm = 20.0)
        File(dir, AgentContract.JVM_MODE_FILE).appendText((4..6).joinToString("") { "run/worker-$it\tisolated\n" })
        File(dir, CoverageDecoder.JVM_SECONDS_FILE).appendText((4..6).joinToString("") { "run/worker-$it\t4.0\n" })
        val ranking = IsolatedPick.rank(dir)!!
        assertEquals(listOf(4.0, 4.0, 4.0), ranking.idleJvmSeconds)

        // DTest's JVM took 3 s, the three idle ones 12: the isolated task's 15 s on one JVM leave nothing beyond.
        val previous = IsolatedPick.Stamp(
            budget = 2.0, startSeconds = 1.0, pickedSeconds = 1.0, classes = mapOf("dev.sample.DTest" to 1L), sharedSeconds = 20.0,
            overheadSeconds = 0.0, isolatedWallSeconds = 15.0, candidateClasses = 4,
        )
        val wall = IsolatedPick.Wall(sharedSeconds = 20.0, budgetedSeconds = 35.0, isolatedWallSeconds = 15.0)
        val next = IsolatedPick.pick(ranking, previous, 2.0, 1, 1, 8, wall) { true }
        assertEquals(0.0, next.beyondSeconds)
        assertEquals(3, next.idleJvms)
    }

    @Test
    fun `a budget is a multiple of 1 or more`() {
        assertEquals(2.0, IsolatedPick.parseBudget("2x"))
        assertEquals(1.5, IsolatedPick.parseBudget("1.5"))
        assertNull(IsolatedPick.parseBudget("0.9x"))
        assertNull(IsolatedPick.parseBudget("twice"))
        assertEquals("2x", IsolatedPick.describe(2.0))
        assertEquals("1.5x", IsolatedPick.describe(1.5))
    }
}
