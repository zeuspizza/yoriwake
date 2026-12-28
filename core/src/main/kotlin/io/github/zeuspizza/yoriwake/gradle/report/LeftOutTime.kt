package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import java.io.File

/**
 * How long tests that did not run would have taken: the sum of the durations the map recorded for them.
 * An estimate of test time and no more: each was measured inside a recording's test JVM, tests that
 * would have run at once are added up, and what surrounds them (the JVM's start, a class's set-up,
 * compiling) is not in it. The one definition of it, for whatever tells a user what was saved.
 */
internal class LeftOutTime private constructor(private val durations: Map<String, Long>) {

    /** [timed] tests took [nanos] together; the map has no duration for [untimed] more. */
    class Sum(val nanos: Long, val timed: Int, val untimed: Int) {
        operator fun plus(other: Sum) = Sum(nanos + other.nanos, timed + other.timed, untimed + other.untimed)
    }

    /** What was recorded beneath each id that has no duration of its own, such as a parameterized test's invocations. */
    private val beneath: Map<String, Long> by lazy {
        val sums = HashMap<String, Long>()
        for ((id, nanos) in durations) {
            val above = parentsOf(id).toList()
            // Spock times a feature and each iteration within it: the iterations are in it already.
            if (above.any(durations::containsKey)) continue
            above.forEach { sums.merge(it, nanos, Long::plus) }
        }
        sums
    }

    fun of(tests: Set<String>): Sum {
        var sum = Sum(0, 0, 0)
        for (id in tests) {
            // One within another of them is in that one's time.
            if (parentsOf(id).any(tests::contains)) continue
            val nanos = durations[id] ?: beneath[id]
            sum += if (nanos == null) Sum(0, 0, 1) else Sum(nanos, 1, 0)
        }
        return sum
    }

    companion object {
        val NONE = Sum(0, 0, 0)

        /** By the map in [mapDir], or null when it holds no durations. */
        fun read(mapDir: File): LeftOutTime? {
            val coverage = File(mapDir, AgentContract.COVERAGE_FILE).takeIf(File::isFile) ?: return null
            val durations = HashMap<String, Long>()
            coverage.forEachLine { line ->
                // outcome, nanoseconds, classes, test: the classes are most of it, and not needed.
                val parts = line.split('\t', limit = 4)
                val nanos = parts.getOrNull(1)?.toLongOrNull() ?: 0
                if (parts.size == 4 && nanos > 0 && parts[0] != AgentContract.OUTCOME_NOT_A_TEST) {
                    // A test recorded twice was run again; its longer time stands, as in the audit.
                    durations.merge(Tsv.unescape(parts[3]), nanos, ::maxOf)
                }
            }
            return LeftOutTime(durations).takeIf { durations.isNotEmpty() }
        }

        fun of(durations: Map<String, Long>) = LeftOutTime(durations)

        /** The ids above [id], the nearest first. */
        fun parentsOf(id: String): Sequence<String> =
            generateSequence(id.lastIndexOf("/[")) { id.lastIndexOf("/[", it - 1) }.takeWhile { it > 0 }.map { id.substring(0, it) }
    }
}
