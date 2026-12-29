package io.github.zeuspizza.yoriwake.gradle.report

import java.io.File

/** Outcome of records that are not tests: startup coverage and class-scoped windows. */
private val NON_TEST_OUTCOMES = setOf("NONE")

/**
 * Test outcomes as an allowlist, so a truncated or unknown outcome field counts as malformed.
 * `UNKNOWN` is what the decoder writes when it could not attribute a window, `FLAKY` what it writes
 * for a test that both passed and failed in one capture, `SKIPPED` what a run that does not date the
 * map leaves of a test it skipped.
 */
private val TEST_OUTCOMES = setOf("SUCCESSFUL", "FAILED", CoverageRecords.ABORTED, "UNKNOWN", "FLAKY", "SKIPPED")

/** outcome, durationNanos, comma-separated classes, testId. */
private const val OUTCOME = 0

/**
 * `System.nanoTime()` around one test, inside the instrumented JVM. Not a suite wall clock: it
 * includes the capture toll, sums across parallel workers, and excludes compile, configuration,
 * JVM startup and discovery.
 */
private const val DURATION = 1
private const val CLASSES = 2
private const val TEST_ID = 3
private const val FIELDS = 4

/** What `coverage.tsv` holds, read once for the audit and the reports so they cannot disagree about a map. */
internal class CoverageRecords private constructor(
    /** The classes each test ran, by its id as the file spells it. */
    val tests: Map<String, Set<String>>,
    val nonTests: Map<String, Set<String>>,
    val counts: Audit.Counts,
    /** One duration per test id that has one; see [DURATION]. */
    val durations: Map<String, Long>,
    /** Every outcome a test's records carry. */
    val outcomes: Map<String, Set<String>>,
    val recordsWithoutDuration: Int,
    /** Test ids that carried a timed record more than once; see [read]. */
    val duplicateTimedRecords: Int,
) {
    val durationNanos: Long get() = durations.values.sum()
    val timedRecords: Int get() = durations.size

    /**
     * [durations] without those another one's time holds: Spock times a data-driven feature and each of its
     * iterations within it, so adding all of them up counts the iterations twice.
     */
    val ownDurations: Map<String, Long> by lazy {
        durations.filterKeys { id ->
            generateSequence(id.lastIndexOf("/[")) { id.lastIndexOf("/[", it - 1) }.takeWhile { it > 0 }.none { id.substring(0, it) in durations }
        }
    }

    companion object {
        /** A test an assumption ended. */
        const val ABORTED = "ABORTED"

        /**
         * Every (testId, classes) the map holds, plus the ids that are not tests. A malformed line is
         * counted and skipped, never guessed at.
         */
        fun read(coverage: File): CoverageRecords {
            val tests = mutableMapOf<String, MutableSet<String>>()
            val nonTests = mutableMapOf<String, MutableSet<String>>()
            val outcomes = mutableMapOf<String, MutableSet<String>>()
            // A class's name is one text however many tests ran it: a large map holds millions.
            val names = HashMap<String, String>()
            var lines = 0
            var malformed = 0
            // One duration per test id: a retried test writes a second record under the same id, and
            // summing both counts it twice. The larger is kept; affected ids are reported separately.
            val timedById = mutableMapOf<String, Long>()
            // Ids, not occurrences: one id with three records counts once.
            val duplicatedIds = mutableSetOf<String>()
            var recordsWithoutDuration = 0
            coverage.forEachLine { raw ->
                if (raw.isBlank()) return@forEachLine
                lines++
                val parts = raw.trimEnd('\n', '\r').split("\t", limit = FIELDS)
                if (parts.size < FIELDS) {
                    malformed++
                    return@forEachLine
                }
                val classes = parts[CLASSES].split(",").filter(String::isNotEmpty)
                // An outcome that is neither a test outcome nor the non-test marker is malformed.
                if (parts[OUTCOME] !in TEST_OUTCOMES && parts[OUTCOME] !in NON_TEST_OUTCOMES) {
                    malformed++
                    return@forEachLine
                }
                val isTest = parts[OUTCOME] !in NON_TEST_OUTCOMES
                if (isTest) {
                    outcomes.getOrPut(parts[TEST_ID]) { mutableSetOf() } += parts[OUTCOME]
                    // Only tests are timed: non-test records carry 0 because no test ran in them.
                    when (val nanos = parts[DURATION].toLongOrNull()) {
                        // Ran but did not say how long: unknown, not zero.
                        null -> recordsWithoutDuration++
                        else -> if (nanos > 0) {
                            val id = parts[TEST_ID]
                            if (timedById.containsKey(id)) duplicatedIds += id
                            timedById[id] = maxOf(nanos, timedById[id] ?: 0L)
                        } else {
                            recordsWithoutDuration++
                        }
                    }
                }
                val target = if (isTest) tests else nonTests
                // Class-scoped ids appear once per coverage window, so union rather than replace.
                classes.mapTo(target.getOrPut(parts[TEST_ID]) { mutableSetOf() }) { names.getOrPut(it) { it } }
            }
            return CoverageRecords(
                tests,
                nonTests,
                Audit.Counts(lines, malformed, testRecords = tests.size, nonTestRecords = nonTests.size),
                timedById,
                outcomes,
                recordsWithoutDuration = recordsWithoutDuration,
                duplicateTimedRecords = duplicatedIds.size,
            )
        }
    }
}
