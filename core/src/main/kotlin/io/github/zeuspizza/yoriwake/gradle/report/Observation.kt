package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.contract.Tsv
import io.github.zeuspizza.yoriwake.agent.select.Selector
import io.github.zeuspizza.yoriwake.gradle.SettingNames
import io.github.zeuspizza.yoriwake.gradle.capture.writeAtomically
import java.io.File
import java.util.Locale

/**
 * What an observing run shows: each failing test a selecting run of the same build would have left
 * out, and the recorded test time of the tests it would have skipped. The verdicts come from every
 * writer's decision record, the outcomes from this run's raw records; the report claims nothing
 * either of them does not hold.
 */
internal object Observation {

    /** What the decode knows of the run beside the records. */
    data class Run(
        val taskPath: String,
        /** The commit the tests ran at. */
        val commit: String?,
        /** The capture commit of the map the selection was computed against. */
        val mapCaptureCommit: String?,
        /** Why this run's outcomes are not read, or null when they are. */
        val note: String? = null,
        /** The command that shows what selection would do without running tests, when the line should name it. */
        val explain: String? = null,
    )

    class Report(
        val run: Run,
        val outcomesRecorded: Boolean,
        val observedOutcome: String?,
        val fullRunKind: String?,
        val refusalKind: String?,
        /** False when a writer's record is missing or cut short, so some tests have no verdict. */
        val complete: Boolean,
        val testsWithoutVerdict: Int,
        val failures: Int,
        val failuresKept: Int,
        /** Each would-be miss as its test id and outcome. */
        val misses: List<Pair<String, String>>,
        val wouldBeSkipped: Int,
        val skippedNanos: Long,
        /** Every test's recorded duration, summed over forks. */
        val testNanos: Long,
    )

    // A test its own failed assumption skipped (ABORTED) did not fail, so it is never a would-be miss.
    private val FAILING = setOf("FAILED")

    private val CAVEATS = listOf(
        "A would-be miss is a test that failed in this run and that selection would have left out. A test " +
            "that fails only when the whole suite runs in this order, or that is flaky, is listed as one too.",
        "Selection can make a test fail by changing what runs before it. A run that does not select cannot " +
            "observe that.",
        "This run refreshes the map, so the selection it observes was computed against a fresher map than a " +
            "run that only selects would read. The skipped time is an upper bound for such a run.",
        "No would-be miss on a run where no test failed, or where selection would have run everything, says " +
            "nothing about how often selection misses a failure.",
        "recordedInstrumentedTestNanos is the skipped tests' recorded durations under instrumentation, summed " +
            "over forks: not the wall-clock time a selecting run would save.",
    )

    /** Joins this run's verdicts and outcomes in [mapDir], writes the report there and returns it. */
    fun write(mapDir: File, run: Run): Report {
        val report = compute(mapDir, run)
        writeAtomically(File(mapDir, AgentContract.OBSERVATION_FILE), json(report))
        return report
    }

    private class Verdicts(
        val excludedById: Map<String, Boolean>,
        val observed: List<String>,
        val whole: Boolean,
    )

    /**
     * Every writer's observation lines, by test id. A test any writer would have kept counts as kept,
     * so a would-be miss is never claimed on one writer's word against another's.
     */
    private fun verdicts(mapDir: File): Verdicts {
        val excluded = HashMap<String, Boolean>()
        var observed: List<String> = emptyList()
        var whole = true
        val parts = mapDir.listFiles { file ->
            file.name.startsWith("${AgentContract.DECISIONS_FILE}.") &&
                file.name.endsWith(AgentContract.DECISIONS_PART_SUFFIX)
        }.orEmpty().sortedBy(File::getName)
        for (part in parts) {
            val lines = runCatching { part.readLines() }.getOrNull()
            if (lines == null) {
                whole = false
                continue
            }
            var declared: Int? = null
            var rows = 0
            for (line in lines) {
                when {
                    line.startsWith(AgentContract.OBSERVATION_LINE_PREFIX) -> {
                        val fields = Tsv.split(line.removePrefix(AgentContract.OBSERVATION_LINE_PREFIX))
                        if (fields.size < 2) continue
                        val out = fields[1] == "excluded"
                        excluded[fields[0]] = (excluded[fields[0]] ?: true) && out
                    }
                    line.startsWith(AgentContract.NOTE_PREFIX) -> {
                        val fields = Tsv.split(line.removePrefix(AgentContract.NOTE_PREFIX))
                        when (fields[0]) {
                            AgentContract.ROWS_NOTE -> declared = fields.getOrNull(1)?.toIntOrNull()
                            AgentContract.OBSERVED_OUTCOME_NOTE -> {
                                val value = fields.drop(1)
                                // A writer that narrowed is the one a miss could come from, and one
                                // that discovered no test decided nothing, so it never speaks for the run.
                                if (observed.isEmpty() || rank(value) > rank(observed)) observed = value
                            }
                        }
                    }
                    line.isNotBlank() && !line.startsWith("#") -> rows++
                }
            }
            if (declared != rows) whole = false
        }
        return Verdicts(excluded, observed, whole)
    }

