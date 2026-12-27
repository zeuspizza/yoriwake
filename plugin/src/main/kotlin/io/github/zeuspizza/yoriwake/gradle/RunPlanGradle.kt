package io.github.zeuspizza.yoriwake.gradle

import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.CheckedOut
import io.github.zeuspizza.yoriwake.gradle.change.ChangeDetection.CommitScan
import org.gradle.api.InvalidUserDataException

/** [RunPlan.resolve] for this invocation's [settings], each flag named as it is passed, `-P<name>`. */
internal fun runPlan(
    settings: Settings,
    widening: () -> RunPlan.Widening,
    scan: (String) -> CommitScan,
    fullRunBranches: List<String> = emptyList(),
    checkedOut: () -> CheckedOut = { error("the branch was asked for with no branch listed") },
    scheduled: () -> String? = { null },
): RunPlan = invalidUserData {
    RunPlan.resolve(
        RunPlan.Asked(settings.select, settings.observe, settings.complement, settings.fullRun),
        { "-P$it" }, widening, scan, fullRunBranches, checkedOut, scheduled,
    )
}

/** Whether a run with [settings] works out what a change reaches: it selects, or records what selecting would do. */
internal fun judgesChanges(settings: Settings): Boolean = settings.select || settings.observe

/** Refuses a trial asked for beside a selecting or an observing run: a trial records every test. */
internal fun refuseTrialBesideSelection(settings: Settings) {
    if (judgesChanges(settings)) {
        throw InvalidUserDataException(
            "[yoriwake] a trial runs every test and records it, so it does not take " +
                "-P${Settings.SELECT} or -P${Settings.OBSERVE}; run it without them."
        )
    }
}

/** [RunPlan.fullRunBranches] for the extension's `fullRunBranches`. */
internal fun fullRunBranches(declared: List<String>, owner: String): List<String> = invalidUserData {
    RunPlan.fullRunBranches(declared, owner, "fullRunBranches.add(\"main\")")
}

private fun <T> invalidUserData(block: () -> T): T =
    try {
        block()
    } catch (rejected: RunPlan.Rejected) {
        throw InvalidUserDataException(rejected.message.orEmpty())
    }
