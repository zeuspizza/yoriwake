"""
The ordered run of a sweep's row: how much sooner a selecting run shows its first failure with
`-Pyoriwake.failFastOrder`.

With `run.py --ordered`, a Gradle row whose selecting run narrowed and whose edit broke a test runs its
selected tests a second time, with the flag. It comes after the row's own runs and its re-runs of a
missed test, on the same edited tree and from the same map, so nothing the row says of selection can
depend on it. A time is counted within one run, from the start of its first test class, set-up included, to
the end of the first test that failed of those the edit broke. Neither figure holds the start of the build
or of the first test JVM. The ordered run is always the later one, on a warmer machine.

Gradle itself runs the classes first that failed in the task's last run, which it finds in the task's
binary results. Every selecting run starts without them (`run.selecting_build`), this one too, or it would
be handed the edit's own failures first, whatever the flag does.

EVERYTHING IT FINDS IS IN THE ROW'S `ordered`, which no recall reader opens. An edit's failure this run
does not show is an order's doing, not a selection's: it is `not_shown`, never a missed test. A failure
that only this run had, and that neither the edit nor the unmodified suite explains, is in
`failed_only_ordered`: a test that fails by the order it runs in.
"""

import statistics

import sweep_data

# SettingNames.FAIL_FAST_ORDER, pinned by test_module_contract.py.
FLAG = "-Pyoriwake.failFastOrder"
# The plugin's line on a run asked for the order (SelectionSummary.order), pinned there too.
ORDERED_LINE, OFF_LINE = " fail-fast order: ", " fail-fast order off: "

RAN = "ran"
# The build ended at the project's own time limit, so what it holds is a part of a run.
TIMED_OUT = "timed-out"
FAIL_FAST = "fail-fast"
# An ordered run ends by this much of its slice, or is killed: the job ends at six hours, and its rows are
# uploaded when its measuring step ends. The isolated and budget passes come after it. A slice is cut for
# 90 minutes of rows, so few come near.
LATEST_SECONDS = 180 * 60


def is_for(paired, broken, decisions):
    """Whether a row is one the run is for: the shared arm's, narrowed, and its edit broke a test."""
    return (not paired and bool(broken)
            and ((decisions or {}).get("notes") or {}).get("outcome") == "narrowed")


def why_not(maven, tree_restored, elapsed, selected_seconds, timed_out=False):
    """Why a row the run is for does not run it, or None."""
    if maven:
        return "a Maven project, whose reports give no test's time"
    if tree_restored:
        return "the row's re-runs took its edit back"
    if timed_out:
        return "the selecting run ended at the project's own time limit, so there is no whole run to compare with"
    if elapsed + 2 * (selected_seconds or 0) > LATEST_SECONDS:
        return "no time left in the job"
    return None


def field(wanted, why, execute):
    """`{"ordered": ...}` for the row, or nothing for a row the run is not for. `execute` makes the run:
    the row's own answers are made already, so whatever it raises is said in the field. A slice that
    died there would lose the row, and every one after it."""
    if not wanted:
        return {}
    if why:
        return {"ordered": {"status": "not-run", "why": why}}
    try:
        return {"ordered": execute()}
    except (Exception, SystemExit) as error:  # noqa: BLE001 -- a map that cannot be put back exits
        print(f"    the ordered run failed: {type(error).__name__}: {error}", flush=True)
        return {"ordered": {"status": "failed", "why": type(error).__name__}}


def order_said(log_path, task_path):
    """`fail-fast` when the plugin says it ordered the task's tests, else its reason; None when it
    says neither."""
    opener = f"[yoriwake] :{task_path.lstrip(':')}"
    said = None
    try:
        with open(log_path, encoding="utf-8", errors="replace") as handle:
            for line in handle:
                if line.startswith(opener + ORDERED_LINE):
                    said = FAIL_FAST
                elif line.startswith(opener + OFF_LINE):
                    said = "off: " + line[len(opener + OFF_LINE):].strip()
    except OSError:
        return None
    return said


