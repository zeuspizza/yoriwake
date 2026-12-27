"""Cuts a project's accepted target list into slices, each one CI job of both arms.

With `--isolated` each slice also measures its rows a second time against an isolated map, and with
`--budget` against one recorded within an isolated-capture budget: each adds its cost to a row. With
`--ordered` an edit that narrowed and broke a test runs its selected tests once more, in fail-fast order
(`ordered_run.py`): priced at that edit's selected arm in the last sweep, else at the project's usual one.

A paired arm only ASKS what an edit would select, and runs no test, where the edit broke none under
the shared map: it cannot show a miss there (`run.asked_only`). Two exceptions run as before, and
the list names them in `paired_always_run`, per arm: one edit a project, the first the last sweep's
arm narrowed, so that each arm still shows that selecting with its map works; and every edit of a
project where the last sweep's rows hold tests only the test JVM keeps (`JVM_ONLY_RULES`), which the
answer does not count. An arm without results in the last sweep to say so runs every edit.

`disagreed_before` names the edits whose selected and full arm disagreed on a test in one of the last
two sweeps: they run both again (`run.own_full_arm`).

Each slice holds at most 90 minutes of projected rows, plus its fixed cost: the job's setup, and
the warm-up run only when the slice times a row (`run.slice_times_a_row`). A row longer than that
gets a slice of its own; one that cannot fit a job's six-hour limit at all is refused.

Rows are priced in runner seconds. From the last full sweep's rows for this project (`--last-sweeps`),
which runners measured, so they are not scaled again: each edit
at its own cost there under today's rules (`cost.edit_seconds`), one it did not measure at the
project's median. Else from this record job's own header, a runner's baseline, with every untimed
row priced as one that narrows and so runs both arms and every paired arm; else from the
qualification table, which is local seconds scaled by `--factor`.

WHY 90 MINUTES. Smaller slices pack the account's 20 concurrent jobs tighter, so a
sweep ends sooner, but each slice pays its setup and a wait for a runner. Replaying sweep run
40826752236's measured jobs on 20 slots, with each project's slices following its own record job,
a 90-minute cut ended 20 minutes after a 60-minute one, on 71 fewer runner minutes and fewer jobs.
The 3-hour cut it replaces priced an untimed row at one arm and scaled runner seconds by the factor
a second time: in that run one kafka slice ran 308 minutes.

    python3 bench/shard.py bench/logs/demo/accepted.json --factor 1.5 \
        --last-sweeps last-sweeps

Writes `slices`, `paired_always_run` and `disagreed_before` into the accepted list and prints the shard numbers as a JSON list.
"""

import argparse
import json
import os
import statistics
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import cost  # noqa: E402
import last_sweeps  # noqa: E402
import run  # noqa: E402
import sweep_corpus  # noqa: E402

BUDGET_SECONDS = 90 * 60
JOB_LIMIT_SECONDS = 6 * 3600
SETUP_SECONDS = cost.SETUP_SECONDS
# The rules of a decision record only the test JVM applies, so the explain task's count lacks the
# tests they keep.
JVM_ONLY_RULES = ("class-runs-whole", "class-granularity", "depended-on", "always-run",
                  "declares-changed-path")


def row_costs(unit, count, factor):
    """Seconds per accepted position: a timed row runs both arms, an untimed one may not."""
    return [round(60 * factor * (unit["timed_row_minutes"] if position < unit["timed_rows"]
                                 else unit["untimed_row_minutes"]), 1)
            for position in range(count)]


