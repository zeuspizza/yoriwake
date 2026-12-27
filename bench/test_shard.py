"""Tests for `shard.py`: an accepted list is cut into contiguous slices that each fit a job.

Cases return a count of failed checks; one `test_*` entry point asserts.

    python3 bench/test_shard.py
"""

import contextlib
import io
import json
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import shard  # noqa: E402
import sweep_corpus  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def case_slices_are_contiguous_cover_the_list_and_fit_the_budget():
    """The budget is the slice's rows; its setup and warm-up come on top."""
    costs = [1000.0] * 25
    slices = shard.plan(costs, overhead=500.0, budget=10_000)
    failures = 0
    flat = [i for start, end in slices for i in range(start, end)]
    if flat != list(range(25)):
        failures += fail(f"slices do not cover the list in order: {slices}")
    for start, end in slices:
        if sum(costs[start:end]) > 10_000:
            failures += fail(f"slice {start}:{end} is over budget")
    if len(slices) != 3:
        failures += fail(f"10 rows of 1,000 s fit 10,000 s of rows; got {slices}")
    return failures


def case_a_row_too_long_for_any_job_is_refused():
    try:
        shard.plan([100.0, 30_000.0], overhead=0.0, budget=10_800)
    except SystemExit as refused:
        return 0 if "6 h" in str(refused) else fail(f"refused without naming the limit: {refused}")
    return fail("a row longer than a job's limit was planned")


def case_a_second_pass_never_refuses_a_row_the_first_pass_fits():
    # 5 h of the shared arm and 2 h of the paired one: the second pass stops itself in the job.
    slices = shard.plan([25_200.0], overhead=0.0, required=[18_000.0])
    failures = 0 if slices == [[0, 1]] else fail(f"slices: {slices}")
    try:
        shard.plan([30_000.0], overhead=0.0, required=[22_000.0])
    except SystemExit:
        return failures
    return failures + fail("a row whose first pass alone is over the job's limit was planned")


def case_a_row_over_the_budget_but_under_the_limit_gets_its_own_slice():
    slices = shard.plan([100.0, 12_000.0, 100.0], overhead=0.0, budget=10_800)
    return 0 if slices == [[0, 1], [1, 2], [2, 3]] else fail(f"slices: {slices}")


def case_a_row_over_the_default_budget_gets_its_own_slice():
    slices = shard.plan([600.0, 6000.0, 600.0], overhead=shard.SETUP_SECONDS)
    return 0 if slices == [[0, 1], [1, 2], [2, 3]] else fail(f"a 100-minute row: {slices}")


def _sliced(accepted, bench=None, sweeps=None, factor="3", isolated=False, budget=False, ordered=False):
    """`shard.py`'s slices and its per-slice costs for this list, with `bench` as the bench
    directory a record job's header and the qualification table are read from."""
    with tempfile.TemporaryDirectory() as root:
        path = os.path.join(root, "accepted.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(accepted, handle)
        saved = sweep_corpus.BENCH
        sweep_corpus.BENCH = bench or root
        err = io.StringIO()
        try:
            with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err):
                shard.main([path, "--factor", factor] + (["--isolated"] if isolated else [])
                           + (["--budget"] if budget else [])
                           + (["--ordered"] if ordered else [])
                           + (["--last-sweeps", sweeps] if sweeps else []))
        finally:
            sweep_corpus.BENCH = saved
        with open(path, encoding="utf-8") as handle:
            slices = json.load(handle)["slices"]
    minutes = [float(line.split(", ")[1].split()[0]) for line in err.getvalue().splitlines()]
    return slices, minutes


def _accepted(rows, **rules):
    return {"project": "kafka", "targets": [[f"A{i}.java", "body", i, f"A{i}"] for i in range(rows)],
            **rules}


def case_the_last_sweeps_rows_are_priced_as_runners_measured_them():
    """18-minute rows from the last full sweep: five to a 90-minute slice, the factor unused."""
    failures = 0
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "1"))
        rows = [{"status": "checked", "decision_outcome": "narrowed", "gate_seconds": 0,
                 "selected_seconds": 540, "full_seconds": 540}] * 21
        with open(os.path.join(root, "1", "kafka.json"), "w", encoding="utf-8") as handle:
            json.dump({"baseline_seconds": 360, "mutations": rows}, handle)
        slices, minutes = _sliced(_accepted(21, recall_only=True), sweeps=root)
    if len(slices) != 5 or any(m > 90 for m in minutes):
        failures += fail(f"21 rows of 18 minutes: {slices}, {minutes} min of rows")
    return failures


