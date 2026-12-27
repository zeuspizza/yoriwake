"""
What a sweep will cost before it starts, and what it cost after. Neither is a stop or a
cap: the cost follows from the sample rules, and this only says what it is.

PROJECTION, per project, from its last results file (or its qualification run when it has none):
fixed work -- the first build and the capture, both recording, the baseline with what repeats it
still needs and the preflight -- plus each planned row at a per-row cost:

  timed row           the compile gate, the selected arm and the full arm
  untimed, forced     the gate and the selected arm, which ran everything and is the ground truth;
                      so is one that narrowed and left out nothing (`run.own_full_arm`)
  untimed, narrowed   the gate, the selected arm, and the full arm -- under `--ground-truth auto`
                      the complement instead, and under `check` the complement as well, priced at
                      what earlier rows' complements cost, else at the full arm

The gate is a row's `gate_seconds` (compile and rejected draws); until rows record it, one
corpus-wide estimate per row, the same for every project: `UNRECORDED_ROW_SECONDS`. A row's
`followup_seconds` -- the re-runs a missed failure triggers -- is never in either figure: re-runs
happen only on rows that missed, so pricing them would charge a project for missing. Stalls are a
term of their own: a project whose earlier rows stalled is said to have, never averaged in.

A PAIRED ISOLATED ARM (`--isolated`) is priced on top: one more recording, with a fresh test JVM
per class, and per row the gate, the question whether the change forces a full run, and the
selected arm where it does not. Its ground truth is the shared row's, so no full arm.

EDIT BY EDIT (`edit_seconds`), for an edit the last full sweep measured: what it cost then, less the
runs today's rules leave out. `shard.py` fills its slices with these and `chain_seconds` orders the
projects by the longest of them.

REPORT, after the sweep, from the results files it wrote: hours per family (the row's `kind`) and
per row where a miss was possible, per project and in total, split by `ground_truth` and `timed`.

    python bench/cost.py --project grpc-java --limit 16 --timing-cap 8
    python bench/cost.py --project grpc-java --limit 16 --recall-only --isolated
    python bench/cost.py --report bench/results/ktlint.json
"""

import argparse
from collections import defaultdict
import json
import os
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import assert_recall  # noqa: E402  (which rows a miss was possible on, defined once)
import run  # noqa: E402

# THE GATE BEFORE ROWS RECORD IT, one estimate for the whole corpus:
# over the 0.1 sweep's 31 shared files, a row's wall clock beyond its recorded arms was 34 s in the
# median file. The pooled 72 s carries iceberg's timed-out row and three stalled projects, which
# this tool prices as stalls, not as the per-row cost.
UNRECORDED_ROW_SECONDS = 34.0
ANSWERED = ("checked", "no-effect")

# AN ISOLATED RECORDING OVER A SHARED ONE, in seconds of the same project: 1.9 times in the median
# and 5.6 at most, over 22 projects recorded both ways on one 10-core machine with 10 forks. A
# runner has fewer cores, so the high figure is what a plan allows for, and a recording is given
# the time its job has left, not this estimate.
ISOLATED_RECORDING_RATIO = 1.9
ISOLATED_RECORDING_RATIO_HIGH = 5.6


# An edit whose build hangs is killed after this long without a sign of life (`process.run`).
STALLED_SECONDS = 600.0
# What a slice costs before its first edit: checkout, JDKs, cache restore and unpacking the record's
# state, 2 to 5 minutes in sweep run 40826752236.
SETUP_SECONDS = 300.0


def _median(values, default):
    values = [v for v in values if isinstance(v, (int, float))]
    return statistics.median(values) if values else default


def row_cost(row):
    """What one row cost in seconds: its gate and every arm it ran, never its follow-up re-runs."""
    gate = row.get("gate_seconds")
    return ((gate if isinstance(gate, (int, float)) else UNRECORDED_ROW_SECONDS)
            + ((row.get("ordered") or {}).get("seconds") or 0)
            + sum(row.get(arm) or 0 for arm in ("selected_seconds", "full_seconds",
                                                 "complement_seconds")))


def _gate(row):
    gate = row.get("gate_seconds")
    return gate if isinstance(gate, (int, float)) else UNRECORDED_ROW_SECONDS


def ran_all(row):
    """Whether an untimed run of this edit's selected arm would be its own full arm, as far as an
    earlier row says: it forced, or its record left out no test. That the arm ran every test of the
    unmodified suite too is the row's own check; here it only prices."""
    if row.get("full_arm_skipped") or row.get("decision_outcome") == "full-run":
        return True
    return (row.get("decision_outcome") == "narrowed" and bool(row.get("decision_rows"))
            and row.get("decision_included") == row.get("decision_rows"))


