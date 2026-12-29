package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.gradle.capture.CoverageDecoder
import java.io.File
import java.io.IOException

/**
 * Where a suite's test time goes, by the durations its map recorded, and which of its tests failed. A
 * report; nothing reads it to decide what runs.
 *
 * It reads each test's latest outcome alone, no earlier run, so nothing here says how often one failed.
 */
internal class Rank(
    /** Each timed test, a parameterized test's invocations one by one, the slowest first. */
    val tests: List<Test>,
    val testsWithoutDuration: Int,
    /** Each test class with a timed test, by the sum of its tests. */
    val classes: List<TestClass>,
    val recordedNanos: Long,
    /** How long the recording's test JVMs ran, start included, or null when that is not known of each. */
    val jvmSeconds: Double?,
    val failed: List<Failed>,
    val lastRun: LastRunFailures,
) {
    class Test(val name: String, val nanos: Long, val outcome: String)

    /** [timed] of its [tests] have a duration. */
    class TestClass(val name: String, val nanos: Long, val tests: Int, val timed: Int)

    /** [lastRun] is how it ended there, null when it is not among that run's failures; [recorded] as the map holds it. */
    class Failed(val name: String, val lastRun: String?, val recorded: String?)

    companion object {
        /** The class of a test whose id names none. */
        const val NO_CLASS = "(tests that name no class)"

        fun of(map: RecordedMap, mapDir: File): Rank {
            val records = map.records
            val tests = records.ownDurations
                .map { (id, nanos) -> Test(TestNames.labelOf(Tsv.unescape(id)), nanos, outcomeOf(records.outcomes.getValue(id))) }
                .sortedWith(compareByDescending<Test> { it.nanos }.thenBy { it.name })
            val classes = records.tests.keys.groupBy { TestNames.of(Tsv.unescape(it)).type ?: NO_CLASS }
                .map { (type, ids) ->
                    TestClass(type, ids.sumOf { records.ownDurations[it] ?: 0L }, ids.size, ids.count(records.durations::containsKey))
                }
                .filter { it.timed > 0 }
                .sortedWith(compareByDescending<TestClass> { it.nanos }.thenBy { it.name })
            val lastRun = LastRunFailures.read(LastRun.fileIn(mapDir))
            return Rank(
                tests, records.counts.testRecords - records.durations.size, classes, records.ownDurations.values.sum(),
                jvmSeconds(map, mapDir), failed(records, lastRun), lastRun,
            )
        }

        /** The one word for the outcomes a test's records carry: a failure is never hidden by a pass. */
        private fun outcomeOf(outcomes: Set<String>): String = WORST.firstOrNull(outcomes::contains) ?: outcomes.first()

        private val WORST = listOf(
            Outcomes.FAILED, AgentContract.OUTCOME_FLAKY, CoverageRecords.ABORTED, AgentContract.OUTCOME_UNKNOWN, AgentContract.OUTCOME_SKIPPED,
            AgentContract.OUTCOME_SUCCESSFUL,
        )

        private fun failed(records: CoverageRecords, lastRun: LastRunFailures): List<Failed> {
            val recorded = records.outcomes.entries.associate { (id, outcomes) -> Tsv.unescape(id) to outcomeOf(outcomes) }
            val ended = lastRun.failures.associate { it.id to it.ended }
            val standing = recorded.filterValues { it == Outcomes.FAILED || it == AgentContract.OUTCOME_FLAKY }.keys
            fun order(id: String) = when {
                ended[id].let { it != null && it != LastRunFailures.PASSED_ON_RETRY } -> 0
                recorded[id] == Outcomes.FAILED -> 1
                else -> 2
            }
            return (ended.keys + standing)
                .map { id -> order(id) to Failed(TestNames.labelOf(id), ended[id], recorded[id]) }
                .sortedWith(compareBy({ it.first }, { it.second.name })).map { it.second }
        }

        private fun jvmSeconds(map: RecordedMap, mapDir: File): Double? {
            if (map.recordings != 1) return null
            val seconds = HashMap<String, Double>()
            File(mapDir, CoverageDecoder.JVM_SECONDS_FILE).takeIf(File::isFile)?.forEachLine { line ->
                val row = Tsv.split(line)
                if (row.size == 2) row[1].toDoubleOrNull()?.let { seconds[row[0]] = it }
            }
            return map.jvms.sumOf { seconds[it] ?: return null }
        }
    }
}

/** The failures `last-run.json` lists, or why they are not known. */
internal class LastRunFailures private constructor(
    val failures: List<Failure>,
    val commit: String?,
    /** Whether the file says that no failure is missing from it. */
    val complete: Boolean,
    /** Why nothing is known of the last run; null when it is. */
    val unknown: String?,
) {
    class Failure(val id: String, val ended: String)

    companion object {
        const val PASSED_ON_RETRY = "passed on retry"

        fun read(file: File): LastRunFailures {
            fun unknown(why: String) = LastRunFailures(emptyList(), null, false, why)
            if (!file.isFile) return unknown("no run has left a report of its failures")
            return try {
                val run = Json.parse(file.readText()) as Map<*, *>
                if (run["version"] != 1.0) return unknown("another version of yoriwake wrote ${file.name}")
                val failures = (run["failures"] as List<*>).map { entry ->
                    entry as Map<*, *>
                    val ended = when {
                        entry["passedOnRetry"] == true -> PASSED_ON_RETRY
                        entry["outcome"] == Outcomes.FAILED -> "failed"
                        else -> "did not finish"
                    }
                    Failure(entry["id"] as String, ended)
                }
                LastRunFailures(failures, run["commit"] as String?, run["complete"] as Boolean, null)
            } catch (unreadable: IOException) {
                unknown("${file.name} could not be read ($unreadable)")
            } catch (_: RuntimeException) {
                // Not JSON, or JSON of another shape: a cast or the parser refused it.
                unknown("${file.name} is not whole")
            }
        }
    }
}
