package io.github.zeuspizza.yoriwake.gradle.report

import io.github.zeuspizza.yoriwake.agent.contract.AgentContract
import io.github.zeuspizza.yoriwake.agent.select.Strictness
import io.github.zeuspizza.yoriwake.agent.select.Verdict

/**
 * What a run, or a query of one, says of itself: which kind it was, what it did not run and why, and
 * one sentence somebody who reads nothing else can pass on. Every answer takes it from here, so none
 * lets a partial run read as a safe one. A report: nothing reads it to decide what runs.
 */
internal class RunStatus private constructor(
    val kind: Kind,
    /** The mode that left out tests the safe rule runs; null on any other run. */
    val bypass: String?,
    /** What narrowed this one run beside the build's own definition of the task; null when nothing did. */
    val filter: String?,
    /** Null on a query, of which nothing ran. */
    private val ran: Ran?,
    val statement: String,
) {

    private class Ran(val notRun: NotRun?, val passed: Boolean)

    val taskPassed: Boolean? get() = ran?.passed

    /** Whether somebody named the run's tests on the command line, which each host's word for its filter starts with. */
    val namesTests: Boolean get() = filter != null && NAMING.any(filter::startsWith)

    /** The kinds, as the reference documents them. */
    enum class Kind(val token: String) {
        /** Left out only what no change reaches. */
        SAFE_SELECTION("safe-selection"),

        /** Left nothing out. */
        FULL_RUN("full-run"),

        /** Ran in a mode that leaves out tests the safe rule runs. */
        BYPASS("bypass"),

        /** Tests were named or left out for this run alone. */
        FILTERED("filtered"),

        /** Left out what a selecting run had run. */
        COMPLEMENT("complement"),

        /** A query alone: yoriwake does not select for the task, whose every test runs. */
        NOT_SELECTABLE("not-selectable"),
        ;

        /** Whether a run of this kind verifies the change, as far as yoriwake can tell. */
        val verifies: Boolean get() = this == SAFE_SELECTION || this == FULL_RUN
    }

    /** What left a test out, as the counts name it. */
    enum class Reason(val token: String) {
        NO_CHANGE_REACHES("no-change-reaches"),
        LOOSENED("loosened"),
        ALREADY_RAN("already-ran-at-commit"),
        ;

        companion object {
            /** Why [verdict] left its test out, or null for one that runs it. No `else`: a new verdict is placed here first. */
            fun of(verdict: Verdict): Reason? = when (verdict) {
                Verdict.SKIPPED -> NO_CHANGE_REACHES
                Verdict.LOOSENED -> LOOSENED
                Verdict.ALREADY_RAN -> ALREADY_RAN
                Verdict.DAEMON_REFUSED, Verdict.SELECTION_NOT_REQUESTED, Verdict.OBSERVING, Verdict.NOT_ALREADY_RAN,
                Verdict.SELECTION_FAILED, Verdict.ALWAYS_RUN, Verdict.DECLARES_CHANGED_PATH, Verdict.ENGINE_RUNS_EVERYTHING,
                Verdict.CLASS_GRANULARITY, Verdict.CLASS_RUNS_WHOLE, Verdict.DEPENDED_ON, Verdict.FULL_RUN, Verdict.REACHES_CHANGE,
                Verdict.SHARES_JVM_WITH_CHANGE, Verdict.NOT_KNOWN_TO_PASS, Verdict.NOT_IN_MAP,
                -> null
            }
        }
    }

    /** What the test JVMs' decision record says they left out; made only from a record of the whole task. */
    class NotRun(
        /** Tests left out, by why. */
        val leftOut: Map<Reason, Int>,
        /** Tests selected that never started, nor anything under them; null where a filter drops some of them too. */
        val notExecuted: Int?,
    ) {
        val count: Int get() = leftOut.values.sum()
    }

    /** What the build knows of a run that executed. */
    class Run(
        /** As [LastRun.Run.kind]. */
        val kind: String,
        /** Whether the build runs in optimistic mode. */
        val optimistic: Boolean,
        val filter: String?,
        /** Whether the build knows, whatever the test JVMs noted, that none of them could leave a test out. */
        val leftNothingOut: Boolean,
        val taskFailed: Boolean,
        /** Whether another build ran the task meanwhile, whose files cannot be told from this one's. */
        val beside: Boolean,
        /** Tests that started. */
        val executed: Int,
        /** Those of them an assumption ended. */
        val aborted: Int,
        /** Tests, set-ups and test JVMs that failed, and passed on no retry. */
        val failures: Int,
        /** Why a failure may be missing, as [Outcomes.Incomplete.kind]; empty when none can be. */
        val incomplete: List<String>,
    )

    /** What the test JVMs noted of the run; none of it can make the run look safer than the build knows it. */
    class Noted(
        /** The outcome the record notes; null when it does not hold the whole task. */
        val outcome: String?,
        /** The mode it notes; null for the safe rule. */
        val mode: String?,
        /** Null when the record does not hold the whole task, or left out whole classes. */
        val notRun: NotRun?,
        /** How many plain JUnit 4 classes were left out, which the record holds no tests of; null when none was judged, or as above. */
        val plainLeftOut: Int?,
    )

    fun toJson(): String = buildString {
        append("{ \"kind\": ${Json.string(kind.token)}, \"bypass\": ${Json.string(bypass)}, \"filter\": ${Json.string(filter)}, ")
        if (ran != null) {
            val notRun = ran.notRun
            append("\"notRun\": { \"count\": ${notRun?.count}, \"byReason\": ")
            append(if (notRun == null) "null" else Reason.entries.joinToString(", ", "{ ", " }") { "\"${it.token}\": ${notRun.leftOut[it] ?: 0}" })
            append(", \"notExecuted\": ${notRun?.notExecuted} }, \"taskPassed\": ${ran.passed}, ")
        }
        append("\"statement\": ${Json.string(statement)} }")
    }

    companion object {

        private val NAMING = listOf("--tests ", "-Dtest=", "-Dit.test=")

        private const val VERIFIES_NOTHING = "This does not verify the change."

        /** Ends each sentence of a run: a task that passed says nothing of the others, nor of a later edit. */
        const val ONE_TASK = "This speaks for one test task and the code it was started on."

        /** A filter of its own kind, as each host names it. */
        const val DRY_RUN = "a dry run, which executes no test"

        fun ofRun(run: Run, noted: Noted): RunStatus {
            // On the test JVMs' word only where the record is whole and none of them left out a class.
            val saidFull = run.leftNothingOut || noted.outcome == AgentContract.RUN_FULL && (noted.plainLeftOut ?: 0) == 0
            val selects = run.kind == LastRun.SELECT || run.kind == LastRun.COMPLEMENT
            val mode = if (run.kind != LastRun.SELECT) null else if (run.optimistic) Strictness.OPTIMISTIC.token() else noted.mode
            val kind = when {
                run.filter != null -> Kind.FILTERED
                !selects || saidFull -> Kind.FULL_RUN
                mode != null -> Kind.BYPASS
                run.kind == LastRun.COMPLEMENT -> Kind.COMPLEMENT
                else -> Kind.SAFE_SELECTION
            }
            val bypass = mode.takeIf { kind == Kind.BYPASS }
            // The host's word for a filter may hold what somebody typed.
            val filter = run.filter?.let(::oneLine)
            val passed = kind.verifies && !run.taskFailed && !run.beside && run.failures == 0 && run.incomplete.isEmpty()
            return RunStatus(kind, bypass, filter, Ran(noted.notRun, passed), sentence(kind, bypass, filter, run, noted))
        }

        private fun sentence(kind: Kind, bypass: String?, filter: String?, run: Run, noted: Noted): String {
            val ran = ran(run)
            val leftOut = noted.notRun?.leftOut.orEmpty()
            fun left(reason: Reason) = leftOut[reason] ?: 0
            val told = when (kind) {
                Kind.FULL_RUN -> "Full run: $ran."
                Kind.FILTERED -> "Filtered run ($filter): $ran; the task's other tests did not run. $VERIFIES_NOTHING"
                Kind.SAFE_SELECTION -> "Safe selection: $ran; " + when {
                    noted.plainLeftOut != null -> "${were(noted.plainLeftOut, "class", "classes")} left out, as no change since the map reaches them."
                    noted.notRun == null -> "how many were left out could not be counted."
                    else -> "${were(left(Reason.NO_CHANGE_REACHES), "other")} left out, as no change since the map reaches them."
                }
                Kind.BYPASS -> "BYPASS ($bypass): $ran; " +
                    (if (noted.notRun == null) "how many the safe rule runs were left out could not be counted."
                    else "left out are ${count(left(Reason.LOOSENED), "test")} the safe rule runs.") + " $VERIFIES_NOTHING"
                Kind.COMPLEMENT -> "Complement run: $ran; it left out what a selecting run had run at this commit. By itself this does not verify the change."
                Kind.NOT_SELECTABLE -> error("only a query answers so")
            }
            val notExecuted = noted.notRun?.notExecuted ?: 0
            return listOfNotNull(
                told,
                if (LastRun.SOURCE_NOT_COMPILED !in run.incomplete) null else "It ran without a change to a source that nothing has compiled. $VERIFIES_NOTHING",
                if (notExecuted == 0) null else "${count(notExecuted, "selected test")} did not execute: disabled, never reached, or under a set-up that failed.",
                ONE_TASK,
            ).joinToString(" ")
        }

        private fun ran(run: Run): String {
            val ran = if (run.executed == 0) "no test ran" else "${count(run.executed, "test")} ran"
            return when {
                run.failures > 0 -> "$ran with ${count(run.failures, "failure")}"
                run.incomplete.isNotEmpty() && run.executed == 0 -> "what ran is not known (${run.incomplete.distinct().joinToString()})"
                run.incomplete.isNotEmpty() -> "$ran, and a failure may be missing here (${run.incomplete.distinct().joinToString()})"
                run.taskFailed -> "$ran, and the task failed"
                run.beside -> "$ran, while another build ran the task too"
                run.executed == 0 -> ran
                // Such a test started, and says nothing of the change.
                run.aborted == run.executed -> "$ran, and an assumption ended ${if (run.aborted == 1) "it" else "each of them"}"
                run.aborted > 0 -> "$ran: ${run.executed - run.aborted} passed, and an assumption ended ${run.aborted}"
                else -> "$ran and passed"
            }
        }

        /** What a query says: nothing ran, whatever it lists. */
        fun ofQuery(answer: QueryReport.Answer, filter: String?): RunStatus {
            val kind = when {
                !answer.selectable -> Kind.NOT_SELECTABLE
                filter != null -> Kind.FILTERED
                answer.fullRun -> Kind.FULL_RUN
                answer.mode != Strictness.SAFE.token() -> Kind.BYPASS
                else -> Kind.SAFE_SELECTION
            }
            val bypass = answer.mode.takeIf { kind == Kind.BYPASS }
            val selected = "${answer.tests.size} of ${count(answer.known, "known test")} would run" +
                if (answer.incompleteReasons.isEmpty()) "." else ", and more may."
            val would = when (kind) {
                Kind.NOT_SELECTABLE, Kind.FULL_RUN -> "Every test would run."
                Kind.FILTERED -> "The run would be filtered (${oneLine(filter!!)}), so it would leave out more than this answer says. $VERIFIES_NOTHING"
                Kind.BYPASS -> "BYPASS ($bypass): $selected The mode leaves out tests the safe rule runs."
                else -> selected
            }
            return RunStatus(kind, bypass, filter?.let(::oneLine).takeIf { kind == Kind.FILTERED }, null, "$NOTHING_RAN $would")
        }

        const val NOTHING_RAN = "Nothing has run yet."

        private fun count(of: Int, one: String, many: String = "${one}s") = "$of ${if (of == 1) one else many}"

        private fun were(of: Int, one: String, many: String = "${one}s") = "${count(of, one, many)} ${if (of == 1) "was" else "were"}"

        private fun oneLine(text: String) = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
    }
}