    private val OUTCOME_RANK = listOf(
        AgentContract.RUN_NOT_DECIDED, AgentContract.RUN_NOT_REQUESTED, AgentContract.RUN_FULL, AgentContract.RUN_NARROWED,
    )

    private fun rank(observed: List<String>) = OUTCOME_RANK.indexOf(observed.firstOrNull())

    private class Outcome(var failing: String?, var nanos: Long)

    /** This run's outcome for each test id, with every record of it: failing if any record failed. */
    private fun outcomes(mapDir: File): Map<String, Outcome>? {
        val workers = File(mapDir, AgentContract.RAW_DIR)
            .listFiles { file -> file.isDirectory && file.name.startsWith(AgentContract.WORKER_DIR_PREFIX) }
            .orEmpty().sortedBy(File::getName)
            .map { File(it, AgentContract.INDEX_FILE) }.filter(File::isFile)
        if (workers.isEmpty()) return null
        val byId = LinkedHashMap<String, Outcome>()
        for (index in workers) {
            for (line in runCatching { index.readLines() }.getOrDefault(emptyList())) {
                // sequence, durationNanos, byteCount, outcome, testId
                val fields = Tsv.split(line)
                if (fields.size != 5) continue
                val id = fields[4]
                if (id == AgentContract.UNATTRIBUTED_RECORD_ID || id.startsWith(AgentContract.CLASS_SCOPED_RECORD_PREFIX)) {
                    continue
                }
                val outcome = byId.getOrPut(id) { Outcome(null, 0L) }
                outcome.nanos += fields[1].toLongOrNull() ?: 0L
                if (fields[3] in FAILING && outcome.failing != "FAILED") outcome.failing = fields[3]
            }
        }
        return byId
    }

    /** The verdict for [id], or for its nearest recorded ancestor (a prefix ending at `/`), as rules match subtrees. */
    private fun excludedFor(id: String, excluded: Map<String, Boolean>): Boolean? {
        var at = id
        while (true) {
            excluded[at]?.let { return it }
            val slash = at.lastIndexOf('/')
            if (slash < 0) return null
            at = at.substring(0, slash)
        }
    }

    private fun compute(mapDir: File, run: Run): Report {
        val verdicts = verdicts(mapDir)
        val outcomes = if (run.note == null) outcomes(mapDir) else null
        // No writer at all: the filter never ran, as off the JUnit Platform.
        val observed = verdicts.observed.ifEmpty { listOf(AgentContract.RUN_NOT_DECIDED) }
        var failures = 0
        var kept = 0
        var unjudged = 0
        var skipped = 0
        var nanos = 0L
        val misses = mutableListOf<Pair<String, String>>()
        outcomes.orEmpty().forEach { (id, outcome) ->
            val excluded = excludedFor(id, verdicts.excludedById)
            if (outcome.failing != null) failures++
            when {
                excluded == null -> unjudged++
                excluded -> {
                    skipped++
                    nanos += outcome.nanos
                    outcome.failing?.let { misses += id to it }
                }
                outcome.failing != null -> kept++
            }
        }
        // A run whose outcomes were not read observed no selection, whatever its writers decided.
        val outcome = if (outcomes != null) observed else emptyList()
        return Report(
            run, outcomes != null, outcome.getOrNull(0), outcome.getOrNull(1)?.ifEmpty { null },
            outcome.getOrNull(2)?.ifEmpty { null },
            complete = outcomes != null && verdicts.whole && unjudged == 0, testsWithoutVerdict = unjudged,
            failures = failures, failuresKept = kept, misses = misses, wouldBeSkipped = skipped, skippedNanos = nanos, testNanos = outcomes.orEmpty().values.sumOf { it.nanos },
        )
    }