def ordered_seconds(row):
    """What the run in fail-fast order adds to an edit, as far as an earlier row says: its selected arm
    again where that narrowed and the edit broke a test."""
    if row.get("decision_outcome") != "narrowed" or not row.get("induced"):
        return 0.0
    return row.get("selected_seconds") or 0.0


def edit_seconds(row, both_arms=False, paired=()):
    """`(shared arm, paired arms)`: what this edit costs its slice today, from the last sweep's rows.

    `paired` holds one `(that arm's row or None, whether the edit is only asked)` per paired arm. The
    shared arm pays the gate, the selected arm and, unless that ran everything or with `both_arms`, the full arm. A
    paired one pays the gate and the question, about another gate, and its selected arm unless the
    change forces or the edit is only asked."""
    if row.get("status") == "stalled":
        return _gate(row) + STALLED_SECONDS, 0.0
    selected, full = row.get("selected_seconds") or 0, row.get("full_seconds")
    shared = _gate(row) + selected
    if both_arms or not ran_all(row):
        shared += selected if full is None else full
    beside = 0.0
    for other, asked in paired:
        beside += 2 * _gate(other or row)
        if not asked and (other or row).get("decision_outcome") != "full-run":
            ran = (other or {}).get("selected_seconds")
            beside += selected if ran is None else ran
    return shared, beside


def record_seconds(data, recordings=()):
    """A record job's work: the first build, the recording and the baseline with its repeats, the
    preflight, the compile gate of every edit it accepts, and each paired arm's recording."""
    unit = per_row(data)
    suite = data.get("baseline_seconds") or unit["full"]
    capture = data.get("capture_seconds") or suite
    built = ((data.get("first_build") or {}).get("seconds") or {}).values()
    return (SETUP_SECONDS + (sum(built) or capture) + capture
            + suite * baseline_runs(data.get("baseline_repeats")) + unit["selected"]
            + unit["gate"] * len(data.get("mutations") or [])
            + sum((arm or {}).get("capture_seconds") or 0 for arm in recordings))


def baseline_runs(repeats):
    """How many suite runs a record job adds to its first build and its recording, which answer for
    the already-failing set too."""
    return max(1, (repeats or run.DEFAULT_BASELINE_REPEATS) - 2)


def per_row(data, forced_share_without_rows=1.0):
    """The per-row seconds the projection prices with, from a results file's answered rows."""
    rows = [r for r in data.get("mutations") or [] if r.get("status") in ANSWERED]
    suite = data.get("baseline_seconds") or 0
    full = _median([r.get("full_seconds") for r in rows], suite)
    return {
        "gate": _median([r.get("gate_seconds") for r in rows], UNRECORDED_ROW_SECONDS),
        "selected": _median([r.get("selected_seconds") for r in rows], suite),
        "full": full,
        "complement": _median([r.get("complement_seconds") for r in rows], full),
        "forced_share": (sum(1 for r in rows if ran_all(r) or r.get("decision_outcome") != "narrowed")
                         / len(rows)
                         if rows else forced_share_without_rows),
        "stalled_rows": sum(1 for r in data.get("mutations") or [] if r.get("status") == "stalled"),
    }


def project(data, rows, timing_cap=None, recall_only=False, ground_truth="full",
            forced_share_without_rows=1.0):
    """One project's projected hours for a sweep of `rows` rows under these rules."""
    unit = per_row(data, forced_share_without_rows)
    suite = data.get("baseline_seconds") or unit["full"]
    # The shared arm's first build records like the capture, and takes about as long; one that
    # fails is built again, which this leaves out.
    fixed = (2 * (data.get("capture_seconds") or suite)
             + suite * baseline_runs(data.get("baseline_repeats")) + unit["selected"])
    timed = 0 if recall_only else rows if timing_cap is None else min(timing_cap, rows)
    untimed = rows - timed
    # `check` runs both the full arm and the complement on an untimed narrowed row.
    truth = (unit["complement"] if ground_truth == "auto"
             else unit["full"] + (unit["complement"] if ground_truth == "check" else 0))
    timed_row = unit["gate"] + unit["selected"] + unit["full"]
    untimed_row = (unit["gate"] + unit["selected"]
                   + (1 - unit["forced_share"]) * truth)
    seconds = fixed + timed * timed_row + untimed * untimed_row
    return {"rows": rows, "timed_rows": timed, "hours": round(seconds / 3600, 2),
            "fixed_hours": round(fixed / 3600, 2),
            "timed_row_minutes": round(timed_row / 60, 1),
            "untimed_row_minutes": round(untimed_row / 60, 1),
            "stalled_rows_before": unit["stalled_rows"]}