def first_failure_seconds(times, key, broken):
    """Seconds from the first test class's start to the end of the first of `broken` to fail, over every test
    JVM; None when none of them failed. `times` is `sweep_data.read_test_times`'s, `key` names a test as
    `broken` does."""
    ends = [end for test, _, end in times if test[-1] == "FAILURE" and key(test) in broken]
    return round((min(ends) - min(start for _, start, _ in times)) / 1000, 3) if ends else None


def compare(default, ordered, broken, known, key, said, seconds):
    """The row's `ordered` field from both runs' times. `broken` are the tests the edit broke, `known`
    every failure of the edit's or of the unmodified suite's."""
    if not default or not ordered:
        return {"status": "no-times", "order": said, "seconds": seconds}

    def ran(times):
        return {key(test) for test, _, _ in times if test[-1] != sweep_data.CLASS_TIME}

    def all_failed(times):
        return {key(test) for test, _, _ in times if test[-1] == "FAILURE"}

    def failed(times):
        return all_failed(times) & broken

    def names(tests):
        return sorted(f"{cls}::{name}" for cls, name in tests)

    return {"status": RAN, "order": said, "seconds": seconds,
            "first_failure_seconds": {"default": first_failure_seconds(default, key, broken),
                                      "ordered": first_failure_seconds(ordered, key, broken)},
            # The same tests run, whatever their order: anything here is a defect or a flaky name.
            "ran_only_default": names(ran(default) - ran(ordered)),
            "ran_only_ordered": names(ran(ordered) - ran(default)),
            # Failures of the edit one order shows and the other does not.
            "not_shown": names(failed(default) - failed(ordered)),
            "shown_only_ordered": names(failed(ordered) - failed(default)),
            # And those of neither the edit nor the unmodified suite.
            "failed_only_ordered": names(all_failed(ordered) - all_failed(default) - broken - known)}


def figure(files):
    """The sweep's figure over the merged results files, `{project: data}`: `sweep.json`'s `ordered`.

    Only the rows the plugin says it ordered, whose two runs held the same tests and both failed one the
    edit broke, are timed. The ratio is a row's ordered time over its default one, None where the default one is 0."""
    asked, not_run, orders = 0, {}, {}
    timed, not_shown, shown, unexplained, differ, timed_out = [], {}, {}, {}, {}, {}
    for project, data in sorted(files.items()):
        for row in data.get("mutations") or []:
            block = row.get("ordered")
            if not isinstance(block, dict):
                continue
            asked += 1
            if block.get("status") == TIMED_OUT:
                timed_out[project] = timed_out.get(project, 0) + 1
                continue
            if block.get("status") != RAN:
                reason = " ".join(filter(None, (block.get("status"), block.get("why") and f"({block['why']})")))
                not_run[reason] = not_run.get(reason, 0) + 1
                continue
            said = block.get("order") or "not said"
            orders[said] = orders.get(said, 0) + 1
            for field, into in (("not_shown", not_shown), ("shown_only_ordered", shown),
                                ("failed_only_ordered", unexplained)):
                if block.get(field):
                    into.setdefault(project, []).append([row["target"], block[field]])
            if block.get("ran_only_default") or block.get("ran_only_ordered"):
                differ.setdefault(project, []).append(row["target"])
                continue
            first = block.get("first_failure_seconds") or {}
            if said == FAIL_FAST and None not in (first.get("default"), first.get("ordered")):
                timed.append((project, first["default"], first["ordered"]))
    ratios = [after / before for _, before, after in timed if before > 0]
    return {"rows": asked, "not_run": dict(sorted(not_run.items())), "timed_out": timed_out, "orders": dict(sorted(orders.items())),
            "timed_rows": len(timed), "timed_projects": len({project for project, _, _ in timed}),
            "default_seconds_median": _median([before for _, before, _ in timed]),
            "ordered_seconds_median": _median([after for _, _, after in timed]),
            "ratio_median": _median(ratios),
            "sooner": sum(1 for _, before, after in timed if after < before),
            "later": sum(1 for _, before, after in timed if after > before),
            "not_shown": not_shown, "shown_only_ordered": shown,
            "failed_only_ordered": unexplained, "ran_other_tests": differ}


def _median(values):
    return round(statistics.median(values), 3) if values else None