def case_a_record_header_alone_prices_every_untimed_row_at_both_arms():
    """No published rows: the record job's own baseline, a runner's, and no row assumed forced."""
    failures = 0
    with tempfile.TemporaryDirectory() as bench:
        os.makedirs(os.path.join(bench, "results"))
        with open(os.path.join(bench, "results", "kafka.json"), "w", encoding="utf-8") as handle:
            json.dump({"baseline_seconds": 720, "mutations": []}, handle)
        slices, minutes = _sliced(_accepted(21, recall_only=True), bench=bench)
    # The gate's corpus-wide estimate plus two 12-minute suite runs.
    if not minutes or any(abs(m / (end - start) - 24.6) > 0.1
                          for m, (start, end) in zip(minutes, slices)) or any(m > 90 for m in minutes):
        failures += fail(f"untimed rows from a 12-minute header: {slices}, {minutes} min of rows")
    return failures


def case_a_paired_isolated_arm_makes_each_row_dearer_and_the_slices_shorter():
    failures = 0
    with tempfile.TemporaryDirectory() as bench:
        os.makedirs(os.path.join(bench, "results"))
        with open(os.path.join(bench, "results", "kafka.json"), "w", encoding="utf-8") as handle:
            json.dump({"baseline_seconds": 720, "mutations": []}, handle)
        alone, _ = _sliced(_accepted(21, recall_only=True), bench=bench)
        slices, minutes = _sliced(_accepted(21, recall_only=True), bench=bench, isolated=True)
    # The shared row's 24.6 minutes, and two gates and one more 12-minute selected arm.
    if not minutes or any(abs(m / (end - start) - 37.7) > 0.5
                          for m, (start, end) in zip(minutes, slices)) or any(m > 90 for m in minutes):
        failures += fail(f"rows of both arms from a 12-minute header: {slices}, {minutes}")
    if not len(slices) > len(alone):
        failures += fail(f"both arms fit the slices of one: {slices}, {alone}")
    return failures


def case_a_budget_arm_beside_the_isolated_one_prices_a_third_pass():
    failures = 0
    with tempfile.TemporaryDirectory() as bench:
        os.makedirs(os.path.join(bench, "results"))
        with open(os.path.join(bench, "results", "kafka.json"), "w", encoding="utf-8") as handle:
            json.dump({"baseline_seconds": 720, "mutations": []}, handle)
        two, _ = _sliced(_accepted(21, recall_only=True), bench=bench, isolated=True)
        slices, minutes = _sliced(_accepted(21, recall_only=True), bench=bench, isolated=True,
                                  budget=True)
    # The isolated case's 37.7 minutes a row, and the same second pass once more.
    if not minutes or any(abs(m / (end - start) - 50.8) > 0.5
                          for m, (start, end) in zip(minutes, slices)) or any(m > 90 for m in minutes):
        failures += fail(f"rows of three passes from a 12-minute header: {slices}, {minutes}")
    if not len(slices) > len(two):
        failures += fail(f"three passes fit the slices of two: {slices}, {two}")
    return failures


def _edits(*minutes, **fields):
    """One narrowed row per price, broken tests and all, its selected and full arms half of it each."""
    return [{"target": f"T{n}", "kind": "body", "index": 0, "status": "checked", "induced": ["T::a"],
             "decision_outcome": "narrowed", "decision_included": 1, "decision_rows": 2,
             "gate_seconds": 0, "selected_seconds": 30 * price, "full_seconds": 30 * price, **fields}
            for n, price in enumerate(minutes)]


def _from_last(count, shared, targets=None, before=(), **arms):
    """The accepted list `shard.py` writes for `count` edits T0, T1, ... priced from these files;
    `before` are the shared rows of the sweep before the last."""
    with tempfile.TemporaryDirectory() as root:
        for back, arm, rows in ((1, "", shared), (2, "", before),
                                *((1, f".{arm}", rows) for arm, rows in arms.items())):
            os.makedirs(os.path.join(root, str(back)), exist_ok=True)
            with open(os.path.join(root, str(back), f"kafka{arm}.json"), "w", encoding="utf-8") as handle:
                json.dump({"baseline_seconds": 60, "mutations": rows}, handle)
        path = os.path.join(root, "accepted.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump({"project": "kafka", "recall_only": True, "targets":
                       targets or [[f"T{n}", "body", 0, f"T{n}"] for n in range(count)]}, handle)
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            shard.main([path, "--factor", "3", "--isolated", "--budget", "--last-sweeps", root])
        with open(path, encoding="utf-8") as handle:
            return json.load(handle)


