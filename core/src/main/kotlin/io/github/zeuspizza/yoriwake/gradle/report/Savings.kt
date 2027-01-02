package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.gradle.report.LeftOutTime.Companion.parentsOf
import io.github.zeuspizza.yoriwake.gradle.report.RunHistory.Run

/**
 * What the kept runs of one test task say selection left out, and what other runs found in it. A
 * failure stands against a selecting run only where a run at that run's state saw it; any other is one
 * whose cause is not known, and is told as that. Only runs under the safe rule are in a figure: a mode
 * that leaves out more is expected to miss.
 */
internal class Savings private constructor(
    val runs: List<Run>,
    /** Safe selecting runs that left tests out, all of which are known. */
    val narrowed: List<Run>,
    /** Those that left nothing out. */
    val leftNothing: List<Run>,
    /** Those of which it is not known what they left out: whole JUnit 4 classes, or a record that is not whole. */
    val notKnown: List<Run>,
    /** How many runs asked to select ran everything, by why. */
    val fullCauses: Map<String, Int>,
    val found: List<Found>,
    val unexplained: List<Unexplained>,
    /** As in [unexplained], but a selecting run saw the failure, having selected the test for its own change. */
    val foundSelecting: List<Unexplained>,
    /** How many of [narrowed] had a left-out test run at the same state, by a run whose every failure is known. */
    val checked: Int,
    /** The tests those left out, counted per run, and how many of them ran there. */
    val checkedLeftOut: Int,
    val checkedRanAgain: Int,
    /** Null without a map that tells how long a test takes. */
    val time: Time?,
) {
    /** The recorded time of the tests left out, in three parts. */
    class Time(
        /** Of runs on a clean commit, and of tests no other kept run at that commit ran. */
        val notRun: LeftOutTime.Sum,
        /**
         * Of runs on a changed tree, or one not known to be clean, and of tests a run at the same commit ran on another
         * system, Java version or configuration: nothing tells whether that was the same work.
         */
        val notComparable: LeftOutTime.Sum,
        /** Run by another run at the same state. */
        val ranAgain: LeftOutTime.Sum,
    )

    /** How a run is known to have been at the state of the selecting one. */
    enum class Match(val token: String) {
        /** It completed that very run, and compared commit, tree, class path, configuration and test JVM. */
        COMPLEMENT("complement"),

        /** Both started from the same commit on a clean tree, on one system and Java version; nothing else was compared. */
        SAME_COMMIT("same-commit"),
    }

    /** A test, or the set-up of [tests] tests, that [leftOutBy] left out and [foundBy] saw fail at the same state. */
    class Found(
        val id: String, val tests: Int, val leftOutBy: List<Run>, val foundBy: Run, val match: Match,
        /** Whether a run at that state saw it pass too, as a flaky test does. */
        val alsoPassed: Boolean,
    )

    enum class Doubt(val token: String) {
        /** Another change may have broken it. */
        LATER("later"),

        /** The same commit, but another system or Java version, or a run yoriwake itself found not to match. */
        NOT_COMPARABLE("not-comparable"),
    }

    class Unexplained(
        val id: String, val tests: Int, val leftOutBy: Run, val foundBy: Run, val doubt: Doubt,
        /** The last run that saw it pass between the two, which may have been on another branch. */
        val passedIn: Run?,
    )

    val leftOut: Int = narrowed.sumOf { it.leftOut.size }

    /** Runs of tests beside those: what [leftOut] is out of. */
    val ranBeside: Int = narrowed.sumOf { it.testsRun }

    /** The tests of [found] that no run at the same state saw pass, and those one did. */
    val missed: Int = found.filterNot { it.alsoPassed }.distinctBy { it.id }.size
    val flaky: Int = found.distinctBy { it.id }.size - missed

    val failedSelecting: List<Run> = (narrowed + leftNothing + notKnown).filter { it.failed.isNotEmpty() }

    companion object {
        /**
         * The tests the safe rule left out of [run], for the line its build prints; null when there are none, or not all
         * are known. Beside what [RunHistory.of] keeps of such a run it leaves out one that stopped early or lost a test
         * JVM: classes that no test JVM was handed are in no record, so their tests would be missing here unsaid.
         */
        fun leftOutBy(run: LastRun.Written): Set<String>? {
            if (run.status.kind != RunStatus.Kind.SAFE_SELECTION || run.run.beside || !run.whole) return null
            if (AgentContract.PLAIN_LEFT_OUT_NOTE in run.decided.notes) return null
            return run.decided.leftOut.orEmpty().filterValues { RunStatus.Reason.of(it) == RunStatus.Reason.NO_CHANGE_REACHES }.keys.ifEmpty { null }
        }

        /** [runs] in the order they started, [own] those of this checkout; [time] null where no map tells how long a test takes. */
        fun of(runs: List<Run>, own: Set<Run>, time: LeftOutTime?): Savings {
            val safe = runs.filter { it.status == RunStatus.Kind.SAFE_SELECTION.token }
            val (known, notKnown) = safe.partition { it.whole && it.plainClasses == 0 }
            val (narrowed, leftNothing) = known.partition { it.leftOut.isNotEmpty() }
            class Seen(val leftOutBy: Run, val foundBy: Run, val match: Match, val alsoPassed: Boolean)

            val seen = LinkedHashMap<String, MutableList<Seen>>()
            val unexplained = mutableListOf<Unexplained>()
            var checked = 0
            var checkedLeftOut = 0
            var checkedRanAgain = 0
            var notRun = LeftOutTime.NONE
            var notComparable = LeftOutTime.NONE
            var ranAgain = LeftOutTime.NONE
            for (run in narrowed) {
                val others = runs.mapNotNull { other -> matchOf(run, other)?.let { other to it } }
                val again = run.leftOut.filterTo(HashSet()) { id -> others.any { (other, _) -> id in other.reached } }
                val heard = run.leftOut.count { id -> others.any { (other, _) -> other.heard && id in other.reached } }
                if (heard > 0) {
                    checked++
                    checkedLeftOut += run.leftOut.size
                    checkedRanAgain += heard
                }
                val alike = runs.filter { it !== run && sameCommit(run, it) && matchOf(run, it) == null }
                time?.let {
                    val (open, rest) = (run.leftOut - again).partition { id -> run.clean != true || run.commit == null || alike.any { other -> id in other.reached } }
                    notRun += it.of(rest.toSet())
                    notComparable += it.of(open.toSet())
                    ranAgain += it.of(again)
                }
                for (id in others.flatMapTo(LinkedHashSet()) { (other, _) -> other.failed + other.failedOnce }) {
                    if (coveredBy(id, run) == 0) continue
                    val (foundBy, match) = others.filter { (other, _) -> id in other.failed || id in other.failedOnce }
                        .minWith(compareBy({ it.second }, { id !in it.first.failed }, { it.first.at }))
                    // A pass where less was compared does not excuse a failure where more was.
                    val passed = id !in foundBy.failed || others.any { (other, how) -> how <= match && id in other.reached && id !in other.failed }
                    seen.getOrPut(id, ::mutableListOf) += Seen(run, foundBy, match, passed)
                }
                // One commit that is not one state: a failure there is told of, and not held against the run.
                for (other in alike) for (id in other.failed) {
                    val tests = coveredBy(id, run)
                    if (tests > 0) unexplained += Unexplained(id, tests, run, other, Doubt.NOT_COMPARABLE, passedIn = null)
                }
            }
            val found = seen.flatMap { (id, each) ->
                each.groupBy { it.foundBy }.map { (foundBy, by) ->
                    Found(id, coveredBy(id, by.first().leftOutBy), by.map { it.leftOutBy }, foundBy, by.first().match, alsoPassed = by.all { it.alsoPassed })
                }
            }
            val held = found.mapTo(HashSet()) { it.id to it.foundBy }
            // Once for each failure, however many runs had left the test out.
            val apart = unexplained.filter { it.id to it.foundBy !in held }.distinctBy { it.id to it.foundBy }
            val told = held + apart.map { it.id to it.foundBy }
            val (later, selecting) = laterFailures(runs.filter(own::contains), narrowed.toSet(), told)
                .partition { it.foundBy.status in RAN_THE_REST }
            return Savings(
                runs, narrowed, leftNothing, notKnown,
                fullCauses = runs.mapNotNull { it.fullRunCause }.groupingBy { it }.eachCount().toSortedMap(),
                found.sortedBy { it.alsoPassed }, apart + later, selecting, checked, checkedLeftOut, checkedRanAgain,
                time?.let { Time(notRun, notComparable, ranAgain) },
            )
        }

        private fun sameCommit(one: Run, other: Run) = one.clean == true && other.clean == true && one.commit != null && one.commit == other.commit

        private fun matchOf(selecting: Run, other: Run): Match? = when {
            other === selecting -> null
            selecting.selection != null && other.completes == selecting.selection -> Match.COMPLEMENT
            // One that was to complete a run and found that it differs says so of this one, for all that is known.
            other.refused || selecting.platform == null || selecting.platform != other.platform -> null
            sameCommit(selecting, other) -> Match.SAME_COMMIT
            else -> null
        }

        /** The first time each test left out before was seen to fail, unless [told]. */
        private fun laterFailures(runs: List<Run>, narrowed: Set<Run>, told: Set<Pair<String, Run>>): List<Unexplained> =
            runs.flatMapIndexed { index, run ->
                run.failed.mapNotNull { id ->
                    if (id to run in told) return@mapNotNull null
                    var passedIn: Run? = null
                    for (before in runs.subList(0, index).asReversed()) {
                        // It failed before, and that was told of there.
                        if (id in before.failed) return@mapNotNull null
                        val tests = if (before in narrowed) coveredBy(id, before) else 0
                        if (tests > 0) return@mapNotNull Unexplained(id, tests, before, run, Doubt.LATER, passedIn)
                        if (passedIn == null && id in before.reached) passedIn = before
                    }
                    null
                }
            }

        /** Runs that ran what no selection chose. */
        private val RAN_THE_REST = setOf(RunStatus.Kind.FULL_RUN.token, RunStatus.Kind.COMPLEMENT.token)

        /** How many tests [run] left out the failure of [id] speaks for: itself, the test it is an invocation of, or those it sets up. */
        private fun coveredBy(id: String, run: Run): Int {
            if (id in run.leftOut || parentsOf(id).any(run.leftOut::contains)) return 1
            if (id !in run.leftOutOrAbove) return 0
            val beneath = "$id/["
            return run.leftOut.count { it.startsWith(beneath) }
        }
    }
}
