package io.github.zeuspizza.yoriwake.gradle.report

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
        /** Of runs on a clean commit, and run by no other kept run there. */
        val notRun: LeftOutTime.Sum,
        /** Of runs on a changed tree, or at an unknown commit: nothing tells whether another run was at the same state. */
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
    val ranBeside: Int = narrowed.sumOf { it.ran.size }

    /** Of [found], those no run at the same state saw pass. */
    val missed: Int = found.count { !it.alsoPassed }

    val failedSelecting: List<Run> = (narrowed + leftNothing + notKnown).filter { it.failed.isNotEmpty() }

    companion object {
        /** [runs] in the order they started, [own] those of this checkout; [time] null where no map tells how long a test takes. */
        fun of(runs: List<Run>, own: Set<Run>, time: LeftOutTime?): Savings {
            val safe = runs.filter { it.status == RunStatus.Kind.SAFE_SELECTION.token }
            val (known, notKnown) = safe.partition { it.whole && it.plainClasses == 0 }
            val (narrowed, leftNothing) = known.partition { it.leftOut.isNotEmpty() }
            val everRan = HashMap<Run, Set<String>>()
            // A parameterized test is left out by its own name, and runs as its invocations.
            fun ranIn(run: Run) = everRan.getOrPut(run) { HashSet(run.ran).apply { run.ran.forEach { addAll(parentsOf(it)) } } }

            val pairs = LinkedHashMap<String, MutableList<Triple<Run, Run, Match>>>()
            val unexplained = mutableListOf<Unexplained>()
            var checked = 0
            var checkedLeftOut = 0
            var checkedRanAgain = 0
            var notRun = LeftOutTime.NONE
            var notComparable = LeftOutTime.NONE
            var ranAgain = LeftOutTime.NONE
            for (run in narrowed) {
                val others = runs.mapNotNull { other -> matchOf(run, other)?.let { other to it } }
                val again = run.leftOut.filterTo(HashSet()) { id -> others.any { (other, _) -> id in ranIn(other) } }
                val heard = run.leftOut.count { id -> others.any { (other, _) -> other.heard && id in ranIn(other) } }
                if (heard > 0) {
                    checked++
                    checkedLeftOut += run.leftOut.size
                    checkedRanAgain += heard
                }
                time?.let {
                    val rest = it.of(run.leftOut - again)
                    if (run.clean && run.commit != null) notRun += rest else notComparable += rest
                    ranAgain += it.of(again)
                }
                for ((other, match) in others) for (id in other.failed) {
                    if (coveredBy(id, run.leftOut) > 0) pairs.getOrPut(id, ::mutableListOf) += Triple(run, other, match)
                }
            }
            // The nearest reading of one commit that is not one state: a failure there is told of, and not held against the run.
            for (run in narrowed) for (other in runs) {
                if (other === run || !sameCommit(run, other) || matchOf(run, other) != null) continue
                for (id in other.failed) {
                    val tests = coveredBy(id, run.leftOut)
                    if (tests == 0 || id in pairs || unexplained.any { it.id == id && it.foundBy === other }) continue
                    unexplained += Unexplained(id, tests, run, other, Doubt.NOT_COMPARABLE, passedIn = null)
                }
            }
            val found = pairs.map { (id, seen) ->
                val (_, foundBy, match) = seen.minWith(compareBy({ it.third }, { it.second.at }))
                Found(
                    id, coveredBy(id, seen.first().first.leftOut), seen.map { it.first }.distinct(), foundBy, match,
                    alsoPassed = seen.any { (run, _, _) -> runs.any { matchOf(run, it) != null && id in ranIn(it) && id !in it.failed } },
                )
            }
            val told = unexplained.mapTo(HashSet()) { it.id to it.foundBy }
            pairs.forEach { (id, seen) -> seen.forEach { told += id to it.second } }
            val (later, selecting) = laterFailures(runs.filter(own::contains), narrowed.toSet(), told, ::ranIn)
                .partition { it.foundBy.status == RunStatus.Kind.FULL_RUN.token }
            return Savings(
                runs, narrowed, leftNothing, notKnown,
                fullCauses = runs.mapNotNull { it.fullRunCause }.groupingBy { it }.eachCount().toSortedMap(),
                found.sortedBy { it.alsoPassed }, unexplained + later, selecting, checked, checkedLeftOut, checkedRanAgain,
                time?.let { Time(notRun, notComparable, ranAgain) },
            )
        }

        private fun sameCommit(one: Run, other: Run) = one.clean && other.clean && one.commit != null && one.commit == other.commit

        private fun matchOf(selecting: Run, other: Run): Match? = when {
            other === selecting -> null
            selecting.selection != null && other.completes == selecting.selection -> Match.COMPLEMENT
            // One that was to complete a run and found that it differs says so of this one, for all that is known.
            other.refused || selecting.platform == null || selecting.platform != other.platform -> null
            sameCommit(selecting, other) -> Match.SAME_COMMIT
            else -> null
        }

        /** The first time each test left out before was seen to fail, unless [told]. */
        private fun laterFailures(runs: List<Run>, narrowed: Set<Run>, told: Set<Pair<String, Run>>, ranIn: (Run) -> Set<String>): List<Unexplained> =
            runs.flatMapIndexed { index, run ->
                run.failed.mapNotNull { id ->
                    if (id to run in told) return@mapNotNull null
                    var passedIn: Run? = null
                    for (before in runs.subList(0, index).asReversed()) {
                        // It failed before, and that was told of there.
                        if (id in before.failed) return@mapNotNull null
                        val tests = if (before in narrowed) coveredBy(id, before.leftOut) else 0
                        if (tests > 0) return@mapNotNull Unexplained(id, tests, before, run, Doubt.LATER, passedIn)
                        if (passedIn == null && id in ranIn(before)) passedIn = before
                    }
                    null
                }
            }

        /** How many of [leftOut] the failure of [id] speaks for: itself, the test it is an invocation of, or what it sets up. */
        private fun coveredBy(id: String, leftOut: Set<String>): Int =
            if (id in leftOut || parentsOf(id).any(leftOut::contains)) 1 else leftOut.count { it.startsWith("$id/[") }
    }
}