def always_run(targets, arms, shared):
    """`{arm: [target, kind, index]}`: the one edit each paired arm runs whatever it broke, from the
    last sweep's results files, `arms` by arm and `shared`. An arm not named runs every edit: one that
    has no file there (None), and all of a project whose rows hold tests only the test JVM keeps."""
    rows = [row for data in (shared, *arms.values()) for row in (data or {}).get("mutations") or []]
    if not targets or any(
            (row.get("rule_counts") or {}).get(rule) for row in rows for rule in JVM_ONLY_RULES):
        return {}
    listed = [(label, kind, index) for _, kind, index, label in targets]
    named = {}
    for arm, data in arms.items():
        if data is None:
            continue
        narrowed = [run.row_key(row) for row in data.get("mutations") or []
                    if row.get("decision_outcome") == "narrowed"]
        named[arm] = list(next((key for key in narrowed if key in listed), listed[0]))
    return named


def disagreed_before(targets, sweeps):
    """The accepted edits, as `[target, kind, index]`, whose selected arm passed a test its full arm
    failed in one of `sweeps`, the shared files of the last ones. Both arms' answers, never a miss."""
    before = {run.row_key(row) for data in sweeps for row in (data or {}).get("mutations") or []
              if "target" in row and row.get("ran_but_passed")}
    return [[label, kind, index] for _, kind, index, label in targets if (label, kind, index) in before]


def from_last_sweeps(directory, name, targets, arms, recall_only, timing_cap, ordered=False):
    """`(rules, prices)` of a project's accepted edits from the last sweeps' results: the fields the
    slices run by, and `edit_costs`, None where the last sweep measured none of these edits."""
    shared = last_sweeps.load(directory, name)
    beside = {arm: last_sweeps.load(directory, name, arm=arm) for arm in arms}
    rules = {"paired_always_run": always_run(targets, beside, shared),
             "disagreed_before": disagreed_before(targets, [
                 last_sweeps.load(directory, name, back) for back in range(1, last_sweeps.SWEEPS + 1)])}
    return rules, edit_costs(targets, shared, beside, rules, recall_only, timing_cap, ordered)


def edit_costs(targets, shared, arms, rules, recall_only, timing_cap, ordered=False):
    """`(what the slice must hold, with what it may leave out)` per accepted edit: the shared arm, and the
    paired arms and the ordered run beside it, in seconds per accepted edit from the last sweep's files, an
    edit they lack at the median of those they hold; None where they hold none."""
    def by_key(data):
        return {run.row_key(row): row for row in (data or {}).get("mutations") or [] if "target" in row}
    rows, beside = by_key(shared), {arm: by_key(data) for arm, data in arms.items()}
    prices = []
    for position, (_, kind, index, label) in enumerate(targets, 1):
        key = (label, kind, index)
        row = rows.get(key)
        prices.append(None if row is None else cost.edit_seconds(
            row, run.is_timed(position, recall_only, timing_cap) or list(key) in rules["disagreed_before"],
            [(others.get(key), run.asked_only(rules["paired_always_run"].get(arm), row, key))
             for arm, others in beside.items()]))
        if ordered and row is not None:
            prices[-1] = (prices[-1][0], prices[-1][1] + cost.ordered_seconds(row))
    known = [price for price in prices if price is not None]
    if not known:
        return None
    usual = tuple(statistics.median(price[part] for price in known) for part in (0, 1))
    prices = [price or usual for price in prices]
    return [round(own, 1) for own, _ in prices], [round(own + more, 1) for own, more in prices]


def plan(costs, overhead, budget=BUDGET_SECONDS, required=None):
    """Contiguous `[start, end)` slices in list order, each holding rows within `budget` where a row
    allows it; `overhead` is the most a slice adds to its rows. A row too long for a job at all is
    refused: no slicing can measure it.

    `required` is the part of each row's cost the job cannot do without, where `costs` holds more:
    a paired second pass stops itself when the job runs short, so only the first can refuse a row."""
    for position, seconds in enumerate(costs if required is None else required):
        if overhead + seconds > JOB_LIMIT_SECONDS:
            raise SystemExit(f"row {position} is projected at {seconds / 3600:.1f} h, which with the "
                             f"job's setup does not fit the 6 h job limit")
    slices, start, spent = [], 0, 0.0
    for position, seconds in enumerate(costs):
        if position > start and spent + seconds > budget:
            slices.append([start, position])
            start, spent = position, 0.0
        spent += seconds
    if start < len(costs):
        slices.append([start, len(costs)])
    return slices


