"""
Tests for the sweep cost projection and report: what they price, what they leave out,
and that neither reads a miss.

Run with `python bench/test_cost.py`, or under pytest. Cases RETURN a count of failed checks,
as in test_run.py; the single test_* entry point asserts.
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import cost  # noqa: E402


def fail(message):
    print(f"  FAIL: {message}")
    return 1


def _row(outcome, selected, full, kind="body", status="checked", **extra):
    return {"decision_outcome": outcome, "selected_seconds": selected, "full_seconds": full,
            "kind": kind, "status": status,
            "selected_distinct": 10 if outcome == "narrowed" else 99,
            "full_distinct": 99, **extra}


# A worked example: bitwarden-android, three rows, about ten minutes of build, compile and
# decode a row, then a selected arm and a full arm of ten to twelve minutes each.
BITWARDEN = {"project": "bitwarden-android", "capture_seconds": 1000, "baseline_seconds": 500,
             "baseline_repeats": 2,
             "mutations": [_row("full-run", 700, 740, gate_seconds=600),
                           _row("full-run", 700, 740, gate_seconds=600),
                           _row("narrowed", 700, 740, gate_seconds=600,
                                complement_seconds=120)]}


def case_the_worked_example_prices_a_timed_and_a_capped_row():
    failures = 0
    today = cost.project(BITWARDEN, 16)
    if not 32 <= today["timed_row_minutes"] <= 36 or today["timed_rows"] != 16:
        failures += fail(f"a timed bitwarden-android row is {today['timed_row_minutes']} min, "
                         f"not about 34")
    # Two recordings, one baseline and the preflight: 2 x 1000 + 500 + 700 s.
    if today["fixed_hours"] != 0.89:
        failures += fail(f"the fixed work is {today['fixed_hours']} h, not 0.89")
    # The first build and the recording answer for the already-failing set beside the baseline.
    for repeats, runs in ((None, 1), (2, 1), (3, 1), (4, 2)):
        if cost.baseline_runs(repeats) != runs:
            failures += fail(f"{repeats} repeats ran the suite {cost.baseline_runs(repeats)} times")
    capped = cost.project(BITWARDEN, 16, timing_cap=8, ground_truth="auto")
    if capped["timed_rows"] != 8 or not 19 <= capped["untimed_row_minutes"] <= 23:
        failures += fail(f"a bitwarden-android row past the cap is "
                         f"{capped['untimed_row_minutes']} min, not about 21")
    checked = cost.project(BITWARDEN, 16, timing_cap=8, ground_truth="check")
    if not checked["untimed_row_minutes"] > cost.project(BITWARDEN, 16, timing_cap=8)[
            "untimed_row_minutes"]:
        failures += fail("a check-mode row was priced without the complement it also runs")
    if not capped["hours"] < today["hours"]:
        failures += fail("the cap and the complement made the sweep dearer")
    return failures


def case_follow_up_re_runs_are_in_neither_figure():
    failures = 0
    quiet = {**BITWARDEN}
    noisy = {**BITWARDEN, "mutations": [{**row, "followup_seconds": 5000.0}
                                        for row in BITWARDEN["mutations"]]}
    if cost.project(quiet, 16) != cost.project(noisy, 16):
        failures += fail("a project whose rows re-ran missed tests was projected dearer")
    if cost.report(quiet)["hours"] != cost.report(noisy)["hours"]:
        failures += fail("the report charged a project for its follow-up re-runs")
    if cost.report(noisy)["followup_hours_left_out"] != round(3 * 5000 / 3600, 2):
        failures += fail("the follow-ups left out are not said")
    if cost.row_cost({"selected_seconds": 10, "full_seconds": 20}) != \
            10 + 20 + cost.UNRECORDED_ROW_SECONDS:
        failures += fail("a row without `gate_seconds` is not priced at the corpus estimate")
    return failures


def case_the_report_splits_hours_per_family_and_per_miss_possible_row():
    failures = 0
    files = [
        {"project": "a", "mutations": [
            _row("narrowed", 60, 120, kind="body", gate_seconds=0, ground_truth="full", timed=True),
            _row("full-run", 120, 120, kind="schema", gate_seconds=0, timed=True)]},
        {"project": "b", "mutations": [
            _row("narrowed", 60, None, kind="body", gate_seconds=0, complement_seconds=60,
                 ground_truth="complement", timed=False),
            _row("narrowed", 60, 120, kind="body", status="no-effect", gate_seconds=0,
                 timed=False)]},
        {"project": "c", "mutations": [_row("full-run", 3600, None, gate_seconds=0,
                                            status="stalled")]},
    ]
    reports = [cost.report(data) for data in files]
    a, b, c = reports
    if a["hours_per_family"] != {"body": 0.05, "schema": 0.07}:
        failures += fail(f"hours per family: {a['hours_per_family']}")
    if a["miss_possible_rows"] != 1 or a["hours_per_miss_possible_row"] != 0.12:
        failures += fail(f"per miss-possible row: {a}")
    if b["hours_by_ground_truth_and_timing"] != {"complement/untimed": 0.03, "full/untimed": 0.05}:
        failures += fail(f"split by ground truth and timing: "
                         f"{b['hours_by_ground_truth_and_timing']}")
    if c["rows"] != 0 or c["hours_per_miss_possible_row"] is not None:
        failures += fail(f"a stalled row was priced as an answered one: {c}")
    every = cost.total(reports)
    if every["projects"] != 3 or every["miss_possible_rows"] != 2:
        failures += fail(f"the corpus total: {every}")
    stalled = cost.project(files[2], 4)
    if stalled["stalled_rows_before"] != 1:
        failures += fail("a project whose earlier rows stalled is not said to have")
    return failures


def case_neither_figure_reads_a_miss():
    flipped = {**BITWARDEN, "mutations": [{**row, "missed": ["p.T::t"]}
                                          for row in BITWARDEN["mutations"]]}
    if cost.project(flipped, 16, timing_cap=8) != cost.project(BITWARDEN, 16, timing_cap=8) \
            or cost.report(flipped) != cost.report(BITWARDEN):
        return fail("flipping the rows' missed sets moved a figure")
    return 0


def case_a_project_never_swept_is_projected_from_its_qualification_run():
    projected = cost.project(cost.from_qualification(300.0), 8)
    if not projected["hours"] or projected["timed_rows"] != 8:
        return fail(f"a project with no results file was projected as {projected}")
    return 0


def case_a_paired_isolated_arm_adds_a_recording_and_no_full_arm():
    arm = cost.isolated_arm(BITWARDEN, 16)
    failures = 0
    # Two ten-minute gates and the selected arm a row; the shared recording times the ratios.
    if arm["row_minutes"] != 31.7 or arm["recording_minutes"] != 31.7 \
            or arm["recording_minutes_high"] != 93.3:
        failures += fail(f"a paired isolated bitwarden-android arm: {arm}")
    if not arm["hours"] < arm["hours_high"] or \
            not arm["row_minutes"] < cost.project(BITWARDEN, 16)["timed_row_minutes"]:
        failures += fail(f"the arm was priced with a full arm of its own: {arm}")
    if cost.isolated_arm(BITWARDEN, 16, forced_share_without_rows=1.0)["row_minutes"] != 20.0:
        failures += fail("a row known to force was priced with a selected arm")
    return failures


def case_an_edit_costs_what_it_cost_less_the_runs_left_out():
    failures = 0
    base = _row("narrowed", 100, 200, gate_seconds=10, decision_included=5, decision_rows=9)
    whole = {**base, "decision_included": 9}
    forced, once = _row("full-run", 200, 200, gate_seconds=10), {**whole, "full_seconds": None,
                                                                 "full_arm_skipped": True}
    arm, forced_arm = {**base, "selected_seconds": 40}, _row("full-run", 200, 200, gate_seconds=10)
    asked_before = {**base, "selected_seconds": None, "selected_arm_from": "asked"}
    for row, timed, paired, expected, what in (
            (base, False, (), (310, 0), "left tests out"), (whole, False, (), (110, 0), "left none out"),
            (whole, True, (), (310, 0), "is timed and left none out"),
            (forced, False, (), (210, 0), "forced"), (forced, True, (), (410, 0), "is timed and forced"),
            (once, True, (), (210, 0), "is timed and ran once before"),
            (base, False, ((arm, False), (arm, True)), (310, 60 + 20), "is run in one arm, asked in one"),
            (base, False, ((forced_arm, False),), (310, 20), "forces under the other map"),
            (base, False, ((None, False),), (310, 120), "has no row of that arm"),
            (base, False, ((asked_before, False),), (310, 120), "was only asked before"),
            ({**base, "status": "stalled"}, False, ((arm, False),), (610, 0), "stalled")):
        got = cost.edit_seconds(row, timed, paired)
        if got != expected:
            failures += fail(f"an edit that {what} is priced {got}, not {expected}")
    return failures


def case_a_record_job_is_priced_with_each_arm_s_recording():
    alone = cost.record_seconds(BITWARDEN)
    both = cost.record_seconds(BITWARDEN, ({"capture_seconds": 1500}, None, {"capture_seconds": 2500}))
    # Setup, first build as long as the recording, the baseline, the preflight and three gates.
    if alone != cost.SETUP_SECONDS + 1000 + 1000 + 500 + 700 + 3 * 600 or both != alone + 4000:
        return fail(f"a record job: {alone} s alone, {both} s with two more recordings")
    timed = cost.record_seconds({**BITWARDEN, "first_build": {"seconds": {"with": 1200, "without": 300}}})
    return 0 if timed == alone + 500 else fail(f"a first build of 1,500 s: {timed}")


CASES = (case_an_edit_costs_what_it_cost_less_the_runs_left_out,
         case_a_record_job_is_priced_with_each_arm_s_recording,
         case_the_worked_example_prices_a_timed_and_a_capped_row,
         case_follow_up_re_runs_are_in_neither_figure,
         case_the_report_splits_hours_per_family_and_per_miss_possible_row,
         case_neither_figure_reads_a_miss,
         case_a_project_never_swept_is_projected_from_its_qualification_run,
         case_a_paired_isolated_arm_adds_a_recording_and_no_full_arm)


def test_cost():
    assert sum(case() for case in CASES) == 0


def main():
    failures = 0
    for case in CASES:
        print(case.__name__)
        failures += case()
    print(f"\n{'all passed' if not failures else 'FAILED'}: {failures} failed checks")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