def isolated_arm(data, rows, forced_share_without_rows=0.0):
    """What a paired isolated arm adds to one project's sweep of `rows` rows.

    The recording is priced from the shared one by the measured ratios. A row pays the gate twice
    (the compile, and the question whether the change forces a full run, which starts no test) and
    its selected arm when the answer is no. How many rows force under an isolated map is what the
    arm measures, so without a share every row is priced as running its selected arm.
    """
    unit = per_row(data, forced_share_without_rows)
    suite = data.get("baseline_seconds") or unit["full"]
    shared = data.get("capture_seconds") or suite
    forced = forced_share_without_rows
    row = 2 * unit["gate"] + (1 - forced) * unit["selected"]
    recording, high = (shared * ISOLATED_RECORDING_RATIO, shared * ISOLATED_RECORDING_RATIO_HIGH)
    return {"rows": rows, "row_minutes": round(row / 60, 1),
            "recording_minutes": round(recording / 60, 1),
            "recording_minutes_high": round(high / 60, 1),
            "hours": round((recording + rows * row) / 3600, 2),
            "hours_high": round((high + rows * row) / 3600, 2)}


def from_qualification(seconds):
    """A stand-in results header for a project swept never: every arm one qualification run."""
    return {"capture_seconds": seconds, "baseline_seconds": seconds, "mutations": []}


def report(data):
    """What a finished file cost, per family and per row where a miss was possible."""
    rows = [r for r in data.get("mutations") or [] if r.get("status") in ANSWERED]
    hours = sum(row_cost(r) for r in rows) / 3600
    possible = sum(1 for r in rows if r.get("status") == "checked"
                   and assert_recall.narrowed_at_all(r))
    families, split = defaultdict(float), defaultdict(float)
    for row in rows:
        families[row.get("kind") or "unknown"] += row_cost(row) / 3600
        split[f"{row.get('ground_truth') or 'full'}/"
              f"{'timed' if row.get('timed') else 'untimed'}"] += row_cost(row) / 3600
    return {"project": data.get("project"), "rows": len(rows), "hours": round(hours, 2),
            "miss_possible_rows": possible,
            "hours_per_miss_possible_row": round(hours / possible, 2) if possible else None,
            "hours_per_family": {k: round(v, 2) for k, v in sorted(families.items())},
            "hours_by_ground_truth_and_timing": {k: round(v, 2) for k, v in sorted(split.items())},
            "followup_hours_left_out": round(sum(r.get("followup_seconds") or 0
                                                 for r in rows) / 3600, 2)}


def total(reports):
    """The corpus line: hours and hours per miss-possible row over every project's report."""
    hours = sum(r["hours"] for r in reports)
    possible = sum(r["miss_possible_rows"] for r in reports)
    return {"projects": len(reports), "hours": round(hours, 2), "miss_possible_rows": possible,
            "hours_per_miss_possible_row": round(hours / possible, 2) if possible else None}


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--project", nargs="+", default=[], help="project names to project")
    parser.add_argument("--limit", type=int, default=16)
    parser.add_argument("--timing-cap", type=int, default=None)
    parser.add_argument("--recall-only", action="store_true")
    parser.add_argument("--ground-truth", choices=run.GROUND_TRUTH_MODES, default="full")
    parser.add_argument("--isolated", action="store_true",
                        help="also project what a paired isolated arm adds")
    parser.add_argument("--report", nargs="+", default=[], help="results files to report on")
    args = parser.parse_args(argv)
    for name in args.project:
        path = os.path.join(run.RESULTS, f"{name}.json")
        with open(path, encoding="utf-8") as handle:
            data = json.load(handle)
        print(json.dumps({"project": name, **project(data, args.limit, args.timing_cap,
                                                     args.recall_only, args.ground_truth)}))
        if args.isolated:
            print(json.dumps({"project": name, "isolated_arm": isolated_arm(data, args.limit)}))
    reports = []
    for path in args.report:
        with open(path, encoding="utf-8") as handle:
            reports.append(report(json.load(handle)))
        print(json.dumps(reports[-1]))
    if reports:
        print(json.dumps({"total": total(reports)}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