def fixed_seconds(slices, warmup, recall_only, timing_cap):
    """Each slice's cost beyond its rows: the setup, and the warm-up when it times a row."""
    return [SETUP_SECONDS + (warmup if run.slice_times_a_row(start, end, recall_only, timing_cap)
                             else 0)
            for start, end in slices]


def pricing(name, sweeps, factor):
    """The results data rows are priced from, and the runner seconds per second of it."""
    last = last_sweeps.load(sweeps, name)
    if last:
        return last, 1.0
    try:
        with open(os.path.join(sweep_corpus.BENCH, "results", f"{name}.json"),
                  encoding="utf-8") as handle:
            return json.load(handle), 1.0
    except (OSError, ValueError):
        return cost.from_qualification(
            sweep_corpus.qualification_seconds(os.path.join(sweep_corpus.BENCH,
                                                            "qualification.txt"))[name]), factor


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("accepted")
    parser.add_argument("--factor", type=float, required=True,
                        help="runner seconds per local second, for the qualification table only")
    parser.add_argument("--isolated", action="store_true",
                        help="each slice also measures its rows against an isolated map")
    parser.add_argument("--budget", action="store_true",
                        help="each slice also measures its rows against a budgeted map")
    parser.add_argument("--ordered", action="store_true",
                        help="each slice also runs its narrowed edits that broke a test in fail-fast order")
    parser.add_argument("--last-sweeps", metavar="DIR",
                        help="the last full sweeps' results (last_sweeps.py fetch)")
    args = parser.parse_args(argv)
    with open(args.accepted, encoding="utf-8") as handle:
        accepted = json.load(handle)
    name = accepted["project"]
    last, factor = pricing(name, args.last_sweeps, args.factor)
    count = len(accepted["targets"])
    recall_only, timing_cap = bool(accepted.get("recall_only")), accepted.get("timing_cap")
    # Priced under the rules the recording job ran with, which the shards run with too. With no
    # answered rows to say how many force, every untimed row is priced as narrowing: both arms.
    unit = cost.project(last, count, timing_cap=timing_cap, recall_only=recall_only,
                        ground_truth=accepted.get("ground_truth") or "full",
                        forced_share_without_rows=0.0)
    warmup = factor * (last.get("baseline_seconds") or 0)
    shared = costs = row_costs(unit, count, factor)
    passes = int(args.isolated) + int(args.budget)
    if passes:
        paired = 60 * factor * cost.isolated_arm(last, count)["row_minutes"]
        costs = [round(seconds + passes * paired, 1) for seconds in shared]
    if args.ordered:
        # Which edits will narrow and break a test is not known without a last sweep: each may.
        again = factor * cost.per_row(last)["selected"]
        costs = [round(seconds + again, 1) for seconds in costs]
    # What the last sweep measured of each edit, where it did.
    rules, measured = from_last_sweeps(args.last_sweeps, name, accepted["targets"],
                                       [arm for arm in last_sweeps.ARMS if getattr(args, arm)],
                                       recall_only, timing_cap, args.ordered)
    accepted.update(rules)
    if measured:
        shared, costs = measured
    accepted["slices"] = plan(costs, SETUP_SECONDS + warmup, required=shared) if count else []
    for number, ((start, end), fixed) in enumerate(
            zip(accepted["slices"], fixed_seconds(accepted["slices"], warmup, recall_only,
                                                  timing_cap)), 1):
        print(f"slice {number}: rows {start + 1}-{end}, {sum(costs[start:end]) / 60:.0f} min of "
              f"rows and {fixed / 60:.0f} min fixed", file=sys.stderr)
    with open(args.accepted, "w", encoding="utf-8") as handle:
        json.dump(accepted, handle, indent=1)
    print(json.dumps(list(range(1, len(accepted["slices"]) + 1))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