    private fun json(report: Report): String = buildString {
        val run = report.run
        append("{\n")
        append("""  "version": 1,""").append('\n')
        append("""  "task": ${Json.string(run.taskPath)},""").append('\n')
        append("""  "commit": ${Json.string(run.commit)},""").append('\n')
        append("""  "mapCaptureCommit": ${Json.string(run.mapCaptureCommit)},""").append('\n')
        append("""  "note": ${Json.string(run.note)},""").append('\n')
        append("""  "outcomesRecorded": ${report.outcomesRecorded},""").append('\n')
        append("""  "observedOutcome": ${Json.string(report.observedOutcome)},""").append('\n')
        append("""  "fullRunKind": ${Json.string(report.fullRunKind)},""").append('\n')
        append("""  "refusalKind": ${Json.string(report.refusalKind)},""").append('\n')
        append("""  "complete": ${report.complete},""").append('\n')
        append("""  "testsWithoutVerdict": ${report.testsWithoutVerdict},""").append('\n')
        append("""  "failures": ${report.failures},""").append('\n')
        append("""  "failuresKept": ${report.failuresKept},""").append('\n')
        append("""  "wouldBeMisses": """)
        if (report.misses.isEmpty()) {
            append("[]")
        } else {
            append(
                report.misses.joinToString(",\n", "[\n", "\n  ]") { (test, outcome) ->
                    """    { "test": ${Json.string(test)}, "outcome": ${Json.string(outcome)} }"""
                }
            )
        }
        append(",\n")
        append("""  "wouldBeSkipped": ${report.wouldBeSkipped},""").append('\n')
        append("""  "recordedInstrumentedTestNanos": ${report.skippedNanos},""").append('\n')
        append("""  "caveats": """)
        append(CAVEATS.joinToString(",\n", "[\n", "\n  ]") { "    ${Json.string(it)}" })
        append("\n}\n")
    }

    /**
     * The one console line that summarises [report]; never a rate. [counts] is what selection would have
     * run and why, null when the record does not hold the whole task; [advised] whether the line on
     * [SharedJvmAdvice] follows, which then says why itself.
     */
    fun line(report: Report, counts: SharedJvmAdvice.Counts? = null, advised: Boolean = false): String {
        val path = report.run.taskPath
        report.run.note?.let { note ->
            val instead = report.run.explain?.let { " $it shows what selection would do for this change without running tests." }
            return "[yoriwake] $path: observed nothing, because $note.${instead.orEmpty()}"
        }
        if (!report.outcomesRecorded) {
            return "[yoriwake] $path: observed nothing, because this run recorded no test outcome."
        }
        val partial = if (report.complete) "" else {
            " Partial: ${report.testsWithoutVerdict} tests ran with no recorded verdict and are not counted as skipped."
        }
        if (report.fullRunKind == Selector.Decision.FullRunKind.EMPTY_CHANGE_SET.token()) return nothingChanged(report) + partial
        if (report.complete && counts != null && ranAll(report, counts)) return nothingSkipped(report, counts, advised)
        val selection = when (report.observedOutcome) {
            AgentContract.RUN_NARROWED -> "selection would have narrowed"
            AgentContract.RUN_FULL ->
                "selection would have run everything (" + listOfNotNull(report.fullRunKind, report.refusalKind)
                    .joinToString(", ").ifEmpty { AgentContract.RUN_FULL } + ")"
            else -> "selection decided nothing (${report.observedOutcome})"
        }
        val failed = failed(report).let { if (report.failures == 0) it else "$it, ${report.failuresKept} of them kept" }
        val misses = if (report.misses.size == 1) "1 would-be miss" else "${report.misses.size} would-be misses"
        val seconds = String.format(Locale.ROOT, "%.1f", report.skippedNanos / 1e9)
        return "[yoriwake] $path observed: $selection; $failed; $misses; ${report.wouldBeSkipped} tests would have " +
            "been skipped, $seconds s of recorded test time (instrumented, summed over forks; not a wall-clock " +
            "saving). ${AgentContract.OBSERVATION_FILE} lists them.$partial"
    }

    private fun failed(report: Report) = if (report.failures == 0) "no test failed" else "${report.failures} ${if (report.failures == 1) "test" else "tests"} failed"

    /** Without a change a selecting run has nothing to go by, which a reader could take for a fault. */
    private fun nothingChanged(report: Report) =
        "[yoriwake] ${report.run.taskPath} observed: every test ran, ${failed(report)}. Git shows no changed file since the last " +
            "recording, and without one yoriwake skips nothing: a run with ${SettingNames.SELECT} would have run them all " +
            "too. To see which tests it would skip, change a class and run the same command again."

    /** Whether selection would have narrowed and still have run every test it was asked about. */
    private fun ranAll(report: Report, counts: SharedJvmAdvice.Counts) =
        report.observedOutcome == AgentContract.RUN_NARROWED && report.wouldBeSkipped == 0 && counts.ran > 0 && counts.ran == counts.discovered

    private fun nothingSkipped(report: Report, counts: SharedJvmAdvice.Counts, advised: Boolean): String {
        val all = if (counts.ran == 1) "the only test" else "all ${counts.ran} tests"
        val said = "[yoriwake] ${report.run.taskPath} observed: every test ran, ${failed(report)}. For this change a run with " +
            "${SettingNames.SELECT} would have run $all too."
        return when {
            advised -> said
            counts.shared > 0 -> "$said ${SharedJvmAdvice.why(counts, report.testNanos / 1e9)}"
            else -> "$said ${AgentContract.DECISIONS_FILE}, beside the map, says why for each test."
        }
    }
}