def case_slices_are_filled_by_each_edits_own_cost():
    failures = 0
    whole = {"decision_outcome": "full-run"}
    forced = dict(isolated=_edits(*[0] * 9, **whole), budget=_edits(*[0] * 9, **whole))
    for minutes, count, expected, what in (
            ((80, 30, 30, 30), 4, [[0, 1], [1, 4]], "80, 30, 30 and 30 minutes"),
            ((30, 120, 30), 3, [[0, 1], [1, 2], [2, 3]], "one over the budget"),
            ((40, 40, 40), 5, [[0, 2], [2, 4], [4, 5]], "two without a price, at the median")):
        got = _from_last(count, _edits(*minutes), **forced)["slices"]
        if got != expected:
            failures += fail(f"edits of {what}: {got}, not {expected}")
    # The median of those priced, not the dearest.
    unmeasured, _ = shard.edit_costs([[None, "body", 0, f"T{n}"] for n in range(4)],
                                     {"mutations": _edits(5, 10, 85)}, {},
                                     {"paired_always_run": {}, "disagreed_before": []}, True, None)
    if unmeasured != [300.0, 600.0, 5100.0, 600.0]:
        failures += fail(f"an edit without a price: {unmeasured}")
    # A timed edit runs both arms though it left nothing out; the untimed one after the cap once.
    whole = {"mutations": _edits(10, 10, decision_included=2)}
    own, _ = shard.edit_costs([["T0", "body", 0, "T0"], ["T1", "body", 0, "T1"]], whole, {},
                              {"paired_always_run": {}, "disagreed_before": []}, False, 1)
    if own != [600.0, 300.0]:
        failures += fail(f"a timed edit and an untimed one that ran everything: {own}")
    # Edits that broke nothing are asked by the paired arms, but for the first, which runs in both.
    quiet, arm = dict(status="no-effect", induced=[]), _edits(*[60] * 4)
    asked = _from_last(4, _edits(*[20] * 4, **quiet), isolated=arm, budget=arm)["slices"]
    run_all = _from_last(4, _edits(*[20] * 4), isolated=arm, budget=arm)["slices"]
    if asked != [[0, 1], [1, 4]] or run_all != [[0, 1], [1, 2], [2, 3], [3, 4]]:
        failures += fail(f"edits asked {asked}, edits run {run_all}")
    return failures


def case_the_list_names_the_edit_each_paired_arm_runs_whatever_it_broke():
    failures = 0
    shared = _edits(1, 1, 1)
    forced_first = _edits(1, 1, 1)
    forced_first[0]["decision_outcome"] = "full-run"
    first, second = ["T0", "body", 0], ["T1", "body", 0]
    named = _from_last(3, shared, isolated=forced_first, budget=_edits(1))["paired_always_run"]
    if named != {"isolated": second, "budget": first}:
        failures += fail(f"the first edit each arm narrowed: {named}")
    # An arm that narrowed none, or none still on the list, runs the project's first.
    named = _from_last(1, shared, targets=[["U", "body", 1, "U"]], isolated=forced_first,
                       budget=_edits(1, decision_outcome="full-run"))["paired_always_run"]
    if named != {"isolated": ["U", "body", 1], "budget": ["U", "body", 1]}:
        failures += fail(f"no narrowed edit on the list: {named}")
    for rule in shard.JVM_ONLY_RULES:
        kept = _from_last(3, shared, isolated=_edits(1, rule_counts={rule: 1}), budget=shared)
        if kept["paired_always_run"]:
            failures += fail(f"a project with tests kept by {rule} asks its edits: {kept}")
    # An arm without results there has nothing to say that its answers count every test.
    named = _from_last(3, _edits(1, rule_counts={"reaches-change": 5}), budget=shared)["paired_always_run"]
    if named != {"budget": first}:
        failures += fail(f"an arm the last sweep did not measure: {named}")
    if shard.always_run([["T0", "body", 0, "T0"]], {"isolated": None}, None) != {}:
        failures += fail("a project without a last sweep asks its edits")
    return failures


def case_an_edit_whose_arms_disagreed_in_either_last_sweep_runs_both_again():
    failures = 0
    whole = dict(decision_included=2, ran_but_passed=[])
    last, before = _edits(1, 1, 1, **whole), _edits(1, 1, 1, 1, **whole)
    last[0]["ran_but_passed"] = ["T::a"]
    before[2]["ran_but_passed"] = before[3]["ran_but_passed"] = ["T::a"]
    # What one missed says nothing of a disagreement, and must not choose the edit.
    last[1]["missed"] = ["T::a"]
    accepted = _from_last(3, last, before=before)
    if accepted["disagreed_before"] != [["T0", "body", 0], ["T2", "body", 0]]:
        failures += fail(f"the edits that run both arms again: {accepted['disagreed_before']}")
    rules = {"paired_always_run": {}, "disagreed_before": accepted["disagreed_before"]}
    own, _ = shard.edit_costs(accepted["targets"], {"mutations": last}, {}, rules, True, None)
    if own != [60.0, 30.0, 60.0]:
        failures += fail(f"their price: {own}")
    return failures


def case_the_factor_scales_only_the_qualification_table():
    failures = 0
    with tempfile.TemporaryDirectory() as bench:
        with open(os.path.join(bench, "qualification.txt"), "w", encoding="utf-8") as handle:
            handle.write("QUALIFIED kafka commit=abc seconds=600\n")
        _, at_one = _sliced(_accepted(1, recall_only=True), bench=bench, factor="1")
        _, at_three = _sliced(_accepted(1, recall_only=True), bench=bench, factor="3")
    if not at_one or abs(at_three[0] - 3 * at_one[0]) > 1:
        failures += fail(f"qualification seconds at factor 1 and 3: {at_one}, {at_three}")
    return failures


def case_an_ordered_run_is_priced_on_the_edits_that_narrowed_and_broke_a_test():
    """From the last sweep, that edit's selecting run again; from a record's header alone, on every
    row, since which will need one is not known. Off, the slices are what they were."""
    failures = 0
    row = {"status": "checked", "gate_seconds": 0, "selected_seconds": 600, "full_seconds": 1200}
    kinds = [{"decision_outcome": "narrowed", "induced": ["p.A::a"]}, {"decision_outcome": "narrowed", "induced": []},
             {"decision_outcome": "full-run", "induced": ["p.A::a"]}]
    with tempfile.TemporaryDirectory() as root:
        os.makedirs(os.path.join(root, "1"))
        rows = [{**row, **kinds[i % 3], "target": f"A{i}", "kind": "body", "index": i} for i in range(3)]
        with open(os.path.join(root, "1", "kafka.json"), "w", encoding="utf-8") as handle:
            json.dump({"baseline_seconds": 360, "mutations": rows}, handle)
        off = _sliced(_accepted(3, recall_only=True), sweeps=root)
        on = _sliced(_accepted(3, recall_only=True), sweeps=root, ordered=True)
    # Two arms of the narrowed edits and one of the forced, 70 minutes; and one selected arm more.
    if off != ([[0, 3]], [70.0]) or on != ([[0, 3]], [80.0]):
        failures += fail(f"off {off}, with the ordered runs {on}")
    with tempfile.TemporaryDirectory() as bench:
        os.makedirs(os.path.join(bench, "results"))
        with open(os.path.join(bench, "results", "kafka.json"), "w", encoding="utf-8") as handle:
            json.dump({"baseline_seconds": 720, "mutations": []}, handle)
        _, minutes = _sliced(_accepted(2, recall_only=True), bench=bench, ordered=True)
    # Each row: the gate's estimate, both arms, and the selecting run again.
    each = (shard.cost.UNRECORDED_ROW_SECONDS + 3 * 720) / 60
    if len(minutes) != 1 or abs(minutes[0] / 2 - each) > 0.5:
        failures += fail(f"rows of three 12-minute runs from a header: {minutes}")
    return failures


def case_only_slices_that_time_a_row_pay_for_a_warm_up():
    fixed = shard.fixed_seconds([[0, 4], [4, 8], [8, 12], [12, 16]], warmup=600.0,
                                recall_only=False, timing_cap=8)
    setup = shard.SETUP_SECONDS
    expected = [setup + 600, setup + 600, setup, setup]
    return 0 if fixed == expected else fail(f"timing cap 8 over 16 rows: {fixed}, not {expected}")


def case_timed_positions_cost_more_and_the_factor_scales_every_row():
    unit = {"timed_row_minutes": 10.0, "untimed_row_minutes": 2.0, "timed_rows": 2}
    costs = shard.row_costs(unit, count=4, factor=1.5)
    expected = [900.0, 900.0, 180.0, 180.0]
    return 0 if costs == expected else fail(f"costs {costs}, expected {expected}")


def test_shard():
    failures = 0
    for name, case in sorted(globals().items()):
        if name.startswith("case_"):
            print(name)
            failures += case()
    assert failures == 0, f"{failures} check(s) failed"


if __name__ == "__main__":
    test_shard()
    print("ok")
